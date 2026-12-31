// @vitest-environment happy-dom

import { beforeAll, beforeEach, describe, expect, it, vi } from "vitest";
import type { ExtensionErrorCode } from "../shared/errors";
import type { OptionsDependencies } from "./options";

let createOptionsPage: typeof import("./options").createOptionsPage;

beforeAll(async () => {
  const entryRoot = document.createElement("main");
  entryRoot.id = "app";
  document.body.append(entryRoot);
  ({ createOptionsPage } = await import("./options"));
});

function dependencies(overrides: Partial<OptionsDependencies> = {}): OptionsDependencies {
  return {
    listProfiles: vi.fn(() => Promise.resolve([])),
    getProfile: vi.fn(() => Promise.resolve(undefined)),
    saveProfile: vi.fn(() => Promise.resolve()),
    requestPermission: vi.fn(() => Promise.resolve(true)),
    testProfile: vi.fn(() =>
      Promise.resolve({ success: true, jsonSchemaSupport: "supported" as const }),
    ),
    getCacheStats: vi.fn(() =>
      Promise.resolve({ entries: 3, estimatedBytes: 1_500_000, limitBytes: 50_000_000 }),
    ),
    clearCache: vi.fn(() => Promise.resolve()),
    getCacheLimitMb: vi.fn(() => Promise.resolve(50)),
    setCacheLimitMb: vi.fn(() => Promise.resolve()),
    getActiveProfileId: vi.fn(() => Promise.resolve(undefined as string | undefined)),
    setActiveProfile: vi.fn(() => Promise.resolve()),
    confirm: vi.fn(() => true),
    exportCacheFile: vi.fn(() =>
      Promise.resolve({
        format: "english-syntax-cache" as const,
        formatVersion: 1 as const,
        schemaVersion: 1,
        exportedAt: "2026-07-20T00:00:00.000Z",
        core: [],
        detail: [],
      }),
    ),
    importCacheFile: vi.fn(() =>
      Promise.resolve({ ok: true as const, added: 2, skipped: 1, invalid: 0 }),
    ),
    getPrefetchDetail: vi.fn(() => Promise.resolve(false)),
    getStreamRendering: vi.fn(() => Promise.resolve(true)),
    setStreamRendering: vi.fn(() => Promise.resolve()),
    setPrefetchDetail: vi.fn(() => Promise.resolve()),
    getTtsSource: vi.fn(() => Promise.resolve(undefined)),
    saveTtsSource: vi.fn(() => Promise.resolve()),
    ...overrides,
  };
}

function root(): HTMLElement {
  document.body.textContent = "";
  const element = document.createElement("main");
  document.body.append(element);
  return element;
}

function inputByLabel(label: string): HTMLInputElement {
  const labels = [...document.querySelectorAll("label")];
  const match = labels.find((element) => element.textContent?.includes(label));
  const id = match?.htmlFor;
  const input = id === undefined ? null : document.querySelector<HTMLInputElement>("#" + id);
  if (input === null) throw new Error("missing input for " + label);
  return input;
}

function fillRequiredProfile(): void {
  inputByLabel("显示名称").value = "DeepSeek";
  inputByLabel("Base URL").value = "https://api.example.com/v1";
  inputByLabel("API Key").value = "secret-value";
  inputByLabel("Model").value = "deepseek-chat";
  inputByLabel("请求超时").value = "45";
}

