/**
 * JCEF 预览页入口:把模块化的 preview/render/bridge 接到 window 全局。
 *
 * Kotlin 经 executeJavaScript 调四个全局入口;JS→Kotlin 经
 * window.EnglishSyntaxHost.post(jsonText)(JBCefJSQuery 注入)。
 * 由构建(rolldown)打包成单文件 IIFE 注入预览页。
 */
import {
  BRIDGE_VERSION,
  MAX_CHAT_HISTORY_TURNS,
  MAX_CHAT_QUESTION_CHARACTERS,
  MAX_FEEDBACK_CHARACTERS,
  parseHostMessage,
  type ChatErrorHostMessage,
  type ChatResultHostMessage,
  type ChatStreamHostMessage,
  type ChatTurn,
} from "./bridge";
import {
  deepestHovered,
  ensureBlockId,
  HIDDEN_ATTRIBUTE,
  nearestPreviewBlock,
  resetScanRegistry,
  scanMarkdownBlocks,
  collectContextBlocks,
} from "./preview";
import { buildChatSurroundings, documentOrderedNeighbors } from "./chat-surroundings";
import { CHAT_ASK_REQUEST_EVENT, CORRECTION_OPEN_EVENT, PreviewRenderer } from "./render";
import { setDarkMode } from "./roles";
import { ChatPanel } from "./chat-panel";

interface RuntimeState {
  renderer: PreviewRenderer;
  previewId: string;
  generation: number;
  /** 是否自动上报全文块。false = 手动模式（只有快捷键按段解析驱动）。 */
  autoScan: boolean;
  visibility: { start(): void; stop(): void } | null;
  observer: MutationObserver | null;
}

let state: RuntimeState | null = null;

// —— 预览页状态浮层（右下角）：开始后立即可见，让用户区分「在解析」与「没反应」。 ——
const STATUS_ID = "english-syntax-status";
let statusEl: HTMLElement | null = null;
let returnedCount = 0;

function ensureStatusElement(): HTMLElement {
  if (statusEl !== null && statusEl.isConnected) return statusEl;
  statusEl = document.createElement("div");
  statusEl.id = STATUS_ID;
  statusEl.hidden = true;
  const spinner = document.createElement("span");
  spinner.className = "english-syntax-status-spinner";
  const label = document.createElement("span");
  label.className = "english-syntax-status-label";
  statusEl.append(spinner, label);
  document.body.appendChild(statusEl);
  return statusEl;
}

function setStatus(text: string, kind: "running" | "paused" | "error", spinning = true): void {
  const el = ensureStatusElement();
  el.querySelector(".english-syntax-status-label")!.textContent = text;
  el.dataset.kind = kind;
  el.hidden = false;
  const spinner = el.querySelector<HTMLElement>(".english-syntax-status-spinner")!;
  spinner.style.display = spinning ? "" : "none";
}

function hideStatus(): void {
  if (statusEl !== null) statusEl.hidden = true;
}

/**
 * 短提示（2.5 秒自动隐藏）。快捷键路径没有菜单反馈，静默失败会让用户以为键坏了。
 * 用独立计时器，避免与「解析完成」的淡出互相取消。
 */
let flashTimer: ReturnType<typeof setTimeout> | undefined;

function flashStatus(text: string): void {
  clearTimeout(flashTimer);
  setStatus(text, "error", false);
  flashTimer = setTimeout(hideStatus, 2500);
}

function bumpReturned(sentenceCount: number): void {
  // 进度数字由 SESSION_STATE 的 ready/discovered 统一显示（更准确），这里只记录计数。
  returnedCount += sentenceCount;
}

function postToHost(message: Record<string, unknown>): void {
  const host = (window as unknown as Record<string, unknown>).EnglishSyntaxHost as
    | { post(text: string): void }
    | undefined;
  if (host !== undefined && typeof host.post === "function") {
    host.post(JSON.stringify(message));
  }
}

function rescan(): void {
  const s = state;
  if (s === null) return;
  const blocks = scanMarkdownBlocks(document.body);
  for (const block of blocks) s.renderer.registerBlock(block.blockId, block.element);
  if (s.visibility !== null) s.visibility.stop();
  s.visibility = null;
  // 一次扫描即上报全文所有英文段（不按视口过滤）。此前 observeBlocks 按几何可见
  // 上报，JCEF 里 innerHeight 小/滚动增量失效 → 只报首屏若干块，其余段永不翻译
  // （真机日志：onVisibleBlocks 11 blocks，dispatch 只跑一次 cacheHit=true）。
  if (blocks.length === 0) return;
  // 手动模式（快捷键按段解析）：注册照旧（渲染器需要 blockId → element 映射），但绝不
  // 上报全量块。否则我们插入卡片引发的 mutation、以及官方重渲染后的 initialize
  // （会 resetScanRegistry + 清空指纹），都会把整篇文档送去翻译。
  if (!s.autoScan) return;
  const fingerprint = blocks.map((block) => block.blockId).sort().join("\u0000");
  if (fingerprint === lastVisibleFingerprint) return;
  lastVisibleFingerprint = fingerprint;
  postToHost({
    version: BRIDGE_VERSION,
    type: "VISIBLE_BLOCKS",
    previewId: s.previewId,
    generation: s.generation,
    blocks: blocks.map((block) => ({ blockId: block.blockId, text: block.text })),
  });
  // 首批反馈：全部段打「解析中」标记（段落左侧竖条呼吸动画），结果回来再撤。
  for (const block of blocks) markBlockActive(block.blockId);
  requestedBlocks.clear();
  for (const block of blocks) requestedBlocks.add(block.blockId);
  settledBlocks.clear();
  failedBlocks.clear();
  // 开始后的第一反馈：扫描完成、请求已发出（首次模型调用可能较慢）。
  if (statusEl === null || statusEl.hidden) {
    setStatus(`句法学习：正在解析 ${blocks.length} 段…`, "running");
  }
}

