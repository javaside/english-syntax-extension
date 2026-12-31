import {
  ConfigRepository,
  officialBuild,
  type ModelProfile,
  type PublicModelProfile,
  type TtsSourceConfig,
} from "../background/config-repository";
import { hostPermissionPattern, normalizeBaseUrl } from "../background/base-url";
import { AnalysisCache } from "../background/analysis-cache";
import {
  exportCacheFile,
  importCacheFile,
  type CacheExportFile,
  type ImportFailureReason,
  type ImportReport,
} from "./cache-transfer";
import type { ExtensionErrorCode } from "../shared/errors";
import type { CacheStats, ResponseMessage } from "../shared/protocol";
import { MESSAGE_VERSION } from "../shared/versions";

const CACHE_LIMITS = [10, 50, 100, 200] as const;
/** 硅基流动预置音色(spec 2026-11-18:请求时拼模型前缀,这里只存短名)。 */
const TTS_VOICES = ["anna", "alex", "benjamin", "charles", "david", "diana"] as const;
const TTS_DEFAULT_BASE_URL = "https://api.siliconflow.cn/v1";
const TTS_DEFAULT_MODEL = "FunAudioLLM/CosyVoice2-0.5B";
const FORBIDDEN_HEADERS = new Set([
  "authorization",
  "host",
  "content-length",
  "origin",
  "x-syntax-request-id",
]);

export interface ProfileTestResult {
  success: boolean;
  jsonSchemaSupport?: "supported" | "unsupported";
  error?: ExtensionErrorCode;
  /** HTTP status returned by the provider, when the failure carried one. */
  status?: number;
  /** Short provider error detail for display; never contains credentials. */
  detail?: string;
}

import { learningStatus } from "../shared/learning-status";
import type { AccountAction, OfficialStatus } from "../shared/protocol";
interface OfficialPanel {
  origin: string;
  account: (action: AccountAction, generation?: string) => Promise<OfficialStatus>;
  observe?: (listener: (generation: string, ready: boolean) => void) => void;
}
export interface OptionsDependencies {
  official?: OfficialPanel;
  listProfiles: () => Promise<PublicModelProfile[]>;
  getProfile: (profileId: string) => Promise<ModelProfile | undefined>;
  saveProfile: (profile: ModelProfile) => Promise<void>;
  requestPermission: (originPattern: string) => Promise<boolean>;
  testProfile: (profileId: string) => Promise<ProfileTestResult>;
  getCacheStats: () => Promise<CacheStats>;
  clearCache: (generation?: string) => Promise<void>;
  getCacheLimitMb: () => Promise<number>;
  setCacheLimitMb: (limitMb: number) => Promise<void>;
  getActiveProfileId: () => Promise<string | undefined>;
  setActiveProfile: (profileId: string) => Promise<void>;
  confirm: (message: string) => boolean;
  exportCacheFile: (generation?: string) => Promise<CacheExportFile>;
  importCacheFile: (text: string, generation?: string) => Promise<ImportReport>;
  getPrefetchDetail: () => Promise<boolean>;
  setPrefetchDetail: (enabled: boolean, generation?: string) => Promise<void>;
  getStreamRendering: () => Promise<boolean>;
  setStreamRendering: (enabled: boolean) => Promise<void>;
  getTtsSource: () => Promise<TtsSourceConfig | undefined>;
  saveTtsSource: (config: TtsSourceConfig) => Promise<void>;
}

function element<K extends keyof HTMLElementTagNameMap>(
  tagName: K,
  className?: string,
  text?: string,
): HTMLElementTagNameMap[K] {
  const node = document.createElement(tagName);
  if (className !== undefined) node.className = className;
  if (text !== undefined) node.textContent = text;
  return node;
}

function field(labelText: string, input: HTMLElement): HTMLDivElement {
  const wrapper = element("div", "options-page__field");
  const label = element("label", "options-page__label", labelText);
  label.htmlFor = input.id;
  wrapper.append(label, input);
  return wrapper;
}

function input(id: string, type = "text"): HTMLInputElement {
  const node = element("input", "options-page__input");
  node.id = id;
  node.type = type;
  return node;
}

function requestId(prefix: string): string {
  return `${prefix}:${crypto.randomUUID()}`;
}

function connectionMessage(result: ProfileTestResult): string {
  if (result.success) {
    return result.jsonSchemaSupport === "unsupported"
      ? "连接成功，配置可用。（该服务不提供 JSON Schema 严格模式，已自动采用兼容模式，属正常情况，不影响任何功能；DeepSeek 等多数服务均如此。）"
      : "连接成功，模型支持 JSON Schema。";
  }
  const providerDetail = (): string => {
    const parts = [
      ...(result.status === undefined ? [] : [`HTTP ${result.status}`]),
      ...(result.detail === undefined ? [] : [result.detail.slice(0, 200)]),
    ];
    return parts.length === 0 ? "" : `（${parts.join("：")}）`;
  };
  switch (result.error) {
    case "HOST_PERMISSION_DENIED":
      return "未获得模型地址访问权限，请允许后重试。";
    case "AUTH_FAILED":
      // 403 多为服务端来源（Origin）拦截而非凭据问题：扩展请求自带
      // chrome-extension:// Origin，本地 Ollama 默认不放行，误导去查 Key 会白忙。
      return result.status === 403
        ? "服务器拒绝了请求（HTTP 403）。若使用本地 Ollama，请设置环境变量 " +
            'OLLAMA_ORIGINS="chrome-extension://*" 并重启 Ollama 后重试；' +
            "其他服务请检查其来源白名单或 API Key。"
        : "鉴权失败，请检查 API Key。";
    case "MODEL_NOT_FOUND":
      return `未找到指定模型，请检查 Model 名称。${providerDetail()}`;
    case "INVALID_MODEL_OUTPUT":
      return "模型未能返回有效 JSON，请更换模型或兼容服务。";
    case "REQUEST_TIMEOUT":
      return "连接超时，请检查地址或增大超时时间。";
    default:
      return result.status === undefined
        ? `网络连接失败，请检查 Base URL 和网络。${providerDetail()}`
        : `服务返回错误${providerDetail()}，请检查 Base URL、Model 和请求头。`;
  }
}