describe("Options page", () => {
  it.each([
    ["refreshUnknown", "无法确认登录状态"],
    ["offline", "检查网络"],
    ["expired", "失效"],
  ] as const)("explains %s and cached access", async (state, hint) => {
    const node = root();
    await createOptionsPage(
      node,
      dependencies({
        official: {
          origin: "https://fake.invalid",
          observe: () => undefined,
          account: () =>
            Promise.resolve({ mode: "official", state, generation: "g", accountId: "a" }),
        },
      }),
    );
    await vi.waitFor(() => expect(node.textContent).toContain(hint));
    expect(node.textContent).toContain("本机缓存仍可用");
    const login = node.querySelector<HTMLButtonElement>("#official-login")!;
    expect(login.hidden).toBe(state === "offline");
    if (!login.hidden) expect(login.textContent).toBe("重新授权");
  });
  it("shows technical hints only after explicitly selecting custom models", async () => {
    const node = root();
    await createOptionsPage(
      node,
      dependencies({
        official: {
          origin: "https://fake.invalid",
          account: (action) =>
            Promise.resolve({
              mode: "custom",
              customSelected: action === "custom",
              state: "signedOut",
              generation: "g",
            }),
        },
      }),
    );
    const visible = () =>
      [...node.querySelectorAll("p")]
        .filter((p) => !p.closest("[hidden]"))
        .map((p) => p.textContent)
        .join(" ");
    await vi.waitFor(() => expect(visible()).toContain("未登录"));
    expect(visible()).not.toMatch(/token|OpenAI|端点|JSON Schema|供应商/i);
    expect(visible()).toMatch(/第三方.*积分/);
    expect(
      node.querySelector("[data-prefetch-detail]")?.parentElement?.nextElementSibling?.textContent,
    ).toContain("额外消耗积分");
    node.querySelector<HTMLButtonElement>("#official-custom")!.click();
    await vi.waitFor(() => expect(visible()).toMatch(/token.*OpenAI 兼容端点.*JSON Schema/s));
  });
  it("reports incomplete login after rechecking without switching away from custom", async () => {
    const node = root();
    const actions: string[] = [];
    await createOptionsPage(
      node,
      dependencies({
        official: {
          origin: "https://fake.invalid",
          account: (action) => {
            actions.push(action);
            if (action === "login") return Promise.reject(Error("cancelled"));
            return Promise.resolve({
              mode: "custom",
              customSelected: true,
              state: "signedOut",
              generation: "g",
            });
          },
        },
      }),
    );
    const login = node.querySelector<HTMLButtonElement>("#official-login")!;
    await vi.waitFor(() => expect(login.disabled).toBe(false));
    login.click();
    await vi.waitFor(() => expect(node.textContent).toContain("官方登录未完成"));
    expect(node.textContent).toContain("当前使用自配模型");
    expect(login.disabled).toBe(false);
    expect(actions).toEqual(["status", "login", "status"]);
  });
  it.each(["own", "external"])(
    "handles %s learningReady while logout awaits prefetch settings",
    async (source) => {
      let notify!: (generation: string, ready: boolean) => void;
      let finish!: (enabled: boolean) => void;
      const pending = new Promise<boolean>((resolve) => {
        finish = resolve;
      });
      const getPrefetchDetail = vi.fn(() => Promise.resolve(false));
      let owner = "account-A";
      const node = root();
      await createOptionsPage(
        node,
        dependencies({
          getPrefetchDetail,
          official: {
            origin: "https://fake.invalid",
            observe: (listener) => {
              notify = listener;
            },
            account: async (action) => {
              if (action === "logout") {
                await Promise.resolve();
                notify("logout", false);
                owner = "";
              }
              return owner
                ? {
                    mode: "official",
                    state: "signedIn",
                    generation: owner,
                    remaining: owner === "account-A" ? 1 : 2,
                    accountId: owner,
                  }
                : {
                    mode: "official",
                    state: "signedOut",
                    generation: "logout",
                    revokeFailed: action === "logout",
                  };
            },
          },
        }),
      );
      await vi.waitFor(() =>
        expect(node.textContent).toContain(owner === "account-A" ? "今日剩余 1" : "今日剩余 2"),
      );
      getPrefetchDetail.mockReturnValueOnce(pending);
      node.querySelector<HTMLButtonElement>("#official-logout")!.click();
      await vi.waitFor(() => expect(getPrefetchDetail).toHaveBeenCalledTimes(2));
      notify("logout", true);
      if (source === "external") {
        owner = "account-B";
        notify(owner, false);
        notify(owner, true);
        await vi.waitFor(() =>
          expect(node.textContent).toContain(owner === "account-A" ? "今日剩余 1" : "今日剩余 2"),
        );
      }
      finish(true);
      await pending;
      if (source === "own") {
        await vi.waitFor(() => expect(node.textContent).toContain("未登录"));
        expect(node.textContent).toContain("请前往官网账号页撤销设备授权");
      } else {
        expect(node.textContent).toContain(owner === "account-A" ? "今日剩余 1" : "今日剩余 2");
        expect(node.querySelector<HTMLInputElement>("[data-prefetch-detail]")!.checked).toBe(false);
      }
    },
  );
  it.each([
    ["SITE", "平台共享额度"],
    ["PERSONAL", "个人积分"],
  ] as const)("distinguishes %s exhaustion", async (limitReason, label) => {
    const node = root();
    await createOptionsPage(
      node,
      dependencies({
        official: {
          origin: "https://fake.invalid",
          account: () =>
            Promise.resolve({
              mode: "official",
              state: "signedIn",
              generation: "g",
              serviceStatus: "EXHAUSTED",
              remaining: -7,
              limitReason,
              resetAt: "2030-06-01T00:00:00Z",
            }),
        },
      }),
    );
    await vi.waitFor(() => expect(node.textContent).toContain(`${label}不足`));
    expect(node.textContent).toMatch(/-7 积分.*2030.*重置.*本机缓存仍可用/);
  });
  it.each(["SCOPE", "SUPPLIER_CHANGED", "CONSENT_REQUIRED"] as const)(
    "handles paused %s",
    async (limitReason) => {
      const node = root();
      const account = vi.fn(() =>
        Promise.resolve({
          state: "signedIn" as const,
          mode: "official" as const,
          generation: "g",
          accountId: "a",
          serviceStatus: "PAUSED" as const,
          limitReason,
        }),
      );
      await createOptionsPage(
        node,
        dependencies({
          official: { origin: "https://fake.invalid", account },
          requestPermission: () => Promise.resolve(true),
        }),
      );
      const login = node.querySelector<HTMLButtonElement>("#official-login")!;
      expect(login.hidden).toBe(true);
      if (limitReason === "SCOPE")
        return expect(node.textContent).toMatch(/尚未开通.*核对登录账号/);
      expect(node.textContent).toMatch(/账号页.*确认数据处理/);
      expect(node.querySelector('a[href="https://fake.invalid/account"]')?.textContent).toContain(
        "确认数据处理",
      );
    },
  );
  it.each(["picker", "read"])(
    "rejects an import across account change during %s",
    async (phase) => {
      let owner = "account-A";
      const official = {
        origin: "https://fake.invalid",
        account: () =>
          Promise.resolve({
            mode: "official" as const,
            state: "signedIn" as const,
            generation: owner,
            remaining: owner === "account-A" ? 1 : 2,
            accountId: owner,
          }),
      };
      const subject = dependencies({ official });
      const node = root();
      await createOptionsPage(node, subject);
      await vi.waitFor(() =>
        expect(node.textContent).toContain(owner === "account-A" ? "今日剩余 1" : "今日剩余 2"),
      );
      node.querySelector<HTMLButtonElement>("[data-action=import-cache]")!.click();
      const input = node.querySelector<HTMLInputElement>("[data-import-input]")!;
      let finish!: (s: string) => void;
      const text = new Promise<string>((resolve) => {
        finish = resolve;
      });
      Object.defineProperty(input, "files", { value: [{ text: () => text }] });
      if (phase === "read") input.dispatchEvent(new Event("change"));
      owner = "account-B";
      node.querySelector<HTMLButtonElement>("#official-status")!.click();
      await vi.waitFor(() =>
        expect(node.textContent).toContain(owner === "account-A" ? "今日剩余 1" : "今日剩余 2"),
      );
      if (phase === "picker") input.dispatchEvent(new Event("change"));
      finish("{}");
      await vi.waitFor(() => expect(node.textContent).toMatch(/导入失败|导入完成/));
      expect(subject.importCacheFile).not.toHaveBeenCalled();
    },
  );
  it("shows the custom form only after selecting it and never shows five actions", async () => {
    const node = root();
    await createOptionsPage(
      node,
      dependencies({
        official: {
          origin: "https://fake.invalid",
          account: (action) =>
            Promise.resolve({
              mode: "custom",
              state: "signedOut",
              generation: "g",
              customSelected: action === "custom",
            }),
        },
      }),
    );
    const form = node.querySelector("form")!.closest("section")!;
    expect(form.hidden).toBe(true);
    expect(node.querySelector("#official-logout:not([hidden])")).toBeNull();
    expect(node.querySelector('a[href="https://fake.invalid/sample"]')).not.toBeNull();
    node.querySelector<HTMLButtonElement>("#official-custom")!.click();
    await vi.waitFor(() => expect(form.hidden).toBe(false));
  });
  it("resyncs custom settings without replaying a cancelled login", async () => {
    const node = root();
    const account = vi.fn((action: string) => {
      if (action === "login") return Promise.reject(Error("cancelled"));
      return Promise.resolve({
        mode: "custom" as const,
        state: "signedOut" as const,
        generation: "g",
        customSelected: true,
      });
    });
    await createOptionsPage(
      node,
      dependencies({
        official: { origin: "https://fake.invalid", account },
        requestPermission: () => Promise.resolve(true),
      }),
    );
    const login = node.querySelector<HTMLButtonElement>("#official-login")!;
    await vi.waitFor(() => expect(login.disabled).toBe(false));
    login.click();
    await vi.waitFor(() => expect(account).toHaveBeenCalledTimes(3));
    expect(account.mock.calls.map(([action]) => action)).toEqual(["status", "login", "status"]);
    expect(node.querySelector("form")!.closest("section")!.hidden).toBe(false);
  });
  it("requests only the pinned origin on login and stops if denied", async () => {
    const account = vi.fn(() =>
      Promise.resolve({ mode: "custom" as const, state: "signedOut" as const }),
    );
    const requestPermission = vi.fn(() => Promise.resolve(false));
    const node = root();
    await createOptionsPage(
      node,
      dependencies({ official: { origin: "https://fake.invalid", account }, requestPermission }),
    );
    expect(node.textContent).toContain("积分");
    node.querySelector<HTMLButtonElement>("#official-login")!.click();
    await vi.waitFor(() => expect(node.textContent).toContain("未授权"));
    expect(requestPermission).toHaveBeenCalledWith("https://fake.invalid/*");
    expect(account.mock.calls).toEqual([["status"]]);
  });
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it("renders accessible native profile fields and keeps the API key masked", async () => {
    await createOptionsPage(root(), dependencies());

    expect(inputByLabel("显示名称")).toBeInstanceOf(HTMLInputElement);
    expect(inputByLabel("Base URL")).toBeInstanceOf(HTMLInputElement);
    expect(inputByLabel("API Key").type).toBe("password");
    expect(inputByLabel("Model")).toBeInstanceOf(HTMLInputElement);
    expect(inputByLabel("请求超时").type).toBe("number");
    expect(document.body.textContent).toContain("自定义请求头");
    expect(document.querySelector("form")).toBeInstanceOf(HTMLFormElement);
    expect(document.querySelector("button[type='submit']")?.textContent).toBe("保存配置");
  });

  it("shows the local-storage privacy warning before the first save", async () => {
    await createOptionsPage(root(), dependencies());

    const warning = document.querySelector("[role='note']");
    expect(warning?.textContent).toContain("不是系统级加密保险箱");
    expect(warning?.textContent).toContain("个人可信设备");
  });

  it("requests only the normalized model origin when saving", async () => {
    const subject = dependencies();
    await createOptionsPage(root(), subject);
    fillRequiredProfile();

    document.querySelector<HTMLFormElement>("form")!.requestSubmit();
    await vi.waitFor(() => expect(subject.saveProfile).toHaveBeenCalledOnce());

    expect(subject.requestPermission).toHaveBeenCalledWith("https://api.example.com/*");
    expect(subject.saveProfile).toHaveBeenCalledWith(
      expect.objectContaining({
        name: "DeepSeek",
        baseUrl: "https://api.example.com/v1",
        apiKey: "secret-value",
        model: "deepseek-chat",
        timeoutMs: 45_000,
      }),
    );
    expect(document.body.textContent).not.toContain("secret-value");
    expect(document.querySelector("[data-api-key]")).toBeNull();
  });

  it("renders repeatable custom headers and rejects forbidden names inline", async () => {
    const subject = dependencies();
    await createOptionsPage(root(), subject);
    fillRequiredProfile();
    document.querySelector<HTMLButtonElement>("[data-action='add-header']")!.click();
    const row = document.querySelector<HTMLElement>("[data-header-row]")!;
    row.querySelector<HTMLInputElement>("[data-header-name]")!.value = "Authorization";
    row.querySelector<HTMLInputElement>("[data-header-value]")!.value = "Bearer hidden";

    document.querySelector<HTMLFormElement>("form")!.requestSubmit();

    await vi.waitFor(() => {
      expect(row.querySelector("[role='alert']")?.textContent).toContain("不能使用");
    });
    expect(subject.saveProfile).not.toHaveBeenCalled();
    expect(document.body.textContent).not.toContain("Bearer hidden");
  });

  it("requests the exact origin before testing and distinguishes connection results", async () => {
    const cases: [ExtensionErrorCode | "JSON_UNSUPPORTED" | undefined, string][] = [
      [undefined, "连接成功，模型支持 JSON Schema"],
      ["HOST_PERMISSION_DENIED", "未获得模型地址访问权限"],
      ["NETWORK_ERROR", "网络连接失败"],
      ["AUTH_FAILED", "鉴权失败，请检查 API Key"],
      ["MODEL_NOT_FOUND", "未找到指定模型"],
      ["INVALID_MODEL_OUTPUT", "模型未能返回有效 JSON"],
      ["JSON_UNSUPPORTED", "连接成功，配置可用"],
    ];

    for (const [error, expected] of cases) {
      const subject = dependencies({
        testProfile: vi.fn(() =>
          Promise.resolve(
            error === undefined
              ? { success: true, jsonSchemaSupport: "supported" as const }
              : error === "JSON_UNSUPPORTED"
                ? { success: true, jsonSchemaSupport: "unsupported" as const }
                : { success: false, error },
          ),
        ),
      });
      await createOptionsPage(root(), subject);
      fillRequiredProfile();
      document.querySelector<HTMLButtonElement>("[data-action='test-profile']")!.click();

      await vi.waitFor(() =>
        expect(document.querySelector("[data-connection-result]")?.textContent).toContain(expected),
      );
      expect(subject.requestPermission).toHaveBeenCalledWith("https://api.example.com/*");
    }
  });

  it("403 鉴权失败提示 OLLAMA_ORIGINS 放行来源，而不是误导去查 API Key", async () => {
    const subject = dependencies({
      testProfile: vi.fn(() =>
        Promise.resolve({
          success: false,
          error: "AUTH_FAILED" as const,
          status: 403,
        }),
      ),
    });
    await createOptionsPage(root(), subject);
    fillRequiredProfile();
    document.querySelector<HTMLButtonElement>("[data-action='test-profile']")!.click();

    await vi.waitFor(() => {
      const text = document.querySelector("[data-connection-result]")?.textContent ?? "";
      expect(text).toContain("403");
      expect(text).toContain("OLLAMA_ORIGINS");
    });
  });

  it("测试连接期间按钮禁用并显示进行态，完成后恢复", async () => {
    let resolveTest!: (value: { success: true; jsonSchemaSupport: "supported" }) => void;
    const subject = dependencies({
      testProfile: vi.fn(
        () =>
          new Promise<{ success: true; jsonSchemaSupport: "supported" }>((resolve) => {
            resolveTest = resolve;
          }),
      ),
    });
    await createOptionsPage(root(), subject);
    fillRequiredProfile();
    const button = document.querySelector<HTMLButtonElement>("[data-action='test-profile']")!;
    button.click();

    await vi.waitFor(() => {
      expect(button.disabled).toBe(true);
      expect(button.textContent).toBe("测试中…");
      expect(document.querySelector("[data-connection-result]")?.textContent).toContain(
        "正在测试连接",
      );
    });

    resolveTest({ success: true, jsonSchemaSupport: "supported" });
    await vi.waitFor(() => {
      expect(button.disabled).toBe(false);
      expect(button.textContent).toBe("测试连接");
      expect(document.querySelector("[data-connection-result]")?.textContent).toContain("连接成功");
    });
  });

  it("保存配置期间提交按钮禁用并显示进行态，完成后恢复", async () => {
    let resolveSave!: () => void;
    const subject = dependencies({
      saveProfile: vi.fn(
        () =>
          new Promise<void>((resolve) => {
            resolveSave = resolve;
          }),
      ),
    });
    await createOptionsPage(root(), subject);
    fillRequiredProfile();
    const button = document.querySelector<HTMLButtonElement>("button[type='submit']")!;
    document.querySelector("form")!.dispatchEvent(new Event("submit", { cancelable: true }));

    await vi.waitFor(() => {
      expect(button.disabled).toBe(true);
      expect(button.textContent).toBe("保存中…");
    });

    await vi.waitFor(() => expect(subject.saveProfile).toHaveBeenCalled());
    resolveSave();
    await vi.waitFor(() => {
      expect(button.disabled).toBe(false);
      expect(button.textContent).toBe("保存配置");
      expect(document.querySelector("[data-connection-result]")?.textContent).toContain(
        "配置已保存",
      );
    });
  });

  it("shows the provider status and detail when the failure carries them", async () => {
    const subject = dependencies({
      testProfile: vi.fn(() =>
        Promise.resolve({
          success: false,
          error: "NETWORK_ERROR" as ExtensionErrorCode,
          status: 400,
          detail: '{"error":{"message":"messages: field required"}}',
        }),
      ),
    });
    await createOptionsPage(root(), subject);
    fillRequiredProfile();
    document.querySelector<HTMLButtonElement>("[data-action='test-profile']")!.click();

    await vi.waitFor(() => {
      const text = document.querySelector("[data-connection-result]")?.textContent ?? "";
      expect(text).toContain("HTTP 400");
      expect(text).toContain("messages: field required");
    });
  });

  it("explains that a saved API key is kept when the field is left empty", async () => {
    const subject = dependencies();
    await createOptionsPage(root(), subject);
    const apiKey = inputByLabel("API Key");
    expect(apiKey.placeholder).toContain("必填");
    fillRequiredProfile();

    document.querySelector<HTMLFormElement>("form")!.requestSubmit();
    await vi.waitFor(() => expect(subject.saveProfile).toHaveBeenCalledOnce());

    expect(apiKey.value).toBe("");
    expect(apiKey.placeholder).toContain("已保存");
    expect(apiKey.placeholder).toContain("留空");
  });

  it("offers the four cache limits and requires a button-triggered clear confirmation", async () => {
    const subject = dependencies({ confirm: vi.fn(() => false) });
    await createOptionsPage(root(), subject);

    const choices = [
      ...document.querySelectorAll<HTMLOptionElement>("#options-cache-limit option"),
    ];
    expect(choices.map((option) => option.textContent)).toEqual([
      "10 MB",
      "50 MB",
      "100 MB",
      "200 MB",
    ]);
    expect(document.body.textContent).toContain("3 条");

    const clear = document.querySelector<HTMLButtonElement>("[data-action='clear-cache']")!;
    clear.click();
    expect(subject.confirm).toHaveBeenCalledWith(expect.stringContaining("不会删除模型配置"));
    expect(subject.clearCache).not.toHaveBeenCalled();

    vi.mocked(subject.confirm).mockReturnValue(true);
    clear.click();
    await vi.waitFor(() => expect(subject.clearCache).toHaveBeenCalledOnce());
  });

  it("uses keyboard-operable controls with a CSS namespace and visible focus hook", async () => {
    await createOptionsPage(root(), dependencies());

    const buttons = [...document.querySelectorAll("button")];
    expect(buttons.length).toBeGreaterThan(2);
    expect(buttons.every((button) => button.tabIndex >= 0)).toBe(true);
    expect(document.querySelector(".options-page")).not.toBeNull();
    expect(document.querySelector("[data-focus-style='visible']")).not.toBeNull();
  });

  it("marks the active profile and lets another profile take over", async () => {
    const subject = dependencies({
      listProfiles: vi.fn(() =>
        Promise.resolve([
          {
            id: "p-1",
            name: "DeepSeek",
            baseUrl: "https://api.example.com/v1",
            model: "deepseek-v4-flash",
            timeoutMs: 45_000,
            jsonSchemaSupport: "unknown" as const,
          },
          {
            id: "p-2",
            name: "Local",
            baseUrl: "http://localhost:11434/v1",
            model: "qwen",
            timeoutMs: 45_000,
            jsonSchemaSupport: "unknown" as const,
          },
        ]),
      ),
      getProfile: vi.fn((profileId: string) =>
        Promise.resolve({
          id: profileId,
          name: "DeepSeek",
          baseUrl: "https://api.example.com/v1",
          apiKey: "secret",
          model: "deepseek-v4-flash",
          headers: {},
          timeoutMs: 45_000,
          jsonSchemaSupport: "unknown" as const,
        }),
      ),
      getActiveProfileId: vi.fn(() => Promise.resolve("p-1")),
    });
    await createOptionsPage(root(), subject);

    const select = document.querySelector<HTMLSelectElement>("#options-saved-profile")!;
    expect([...select.options].map((option) => option.textContent)).toEqual([
      "新建配置",
      "DeepSeek · deepseek-v4-flash（启用中）",
      "Local · qwen",
    ]);

    // 载入非启用配置 → 按钮可点,点击后设为启用
    select.value = "p-2";
    select.dispatchEvent(new Event("change"));
    const activate = document.querySelector<HTMLButtonElement>("[data-action='activate-profile']")!;
    await vi.waitFor(() => expect(activate.disabled).toBe(false));
    expect(activate.textContent).toBe("设为启用");

    activate.click();
    await vi.waitFor(() => expect(subject.setActiveProfile).toHaveBeenCalledWith("p-2"));
    await vi.waitFor(() =>
      expect([...select.options].map((option) => option.textContent)).toEqual([
        "新建配置",
        "DeepSeek · deepseek-v4-flash",
        "Local · qwen（启用中）",
      ]),
    );
    expect(activate.textContent).toBe("已启用");
    expect(activate.disabled).toBe(true);
  });

  it("切换启用期间按钮显示进行态文案", async () => {
    let resolveActivate!: () => void;
    const subject = dependencies({
      listProfiles: vi.fn(() =>
        Promise.resolve([
          {
            id: "p-2",
            name: "Local",
            baseUrl: "http://localhost:11434/v1",
            apiKey: "secret",
            model: "qwen",
            headers: {},
            timeoutMs: 45_000,
            jsonSchemaSupport: "unknown" as const,
          },
        ]),
      ),
      getProfile: vi.fn(() =>
        Promise.resolve({
          id: "p-2",
          name: "Local",
          baseUrl: "http://localhost:11434/v1",
          apiKey: "secret",
          model: "qwen",
          headers: {},
          timeoutMs: 45_000,
          jsonSchemaSupport: "unknown" as const,
        }),
      ),
      getActiveProfileId: vi.fn(() => Promise.resolve(undefined as string | undefined)),
      setActiveProfile: vi.fn(
        () =>
          new Promise<void>((resolve) => {
            resolveActivate = resolve;
          }),
      ),
    });
    await createOptionsPage(root(), subject);

    const select = document.querySelector<HTMLSelectElement>("#options-saved-profile")!;
    select.value = "p-2";
    select.dispatchEvent(new Event("change"));
    const activate = document.querySelector<HTMLButtonElement>("[data-action='activate-profile']")!;
    await vi.waitFor(() => expect(activate.disabled).toBe(false));

    activate.click();
    await vi.waitFor(() => {
      expect(activate.disabled).toBe(true);
      expect(activate.textContent).toBe("启用中…");
    });

    resolveActivate();
    await vi.waitFor(() =>
      expect(document.querySelector("[data-connection-result]")?.textContent).toContain(
        "已切换启用配置",
      ),
    );
  });

  it("keeps the activate button usable when switching the profile fails", async () => {
    const subject = dependencies({
      listProfiles: vi.fn(() =>
        Promise.resolve([
          {
            id: "p-1",
            name: "DeepSeek",
            baseUrl: "https://api.example.com/v1",
            model: "deepseek-v4-flash",
            timeoutMs: 45_000,
            jsonSchemaSupport: "unknown" as const,
          },
          {
            id: "p-2",
            name: "Local",
            baseUrl: "http://localhost:11434/v1",
            model: "qwen",
            timeoutMs: 45_000,
            jsonSchemaSupport: "unknown" as const,
          },
        ]),
      ),
      getProfile: vi.fn((profileId: string) =>
        Promise.resolve({
          id: profileId,
          name: "Local",
          baseUrl: "http://localhost:11434/v1",
          apiKey: "secret",
          model: "qwen",
          headers: {},
          timeoutMs: 45_000,
          jsonSchemaSupport: "unknown" as const,
        }),
      ),
      getActiveProfileId: vi.fn(() => Promise.resolve("p-1")),
      setActiveProfile: vi.fn(() => Promise.reject(new Error("Unknown model profile"))),
    });
    await createOptionsPage(root(), subject);

    const select = document.querySelector<HTMLSelectElement>("#options-saved-profile")!;
    select.value = "p-2";
    select.dispatchEvent(new Event("change"));
    const activate = document.querySelector<HTMLButtonElement>("[data-action='activate-profile']")!;
    await vi.waitFor(() => expect(activate.disabled).toBe(false));

    activate.click();
    await vi.waitFor(() =>
      expect(document.querySelector("[data-connection-result]")?.textContent).toContain(
        "切换启用配置失败",
      ),
    );
    expect(activate.disabled).toBe(false);
    expect(activate.textContent).toBe("设为启用");
  });
});