// —— 段落级「解析中」标记：data 属性 + inset box-shadow（Chrome 端同款，不参与布局）。 ——
const ACTIVE_ATTRIBUTE = "data-english-syntax-active";
/** blockId → 标记所在元素。卡片流式出现后标记要跟着移到卡片上。 */
const activeMarkers = new Map<string, HTMLElement>();
/** 已收到结果的 blockId 集合（按块判完成）。 */
const settledBlocks = new Set<string>();
const failedBlocks = new Set<string>();
/**
 * 已请求解析的块。按段解析是逐次累加，用计数器会让 settleBlock 的完成判定算错
 * （第二次按快捷键时 settledBlocks.size 已经 ≥ 1）。整篇路径整体替换、显式路径 add。
 */
const requestedBlocks = new Set<string>();
/** 完成浮层淡出定时器。 */
let completeTimer: ReturnType<typeof setTimeout> | undefined;

function markBlockActive(blockId: string): void {
  const s = state;
  if (s === null) return;
  const element = s.renderer.markActive(blockId);
  if (element === null) return;
  const previous = activeMarkers.get(blockId);
  if (previous === element) return;
  previous?.removeAttribute(ACTIVE_ATTRIBUTE);
  element.setAttribute(ACTIVE_ATTRIBUTE, "");
  activeMarkers.set(blockId, element);
}

function unmarkBlockActive(blockId: string): void {
  const element = activeMarkers.get(blockId);
  element?.removeAttribute(ACTIVE_ATTRIBUTE);
  activeMarkers.delete(blockId);
}

function clearAllActive(): void {
  for (const element of activeMarkers.values()) element.removeAttribute(ACTIVE_ATTRIBUTE);
  activeMarkers.clear();
  settledBlocks.clear();
  failedBlocks.clear();
  requestedBlocks.clear();
}

/** 一个块的结果回来了：撤标记；全部可见块都出结果 → 完成反馈。 */
function settleBlock(blockId: string, failed: boolean): void {
  settledBlocks.add(blockId);
  if (failed) failedBlocks.add(blockId);
  unmarkBlockActive(blockId);
  if (requestedBlocks.size > 0 && settledBlocks.size >= requestedBlocks.size) {
    clearTimeout(completeTimer);
    const failedText = failedBlocks.size > 0 ? `，${failedBlocks.size} 段失败` : "";
    setStatus(`✓ 句法解析完成${failedText}`, "running");
    completeTimer = setTimeout(hideStatus, 2500);
  }
}

/** 上次上报的可见块指纹；跨代次（initialize）时重置。 */
let lastVisibleFingerprint = "";

let previewHadCards = false;

/**
 * 官方预览整体重渲染检测：官方 updateDom 会重写整个 body，把我们插入的卡片全部清掉。
 * 卡片从「有」到「无」是官方重渲染的可靠信号（我们自己的 DOM 操作只会增卡、不会删光），
 * 借此上报 PREVIEW_RENDERED 让 Kotlin 换代并重发 initialize 重新扫描。
 */
function trackPreviewRendered(): boolean {
  const hasCards = document.querySelector("[data-english-syntax-card]") !== null;
  if (previewHadCards && !hasCards) {
    const s = state;
    if (s !== null) {
      postToHost({
        version: BRIDGE_VERSION,
        type: "PREVIEW_RENDERED",
        previewId: s.previewId,
        generation: s.generation,
      });
    }
    previewHadCards = false;
    return true; // 换代由 Kotlin 侧 initialize(新 generation) 驱动，这里不再 rescan
  }
  if (hasCards) previewHadCards = true;
  return false;
}

