import type { ExtensionError } from "../shared/errors";
import type { Speaker, SpeakerHooks } from "./speech";
import type {
  CoreAnalysis,
  CoreComponent,
  DetailStructure,
  DetailAnalysis,
  Token,
  TokenRange,
} from "../shared/grammar";
import { MAX_SENTENCES_PER_REQUEST } from "../shared/protocol";
import type {
  ChatStreamPush,
  ChatSurroundings,
  ChatTurn,
  CoreStreamPush,
  DetailStreamPush,
  RequestMessage,
  ResponseMessage,
  SentenceInput,
  SessionState,
  SessionStatus,
} from "../shared/protocol";
import { CORE_SCHEMA_VERSION, MESSAGE_VERSION } from "../shared/versions";
import { createSentenceId, segmentBlock, tokenize } from "../language/segmenter";
import { BlockActivityMarker } from "./block-activity-marker";
import { BlockReplacement } from "./block-replacement";
import type { SentenceFailure } from "./block-replacement";
import { buildChatSurroundings, documentOrderedNeighbors } from "./chat-surroundings";
import type { SurroundingCandidate } from "./chat-surroundings";
import { ChatPanel } from "./chat-panel";
import type { SyntaxChatRequestEventDetail } from "./chat-panel";
import { nearestSafeBlock, scanDocument } from "./document-scanner";
import type { CandidateBlock } from "./document-scanner";
import { DetailPrefetcher } from "./detail-prefetcher";
import type { PrefetchSendResult } from "./detail-prefetcher";
import { resolveHoverTarget } from "./hover-target";
import type { SyntaxFocusEventDetail } from "./learning-block";
import { SyntaxLearningBlock } from "./learning-block";
import { ViewportObserver } from "./viewport-observer";

/** 按句停靠的追问会话上限(LRU):纯内存态防失控的启发式,超出逐出最久未停靠句。 */
const MAX_STORED_CHAT_CONVERSATIONS = 8;

export type SentencePhase =
  | "discovered"
  | "cache-check"
  | "queued"
  | "requesting"
  | "validating"
  | "ready"
  | "failed"
  | "skipped"
  | "stale";

export interface ControllerBlock {
  setExpectedSentenceIds(ids: readonly string[]): void;
  renderCore(sentence: string, tokens: readonly Token[], analysis: CoreAnalysis): void;
  renderFailure(sentenceId: string, sentence: string, message: string): void;
  renderSkipped(sentenceId: string, sentence: string): void;
  setDetailLoading(sentenceId: string, focus: TokenRange): void;
  closeDetails(): void;
  renderDetail(analysis: DetailAnalysis): void;
  renderDetailStructures(
    sentenceId: string,
    focus: TokenRange,
    structures: readonly DetailStructure[],
  ): void;
  renderError(sentenceId: string, focus: TokenRange, message: string): void;
  resetRetry(sentenceId: string, hint?: string): void;
  isReadyToReplace(): boolean;
}

export interface ControllerReplacement {
  show(original: HTMLElement, block: ControllerBlock): void;
  /** 流式预览:跳过"全句齐备"闸门，先把已有的成分放到页面上。 */
  showPreview(original: HTMLElement, block: ControllerBlock): void;
  readonly active: boolean;
  showPartialFailure(
    original: HTMLElement,
    block: ControllerBlock,
    failures: readonly SentenceFailure[],
  ): void;
  restore(): void;
  currentElement(original: HTMLElement): Element;
}

export interface ControllerMarker {
  mark(element: HTMLElement): void;
  clear(): void;
}

export interface ViewportPort {
  observe(blocks: readonly CandidateBlock[]): void;
  invalidate(blockId: string): void;
  isVisible(element: Element): boolean;
  disconnect(): void;
}

export interface RuntimeTransport {
  send(message: RequestMessage): Promise<ResponseMessage>;
  cancelDocument(documentId: string): void;
  onDisconnect?(handler: () => void): () => void;
  onStream?(
    handler: (push: CoreStreamPush | DetailStreamPush | ChatStreamPush) => void,
  ): () => void;
  reconnect?(): void | Promise<void>;
  dispose?(): void;
}

interface SentenceRecord {
  input: SentenceInput;
  phase: SentencePhase;
  core?: CoreAnalysis;
  blockId: string;
  /** 诊断用：最近一次失败的原因文案（含错误码前缀）；成功重试后不清除，以最新为准。 */
  failureMessage?: string;
}

interface BlockRecord {
  candidate: CandidateBlock & { element: HTMLElement };
  sentences: SentenceRecord[];
  learningBlock: ControllerBlock;
  replacement: ControllerReplacement;
  marker: ControllerMarker;
  operationVersion: number;
  /** 「重新解析」一次性标记:下次 analyzeBlock 携带 bypassCache 后即清除。 */
  bypassCacheOnce?: boolean;
  /**
   * 正在飞的那一趟下发(未落地时非空)。一个块同一时刻只许有一趟上游调用:块是下发单位,
   * 每句只属于一个块，块级哨兵即「一句同时只在飞一趟」。
   */
  inFlight?: Promise<void>;
}

export interface SessionControllerOptions {
  tabId: number;
  documentId?: string;
  document?: Document;
  transport: RuntimeTransport;
  scan?: (root: ParentNode) => CandidateBlock[];
  createSentenceId?: typeof createSentenceId;
  viewportFactory?: (callback: (candidate: CandidateBlock) => void) => ViewportPort;
  learningBlockFactory?: () => ControllerBlock;
  /** 云端朗读单例工厂(START_SESSION 的 tts 标志置位时由 content-script 注入);每个块把自己的 hooks 传进来登记,否则结束事件无处广播。 */
  ttsSpeakerFactory?: (hooks: SpeakerHooks) => Speaker | null;
  replacementFactory?: () => ControllerReplacement;
  markerFactory?: () => ControllerMarker;
  now?: () => number;
  yieldNow?: () => Promise<void>;
  randomUUID?: () => string;
  setTimeout?: (callback: () => void, delay: number) => ReturnType<typeof setTimeout>;
  clearTimeout?: (timer: ReturnType<typeof setTimeout>) => void;
  onTransition?: (sentenceId: string, phase: SentencePhase) => void;
  onStatus?: (status: SessionStatus) => void;
  /** 测试注入：返回当前鼠标悬停的最深元素；默认走 `resolveHoverTarget`(只查悬停链)。 */
  hoverTarget?: () => Element | null;
  /** 攒批窗口:视口一次放出的多个段落在这段时间内合并成一条请求。 */
  batchWindowMs?: number;
}

const CONTEXT_ERROR: ExtensionError = {
  code: "UNSAFE_CONTENT_BLOCK",
  message: "请先启动学习模式，或选中文字后解析",
  retryable: false,
};
const HOVER_ERROR: ExtensionError = {
  code: "UNSAFE_CONTENT_BLOCK",
  message: "未找到可解析的段落，请将鼠标悬停在正文段落上",
  retryable: false,
};
// 快捷键的一次性提示只能借 ERROR 通道回到页面:content-script 只把 PARSE_HOVERED_BLOCK
// 的 ERROR 交给 pill.notice()。而 ERROR_CODES 是跨端镜像的闭集,为一句提示新增码要改五处
// 同步点,故一律沿用 UNSAFE_CONTENT_BLOCK(HOVER_ERROR 同款先例)。
const ALREADY_PARSED_ERROR: ExtensionError = {
  code: "UNSAFE_CONTENT_BLOCK",
  message: "该段已解析",
  retryable: false,
};
const IN_FLIGHT_ERROR: ExtensionError = {
  code: "UNSAFE_CONTENT_BLOCK",
  message: "该段正在解析中…",
  retryable: false,
};
const UNSEGMENTABLE_ERROR: ExtensionError = {
  code: "UNSAFE_CONTENT_BLOCK",
  message: "这一段没有可解析的句子，请换一段正文",
  retryable: false,
};
/** 同块重复触发的去抖窗口,与 IntelliJ 侧 `PARSE_DEBOUNCE_MS` 同值同语义。 */
const PARSE_DEBOUNCE_MS = 400;
/** 真正在飞(已发或即将发出请求)的相位。`queued`/`discovered` 不在内——显式手势要能把它们提前发走。 */
const IN_FLIGHT_PHASES: readonly SentencePhase[] = ["cache-check", "requesting", "validating"];
const SETTLED_PHASES: readonly SentencePhase[] = ["ready", "failed", "skipped"];
const TOO_LONG_MESSAGE = "SENTENCE_TOO_LONG：句子超过 2,000 个规范化字符";
const MISSING_RESULT_MESSAGE = "INVALID_MODEL_OUTPUT：模型未返回此句的解析结果";

function defaultYield(): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, 0));
}

function isHTMLElement(element: Element): element is HTMLElement {
  return element instanceof HTMLElement;
}

function normalizedLength(text: string): number {
  return text.trim().replace(/\s+/gu, " ").length;
}

function responseErrorMessage(response: ResponseMessage): string {
  // CORE_RESULT 的批级 error：部分命中时未命中句沿用该错误说明（如鉴权失败），
  // 而不是笼统的"结果缺失"。
  const error =
    response.type === "ERROR"
      ? response.error
      : response.type === "CORE_RESULT"
        ? response.error
        : undefined;
  return error === undefined ? MISSING_RESULT_MESSAGE : `${error.code}：${error.message}`;
}