describe("cache import/export", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
    vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => undefined);
  });

  it("renders export and import controls inside the cache panel", async () => {
    await createOptionsPage(root(), dependencies());

    expect(document.querySelector("[data-action='export-cache']")?.textContent).toBe("导出缓存");
    expect(document.querySelector("[data-action='import-cache']")?.textContent).toBe("导入缓存");
    const fileInput = document.querySelector<HTMLInputElement>("[data-import-input]");
    expect(fileInput?.type).toBe("file");
    expect(fileInput?.accept).toBe(".json,application/json");
  });

  it("invokes the export dependency and triggers a download when 导出缓存 is clicked", async () => {
    const subject = dependencies();
    await createOptionsPage(root(), subject);
    const urlSpy = vi.spyOn(URL, "createObjectURL").mockReturnValue("blob:fake");
    const revokeSpy = vi.spyOn(URL, "revokeObjectURL").mockImplementation(() => undefined);

    document.querySelector<HTMLButtonElement>("[data-action='export-cache']")!.click();

    await vi.waitFor(() => expect(subject.exportCacheFile).toHaveBeenCalledOnce());
    expect(urlSpy).toHaveBeenCalledOnce();
    expect(revokeSpy).toHaveBeenCalledWith("blob:fake");
    expect(document.body.textContent).toContain("已导出 0 条缓存");
  });

  it("shows merge counts and refreshes stats after a successful import", async () => {
    const subject = dependencies();
    await createOptionsPage(root(), subject);

    const fileInput = document.querySelector<HTMLInputElement>("[data-import-input]")!;
    const file = new File([JSON.stringify({ any: "thing" })], "cache.json", {
      type: "application/json",
    });
    Object.defineProperty(fileInput, "files", { value: [file], configurable: true });
    fileInput.dispatchEvent(new Event("change"));

    await vi.waitFor(() =>
      expect(document.body.textContent).toContain("新增 2 条，已有跳过 1 条，无效丢弃 0 条"),
    );
    expect(subject.importCacheFile).toHaveBeenCalledWith(JSON.stringify({ any: "thing" }));
    expect(subject.getCacheStats).toHaveBeenCalledTimes(2);
  });

  it("maps every import failure reason to a Chinese message", async () => {
    for (const [reason, message] of [
      ["not-json", "不是有效的 JSON"],
      ["bad-format", "文件格式不符"],
      ["schema-mismatch", "schema 版本不匹配"],
    ] as const) {
      const subject = dependencies({
        importCacheFile: vi.fn(() => Promise.resolve({ ok: false as const, reason })),
      });
      await createOptionsPage(root(), subject);
      const fileInput = document.querySelector<HTMLInputElement>("[data-import-input]")!;
      Object.defineProperty(fileInput, "files", {
        value: [new File(["x"], "cache.json")],
        configurable: true,
      });
      fileInput.dispatchEvent(new Event("change"));
      await vi.waitFor(() => expect(document.body.textContent).toContain(message));
    }
  });
});