function ensureState(): RuntimeState {
  if (state !== null) return state;
  const renderer = new PreviewRenderer(
    (sentenceId, focusStart, focusEnd) => {
      postToHost({
        version: BRIDGE_VERSION,
        type: "DETAIL_REQUEST",
        previewId: state?.previewId ?? "",
        generation: state?.generation ?? 0,
        sentenceId,
        focus: { startToken: focusStart, endToken: focusEnd },
      });
    },
    // F2 纠正提交：renderer 已按 trim 后 1..MAX_FEEDBACK_CHARACTERS 把关，这里照
    // DETAIL_REQUEST 的既有模式构造 FEEDBACK_REQUEST（键集与 Kotlin parseFeedbackRequest
    // 白名单逐字一致，多一个键整条消息被静默丢弃）。结果复用 CORE_RESULT / FEEDBACK_ERROR。
    (sentenceId, feedback) => {
      const trimmed = feedback.trim();
      if (trimmed.length === 0 || trimmed.length > MAX_FEEDBACK_CHARACTERS) return;
      postToHost({
        version: BRIDGE_VERSION,
        type: "FEEDBACK_REQUEST",
        previewId: state?.previewId ?? "",
        generation: state?.generation ?? 0,
        sentenceId,
        feedback: trimmed,
      });
    },
    // 朗读回调:renderer 已按 trim/长度把关,这里照 FEEDBACK_REQUEST 模式构造
    // TTS_SPEAK/TTS_STOP(键集与 Kotlin parseTtsSpeak/parseTtsStop 白名单逐字一致)。
    {
      speak: (sentenceId, text) => {
        postToHost({
          version: BRIDGE_VERSION,
          type: "TTS_SPEAK",
          previewId: state?.previewId ?? "",
          generation: state?.generation ?? 0,
          sentenceId,
          text,
        });
      },
      stop: () => {
        postToHost({
          version: BRIDGE_VERSION,
          type: "TTS_STOP",
          previewId: state?.previewId ?? "",
          generation: state?.generation ?? 0,
        });
      },
    },
  );
  state = { renderer, previewId: "", generation: 0, autoScan: true, visibility: null, observer: null };
  return state;
}

/** 同一块的重复触发去抖：两条快捷键通道（IDEA Action + 本页 keydown）可能同时到达。 */
const PARSE_DEBOUNCE_MS = 400;
let lastParsedBlockId = "";
let lastParsedAt = 0;

/**
 * 解析一段并上报 `PARSE_BLOCK`。
 *
 * 悬停快捷键带开关循环（2026-11-28 spec，Chrome 端同款）：解析 settle 后鼠标停在卡片或
 * 已隐藏原文上再按 = 「关」（恢复原文）；卡片被收起后再按 = 「开」（按既有渲染重画，
 * 不重新下发）。解析进行中（requested 未 settled）提示、不取消。解析中的原文不受影响，
 * 首按照常下发。
 *
 * `target` 省略时查悬停链取最深元素（`deepestHovered`，判据见 `preview.ts`）——这是 Kotlin 的
 * 调用方式（`executeJavaScript` 里不传参）。测试与将来可能的右键路径可以显式传入目标元素。
 */
function parseHoveredBlock(target?: Element | null): void {
  const s = state;
  if (s === null || s.previewId === "") return;
  const hovered = target === undefined ? deepestHovered(document) : target;
  if (hovered !== null && hovered.closest("[data-english-syntax-card]") !== null) {
    // 鼠标停在卡片上(原文是 display:none 的兄弟,用户看到的就是卡片):settle 即关。
    // 卡片带 data-block-id(renderer 建卡时写),供反查;落到「未找到」提示只会误导用户。
    const card = hovered.closest<HTMLElement>("[data-english-syntax-card]");
    const blockId = card?.dataset.blockId ?? "";
    if (blockId === "") {
      flashStatus("该段已解析"); // 无 blockId 的孤儿卡片,生产到不了,兜底不误导。
      return;
    }
    if (parsingBlock(blockId)) {
      flashStatus("该段正在解析中…");
      return;
    }
    toggleBlockOff(blockId);
    return;
  }
  const element = nearestPreviewBlock(hovered);
  if (element === null) {
    flashStatus("未找到可解析的段落");
    return;
  }
  if (element.hasAttribute(HIDDEN_ATTRIBUTE)) {
    // 已出过卡的原文(卡片的兄弟节点),用户看到的同样是卡片:与「停在卡片上」同款 toggle 关。
    // CSS 隐藏后仍可能命中:JCEF 的 `:hover` 链在 DOM 变更后不一定重算,测试与右键路径
    // 还会显式传元素。放行(旧行为提示已解析)之外的新出路是关——恢复原文。
    const hiddenBlockId = ensureBlockId(element);
    if (parsingBlock(hiddenBlockId)) {
      flashStatus("该段正在解析中…");
      return;
    }
    toggleBlockOff(hiddenBlockId);
    return;
  }
  // 重显拦截:settle 过且原文未隐藏 = 卡片曾被「关」收起 → 「开」按既有渲染重画。
  // 绝不走下面的 registerBlock(会清空句子映射,卡片虽回却点不动)也不重发 PARSE_BLOCK
  // (Kotlin 侧句子已 READY,重发只会白亮「解析中」浮层)。repaintBlock 对无内容块是
  // no-op(内部 hasContent 判空走还原),无副作用。settle 过的块必有 ensureBlockId
  // 分配过 id(下发 PARSE_BLOCK 前就写了),未 settle 的原文拿到 null 照常走首按路径。
  const existingBlockId = element.getAttribute("data-english-syntax-block");
  if (existingBlockId !== null && settledBlocks.has(existingBlockId)) {
    if (!debouncedToggle(existingBlockId)) return;
    s.renderer.repaintBlock(existingBlockId);
    return;
  }
  const blockId = ensureBlockId(element);
  const now = Date.now();
  if (blockId === lastParsedBlockId && now - lastParsedAt < PARSE_DEBOUNCE_MS) return;
  lastParsedBlockId = blockId;
  lastParsedAt = now;

  s.renderer.registerBlock(blockId, element);
  requestedBlocks.add(blockId);
  settledBlocks.delete(blockId);
  failedBlocks.delete(blockId);
  postToHost({
    version: BRIDGE_VERSION,
    type: "PARSE_BLOCK",
    previewId: s.previewId,
    generation: s.generation,
    blockId,
    text: (element.textContent ?? "").trim(),
  });
  markBlockActive(blockId);
  setStatus("句法学习：正在解析 1 段…", "running");
}

