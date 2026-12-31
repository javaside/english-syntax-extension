/**
 * 预览页句法卡片渲染：可逆替换、流式暂定卡、详解面板。
 *
 * 结构与视觉对齐 Chrome 端 `learning-block.ts`：
 * 三行组件（角色标签/英文原文/中文译文，居中网格 + baseline 组对齐）、
 * 按角色着色的细下划线、标点沉入行底、详解面板为「标注行 + ①角色：解释列表 +
 * 语法点 + 整体说明」、失败句保留原文 + 重试按钮。
 * 模型文本一律 textContent；旧 generation 的消息在入口处丢弃。
 */

import { MAX_FEEDBACK_CHARACTERS, type HostMessage } from "./bridge";
import { circledNumber, roleColor, roleLabel, structureColor } from "./roles";

const HIDDEN_ATTRIBUTE = "data-english-syntax-hidden";
const CARD_TAG = "div";
const CARD_ATTRIBUTE = "data-english-syntax-card";

/**
 * 句子在卡片里的排列顺序 = 原文出现顺序（源序），而不是消息到达顺序。
 * sentenceId 由 Kotlin 权威生成，形如 `s-{blockId}-{index}`，index（最后一个连字符之后
 * 的数字）就是该句在块内的源序下标。流式分片按模型输出到达，可能先吐后半句——
 * #blockSentenceOrder 若按到达顺序累积，final 卡片就会照此错排（英文和原文对不上）。
 * 渲染前按 index 数值升序重排，无论分片/结果乱序与否都恢复源序（chrome 端
 * setExpectedSentenceIds 同语义，这里直接从 sentenceId 推断，无需宿主额外传序）。
 */
function bySourceOrder(sentenceIdA: string, sentenceIdB: string): number {
  const indexOf = (id: string) => {
    // 生产：s-{blockId}-{index} → 末尾 index；也兼容 s1/s2（测试）这类裸编号。
    const match = /(\d+)$/.exec(id);
    return match === null ? Number.MAX_SAFE_INTEGER : Number(match[1]!);
  };
  return indexOf(sentenceIdA) - indexOf(sentenceIdB);
}

interface BlockRecord {
  blockId: string;
  element: HTMLElement;
  card: HTMLElement | null;
  sentences: Map<string, SentenceRecord>;
}

interface SentenceRecord {
  analysis: CorePayload | null;
  provisional: ComponentPayload[] | null;
  tokens: TokenPayload[];
  failed: boolean;
  /**
   * 失败文案（friendlyErrorMessage 的结果）存进 record：失败行此前只在触发帧
   * （errorSentenceId 匹配）渲染，兄弟句的 CORE_RESULT 一到就整块重画，失败句变
   * 成空 section——原文隐藏、译文没有、重试/纠正按钮全丢（Chrome 端从会话状态
   * 渲染失败行，重画不丢）。任何重画都从这份持久状态渲染。
   */
  failureMessage: string | null;
  /**
   * F2：「曾有已核实 core」标志。`renderCoreError` 会把 analysis 置 null——详解失败
   * （A9 quirk）正是这样把成功句打成失败行的，但 Kotlin 侧 record.core 仍在，纠正
   * 以它为底稿。标志必须在置 null **前**捕获，失败行的「纠正」按钮据此保留；
   * 全新 core 失败句从未有过核实划分，不设纠正入口。
   */
  hadCore: boolean;
  /** 最近一次失败的错误码:INVALID_MODEL_OUTPUT 的失败行不给「纠正」入口(格式错误无从纠正)。 */
  failureCode?: string;
}

interface TokenPayload {
  id: number;
  text: string;
  leadingWhitespace: string;
  punctuation: boolean;
}

interface CorePayload {
  sentenceId: string;
  components: ComponentPayload[];
}

interface ComponentPayload {
  startToken: number;
  endToken: number;
  role: string;
  translation: string;
  /** Kotlin 侧按 token 区间回填的英文原文；缺失时英文行为空。 */
  text?: string;
}

interface DetailPayload {
  sentenceId: string;
  focus: { startToken: number; endToken: number };
  structures: Array<{
    startToken: number;
    endToken: number;
    role: string;
    explanation: string;
    translation?: string;
  }>;
  grammarPoints: string[];
  explanation: string;
}

export type DetailRequestHandler = (
  sentenceId: string,
  focusStart: number,
  focusEnd: number,
) => void;

/** F2 纠正提交回调：feedback 已 trim 且 1..MAX_FEEDBACK_CHARACTERS（构造方负责发桥消息）。 */
export type FeedbackRequestHandler = (sentenceId: string, feedback: string) => void;

/** 朗读回调（构造方负责发桥消息）：text 为最终朗读文本；stop 停止当前朗读。 */
export interface TtsRequestHandlers {
  speak: (sentenceId: string, text: string) => void;
  stop: () => void;
}

/** 朗读按钮文本上限（与桥门 MAX_TTS_TEXT_CHARACTERS 同源）：超长的句子不挂喇叭。 */
const MAX_SPEAK_TEXT_CHARACTERS = 2000;

/** 句头/面板条目朗读按钮的喇叭图标（Chrome 端 SPEAKER_ICON 同款形状）。 */
const SPEAKER_ICON =
  '<svg viewBox="0 0 16 16" width="14" height="14" aria-hidden="true" focusable="false">' +
  '<path d="M8.5 2.9 4.8 5.7H2.9a.9.9 0 0 0-.9.9v2.8a.9.9 0 0 0 .9.9h1.9l3.7 2.8a.55.55 0 0 0 .9-.44V3.34a.55.55 0 0 0-.9-.44z" ' +
  'fill="none" stroke="currentColor" stroke-width="1.4" stroke-linejoin="round"/>' +
  '<path d="M11.4 5.6a3.4 3.4 0 0 1 0 4.8" fill="none" stroke="currentColor" stroke-width="1.4" stroke-linecap="round"/>' +
  "</svg>";

/**
 * 失败行「纠正」按钮派发的 DOM 事件名（冒泡 + composed；bootstrap-entry 在 document
 * 级接住并回调 openCorrection——CHAT_ASK_REQUEST_EVENT 同款委托先例）。点击**不发**
 * FEEDBACK_REQUEST——那时还没有合法 feedback，提交只能由输入行驱动。
 */
export const CORRECTION_OPEN_EVENT = "english-syntax-correction-open";

/** #createCorrectionButton 点击事件的载荷。 */
export interface CorrectionOpenDetail {
  sentenceId: string;
}

/**
 * 句头追问按钮派发的 DOM 事件名（冒泡 + composed；bootstrap-entry 在 document 级接住，
 * 是 retry 按钮同级的事件委托先例）。点击**不发** CHAT_ASK——那时还没有合法 question。
 */
export const CHAT_ASK_REQUEST_EVENT = "english-syntax-chat-request";

/** #createChatAsk 点击事件的载荷：anchor 为鼠标坐标；键盘激活（Enter/Space）的 click
 *  坐标是 0，回落到按钮 rect 右下角——键盘用户同样得到按钮旁弹出的面板。 */
export interface ChatAskRequestDetail {
  sentenceId: string;
  anchor: { x: number; y: number };
}

/**
 * 句头追问入口的聊天气泡图标（描边 + 三个点，输入指示语义）。内联 SVG、currentColor
 * 描边——跟随句子文字颜色，明暗主题零适配；aria-hidden 让屏幕阅读器只念按钮的
 * aria-label「追问这句」（Chrome 端 CHAT_ASK_ICON 同款）。
 */
const CHAT_ASK_ICON =
  '<svg viewBox="0 0 16 16" width="14" height="14" aria-hidden="true" focusable="false">' +
  '<path d="M2.5 3h11a1 1 0 0 1 1 1v6a1 1 0 0 1-1 1H8.4l-3.2 2.6a.5.5 0 0 1-.8-.4V11h-1.9a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1z" ' +
  'fill="none" stroke="currentColor" stroke-width="1.4" stroke-linejoin="round"/>' +
  '<circle cx="5.4" cy="7" r="0.95" fill="currentColor"/>' +
  '<circle cx="8" cy="7" r="0.95" fill="currentColor"/>' +
  '<circle cx="10.6" cy="7" r="0.95" fill="currentColor"/>' +
  "</svg>";

