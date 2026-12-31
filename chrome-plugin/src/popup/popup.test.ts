// @vitest-environment happy-dom

import { afterEach, beforeAll, describe, expect, it, vi } from "vitest";
import type { PublicModelProfile } from "../background/config-repository";
import { isRequestMessage, type SessionStatus } from "../shared/protocol";
import type { PopupDependencies } from "./popup";

let createPopupPage: typeof import("./popup").createPopupPage;
let runtimeDependencies: typeof import("./popup").runtimeDependencies;

beforeAll(async () => {
  const entryRoot = document.createElement("main");
  entryRoot.id = "app";
  document.body.append(entryRoot);
  ({ createPopupPage, runtimeDependencies } = await import("./popup"));
});

const profiles: PublicModelProfile[] = [
  {
    id: "profile-a",
    name: "DeepSeek",
    baseUrl: "https://api.example.com/v1",
    model: "deepseek-v4-flash",
    timeoutMs: 45_000,
    jsonSchemaSupport: "unsupported",
  },
];

function status(partial: Partial<SessionStatus>): SessionStatus {
  return { state: "stopped", discovered: 0, queued: 0, ready: 0, failed: 0, ...partial };
}

function dependencies(overrides: Partial<PopupDependencies> = {}): PopupDependencies {
  return {
    listProfiles: vi.fn(() => Promise.resolve(profiles)),
    getActiveProfileId: vi.fn(() => Promise.resolve("profile-a")),
    getActiveTab: vi.fn(() => Promise.resolve({ id: 7, url: "https://example.com/article" })),
    getStatus: vi.fn(() => Promise.resolve(status({}))),
    sendCommand: vi.fn(() => Promise.resolve(status({}))),
    openOptions: vi.fn(),
    getPrefetchDetail: vi.fn(() => Promise.resolve(false)),
    ...overrides,
  };
}

function root(): HTMLElement {
  document.body.textContent = "";
  const element = document.createElement("main");
  document.body.append(element);
  return element;
}

const primary = (): HTMLButtonElement =>
  document.querySelector<HTMLButtonElement>("[data-primary]")!;
const subline = (): HTMLElement => document.querySelector<HTMLElement>("[data-subline]")!;