/** 块已下发解析但尚未 settle(流式预览期间)。这一按只能提示,不得关。 */
function parsingBlock(blockId: string): boolean {
  return requestedBlocks.has(blockId) && !settledBlocks.has(blockId);
}

/**
 * 开关循环的「关」:单块还原(renderer 按块收纠错行/详解状态),追问面板仅当锚定句属于
 * 该块时随停停靠收走(dispose 先触发 onClose 停靠再摘 host,与用户点关闭按钮同路径)。
 * 去抖复用 lastParsedBlockId/lastParsedAt:与首次解析共用 400ms 窗口,窗口内静默忽略。
 */
function toggleBlockOff(blockId: string): void {
  if (!debouncedToggle(blockId)) return;
  const s = state;
  if (s === null) return;
  const restored = s.renderer.restoreBlock(blockId);
  unmarkBlockActive(blockId);
  // PREVIEW_RENDERED 的「卡片从有到无」边沿必须排除我方主动删卡(RESTORE_ALL 分支同款
  // 同步复位):按段解析是轻量模式,页上常只有这一张卡,不复位会让关卡的 DOM 变更被
  // MutationObserver 当成官方 updateDom 重渲染上报,Kotlin 换代重扫——「开」退化成
  // 重新下发、追问停靠被清。页面仍有别的卡片时,下一次 mutation 会把基线重新置 true。
  if (restored) previewHadCards = false;
  if (chatSentenceId !== null && s.renderer.sentenceBlockId(chatSentenceId) === blockId) {
    chatPanelInstance?.dispose();
  }
}

/** 开关动作去抖:窗口内返回 false(静默忽略,卡片不得闪回),窗口外记录并放行。 */
function debouncedToggle(blockId: string): boolean {
  const now = Date.now();
  if (blockId === lastParsedBlockId && now - lastParsedAt < PARSE_DEBOUNCE_MS) return false;
  lastParsedBlockId = blockId;
  lastParsedAt = now;
  return true;
}

interface PageHotkey {
  code: string;
  altKey: boolean;
  ctrlKey: boolean;
  shiftKey: boolean;
  metaKey: boolean;
}

/**
 * 兼底通道键位。由 Kotlin 从 IDEA keymap 读实际绑定后下发；默认与 plugin.xml 声明的一致。
 * `null` = 不装兼底监听（keymap 里没有可下发的单段字母数字绑定）。
 */
let hotkey: PageHotkey | null = {
  code: "KeyT",
  altKey: true,
  ctrlKey: false,
  shiftKey: false,
  metaKey: false,
};

function setHotkey(descriptor: unknown): void {
  // 显式 null：keymap 里绑的是两段式 chord、F7 之类的非字母数字键，或用户清了绑定。
  // 关掉监听，而不是保留一个用户根本没绑的幻影键位——它还会 preventDefault 吃掉按键。
  if (descriptor === null) {
    hotkey = null;
    return;
  }
  if (typeof descriptor !== "object") return;
  const candidate = descriptor as Partial<PageHotkey>;
  if (typeof candidate.code !== "string" || candidate.code === "") return;
  hotkey = {
    code: candidate.code,
    altKey: candidate.altKey === true,
    ctrlKey: candidate.ctrlKey === true,
    shiftKey: candidate.shiftKey === true,
    metaKey: candidate.metaKey === true,
  };
}

function initialize(previewId: string, generation: number, autoScan = true): void {
  const s = ensureState();
  s.previewId = previewId;
  s.generation = generation;
  // 默认 true 兼容既有调用方；Kotlin 侧总是显式下发（EnglishSyntaxPreviewPanel.autoScan）。
  s.autoScan = autoScan;
  returnedCount = 0;
  lastVisibleFingerprint = ""; // 新代次重新上报可见块
  clearAllActive();
  // 换代重初始化（PREVIEW_RENDERED → Kotlin initialize / 停止后重开）时旧会话的锚定句
  // 已随 DOM 作废,追问面板一并收走（stale conversation）;面板对象常驻,下次点图标重开。
  // 停靠的追问会话同时清空:换代后 sentenceId 即使沿用(重扫同一批元素),旧上下文也
  // 已作废,恢复无意义。在飞的 CHAT_ASK 不主动取消——Kotlin 侧
  // onGenerationChanged/cancelDocument 负责回收。
  chatPanelInstance?.dispose();
  chatSentenceId = null;
  chatConversations.clear();
  resetScanRegistry(); // 重新扫描全文：清空防重扫描注册表，否则二次 scan 返回空、失败句无法重派
  ensureStatusElement(); // 官方 updateDom 重写 body 会清掉浮层，换代后重建。
  if (s.observer !== null) s.observer.disconnect();
  s.observer = new MutationObserver(() => {
    if (trackPreviewRendered()) return;
    rescan();
  });
  s.observer.observe(document.documentElement, {
    childList: true,
    subtree: true,
    characterData: true,
  });
  rescan();
  postToHost({ version: BRIDGE_VERSION, type: "PREVIEW_READY", previewId, generation });
}