// 16em 封顶按译文字号约等于 16 个汉字；超过则改用铺开模式（Chrome 端同款）。
const WIDE_TRANSLATION_MIN_CHARS = 17;

// 小参数本地模型偶尔把英文原文回填进 translation 字段。与英文等值的「译文」
// 没有信息量，视为无译文，退回两行展示（Chrome 端同款）。
function isEchoTranslation(translation: string, english: string): boolean {
  const normalize = (value: string) => value.toLowerCase().replace(/\s+/gu, " ").trim();
  return normalize(translation) === normalize(english);
}

// 模型错误码 → 用户可读文案。Kotlin 侧 error.message 可能带着模型原始 JSON
// （如余额不足 `{"error":{"message":"Insufficient Balance",...}}`），
// 直接上屏既看不懂又泄露内部信息——这里按 code 出友好文案，原始 message 只留日志。
const ERROR_TEXT: Readonly<Record<string, string>> = {
  AUTH_FAILED: "无法验证学习服务，请检查账号或自配模型设置",
  MODEL_NOT_FOUND: "找不到配置的模型，请检查模型名和服务地址",
  RATE_LIMITED: "学习服务繁忙，请稍后重试",
  NETWORK_ERROR: "无法连接学习服务，请检查网络后重试",
  REQUEST_TIMEOUT: "等待时间过长，请稍后重试",
  INVALID_MODEL_OUTPUT: "暂时无法解析这句话，请重试",
  SENTENCE_TOO_LONG: "句子过长，超出单次解析长度上限",
  REQUEST_CANCELLED: "请求已取消",
  CONFIG_MISSING: "学习服务尚未就绪，请打开设置确认当前服务",
  DETAIL_FAILED: "详解解析失败",
};

const OFFICIAL_ERRORS = new Set([
  "官方服务未开通或已暂停，请在学习服务设置中查看状态",
  "官方服务尚未开通",
  "官方服务已暂停",
  "今日积分不足，请在账号与用量中查看重置时间",
  "官方服务连接失败，请检查网络和学习服务设置",
  "官方请求中断，可能已扣费，请确认余额后手动重试",
  "请前往官网账号页确认数据处理",
  "请重新登录官方账号",
  "官方额度不足或请求受限，请查看剩余积分及重置时间",
  "请升级插件后重试",
  "官方请求过长，请缩短输入",
]);

function friendlyErrorMessage(code: string, fallback: string): string {
  if (OFFICIAL_ERRORS.has(fallback)) return fallback;
  // F1：仅 INVALID_MODEL_OUTPUT 且桥上 message 非空时显示原始校验 summary——真实
  // validator 摘要（"path: message"）正是 Chrome 侧逐句失败文案的形态，Kotlin 侧在
  // 构造 failures 的边界已按 profile 密钥脱敏；继续覆写成笼统文案会把排障刚需藏进
  // IDEA 日志。其余已知 code 照旧走 ERROR_TEXT：传输/鉴权类的 raw message 是
  // provider/HTTP 原文，上屏既看不懂又可能带内部信息——ERROR_TEXT 存在的理由。
  if (code === "INVALID_MODEL_OUTPUT" && fallback.trim() !== "") return fallback;
  return ERROR_TEXT[code] ?? `${code}：${fallback}`;
}

function createElement<K extends keyof HTMLElementTagNameMap>(
  owner: Document,
  name: K,
  className?: string,
  text?: string,
): HTMLElementTagNameMap[K] {
  const element = owner.createElement(name);
  if (className !== undefined) element.className = className;
  if (text !== undefined) element.textContent = text;
  return element;
}

function translationElement(owner: Document, className: string, text: string): HTMLSpanElement {
  const element = createElement(owner, "span", className, text);
  if ([...text].length >= WIDE_TRANSLATION_MIN_CHARS) {
    element.classList.add("english-syntax-translation-wide");
  }
  return element;
}