function cacheSize(bytes: number): string {
  return `${(bytes / 1_000_000).toFixed(1)} MB`;
}

export async function createOptionsPage(
  root: HTMLElement,
  dependencies: OptionsDependencies,
): Promise<void> {
  root.textContent = "";
  root.className = "options-page";
  root.dataset.focusStyle = "visible";

  const heading = element("h1", "options-page__title", "模型设置");
  const intro = element(
    "p",
    "options-page__intro",
    "配置 OpenAI-compatible 模型，并管理本地分析缓存。",
  );
  const warning = element(
    "p",
    "options-page__warning",
    "chrome.storage.local 不是系统级加密保险箱。API Key 只应保存在个人可信设备上。",
  );
  warning.setAttribute("role", "note");

  const profileSection = element("section", "options-page__panel");
  profileSection.setAttribute("aria-labelledby", "options-profile-heading");
  const profileHeading = element("h2", "options-page__section-title", "模型配置");
  profileHeading.id = "options-profile-heading";
  const savedLabel = element("label", "options-page__label", "已保存配置");
  savedLabel.htmlFor = "options-saved-profile";
  const savedSelect = element("select", "options-page__select");
  savedSelect.id = "options-saved-profile";
  savedSelect.append(element("option", undefined, "新建配置"));
  savedSelect.options[0]!.value = "";

  const form = element("form", "options-page__form");
  const idInput = input("options-profile-id", "hidden");
  const nameInput = input("options-profile-name");
  nameInput.required = true;
  const baseUrlInput = input("options-base-url", "url");
  baseUrlInput.required = true;
  baseUrlInput.placeholder = "https://api.example.com/v1";
  const apiKeyInput = input("options-api-key", "password");
  apiKeyInput.autocomplete = "off";
  // The key is never redisplayed after saving; the placeholder explains that
  // leaving the field empty keeps the stored key.
  const API_KEY_REQUIRED_HINT = "必填";
  const API_KEY_SAVED_HINT = "已保存（出于安全不回显），留空表示沿用原 Key";
  apiKeyInput.placeholder = API_KEY_REQUIRED_HINT;
  const modelInput = input("options-model");
  modelInput.required = true;
  const reasoningHint = element(
    "p",
    "options-page__hint",
    '扩展默认要求模型不做思考（请求带 reasoning_effort: "none"）：思考模型会为一句话生成上万 token 推理，实测单句 153 秒、超过超时上限，表现为整页无译文。端点不接受该参数时会自动去掉并重发，无需手动设置。',
  );
  const timeoutInput = input("options-timeout", "number");
  timeoutInput.required = true;
  timeoutInput.min = "5";
  timeoutInput.max = "120";
  timeoutInput.value = "45";

  const headersFieldset = element("fieldset", "options-page__headers");
  const headersLegend = element("legend", "options-page__label", "自定义请求头（可选）");
  const headerRows = element("div", "options-page__header-rows");
  const addHeaderButton = element("button", "options-page__secondary", "添加请求头");
  addHeaderButton.type = "button";
  addHeaderButton.dataset.action = "add-header";
  headersFieldset.append(headersLegend, headerRows, addHeaderButton);

  const result = element("p", "options-page__result");
  result.dataset.connectionResult = "";
  result.setAttribute("role", "status");
  result.setAttribute("aria-live", "polite");
  const actions = element("div", "options-page__actions");
  const saveButton = element("button", "options-page__primary", "保存配置");
  saveButton.type = "submit";
  const testButton = element("button", "options-page__secondary", "测试连接");
  testButton.type = "button";
  testButton.dataset.action = "test-profile";
  const activateButton = element("button", "options-page__secondary", "设为启用");
  activateButton.type = "button";
  activateButton.dataset.action = "activate-profile";
  activateButton.disabled = true;
  actions.append(saveButton, testButton, activateButton);
  form.append(
    idInput,
    field("显示名称", nameInput),
    field("Base URL", baseUrlInput),
    field("API Key", apiKeyInput),
    field("Model", modelInput),
    field("请求超时（秒）", timeoutInput),
    reasoningHint,
    headersFieldset,
    actions,
    result,
  );
  profileSection.append(profileHeading, savedLabel, savedSelect, form);

  // 「朗读语音源」节:云端神经 TTS(OpenAI 兼容 /v1/audio/speech),默认关。
  const ttsSection = element("section", "options-page__panel");
  ttsSection.setAttribute("aria-labelledby", "options-tts-heading");
  const ttsHeading = element("h2", "options-page__section-title", "朗读语音源");
  ttsHeading.id = "options-tts-heading";
  const ttsEnabledLabel = element("label", "options-page__label");
  const ttsEnabledInput = element("input");
  ttsEnabledInput.type = "checkbox";
  ttsEnabledInput.dataset.ttsEnabled = "";
  ttsEnabledLabel.append(ttsEnabledInput, document.createTextNode(" 使用云端语音朗读"));
  const ttsHint = element(
    "p",
    "options-page__hint",
    "配置 OpenAI 兼容语音合成端点（如硅基流动）后，朗读改用云端神经语音，音质远超系统语音；云端失败自动回落本地语音。默认关闭，关闭时与现状完全一致。配置在下次「开始学习」时生效。",
  );
  const ttsBaseUrlInput = input("options-tts-base-url", "url");
  ttsBaseUrlInput.placeholder = TTS_DEFAULT_BASE_URL;
  const ttsApiKeyInput = input("options-tts-api-key", "password");
  ttsApiKeyInput.autocomplete = "off";
  ttsApiKeyInput.placeholder = API_KEY_REQUIRED_HINT;
  const ttsModelInput = input("options-tts-model");
  ttsModelInput.placeholder = TTS_DEFAULT_MODEL;
  const ttsVoiceSelect = element("select", "options-page__select");
  ttsVoiceSelect.id = "options-tts-voice";
  ttsVoiceSelect.dataset.ttsVoice = "";
  for (const voice of TTS_VOICES) {
    const option = element("option", undefined, voice);
    option.value = voice;
    ttsVoiceSelect.append(option);
  }
  const ttsResult = element("p", "options-page__result");
  ttsResult.dataset.ttsResult = "";
  ttsResult.setAttribute("role", "status");
  ttsResult.setAttribute("aria-live", "polite");
  const ttsSaveButton = element("button", "options-page__primary", "保存语音源");
  ttsSaveButton.type = "button";
  ttsSaveButton.dataset.action = "save-tts";
  const ttsTestButton = element("button", "options-page__secondary", "测试语音");
  ttsTestButton.type = "button";
  ttsTestButton.dataset.action = "test-tts";
  const ttsActions = element("div", "options-page__actions");
  ttsActions.append(ttsSaveButton, ttsTestButton);
  ttsSection.append(
    ttsHeading,
    ttsEnabledLabel,
    ttsHint,
    field("语音服务地址", ttsBaseUrlInput),
    field("语音密钥", ttsApiKeyInput),
    field("语音模型", ttsModelInput),
    field("音色", ttsVoiceSelect),
    ttsActions,
    ttsResult,
  );

  const cacheSection = element("section", "options-page__panel");
  cacheSection.setAttribute("aria-labelledby", "options-cache-heading");
  const cacheHeading = element("h2", "options-page__section-title", "分析缓存");
  cacheHeading.id = "options-cache-heading";
  const cacheStats = element("p", "options-page__cache-stats", "正在读取缓存…");
  const cacheLimitLabel = element("label", "options-page__label", "缓存上限");
  cacheLimitLabel.htmlFor = "options-cache-limit";
  const cacheLimit = element("select", "options-page__select");
  cacheLimit.id = "options-cache-limit";
  for (const limit of CACHE_LIMITS) {
    const option = element("option", undefined, `${limit} MB`);
    option.value = String(limit);
    cacheLimit.append(option);
  }
  const cacheHint = element(
    "p",
    "options-page__hint",
    "新上限会保存，并在后台缓存下次打开时生效。",
  );
  const prefetchLabel = element("label", "options-page__label");
  const prefetchInput = element("input");
  prefetchInput.type = "checkbox";
  prefetchInput.dataset.prefetchDetail = "";
  prefetchLabel.append(prefetchInput, document.createTextNode(" 预载成分详解"));
  const prefetchHint = element(
    "p",
    "options-page__hint",
    "开启后每句解析完成即自动生成全部成分详解并入缓存（可随导出分享）；token 消耗数倍于仅核心解析。下次点击「开始学习」生效。",
  );
  const streamLabel = element("label", "options-page__label");
  const streamInput = element("input");
  streamInput.type = "checkbox";
  streamInput.dataset.streamRendering = "";
  streamLabel.append(streamInput, document.createTextNode(" 流式渲染"));
  const streamHint = element(
    "p",
    "options-page__hint",
    "开启后段落边生成边显示，成分逐个出现，不必等整段解析完。少数 OpenAI 兼容端点不接受流式请求（尤其与 JSON Schema 同用），扩展会自动改回整段返回；若显示异常可在此关闭。",
  );
  const clearButton = element("button", "options-page__danger", "清空缓存");
  clearButton.type = "button";
  clearButton.dataset.action = "clear-cache";
  const exportButton = element("button", "options-page__secondary", "导出缓存");
  exportButton.type = "button";
  exportButton.dataset.action = "export-cache";
  const importButton = element("button", "options-page__secondary", "导入缓存");
  importButton.type = "button";
  importButton.dataset.action = "import-cache";
  const importInput = element("input");
  importInput.type = "file";
  importInput.accept = ".json,application/json";
  importInput.dataset.importInput = "";
  importInput.hidden = true;
  const clearStatus = element("p", "options-page__result");
  clearStatus.setAttribute("role", "status");
  cacheSection.append(
    cacheHeading,
    cacheStats,
    cacheLimitLabel,
    cacheLimit,
    cacheHint,
    prefetchLabel,
    prefetchHint,
    streamLabel,
    streamHint,
    clearButton,
    exportButton,
    importButton,
    importInput,
    clearStatus,
  );
  root.append(heading, intro, warning, profileSection, ttsSection, cacheSection);
  let displayed: OfficialStatus | undefined;
  const official = dependencies.official;
  if (official) {
    const panel = element("section", "options-page__panel");
    const status = element("p");
    status.setAttribute("role", "status");
    const clear = input("official-clear", "checkbox");
    const label = element("label");
    label.append(clear, "退出时清除此官方账号的本机分析缓存（默认保留）");
    heading.textContent = "伴读设置";
    intro.hidden = true;
    const customPrefetchHint = prefetchHint.textContent;
    const customStreamHint = streamHint.textContent;
    const showForm = (show: boolean) => {
      warning.hidden = profileSection.hidden = ttsSection.hidden = !show;
      prefetchHint.textContent = show
        ? customPrefetchHint
        : "开启后，每句解析完成时会自动生成并保存全部成分详解，额外消耗积分。下次点击「开始学习」生效。";
      streamHint.textContent = show
        ? customStreamHint
        : "开启后，句子成分会逐个显示，不必等整段解析完。若显示异常，可关闭此选项。";
    };
    showForm(false);
    const link = (path: string, text: string) => {
      const a = element("a", undefined, text);
      a.href = official.origin + path;
      a.target = "_blank";
      a.rel = "noopener noreferrer";
      return a;
    };
    const sample = link("/sample", "打开示例");
    const actions = element("div", "options-page__actions");
    const account = element("details");
    account.hidden = true;
    account.append(element("summary", undefined, "账号与退出"), label);
    const privacy = element("details");
    privacy.append(
      element("summary", undefined, "官方服务如何使用数据？"),
      element(
        "p",
        undefined,
        "手动开始后，待解析文本及必要上下文会发送至官方服务器和平台选用的第三方 AI 服务。请在官网账号页查看数据处理范围。个人积分大于 0 时可发起请求，已发请求按实际用量扣分，余额可能为负。每天 UTC 00:00 重置，负数不结转。平台总预算和追问额度另有限制，预载详解会额外消耗积分。官方服务不支持模型诊断解释和云朗读。登录凭据保存在本机扩展存储中，并非加密保险箱。",
      ),
    );
    const accountLink = link("/account", "查看用量与设备");
    actions.append(sample, accountLink);
    panel.append(
      element("h2", "options-page__section-title", "学习服务"),
      status,
      actions,
      account,
      privacy,
    );
    const buttons = new Map<AccountAction, HTMLButtonElement>();
    function present(result: OfficialStatus) {
      const custom = result.mode === "custom" && result.customSelected === true;
      const info = learningStatus(result);
      accountLink.textContent = info.accountAction ?? "查看用量与设备";
      showForm(custom);
      const active = !custom && info.available;
      sample.className = active ? "options-page__primary" : "";
      const login = buttons.get("login")!;
      login.hidden = !info.login;
      login.textContent = custom ? "登录并切换到官方服务" : (info.login ?? "");
      login.className = !custom && info.login ? "options-page__primary" : "";
      buttons.get("official")!.hidden = !custom || !!info.login;
      buttons.get("custom")!.hidden = custom;
      const check = buttons.get("status")!;
      check.hidden = custom || result.state === "signedOut";
      check.className = !custom && !info.login && !active ? "options-page__primary" : "";
      account.hidden = buttons.get("logout")!.hidden = !result.accountId;
      if (account.hidden) account.open = false;
      status.textContent =
        (custom
          ? "当前使用自配模型。" +
            (result.state === "expired"
              ? "官方授权已失效，不影响自配模型。"
              : result.state === "refreshUnknown"
                ? info.message
                : result.accountId
                  ? "官方账号已连接，切换后才会使用。"
                  : "")
          : info.message) +
        (active
          ? "。回到英文网页，点击扩展选择「开始学习」，或将鼠标停在一段英文上按 Alt+T。"
          : "") +
        (result.revokeFailed ? " 请前往官网账号页撤销设备授权。" : "");
    }
    let revision = 0;
    let mutating = false;
    const controls = (busy: boolean) => {
      for (const button of panel.querySelectorAll("button"))
        button.disabled = busy || (!displayed && button.id !== "official-status");
      clear.disabled = busy || !displayed?.accountId;
      for (const field of [prefetchInput, clearButton, importButton, exportButton])
        field.disabled =
          busy || !displayed || (displayed.mode === "official" && !displayed.accountId);
    };
    const run = async (action: AccountAction, afterIncompleteLogin = false) => {
      const current = ++revision;
      const expected = displayed?.generation;
      controls(true);
      status.textContent = "处理中…";
      try {
        if (action === "login" && !(await dependencies.requestPermission(official.origin + "/*"))) {
          if (current === revision) status.textContent = "未授权访问官方服务";
          return;
        }
        if (current !== revision) return;
        mutating = action !== "status";
        const result = mutating
          ? await official.account(action, expected)
          : await official.account(action);
        if (current !== revision) return;
        if (expected !== result.generation) clear.checked = false;
        // 先登记返回代次：预载读取期间忽略自身 learningReady，外部换号仍可抢占。
        displayed = result;
        mutating = false;
        const enabled = await dependencies.getPrefetchDetail();
        if (current !== revision) return;
        prefetchInput.checked = enabled;
        void refreshStats().catch(() => {
          cacheStats.textContent = "统计暂不可用";
        });
        present(result);
        if (afterIncompleteLogin && result.mode === "custom" && result.generation === expected)
          status.textContent += "官方登录未完成。如需使用官方服务，请重新登录。";
      } catch {
        if (current !== revision) return;
        if (action === "login" && displayed?.mode === "custom") {
          // 取消授权可能没有换代通知；只重读状态，不重放账号操作。
          mutating = false;
          void run("status", true);
          return;
        }
        displayed = undefined;
        showForm(false);
        buttons.get("status")!.hidden = false;
        clear.checked = false;
        status.textContent =
          action === "logout" || action === "logoutClear"
            ? "退出未确认，请点击「重新检查」核对账号。若本地清除失败，请前往官网账号页撤销设备授权。"
            : "操作失败，请点击「重新检查」核对账号。";
      } finally {
        if (current === revision) {
          mutating = false;
          controls(false);
        }
      }
    };
    for (const [action, text] of [
      ["login", "登录免费使用"],
      ["official", "切换到官方服务"],
      ["custom", "改用自配模型"],
      ["status", "重新检查"],
      ["logout", "退出登录"],
    ] as const) {
      const button = element("button", "options-page__button", text);
      button.id = "official-" + action;
      button.addEventListener(
        "click",
        () => void run(action === "logout" && clear.checked ? "logoutClear" : action),
      );
      buttons.set(action, button);
      button.hidden = true;
      if (action === "logout") account.append(button);
      else actions.append(button);
    }
    profileSection.before(panel);
    official.observe?.((generation, ready) => {
      if (mutating || displayed?.generation === generation) return;
      ++revision;
      displayed = undefined;
      showForm(false);
      clear.checked = prefetchInput.checked = false;
      controls(true);
      status.textContent = "账号切换中…";
      if (ready) void run("status");
    });
    void run("status");
  }

  const addHeaderRow = (name = "", value = ""): void => {
    const row = element("div", "options-page__header-row");
    row.dataset.headerRow = "";
    const nameField = input(`options-header-name-${headerRows.children.length}`);
    nameField.placeholder = "Header 名称";
    nameField.setAttribute("aria-label", "请求头名称");
    nameField.dataset.headerName = "";
    nameField.value = name;
    const valueField = input(`options-header-value-${headerRows.children.length}`);
    valueField.placeholder = "Header 值";
    valueField.setAttribute("aria-label", "请求头值");
    valueField.dataset.headerValue = "";
    valueField.value = value;
    const remove = element("button", "options-page__secondary", "移除");
    remove.type = "button";
    remove.addEventListener("click", () => row.remove());
    const error = element("p", "options-page__inline-error");
    error.setAttribute("role", "alert");
    row.append(nameField, valueField, remove, error);
    headerRows.append(row);
  };

  const readHeaders = (): Record<string, string> | undefined => {
    const headers: Record<string, string> = {};
    let valid = true;
    for (const row of headerRows.querySelectorAll<HTMLElement>("[data-header-row]")) {
      const name = row.querySelector<HTMLInputElement>("[data-header-name]")!.value.trim();
      const value = row.querySelector<HTMLInputElement>("[data-header-value]")!.value;
      const error = row.querySelector<HTMLElement>("[role='alert']")!;
      error.textContent = "";
      if (name === "" && value === "") continue;
      if (name === "" || FORBIDDEN_HEADERS.has(name.toLowerCase())) {
        error.textContent = "该请求头名称不能为空或不能使用。";
        valid = false;
        continue;
      }
      headers[name] = value;
    }
    return valid ? headers : undefined;
  };

  const buildProfile = async (): Promise<ModelProfile | undefined> => {
    const headers = readHeaders();
    if (headers === undefined) return undefined;
    const id = idInput.value || crypto.randomUUID();
    const existing =
      idInput.value === "" ? undefined : await dependencies.getProfile(idInput.value);
    return {
      id,
      name: nameInput.value.trim(),
      baseUrl: normalizeBaseUrl(baseUrlInput.value),
      apiKey: apiKeyInput.value || existing?.apiKey || "",
      model: modelInput.value.trim(),
      headers,
      timeoutMs: Number(timeoutInput.value) * 1000,
      jsonSchemaSupport: existing?.jsonSchemaSupport ?? "unknown",
      ...(existing?.streamSupport === undefined ? {} : { streamSupport: existing.streamSupport }),
    };
  };

  const requestProfilePermission = async (profile: ModelProfile): Promise<boolean> =>
    dependencies.requestPermission(hostPermissionPattern(profile.baseUrl));

  let activeProfileId: string | undefined;

  const refreshActivateButton = (): void => {
    const selected = savedSelect.value;
    if (selected === "") {
      activateButton.disabled = true;
      activateButton.textContent = "设为启用";
    } else if (selected === activeProfileId) {
      activateButton.disabled = true;
      activateButton.textContent = "已启用";
    } else {
      activateButton.disabled = false;
      activateButton.textContent = "设为启用";
    }
  };

  const buildProfileOptions = (profiles: PublicModelProfile[], selectedId: string): void => {
    savedSelect.replaceChildren(element("option", undefined, "新建配置"));
    savedSelect.options[0]!.value = "";
    for (const profile of profiles) {
      const suffix = profile.id === activeProfileId ? "（启用中）" : "";
      const option = element("option", undefined, `${profile.name} · ${profile.model}${suffix}`);
      option.value = profile.id;
      savedSelect.append(option);
    }
    savedSelect.value = selectedId;
    refreshActivateButton();
  };

  let lastProfiles: PublicModelProfile[] = [];

  const loadProfiles = async (selectedId = ""): Promise<void> => {
    const [profiles, active] = await Promise.all([
      dependencies.listProfiles(),
      dependencies.getActiveProfileId(),
    ]);
    activeProfileId = active;
    lastProfiles = profiles;
    buildProfileOptions(profiles, selectedId);
  };

  const loadProfile = async (profileId: string): Promise<void> => {
    idInput.value = profileId;
    apiKeyInput.value = "";
    apiKeyInput.placeholder = profileId === "" ? API_KEY_REQUIRED_HINT : API_KEY_SAVED_HINT;
    headerRows.textContent = "";
    if (profileId === "") {
      nameInput.value = "";
      baseUrlInput.value = "";
      modelInput.value = "";
      timeoutInput.value = "45";
      return;
    }
    const profile = await dependencies.getProfile(profileId);
    if (profile === undefined) return;
    nameInput.value = profile.name;
    baseUrlInput.value = profile.baseUrl;
    modelInput.value = profile.model;
    timeoutInput.value = String(profile.timeoutMs / 1000);
    for (const [name, value] of Object.entries(profile.headers)) addHeaderRow(name, value);
  };

  addHeaderButton.addEventListener("click", () => addHeaderRow());
  savedSelect.addEventListener("change", () => {
    void loadProfile(savedSelect.value);
    refreshActivateButton();
  });
  activateButton.addEventListener("click", () => {
    void (async () => {
      const profileId = savedSelect.value;
      if (profileId === "") return;
      activateButton.disabled = true;
      activateButton.textContent = "启用中…";
      try {
        await dependencies.setActiveProfile(profileId);
        activeProfileId = profileId;
        buildProfileOptions(lastProfiles, savedSelect.value);
        result.textContent = "已切换启用配置，随后的解析请求将使用它。";
      } catch {
        result.textContent = "切换启用配置失败，请刷新页面后重试。";
      } finally {
        // 成功后为「已启用」禁用态，失败恢复「设为启用」可点。
        refreshActivateButton();
      }
    })();
  });
  form.addEventListener("submit", (event) => {
    event.preventDefault();
    void (async () => {
      // 异步期间按钮禁用 + 进行态文案：点没点一目了然，也防重复提交。
      saveButton.disabled = true;
      saveButton.textContent = "保存中…";
      try {
        const profile = await buildProfile();
        if (profile === undefined) return;
        if (!(await requestProfilePermission(profile))) {
          result.textContent = connectionMessage({
            success: false,
            error: "HOST_PERMISSION_DENIED",
          });
          return;
        }
        await dependencies.saveProfile(profile);
        idInput.value = profile.id;
        apiKeyInput.value = "";
        apiKeyInput.placeholder = API_KEY_SAVED_HINT;
        result.textContent = "配置已保存。";
        await loadProfiles(profile.id);
        // 顺手探明端点能力(是否收 json_schema / reasoning_effort)并持久化。不探的话,
        // 第一次真实解析要拿用户等待的那次请求去试错:被拒的 response_format 要白费
        // 一趟 4xx 再降级重发。探测失败无所谓——真实请求路径仍有降级兜底。
        void dependencies.testProfile(profile.id).catch(() => undefined);
      } catch {
        result.textContent = "配置无效，请检查地址、必填项和超时时间。";
      } finally {
        saveButton.disabled = false;
        saveButton.textContent = "保存配置";
      }
    })();
  });
  testButton.addEventListener("click", () => {
    void (async () => {
      testButton.disabled = true;
      testButton.textContent = "测试中…";
      try {
        const profile = await buildProfile();
        if (profile === undefined) return;
        if (!(await requestProfilePermission(profile))) {
          result.textContent = connectionMessage({
            success: false,
            error: "HOST_PERMISSION_DENIED",
          });
          return;
        }
        // 本地模型首次加载可能要数秒，先给出进行态说明。
        result.textContent = "正在测试连接…";
        await dependencies.saveProfile(profile);
        idInput.value = profile.id;
        apiKeyInput.value = "";
        apiKeyInput.placeholder = API_KEY_SAVED_HINT;
        result.textContent = connectionMessage(await dependencies.testProfile(profile.id));
        await loadProfiles(profile.id);
      } catch {
        result.textContent = "配置无效，请检查地址、必填项和超时时间。";
      } finally {
        testButton.disabled = false;
        testButton.textContent = "测试连接";
      }
    })();
  });
  cacheLimit.addEventListener("change", () => {
    void dependencies.setCacheLimitMb(Number(cacheLimit.value));
    clearStatus.textContent = "缓存上限已保存，将在后台缓存下次打开时生效。";
  });
  streamInput.addEventListener("change", () => {
    void dependencies.setStreamRendering(streamInput.checked);
  });
  prefetchInput.addEventListener("change", () => {
    const expected = displayed?.generation;
    const save = official
      ? dependencies.setPrefetchDetail(prefetchInput.checked, expected)
      : dependencies.setPrefetchDetail(prefetchInput.checked);
    void save.catch(() => {
      if (displayed?.generation !== expected) return;
      prefetchInput.checked = false;
      clearStatus.textContent = "预载设置未保存，请刷新页面核对账号。";
    });
  });
  ttsSaveButton.addEventListener("click", () => {
    void (async () => {
      ttsSaveButton.disabled = true;
      ttsSaveButton.textContent = "保存中…";
      try {
        // 权限申请先于任何 await:chrome.permissions.request 对用户手势敏感,
        // 等 storage 读回来再申请可能在部分版本被静默拒绝(真机排查教训)。
        const wantEnabled = ttsEnabledInput.checked;
        const baseUrl = normalizeBaseUrl(ttsBaseUrlInput.value);
        if (
          wantEnabled &&
          !(await dependencies.requestPermission(hostPermissionPattern(baseUrl)))
        ) {
          ttsResult.textContent = "未获得语音源地址访问权限，请允许后重试。";
          return;
        }
        const stored = await dependencies.getTtsSource();
        const config: TtsSourceConfig = {
          enabled: wantEnabled,
          baseUrl,
          // 密钥不回显:留空表示沿用已存 Key(与模型配置同款约定)。
          apiKey: ttsApiKeyInput.value || stored?.apiKey || "",
          model: ttsModelInput.value.trim(),
          voice: ttsVoiceSelect.value,
        };
        if (config.enabled && config.model === "") {
          throw new Error("TTS model is required when enabled");
        }
        await dependencies.saveTtsSource(config);
        ttsApiKeyInput.value = "";
        ttsApiKeyInput.placeholder = API_KEY_SAVED_HINT;
        ttsResult.textContent =
          "语音源配置已保存，下一次点喇叭即生效；朗读失败会自动回落本地语音。";
      } catch {
        ttsResult.textContent = "语音源配置无效，请检查服务地址与模型名称。";
      } finally {
        ttsSaveButton.disabled = false;
        ttsSaveButton.textContent = "保存语音源";
      }
    })();
  });
  ttsTestButton.addEventListener("click", () => {
    void (async () => {
      ttsTestButton.disabled = true;
      ttsTestButton.textContent = "测试中…";
      ttsResult.textContent = "正在读取配置…";
      try {
        const stored = await dependencies.getTtsSource();
        if (stored === undefined || !stored.enabled) {
          ttsResult.textContent =
            "✗ 未配置或未启用——朗读用的是本地语音（这就是「没有提示」的原因）。勾选开关并保存后再测。";
          return;
        }
        ttsResult.textContent = `✓ 配置已保存（${stored.model} · ${stored.voice}）。检查站点权限…`;
        if (!(await dependencies.requestPermission(hostPermissionPattern(stored.baseUrl)))) {
          ttsResult.textContent = `✓ 配置已保存（${stored.model}）｜✗ 未获得 ${new URL(stored.baseUrl).origin} 的访问权限——重新点「保存语音源」并在弹窗中允许。`;
          return;
        }
        ttsResult.textContent = `✓ 配置已保存｜✓ 权限已授予。正在合成 5 字符测试音频…`;
        const controller = new AbortController();
        const timer = setTimeout(() => controller.abort(), 10_000);
        try {
          const response = await fetch(`${stored.baseUrl.replace(/\/$/u, "")}/audio/speech`, {
            method: "POST",
            headers: {
              "Content-Type": "application/json",
              Authorization: `Bearer ${stored.apiKey}`,
            },
            body: JSON.stringify({
              model: stored.model,
              input: "Hello",
              voice: `${stored.model}:${stored.voice}`,
              response_format: "mp3",
            }),
            signal: controller.signal,
          });
          if (!response.ok) {
            const hint =
              response.status === 401 || response.status === 403
                ? "（API Key 无效或余额不足）"
                : response.status === 404
                  ? "（模型名或地址可能不对）"
                  : "";
            ttsResult.textContent = `✓ 配置已保存｜✓ 权限已授予｜✗ 合成失败：HTTP ${response.status}${hint}`;
            return;
          }
          const bytes = (await response.arrayBuffer()).byteLength;
          ttsResult.textContent = `✓ 配置已保存｜✓ 权限已授予｜✓ 合成成功（${bytes} 字节）——云端语音可用；若页面朗读仍回落本地，请刷新页面重试。`;
        } finally {
          clearTimeout(timer);
        }
      } catch (error) {
        ttsResult.textContent = `✗ 测试失败：${error instanceof Error ? error.message : String(error)}（配置或网络问题，朗读会回落本地语音）`;
      } finally {
        ttsTestButton.disabled = false;
        ttsTestButton.textContent = "测试语音";
      }
    })();
  });
  clearButton.addEventListener("click", () => {
    if (!dependencies.confirm("确定清空全部分析缓存吗？此操作不会删除模型配置。")) return;
    void dependencies
      .clearCache(displayed?.generation)
      .then(async () => {
        clearStatus.textContent = "缓存已清空，模型配置保持不变。";
        await refreshStats();
      })
      .catch(() => {
        clearStatus.textContent = "清空失败，请刷新页面核对账号。";
      });
  });

  const refreshStats = async (): Promise<void> => {
    const stats = await dependencies.getCacheStats();
    cacheStats.textContent = `${stats.entries} 条，估算占用 ${cacheSize(stats.estimatedBytes)}`;
  };

  const importFailureMessage = (reason: ImportFailureReason): string => {
    switch (reason) {
      case "not-json":
        return "导入失败：文件不是有效的 JSON。";
      case "bad-format":
        return "导入失败：文件格式不符，不是本扩展导出的缓存文件。";
      case "schema-mismatch":
        return "导入失败：缓存 schema 版本不匹配，请让对方升级扩展后重新导出。";
    }
  };

  exportButton.addEventListener("click", () => {
    void (async () => {
      try {
        const file = await dependencies.exportCacheFile(displayed?.generation);
        const blob = new Blob([JSON.stringify(file)], { type: "application/json" });
        const url = URL.createObjectURL(blob);
        const anchor = element("a");
        anchor.href = url;
        anchor.download = `english-syntax-cache-${file.exportedAt.slice(0, 10).replaceAll("-", "")}.json`;
        anchor.click();
        URL.revokeObjectURL(url);
        clearStatus.textContent = `已导出 ${file.core.length + file.detail.length} 条缓存。`;
      } catch {
        clearStatus.textContent = "导出失败，请重试。";
      }
    })();
  });

  let pickerGeneration: string | undefined;
  importButton.addEventListener("click", () => {
    pickerGeneration = displayed?.generation;
    importInput.click();
  });
  importInput.addEventListener("change", () => {
    const expected = pickerGeneration;
    pickerGeneration = undefined;
    const file = importInput.files?.[0];
    if (file === undefined) return;
    importInput.value = "";
    void (async () => {
      try {
        const text = await file.text();
        if (official && (!expected || displayed?.generation !== expected)) throw Error();
        const report = official
          ? await dependencies.importCacheFile(text, expected)
          : await dependencies.importCacheFile(text);
        if (!report.ok) {
          clearStatus.textContent = importFailureMessage(report.reason);
          return;
        }
        clearStatus.textContent = `导入完成：新增 ${report.added} 条，已有跳过 ${report.skipped} 条，无效丢弃 ${report.invalid} 条。`;
        await refreshStats();
      } catch {
        clearStatus.textContent = "导入失败：读取或写入缓存时出错，请重试。";
      }
    })();
  });

  const [stats, limit] = await Promise.all([
    dependencies.getCacheStats(),
    dependencies.getCacheLimitMb(),
    loadProfiles(),
  ]).then(([nextStats, nextLimit]) => [nextStats, nextLimit] as const);
  cacheStats.textContent = `${stats.entries} 条，估算占用 ${cacheSize(stats.estimatedBytes)}`;
  cacheLimit.value = String(limit);
  if (!official) prefetchInput.checked = await dependencies.getPrefetchDetail();
  streamInput.checked = await dependencies.getStreamRendering();
  // 未存过配置时预填硅基流动默认值(用户零输入即可上手);存过则回填,密钥除外。
  const storedTts = await dependencies.getTtsSource();
  ttsEnabledInput.checked = storedTts?.enabled === true;
  ttsBaseUrlInput.value = storedTts?.baseUrl ?? TTS_DEFAULT_BASE_URL;
  ttsModelInput.value = storedTts?.model ?? TTS_DEFAULT_MODEL;
  if (storedTts !== undefined && !(TTS_VOICES as readonly string[]).includes(storedTts.voice)) {
    // 历史配置里的音色不在预置表:追加为选项,避免保存时被静默改写。
    const option = element("option", undefined, storedTts.voice);
    option.value = storedTts.voice;
    ttsVoiceSelect.append(option);
  }
  ttsVoiceSelect.value = storedTts?.voice ?? "anna";
  if (storedTts?.apiKey) {
    ttsApiKeyInput.placeholder = API_KEY_SAVED_HINT;
  }
}