/**
 * 逐句失败文案：优先用 CORE_RESULT.failures 里 SW 下发的真实原因（两轮修复仍
 * 不合格的校验错误、请求级错误），未携带时退回批级 error / 通用兜底——旧协议的
 * SW 响应不带失败清单，兼容旧缓存会话/测试桩。
 */
function sentenceFailureMessage(
  response: ResponseMessage,
  sentenceId: string,
  messagesById: ReadonlyMap<string, string>,
): string {
  return messagesById.get(sentenceId) ?? responseErrorMessage(response);
}

function sentenceFailureMessages(response: ResponseMessage): ReadonlyMap<string, string> {
  if (response.type !== "CORE_RESULT" || response.failures === undefined) return new Map();
  return new Map(
    response.failures.map(({ sentenceId, error }) => [
      sentenceId,
      `${error.code}：${error.message}`,
    ]),
  );
}

export class SessionController {
  readonly documentId: string;

  private readonly document: Document;
  /** 云端朗读单例(所有块共享);undefined = 未启用云端,块用各自本地 Speaker。 */
  private cloudSpeakerFactory?: (hooks: SpeakerHooks) => Speaker | null;
  private readonly scan: (root: ParentNode) => CandidateBlock[];
  private readonly sentenceIdFactory: typeof createSentenceId;
  private readonly viewport: ViewportPort;
  private readonly now: () => number;
  private readonly yieldNow: () => Promise<void>;
  private readonly scheduleTimeout: NonNullable<SessionControllerOptions["setTimeout"]>;
  private readonly cancelTimeout: NonNullable<SessionControllerOptions["clearTimeout"]>;
  private readonly blocks = new Map<string, BlockRecord>();
  private readonly sentences = new Map<string, SentenceRecord>();
  private readonly pendingRequestIds = new Map<string, number>();
  private readonly pausedBlocks = new Set<string>();
  private readonly changedBlockIds = new Set<string>();
  private readonly mutationRoots = new Set<ParentNode>();
  private readonly ephemeralSelectionAnchors = new Set<HTMLElement>();
  private readonly detailVersions = new Map<string, number>();
  private prefetcher?: DetailPrefetcher;
  private readonly correctionVersions = new Map<string, number>();
  private readonly reconnectTimers = new Set<ReturnType<typeof setTimeout>>();
  /** 已挂上「等在飞那趟落地」等待链的块:一个块只挂一根,否则一次回收要补发好几遍。 */
  private readonly redispatchWaiters = new Set<string>();
  private reconnecting = false;
  private state: SessionStatus["state"] = "stopped";
  private requestCounter = 0;
  private operationVersion = 0;
  private contextTarget: EventTarget | null = null;
  /** 上一次显式按段解析:同块 400ms 内的重复触发直接挡掉(见 `debounceExplicitParse`)。 */
  private lastExplicitParse?: { blockId: string; at: number };
  private mutationObserver?: MutationObserver;
  private mutationTimer?: ReturnType<typeof setTimeout>;
  private removeDisconnectListener?: () => void;
  private removeStreamListener?: () => void;
  private selectedProfileId?: string;
  /** 追问对话浮层:首次点「问」才建(惰性单例),随 stop() 一并 dispose。 */
  private chatPanel?: ChatPanel;
  /** openChat 递增的会话计数,conversationId 的 `${documentId}:chat:` 后缀。 */
  private chatCounter = 0;
  /**
   * 按句停靠的追问会话(重开恢复,2026-11-25 spec):快照是未裁剪的原始历史
   * (显示保真;请求视图照旧走面板 #trimmedHistory)。LRU 上限 8 句——超出逐出
   * 最久未停靠的;stop() 整体清空。会话内存态,不落任何缓存/存储。
   */
  private readonly chatConversations = new Map<string, ChatTurn[]>();
  /**
   * 轻量会话(未做过全页扫描)首次追问时的一次性只读扫描缓存:只取清单供邻段
   * 计算,不 registerCandidates、不 viewport.observe(注册会把整页翻成解析中的
   * 卡片)。stop() 清空(换代作废);空清单也是有效缓存(缓存的是「扫过了」)。
   */
  private chatScanCandidates?: readonly CandidateBlock[];
  private scanned = false;
  private cacheOnly = false;
  private readonly batchWindowMs: number;
  /**
   * 待发的可见块，按「是否屏外 × 是否跳过缓存」分桶:前者决定调度优先级，后者是
   * 请求级标记，混进同一条请求会波及别的块。
   */
  private readonly pendingBatches = new Map<
    string,
    {
      blocks: BlockRecord[];
      sentences: number;
      offscreen: boolean;
      bypassCache: boolean;
      timer: ReturnType<typeof setTimeout>;
    }
  >();
  private readonly hoverTarget: () => Element | null;

  constructor(private readonly options: SessionControllerOptions) {
    this.document = options.document ?? document;
    // 生产路径由 content-script 注入带指针追踪的那份;这里的默认值只在没注入时兜底,
    // 但判据必须同源——自己抄一遍裸 `:hover` 就会把 quirks 页面的缺陷抄回来。
    this.hoverTarget = options.hoverTarget ?? (() => resolveHoverTarget(this.document, undefined));
    this.scan = options.scan ?? scanDocument;
    this.batchWindowMs = options.batchWindowMs ?? 120;
    this.sentenceIdFactory = options.createSentenceId ?? createSentenceId;
    this.now = options.now ?? performance.now.bind(performance);
    this.yieldNow = options.yieldNow ?? defaultYield;
    // Wrap the global timers: storing them and calling through `this` would
    // throw "Illegal invocation" in a real Chrome content-script world.
    this.scheduleTimeout = options.setTimeout ?? ((callback, delay) => setTimeout(callback, delay));
    this.cancelTimeout = options.clearTimeout ?? ((timer) => clearTimeout(timer));
    this.documentId =
      options.documentId ?? (options.randomUUID ?? crypto.randomUUID.bind(crypto))();
    this.viewport = (options.viewportFactory ?? ((callback) => new ViewportObserver(callback)))(
      (candidate) => this.queueVisibleBlock(candidate.id),
    );
  }

  /**
   * 诊断等页面侧一次性请求复用会话通道——绝不能另开端口：ChromeRuntimeTransport
   * 构造即 connectWatchdog 建第二个 `syntax-learning:<documentId>` 端口，而 SW 的
   * onConnect 会无条件覆写 documentPorts，会话的流式推送就改走没有 handler 的新端口。
   */
  get transport(): RuntimeTransport {
    return this.options.transport;
  }

  get status(): SessionStatus {
    const records = [...this.sentences.values()];
    return {
      state: this.state,
      discovered: records.length,
      queued: records.filter(({ phase }) => phase === "queued").length,
      ready: records.filter(({ phase }) => phase === "ready").length,
      failed: records.filter(({ phase }) => phase === "failed").length,
      skipped: records.filter(({ phase }) => phase === "skipped").length,
      // 与块级在飞判据共用一张相位表:cache-check 也算在飞。它虽然只在派发的
      // 同步循环里停留一瞬,但每次 transition 都会上报状态,漏掉它就会送出一条
      // 「queued 与 inFlight 皆为 0」的假空闲状态,让胶囊闪一下「解析完成」。
      inFlight: records.filter(({ phase }) => IN_FLIGHT_PHASES.includes(phase)).length,
      ...(this.cacheOnly ? { cacheOnly: true as const } : {}),
      ...(this.selectedProfileId === undefined ? {} : { profileId: this.selectedProfileId }),
      ...(this.prefetcher === undefined
        ? {}
        : (() => {
            const counts = this.prefetcher.counts();
            return {
              detailTotal: counts.total,
              detailReady: counts.ready,
              detailFailed: counts.failed,
            };
          })()),
    };
  }

  /** 诊断只读快照：目标元素所在块的登记状态与逐句相位。不触发任何状态迁移。 */
  diagnosisSnapshot(element: Element | null): {
    state: SessionState;
    registered: boolean;
    blockId?: string;
    sentences: Array<{ text: string; phase: SentencePhase; failureMessage?: string }>;
  } {
    let matched: BlockRecord | undefined;
    if (element !== null) {
      for (const block of this.blocks.values()) {
        if (block.candidate.element === element || block.candidate.element.contains(element)) {
          matched = block;
          break;
        }
      }
    }
    if (matched === undefined) {
      return { state: this.state, registered: false, sentences: [] };
    }
    return {
      state: this.state,
      registered: true,
      blockId: matched.candidate.id,
      sentences: matched.sentences.map((sentence) => ({
        text: sentence.input.text,
        phase: sentence.phase,
        ...(sentence.failureMessage === undefined
          ? {}
          : { failureMessage: sentence.failureMessage }),
      })),
    };
  }

  /** START_SESSION 带 tts 标志时注入云端单例工厂;此后构造的块共享它。 */
  enableCloudTts(factory: (hooks: SpeakerHooks) => Speaker | null): void {
    this.cloudSpeakerFactory = factory;
  }