export class PreviewRenderer {
  readonly #blocks = new Map<string, BlockRecord>();
  readonly #sentences = new Map<string, { blockId: string; record: SentenceRecord }>();
  readonly #blockSentenceOrder = new Map<string, string[]>();
  #currentDetail: { sentenceId: string; focusStart: number; focusEnd: number } | null = null;
  /** 面板内下钻的返回栈:栈顶是「返回时可恢复」的父级详解。面板关闭即清空。 */
  #detailStack: DetailPayload[] = [];
  /** 当前面板已完整渲染的详解;loading/流式/失败行为 null(返回层级由栈表达)。 */
  #currentDetailPayload: DetailPayload | null = null;
  readonly #onDetailRequest: DetailRequestHandler;
  readonly #onFeedbackRequest: FeedbackRequestHandler;
  readonly #onTtsRequest: TtsRequestHandlers | undefined;
  /**
   * F2 内联纠正输入行的常驻状态。行 DOM 挂在卡片（或还原后的原文块）**之后**——
   * 不参与 #renderCard 的整卡重建（失败行自 #4 修复起从 record 持久状态渲染、重画
   * 不丢，但输入行的草稿/焦点仍随常驻 DOM 天然保留，不依赖整卡重建）。
   */
  #correction: {
    sentenceId: string;
    status: "editing" | "waiting" | "error";
    row: HTMLElement;
  } | null = null;

  constructor(
    onDetailRequest: DetailRequestHandler,
    onFeedbackRequest: FeedbackRequestHandler = () => {},
    onTtsRequest?: TtsRequestHandlers,
  ) {
    this.#onDetailRequest = onDetailRequest;
    this.#onFeedbackRequest = onFeedbackRequest;
    this.#onTtsRequest = onTtsRequest;
  }

  /**
   * 注册（或重新注册）一个块。**重新注册必须连旧句子一起丢掉**：`#sentences` 是
   * 全局映射，`#blocks` 里换了新 BlockRecord 而它还留着旧条目时，`#ensureSentence`
   * 会因「这句已存在」提前返回，新记录的 `sentences` 永远拿不到这一句——`#repaintBlock`
   * 于是算出 `hasContent=false` 并走 `#restoreBlock`，卡片一张都画不出来。
   *
   * 「停止并恢复原文 → 再点开始」正是这条路径：`initialize` 清空防重扫描注册表后
   * 重扫同一批元素，blockId 由元素上的 `data-english-syntax-block` 属性沿用，
   * sentenceId（`s-{blockId}-{index}`）也照旧复用，于是新旧条目精确相撞。
   * （官方 updateDom 重渲染不会撞：整个 body 被换掉，blockId 全部重新分配。）
   */
  registerBlock(blockId: string, element: HTMLElement): void {
    const previous = this.#blocks.get(blockId);
    if (previous !== undefined) {
      for (const sentenceId of previous.sentences.keys()) {
        // F2：纠正行随旧句子一起作废——换代重扫后 sentenceId 会复用，悬着的旧行
        // 不能落在新卡上（对不上新记录的核实质）。
        if (this.#correction?.sentenceId === sentenceId) this.#closeCorrection();
        this.#sentences.delete(sentenceId);
      }
    }
    this.#blocks.set(blockId, { blockId, element, card: null, sentences: new Map() });
    this.#blockSentenceOrder.set(blockId, []);
  }

  /** 宿主消息统一入口：旧 generation 已由 bridge 层过滤，这里按类型分发。 */
  handleHostMessage(message: HostMessage): void {
    switch (message.type) {
      case "CORE_STREAM":
        this.renderCoreStream(
          message.sentenceId,
          message.blockId,
          JSON.parse(message.componentsJson) as ComponentPayload[],
          JSON.parse(message.tokensJson ?? "[]") as TokenPayload[],
        );
        break;
      case "CORE_RESULT":
        this.renderCoreResult(
          message.sentenceId,
          message.blockId,
          JSON.parse(message.analysisJson) as CorePayload,
          JSON.parse(message.tokensJson ?? "[]") as TokenPayload[],
        );
        break;
      case "CORE_ERROR":
        this.renderCoreError(
          message.sentenceId,
          message.blockId,
          message.code,
          message.message,
          JSON.parse(message.tokensJson) as TokenPayload[],
        );
        break;
      case "DETAIL_STREAM":
      case "DETAIL_RESULT": {
        const payload = JSON.parse(
          message.type === "DETAIL_RESULT" ? message.analysisJson : message.structuresJson,
        ) as DetailPayload | Array<DetailPayload["structures"][number]>;
        if (message.type === "DETAIL_RESULT") {
          this.renderDetailResult(payload as DetailPayload);
        } else {
          this.renderDetailStream(
            message.sentenceId,
            message.focusStart,
            message.focusEnd,
            payload as DetailPayload["structures"],
          );
        }
        break;
      }
      case "RESTORE_ALL":
        this.restoreAll();
        break;
      case "FEEDBACK_ERROR":
        // F2 纠正失败：错误就地进输入行、卡片不动。bootstrap 的 switch 对 FEEDBACK_ERROR
        // 有显式转发 case（brief 钉死），这里是统一入口的镜像，两处不会对同一条消息
        // 双跑（bootstrap 转发后 return，不落回这里的调用方路径）。
        this.renderFeedbackError(message.sentenceId, message.message);
        break;
      default:
        break;
    }
  }

  renderCoreStream(
    sentenceId: string,
    blockId: string,
    components: ComponentPayload[],
    tokens: TokenPayload[] = [],
  ): void {
    this.#ensureSentence(blockId, sentenceId);
    const entry = this.#sentences.get(sentenceId);
    if (entry === undefined) return;
    entry.record.provisional = components;
    if (tokens.length > 0) entry.record.tokens = tokens;
    const order = this.#blockSentenceOrder.get(entry.blockId) ?? [];
    if (!order.includes(sentenceId)) order.push(sentenceId);
    this.#blockSentenceOrder.set(entry.blockId, order);
    this.#repaintBlock(entry.blockId);
  }

  renderCoreResult(
    sentenceId: string,
    blockId: string,
    analysis: CorePayload,
    tokens: TokenPayload[] = [],
  ): void {
    this.#ensureSentence(blockId, sentenceId);
    const entry = this.#sentences.get(sentenceId);
    if (entry === undefined) return;
    entry.record.analysis = analysis;
    entry.record.hadCore = true; // F2：核实划分到手，纠正入口自此有底稿。
    if (tokens.length > 0) entry.record.tokens = tokens;
    entry.record.provisional = null;
    entry.record.failed = false;
    entry.record.failureMessage = null;
    this.#sentences.set(sentenceId, entry);
    // F2：纠正成功的结果走既有重画；输入行随之移除（卡片已是最新划分）。
    if (this.#correction?.sentenceId === sentenceId) this.#closeCorrection();
    // 登记句子顺序并重画。
    const order = this.#blockSentenceOrder.get(entry.blockId) ?? [];
    if (!order.includes(sentenceId)) order.push(sentenceId);
    this.#blockSentenceOrder.set(entry.blockId, order);
    this.#repaintBlock(entry.blockId);
  }

  renderCoreError(
    sentenceId: string,
    blockId: string,
    code: string,
    message: string,
    tokens: TokenPayload[] = [],
  ): void {
    this.#ensureSentence(blockId, sentenceId);
    const entry = this.#sentences.get(sentenceId);
    if (entry === undefined) return;
    // F2：「曾有 core」在 analysis 置 null **前**捕获——详解失败（A9 quirk）正是
    // 这条路径把成功句打成失败行的，Kotlin 侧 record.core 仍在，「纠正」按钮据此保留。
    if (entry.record.analysis !== null) entry.record.hadCore = true;
    entry.record.failed = true;
    // 文案随 record 持久化（见 SentenceRecord.failureMessage 注释）：重画不传单帧
    // options，失败行在任何后续重画中都从这份状态渲染。
    entry.record.failureMessage = friendlyErrorMessage(code, message);
    entry.record.failureCode = code;
    entry.record.analysis = null;
    entry.record.provisional = null;
    // 失败行替代详解面板(下钻失败同款路径):面板生命周期结束,焦点与返回栈一并清空,
    // 晚到的 DETAIL_RESULT 也会因 #currentDetail 为 null 被丢弃。
    this.#currentDetail = null;
    this.#detailStack = [];
    this.#currentDetailPayload = null;
    if (tokens.length > 0) entry.record.tokens = tokens;
    const order = this.#blockSentenceOrder.get(entry.blockId) ?? [];
    if (!order.includes(sentenceId)) order.push(sentenceId);
    this.#blockSentenceOrder.set(entry.blockId, order);
    this.#repaintBlock(entry.blockId);
  }

  /**
   * 惰性注册句子：sentenceId 由 Kotlin 侧权威生成（s-{blockId}-{index}），
   * JS 端不做分句，CORE_* 消息首次到达时按消息里的 blockId 注册即可渲染。
   * 若 blockId 尚未 registerBlock（极端乱序），则忽略——下一轮 VISIBLE_BLOCKS 会补上。
   */
  #ensureSentence(blockId: string, sentenceId: string): void {
    if (this.#sentences.has(sentenceId)) return;
    const record = this.#blocks.get(blockId);
    if (record === undefined) return;
    record.sentences.set(sentenceId, {
      analysis: null,
      provisional: null,
      tokens: [],
      failed: false,
      failureMessage: null,
      hadCore: false,
    });
    this.#sentences.set(sentenceId, { blockId, record: record.sentences.get(sentenceId)! });
  }

  renderDetailStream(sentenceId: string, focusStart: number, focusEnd: number, structures: DetailPayload["structures"]): void {
    this.#showDetailPanel(sentenceId, structures, focusStart, focusEnd);
  }

  renderDetailResult(detail: DetailPayload): void {
    // payload 的登记在 #showDetailPanel 守卫**之后**(由它赋值):守卫丢弃的晚到响应
    // 不得污染 #currentDetailPayload,否则后续下钻会把陈旧层级压进返回栈。
    this.#showDetailPanel(detail.sentenceId, detail.structures, detail.focus.startToken, detail.focus.endToken, detail);
  }

  requestDetail(sentenceId: string, focusStart: number, focusEnd: number): void {
    this.#onDetailRequest(sentenceId, focusStart, focusEnd);
  }

  /**
   * F2：打开（或切换到）某句的内联纠正输入行。生产入口是失败行「纠正」按钮经
   * bootstrap 的 document 级委托（CORRECTION_OPEN_EVENT）；只有 `hadCore` 的句子
   * 可开——纠正是对已核实划分的一次性修正，全新 core 失败没有底稿。同时只保留
   * 一行（详解面板同款取舍），重复开同一句是 no-op（保留草稿）。
   */
  openCorrection(sentenceId: string): void {
    const entry = this.#sentences.get(sentenceId);
    if (entry === undefined || !entry.record.hadCore) return;
    if (this.#correction !== null) {
      if (this.#correction.sentenceId === sentenceId) return;
      this.#closeCorrection();
    }
    const record = this.#blocks.get(entry.blockId);
    if (record === undefined) return;
    const row = this.#createCorrectionRow(record.element.ownerDocument, sentenceId);
    this.#correction = { sentenceId, status: "editing", row };
    this.#placeCorrectionRow();
  }

  /**
   * F2 纠正失败：FEEDBACK_ERROR 的 message 就地显示在输入行（chat 面板 CHAT_ERROR
   * 同款形态；message 已是 Kotlin 侧 F1 口径——INVALID_MODEL_OUTPUT 带真实脱敏
   * summary），输入恢复、草稿保留、可重试。**绝不触碰句卡**：对 had-core 句做失败
   * 重画会把仍在 Kotlin 侧的核实划分抹掉（Kotlin 侧同样绝不自发 CORE_ERROR）。
   * generation 过滤在 bridge 层，这里按 sentenceId 关联到唯一打开的行，且只收
   * waiting 态（提交过）的错误——编辑中的迟到错误不覆盖新一轮输入。
   */
  renderFeedbackError(sentenceId: string, message: string): void {
    const correction = this.#correction;
    if (correction === null || correction.sentenceId !== sentenceId) return;
    if (correction.status !== "waiting") return;
    correction.status = "error";
    const row = correction.row;
    const input = row.querySelector<HTMLTextAreaElement>(".english-syntax-feedback-input");
    const submit = row.querySelector<HTMLButtonElement>(".english-syntax-feedback-submit");
    const cancel = row.querySelector<HTMLButtonElement>(".english-syntax-feedback-cancel");
    const error = row.querySelector<HTMLElement>(".english-syntax-feedback-error");
    if (input !== null) input.disabled = false;
    if (submit !== null) {
      submit.disabled = false;
      submit.textContent = "提交";
    }
    if (cancel !== null) cancel.disabled = false;
    if (error !== null) {
      error.textContent = message;
      error.hidden = false;
    }
  }

  /**
   * 点击成分后立即显示「加载中」占位面板（不等模型返回）。
   * 占位一出生就走 #anchorDetail 的行判定,和模型返回后那次落位用的是同一套规则——
   * 曾经占位图省事插在句尾(`sentence.after`),详解回来才精确锚定,于是面板先出现在整句
   * 之后、内容到了又跳到被点成分那一行,回归过一次的老毛病就是这个。
   */
  #showDetailLoading(sentenceId: string, focusStart: number, focusEnd: number): void {
    const entry = this.#sentences.get(sentenceId);
    if (entry == null) return;
    this.#closeAllDetailPanels();
    // 面板内下钻:父级详解压入返回栈——仅当目标是**同句**(真下钻);跨句新开时
    // 上一句的栈是孤儿,直接清空(Chrome 端 closeDetails 同款语义,「返回」是
    // 下钻的父级,不是跨句浏览历史)。loading/流式/错误态的 payload 是 null,
    // 层级不变。
    if (this.#currentDetailPayload !== null) {
      if (this.#currentDetailPayload.sentenceId === sentenceId) {
        this.#detailStack.push(this.#currentDetailPayload);
      } else {
        this.#detailStack = [];
      }
      this.#currentDetailPayload = null;
    }
    this.#currentDetail = { sentenceId, focusStart, focusEnd };
    const record = this.#blocks.get(entry.blockId);
    const card = record?.card;
    if (card == null) return;
    const sentence = card.querySelector<HTMLElement>(
      `.english-syntax-sentence[data-sentence-id="${sentenceId}"]`,
    );
    if (sentence == null) return;
    const panel = createElement(sentence.ownerDocument, "div", "english-syntax-detail english-syntax-detail-loading");
    panel.dataset.sentenceId = sentenceId;
    panel.textContent = "正在加载详解…";
    this.#anchorDetail(sentence, panel, focusStart, focusEnd);
  }

  #showDetailPanel(
    sentenceId: string,
    structures: DetailPayload["structures"],
    focusStart?: number,
    focusEnd?: number,
    detail?: DetailPayload,
  ): void {
    // focus 匹配守卫:#currentDetail 是面板当前等待/展示的区间(loading 时为等待中,
    // 返回后为父级区间,关闭/失败行后为 null)。晚到的旧响应(关闭后、返回后、跨句
    // 切换后)在这里失配被丢弃——不再重开面板或覆盖当前内容。
    const waiting = this.#currentDetail;
    const start = focusStart ?? detail?.focus.startToken;
    const end = focusEnd ?? detail?.focus.endToken;
    if (
      waiting === null ||
      waiting.sentenceId !== sentenceId ||
      start === undefined ||
      end === undefined ||
      waiting.focusStart !== start ||
      waiting.focusEnd !== end
    ) {
      return;
    }
    const entry = this.#sentences.get(sentenceId);
    if (entry == null) return;
    // 同时只保留一个详解面板：打开新的前先关掉所有已显示的（含加载占位），
    // 否则点击其他成分时旧面板不收起、页面越积越多（Chrome 端 setDetailLoading
    // 开头 closeDetails 同款语义）。
    this.#closeAllDetailPanels();
    this.#currentDetail = {
      sentenceId,
      focusStart: start,
      focusEnd: end,
    };
    // 守卫已放行,这里才是当前面板内容的权威登记点(流式不带 detail,payload 保持 null)。
    if (detail !== undefined) {
      this.#currentDetailPayload = detail;
    }
    this.#repaintBlock(entry.blockId, { detailStructures: structures, detail });
  }

  /** 关闭预览页里所有已打开的详解面板（含加载占位）,并摘掉句子上的块级标记。 */
  #closeAllDetailPanels(): void {
    for (const panel of document.querySelectorAll(".english-syntax-detail")) {
      panel.remove();
    }
    // 块级标记只在「面板插在句内」时才加(见 #anchorDetail)。面板撤了还留着它,句子就一直
    // 撑满整行,把本该与它共行的短句一直压在下一行。
    for (const marked of document.querySelectorAll(".english-syntax-has-detail")) {
      marked.classList.remove("english-syntax-has-detail");
    }
  }

  closeDetail(): void {
    if (this.#currentDetail === null) return;
    const entry = this.#sentences.get(this.#currentDetail.sentenceId);
    this.#currentDetail = null;
    // 句级关闭(点同句成分 toggle/换代):面板没了,返回栈就是孤儿,一并清空。
    this.#detailStack = [];
    this.#currentDetailPayload = null;
    if (entry != null) this.#repaintBlock(entry.blockId);
  }

  #repaintBlock(
    blockId: string,
    options: {
      detailStructures?: DetailPayload["structures"];
      detail?: DetailPayload;
    } = {},
  ): void {
    // 重画不携带详解(CORE_*/换代/还原)= 面板随整卡重建销毁——焦点、返回栈与当前
    // payload 一并清空,「面板不在 = 栈必空」;#showDetailLoading 不走重画,不受影响。
    if (options.detailStructures === undefined && options.detail === undefined) {
      this.#currentDetail = null;
      this.#detailStack = [];
      this.#currentDetailPayload = null;
    }
    const record = this.#blocks.get(blockId);
    if (record === undefined) return;
    const order = (this.#blockSentenceOrder.get(blockId) ?? []).slice().sort(bySourceOrder);
    const hasContent = order.some((id) => {
      const sentence = record.sentences.get(id);
      return (
        sentence !== undefined &&
        (sentence.analysis !== null || sentence.provisional !== null || sentence.failed)
      );
    });
    if (
      !hasContent &&
      options.detailStructures === undefined
    ) {
      this.#restoreBlock(record);
      // F2：卡片还原后纠正行改挂原文块之后——原句重新可见，行仍在它的正下方。
      this.#placeCorrectionRow();
      return;
    }
    if (record.card === null) {
      record.card = record.element.ownerDocument.createElement(CARD_TAG);
      record.card.setAttribute(CARD_ATTRIBUTE, "true");
      // bootstrap 的悬停快捷键从「停在卡片上」反查块(开关循环,2026-11-28 spec)。
      record.card.dataset.blockId = blockId;
      record.element.after(record.card);
    }
    record.element.setAttribute(HIDDEN_ATTRIBUTE, "true");
    this.#renderCard(record, order, options);
    // F2：整卡重建不动行（它在卡片外），重贴一次确保仍钉在卡片正后方。
    this.#placeCorrectionRow();
  }

  #renderCard(
    record: BlockRecord,
    order: string[],
    options: {
      detailStructures?: DetailPayload["structures"];
      detail?: DetailPayload;
    },
  ): void {
    const card = record.card!;
    const owner = record.element.ownerDocument;
    // 整卡重建：流式分片给的是累积列表，全量重画语义最简单。
    card.replaceChildren();
    const container = createElement(owner, "div", "english-syntax-sentences");
    for (const sentenceId of order) {
      const sentence = record.sentences.get(sentenceId);
      if (sentence === undefined) continue;
      const section = createElement(owner, "section", "english-syntax-sentence");
      section.dataset.sentenceId = sentenceId;
      const components = sentence.analysis?.components ?? sentence.provisional ?? [];
      if (sentence.failed) {
        // 失败句：原文 + 错误 + 重试（Chrome 端 sentence-failure 同款）。判据是 record
        // 的持久失败状态——任何重画（兄弟句 CORE_RESULT、详情开合、纠正成功后的邻居）
        // 都照常渲染，文案取 renderCoreError 存下的 friendlyErrorMessage 结果。
        const failure = createElement(owner, "div", "english-syntax-sentence-failure");
        failure.dataset.sentenceId = sentenceId;
        failure.append(
          createElement(owner, "span", "english-syntax-original", this.#originalText(sentenceId)),
          createElement(owner, "span", "english-syntax-error", sentence.failureMessage ?? "解析失败"),
        );
        failure.append(this.#createRetry(owner, sentenceId));
        // F2：曾有核实划分（如详解失败 quirk）的失败行加「纠正」入口——Kotlin 侧
        // record.core 仍在，纠正以它为底稿；全新 core 失败没有可纠正的划分，不设按钮。
        // INVALID_MODEL_OUTPUT 除外:格式错误的失败行用户没见过任何解析结果,无从
        // 「描述需要纠正的划分」(Chrome 端 2026-11-16 同款裁决,重试是唯一合理动作)。
        if (sentence.hadCore && sentence.failureCode !== "INVALID_MODEL_OUTPUT") {
          failure.append(this.#createCorrectionButton(owner, sentenceId));
        }
        container.append(failure);
        continue;
      }
      if (sentence.analysis !== null && components.length > 0) {
        // 句头「问」按钮（Chrome 端 sentenceElement.append(createChatAsk) 同款位置）：
        // 只有 core 成功句给追问入口——流式暂定卡的分析尚未核实，失败句没有已核实划分
        // 可讨论。整卡重建时随之重建，点击走 document 级事件委托（bootstrap 接手开面板）。
        section.append(this.#createChatAsk(owner, sentenceId));
        const speak = this.#createSpeakButton(owner, sentenceId, () => {
          const tokens = this.#sentences.get(sentenceId)?.record.tokens ?? [];
          return this.#tokensText(tokens, 0, tokens.length - 1);
        }, "朗读这句");
        if (speak !== null) section.append(speak);
      }
      const coordinateClauseTotal = components.filter(
        (component) => component.role === "COORDINATE_CLAUSE",
      ).length;
      let coordinateClauseIndex = 0;
      let nextToken = 0;
      let lastEnglish: HTMLElement | null = null;
      for (const component of components) {
        this.#appendPunctuation(lastEnglish ?? section, sentence.tokens, nextToken, component.startToken - 1);
        let label = roleLabel(component.role);
        if (component.role === "COORDINATE_CLAUSE" && coordinateClauseTotal >= 2) {
          coordinateClauseIndex += 1;
          label = `${label}${circledNumber(coordinateClauseIndex)}`;
        }
        const button = createElement(owner, "button", "english-syntax-component");
        button.type = "button";
        button.dataset.startToken = String(component.startToken);
        button.dataset.endToken = String(component.endToken);
        button.style.setProperty("--english-syntax-role-color", roleColor(component.role));
        const role = createElement(owner, "span", "english-syntax-role", label);
        const english = createElement(owner, "span", "english-syntax-english");
        english.textContent = component.text ?? "";
        button.append(role, english);
        if (!isEchoTranslation(component.translation, english.textContent ?? "")) {
          button.append(translationElement(owner, "english-syntax-translation", component.translation));
        }
        // cursor 逐元素生效：官方 Markdown 预览页对 span/body 有 cursor:text/default 之类
        // 的全局规则，stylesheet 的 cursor:pointer 无论如何都会被压过（连 !important 也不行）。
        // 唯有 JS 内联样式 + !important 是优先级最高、任何 stylesheet 都压不过的。
        button.style.setProperty("cursor", "pointer", "important");
        for (const child of button.querySelectorAll("*")) {
          child.style.setProperty("cursor", "pointer", "important");
        }
        button.addEventListener("click", () => {
          if (this.#currentDetail?.sentenceId === sentenceId) {
            this.closeDetail();
            return;
          }
          // 点击立即显示「加载中」占位（不等模型返回），消除「卡一下才显示」；
          // 后续 renderDetailStream / renderDetailResult 会精确锚定替换。
          this.#showDetailLoading(sentenceId, component.startToken, component.endToken);
          this.requestDetail(sentenceId, component.startToken, component.endToken);
        });
        section.append(button);
        lastEnglish = english;
        nextToken = component.endToken + 1;
      }
      this.#appendPunctuation(lastEnglish ?? section, sentence.tokens, nextToken, sentence.tokens.length - 1);
      if (sentence.analysis === null && sentence.provisional !== null) {
        section.classList.add("english-syntax-provisional");
      }
      container.append(section);
    }
    card.append(container);
    // 详解面板锚定：DOM 挂载后才有真实布局，行判定（Chrome 端 setDetailLoading 同款）
    // 需要 getBoundingClientRect——被点成分若不在视觉行末，面板插到该行末尾；
    // 否则插到句子之后。
    if (
      this.#currentDetail !== null &&
      (options.detailStructures !== undefined || options.detail !== undefined)
    ) {
      this.#placeDetailPanel(
        card,
        options.detailStructures ?? options.detail?.structures ?? [],
        options.detail,
      );
    }
  }

  /**
   * 详解面板落位:模型返回后整卡重建，把面板按行判定放回被点成分那一行下面。
   */
  #placeDetailPanel(
    card: HTMLElement,
    structures: DetailPayload["structures"],
    detail?: DetailPayload,
  ): void {
    const current = this.#currentDetail;
    if (current === null) return;
    const sentence = card.querySelector<HTMLElement>(
      `.english-syntax-sentence[data-sentence-id="${current.sentenceId}"]`,
    );
    if (sentence === null) return;
    // 完整渲染(detail 存在)的标注可下钻;流式分片(detail 缺席)是未校验输出,
    // 标注保持纯 span,点击只属于完整渲染(Chrome 端同款口径)。
    const panel = this.#renderDetailPanel(
      sentence.ownerDocument,
      structures,
      detail,
      detail === undefined ? undefined : current.sentenceId,
      current.focusStart,
      current.focusEnd,
    );
    this.#anchorDetail(sentence, panel, current.focusStart, current.focusEnd);
  }

  /**
   * 详解面板行锚定（与 Chrome 端 `learning-block.ts#setDetailLoading` 同一套判定）:
   * 面板落在**被点成分所在视觉行**的正下方,两种插法取决于那一行是不是整句最后一行:
   *  * 不是最后一行（长句折行）:插在句内、该行最后一个成分之后。这种句子已经占满栏宽、
   *    不可能与别的句子共行,所以让它变块级(english-syntax-has-detail)没有视觉代价。
   *  * 是最后一行:插到句外、**该视觉行最后一句之后**。短句常与邻句共行,只插在被点句正
   *    后方会把同行的邻句压到面板下面;这一支也绝不能加块级类,否则被点句自己撑满整行,
   *    同样把邻居挤走——两者的表现都是用户看到的「本来一行,点一下变两行」。
   * 行判定依赖真实布局,零尺寸环境（单测）退化为插在句子之后。
   */
  #anchorDetail(
    sentence: HTMLElement,
    panel: HTMLElement,
    focusStart: number,
    focusEnd: number,
  ): void {
    const component = sentence.querySelector<HTMLElement>(
      `.english-syntax-component[data-start-token="${focusStart}"][data-end-token="${focusEnd}"]`,
    );
    const clickedRect = component?.getBoundingClientRect();
    // 显式判断有没有真实布局：happy-dom 等零尺寸环境里所有矩形都是 0，靠数值比较
    // 会误判成「下面还有成分」而选错分支（Chrome 端同款守卫）。
    const hasLayout = clickedRect !== undefined && clickedRect.height > 0;
    const hasComponentBelow =
      hasLayout &&
      [...sentence.querySelectorAll<HTMLElement>(".english-syntax-component")].some(
        (other) => other.getBoundingClientRect().top >= clickedRect.bottom,
      );

    if (component !== null && hasComponentBelow) {
      const clickedBottom = clickedRect.bottom;
      let anchor: Element = component;
      for (let next = anchor.nextElementSibling; next !== null; next = next.nextElementSibling) {
        if (next.getBoundingClientRect().top >= clickedBottom) break;
        anchor = next;
      }
      sentence.classList.add("english-syntax-has-detail");
      anchor.after(panel);
      return;
    }

    sentence.classList.remove("english-syntax-has-detail");
    const sentenceBottom = sentence.getBoundingClientRect().bottom;
    let anchor: Element = sentence;
    for (let next = anchor.nextElementSibling; next !== null; next = next.nextElementSibling) {
      if (!next.classList.contains("english-syntax-sentence")) break;
      if (next.getBoundingClientRect().top >= sentenceBottom) break;
      anchor = next;
    }
    anchor.after(panel);
  }

  /** 详解面板：标注行（①角色 + 英文摘录）+ 解释列表 + 语法点 + 整体说明。
   * sentenceId 存在 = 完整渲染,标注是可下钻按钮;缺席 = 流式预览,纯 span。 */
  #renderDetailPanel(
    owner: Document,
    structures: DetailPayload["structures"],
    detail?: DetailPayload,
    sentenceId?: string,
    focusStart?: number,
    focusEnd?: number,
  ): HTMLElement {
    const panel = createElement(owner, "div", "english-syntax-detail");
    // 下钻中:顶部给「← 返回上级」,纯前端弹栈恢复,零桥消息、零网络。
    if (this.#detailStack.length > 0) {
      panel.append(this.#createDetailBack(owner));
    }
    // 面板焦点朗读:读当前详解区间(按 tokens 重建,尾标点省略);下钻/返回随重画换层级。
    if (sentenceId !== undefined && focusStart !== undefined && focusEnd !== undefined) {
      const tokens = this.#sentences.get(sentenceId)?.record.tokens ?? [];
      const focusSpeak = this.#createSpeakButton(
        owner,
        sentenceId,
        () => this.#tokensText(tokens, focusStart, focusEnd),
        "朗读所选成分",
      );
      if (focusSpeak !== null) panel.append(focusSpeak);
    }
    const annotations = createElement(owner, "div", "english-syntax-detail-annotations");
    for (const [index, structure] of structures.entries()) {
      const label = `${circledNumber(index + 1)} ${structure.role}`;
      const annotation = createElement<HTMLElement>(
        owner,
        sentenceId === undefined ? "span" : "button",
        "english-syntax-annotation",
      );
      if (annotation instanceof HTMLButtonElement && sentenceId !== undefined) {
        annotation.type = "button";
        const english = this.#structureText(structure);
        const hint = `查看「${english}」的详细解析`;
        annotation.setAttribute("aria-label", hint);
        annotation.title = hint;
        annotation.style.setProperty("cursor", "pointer", "important");
        const focusStart = structure.startToken;
        const focusEnd = structure.endToken;
        annotation.addEventListener("click", () => {
          this.#showDetailLoading(sentenceId, focusStart, focusEnd);
          this.requestDetail(sentenceId, focusStart, focusEnd);
        });
      }
      annotation.style.setProperty("--english-syntax-role-color", structureColor(structure.role));
      annotation.append(
        createElement(owner, "span", "english-syntax-annotation-role", label),
        createElement(owner, "span", "english-syntax-annotation-english", this.#structureText(structure)),
      );
      if (
        structure.translation !== undefined &&
        structure.translation.trim().length > 0
      ) {
        annotation.append(
          translationElement(owner, "english-syntax-annotation-translation", structure.translation),
        );
      }
      if (annotation instanceof HTMLButtonElement) {
        // 官方预览页的全局 cursor 规则连 !important 的 stylesheet 都压不过——子元素
        // 内联必须等全部 append 完成后做(component 按钮同款顺序,悬停标签文字也一致)。
        for (const child of annotation.querySelectorAll("*")) {
          child.style.setProperty("cursor", "pointer", "important");
        }
      }
      // wrapper 让朗读按钮与下钻标注成为兄弟(标注本身是 button,嵌套非法;Chrome 端
      // annotation-item 同款)。朗读只属于完整渲染——流式 structures 未校验。
      const item = createElement(owner, "div", "english-syntax-annotation-item");
      item.append(annotation);
      if (sentenceId !== undefined) {
        const english = this.#structureText(structure);
        const entrySpeak = this.#createSpeakButton(
          owner,
          sentenceId,
          () => (english.length > 0 && english.length <= 2000 ? english : undefined),
          "朗读所选成分",
        );
        if (entrySpeak !== null) item.append(entrySpeak);
      }
      annotations.append(item);
    }
    panel.append(annotations);
    for (const [index, structure] of structures.entries()) {
      const row = createElement(owner, "div", "english-syntax-detail-structure");
      const strong = createElement(owner, "strong", "english-syntax-detail-role");
      strong.textContent = `${circledNumber(index + 1)} ${structure.role}`;
      row.append(
        strong,
        owner.createTextNode("："),
        createElement(owner, "span", "english-syntax-detail-explanation", structure.explanation),
      );
      panel.append(row);
    }
    if (detail?.grammarPoints?.length) {
      panel.append(
        createElement(owner, "div", "english-syntax-grammar-points", detail.grammarPoints.join("、")),
      );
    }
    if (detail?.explanation) {
      panel.append(createElement(owner, "div", "english-syntax-detail-summary", detail.explanation));
    }
    return panel;
  }

  /** 「← 返回上级」:弹栈取父级,按既有面板路径重画,不派发任何请求(纯前端)。 */
  #createDetailBack(owner: Document): HTMLButtonElement {
    const back = createElement(owner, "button", "english-syntax-detail-back", "← 返回上级");
    back.type = "button";
    back.setAttribute("aria-label", "返回上级详解");
    // 与 component/annotation 按钮同款:官方预览页的 cursor 规则只能靠内联压过。
    back.style.setProperty("cursor", "pointer", "important");
    back.addEventListener("click", () => {
      const parent = this.#detailStack.pop();
      if (parent === undefined) {
        back.remove();
        return;
      }
      // 先把面板寻址改回父级区间(守卫按它放行);payload 由 #showDetailPanel 登记。
      this.#currentDetail = {
        sentenceId: parent.sentenceId,
        focusStart: parent.focus.startToken,
        focusEnd: parent.focus.endToken,
      };
      this.#showDetailPanel(
        parent.sentenceId,
        parent.structures,
        parent.focus.startToken,
        parent.focus.endToken,
        parent,
      );
    });
    return back;
  }

  #createRetry(owner: Document, sentenceId: string): HTMLButtonElement {
    const retry = createElement(owner, "button", "english-syntax-retry", "重新解析");
    retry.type = "button";
    retry.dataset.sentenceId = sentenceId;
    retry.dataset.englishSyntaxRetry = "";
    retry.addEventListener("click", () => {
      if (retry.disabled) return;
      retry.disabled = true;
      retry.textContent = "解析中…";
      // 失败句的重新解析走 RETRY_SENTENCE 通道（bootstrap-entry 的全局监听接手）。
    });
    return retry;
  }

  /**
   * F2 失败行的「纠正」按钮：点击只派发 CORRECTION_OPEN_EVENT（冒泡 + composed），
   * 不直接开行、不发桥消息——开行由 bootstrap 的 document 级委托回调 openCorrection
   * （CHAT_ASK_REQUEST_EVENT 同款先例）。视觉与「重新解析」同款（preview.css 分组选择器）。
   */
  #createCorrectionButton(owner: Document, sentenceId: string): HTMLButtonElement {
    const correct = createElement(owner, "button", "english-syntax-correct", "纠正");
    correct.type = "button";
    // cursor 内联 + !important：官方 Markdown 预览的全局规则会压过 stylesheet 的 cursor
    // （成分按钮同款坑，见 #renderCard 内注释）。
    correct.style.setProperty("cursor", "pointer", "important");
    correct.addEventListener("click", () => {
      correct.dispatchEvent(
        new CustomEvent<CorrectionOpenDetail>(CORRECTION_OPEN_EVENT, {
          bubbles: true,
          composed: true,
          detail: { sentenceId },
        }),
      );
    });
    return correct;
  }

  /** F2 内联纠正输入行：textarea（maxlength 与 Kotlin 门同值）+ 提交/取消 + 错误槽。 */
  #createCorrectionRow(owner: Document, sentenceId: string): HTMLElement {
    const row = createElement(owner, "div", "english-syntax-feedback");
    row.dataset.sentenceId = sentenceId;

    const input = owner.createElement("textarea");
    input.className = "english-syntax-feedback-input";
    input.setAttribute("maxlength", String(MAX_FEEDBACK_CHARACTERS));
    input.setAttribute("placeholder", "描述这句需要纠正的划分或译文…");
    input.setAttribute("aria-label", "纠正反馈");
    input.addEventListener("keydown", (event) => {
      // IME 组字中的 Enter 是选字确认，不是提交（chat composer 同款）。
      if (event.isComposing) return;
      if (event.key === "Enter" && !event.shiftKey) {
        event.preventDefault(); // Shift+Enter 走默认换行
        this.#submitCorrection();
      }
    });

    const submit = createElement(owner, "button", "english-syntax-feedback-submit", "提交");
    submit.type = "button";
    submit.style.setProperty("cursor", "pointer", "important");
    submit.addEventListener("click", () => this.#submitCorrection());

    const cancel = createElement(owner, "button", "english-syntax-feedback-cancel", "取消");
    cancel.type = "button";
    cancel.style.setProperty("cursor", "pointer", "important");
    cancel.addEventListener("click", () => this.#closeCorrection());

    const actions = createElement(owner, "div", "english-syntax-feedback-actions");
    actions.append(submit, cancel);

    const error = createElement(owner, "div", "english-syntax-feedback-error");
    error.hidden = true;

    row.append(input, actions, error);
    return row;
  }

  /**
   * F2 提交：trim 后 1..MAX_FEEDBACK_CHARACTERS 才发（Kotlin parse 门同口径），行整体
   * 进入禁用等待。上限守卫必须在进 waiting **前**拒绝——textarea maxlength 只是 UI
   * 缓冲（直接改 value 可绕过），若只靠 bootstrap 回调的静默 return 兜底，行已全禁用
   * 且永无 FEEDBACK_ERROR 回来，等于自己把自己锁死。
   */
  #submitCorrection(): void {
    const correction = this.#correction;
    if (correction === null || correction.status === "waiting") return;
    const row = correction.row;
    const input = row.querySelector<HTMLTextAreaElement>(".english-syntax-feedback-input");
    if (input === null) return;
    const feedback = input.value.trim();
    if (feedback.length === 0) return;
    if (feedback.length > MAX_FEEDBACK_CHARACTERS) return;
    correction.status = "waiting";
    const submit = row.querySelector<HTMLButtonElement>(".english-syntax-feedback-submit");
    const cancel = row.querySelector<HTMLButtonElement>(".english-syntax-feedback-cancel");
    const error = row.querySelector<HTMLElement>(".english-syntax-feedback-error");
    input.disabled = true;
    if (submit !== null) {
      submit.disabled = true;
      submit.textContent = "提交中…";
    }
    if (cancel !== null) cancel.disabled = true;
    if (error !== null) error.hidden = true; // 重试前先收起上一轮错误
    this.#onFeedbackRequest(correction.sentenceId, feedback);
  }

  /** F2：把纠正行钉在卡片（或还原后的原文块）正后方——整卡重建/还原都不会吞掉它。 */
  #placeCorrectionRow(): void {
    const correction = this.#correction;
    if (correction === null) return;
    const entry = this.#sentences.get(correction.sentenceId);
    const record = entry === undefined ? undefined : this.#blocks.get(entry.blockId);
    if (record === undefined) return;
    (record.card ?? record.element).after(correction.row);
  }

  #closeCorrection(): void {
    if (this.#correction === null) return;
    this.#correction.row.remove();
    this.#correction = null;
  }

  /**
   * 句头追问入口按钮（Chrome 端 #createChatAsk 同款）：无文字的聊天气泡图标，点击派发
   * CHAT_ASK_REQUEST_EVENT（冒泡 + composed）。锚点取真实点击坐标；键盘激活的 click
   * 坐标是 0，回落到按钮 rect 右下角。注意这里**不发**任何桥消息——开面板是 bootstrap
   * 侧回调的事，CHAT_ASK 要等面板 submit 才由合法 question 驱动。
   */
  #createChatAsk(owner: Document, sentenceId: string): HTMLButtonElement {
    const ask = createElement(owner, "button", "english-syntax-chat-ask");
    ask.type = "button";
    ask.setAttribute("aria-label", "追问这句");
    ask.title = "追问这句"; // 图标无文字，悬停提示承载可发现性
    ask.innerHTML = CHAT_ASK_ICON;
    // cursor 内联 + !important：官方 Markdown 预览的全局规则会压过 stylesheet 的 cursor
    // （成分按钮同款坑，见 #renderCard 内注释）。
    ask.style.setProperty("cursor", "pointer", "important");
    ask.addEventListener("click", (event) => {
      const rect = ask.getBoundingClientRect();
      const detail: ChatAskRequestDetail = {
        sentenceId,
        anchor: {
          x: event.clientX || rect.right,
          y: event.clientY || rect.bottom,
        },
      };
      ask.dispatchEvent(
        new CustomEvent<ChatAskRequestDetail>(CHAT_ASK_REQUEST_EVENT, {
          bubbles: true,
          composed: true,
          detail,
        }),
      );
    });
    return ask;
  }

  /**
   * 朗读按钮（Chrome 端 #createSpeakButton 同款语义）：无回调/文本缺失/超 2000 字符
   * 时不挂。点击：按下且朗读中=stop；否则复位其余按下态、置位、speak。按下态走
   * aria-pressed,朗读中=页面存在任一按下按钮（DOM 现查,不缓存节点）。
   */
  #createSpeakButton(
    owner: Document,
    sentenceId: string,
    getText: () => string | undefined,
    label: string,
  ): HTMLButtonElement | null {
    if (this.#onTtsRequest === undefined) return null;
    const text = getText();
    if (text === undefined || text.length > MAX_SPEAK_TEXT_CHARACTERS) return null;
    const speak = createElement(owner, "button", "english-syntax-speak");
    speak.type = "button";
    speak.dataset.englishSyntaxSpeak = "";
    speak.dataset.sentenceId = sentenceId;
    speak.setAttribute("aria-pressed", "false");
    speak.setAttribute("aria-label", label);
    speak.title = label;
    speak.innerHTML = SPEAKER_ICON;
    speak.style.setProperty("cursor", "pointer", "important");
    speak.addEventListener("click", () => {
      const tts = this.#onTtsRequest;
      if (tts === undefined) return;
      if (speak.getAttribute("aria-pressed") === "true" && this.#isSpeaking()) {
        this.#resetSpeakButtons();
        tts.stop();
        return;
      }
      const current = getText();
      if (current === undefined || current.length > MAX_SPEAK_TEXT_CHARACTERS) return;
      this.#resetSpeakButtons();
      speak.setAttribute("aria-pressed", "true");
      tts.speak(sentenceId, current);
    });
    return speak;
  }

  #isSpeaking(): boolean {
    return document.querySelector('[data-english-syntax-speak][aria-pressed="true"]') !== null;
  }

  #resetSpeakButtons(): void {
    for (const button of document.querySelectorAll<HTMLElement>(
      '[data-english-syntax-speak][aria-pressed="true"]',
    )) {
      button.setAttribute("aria-pressed", "false");
    }
  }

  /** TTS_ERROR 回执：复位该句的按下态（generation 门已在桥侧把关）。 */
  speakFailed(sentenceId: string): void {
    for (const button of document.querySelectorAll<HTMLElement>(
      `[data-english-syntax-speak][data-sentence-id="${sentenceId}"][aria-pressed="true"]`,
    )) {
      button.setAttribute("aria-pressed", "false");
    }
  }

  /** 按 token 区间重建朗读文本（首 token 去前导空白、区间末尾标点省略——Chrome annotationEnglish 口径）。 */
  #tokensText(tokens: readonly TokenPayload[], startToken: number, endToken: number): string | undefined {
    if (startToken < 0 || endToken >= tokens.length || startToken > endToken) return undefined;
    let english = "";
    for (let index = startToken; index <= endToken; index += 1) {
      const token = tokens[index];
      if (token === undefined) return undefined;
      if (token.punctuation && index === endToken) continue;
      english += (index === startToken ? "" : token.leadingWhitespace) + token.text;
    }
    return english;
  }

  #originalText(sentenceId: string): string {
    const tokens = this.#sentences.get(sentenceId)?.record.tokens ?? [];
    return tokens.map(({ leadingWhitespace, text }) => leadingWhitespace + text).join("");
  }

  #structureText(structure: { startToken: number; endToken: number; text?: string }): string {
    return typeof structure.text === "string" ? structure.text : "";
  }

  #appendPunctuation(
    target: HTMLElement,
    tokens: readonly TokenPayload[],
    startToken: number,
    endToken: number,
  ): void {
    for (let index = startToken; index <= endToken; index += 1) {
      const token = tokens[index];
      if (token?.punctuation === true) {
        target.append(
          createElement(
            target.ownerDocument,
            "span",
            "english-syntax-punctuation",
            token.leadingWhitespace + token.text,
          ),
        );
      }
    }
  }

  #restoreBlock(record: BlockRecord): void {
    record.element.removeAttribute(HIDDEN_ATTRIBUTE);
    record.card?.remove();
    record.card = null;
  }

  /**
   * 当前呈现元素：已替换为卡片时是卡片，否则是原文块。解析中标记打在它上面，
   * 流式换卡片后标记跟着走（Chrome 端 BlockReplacement.currentElement 同款语义）。
   */
  currentElement(blockId: string): HTMLElement | null {
    const record = this.#blocks.get(blockId);
    if (record === undefined) return null;
    return record.card ?? record.element;
  }

  /** 供 bootstrap 在 VISIBLE_BLOCKS 后对可见块打「解析中」标记。 */
  markActive(blockId: string): HTMLElement | null {
    return this.currentElement(blockId);
  }

  /**
   * 句子原文（按 token 的 leadingWhitespace + text 重建,失败句原文行同口径）。
   * 供 bootstrap 在追问面板 open 时取锚定句摘要;未注册句返回空串。
   */
  sentenceText(sentenceId: string): string {
    return this.#originalText(sentenceId);
  }

  /**
   * 句子所在块的原元素（#sentences 的 blockId → #blocks 的 element）。
   * 供 bootstrap 在追问发送侧（sendChatAsk）定位本段元素——刻意经注册表查,
   * **不做 sentenceId 字符串反解**（`s-{blockId}-{index}` 的形态契约归 Kotlin 侧
   * 持有,反解会让 web 侧与该格式耦合,格式一变这里静默错位）。卡片渲染后仍返回
   * 原 <p>（不是卡片）:collectContextBlocks 的候选集收录的正是原段落元素,追问
   * current 要与它身份相等才能命中。未注册句返回 null——调用方据此省略
   * CHAT_ASK 的 surroundings 键（优雅降级,不发空对象）。
   */
  sentenceBlockElement(sentenceId: string): HTMLElement | null {
    const entry = this.#sentences.get(sentenceId);
    if (entry === undefined) return null;
    return this.#blocks.get(entry.blockId)?.element ?? null;
  }

  restoreAll(): void {
    // F2：清卡是「我方主动 restore」，纠正行随之收走（行钉在卡片/原文块之后）。
    this.#closeCorrection();
    // 卡片全清 = 详解面板(挂在卡内)全部销毁:焦点与返回栈一并清空(面板不在 = 栈必空)。
    this.#currentDetail = null;
    this.#detailStack = [];
    this.#currentDetailPayload = null;
    for (const record of this.#blocks.values()) this.#restoreBlock(record);
  }

  /**
   * 开关循环的「关」(2026-11-28 spec,悬停快捷键专用):还原单个块,别的块照旧。
   * 收尾按块收:纠正行与详解状态仅当锚定句属于本块时清空(restoreAll 的按块子集);
   * 详解面板 DOM 挂在卡内随卡销毁,挂在别的块的面板不受牵连。
   * @returns 块未注册或卡片不在页上时 false(调用方据此走提示路径)。
   */
  restoreBlock(blockId: string): boolean {
    const record = this.#blocks.get(blockId);
    if (record === undefined || record.card === null) return false;
    if (this.#sentenceBlockIdOf(this.#correction?.sentenceId) === blockId) {
      this.#closeCorrection();
    }
    if (this.#sentenceBlockIdOf(this.#currentDetail?.sentenceId) === blockId) {
      this.#currentDetail = null;
      this.#detailStack = [];
      this.#currentDetailPayload = null;
    }
    this.#restoreBlock(record);
    return true;
  }

  /**
   * 开关循环的「开」:按既有句子记录重画整卡(句子映射不动,record/card 复用或重建)。
   * 只重画,不重新下发——结果已 settle,repaint 出来的就是当时的译文/失败行。
   */
  repaintBlock(blockId: string): void {
    this.#repaintBlock(blockId);
  }

  /** 句子 → 宿主块反查,未注册句返回 null。bootstrap 用它判追问面板锚定句属于哪个块。 */
  sentenceBlockId(sentenceId: string): string | null {
    return this.#sentences.get(sentenceId)?.blockId ?? null;
  }

  /** #correction/#currentDetail 的句子句柄判块;null 句柄返回 undefined 永不等于任何块。 */
  #sentenceBlockIdOf(sentenceId: string | undefined): string | undefined {
    return sentenceId === undefined ? undefined : this.#sentences.get(sentenceId)?.blockId;
  }

  /** 测试辅助：注册句子（生产路径由会话层把分词结果喂进来）。 */
  registerSentence(blockId: string, sentenceId: string): void {
    const record = this.#blocks.get(blockId);
    if (record === undefined) return;
    record.sentences.set(sentenceId, {
      analysis: null,
      provisional: null,
      tokens: [],
      failed: false,
      failureMessage: null,
      hadCore: false,
    });
    this.#sentences.set(sentenceId, { blockId, record: record.sentences.get(sentenceId)! });
  }

  /** 测试辅助：确认某句是否已被替换渲染。 */
  isSentenceRendered(sentenceId: string): boolean {
    const entry = this.#sentences.get(sentenceId);
    return entry?.record.analysis !== null && entry?.record.analysis !== undefined;
  }
}
