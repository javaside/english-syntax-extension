import type { ExtensionError } from "../shared/errors";
import { ERROR_CODES } from "../shared/errors";
import { GrammarRole } from "../shared/grammar";
import {
  isBlockDiagnosis,
  isChatStreamPush,
  isCoreSentenceFailure,
  isCoreStreamPush,
  isDetailStreamPush,
  isRequestMessage,
} from "../shared/protocol";
import type {
  ChatStreamPush,
  DiagnosisExplanation,
  CoreStreamPush,
  DetailStreamPush,
  RequestMessage,
  ResponseMessage,
  SessionDiagnosisSnapshot,
  SessionStatus,
} from "../shared/protocol";
import { CORE_SCHEMA_VERSION, MESSAGE_VERSION } from "../shared/versions";
import { diagnoseElement, recordDiagnosisTarget, resolveDiagnosisTarget } from "./block-diagnosis";
import { DiagnosisPanel } from "./diagnosis-panel";
import { installHoverTracker } from "./hover-target";
import { SyntaxProgressPill } from "./progress-pill";
import { SessionController } from "./session-controller";
import { createCloudSpeaker, createSpeaker, defaultSynthesis } from "./speech";
import type { RuntimeTransport, SessionControllerOptions } from "./session-controller";

interface RoutedController {
  readonly status: SessionStatus;
  /** 诊断等页面侧一次性请求复用会话通道（S5）：绝不能另开 transport/端口。 */
  readonly transport: RuntimeTransport;
  diagnosisSnapshot(element: Element | null): SessionDiagnosisSnapshot;
  start(options?: { prefetchDetail?: boolean }): Promise<void>;
  enableCloudTts(
    factory: (hooks: import("./speech").SpeakerHooks) => import("./speech").Speaker | null,
  ): void;
  pause(): void;
  resume(): void;
  stop(): void;
  parseSelection(selectionText: string): Promise<ExtensionError | undefined>;
  parseContextBlock(): Promise<ExtensionError | undefined>;
  parseHoveredBlock(): Promise<ExtensionError | undefined>;
  reanalyzeVisible(): void;
  switchProfile(profileId: string): void;
}

export interface ContentScriptRouterOptions {
  controllerFactory?: (options: SessionControllerOptions) => RoutedController;
  transportFactory?: (tabId: number, documentId: string) => RuntimeTransport;
  relayStatus?: (documentId: string, status: SessionStatus) => void;
  /** 悬停目标解析器:由内容脚本装载时安装(见 hover-target.ts,冷启动前就得记指针位置)。 */
  hoverTarget?: () => Element | null;
}

function invalidMessage(requestId = "invalid-message"): ResponseMessage {
  return {
    version: MESSAGE_VERSION,
    requestId,
    type: "ERROR",
    error: {
      code: "MALFORMED_MESSAGE",
      message: "内容脚本收到不合协议的消息",
      retryable: false,
    },
  };
}

function errorResponse(requestId: string, error: ExtensionError): ResponseMessage {
  return { version: MESSAGE_VERSION, requestId, type: "ERROR", error };
}

function channelError(requestId = "channel-error"): ResponseMessage {
  return errorResponse(requestId, {
    code: "NETWORK_ERROR",
    message: "扩展消息通道中断",
    retryable: true,
  });
}

function statusResponse(requestId: string, status: SessionStatus): ResponseMessage {
  return { version: MESSAGE_VERSION, requestId, type: "SESSION_STATUS", status };
}