describe("首次学习", () => {
  it("待确认时直达账号页并只允许查看缓存", async () => {
    const login = vi.fn(() => Promise.resolve(true));
    const subject = dependencies({
      official: {
        origin: "https://fake.invalid",
        login,
        status: () =>
          Promise.resolve({
            mode: "official",
            state: "signedIn",
            generation: "g",
            serviceStatus: "PAUSED",
            limitReason: "CONSENT_REQUIRED",
          }),
      },
    });
    const node = root();
    await createPopupPage(node, subject);
    expect(node.querySelector('a[href="https://fake.invalid/account"]')?.textContent).toContain(
      "确认数据处理",
    );
    expect(subline().textContent).toContain("账号页");
    primary().click();
    expect(login).not.toHaveBeenCalled();
    expect(subject.sendCommand).toHaveBeenCalledWith(
      "START_SESSION",
      expect.objectContaining({ cacheOnly: true }),
    );
  });
  it.each([
    ["signedOut", undefined, "登录免费使用", "授权后回到原网页"],
    ["signedIn", "AVAILABLE", "开始学习", "官方", 1],
    ["signedIn", undefined, "查看缓存", "-7 积分", -7],
    ["signedIn", "PAUSED", "查看缓存", "暂停"],
    ["signedIn", "NOT_CONFIGURED", "查看缓存", "尚未开通"],
    ["signedIn", "EXHAUSTED", "查看缓存", "重置"],
    ["offline", undefined, "查看缓存", "连接"],
    ["expired", undefined, "重新授权", "失效"],
    ["refreshUnknown", undefined, "重新授权", "无法确认登录状态"],
  ] as const)("%s %s", async (state, serviceStatus, title, hint, remaining?: number) => {
    const login = vi.fn(() => Promise.resolve(true));
    const subject = dependencies({
      listProfiles: () => Promise.resolve([]),
      official: {
        origin: "https://fake.invalid",
        login,
        status: () =>
          Promise.resolve({
            mode: "official",
            state,
            remaining,
            serviceStatus,
            generation: "g",
            resetAt: "2030-01-01T00:00:00Z",
          }),
      },
    });
    const node = root();
    await createPopupPage(node, subject);
    expect(node.querySelectorAll("[data-primary]:not([hidden])")).toHaveLength(1);
    expect(primary().textContent).toBe(title);
    expect(subline().textContent).toContain(hint);
    if (state === "refreshUnknown") {
      expect(subline().textContent).toContain("本机缓存仍可用");
      node.querySelector<HTMLButtonElement>("[data-secondary]")!.click();
      expect(subject.sendCommand).toHaveBeenCalledWith(
        "START_SESSION",
        expect.objectContaining({ cacheOnly: true, generation: "g" }),
      );
      return;
    }
    primary().click();
    if (title === "查看缓存")
      expect(subject.sendCommand).toHaveBeenCalledWith(
        "START_SESSION",
        expect.objectContaining({ cacheOnly: true, generation: "g" }),
      );
    else if (title !== "开始学习") {
      expect(login).toHaveBeenCalledWith("g");
      await vi.waitFor(() => expect(primary().textContent).toBe("刷新状态"));
      expect(subject.openOptions).not.toHaveBeenCalled();
      expect(subject.sendCommand).not.toHaveBeenCalled();
    }
  });
  it("uses the normal custom session for cache browsing without a model", async () => {
    const subject = dependencies({
      listProfiles: () => Promise.resolve([]),
      official: {
        origin: "https://fake.invalid",
        login: vi.fn(),
        status: () =>
          Promise.resolve({
            mode: "custom",
            state: "signedOut",
            customSelected: true,
            generation: "g",
          }),
      },
    });
    await createPopupPage(root(), subject);
    expect(primary().textContent).toBe("查看缓存");
    primary().click();
    expect(subject.sendCommand).toHaveBeenCalledWith("START_SESSION", {
      tabId: 7,
      url: "https://example.com/article",
      generation: "g",
    });
  });
  it("never upgrades a paused cache session after recovery", async () => {
    const subject = dependencies({
      getStatus: () => Promise.resolve(status({ state: "paused", cacheOnly: true })),
      official: {
        origin: "https://fake.invalid",
        login: vi.fn(),
        status: () => Promise.resolve({ mode: "official", state: "signedIn", generation: "g" }),
      },
    });
    await createPopupPage(root(), subject);
    expect(primary().textContent).toBe("继续查看缓存");
    primary().click();
    expect(subject.sendCommand).toHaveBeenCalledWith(
      "START_SESSION",
      expect.objectContaining({ cacheOnly: true }),
    );
  });
  it("does not start on the Chrome Web Store", async () => {
    await createPopupPage(
      root(),
      dependencies({
        getActiveTab: () =>
          Promise.resolve({ id: 5, url: "https://chromewebstore.google.com/detail/any" }),
        official: {
          origin: "https://fake.invalid",
          login: vi.fn(),
          status: () => Promise.resolve({ mode: "official", state: "signedIn", generation: "g" }),
        },
      }),
    );
    expect(primary().textContent).toBe("打开示例");
  });
  it("offers the sample on restricted pages but keeps custom profiles on articles", async () => {
    const official = {
      origin: "https://fake.invalid",
      login: vi.fn(() => Promise.resolve(true)),
      status: () =>
        Promise.resolve({
          mode: "custom" as const,
          state: "signedOut" as const,
          generation: "g",
        }),
    };
    await createPopupPage(root(), dependencies({ official }));
    expect(subline().textContent).toContain("DeepSeek");
    await createPopupPage(
      root(),
      dependencies({
        official: {
          ...official,
          status: () => Promise.resolve({ mode: "official", state: "signedIn", generation: "g" }),
        },
        getActiveTab: () => Promise.resolve({ id: 4, url: "chrome://settings" }),
      }),
    );
    expect(primary().textContent).toBe("打开示例");
  });
});
describe("Popup", () => {
  it("shows only a title row, one primary button and a model subline", async () => {
    await createPopupPage(root(), dependencies());

    expect(document.querySelectorAll("button")).toHaveLength(2); // 主按钮 + 齿轮
    expect(document.querySelector("select")).toBeNull();
    expect(document.querySelector("[data-count]")).toBeNull();
    expect(primary().textContent).toBe("开始学习");
    expect(subline().textContent).toContain("DeepSeek · deepseek-v4-flash");
  });

  it("开启预载时副标题追加「预载详解已开启」", async () => {
    await createPopupPage(root(), dependencies({ getPrefetchDetail: () => Promise.resolve(true) }));

    expect(subline().textContent).toBe("DeepSeek · deepseek-v4-flash · 预载详解已开启");
  });

  it("关闭预载时副标题只有模型信息", async () => {
    await createPopupPage(root(), dependencies());

    expect(subline().textContent).toBe("DeepSeek · deepseek-v4-flash");
  });

  it("运行中的「详解预载中 n/m」仍覆盖副标题", async () => {
    await createPopupPage(
      root(),
      dependencies({
        getPrefetchDetail: () => Promise.resolve(true),
        getStatus: () =>
          Promise.resolve(
            status({
              state: "running",
              discovered: 4,
              ready: 2,
              detailTotal: 6,
              detailReady: 1,
              detailFailed: 0,
            }),
          ),
      }),
    );

    expect(subline().textContent).toBe("详解预载中 1/6");
  });

  it("starts a session from the stopped state", async () => {
    const subject = dependencies();
    await createPopupPage(root(), subject);

    primary().click();

    await vi.waitFor(() =>
      expect(subject.sendCommand).toHaveBeenCalledWith("START_SESSION", {
        tabId: 7,
        url: "https://example.com/article",
      }),
    );
  });

  it("shows live progress while running and pauses on click", async () => {
    const subject = dependencies({
      getStatus: vi.fn(() =>
        Promise.resolve(status({ state: "running", discovered: 5, queued: 3, ready: 2 })),
      ),
      sendCommand: vi.fn(() =>
        Promise.resolve(status({ state: "paused", discovered: 5, queued: 3, ready: 2 })),
      ),
    });
    await createPopupPage(root(), subject);

    expect(primary().textContent).toBe("解析中… 2/5（点击暂停）");
    primary().click();

    await vi.waitFor(() =>
      expect(subject.sendCommand).toHaveBeenCalledWith("PAUSE_SESSION", expect.anything()),
    );
    expect(primary().textContent).toBe("继续学习");
  });

  it("resumes a paused session with START_SESSION", async () => {
    const subject = dependencies({
      getStatus: vi.fn(() =>
        Promise.resolve(status({ state: "paused", discovered: 5, queued: 3, ready: 2 })),
      ),
    });
    await createPopupPage(root(), subject);

    expect(primary().textContent).toBe("继续学习");
    primary().click();

    await vi.waitFor(() =>
      expect(subject.sendCommand).toHaveBeenCalledWith("START_SESSION", expect.anything()),
    );
  });

  it("offers to restore the page once every sentence resolved", async () => {
    const subject = dependencies({
      getStatus: vi.fn(() =>
        Promise.resolve(status({ state: "running", discovered: 5, ready: 4, failed: 1 })),
      ),
    });
    await createPopupPage(root(), subject);

    expect(primary().textContent).toBe("恢复网页原文");
    primary().click();

    await vi.waitFor(() =>
      expect(subject.sendCommand).toHaveBeenCalledWith("STOP_SESSION", expect.anything()),
    );
  });

  it("offers 恢复网页原文 while parsing is still under way", async () => {
    const subject = dependencies({
      getStatus: vi.fn(() =>
        Promise.resolve(status({ state: "running", discovered: 5, queued: 3, ready: 2 })),
      ),
      sendCommand: vi.fn(() => Promise.resolve(status({}))),
    });
    await createPopupPage(root(), subject);

    const secondary = document.querySelector<HTMLButtonElement>("[data-secondary]");
    expect(secondary?.textContent).toBe("恢复网页原文");
    secondary!.click();

    await vi.waitFor(() =>
      expect(subject.sendCommand).toHaveBeenCalledWith("STOP_SESSION", expect.anything()),
    );
    await vi.waitFor(() => expect(primary().textContent).toBe("开始学习"));
    expect(document.querySelector("[data-secondary]")).toBeNull();
  });

  it("offers 恢复网页原文 while paused and hides it once the primary button restores", async () => {
    const paused = dependencies({
      getStatus: vi.fn(() =>
        Promise.resolve(status({ state: "paused", discovered: 5, queued: 3, ready: 2 })),
      ),
    });
    await createPopupPage(root(), paused);
    expect(document.querySelector("[data-secondary]")?.textContent).toBe("恢复网页原文");

    const complete = dependencies({
      getStatus: vi.fn(() =>
        Promise.resolve(status({ state: "running", discovered: 5, ready: 4, failed: 1 })),
      ),
    });
    await createPopupPage(root(), complete);
    expect(primary().textContent).toBe("恢复网页原文");
    expect(document.querySelector("[data-secondary]")).toBeNull();
  });

  it("disables the button while a command is in flight", async () => {
    let release: (value: SessionStatus) => void;
    const subject = dependencies({
      sendCommand: vi.fn(
        () =>
          new Promise<SessionStatus>((resolve) => {
            release = resolve;
          }),
      ),
    });
    await createPopupPage(root(), subject);

    primary().click();
    expect(primary().disabled).toBe(true);

    release!(status({ state: "running", discovered: 1, queued: 1 }));
    await vi.waitFor(() => expect(primary().disabled).toBe(false));
  });

  it("disables the primary button on unsupported pages", async () => {
    const subject = dependencies({
      getActiveTab: vi.fn(() => Promise.resolve({ id: 7, url: "chrome://extensions" })),
    });
    await createPopupPage(root(), subject);

    expect(primary().disabled).toBe(true);
    expect(subline().textContent).toContain("此页面不支持句法解析");
  });

  it("opens the options page from the gear button", async () => {
    const subject = dependencies();
    await createPopupPage(root(), subject);

    document.querySelector<HTMLButtonElement>("[data-action='open-options']")!.click();

    expect(subject.openOptions).toHaveBeenCalled();
  });

  it("shows detail prefetch progress in the subline while it is running", async () => {
    await createPopupPage(
      root(),
      dependencies({
        getStatus: vi.fn(() =>
          Promise.resolve(
            status({
              state: "running",
              discovered: 5,
              ready: 5,
              detailTotal: 20,
              detailReady: 7,
              detailFailed: 1,
            }),
          ),
        ),
      }),
    );
    expect(subline().textContent).toContain("详解预载中 8/20");
  });

  it("shows a one-line error on command failure", async () => {
    const subject = dependencies({
      sendCommand: vi.fn(() => Promise.reject(new Error("boom"))),
    });
    await createPopupPage(root(), subject);

    primary().click();

    await vi.waitFor(() => expect(subline().textContent).toContain("操作失败"));
  });
});

