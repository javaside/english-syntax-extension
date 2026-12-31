import { learningStatus } from "../shared/learning-status";
import type { OfficialStatus } from "../shared/protocol";
import {
  officialBuild,
  ConfigRepository,
  type PublicModelProfile,
} from "../background/config-repository";
import { isSessionComplete, type ResponseMessage, type SessionStatus } from "../shared/protocol";
import { MESSAGE_VERSION } from "../shared/versions";

export interface PopupTabContext {
  tabId: number;
  url?: string;
  generation?: string;
  cacheOnly?: true;
}

export type PopupCommand = "START_SESSION" | "PAUSE_SESSION" | "STOP_SESSION";

export interface PopupDependencies {
  official?: {
    origin: string;
    status: () => Promise<OfficialStatus>;
    login: (generation: string) => Promise<boolean>;
  };
  listProfiles: () => Promise<PublicModelProfile[]>;
  getActiveProfileId: () => Promise<string | undefined>;
  getActiveTab: () => Promise<{ id?: number; url?: string }>;
  getStatus: (context: PopupTabContext) => Promise<SessionStatus>;
  sendCommand: (type: PopupCommand, context: PopupTabContext) => Promise<SessionStatus | undefined>;
  openOptions: () => void;
  getPrefetchDetail: () => Promise<boolean>;
}

const EMPTY_STATUS: SessionStatus = {
  state: "stopped",
  discovered: 0,
  queued: 0,
  ready: 0,
  failed: 0,
};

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

function isSupportedUrl(url: string | undefined): boolean {
  if (url === undefined) return false;
  try {
    const parsed = new URL(url);
    if (
      parsed.hostname === "chromewebstore.google.com" ||
      (parsed.hostname === "chrome.google.com" && parsed.pathname.startsWith("/webstore"))
    )
      return false;
    return parsed.protocol === "https:" || parsed.protocol === "http:";
  } catch {
    return false;
  }
}