  async start(options?: {
    prefetchDetail?: boolean;
    tts?: boolean;
    scan?: boolean;
  }): Promise<void> {
    const wantScan = options?.scan !== false;
    if (this.state === "running") {
      // 轻量会话（快捷键冷启动）后用户点图标：补建预载器并补做全页扫描，升级为完整会话。
      this.ensurePrefetcher(options);
      if (wantScan) {
        await this.performScan();
        this.emitStatus();
      }
      return;
    }
    if (this.state === "paused") {
      this.resume();
      this.ensurePrefetcher(options);
      if (wantScan) {
        await this.performScan();
        this.emitStatus();
      }
      return;
    }
    this.state = "running";
    this.ensurePrefetcher(options);
    this.document.addEventListener("contextmenu", this.recordContextTarget, true);
    this.document.addEventListener("syntax-detail-request", this.handleDetailEvent);
    this.document.addEventListener("syntax-reanalyze-request", this.handleCorrectionEvent);
    this.document.addEventListener("syntax-correction-request", this.handleExplicitCorrectionEvent);
    this.document.addEventListener("syntax-chat-request", this.handleChatEvent);
    this.installMutationObserver();
    this.removeDisconnectListener = this.options.transport.onDisconnect?.(
      this.handleTransportDisconnect,
    );
    this.removeStreamListener = this.options.transport.onStream?.(this.handleStreamPush);
    if (wantScan) await this.performScan();
    this.emitStatus();
  }

  private ensurePrefetcher(options?: { prefetchDetail?: boolean }): void {
    if (options?.prefetchDetail !== true || this.prefetcher !== undefined) return;
    this.prefetcher = new DetailPrefetcher({
      send: (item) => this.sendPrefetch(item.sentence, item.core),
      onChange: () => this.emitStatus(),
    });
  }

  private async performScan(): Promise<void> {
    if (this.scanned) return;
    this.scanned = true;
    const candidates = this.scan(this.document);
    // 升级路径下扫描会以相同 id 重新发现悬停块：重复注册会覆盖 BlockRecord，
    // 让孤儿记录的在途分析多渲染一张卡片、多发一次 ANALYZE_CORE。
    const fresh = candidates.filter(({ id }) => !this.blocks.has(id));
    await this.registerCandidates(fresh);
    this.viewport.observe(candidates);
  }

  pause(): void {
    if (this.state !== "running") return;
    this.state = "paused";
    this.prefetcher?.pause();
    this.emitStatus();
  }

  resume(): void {
    if (this.state !== "paused") return;
    this.state = "running";
    this.prefetcher?.resume();
    const waiting = [...this.pausedBlocks];
    this.pausedBlocks.clear();
    for (const blockId of waiting) this.queueVisibleBlock(blockId);
    this.emitStatus();
  }

  stop(): void {
    if (this.state === "stopped") return;
    this.state = "stopped";
    this.scanned = false;
    // 与 scanned 同一生命周期:轻量会话的一次性追问扫描缓存随换代作废,下次
    // 追问重新取清单(页面内容可能已经换了一轮)。
    this.chatScanCandidates = undefined;
    this.cacheOnly = false;
    this.operationVersion += 1;
    this.options.transport.cancelDocument(this.documentId);
    this.prefetcher = undefined;
    this.viewport.disconnect();
    this.mutationObserver?.disconnect();
    this.mutationObserver = undefined;
    if (this.mutationTimer !== undefined) this.cancelTimeout(this.mutationTimer);
    this.mutationTimer = undefined;
    this.removeDisconnectListener?.();
    this.removeDisconnectListener = undefined;
    this.removeStreamListener?.();
    this.removeStreamListener = undefined;
    this.options.transport.dispose?.();
    this.document.removeEventListener("contextmenu", this.recordContextTarget, true);
    this.document.removeEventListener("syntax-detail-request", this.handleDetailEvent);
    this.document.removeEventListener("syntax-reanalyze-request", this.handleCorrectionEvent);
    this.document.removeEventListener(
      "syntax-correction-request",
      this.handleExplicitCorrectionEvent,
    );
    this.document.removeEventListener("syntax-chat-request", this.handleChatEvent);
    // 面板随控制器一起收摊;在飞的 CHAT_ASK 不主动取消——SW 侧端口回收负责
    // (stop 已发 STOP_SESSION,`${documentId}:chat` 命名空间随之回收)。停靠的
    // 追问会话一并清空:会话死了,恢复无意义(新会话新控制器,store 本就为空)。
    this.chatPanel?.dispose();
    this.chatConversations.clear();
    for (const timer of this.reconnectTimers) this.cancelTimeout(timer);
    this.reconnectTimers.clear();
    // 挂起的合批窗口必须取消，否则会话停掉之后还会冒出一条请求。
    for (const pending of this.pendingBatches.values()) this.cancelTimeout(pending.timer);
    this.pendingBatches.clear();
    for (const block of this.blocks.values()) {
      block.replacement.restore();
      block.marker.clear();
    }
    for (const anchor of this.ephemeralSelectionAnchors) anchor.remove();
    this.ephemeralSelectionAnchors.clear();
    this.pendingRequestIds.clear();
    this.redispatchWaiters.clear();
    this.detailVersions.clear();
    this.correctionVersions.clear();
    this.pausedBlocks.clear();
    this.contextTarget = null;
    this.emitStatus();
  }

  async parseSelection(selectionText: string): Promise<ExtensionError | undefined> {
    const text = selectionText.trim().replace(/\s+/gu, " ");
    if (text.length === 0) return CONTEXT_ERROR;
    // 与悬停快捷键(parseHoveredBlock)同为显式冷启动入口:轻量启动,不做全页扫描——
    // 本意是「翻我选中的这段」,不是开始整页伴读(2026-11-08 真机反馈整页被翻)。
    if (this.state === "stopped") await this.start({ scan: false });
    const target = this.selectionTarget() ?? this.contextTarget;
    const candidate = nearestSafeBlock(target);
    if (candidate === null) {
      // 选区跨段、或落在没有安全块的位置:挂一个临时锚点,只解析选中的这段文字。
      // 锚点是新造的元素,不会与页面上的块记录抢同一个宿主。
      const id = `selection-${++this.operationVersion}`;
      await this.registerCandidates([{ id, element: this.createSelectionAnchor(text), text }]);
      this.queueVisibleBlock(id, true);
      return undefined;
    }
    // 一个元素只许有一条块记录。选区所在的 <p> 若已登记(自动扫描或上一次手势),
    // 就复用那一条:另建 selection-N 记录会让同一个 <p> 被两条记录各渲染一张卡,
    // 两张卡还各自把它 display:none,谁 restore 都还不回原样。
    const known = this.blocks.get(candidate.id);
    const notice = this.explicitBlockNotice(known);
    if (notice !== undefined) return notice;
    if (this.debounceExplicitParse(candidate.id)) return IN_FLIGHT_ERROR;
    // 已登记的那条按它自己的文本(整段)重来,不为这次选区改写记录:改写会让在飞的
    // 响应与卡片对不上——与快捷键连按那条注释是同一个坑。
    if (known === undefined) {
      await this.registerCandidates([{ ...candidate, text }]);
      if (!this.blocks.has(candidate.id)) return UNSEGMENTABLE_ERROR;
    }
    this.queueVisibleBlock(candidate.id, true);
    return undefined;
  }

  async parseContextBlock(): Promise<ExtensionError | undefined> {
    if (this.state === "stopped" || this.contextTarget === null) return CONTEXT_ERROR;
    const candidate = nearestSafeBlock(this.contextTarget);
    if (candidate === null) return CONTEXT_ERROR;
    if (!this.blocks.has(candidate.id)) await this.registerCandidates([candidate]);
    this.queueVisibleBlock(candidate.id, true);
    return undefined;
  }