describe("cache-only mode (no profile configured)", () => {
  const noProfile = (overrides: Partial<PopupDependencies> = {}) =>
    dependencies({
      listProfiles: vi.fn(() => Promise.resolve([])),
      getActiveProfileId: vi.fn(() => Promise.resolve(undefined)),
      ...overrides,
    });

  it("shows 查看缓存 on supported pages and starts a session on click", async () => {
    const subject = noProfile();
    await createPopupPage(root(), subject);

    expect(primary().textContent).toBe("查看缓存");
    expect(primary().disabled).toBe(false);
    expect(subline().textContent).toContain("尚未配置模型");
    primary().click();

    await vi.waitFor(() =>
      expect(subject.sendCommand).toHaveBeenCalledWith("START_SESSION", expect.anything()),
    );
    expect(subject.openOptions).not.toHaveBeenCalled();
  });

  it("shows cache-hit progress wording while a cache-only session runs", async () => {
    await createPopupPage(
      root(),
      noProfile({
        getStatus: vi.fn(() =>
          // 带 inFlight 才表示「还在跑」——否则当前无工作，主按钮该给恢复入口。
          Promise.resolve(
            status({ state: "running", discovered: 5, ready: 2, skipped: 1, inFlight: 1 }),
          ),
        ),
      }),
    );

    expect(primary().textContent).toBe("缓存命中 2/5 句（点击暂停）");
  });

  it("completes a cache-only session into 恢复网页原文 when hits and skips cover everything", async () => {
    await createPopupPage(
      root(),
      noProfile({
        getStatus: vi.fn(() =>
          Promise.resolve(status({ state: "running", discovered: 5, ready: 3, skipped: 2 })),
        ),
      }),
    );

    expect(primary().textContent).toBe("恢复网页原文");
  });

  it("resumes a paused cache-only session with 继续学习", async () => {
    await createPopupPage(
      root(),
      noProfile({
        getStatus: vi.fn(() =>
          Promise.resolve(status({ state: "paused", discovered: 5, ready: 2, skipped: 1 })),
        ),
      }),
    );

    expect(primary().textContent).toBe("继续学习");
  });

  it("未配置模型时即使预载开启也不追加预载文案", async () => {
    await createPopupPage(root(), noProfile({ getPrefetchDetail: () => Promise.resolve(true) }));

    expect(subline().textContent).not.toContain("预载详解已开启");
  });

  it("keeps the setup entry on unsupported pages", async () => {
    const subject = noProfile({
      getActiveTab: vi.fn(() => Promise.resolve({ id: 7, url: "chrome://extensions" })),
    });
    await createPopupPage(root(), subject);

    expect(primary().textContent).toBe("去配置模型");
    expect(primary().disabled).toBe(false);
    expect(subline().textContent).toContain("先在设置页添加一个");
    primary().click();
    await vi.waitFor(() => expect(subject.openOptions).toHaveBeenCalled());
    expect(subject.sendCommand).not.toHaveBeenCalled();
  });
});