function reload(offset: number): void {
  const s = ensureState();
  if (s.observer !== null) {
    s.observer.disconnect();
    s.observer = null;
  }
  rescan();
  if (typeof offset === "number" && offset > 0) window.scrollTo(0, offset);
}

function scrollTo(offset: number, smooth: boolean): void {
  window.scrollTo({ top: offset, behavior: smooth ? "smooth" : "auto" });
}

function handleHostMessage(hostJson: unknown): void {
  const s = ensureState();
  const message = parseHostMessage(hostJson, s.generation);
  if (message === null) return;
  switch (message.type) {
    case "SESSION_STATE": {
      // 暂停/继续等状态变化：浮层同步（renderer 不消费此消息）。
      // 进度数字以 Kotlin 侧 ready/discovered/failed 为准（句级权威计数）。
      // 当 ready + failed >= discovered 说明全部句子都有终态 → 显示完成并隐藏，
      // 而不是一直停在「X/Y 句」——否则接口失败时浮层永远转圈。
      if (message.state === "paused") {
        setStatus(`⏸ 已暂停（${message.ready}/${message.discovered}）`, "paused", false);
        return;
      }
      // 纯缓存会话（无 profile，只查了缓存）：miss 句保持原文、既不计 ready 也不计
      // failed，通用 allSettled 公式在这里永远凑不满——走专属措辞「✓ 缓存命中 x/y 句」
      // 并淡出（Kotlin 发的是会话累计计数，多批会话的文案随最新累计刷新）。
      if (message.state === "cacheOnly") {
        clearTimeout(completeTimer);
        setStatus(`✓ 缓存命中 ${message.ready}/${message.discovered} 句`, "running", false);
        completeTimer = setTimeout(hideStatus, 2500);
        return;
      }
      const allSettled =
        message.discovered > 0 && message.ready + message.failed >= message.discovered;
      if (allSettled) {
        clearTimeout(completeTimer);
        const failedText = message.failed > 0 ? `，${message.failed} 句失败` : "";
        setStatus(`✓ 句法解析完成${failedText}`, "running");
        completeTimer = setTimeout(hideStatus, 2500);
      } else {
        const failedText = message.failed > 0 ? `，${message.failed} 句失败` : "";
        setStatus(`句法学习：${message.ready}/${message.discovered} 句${failedText}`, "running");
      }
      return;
    }
    case "CORE_STREAM":
      // 流式分片：不计数；卡片已出现，把「解析中」标记从原文块移到卡片上。
      markBlockActive(message.blockId);
      break;
    case "CORE_RESULT":
      bumpReturned(1);
      settleBlock(message.blockId, false);
      break;
    case "CORE_ERROR":
      bumpReturned(1);
      settleBlock(message.blockId, true);
      break;
    case "RESTORE_ALL":
      returnedCount = 0;
      clearAllActive();
      hideStatus();
      // 清卡是「我方主动 restore」，不是官方 updateDom 重渲染：把「有卡片」基线复位，
      // 否则 renderer.restoreAll() 删除卡片这个 DOM 变更会让 MutationObserver 的
      // trackPreviewRendered() 看到「卡片从有到无」误判成 PREVIEW_RENDERED → Kotlin
      // 换代重扫 → rescan() 又亮出「正在解析」进度浮层（停止后进度重现的回归）。
      // 复位要赶在 MutationObserver 微任务回调之前（同步、同一 JS task 内即可满足）。
      previewHadCards = false;
      break;
    case "CHAT_STREAM":
    case "CHAT_RESULT":
    case "CHAT_ERROR":
      // 追问对话三件套：generation 已在 parseHostMessage 顶部等值过滤，这里**原样**转发
      // 给面板缝——conversationId 路由（第二道防线）与 REQUEST_CANCELLED 之类前缀的
      // 中性化渲染都是 Task 5 面板的职责，接线层不得改写消息。
      chatPanel?.handleHostMessage(message);
      return;
    case "FEEDBACK_ERROR":
      // F2 纠正失败：generation 已在 parseHostMessage 顶部等值过滤；错误就地转进输入行
      // （卡片不动）是 renderer 的职责，这里显式转发后 return——不落回底部对
      // renderer.handleHostMessage 的统一调用（那里虽有镜像 case，双跑会重复消费）。
      s.renderer.renderFeedbackError(message.sentenceId, message.message);
      return;
    case "TTS_ERROR":
      // 朗读失败:复位该句按下态 + 状态浮层明示原因(「未安装语音命令」类降级必须
      // 可见,不留点了没反应的死按钮假象);generation 等值门已在 parseHostMessage 顶部把关。
      s.renderer.speakFailed(message.sentenceId);
      flashStatus(message.message);
      return;
    default:
      break;
  }
  s.renderer.handleHostMessage(message);
}

// 重试按钮的补充通道:任何带 data-english-syntax-retry 且带 data-sentence-id
// 的按钮都按 RETRY_SENTENCE 上报。renderer 内部的重试走它自己的监听,不冲突。
document.addEventListener("click", (event) => {
  const target = event.target;
  if (!(target instanceof Element) || state === null) return;
  const retry = target.closest("[data-english-syntax-retry]");
  if (retry === null) return;
  const sentenceId = retry.getAttribute("data-sentence-id");
  if (sentenceId === null) return;
  postToHost({
    version: BRIDGE_VERSION,
    type: "RETRY_SENTENCE",
    previewId: state.previewId,
    generation: state.generation,
    sentenceId,
  });
});