  async parseHoveredBlock(): Promise<ExtensionError | undefined> {
    const hovered = this.hoverTarget();
    // 先判「鼠标停在我方卡片上」:在飞就提示在飞,全终态则是开关循环的「关」(恢复原文)。
    // 原文被卡片替换后是 display:none 的兄弟节点(扫描的可见性判据会跳过它),所以第二次
    // 按键落在的一定是卡片;而卡片宿主在浅 DOM 里没有文本,nearestSafeBlock 会一路向上找
    // 不到块并返回 null——不先判这一条,用户拿到的是与事实相反的「未找到可解析的段落」。
    // IntelliJ 侧同款判据见 rendering.md。
    const showing = this.blockShowing(hovered);
    if (showing !== undefined) {
      const inFlight = showing.sentences.some(({ phase }) => IN_FLIGHT_PHASES.includes(phase));
      if (inFlight) return IN_FLIGHT_ERROR;
      if (showing.sentences.every(({ phase }) => SETTLED_PHASES.includes(phase))) {
        return this.toggleBlockOff(showing);
      }
      // 未全终态且无在飞(queued 流式间隙):落回常规路径,把还没发的句子提前发走。
    }
    // 快捷键可作为页面冷启动入口：轻量启动，不做全页扫描。
    if (this.state === "stopped") await this.start({ scan: false });
    const candidate = nearestSafeBlock(hovered);
    if (candidate === null) return HOVER_ERROR;
    const known = this.blocks.get(candidate.id);
    if (known !== undefined) {
      // 悬停快捷键是唯一有开关语义的手势(选区/右键经 explicitBlockNotice 仍提示已解析):
      // 在飞提示在飞;全终态看卡片在不在页——在页即「关」,hover 链 quirks 指向已隐藏的
      // 原文兄弟时用户看到的同样是卡片,走到这里即等价「停在卡片上」;不在页且有可显示
      // 内容(成功译文或失败行)则「开」:重显卡片而非重新解析。
      if (known.sentences.some(({ phase }) => IN_FLIGHT_PHASES.includes(phase))) {
        return IN_FLIGHT_ERROR;
      }
      if (known.sentences.every(({ phase }) => SETTLED_PHASES.includes(phase))) {
        if (known.replacement.active) {
          return this.toggleBlockOff(known);
        }
        if (known.sentences.some(({ phase }) => phase === "ready" || phase === "failed")) {
          return this.toggleBlockOn(known);
        }
        // 整块 skipped(纯缓存未命中,卡片从未上页):无物可关可显,维持既有提示。
        return ALREADY_PARSED_ERROR;
      }
    }
    // 去抖挡的是「相位还没翻到在飞」的那一小段窗口:注册句子要 await(SHA-256 算 sentenceId),
    // 连按两次会各自跑一遍 registerCandidates,后一遍把前一遍的记录整条换掉——卡片留在 DOM
    // 上却没人认领,同一批句子还会被发两遍(第二次 ++operationVersion 让第一次的响应作废)。
    if (this.debounceExplicitParse(candidate.id)) return IN_FLIGHT_ERROR;
    if (known === undefined) await this.registerCandidates([candidate]);
    // registerCandidates 有两条静默丢候选的分支(非 HTMLElement / 切不出句子)。今天这两条都
    // 到不了显式手势路径(候选文本非空即至少切出一句),但一旦到得了,冷启动刚亮起的进度胶囊
    // 会永远停在「句法解析中…」——一个块都没有,此后再没有任何 emitStatus 来收尾。
    if (!this.blocks.has(candidate.id)) return UNSEGMENTABLE_ERROR;
    this.queueVisibleBlock(candidate.id, true);
    return undefined;
  }

  /**
   * 开关循环的「关」:卡片移除、原文精确还原(BlockReplacement.restore 连空 class 都按
   * 原样处理)。句子相位、块记录、缓存全部不动——「开」(重显卡片)靠内存里的既有渲染,
   * 不再下发。去抖窗口内的第二按静默忽略:连按会翻译/原文来回闪,用户看到的比提示更糟。
   * 追问面板是 documentElement 上的 fixed 浮层(不在卡片子树里),锚定句属于本块时随停
   * 停靠收走(dispose 先触发 onClose 停靠再摘 host,与用户点关闭按钮同路径),锚定别的
   * 块不误收——与 IntelliJ 端 bootstrap 的 toggleBlockOff 同款判块。
   */
  private toggleBlockOff(block: BlockRecord): undefined {
    if (this.debounceExplicitParse(block.candidate.id)) return undefined;
    block.replacement.restore();
    block.marker.clear();
    const active = this.chatPanel?.activeConversation();
    if (active !== null && active !== undefined) {
      if (block.sentences.some(({ input }) => input.sentenceId === active.sentenceId)) {
        this.chatPanel?.dispose();
      }
    }
    return undefined;
  }

  /**
   * 开关循环的「开」:把「关」时收起的卡片按内存里的既有渲染重新插回(show 自带先
   * restore 再插入的幂等;全失败块的失败行/重试按钮同样随卡复现)。与「关」对称:
   * 不重新下发、不改句子相位,去抖窗口内静默忽略。
   */
  private toggleBlockOn(block: BlockRecord): undefined {
    if (this.debounceExplicitParse(block.candidate.id)) return undefined;
    block.replacement.show(block.candidate.element, block.learningBlock);
    block.marker.clear();
    return undefined;
  }

  /** 悬停元素落在哪个块**当前呈现的卡片**里(尚未替换的块不算)。 */
  private blockShowing(target: Element | null): BlockRecord | undefined {
    if (target === null) return undefined;
    for (const block of this.blocks.values()) {
      if (!block.replacement.active) continue;
      const shown = block.replacement.currentElement(block.candidate.element);
      if (shown === block.candidate.element) continue;
      if (shown === target || shown.contains(target)) return block;
    }
    return undefined;
  }

  /**
   * 显式手势打到一个已知块时该说什么:在飞就说在飞,全到终态就说已解析(顺带报失败句数,
   * 卡片里每句自带「重新解析」)。两者都必须给出提示而不是静默返回——快捷键没有右键菜单
   * 那样的「已触发」反馈,静默失败会让用户以为键坏了(见 rendering.md)。
   * 返回 `undefined` = 这一按应当照常下发(`discovered` / `queued` / `stale`)。
   */
  private explicitBlockNotice(block: BlockRecord | undefined): ExtensionError | undefined {
    if (block === undefined) return undefined;
    if (block.sentences.some(({ phase }) => IN_FLIGHT_PHASES.includes(phase))) {
      return IN_FLIGHT_ERROR;
    }
    if (!block.sentences.every(({ phase }) => SETTLED_PHASES.includes(phase))) return undefined;
    const failed = block.sentences.filter(({ phase }) => phase === "failed").length;
    if (failed === 0) return ALREADY_PARSED_ERROR;
    // 失败句不在这里重发:queueVisibleBlock 的终态闸门对视口路径同样生效,放开会招来重发环。
    // 卡片里每个失败句自带「重新解析」按钮,提示指向它即可。
    return {
      ...ALREADY_PARSED_ERROR,
      message: `该段已解析，${failed} 句失败，可点卡片里的「重新解析」`,
    };
  }

  /** @returns 这一按是否落在同块去抖窗口内(落在窗口内即不下发)。 */
  private debounceExplicitParse(blockId: string): boolean {
    const at = this.now();
    const last = this.lastExplicitParse;
    // 时间戳不随被挡掉的按键刷新:否则一直按着键就永远发不出去。
    if (last !== undefined && last.blockId === blockId && at - last.at < PARSE_DEBOUNCE_MS) {
      return true;
    }
    this.lastExplicitParse = { blockId, at };
    return false;
  }

  switchProfile(profileId: string): void {
    this.selectedProfileId = profileId;
    this.emitStatus();
  }

  reanalyzeVisible(): void {
    if (this.state === "stopped") return;
    const visibleBlockIds = [...this.blocks.entries()]
      .filter(([, block]) =>
        this.viewport.isVisible(block.replacement.currentElement(block.candidate.element)),
      )
      .map(([blockId]) => blockId);
    for (const blockId of visibleBlockIds) {
      const block = this.blocks.get(blockId);
      if (block !== undefined) block.bypassCacheOnce = true;
      this.invalidateBlock(blockId);
      // 整屏批量操作:绕过暂停门，但合批发送——逐块单发会把请求数放大到块数。
      this.queueVisibleBlock(blockId, true, false);
    }
  }

  async requestDetail(detail: SyntaxFocusEventDetail): Promise<void> {
    const located = this.locateSentence(detail.sentenceId);
    if (located === undefined || located.sentence.core === undefined) {
      return;
    }
    if (this.state !== "running") {
      located.block.learningBlock.resetRetry(detail.sentenceId, "会话已暂停");
      return;
    }
    // Only one explanation panel is open at a time across the whole page, so
    // every open panel closes when this one opens — except a drill-down: the
    // panel already showing this sentence upgrades in place (stack preserved),
    // only the other blocks' panels close.
    for (const block of this.blocks.values()) {
      if (detail.drillDown === true && block === located.block) continue;
      block.learningBlock.closeDetails();
    }
    located.block.learningBlock.setDetailLoading(detail.sentenceId, detail.focus);
    const version = ++this.operationVersion;
    const detailKey = `${detail.sentenceId}:${detail.focus.startToken}:${detail.focus.endToken}`;
    this.detailVersions.set(detailKey, version);
    const request = this.pageRequest({
      type: "ANALYZE_DETAIL",
      sentence: located.sentence.input,
      core: located.sentence.core,
      focus: detail.focus,
    });
    const response = await this.send(request, version);
    if (response === undefined || this.detailVersions.get(detailKey) !== version) return;
    this.detailVersions.delete(detailKey);
    if (response.type === "DETAIL_RESULT" && response.analysis.sentenceId === detail.sentenceId) {
      located.block.learningBlock.renderDetail(response.analysis);
    } else {
      located.block.learningBlock.renderError(
        detail.sentenceId,
        detail.focus,
        // NO_CACHE 是纯缓存模式的预期状态而非故障，面板只给中文引导文案、不带错误码前缀。
        response !== undefined && response.type === "ERROR" && response.error.code === "NO_CACHE"
          ? response.error.message
          : response === undefined
            ? "REQUEST_CANCELLED"
            : responseErrorMessage(response),
      );
    }
  }