export async function createPopupPage(
  root: HTMLElement,
  dependencies: PopupDependencies,
): Promise<void> {
  root.textContent = "";
  root.className = "popup-page";
  root.dataset.focusStyle = "visible";

  const header = element("div", "popup-page__header");
  const heading = element("h1", "popup-page__title", "英语句法伴读");
  const gear = element("button", "popup-page__gear", "⚙︎");
  gear.type = "button";
  gear.dataset.action = "open-options";
  gear.setAttribute("aria-label", "打开模型设置");
  gear.addEventListener("click", dependencies.openOptions);
  header.append(heading, gear);

  const primary = element("button", "popup-page__primary");
  primary.type = "button";
  primary.dataset.primary = "";

  // Restoring the page must stay reachable mid-session: while parsing is under
  // way (or paused) the primary button pauses/resumes, so a secondary button
  // carries 恢复网页原文 until the completed session moves it onto the primary.
  const secondary = element("button", "popup-page__secondary", "恢复网页原文");
  secondary.type = "button";
  secondary.dataset.secondary = "";

  const subline = element("p", "popup-page__subline");
  subline.dataset.subline = "";
  subline.setAttribute("aria-live", "polite");

  root.append(header, primary, subline);

  primary.disabled = true;
  primary.textContent = "正在读取状态…";
  const official = dependencies.official;
  const [profiles, activeProfileId, activeTab, prefetchDetail, account] = await Promise.all([
    dependencies.listProfiles(),
    dependencies.getActiveProfileId(),
    dependencies.getActiveTab(),
    dependencies.getPrefetchDetail(),
    official?.status().catch(() => undefined),
  ]);
  if (official && !account?.generation) {
    primary.disabled = false;
    primary.textContent = "重新检查";
    subline.textContent = "暂时无法读取账号状态。若正在授权，请先完成授权。";
    primary.onclick = () => location.reload();
    return;
  }
  const context: PopupTabContext | undefined =
    activeTab.id === undefined ? undefined : { tabId: activeTab.id, url: activeTab.url };
  const supported = context !== undefined && isSupportedUrl(context.url);
  const profile = profiles.find(({ id }) => id === activeProfileId) ?? profiles[0];
  let status =
    context === undefined
      ? EMPTY_STATUS
      : await dependencies.getStatus(context).catch(() => EMPTY_STATUS);

  const prefetchSuffix = prefetchDetail ? " · 预载详解已开启" : "";
  const modelLine =
    profile === undefined ? "" : `${profile.name} · ${profile.model}${prefetchSuffix}`;
  const info =
    account && (account.mode === "official" || (!profile && !account.customSelected))
      ? learningStatus(account)
      : undefined;
  const cacheOnly = info ? !info.available : profile === undefined;
  if (context && account) context.generation = account.generation;
  const viewingCache = () => !!account && status.state !== "stopped" && status.cacheOnly === true;
  if (official && info) {
    gear.setAttribute("aria-label", "打开伴读设置");
    const link = element("a", undefined, info.accountAction ?? "用量与设备");
    link.href = official.origin + "/account";
    link.target = "_blank";
    link.rel = "noopener noreferrer";
    root.append(link);
    if (!info.available && !info.login) {
      const retry = element("button", "popup-page__retry", "重新检查");
      retry.onclick = () => location.reload();
      root.append(retry);
    }
  }
  const login = () => {
    if (!account?.generation || !official) return;
    primary.disabled = true;
    subline.textContent = "请在新窗口完成授权，然后回到英文网页打开扩展。";
    void official
      .login(account.generation)
      .then((ok) => {
        if (ok) {
          secondary.remove();
          primary.disabled = false;
          primary.textContent = "刷新状态";
          alternative = () => location.reload();
          subline.textContent = "授权完成。刷新扩展查看服务状态，或回到原网页重新打开扩展。";
          return;
        }
        primary.disabled = false;
        subline.textContent = "未授权访问官方服务。";
      })
      .catch(() => {
        primary.disabled = false;
        primary.textContent = "重新检查";
        alternative = () => location.reload();
        subline.textContent = "授权未完成，请检查账号状态。";
      });
  };
  let alternative: (() => void) | undefined;
  let command: PopupCommand = "START_SESSION";

  const renderStatus = (): void => {
    subline.textContent = cacheOnly
      ? "尚未配置模型，仅显示已缓存的解析；点右上角 ⚙︎ 配置。"
      : modelLine;
    secondary.remove();
    alternative = undefined;
    secondary.textContent = "恢复网页原文";
    if (info && official) {
      primary.disabled = false;
      subline.textContent = info.message + (info.available ? prefetchSuffix : "");
      if (info.login && status.state === "stopped") {
        subline.textContent +=
          " 授权后回到原网页，重新打开扩展点「开始学习」，或悬停英文段落按 Alt+T。";
        primary.textContent = info.login;
        alternative = login;
        if (
          supported &&
          (account?.state === "expired" ||
            account?.state === "refreshUnknown" ||
            account?.mode === "custom")
        ) {
          secondary.textContent = "查看缓存";
          secondary.disabled = false;
          primary.after(secondary);
        }
        return;
      }
      if (!supported) {
        primary.textContent = info.available ? "打开示例" : "查看服务状态";
        alternative = info.available
          ? () => {
              void chrome.tabs.create({ url: official.origin + "/sample" });
            }
          : dependencies.openOptions;
        subline.textContent += " 当前页面不支持解析。";
        return;
      }
    }
    if (cacheOnly && !supported) {
      primary.textContent = "去配置模型";
      primary.dataset.action = "open-options";
      primary.disabled = false;
      subline.textContent = "尚未配置模型，先在设置页添加一个。";
      return;
    }
    if (!supported) {
      primary.textContent = "开始学习";
      primary.disabled = true;
      subline.textContent = "此页面不支持句法解析，请切换到普通 http/https 网页。";
      return;
    }
    primary.disabled = false;
    if (status.state === "running" && isSessionComplete(status)) {
      primary.textContent = "恢复网页原文";
      command = "STOP_SESSION";
    } else if (status.state === "running") {
      primary.textContent =
        cacheOnly || viewingCache()
          ? `缓存命中 ${status.ready}/${status.discovered} 句（点击暂停）`
          : `解析中… ${status.ready + status.failed}/${status.discovered}（点击暂停）`;
      command = "PAUSE_SESSION";
    } else if (status.state === "paused") {
      primary.textContent = viewingCache() || (info && cacheOnly) ? "继续查看缓存" : "继续学习";
      command = "START_SESSION";
    } else {
      primary.textContent = cacheOnly ? "查看缓存" : "开始学习";
      command = "START_SESSION";
    }
    const detailSettled = (status.detailReady ?? 0) + (status.detailFailed ?? 0);
    if (
      status.state === "running" &&
      status.detailTotal !== undefined &&
      detailSettled < status.detailTotal
    ) {
      subline.textContent = `详解预载中 ${detailSettled}/${status.detailTotal}`;
    }
    if (status.state === "running" || status.state === "paused") {
      if (command !== "STOP_SESSION") {
        secondary.disabled = false;
        primary.after(secondary);
      }
    }
  };

  const runCommand = (type: PopupCommand): void => {
    if (cacheOnly && !supported) {
      dependencies.openOptions();
      return;
    }
    if (context === undefined) return;
    primary.disabled = true;
    secondary.disabled = true;
    void (async () => {
      try {
        const next = await dependencies.sendCommand(
          type,
          account?.mode === "official" && type === "START_SESSION" && (cacheOnly || viewingCache())
            ? { ...context, cacheOnly: true }
            : context,
        );
        if (next !== undefined) status = next;
        renderStatus();
      } catch {
        renderStatus();
        subline.textContent = "操作失败，请刷新页面或重新打开扩展后重试。";
      }
    })();
  };

  primary.addEventListener("click", () => {
    if (alternative) alternative();
    else runCommand(command);
  });
  secondary.addEventListener("click", () => {
    runCommand(alternative === login ? "START_SESSION" : "STOP_SESSION");
  });

  renderStatus();

  // 只取一次状态的话，解析在弹窗开着的时候跑完，主按钮会一直停在「解析中…」，
  // 要关掉重开才变成「恢复网页原文」。会话活跃时轮询，弹窗一关就停。
  if (context !== undefined) {
    const timer = setInterval(() => {
      if (status.state === "stopped") return;
      void dependencies
        .getStatus(context)
        .then((next) => {
          status = next;
          renderStatus();
        })
        .catch(() => undefined);
    }, 1_000);
    globalThis.addEventListener?.("pagehide", () => clearInterval(timer), { once: true });
  }
}