// —— 追问对话接线缝：chat-panel 经 setChatPanel 注册（图标按钮由 render.ts
//    派发 CHAT_ASK_REQUEST_EVENT，这里在 document 级接住；照 DETAIL_REQUEST 走构造回调
//    的既有模式。生产由下方 installChatPanel() 在模块载入时自动注册，seam 保留是为了
//    可后替换——测试在 setChatPanel(null) 后能验证「无面板时点击无害」一类边界）。 ——

/** CHAT_* 三条 host 消息（generation 已在 parseHostMessage 过滤）；面板按 conversationId 二次把关。 */
export type ChatHostMessage = ChatStreamHostMessage | ChatResultHostMessage | ChatErrorHostMessage;

/** 图标点击的锚点：鼠标取真实坐标，键盘激活回落按钮 rect 右下（render.ts 点击处计算）。 */
export interface ChatAnchor {
  x: number;
  y: number;
}

/**
 * 打开面板的请求：conversationId 由本模块铸好（`${previewId}:chat:${n}`，n 为模块级计数器，
 * 与面板解耦、open 时传入）。面板存下它即可路由迟到的 CHAT_* 消息（generation 过滤之后的
 * 第二道防线）。summary 为锚定句摘要（renderer.sentenceText 截断），面板标题栏显示。
 */
export interface ChatOpenRequest {
  conversationId: string;
  sentenceId: string;
  summary: string;
  anchor: ChatAnchor;
}

/**
 * 面板 submit 的载荷：conversationId/sentenceId 用 open 时传入的那份，history 取面板
 * currentConversation()（不含悬空的当轮 user 提问），question 即提交文本。
 */
export interface ChatAskInput {
  conversationId: string;
  sentenceId: string;
  question: string;
  history: ChatTurn[];
}

/** 追问面板要实现的最小接口（图标点击与 CHAT_* host 消息到达时被调用）。 */
export interface ChatPanelSeam {
  open(request: ChatOpenRequest): void;
  handleHostMessage(message: ChatHostMessage): void;
  /**
   * 当前会话的**未裁剪快照**:关闭/换句时 bootstrap 停靠用(重开恢复的显示保真;
   * 请求视图照旧走面板自身的裁剪)。无会话时 null。
   */
  activeConversation(): { sentenceId: string; history: ChatTurn[] } | null;
  /** 重开恢复:把停靠的历史画回面板(新 conversationId 已由 open 带入)。 */
  restoreHistory(history: readonly ChatTurn[]): void;
}

let chatPanel: ChatPanelSeam | null = null;

/**
 * 注册/注销追问面板。生产由 installChatPanel() 在模块载入时自动注册（面板随 bootstrap
 * 常驻）；null = 拆除，供测试隔离，拆除后可再调 installChatPanel() 恢复。
 */
export function setChatPanel(panel: ChatPanelSeam | null): void {
  chatPanel = panel;
}

/** conversationId 计数器：模块级持有、单调递增，跨代次不重置（id 含 previewId 仍唯一）。 */
let chatConversationCounter = 0;

/**
 * 按句停靠的追问会话上限(LRU):纯内存态防失控的启发式,超出逐出最久未停靠句。
 */
const MAX_STORED_CHAT_CONVERSATIONS = 8;

/**
 * 按句停靠的追问会话(重开恢复,2026-11-25 spec):快照是面板原始未裁剪历史;LRU 上限
 * 8 句;换代整体清空(会话死了恢复无意义)。停靠经 seam(chatPanel)读当前会话——测试
 * 装着假面板缝时快照为 null,停靠天然 no-op,不会把真面板的残留状态串进测试。
 */
const chatConversations = new Map<string, ChatTurn[]>();

/** 停靠当前活跃会话:空会话不入册;重插刷新 LRU 热度,超上限逐出最旧条目。返回本次
 * 停靠的快照(未停靠为 null)——图标点击用它判「重按同句取面板当前历史」。 */
function parkChatConversation(): { sentenceId: string; history: ChatTurn[] } | null {
  const active = chatPanel?.activeConversation();
  if (active === null || active === undefined) return null;
  if (active.history.length === 0) return null;
  chatConversations.delete(active.sentenceId);
  chatConversations.set(active.sentenceId, active.history);
  while (chatConversations.size > MAX_STORED_CHAT_CONVERSATIONS) {
    const oldest = chatConversations.keys().next().value;
    if (oldest === undefined) break;
    chatConversations.delete(oldest);
  }
  return { sentenceId: active.sentenceId, history: active.history };
}

// —— 面板实装：单例 + submit 接线（Chrome 端 session-controller.openChat/askChat
//    的 web 侧对应物;面板对象常驻、host 惰性挂载,换句 open 重置会话）。 ——

/** 面板单例（构造不挂载,首次 open 才上 DOM）;installChatPanel 里接线并注册 seam。 */
let chatPanelInstance: ChatPanel | null = null;