describe("runtimeDependencies", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("sends page-scoped runtime messages the service worker validator accepts", async () => {
    const sendMessage = vi.fn<(message: unknown) => Promise<never>>(() =>
      Promise.resolve({ type: "ACK" } as never),
    );
    vi.stubGlobal("chrome", {
      runtime: { sendMessage, openOptionsPage: vi.fn() },
      tabs: { query: vi.fn() },
      storage: {
        local: {
          get: vi.fn(() => Promise.resolve({})),
          set: vi.fn(() => Promise.resolve(undefined)),
        },
      },
    });

    const deps = runtimeDependencies();
    await deps.getStatus({ tabId: 7 });
    await deps.sendCommand("START_SESSION", { tabId: 7 });

    for (const [message] of sendMessage.mock.calls) {
      expect((message as { documentId: string }).documentId).toBe("popup-tab-7");
      expect(isRequestMessage(message)).toBe(true);
    }
  });
});

/**
 * popup 只在打开时取一次状态，之后不再更新:解析在弹窗开着的时候跑完，主按钮
 * 仍停在「解析中…」，要关掉重开才会变成「恢复网页原文」。
 */
describe("popup 跟随会话状态刷新", () => {
  it("解析跑完后主按钮自动变成恢复入口", async () => {
    vi.useFakeTimers();
    const getStatus = vi
      .fn()
      .mockResolvedValueOnce(
        status({ state: "running", discovered: 4, queued: 1, ready: 1, inFlight: 1 }),
      )
      .mockResolvedValue(status({ state: "running", discovered: 4, queued: 0, ready: 4 }));
    await createPopupPage(root(), dependencies({ getStatus }));

    expect(primary().textContent).toContain("解析中");

    await vi.advanceTimersByTimeAsync(1500);

    expect(primary().textContent).toBe("恢复网页原文");
    vi.useRealTimers();
  });

  it("弹窗关闭后停止轮询", async () => {
    vi.useFakeTimers();
    const getStatus = vi
      .fn()
      .mockResolvedValue(status({ state: "running", discovered: 4, queued: 1, inFlight: 1 }));
    await createPopupPage(root(), dependencies({ getStatus }));
    const calls = getStatus.mock.calls.length;

    window.dispatchEvent(new Event("pagehide"));
    await vi.advanceTimersByTimeAsync(5000);

    expect(getStatus.mock.calls.length).toBe(calls);
    vi.useRealTimers();
  });
});