describe("detail prefetch toggle", () => {
  it("renders the checkbox with the stored value", async () => {
    await createOptionsPage(
      root(),
      dependencies({ getPrefetchDetail: vi.fn(() => Promise.resolve(true)) }),
    );
    const checkbox = document.querySelector<HTMLInputElement>("[data-prefetch-detail]");
    expect(checkbox?.type).toBe("checkbox");
    expect(checkbox?.checked).toBe(true);
    expect(document.body.textContent).toContain("预载成分详解");
  });

  it("persists changes through setPrefetchDetail", async () => {
    const subject = dependencies();
    await createOptionsPage(root(), subject);
    const checkbox = document.querySelector<HTMLInputElement>("[data-prefetch-detail]")!;
    checkbox.checked = true;
    checkbox.dispatchEvent(new Event("change"));
    await vi.waitFor(() => expect(subject.setPrefetchDetail).toHaveBeenCalledWith(true));
  });

  it("reflects and persists the stream rendering toggle", async () => {
    const setStreamRendering = vi.fn(() => Promise.resolve());
    await createOptionsPage(
      root(),
      dependencies({
        getStreamRendering: vi.fn(() => Promise.resolve(false)),
        setStreamRendering,
      }),
    );

    const toggle = document.querySelector<HTMLInputElement>("[data-stream-rendering]")!;
    expect(toggle.checked).toBe(false);

    toggle.checked = true;
    toggle.dispatchEvent(new Event("change"));

    expect(setStreamRendering).toHaveBeenCalledWith(true);
  });
});