  /** 预载发送:把 transport 响应归一化为 prefetcher 的三态结果(transport 拒绝由 prefetcher 兜成 failed)。 */
  private async sendPrefetch(
    sentence: SentenceInput,
    core: CoreAnalysis,
  ): Promise<PrefetchSendResult> {
    const response = await this.options.transport.send(
      this.pageRequest({ type: "PREFETCH_SENTENCE_DETAILS", sentence, core }),
    );
    if (response.type === "SENTENCE_DETAILS_RESULT") {
      return { kind: "ok", succeeded: response.succeeded, failed: response.failed };
    }
    if (response.type === "ERROR" && response.error.code === "REQUEST_CANCELLED") {
      return { kind: "cancelled" };
    }
    return { kind: "failed" };
  }

  async submitCorrection(sentenceId: string, feedback: string): Promise<void> {
    const located = this.locateSentence(sentenceId);
    if (
      located === undefined ||
      located.sentence.core === undefined ||
      feedback.trim().length === 0
    ) {
      return;
    }
    if (this.state !== "running") {
      located.block.learningBlock.resetRetry(sentenceId, "会话已暂停");
      return;
    }
    const version = ++this.operationVersion;
    this.correctionVersions.set(sentenceId, version);
    const request = this.pageRequest({
      type: "REANALYZE_WITH_FEEDBACK",
      sentence: located.sentence.input,
      core: located.sentence.core,
      feedback: feedback.trim(),
    });
    const response = await this.send(request, version);
    if (response === undefined || this.correctionVersions.get(sentenceId) !== version) return;
    this.correctionVersions.delete(sentenceId);
    if (response.type === "CORE_RESULT") {
      const corrected = response.analyses.find(({ sentenceId: id }) => id === sentenceId);
      if (corrected !== undefined) {
        located.block.learningBlock.renderCore(
          located.sentence.input.text,
          located.sentence.input.tokens,
          corrected,
        );
        located.sentence.core = corrected;
      }
    }
  }

  /**
   * 打开追问对话浮层(惰性单例)。重开恢复(2026-11-25 spec):先停靠当前活跃会话
   * (关闭/换句统一入口),同句有停靠记录则恢复历史、无则新会话;conversationId
   * **每次打开新铸**——恢复的是内容不是 id,旧轮的迟到流/结果照旧被面板按 id 把关
   * 丢弃。「新对话」按钮 = 显式丢弃(连停靠条目一起)后重置。句子没有 core 时直接
   * 返回——没有已核实的划分可作上下文(按钮本应禁用)。
   */
  openChat(sentenceId: string, anchor?: { x: number; y: number }): void {
    const sentence = this.sentences.get(sentenceId);
    if (sentence === undefined || sentence.core === undefined) return;
    if (this.chatPanel === undefined) {
      const panel = new ChatPanel(this.document);
      // 关闭浮层 = 快照停靠(dispose 清态前触发):同句重开走恢复。
      panel.onClose = () => this.#parkChatConversation();
      this.chatPanel = panel;
    }
    const panel = this.chatPanel;
    const summary = sentence.input.text.slice(0, 40);
    // lookup 先于 park:LRU 满载时 park(当前活跃句入册)会逐出最旧条目——若目标句
    // 恰是它,「先停再查」会把用户想恢复的对话逐掉,静默变空会话。同句重按则要取
    // **面板当前**的快照(park 刚写进 store 的那份),不能取 store 里的旧份。
    let stored = this.chatConversations.get(sentenceId);
    const parked = this.#parkChatConversation();
    if (parked !== null && parked.sentenceId === sentenceId) {
      stored = parked.history;
    }
    const conversationId = `${this.documentId}:chat:${++this.chatCounter}`;
    panel.open({
      sentenceId,
      summary,
      ...(anchor !== undefined ? { anchor } : {}),
    });
    panel.setConversationId(conversationId);
    if (stored !== undefined) {
      panel.restoreHistory(stored);
    }
    panel.onSubmit = (question) => void this.askChat(sentenceId, question);
    panel.onNewConversation = () => {
      // 「新对话」:显式丢弃——连停靠条目一起删,别让下次重开把刚扔掉的对话带回来。
      this.chatConversations.delete(sentenceId);
      const freshId = `${this.documentId}:chat:${++this.chatCounter}`;
      panel.open({ sentenceId, summary }); // 不带 anchor:位置保持
      panel.setConversationId(freshId);
    };
  }