function runtimeDependencies(): OptionsDependencies {
  const repository = new ConfigRepository();
  // 选项页与 service worker 同源同库(同 DATABASE_VERSION):直连读写,
  // 大文件不过消息通道;IndexedDB 事务自身保证与 SW 的并发安全。
  async function partition() {
    if (!build) {
      if ((await repository.serviceMode()) !== "custom") throw Error();
      return { generation: "custom", accountId: undefined };
    }
    const id = requestId("partition");
    const response = await send({
      version: MESSAGE_VERSION,
      type: "OFFICIAL_ACCOUNT",
      action: "partition",
      requestId: id,
    });
    if (
      response.type !== "OFFICIAL_STATUS" ||
      response.requestId !== id ||
      !response.status.generation ||
      (response.status.mode === "official" && !response.status.accountId)
    )
      throw Error();
    return { generation: response.status.generation, accountId: response.status.accountId };
  }
  async function transfer<T>(
    expected: string | undefined,
    operation: (cache: AnalysisCache) => Promise<T>,
  ) {
    const controller = new AbortController();
    const invalidate = () => controller.abort();
    const listener = (changes: Record<string, unknown>) => {
      if ("learningGeneration" in changes) invalidate();
    };
    chrome.storage.session.onChanged.addListener(listener);
    try {
      const start = await partition();
      if (build && start.generation !== expected) throw Error();
      controller.signal.throwIfAborted();
      const cache = await AnalysisCache.open({
        accountId: start.accountId,
        signal: controller.signal,
        limitBytes: await repository.getCacheLimitBytes(),
      });
      const result = await operation(cache);
      const current = await partition();
      controller.signal.throwIfAborted();
      if (start.generation !== current.generation || start.accountId !== current.accountId)
        throw Error();
      return result;
    } finally {
      chrome.storage.session.onChanged.removeListener(listener);
      invalidate();
    }
  }
  const send = (message: unknown): Promise<ResponseMessage> => chrome.runtime.sendMessage(message);
  const build = officialBuild(chrome.runtime.id);
  return {
    official: build
      ? {
          origin: build.origin,
          observe: (listener) =>
            chrome.storage.session.onChanged.addListener((changes) => {
              for (const key of ["learningGeneration", "learningReady"]) {
                const epoch: unknown = changes[key]?.newValue;
                if (typeof epoch === "string") listener(epoch, key === "learningReady");
              }
            }),
          account: async (action, generation) => {
            const id = requestId("account");
            const response = await send({
              type: "OFFICIAL_ACCOUNT",
              ...(generation ? { generation } : {}),
              version: MESSAGE_VERSION,
              requestId: id,
              action,
            });
            if (response.type !== "OFFICIAL_STATUS" || response.requestId !== id)
              throw Error("Account action failed");
            return response.status;
          },
        }
      : undefined,
    listProfiles: () => repository.listPublicProfiles(),
    getProfile: (profileId) => repository.getProfile(profileId),
    saveProfile: (profile) => repository.saveProfile(profile),
    requestPermission: (originPattern) => chrome.permissions.request({ origins: [originPattern] }),
    testProfile: async (profileId) => {
      const response = await send({
        version: MESSAGE_VERSION,
        requestId: requestId("options:test"),
        type: "TEST_PROFILE",
        profileId,
      });
      if (response.type === "PROFILE_TEST_RESULT") {
        const details = response.error?.details;
        return {
          success: response.success,
          ...(response.error === undefined ? {} : { error: response.error.code }),
          ...(response.jsonSchemaSupport === undefined
            ? {}
            : { jsonSchemaSupport: response.jsonSchemaSupport }),
          ...(typeof details?.status === "number" ? { status: details.status } : {}),
          ...(typeof details?.detail === "string" ? { detail: details.detail } : {}),
        };
      }
      return {
        success: false,
        error: response.type === "ERROR" ? response.error.code : "NETWORK_ERROR",
      };
    },
    getCacheStats: async () => {
      const response = await send({
        version: MESSAGE_VERSION,
        requestId: requestId("options:cache-stats"),
        type: "GET_CACHE_STATS",
      });
      if (response.type !== "CACHE_STATS") throw new Error("Cache stats unavailable");
      return response.stats;
    },
    clearCache: async (expected) => {
      if (build) return transfer(expected, (cache) => cache.clear());
      await send({
        version: MESSAGE_VERSION,
        requestId: requestId("options:clear-cache"),
        type: "CLEAR_CACHE",
      });
    },
    getCacheLimitMb: async () => (await repository.getCacheLimitBytes()) / (1024 * 1024),
    setCacheLimitMb: (limitMb) => repository.setCacheLimitMb(limitMb),
    getActiveProfileId: () => repository.getActiveProfileId(),
    setActiveProfile: (profileId) => repository.setActiveProfile(profileId),
    confirm: (message) => window.confirm(message),
    exportCacheFile: (expected) => transfer(expected, (cache) => exportCacheFile(cache)),
    importCacheFile: (text, expected) =>
      transfer(expected, (cache) => importCacheFile(cache, text)),
    getPrefetchDetail: () => repository.getPrefetchDetail(),
    setPrefetchDetail: async (enabled, expected) => {
      const current = await partition();
      if (build && current.generation !== expected) throw Error();
      await repository.setPrefetchDetail(enabled, current.accountId ?? null);
    },
    getStreamRendering: () => repository.getStreamRendering(),
    setStreamRendering: (enabled) => repository.setStreamRendering(enabled),
    getTtsSource: () => repository.loadTtsSource(),
    saveTtsSource: (config) => repository.saveTtsSource(config),
  };
}

const app = document.querySelector<HTMLElement>("#app");

if (!app) {
  throw new Error("Options startup failed: #app element not found.");
}

if (typeof chrome !== "undefined" && chrome.runtime !== undefined) {
  void createOptionsPage(app, runtimeDependencies());
}