describe("朗读语音源设置", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  const storedTtsSource = {
    enabled: true,
    baseUrl: "https://api.siliconflow.cn/v1",
    apiKey: "sk-tts-secret",
    model: "FunAudioLLM/CosyVoice2-0.5B",
    voice: "benjamin",
  };

  it("renders preset voices and the stored config, masking the saved key", async () => {
    await createOptionsPage(
      root(),
      dependencies({
        getTtsSource: vi.fn(() => Promise.resolve({ ...storedTtsSource })),
      }),
    );

    const toggle = document.querySelector<HTMLInputElement>("[data-tts-enabled]")!;
    expect(toggle.type).toBe("checkbox");
    expect(toggle.checked).toBe(true);
    expect(inputByLabel("语音服务地址").value).toBe("https://api.siliconflow.cn/v1");
    // 已保存的密钥不回显:字段为空,占位符说明留空沿用。
    expect(inputByLabel("语音密钥").value).toBe("");
    expect(inputByLabel("语音密钥").placeholder).toContain("留空");
    expect(inputByLabel("语音模型").value).toBe("FunAudioLLM/CosyVoice2-0.5B");

    const voice = document.querySelector<HTMLSelectElement>("[data-tts-voice]")!;
    expect([...voice.options].map((option) => option.value)).toEqual([
      "anna",
      "alex",
      "benjamin",
      "charles",
      "david",
      "diana",
    ]);
    expect(voice.value).toBe("benjamin");
    expect(document.body.textContent).not.toContain("sk-tts-secret");
  });

  it("prefills the SiliconFlow defaults when no source is stored", async () => {
    await createOptionsPage(root(), dependencies());

    expect(inputByLabel("语音服务地址").value).toBe("https://api.siliconflow.cn/v1");
    expect(inputByLabel("语音模型").value).toBe("FunAudioLLM/CosyVoice2-0.5B");
    expect(inputByLabel("语音密钥").placeholder).toContain("必填");
    expect(document.querySelector<HTMLInputElement>("[data-tts-enabled]")!.checked).toBe(false);
    expect(document.querySelector<HTMLSelectElement>("[data-tts-voice]")!.value).toBe("anna");
  });

  it("saves an enabled source after requesting its origin permission, keeping the stored key", async () => {
    const subject = dependencies({
      getTtsSource: vi.fn(() => Promise.resolve({ ...storedTtsSource })),
    });
    await createOptionsPage(root(), subject);

    const toggle = document.querySelector<HTMLInputElement>("[data-tts-enabled]")!;
    toggle.checked = true;
    // 尾斜杠与多余空白:保存前归一化,权限申请只覆盖规范化 origin。
    inputByLabel("语音服务地址").value = " https://api.siliconflow.cn/v1/ ";
    document.querySelector<HTMLButtonElement>("[data-action='save-tts']")!.click();

    await vi.waitFor(() => expect(subject.saveTtsSource).toHaveBeenCalledOnce());
    expect(subject.requestPermission).toHaveBeenCalledTimes(1);
    expect(subject.requestPermission).toHaveBeenCalledWith("https://api.siliconflow.cn/*");
    expect(subject.saveTtsSource).toHaveBeenCalledWith({
      enabled: true,
      baseUrl: "https://api.siliconflow.cn/v1",
      apiKey: "sk-tts-secret",
      model: "FunAudioLLM/CosyVoice2-0.5B",
      voice: "benjamin",
    });
    expect(document.querySelector<HTMLElement>("[data-tts-result]")?.textContent ?? "").toContain(
      "语音源配置已保存",
    );
    expect(document.body.textContent).not.toContain("sk-tts-secret");
  });

  it("saves a disabled source without requesting any host permission", async () => {
    const subject = dependencies();
    await createOptionsPage(root(), subject);

    document.querySelector<HTMLButtonElement>("[data-action='save-tts']")!.click();

    await vi.waitFor(() => expect(subject.saveTtsSource).toHaveBeenCalledOnce());
    expect(subject.requestPermission).not.toHaveBeenCalled();
    expect(subject.saveTtsSource).toHaveBeenCalledWith(expect.objectContaining({ enabled: false }));
  });

  it("测试语音:逐环显示配置/权限/合成结果,问题落在屏幕上而不是 console", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn(() =>
        Promise.resolve(
          new Response(new Uint8Array([1, 2, 3]), {
            status: 200,
            headers: { "content-type": "audio/mpeg" },
          }),
        ),
      ),
    );
    try {
      const subject = dependencies({
        getTtsSource: vi.fn(() =>
          Promise.resolve({
            enabled: true,
            baseUrl: "https://api.siliconflow.cn/v1",
            apiKey: "sk-tts-secret",
            model: "FunAudioLLM/CosyVoice2-0.5B",
            voice: "anna",
          }),
        ),
        requestPermission: vi.fn(() => Promise.resolve(true)),
      });
      await createOptionsPage(root(), subject);

      document.querySelector<HTMLButtonElement>("[data-action='test-tts']")!.click();

      await vi.waitFor(() => {
        const text = document.querySelector("[data-tts-result]")?.textContent ?? "";
        expect(text).toContain("配置已保存");
        expect(text).toContain("权限已授予");
        expect(text).toContain("合成成功");
      });
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it("测试语音:配置缺失时明示「未配置或未启用」,不发合成请求", async () => {
    const fetchCalls = vi.fn();
    vi.stubGlobal("fetch", fetchCalls);
    try {
      const subject = dependencies({
        getTtsSource: vi.fn(() => Promise.resolve(undefined)),
      });
      await createOptionsPage(root(), subject);
      document.querySelector<HTMLButtonElement>("[data-action='test-tts']")!.click();
      await vi.waitFor(() => {
        expect(document.querySelector("[data-tts-result]")?.textContent).toContain(
          "未配置或未启用",
        );
      });
      expect(fetchCalls).not.toHaveBeenCalled();
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it("测试语音:HTTP 401 明示 Key/余额问题", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn(() => Promise.resolve(new Response("unauthorized", { status: 401 }))),
    );
    try {
      const subject = dependencies({
        getTtsSource: vi.fn(() =>
          Promise.resolve({
            enabled: true,
            baseUrl: "https://api.siliconflow.cn/v1",
            apiKey: "sk-bad",
            model: "FunAudioLLM/CosyVoice2-0.5B",
            voice: "anna",
          }),
        ),
        requestPermission: vi.fn(() => Promise.resolve(true)),
      });
      await createOptionsPage(root(), subject);
      document.querySelector<HTMLButtonElement>("[data-action='test-tts']")!.click();
      await vi.waitFor(() => {
        expect(document.querySelector("[data-tts-result]")?.textContent).toContain("401");
      });
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it("保存语音源:权限申请先于任何异步读(用户手势栈内发起)", async () => {
    const order: string[] = [];
    const subject = dependencies({
      getTtsSource: vi.fn(() => {
        order.push("getTtsSource");
        return Promise.resolve(undefined);
      }),
      requestPermission: vi.fn(() => {
        order.push("requestPermission");
        return Promise.resolve(true);
      }),
    });
    await createOptionsPage(root(), subject);
    inputByLabel("语音服务地址").value = "https://api.siliconflow.cn/v1";
    const toggle = document.querySelector<HTMLInputElement>("[data-tts-enabled]")!;
    toggle.checked = true;
    order.length = 0; // 页面加载时的表单回填也读一次配置,清掉只看保存路径
    document.querySelector<HTMLButtonElement>("[data-action='save-tts']")!.click();

    await vi.waitFor(() => expect(subject.saveTtsSource).toHaveBeenCalledOnce());
    expect(order).toEqual(["requestPermission", "getTtsSource"]);
  });

  it("blocks saving an enabled source when the origin permission is denied", async () => {
    const subject = dependencies({
      requestPermission: vi.fn(() => Promise.resolve(false)),
    });
    await createOptionsPage(root(), subject);

    const toggle = document.querySelector<HTMLInputElement>("[data-tts-enabled]")!;
    toggle.checked = true;
    document.querySelector<HTMLButtonElement>("[data-action='save-tts']")!.click();

    await vi.waitFor(() =>
      expect(document.querySelector("[data-tts-result]")?.textContent).toContain(
        "未获得语音源地址访问权限",
      ),
    );
    expect(subject.saveTtsSource).not.toHaveBeenCalled();
  });
});

/**
 * 不探测的话，第一次真实解析要拿用户等待的那次请求去试错:DeepSeek 拒绝
 * json_schema 返回 400，扩展再降级重发，白费约 0.28 秒。保存时就探明能力，
 * 这笔学费就不落在用户身上。
 */
describe("保存后自动探测端点能力", () => {
  it("保存成功后自动跑一次连接测试", async () => {
    const saveProfile = vi.fn(() => Promise.resolve());
    const testProfile = vi.fn(() =>
      Promise.resolve({
        success: true as const,
        latencyMs: 12,
        jsonSchemaSupport: "unsupported" as const,
      }),
    );
    await createOptionsPage(root(), dependencies({ saveProfile, testProfile }));

    fillRequiredProfile();
    document.querySelector<HTMLFormElement>("form")!.requestSubmit();

    await vi.waitFor(() => expect(saveProfile).toHaveBeenCalled());
    await vi.waitFor(() => expect(testProfile).toHaveBeenCalled());
  });

  it("探测失败不影响保存成功的提示", async () => {
    const saveProfile = vi.fn(() => Promise.resolve());
    const testProfile = vi.fn(() => Promise.reject(new Error("endpoint down")));
    await createOptionsPage(root(), dependencies({ saveProfile, testProfile }));

    fillRequiredProfile();
    document.querySelector<HTMLFormElement>("form")!.requestSubmit();

    await vi.waitFor(() =>
      expect(document.querySelector("[data-connection-result]")?.textContent).toContain("已保存"),
    );
  });
});