  /**
   * 停靠当前活跃会话:快照面板原始(未裁剪)历史;空会话不停靠(新会话/刚「新对话」
   * 后的空态不必入册);重插刷新 LRU 热度,超上限逐出最旧条目。返回本次停靠的快照
   * (未停靠为 null)——openChat 用它判「重按同句取面板当前历史」(store 里可能是
   * 旧份)。
   */
  #parkChatConversation(): { sentenceId: string; history: ChatTurn[] } | null {
    const active = this.chatPanel?.activeConversation();
    if (active === null || active === undefined) return null;
    if (active.history.length === 0) return null;
    this.chatConversations.delete(active.sentenceId);
    this.chatConversations.set(active.sentenceId, active.history);
    while (this.chatConversations.size > MAX_STORED_CHAT_CONVERSATIONS) {
      const oldest = this.chatConversations.keys().next().value;
      if (oldest === undefined) break;
      this.chatConversations.delete(oldest);
    }
    return { sentenceId: active.sentenceId, history: active.history };
  }

  /**
   * 追问轮的段落级上下文(2026-11-28 spec):current 恒取本句所在块的整段文本,
   * before/after 取文档序前后各一段,封顶截断由 chat-surroundings 的纯函数完成。
   * 候选集常规会话来自 `this.blocks`(performScan 即全量注册,视口只管派发解析);
   * 轻量会话(未做过全页扫描)合并一次性只读扫描的缓存。邻段一律按
   * compareDocumentPosition 的文档序取,不用 Map 插入序——轻量→全量升级与
   * 突变重插都会让插入序错位,静默喂错「上一段」正是本特性要修的失败模式。
   */
  #chatSurroundingsFor(sentence: SentenceRecord): ChatSurroundings {
    const block = this.blocks.get(sentence.blockId);
    // 句子必有所在块(删块的 flushMutations 必同时删句);防御分支宁缺上下文
    // 也不猜——空对象过不了 SW 守卫的「至少一键在场」,宁可被拒也不发错的段。
    if (block === undefined) return {};
    const candidates: SurroundingCandidate[] = [...this.blocks.values()].map((record) => ({
      element: record.candidate.element,
      text: record.candidate.text,
    }));
    if (!this.scanned) {
      const inventory = this.chatScanCandidates ?? this.scan(this.document);
      this.chatScanCandidates = inventory;
      // 去重按 element 身份交给 documentOrderedNeighbors;块候选在前,同元素
      // 保留块侧那份。HTMLElement 收窄与 registerCandidates 同款。
      for (const candidate of inventory) {
        if (isHTMLElement(candidate.element)) {
          candidates.push({ element: candidate.element, text: candidate.text });
        }
      }
    }
    const neighbors = documentOrderedNeighbors(candidates, {
      element: block.candidate.element,
      text: block.candidate.text,
    });
    return buildChatSurroundings({
      neighbors: { before: neighbors.before?.text, after: neighbors.after?.text },
      currentText: block.candidate.text,
      anchorText: sentence.input.text,
    });
  }

  /**
   * 追问一轮:面板先落用户轮与 pending 回答轮,再发 CHAT_ASK。history 取自面板
   * 当前会话(currentConversation 已裁剪且不含本轮的悬空用户轮);两 turn 的落账
   * 由面板自身完成(appendUserTurn/completeAssistantTurn 直接写面板历史)。
   */
  async askChat(sentenceId: string, question: string): Promise<void> {
    const panel = this.chatPanel;
    // 无打开的会话(从未点「问」):没有可发的上下文,直接返回。
    if (panel === undefined) return;
    const conversation = panel.currentConversation();
    const sentence = this.sentences.get(sentenceId);
    if (conversation === null) return;
    if (sentence === undefined || sentence.core === undefined) {
      // 原句中途失效(core 被清,如块被还原重扫):给一句提示而不是静默吞掉这一问;
      // failAssistantTurn 在无 pending 轮时只画错误气泡,不污染面板历史。
      panel.failAssistantTurn(conversation.conversationId, "原句已失效：请重新解析后再提问");
      return;
    }
    const conversationId = conversation.conversationId;
    panel.appendUserTurn(question);
    panel.beginAssistantTurn(conversationId);
    const request = this.pageRequest({
      type: "CHAT_ASK",
      conversationId,
      context: {
        kind: "sentence",
        sentence: sentence.input,
        core: sentence.core,
        // 段落级参考上下文:本段 + 文档序前后各一段(截断在 content 侧完成)。
        surroundings: this.#chatSurroundingsFor(sentence),
      },
      history: conversation.history,
      question,
    });
    // 不占用 operationVersion:无关的 core/detail 轮转不得作废在飞的对话;换会话后的
    // 迟到响应由面板 conversationId 把关。stop() 清空 pendingRequestIds,响应自然落地即弃。
    const response = await this.send(request, this.operationVersion);
    if (response === undefined) return;
    if (response.type === "CHAT_RESULT") {
      panel.completeAssistantTurn(conversationId, response.answer);
      return;
    }
    // ERROR(及协议外不该出现的响应形态)统一进失败气泡;responseErrorMessage 对
    // ERROR 恰为 `${code}：${message}`。
    panel.failAssistantTurn(conversationId, responseErrorMessage(response));
  }

  /** CHAT_STREAM 分发:转发面板按 conversationId 渲染,未知 id(旧会话迟到流)由面板丢弃。 */
  onChatStreamPush(push: ChatStreamPush): void {
    this.chatPanel?.renderStreamedText(push.conversationId, push.text);
  }

  invalidateBlock(blockId: string): void {
    const block = this.blocks.get(blockId);
    if (block === undefined) return;
    block.operationVersion = ++this.operationVersion;
    block.replacement.restore();
    this.viewport.invalidate(blockId);
    for (const sentence of block.sentences) {
      sentence.core = undefined;
      this.transition(sentence, "stale");
      this.prefetcher?.discard(sentence.input.sentenceId);
    }
    this.emitStatus();
  }

  private async registerCandidates(candidates: readonly CandidateBlock[]): Promise<void> {
    let windowStartedAt = this.now();
    for (const candidate of candidates) {
      if (!isHTMLElement(candidate.element)) continue;
      const sentenceParts = segmentBlock(candidate.text);
      const sentences: SentenceRecord[] = [];
      for (const [order, part] of sentenceParts.entries()) {
        const sentenceId = await this.sentenceIdFactory({
          sessionId: this.documentId,
          blockId: candidate.id,
          order,
          normalizedText: part.text.trim().replace(/\s+/gu, " "),
        });
        const sentence: SentenceRecord = {
          input: { sentenceId, text: part.text, tokens: tokenize(part.text) },
          phase: "discovered",
          blockId: candidate.id,
        };
        sentences.push(sentence);
        this.sentences.set(sentenceId, sentence);
        this.options.onTransition?.(sentenceId, "discovered");
        if (this.now() - windowStartedAt >= 8) {
          await this.yieldNow();
          windowStartedAt = this.now();
        }
      }
      if (sentences.length === 0) continue;
      const learningBlock = (
        this.options.learningBlockFactory ??
        (() =>
          new SyntaxLearningBlock(
            this.document,
            this.cloudSpeakerFactory === undefined
              ? undefined
              : {
                  // hooks 必须传给工厂登记进单例:丢掉它,云端音频 onended 的
                  // settle 广播就是空集合,朗读按钮永远不会复位(E2E 抓到过)。
                  speakerFactory: (hooks: SpeakerHooks) =>
                    this.cloudSpeakerFactory?.(hooks) ?? null,
                },
          ))
      )();
      learningBlock.setExpectedSentenceIds(sentences.map(({ input }) => input.sentenceId));
      const replacement = (this.options.replacementFactory ?? (() => new BlockReplacement()))();
      const marker = (this.options.markerFactory ?? (() => new BlockActivityMarker()))();
      this.blocks.set(candidate.id, {
        candidate: { ...candidate, element: candidate.element },
        sentences,
        learningBlock,
        replacement,
        marker,
        operationVersion: this.operationVersion,
      });
    }
  }

  /**
   * @param force     绕过暂停门（用户显式发起或「重新解析」）
   * @param immediate 跳过合批窗口。单块的用户动作（选中/悬停/右键）要立即发；
   *                  「重新解析」虽然也是用户发起，但它是整屏批量操作，合批更快。
   */
  private queueVisibleBlock(blockId: string, force = false, immediate = force): void {
    const block = this.blocks.get(blockId);
    if (block === undefined || this.state === "stopped") return;
    if (this.state === "paused" && !force) {
      this.pausedBlocks.add(blockId);
      return;
    }
    if (
      block.sentences.every(
        ({ phase }) => phase === "ready" || phase === "failed" || phase === "skipped",
      )
    ) {
      return;
    }
    // 「重新解析」与用户显式发起的解析不进窗口:前者带的 bypassCache 是请求级
    // 标记，混进合批会波及别的块；后者用户正在等，不该为省 token 让他多等。
    if (immediate) {
      void this.analyzeBlocks([block], true);
      return;
    }
    this.enqueueForBatch(block);
  }

  /**
   * 视口的 rootMargin 是 100%，一次会放出十几个段落，而一个段落常常只有 1-2 句。
   * 逐段发的话，2,210 字符的固定指令要在每条请求里重付一遍——单句请求里它占 82%。
   * 攒到上限或窗口到期再发，请求数和总 prefill 都能大幅下降。
   */
  private enqueueForBatch(block: BlockRecord): void {
    const offscreen = !this.viewport.isVisible(
      block.replacement.currentElement(block.candidate.element),
    );
    const bypassCache = block.bypassCacheOnce === true;
    const key = `${String(offscreen)}:${String(bypassCache)}`;
    const sentences = block.sentences.length;
    const pending = this.pendingBatches.get(key);
    if (pending === undefined) {
      // 先入表再起定时器:反过来的话，同步触发的定时器会在条目写入前就跑
      // flushBatch，找不到东西直接返回，这一批就永远发不出去了。
      const entry = {
        blocks: [block],
        sentences,
        offscreen,
        bypassCache,
        timer: 0 as unknown as ReturnType<typeof setTimeout>,
      };
      this.pendingBatches.set(key, entry);
      entry.timer = this.scheduleTimeout(() => this.flushBatch(key), this.batchWindowMs);
    } else if (!pending.blocks.includes(block)) {
      // 同一个块在窗口里被入队两次(视口重复回调、重连补发)只算一份:重复条目会让
      // 这条请求把同一句带上两遍，还会虚报句数提前把窗口挤爆。
      pending.blocks.push(block);
      pending.sentences += sentences;
    }
    const current = this.pendingBatches.get(key);
    if (current !== undefined && current.sentences >= MAX_SENTENCES_PER_REQUEST) {
      this.flushBatch(key);
    }
  }

  private flushBatch(key: string): void {
    const pending = this.pendingBatches.get(key);
    if (pending === undefined) return;
    this.pendingBatches.delete(key);
    this.cancelTimeout(pending.timer);
    void this.analyzeBlocks(pending.blocks, false);
  }

  /**
   * 一条 ANALYZE_CORE 覆盖一批块。响应回来后按块分发并各自 finishBlock——
   * 每个块保有自己的 operationVersion 守卫，期间被失效的块会被跳过。
   *
   * 已有一趟在飞的块不进这一批:同一批句子再发一条请求,一是白付一次上游调用(一句失败
   * 就要付三次的来路),二是换代会把先到的那条响应整条作废,用户反倒从头再等一轮。它们
   * 改挂等待链,落地后再看还有没有未结的句子(见 `redispatchAfterInFlight`)。
   */
  private async analyzeBlocks(
    blocks: readonly BlockRecord[],
    userInitiated: boolean,
  ): Promise<void> {
    const dispatchable: BlockRecord[] = [];
    for (const block of blocks) {
      if (dispatchable.includes(block)) continue;
      if (block.inFlight === undefined) dispatchable.push(block);
      else this.redispatchAfterInFlight(block);
    }
    if (dispatchable.length === 0) return;
    const dispatch = this.dispatchBlocks(dispatchable, userInitiated);
    for (const block of dispatchable) block.inFlight = dispatch;
    try {
      await dispatch;
    } finally {
      // 认准是自己那趟才摘:后来者的所有权不能被先行者的收尾清掉。
      for (const block of dispatchable) {
        if (block.inFlight === dispatch) block.inFlight = undefined;
      }
    }
  }

  /**
   * 在飞那趟落地之后再看这个块:响应正常到齐时句子都已入终态，`queueVisibleBlock` 的
   * 终态闸门会拦下这一次补发;只有那条响应被换代丢弃、或 SW 半路被回收时才真的补发一次。
   */
  private redispatchAfterInFlight(block: BlockRecord): void {
    const blockId = block.candidate.id;
    const inFlight = block.inFlight;
    if (inFlight === undefined || this.redispatchWaiters.has(blockId)) return;
    this.redispatchWaiters.add(blockId);
    const release = (): void => {
      this.redispatchWaiters.delete(blockId);
      this.queueVisibleBlock(blockId);
    };
    // 两个分支都要接:下发链上的异常不该变成页面里的未捕获拒绝。
    void inFlight.then(release, release);
  }

  private async dispatchBlocks(
    blocks: readonly BlockRecord[],
    userInitiated: boolean,
  ): Promise<void> {
    const bypassCache = blocks.some((block) => block.bypassCacheOnce === true);
    for (const block of blocks) block.bypassCacheOnce = undefined;
    const version = ++this.operationVersion;
    for (const block of blocks) block.operationVersion = version;

    // 每块各自的失败清单:超长句在发请求前就判失败，不占用配额。
    const failuresByBlock = new Map<BlockRecord, SentenceFailure[]>(
      blocks.map((block) => [block, []]),
    );
    const outgoingByBlock = new Map<BlockRecord, SentenceRecord[]>();
    for (const block of blocks) {
      const outgoing: SentenceRecord[] = [];
      for (const sentence of block.sentences) {
        this.transition(sentence, "cache-check");
        if (normalizedLength(sentence.input.text) > 2_000) {
          this.transition(sentence, "validating");
          failuresByBlock.get(block)!.push({
            sentenceId: sentence.input.sentenceId,
            sentence: sentence.input.text,
            message: TOO_LONG_MESSAGE,
          });
          sentence.failureMessage = TOO_LONG_MESSAGE;
          this.transition(sentence, "failed");
        } else {
          this.transition(sentence, "queued");
          outgoing.push(sentence);
        }
      }
      outgoingByBlock.set(block, outgoing);
    }

    const allOutgoing = blocks.flatMap((block) => outgoingByBlock.get(block)!);
    if (allOutgoing.length === 0) {
      for (const block of blocks) this.finishBlock(block, failuresByBlock.get(block)!);
      return;
    }
    for (const sentence of allOutgoing) this.transition(sentence, "requesting");

    // 屏外预取块与用户正在读的段落曾同为 visible-core，只按 FIFO 排；从页面中部启动时
    // 上一屏会插在眼前这段之前。显式发起的解析(选中/悬停/右键/重新解析)一律不降级——
    // 选区锚点这类元素可能压根不在视口里。合批时整批同属一个 offscreen 分桶。
    const offscreen =
      !userInitiated &&
      blocks.every(
        (block) =>
          !this.viewport.isVisible(block.replacement.currentElement(block.candidate.element)),
      );
    const request = this.pageRequest({
      type: "ANALYZE_CORE",
      sentences: allOutgoing.map(({ input }) => input),
      ...(bypassCache ? { bypassCache: true as const } : {}),
      ...(offscreen ? { offscreen: true as const } : {}),
    });
    const response = await this.send(request, version);
    if (response === undefined || this.isStopped()) return;

    const analyses = response.type === "CORE_RESULT" ? response.analyses : [];
    const cacheOnly = response.type === "CORE_RESULT" && response.cacheOnly === true;
    if (cacheOnly) this.cacheOnly = true;
    const failureMessages = sentenceFailureMessages(response);

    for (const block of blocks) {
      // 逐块校验版本:合批期间某个块被失效(如内容变动)时只跳过它，不连累同批。
      if (block.operationVersion !== version) continue;
      const outgoing = outgoingByBlock.get(block)!;
      const failures = failuresByBlock.get(block)!;
      for (const sentence of outgoing) this.transition(sentence, "validating");
      for (const sentence of outgoing) {
        const analysis = analyses.find(
          ({ sentenceId }) => sentenceId === sentence.input.sentenceId,
        );
        if (analysis === undefined) {
          if (cacheOnly) {
            // 纯缓存会话未命中不算失败：不标红、不给重试。部分命中时未命中句以纯原文
            // 参与替换；整块全未命中则由 finishBlock 的守卫保持页面原始 DOM。
            block.learningBlock.renderSkipped(sentence.input.sentenceId, sentence.input.text);
            this.transition(sentence, "skipped");
            continue;
          }
          const failureMessage = sentenceFailureMessage(
            response,
            sentence.input.sentenceId,
            failureMessages,
          );
          failures.push({
            sentenceId: sentence.input.sentenceId,
            sentence: sentence.input.text,
            message: failureMessage,
          });
          sentence.failureMessage = failureMessage;
          this.transition(sentence, "failed");
          continue;
        }
        try {
          block.learningBlock.renderCore(sentence.input.text, sentence.input.tokens, analysis);
          sentence.core = analysis;
          this.transition(sentence, "ready");
          this.prefetcher?.enqueue(sentence.input, analysis);
        } catch {
          failures.push({
            sentenceId: sentence.input.sentenceId,
            sentence: sentence.input.text,
            message: MISSING_RESULT_MESSAGE,
          });
          sentence.failureMessage = MISSING_RESULT_MESSAGE;
          this.transition(sentence, "failed");
        }
      }
      this.finishBlock(block, failures);
    }
  }

  private finishBlock(block: BlockRecord, failures: readonly SentenceFailure[]): void {
    const original = block.candidate.element;
    if (!isHTMLElement(original)) return;
    // 纯缓存会话整块未命中：替换成纯文本副本会丢失页面原有标记，保持原 DOM。
    if (block.sentences.length > 0 && block.sentences.every(({ phase }) => phase === "skipped")) {
      this.emitStatus();
      return;
    }
    if (failures.length > 0) {
      block.replacement.showPartialFailure(original, block.learningBlock, failures);
    } else if (block.learningBlock.isReadyToReplace()) {
      block.replacement.show(original, block.learningBlock);
    }
    this.refreshBlockActivity(block.candidate.id);
    this.emitStatus();
  }

  /**
   * 块级「进行中」状态:块内任一句在 requesting 就打标。挂载点取当前呈现元素,
   * 流式换成卡片之后标记自动跟过去。
   */
  private refreshBlockActivity(blockId: string): void {
    const block = this.blocks.get(blockId);
    if (block === undefined) return;
    if (!block.sentences.some(({ phase }) => phase === "requesting")) {
      block.marker.clear();
      return;
    }
    const target = block.replacement.currentElement(block.candidate.element);
    if (isHTMLElement(target)) block.marker.mark(target);
  }

  private transition(sentence: SentenceRecord, phase: SentencePhase): void {
    sentence.phase = phase;
    this.refreshBlockActivity(sentence.blockId);
    this.options.onTransition?.(sentence.input.sentenceId, phase);
    this.emitStatus();
  }

  private pageRequest<
    T extends Omit<RequestMessage, "version" | "requestId" | "tabId" | "documentId">,
  >(body: T): RequestMessage {
    return {
      ...body,
      version: MESSAGE_VERSION,
      requestId: `${this.documentId}:${++this.requestCounter}`,
      tabId: this.options.tabId,
      documentId: this.documentId,
    } as RequestMessage;
  }

  private async send(
    request: RequestMessage,
    version: number,
  ): Promise<ResponseMessage | undefined> {
    this.pendingRequestIds.set(request.requestId, version);
    try {
      const response = await this.options.transport.send(request);
      if (
        response.version !== MESSAGE_VERSION ||
        response.requestId !== request.requestId ||
        this.pendingRequestIds.get(request.requestId) !== version
      ) {
        return undefined;
      }
      return response;
    } finally {
      this.pendingRequestIds.delete(request.requestId);
    }
  }

  private locateSentence(
    sentenceId: string,
  ): { block: BlockRecord; sentence: SentenceRecord } | undefined {
    const sentence = this.sentences.get(sentenceId);
    if (sentence === undefined) return undefined;
    for (const block of this.blocks.values()) {
      if (block.sentences.includes(sentence)) return { block, sentence };
    }
    return undefined;
  }

  private selectionTarget(): Node | null {
    const selection = this.document.getSelection();
    return selection?.anchorNode ?? null;
  }

  private createSelectionAnchor(text: string): HTMLElement {
    const anchor = this.document.createElement("span");
    anchor.dataset.syntaxLearningSelectionAnchor = "true";
    anchor.textContent = text;
    this.document.body.append(anchor);
    this.ephemeralSelectionAnchors.add(anchor);
    return anchor;
  }

  private readonly recordContextTarget = (event: Event): void => {
    if (this.state !== "stopped") this.contextTarget = event.target;
  };

  private readonly handleDetailEvent = (event: Event): void => {
    if (!(event instanceof CustomEvent)) return;
    void this.requestDetail(event.detail as SyntaxFocusEventDetail);
  };

  /** 句头「问」按钮的追问请求(syntax-detail-request 同款挂法,detail 带 sentenceId)。 */
  private readonly handleChatEvent = (event: Event): void => {
    if (!(event instanceof CustomEvent)) return;
    const detail = event.detail as Partial<SyntaxChatRequestEventDetail>;
    if (typeof detail.sentenceId !== "string") return;
    // anchor(点击坐标)形状校验后透传;键盘/桩不带或形状不对则不带,面板保持原位。
    const anchor =
      typeof detail.anchor?.x === "number" && typeof detail.anchor?.y === "number"
        ? { x: detail.anchor.x, y: detail.anchor.y }
        : undefined;
    this.openChat(detail.sentenceId, anchor);
  };

  private readonly handleCorrectionEvent = (event: Event): void => {
    if (!(event instanceof CustomEvent)) return;
    const detail = event.detail as SyntaxFocusEventDetail;
    const located = this.locateSentence(detail.sentenceId);
    if (located?.sentence.core === undefined) {
      void this.retryCore(detail.sentenceId);
    } else {
      void this.resolveRetryInteraction(detail);
    }
  };

  /**
   * 详解错误态的「重新解析」是纯重试:直接重发 detail。纠正通道只属于显式
   * `syntax-correction-request` 入口——曾经的「重试前弹 prompt 收集纠正描述」
   * 在错误场景无从答起(用户还没见过任何解析结果),2026-11-16 真机反馈后移除。
   */
  private async resolveRetryInteraction(detail: SyntaxFocusEventDetail): Promise<void> {
    await this.requestDetail(detail);
  }

  private readonly handleExplicitCorrectionEvent = (event: Event): void => {
    if (!(event instanceof CustomEvent)) return;
    const detail = event.detail as { sentenceId?: unknown; feedback?: unknown };
    if (typeof detail.sentenceId !== "string" || typeof detail.feedback !== "string") return;
    void this.submitCorrection(detail.sentenceId, detail.feedback);
  };

  private async retryCore(sentenceId: string): Promise<void> {
    const located = this.locateSentence(sentenceId);
    if (located === undefined) return;
    if (this.state !== "running") {
      located.block.learningBlock.resetRetry(sentenceId, "会话已暂停");
      return;
    }
    const { block, sentence } = located;
    const version = ++this.operationVersion;
    block.operationVersion = version;
    this.transition(sentence, "queued");
    this.transition(sentence, "requesting");
    const request = this.pageRequest({ type: "ANALYZE_CORE", sentences: [sentence.input] });
    const response = await this.send(request, version);
    if (response === undefined || block.operationVersion !== version || this.isStopped()) {
      return;
    }
    this.transition(sentence, "validating");
    const analysis =
      response.type === "CORE_RESULT"
        ? response.analyses.find(({ sentenceId: id }) => id === sentenceId)
        : undefined;
    if (analysis === undefined) {
      if (response.type === "CORE_RESULT" && response.cacheOnly === true) {
        // 纯缓存会话里重试（如 TOO_LONG 失败句）仍未命中：与 analyzeBlock 同语义，
        // 转 skipped 而非 failed，也不再触发失败替换。
        block.learningBlock.renderSkipped(sentenceId, sentence.input.text);
        this.transition(sentence, "skipped");
        this.finishBlock(block, []);
        return;
      }
      this.transition(sentence, "failed");
      sentence.failureMessage = responseErrorMessage(response);
      this.finishBlock(block, [
        { sentenceId, sentence: sentence.input.text, message: responseErrorMessage(response) },
      ]);
      return;
    }
    block.learningBlock.renderCore(sentence.input.text, sentence.input.tokens, analysis);
    sentence.core = analysis;
    this.transition(sentence, "ready");
    this.prefetcher?.enqueue(sentence.input, analysis);
    this.finishBlock(block, []);
  }

  private installMutationObserver(): void {
    this.mutationObserver = new MutationObserver((mutations) => {
      for (const mutation of mutations) {
        const target =
          mutation.target instanceof Element ? mutation.target : mutation.target.parentElement;
        if (target === null) continue;
        let matchedBlockRoot: ParentNode | null = null;
        for (const [blockId, block] of this.blocks) {
          if (block.candidate.element === target || block.candidate.element.contains(target)) {
            this.changedBlockIds.add(blockId);
            matchedBlockRoot = block.candidate.element.parentElement ?? block.candidate.element;
          }
        }
        const root: ParentNode | null =
          matchedBlockRoot ??
          (mutation.type === "characterData"
            ? (target.parentElement ?? target)
            : (mutation.target as ParentNode));
        if (root !== null) this.mutationRoots.add(root);
      }
      if (
        (this.changedBlockIds.size === 0 && this.mutationRoots.size === 0) ||
        this.mutationTimer !== undefined
      ) {
        return;
      }
      this.mutationTimer = this.scheduleTimeout(() => {
        this.mutationTimer = undefined;
        void this.flushMutations();
      }, 100);
    });
    this.mutationObserver.observe(this.document.documentElement, {
      childList: true,
      characterData: true,
      subtree: true,
    });
  }

  private async flushMutations(): Promise<void> {
    const changed = [...this.changedBlockIds];
    const roots = [...this.mutationRoots];
    this.changedBlockIds.clear();
    this.mutationRoots.clear();
    for (const blockId of changed) {
      const old = this.blocks.get(blockId);
      if (old === undefined) continue;
      this.invalidateBlock(blockId);
      for (const sentence of old.sentences) this.sentences.delete(sentence.input.sentenceId);
      this.blocks.delete(blockId);
    }
    const discovered = new Map<string, CandidateBlock>();
    // 轻量会话（未做全页扫描）只解析悬停那一段：突变不得自动发现新内容并触发解析。
    if (this.scanned) {
      for (const root of roots) {
        for (const candidate of this.scan(root)) {
          if (!this.blocks.has(candidate.id)) discovered.set(candidate.id, candidate);
        }
      }
    }
    const candidates = [...discovered.values()];
    await this.registerCandidates(candidates);
    this.viewport.observe(candidates);
  }

  private async reconnectDelay(delay: number): Promise<void> {
    await new Promise<void>((resolve) => {
      const timer: { value?: ReturnType<typeof setTimeout> } = {};
      timer.value = this.scheduleTimeout(() => {
        if (timer.value !== undefined) this.reconnectTimers.delete(timer.value);
        resolve();
      }, delay);
      this.reconnectTimers.add(timer.value);
    });
  }

  private unfinishedBlockIds(): string[] {
    return [...this.blocks.values()].flatMap((block) =>
      block.sentences.some(
        ({ phase }) => phase !== "ready" && phase !== "failed" && phase !== "skipped",
      )
        ? [block.candidate.id]
        : [],
    );
  }

  private resumeUnfinishedAfterReconnect(): void {
    for (const blockId of this.unfinishedBlockIds()) {
      if (this.state === "paused") this.pausedBlocks.add(blockId);
      else if (this.state === "running") this.queueVisibleBlock(blockId);
    }
  }

  private readonly handleStreamPush = (
    push: CoreStreamPush | DetailStreamPush | ChatStreamPush,
  ): void => {
    if (push.documentId !== this.documentId) return;
    if (push.type === "CORE_STREAM") {
      this.applyStreamedCore(push.sentenceId, push.components);
      return;
    }
    if (push.type === "CHAT_STREAM") {
      this.onChatStreamPush(push);
      return;
    }
    this.applyStreamedDetail(push.sentenceId, push.focus, push.structures);
  };

  /**
   * 未校验的详解结构:只把已到的标注画进已打开的面板，替换掉"正在加载"。
   * 完整响应到齐后由 renderDetail 覆盖，语法点与整体说明届时才有。
   */
  applyStreamedDetail(
    sentenceId: string,
    focus: TokenRange,
    structures: readonly DetailStructure[],
  ): void {
    if (this.state !== "running" || structures.length === 0) return;
    const detailKey = `${sentenceId}:${focus.startToken}:${focus.endToken}`;
    // 面板已被关闭或已被别的点击取代时，迟到的分片不该再画。
    if (!this.detailVersions.has(detailKey)) return;
    const located = this.locateSentence(sentenceId);
    if (located === undefined) return;
    try {
      located.block.learningBlock.renderDetailStructures(sentenceId, focus, structures);
    } catch {
      // 渲染层拒绝这批暂定结构:放弃预览，等完整结果。
    }
  }

  /**
   * 未经整句校验的暂定成分:只用于让段落尽早出现在页面上。相位保持 requesting，
   * 所以它不计入 ready，也不会让会话被判为已完成;完整响应到齐后会用已校验结果再
   * 渲染一次覆盖掉。
   */
  applyStreamedCore(sentenceId: string, components: readonly CoreComponent[]): void {
    if (this.state !== "running" || components.length === 0) return;
    const located = this.locateSentence(sentenceId);
    if (located === undefined || located.sentence.phase !== "requesting") return;
    const { block, sentence } = located;
    const provisionalAnalysis: CoreAnalysis = {
      schemaVersion: CORE_SCHEMA_VERSION,
      sentenceId,
      components: [...components],
      modelProfileId: this.selectedProfileId ?? "streaming",
    };
    try {
      block.learningBlock.renderCore(
        sentence.input.text,
        sentence.input.tokens,
        provisionalAnalysis,
      );
    } catch {
      // 渲染层拒绝这批暂定成分:放弃预览，等完整结果，不要把异常冒到端口回调里。
      return;
    }
    if (!block.replacement.active) {
      block.replacement.showPreview(block.candidate.element, block.learningBlock);
    }
    // 预览换上卡片之后原文已被藏起来,标记得跟到当前呈现元素上。
    this.refreshBlockActivity(block.candidate.id);
  }

  private readonly handleTransportDisconnect = (): void => {
    void this.reconnectAndResume();
  };

  /**
   * 一次 SW 回收常连着来好几个断开事件(重连上又断)。重连计划不许重入:每跑一遍都会
   * 把未结的块补发一次，同一批句子于是要多付几次上游调用。
   */
  private async reconnectAndResume(): Promise<void> {
    if (this.reconnecting) return;
    if (this.isStopped() || this.options.transport.reconnect === undefined) return;
    this.reconnecting = true;
    try {
      const delays = [0, 250, 500, 1_000];
      for (const delay of delays) {
        if (this.isStopped()) return;
        if (delay > 0) await this.reconnectDelay(delay);
        if (this.isStopped()) return;
        try {
          await this.options.transport.reconnect();
          // 官方调用可能已记账；断线后只恢复端口，等待用户显式重试。
          if (!this.documentId.startsWith("official:")) this.resumeUnfinishedAfterReconnect();
          return;
        } catch {
          // The bounded retry schedule handles transient worker startup races.
        }
      }
      // 重连彻底失败:相位会停在 requesting,标记不清就会一直亮在页面上。
      for (const block of this.blocks.values()) block.marker.clear();
    } finally {
      this.reconnecting = false;
    }
  }

  private emitStatus(): void {
    this.options.onStatus?.(this.status);
  }

  private isStopped(): boolean {
    return this.state === "stopped";
  }
}