/** 当前锚定句（open 时记下,submit 时作 CHAT_ASK 的 sentenceId）;换代随面板一起作废。 */
let chatSentenceId: string | null = null;

/**
 * 面板 submit → 先落用户轮与 pending 回答轮，再经 sendChatAsk 构造发送 CHAT_ASK。
 * history 取面板 currentConversation()（已裁剪、不含本轮悬空 user 轮）；两 turn 的
 * 落账时序与 Chrome 端 askChat 一致。sendChatAsk 拒发（无状态/超限）时给面板终态，
 * 别让输入框永久卡在禁用态。
 */
function submitChatQuestion(question: string): void {
  const panel = chatPanelInstance;
  if (panel === null) return;
  const conversation = panel.currentConversation();
  if (conversation === null || chatSentenceId === null) return;
  panel.appendUserTurn(question);
  panel.beginAssistantTurn(conversation.conversationId);
  const sent = sendChatAsk({
    conversationId: conversation.conversationId,
    sentenceId: chatSentenceId,
    question,
    history: conversation.history,
  });
  if (!sent) {
    panel.failAssistantTurn(conversation.conversationId, "发送失败：预览会话尚未就绪，请重新打开追问面板");
  }
}

/**
 * 实例化并注册追问面板（幂等：单例只建一次，重复调用只重新注册 seam）。模块载入时
 * 自调一次——生产上面板随 bootstrap 常驻;测试在 setChatPanel(null) 后可再调恢复。
 */
export function installChatPanel(): ChatPanel {
  if (chatPanelInstance === null) {
    chatPanelInstance = new ChatPanel();
    chatPanelInstance.onSubmit = submitChatQuestion;
    // 关闭浮层 = 快照停靠(dispose 清态前触发):同句重开走恢复。
    chatPanelInstance.onClose = parkChatConversation;
    // 「新对话」:显式丢弃(连停靠条目一起,别让重开把刚扔掉的对话带回来)后换新 id
    // 重开;不带锚点,位置保持。
    chatPanelInstance.onNewConversation = () => {
      const s = state;
      const sentenceId = chatSentenceId;
      if (s === null || sentenceId === null) return;
      chatConversations.delete(sentenceId);
      chatConversationCounter += 1;
      chatPanelInstance!.open({
        conversationId: `${s.previewId}:chat:${chatConversationCounter}`,
        sentenceId,
        summary: s.renderer.sentenceText(sentenceId).slice(0, 40),
      });
    };
  }
  setChatPanel(chatPanelInstance);
  return chatPanelInstance;
}
installChatPanel();

/**
 * 面板 submit → 构造并发送 CHAT_ASK。图标点击时**绝不下发**这条消息——那时还没有合法
 * question，Kotlin 侧 parseChatAsk（trim 后 1..2000 + 白名单键集）会直接拒收。history 只做
 * 最浅的防呆（收敛到 {role, content} 键集 + 取最近 6 项）；按字符裁剪是面板职责，硬门在 Kotlin。
 *
 * 段落级上下文（2026-11-28 spec）：current = 本句所在块元素（renderer 访问器定位，
 * 不做 sentenceId 反解），候选集每次现走查（`collectContextBlocks` 只读零副作用，
 * 已注册/已挂卡的原段照常收录），邻段按文档序 ±1，封顶截断由 `chat-surroundings`
 * 的纯函数完成（Chrome 端逐函数镜像）。renderer 找不到本句元素（未注册句）时
 * **省略 surroundings 键**——空对象过不了 Kotlin 桥门的「至少一键在场」，宁可
 * 无上下文也不发错的段（优雅降级）。
 */
export function sendChatAsk(input: ChatAskInput): boolean {
  const s = state;
  if (s === null || s.previewId === "") return false;
  const question = input.question.trim();
  if (question.length === 0 || question.length > MAX_CHAT_QUESTION_CHARACTERS) return false;
  // current 与候选集（renderer 找不到本句元素 → 不带 surroundings 键）。
  const currentEl = s.renderer.sentenceBlockElement(input.sentenceId);
  const candidates = collectContextBlocks(document.body);
  // 候选集找不到时（如本段没过走查门：快捷键解析的短段）合成一份——current 并入
  // 排序后仍取得到真实邻段（Chrome 端 documentOrderedNeighbors 同款语义）。
  const current = currentEl === null ? null
    : candidates.find((c) => c.element === currentEl)
      ?? { element: currentEl, text: (currentEl.textContent ?? "").trim() };
  const neighbors = current === null ? undefined : documentOrderedNeighbors(candidates, current);
  const surroundings = current === null ? undefined : buildChatSurroundings({
    neighbors: { before: neighbors?.before?.text, after: neighbors?.after?.text },
    currentText: current.text,
    anchorText: s.renderer.sentenceText(input.sentenceId),
  });
  postToHost({
    version: BRIDGE_VERSION,
    type: "CHAT_ASK",
    previewId: s.previewId,
    generation: s.generation,
    conversationId: input.conversationId,
    sentenceId: input.sentenceId,
    history: input.history
      .slice(-MAX_CHAT_HISTORY_TURNS)
      .map((turn) => ({ role: turn.role, content: turn.content })),
    question,
    // undefined 时省略键（不发 surroundings: {}）。
    ...(surroundings === undefined ? {} : { surroundings }),
  });
  return true;
}