function ack(request: RequestMessage): ResponseMessage {
  return {
    version: MESSAGE_VERSION,
    requestId: request.requestId,
    type: "ACK",
    acknowledgedType: request.type,
  };
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function isSafeInteger(value: unknown): value is number {
  return Number.isSafeInteger(value) && (value as number) >= 0;
}

function isRange(
  value: unknown,
): value is Record<string, unknown> & { startToken: number; endToken: number } {
  return (
    isRecord(value) &&
    isSafeInteger(value.startToken) &&
    isSafeInteger(value.endToken) &&
    value.startToken <= value.endToken
  );
}

function isCoreAnalysis(value: unknown): boolean {
  return (
    isRecord(value) &&
    value.schemaVersion === CORE_SCHEMA_VERSION &&
    typeof value.sentenceId === "string" &&
    value.sentenceId.length > 0 &&
    typeof value.modelProfileId === "string" &&
    value.modelProfileId.length > 0 &&
    Array.isArray(value.components) &&
    value.components.every(
      (component) =>
        isRange(component) &&
        typeof component.role === "string" &&
        Object.values(GrammarRole).includes(component.role as GrammarRole) &&
        typeof component.translation === "string",
    )
  );
}

function isDetailAnalysis(value: unknown): boolean {
  return (
    isRecord(value) &&
    typeof value.sentenceId === "string" &&
    value.sentenceId.length > 0 &&
    typeof value.modelProfileId === "string" &&
    value.modelProfileId.length > 0 &&
    isRange(value.focus) &&
    Array.isArray(value.structures) &&
    value.structures.every(
      (structure) =>
        isRange(structure) &&
        isRecord(structure) &&
        typeof structure.role === "string" &&
        typeof structure.explanation === "string",
    ) &&
    Array.isArray(value.grammarPoints) &&
    value.grammarPoints.every((point) => typeof point === "string") &&
    typeof value.explanation === "string"
  );
}

function isSessionStatus(value: unknown): value is SessionStatus {
  return (
    isRecord(value) &&
    (value.state === "stopped" || value.state === "running" || value.state === "paused") &&
    isSafeInteger(value.discovered) &&
    isSafeInteger(value.queued) &&
    isSafeInteger(value.ready) &&
    isSafeInteger(value.failed) &&
    (value.cacheOnly === undefined || value.cacheOnly === true) &&
    (value.detailTotal === undefined || isSafeInteger(value.detailTotal)) &&
    (value.detailReady === undefined || isSafeInteger(value.detailReady)) &&
    (value.detailFailed === undefined || isSafeInteger(value.detailFailed)) &&
    (value.profileId === undefined || typeof value.profileId === "string")
  );
}

function isExtensionError(value: unknown): value is ExtensionError {
  return (
    isRecord(value) &&
    typeof value.code === "string" &&
    ERROR_CODES.includes(value.code as ExtensionError["code"]) &&
    typeof value.message === "string" &&
    typeof value.retryable === "boolean" &&
    (value.details === undefined || isRecord(value.details))
  );
}

/**
 * DIAGNOSIS_RESULT.model 的小守卫：协议层的 isBlockDiagnosis 只管 diagnosis 载荷，
 * 模型解释的形状在这里独立把关（三层校验的 content 层一环）。
 */
function isDiagnosisExplanation(value: unknown): value is DiagnosisExplanation {
  return (
    isRecord(value) &&
    typeof value.likelyCause === "string" &&
    typeof value.explanation === "string" &&
    Array.isArray(value.suggestions) &&
    value.suggestions.every((item) => typeof item === "string")
  );
}

/** 云端朗读的用户可见提示口(回落告警/来源指示;installContentScript 创建胶囊后绑定)。 */
let notifyTtsFallback: ((reason: string) => void) | undefined;

/** 云端朗读单例(每 content script 实例 = 每 document 一份,spec 裁决 1)。 */
let cloudSpeakerSingleton: import("./speech").CloudSpeakerHandle | null = null;

export function cloudSpeakerFor(
  controller: {
    transport: { send: (message: RequestMessage) => Promise<unknown> };
  },
  tabId: number,
  documentId: string,
): (hooks: import("./speech").SpeakerHooks) => import("./speech").Speaker | null {
  if (cloudSpeakerSingleton === null) {
    const synth = async (text: string): Promise<import("./speech").CloudSynthesisResult> => {
      if (documentId.startsWith("official:")) return { error: "官方模式不支持云朗读" };
      const response = (await controller.transport.send({
        version: 1,
        requestId: `tts:${crypto.randomUUID()}`,
        type: "TTS_SYNTHESIZE",
        tabId,
        documentId,
        text,
      })) as { type?: string; audioBase64?: string; mime?: string; error?: { code?: string } };
      if (
        response?.type === "TTS_AUDIO" &&
        typeof response.audioBase64 === "string" &&
        typeof response.mime === "string"
      ) {
        return { audioBase64: response.audioBase64, mime: response.mime };
      }
      return { error: response?.error?.code ?? "NETWORK_ERROR" };
    };
    cloudSpeakerSingleton = createCloudSpeaker(synth, {
      // 本地兜底:onEnd 由 CloudSpeaker 接线——回落播完广播复位各块按钮,
      // stop/接管也会先停掉它(与纯本地 Speaker 的停止语义一致)。
      createLocalFallback: (hooks) => createSpeaker(defaultSynthesis(), hooks),
      onFallbackNotice: (reason) => {
        // 云端失败已回落本地出声;真机教训:只写 console 用户完全看不见,
        // 表现就是「无声又无提示」——必须给页面可见反馈(胶囊提示一次)。
        console.info(`[句法学习] 云端语音源不可用(${reason}),已回落本地语音`);
        notifyTtsFallback?.(`⚠ 云端语音不可用(${reason})，已用本地语音朗读`);
      },
      onCloudPlayback: () => {
        notifyTtsFallback?.("☁ 云端语音");
      },
    });
  }
  return (hooks) => {
    const speaker = cloudSpeakerSingleton;
    if (speaker !== null) speaker.registerHooks(hooks);
    return speaker;
  };
}

export function isRuntimeResponse(value: unknown, requestId: string): value is ResponseMessage {
  if (
    !isRecord(value) ||
    value.version !== MESSAGE_VERSION ||
    value.requestId !== requestId ||
    typeof value.type !== "string"
  ) {
    return false;
  }
  switch (value.type) {
    case "OFFICIAL_STATUS":
      return false; // 设置页专用
    case "ACK":
      return typeof value.acknowledgedType === "string";
    case "TTS_AUDIO":
      return typeof value.audioBase64 === "string" && typeof value.mime === "string";
    case "SESSION_STATUS":
      return isSessionStatus(value.status);
    case "CORE_RESULT":
      return (
        Array.isArray(value.analyses) &&
        value.analyses.every(isCoreAnalysis) &&
        // 三层校验的 content 层一环：逐句失败清单形状由协议层守卫把关，
        // 漏了会把 SW 的真实失败原因静默替换成 ERROR。
        (value.failures === undefined ||
          (Array.isArray(value.failures) && value.failures.every(isCoreSentenceFailure))) &&
        (value.error === undefined || isExtensionError(value.error))
      );
    case "CHAT_RESULT":
      // 三层校验的 content 层一环：追问对话回包按会话 id 对账，answer 只要求是串
      // （空回答由面板按错误路径呈现，不算协议形状问题）。
      return (
        typeof value.conversationId === "string" &&
        value.conversationId.length > 0 &&
        typeof value.answer === "string"
      );
    case "DETAIL_RESULT":
      return isDetailAnalysis(value.analysis);
    case "SENTENCE_DETAILS_RESULT":
      return isSafeInteger(value.succeeded) && isSafeInteger(value.failed);
    case "CACHE_STATS":
      return (
        isRecord(value.stats) &&
        isSafeInteger(value.stats.entries) &&
        isSafeInteger(value.stats.estimatedBytes) &&
        isSafeInteger(value.stats.limitBytes)
      );
    case "PROFILE_TEST_RESULT":
      return (
        typeof value.profileId === "string" &&
        typeof value.success === "boolean" &&
        (value.latencyMs === undefined || isSafeInteger(value.latencyMs)) &&
        (value.jsonSchemaSupport === undefined ||
          value.jsonSchemaSupport === "supported" ||
          value.jsonSchemaSupport === "unsupported") &&
        (value.error === undefined || isExtensionError(value.error))
      );
    case "DIAGNOSIS_RESULT":
      return (
        isBlockDiagnosis(value.diagnosis) &&
        (value.model === undefined || isDiagnosisExplanation(value.model)) &&
        (value.modelError === undefined || isExtensionError(value.modelError)) &&
        (value.profile === undefined ||
          (isRecord(value.profile) && typeof value.profile.model === "string"))
      );
    case "ERROR":
      return isExtensionError(value.error);
    default:
      return false;
  }
}

interface RuntimeWatchdogPort {
  onDisconnect: { addListener(listener: () => void): void };
  onMessage: { addListener(listener: (message: unknown) => void): void };
  disconnect(): void;
}

export interface ContentRuntimeApi {
  connect(connectInfo: { name: string }): RuntimeWatchdogPort;
  sendMessage(message: unknown): Promise<unknown>;
}

function chromeRuntimeApi(): ContentRuntimeApi {
  return {
    connect: (connectInfo) => {
      const port = chrome.runtime.connect(connectInfo);
      return {
        disconnect: () => port.disconnect(),
        onMessage: {
          addListener: (listener) => port.onMessage.addListener(listener),
        },
        onDisconnect: {
          addListener: (listener) =>
            port.onDisconnect.addListener(() => {
              // 页面进 bfcache 时 Chrome 会关闭端口并设置 lastError;onDisconnect
              // 回调里不读它就会在控制台打 "Unchecked runtime.lastError"。
              void chrome.runtime.lastError;
              listener();
            }),
        },
      };
    },
    sendMessage: (message) => chrome.runtime.sendMessage(message),
  };
}

export class ChromeRuntimeTransport implements RuntimeTransport {
  private requestCounter = 0;
  private readonly disconnectHandlers = new Set<() => void>();
  private readonly streamHandlers = new Set<
    (push: CoreStreamPush | DetailStreamPush | ChatStreamPush) => void
  >();
  private watchdog?: RuntimeWatchdogPort;

  constructor(
    private readonly tabId: number,
    private readonly documentId: string,
    private readonly runtime: ContentRuntimeApi = chromeRuntimeApi(),
  ) {
    this.connectWatchdog();
  }

  async send(message: RequestMessage): Promise<ResponseMessage> {
    let response: unknown;
    try {
      response = await this.runtime.sendMessage(message);
    } catch {
      // Service Worker 被回收或消息通道未回包即关闭（"listener indicated an
      // asynchronous response…"）：转成可重试错误走既有失败/重试路径，
      // 而不是让拒绝沿调用链冒成页面里的未捕获异常。
      if (this.documentId.startsWith("official:"))
        return errorResponse(message.requestId, {
          code: "NETWORK_ERROR",
          message: "官方请求中断，可能已扣费，请确认余额后手动重试",
          retryable: false,
        });
      return channelError(message.requestId);
    }
    if (!isRuntimeResponse(response, message.requestId)) {
      return invalidMessage(message.requestId);
    }
    return response;
  }

  cancelDocument(): void {
    const message: RequestMessage = {
      version: MESSAGE_VERSION,
      requestId: `${this.documentId}:cancel:${++this.requestCounter}`,
      type: "STOP_SESSION",
      tabId: this.tabId,
      documentId: this.documentId,
    };
    void this.runtime.sendMessage(message).catch(() => undefined);
  }

  onDisconnect(handler: () => void): () => void {
    this.disconnectHandlers.add(handler);
    return () => this.disconnectHandlers.delete(handler);
  }

  /**
   * 流式分片走的是端口推送，不是 sendMessage 的响应，所以 isRuntimeResponse 那套
   * switch 不适用——这里用 isCoreStreamPush / isDetailStreamPush / isChatStreamPush
   * 单独把关。注册签名与分发集合同为三种推送的联合类型（RuntimeTransport.onStream
   * 已同步 widen）。
   */
  onStream(
    handler: (push: CoreStreamPush | DetailStreamPush | ChatStreamPush) => void,
  ): () => void {
    this.streamHandlers.add(handler);
    return () => this.streamHandlers.delete(handler);
  }

  reconnect(): void {
    this.connectWatchdog();
  }

  dispose(): void {
    const watchdog = this.watchdog;
    this.watchdog = undefined;
    this.disconnectHandlers.clear();
    this.streamHandlers.clear();
    watchdog?.disconnect();
  }

  private connectWatchdog(): void {
    const watchdog = this.runtime.connect({ name: `syntax-learning:${this.documentId}` });
    this.watchdog = watchdog;
    watchdog.onMessage.addListener((message) => {
      const push = isCoreStreamPush(message)
        ? message
        : isDetailStreamPush(message)
          ? message
          : isChatStreamPush(message)
            ? message
            : undefined;
      if (push === undefined || push.documentId !== this.documentId) return;
      for (const handler of this.streamHandlers) handler(push);
    });
    watchdog.onDisconnect.addListener(() => {
      if (this.watchdog !== watchdog) return;
      this.watchdog = undefined;
      for (const handler of this.disconnectHandlers) handler();
    });
  }
}

/** SW 右键菜单下发的诊断页面命令（不含页面侧自己发的 EXPLAIN_DIAGNOSIS——那是出站）。 */
type DiagnoseBlockRequest = Extract<RequestMessage, { type: "DIAGNOSE_BLOCK" }>;

export class ContentScriptRouter {
  private readonly controllers = new Map<string, RoutedController>();
  private diagnosisPanelInstance?: DiagnosisPanel;
  private diagnosisRequestCounter = 0;

  constructor(private readonly options: ContentScriptRouterOptions = {}) {}

  /** 诊断面板惰性单例（评审 I2）：首次诊断才建 host，不占冷启动预算。 */
  private diagnosisPanel(): DiagnosisPanel {
    if (this.diagnosisPanelInstance === undefined) {
      this.diagnosisPanelInstance = new DiagnosisPanel();
    }
    return this.diagnosisPanelInstance;
  }

  /**
   * 诊断编排：本地证据立即上屏（show 不等模型），模型解释走会话 transport 的
   * EXPLAIN_DIAGNOSIS——S5：复用 controller 的 transport，绝不 new 一个新的
   * （新 transport 会开第二个 watchdog 端口，SW onConnect 无条件覆写
   * documentPorts，会话流式推送被劫持）。
   */
  private async runDiagnosis(request: DiagnoseBlockRequest): Promise<void> {
    const panel = this.diagnosisPanel();
    const controller = this.controller(request.tabId, request.documentId);
    const { element, source } = resolveDiagnosisTarget();
    const diagnosis = diagnoseElement({
      target: element,
      targetSource: source,
      ...(request.selectionText === undefined ? {} : { selectionText: request.selectionText }),
      document,
      sessionSnapshot: (target) => controller.diagnosisSnapshot(target),
      url: location.href,
    });
    panel.show(diagnosis);
    const requestId = `${request.documentId}:diagnosis:${++this.diagnosisRequestCounter}`;
    panel.trackRequest(requestId);
    const response = await controller.transport.send({
      version: MESSAGE_VERSION,
      requestId,
      type: "EXPLAIN_DIAGNOSIS",
      tabId: request.tabId,
      documentId: request.documentId,
      diagnosis,
    });
    if (response.type === "DIAGNOSIS_RESULT") {
      panel.updateModel({
        requestId,
        ...(response.model === undefined ? {} : { model: response.model }),
        ...(response.modelError === undefined ? {} : { modelError: response.modelError }),
        ...(response.profile === undefined ? {} : { profile: response.profile }),
      });
      return;
    }
    panel.updateModel({
      requestId,
      modelError:
        response.type === "ERROR"
          ? response.error
          : {
              code: "INVALID_MODEL_OUTPUT",
              message: "响应不是 DIAGNOSIS_RESULT",
              retryable: false,
            },
    });
  }

  async route(value: unknown): Promise<ResponseMessage> {
    if (
      !isRequestMessage(value) ||
      value.type === "OFFICIAL_ACCOUNT" ||
      (value.type === "START_SESSION" && ("generation" in value || "cacheOnly" in value)) ||
      !("documentId" in value) ||
      !("tabId" in value)
    ) {
      const requestId =
        typeof value === "object" &&
        value !== null &&
        typeof (value as { requestId?: unknown }).requestId === "string"
          ? (value as { requestId: string }).requestId
          : undefined;
      return invalidMessage(requestId);
    }
    const request = value;
    if (
      request.type === "ANALYZE_CORE" ||
      request.type === "ANALYZE_DETAIL" ||
      request.type === "REANALYZE_WITH_FEEDBACK" ||
      request.type === "EXPLAIN_DIAGNOSIS" ||
      request.type === "CHAT_ASK" ||
      request.type === "TTS_SYNTHESIZE"
    ) {
      return invalidMessage(request.requestId);
    }
    // 处理中抛异常也必须回包：route 的调用方（onMessage 监听器）已向发送方承诺
    // 异步响应，悬空会让 SW 侧报 "message channel closed"、页面侧留未捕获拒绝。
    try {
      const controller = this.controller(request.tabId, request.documentId);
      switch (request.type) {
        case "START_SESSION":
          // 无条件装配云端单例:云端与否由 SW 每次实时决定(未配置/禁用回
          // CONFIG_MISSING,CloudSpeaker 静默回落本地)——配置变化下一次点击
          // 即生效,不再依赖会话重启(真机教训:「先开始学习后配置」永远踩坑)。
          controller.enableCloudTts(cloudSpeakerFor(controller, request.tabId, request.documentId));
          await controller.start({ prefetchDetail: request.prefetchDetail === true });
          return statusResponse(request.requestId, controller.status);
        case "PAUSE_SESSION":
          controller.pause();
          return statusResponse(request.requestId, controller.status);
        case "STOP_SESSION":
          controller.stop();
          // The cloud synth closure captures the old document and its transport.
          cloudSpeakerSingleton = null;
          this.controllers.delete(request.documentId);
          return statusResponse(request.requestId, controller.status);
        case "GET_SESSION_STATUS":
          return statusResponse(request.requestId, controller.status);
        case "PARSE_SELECTION": {
          const error = await controller.parseSelection(request.selectionText);
          return error === undefined ? ack(request) : errorResponse(request.requestId, error);
        }
        case "PARSE_CONTEXT_BLOCK": {
          const error = await controller.parseContextBlock();
          return error === undefined ? ack(request) : errorResponse(request.requestId, error);
        }
        case "PARSE_HOVERED_BLOCK": {
          const error = await controller.parseHoveredBlock();
          return error === undefined ? ack(request) : errorResponse(request.requestId, error);
        }
        case "DIAGNOSE_BLOCK": {
          // 诊断编排是页面侧主动：本地证据立即上屏，模型解释走 EXPLAIN_DIAGNOSIS。
          // 不 await——页面命令只承诺"已受理"（ack），模型结果经面板回调呈现。
          void this.runDiagnosis(request);
          return ack(request);
        }
        case "REANALYZE_VISIBLE":
          controller.reanalyzeVisible();
          return statusResponse(request.requestId, controller.status);
        case "SWITCH_PROFILE":
          controller.switchProfile(request.profileId);
          return ack(request);
        default:
          return invalidMessage();
      }
    } catch {
      return channelError(request.requestId);
    }
  }

  private controller(tabId: number, documentId: string): RoutedController {
    const existing = this.controllers.get(documentId);
    if (existing !== undefined) return existing;
    const transport = (
      this.options.transportFactory ??
      ((nextTabId, nextDocumentId) => new ChromeRuntimeTransport(nextTabId, nextDocumentId))
    )(tabId, documentId);
    const controller = (
      this.options.controllerFactory ??
      ((controllerOptions) => new SessionController(controllerOptions))
    )({
      tabId,
      documentId,
      transport,
      hoverTarget: this.options.hoverTarget,
      onStatus: (status) => this.options.relayStatus?.(documentId, status),
    });
    // 所有会话形态(整页/Alt+T 悬停/选区/右键)一律接云端单例:云端与否由 SW
    // 每次点击实时读配置决定——配置一变下一次点击即生效,与会话形态、启动
    // 顺序完全解耦(真机教训:「先学习后配置」「只用 Alt+T」两类都踩过坑)。
    controller.enableCloudTts(cloudSpeakerFor(controller, tabId, documentId));
    this.controllers.set(documentId, controller);
    return controller;
  }
}

function isExplicitParseCommand(message: unknown): boolean {
  const type = isRecord(message) ? message.type : undefined;
  return (
    type === "PARSE_HOVERED_BLOCK" || type === "PARSE_SELECTION" || type === "PARSE_CONTEXT_BLOCK"
  );
}

function installContentScript(): void {
  if (typeof chrome === "undefined" || chrome.runtime?.onMessage === undefined) return;
  if (document.documentElement.dataset.syntaxLearningExtension === "ready") return;
  let statusCounter = 0;
  const pill = new SyntaxProgressPill();
  notifyTtsFallback = (reason) => pill.notice(reason);
  // 先挂指针追踪:快捷键冷启动时会话还不存在,那时才开始记就晚了。
  const hoverTarget = installHoverTracker(document);
  // 诊断落点：contextmenu 捕获监听，与 SessionController 的 contextTarget 无关——
  // 那个只在会话运行时记录，而「识别不出段落」的用户多半没启动会话（spec D1）。
  document.addEventListener("contextmenu", recordDiagnosisTarget, true);
  const router = new ContentScriptRouter({
    hoverTarget,
    relayStatus: (documentId, status) => {
      pill.update(status);
      const message: ResponseMessage = {
        version: MESSAGE_VERSION,
        requestId: `${documentId}:status:${++statusCounter}`,
        type: "SESSION_STATUS",
        status,
      };
      void chrome.runtime.sendMessage(message).catch(() => undefined);
    },
  });
  chrome.runtime.onMessage.addListener((message, _sender, sendResponse) => {
    void router.route(message).then((response) => {
      // 三个显式手势(快捷键 / 解析选中文本 / 解析此区域)的失败都只能在页面里就地说:
      // 快捷键根本没有反馈渠道,右键菜单也只反馈「已触发」,而 SW 会丢弃页面命令的响应。
      // 于是「该段已解析」「未找到可解析的段落」「请先启动学习模式」全都要走胶囊。
      if (isExplicitParseCommand(message) && response.type === "ERROR") {
        pill.notice(response.error.message);
      }
      sendResponse(response);
    });
    return true;
  });
  document.documentElement.dataset.syntaxLearningExtension = "ready";
}

installContentScript();