export function runtimeDependencies(): PopupDependencies {
  const repository = new ConfigRepository();
  const build = officialBuild(chrome.runtime.id);
  async function account(action: "login" | "status", generation?: string) {
    const requestId = crypto.randomUUID();
    const reply: ResponseMessage = await chrome.runtime.sendMessage({
      type: "OFFICIAL_ACCOUNT",
      version: MESSAGE_VERSION,
      requestId,
      action,
      ...(generation ? { generation } : {}),
    });
    if (
      reply.type !== "OFFICIAL_STATUS" ||
      reply.requestId !== requestId ||
      !reply.status.generation
    )
      throw Error();
    return reply.status;
  }
  return {
    official: build
      ? {
          origin: build.origin,
          status: () => account("status"),
          login: async (generation) => {
            if (!(await chrome.permissions.request({ origins: [build.origin + "/*"] })))
              return false;
            await account("login", generation);
            return true;
          },
        }
      : undefined,
    listProfiles: async () =>
      (await repository.serviceMode()) === "official" ? [] : repository.listPublicProfiles(),
    getActiveProfileId: () => repository.getActiveProfileId(),
    getActiveTab: async () => {
      const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
      return { id: tab?.id, url: tab?.url };
    },
    getStatus: async (context) => {
      const response: ResponseMessage = await chrome.runtime.sendMessage({
        version: MESSAGE_VERSION,
        requestId: `popup:status:${crypto.randomUUID()}`,
        type: "GET_SESSION_STATUS",
        tabId: context.tabId,
        documentId: `popup-tab-${context.tabId}`,
      });
      return response.type === "SESSION_STATUS" ? response.status : EMPTY_STATUS;
    },
    sendCommand: async (type, context) => {
      if (build && type === "START_SESSION") {
        const [current] = await chrome.tabs.query({ active: true, currentWindow: true });
        if (current?.id !== context.tabId || current.url !== context.url || current.pendingUrl)
          throw Error();
      }
      const response: ResponseMessage = await chrome.runtime.sendMessage({
        ...(type === "START_SESSION" && context.generation
          ? { generation: context.generation, ...(context.cacheOnly ? { cacheOnly: true } : {}) }
          : {}),
        version: MESSAGE_VERSION,
        requestId: `popup:${type}:${crypto.randomUUID()}`,
        type,
        tabId: context.tabId,
        documentId: `popup-tab-${context.tabId}`,
      });
      if (response.type === "ERROR") throw new Error(response.error.message);
      return response.type === "SESSION_STATUS" ? response.status : undefined;
    },
    getPrefetchDetail: () => repository.getPrefetchDetail(),
    openOptions: () => {
      void chrome.runtime.openOptionsPage();
    },
  };
}

const app = document.querySelector<HTMLElement>("#app");

if (!app) {
  throw new Error("Popup startup failed: #app element not found.");
}

if (typeof chrome !== "undefined" && chrome.runtime !== undefined) {
  void createPopupPage(app, runtimeDependencies());
}