// 图标点击：只开面板（锚点 + 锚定句摘要 + 新铸的 conversationId），不发任何桥消息。
// 重开恢复(2026-11-25 spec):先停靠当前活跃会话,同句有停靠记录则恢复历史、无则新
// 会话;conversationId 每次新铸——恢复的是内容不是 id,旧轮迟到事件照旧被守卫丢弃。
document.addEventListener(CHAT_ASK_REQUEST_EVENT, (event) => {
  if (state === null || state.previewId === "") return;
  // 事件可能被页面脚本伪造：载荷按 unknown 复核形状，锚点只收两个数字。
  const detail: unknown = (event as CustomEvent).detail;
  if (typeof detail !== "object" || detail === null) return;
  const { sentenceId, anchor } = detail as { sentenceId?: unknown; anchor?: { x?: unknown; y?: unknown } };
  if (typeof sentenceId !== "string" || sentenceId === "") return;
  if (typeof anchor?.x !== "number" || typeof anchor?.y !== "number") return;
  const panel = chatPanel;
  if (panel === null) return;
  // lookup 先于 park:LRU 满载时 park(当前活跃句入册)会逐出最旧条目——若目标句
  // 恰是它,「先停再查」会把用户想恢复的对话逐掉,静默变空会话。同句重按则要取
  // **面板当前**的快照(park 刚写进 store 的那份),不能取 store 里的旧份。
  let stored = chatConversations.get(sentenceId);
  const parked = parkChatConversation();
  if (parked !== null && parked.sentenceId === sentenceId) {
    stored = parked.history;
  }
  chatConversationCounter += 1;
  // 摘要取 renderer 按 token 重建的句原文（面板标题栏显示,Chrome 端 controller 同款
  // slice(0, 40)）——图标只在 core 成功句上渲染,句子必然已注册。
  chatSentenceId = sentenceId;
  panel.open({
    conversationId: `${state.previewId}:chat:${chatConversationCounter}`,
    sentenceId,
    summary: state.renderer.sentenceText(sentenceId).slice(0, 40),
    anchor: { x: anchor.x, y: anchor.y },
  });
  if (stored !== undefined) panel.restoreHistory(stored);
});

// F2 纠正按钮的 document 级委托（chat 图标同款先例）：失败行「纠正」按钮只派发
// CORRECTION_OPEN_EVENT，这里接住并回调 renderer.openCorrection 开内联输入行。点击
// 本身不发桥消息——FEEDBACK_REQUEST 只由输入行的提交驱动（那时才有合法 feedback）。
document.addEventListener(CORRECTION_OPEN_EVENT, (event) => {
  const s = state;
  if (s === null) return;
  // 事件可能被页面脚本伪造：载荷按 unknown 复核形状（chat-request 监听同款）。
  const detail: unknown = (event as CustomEvent).detail;
  if (typeof detail !== "object" || detail === null) return;
  const { sentenceId } = detail as { sentenceId?: unknown };
  if (typeof sentenceId !== "string" || sentenceId === "") return;
  s.renderer.openCorrection(sentenceId);
});

// 焦点在 JCEF 预览里时 IDEA Action 可能收不到按键（取决于 JCEF 是否跑在离屏渲染模式），
// 预览页自己兜住。修饰键逐位相等，避免 Alt+Shift+T 误触发绑定为 Alt+T 的入口。
document.addEventListener("keydown", (event) => {
  const bound = hotkey;
  if (bound === null) return;
  if (
    event.code !== bound.code ||
    event.altKey !== bound.altKey ||
    event.ctrlKey !== bound.ctrlKey ||
    event.shiftKey !== bound.shiftKey ||
    event.metaKey !== bound.metaKey
  ) {
    return;
  }
  event.preventDefault();
  parseHoveredBlock();
});

const w = window as unknown as Record<string, unknown>;
w.__englishSyntaxInitialize = initialize;
w.__englishSyntaxReload = reload;
w.__englishSyntaxScrollTo = scrollTo;
w.__englishSyntaxMessage = handleHostMessage;
// 深色主题开关：Kotlin 检测当前 IDEA 主题明暗后注入，角色字色据此选浅/深色板。
w.__englishSyntaxSetTheme = setDarkMode;
// 快捷键按段解析：Kotlin 的 Action 通道与本页 keydown 兼底通道共用这个入口。
w.__englishSyntaxParseHoveredBlock = parseHoveredBlock;
// Binding may finish out of order or never finish. Never retarget a stale gesture to the live cursor.
const hoverTargets = new Map<string, WeakRef<Element> | null>();
w.__englishSyntaxCaptureHover = (id: string, target = deepestHovered(document)) => {
  if (hoverTargets.size >= 16) hoverTargets.delete(hoverTargets.keys().next().value!);
  hoverTargets.set(id, target === null ? null : new WeakRef(target));
};
w.__englishSyntaxConsumeHover = (id: string) => {
  const ref = hoverTargets.get(id);
  hoverTargets.delete(id);
  const element = ref?.deref();
  if (ref === null) parseHoveredBlock(null);
  else if (element?.isConnected && element.ownerDocument === document) parseHoveredBlock(element);
};
w.__englishSyntaxSetHotkey = setHotkey;
