import "fake-indexeddb/auto";
import { AnalysisCache } from "./analysis-cache";
import { expect, it, vi } from "vitest";
import { OfficialAuth } from "./official-auth";
import { OfficialClient } from "./official-client";
import { ConfigRepository } from "./config-repository";
import { registerServiceWorker, type ServiceWorkerDependencies } from "./service-worker";
import { isRequestMessage } from "../shared/protocol";
import { MESSAGE_VERSION } from "../shared/versions";

it("rotates a valid legacy grant despite the obsolete supplier marker", async () => {
  const f = fake();
  await f.auth.login();
  Object.assign(f.data["officialGrant.v1"] as object, { supplierChanged: true });
  const auth = f.restart();
  expect(await auth.status()).toMatchObject({ state: "signedIn", remaining: 9 });
  expect(await auth.access()).toBe("access1");
  expect(f.data["officialGrant.v1"]).not.toHaveProperty("supplierChanged");
  expect(f.launch).toHaveBeenCalledTimes(1);
});

it.each(["SUPPLIER_CHANGED", "CONSENT_REQUIRED"])(
  "blocks learning until quota clears %s without login",
  async (limitReason) => {
    const f = fake();
    const owner = await f.auth.login();
    f.http.mockResolvedValueOnce(
      Response.json({
        serviceStatus: "PAUSED",
        limitReason,
        remaining: 9,
        resetAt: new Date().toISOString(),
      }),
    );
    expect(await f.auth.status()).toMatchObject({
      state: "signedIn",
      limitReason,
      accountId: owner,
    });
    expect(f.data["officialGrant.v1"]).not.toHaveProperty("supplierChanged");
    const send = vi.fn(() =>
      Promise.resolve(Response.json({ requestId: crypto.randomUUID(), text: "ok" })),
    );
    const client = new OfficialClient(origin, f.auth, send);
    const run = () =>
      client.execute(
        { task: "core", payload: { sentences: [] } },
        new AbortController().signal,
        vi.fn(),
      );
    await expect(run()).rejects.toThrow(/账号页.*确认数据处理/);
    expect(send).not.toHaveBeenCalled();
    await f.auth.status();
    await expect(run()).resolves.toMatchObject({ text: "ok" });
    expect(f.launch).toHaveBeenCalledTimes(1);
    expect(f.count()).toBe(0);
  },
);

it.each([0, -7])(
  "keeps the account and blocks dispatch at %i until UTC reset",
  async (remaining) => {
    vi.useFakeTimers({ toFake: ["Date"] });
    try {
      vi.setSystemTime(new Date("2030-01-01T23:59:55Z"));
      const f = fake();
      const owner = await f.auth.login();
      const resetAt = "2030-01-02T00:00:00Z";
      f.http.mockResolvedValueOnce(Response.json({ remaining, resetAt }));
      expect(await f.auth.status()).toMatchObject({ state: "signedIn", remaining });
      expect(await f.auth.accountId()).toBe(owner);
      const send = vi.fn(() =>
        Promise.resolve(Response.json({ requestId: crypto.randomUUID(), text: "ok" })),
      );
      const client = new OfficialClient(origin, f.auth, send);
      const run = () =>
        client.execute(
          { task: "core", payload: { sentences: [] } },
          new AbortController().signal,
          vi.fn(),
        );
      for (let i = 0; i < 2; i++)
        await expect(run()).rejects.toMatchObject({ code: "RATE_LIMITED", retryable: false });
      expect(send).not.toHaveBeenCalled();
      expect(f.http).toHaveBeenCalledTimes(3);
      vi.setSystemTime(new Date(resetAt));
      await expect(run()).resolves.toMatchObject({ text: "ok" });
      expect(f.http).toHaveBeenCalledTimes(4);
      expect(f.launch).toHaveBeenCalledTimes(1);
    } finally {
      vi.useRealTimers();
    }
  },
);

it.each([1, -2])(
  "rechecks ambiguous chat quota denial before core (remaining %i)",
  async (remaining) => {
    const f = fake();
    await f.auth.login();
    const resetAt = new Date(Date.now() + 60000).toISOString();
    f.http
      .mockResolvedValueOnce(Response.json({ remaining: 1, resetAt }))
      .mockResolvedValueOnce(Response.json({ remaining, resetAt }));
    const send = vi.fn((url: string) =>
      Promise.resolve(
        url.endsWith("/chat")
          ? Response.json({ code: "QUOTA_EXHAUSTED", dispatched: false }, { status: 429 })
          : Response.json({ requestId: crypto.randomUUID(), text: "ok" }),
      ),
    );
    const client = new OfficialClient(origin, f.auth, send);
    const sentence = { sentenceId: "s", text: "Go", tokens: [] };
    const signal = new AbortController().signal;
    await expect(
      client.execute(
        {
          task: "chat",
          payload: {
            sentence,
            core: { schemaVersion: 3, sentenceId: "s", modelProfileId: "official", components: [] },
            history: [],
            question: "Why?",
          },
        },
        signal,
        vi.fn(),
      ),
    ).rejects.toMatchObject({ code: "RATE_LIMITED" });
    expect(send).toHaveBeenCalledTimes(1);
    const run = () =>
      client.execute({ task: "core", payload: { sentences: [sentence] } }, signal, vi.fn());
    if (remaining > 0) await expect(run()).resolves.toMatchObject({ text: "ok" });
    else for (let i = 0; i < 2; i++) await expect(run()).rejects.toThrow(/个人积分/);
    expect(send).toHaveBeenCalledTimes(remaining > 0 ? 2 : 1);
    expect(f.http).toHaveBeenCalledTimes(4);
  },
);

it("checks quota before cold dispatch and stops later jobs after a consent 403", async () => {
  const f = fake();
  await f.auth.login();
  const auth = f.restart();
  const send = vi.fn(() =>
    Promise.resolve(Response.json({ code: "CONSENT_REQUIRED" }, { status: 403 })),
  );
  const client = new OfficialClient(origin, auth, send);
  for (let i = 0; i < 2; i++)
    await expect(
      client.execute(
        { task: "core", payload: { sentences: [] } },
        new AbortController().signal,
        vi.fn(),
      ),
    ).rejects.toThrow(/确认数据处理/);
  expect(f.http.mock.calls.at(-1)?.[0]).toBe(origin + "/api/v1/quota");
  expect(send).toHaveBeenCalledTimes(1);
});

it("offline quota refresh preserves only the cache locator until explicit logout", async () => {
  const f = fake();
  const a = await f.auth.login();
  const cache = await AnalysisCache.open({ accountId: a });
  await cache.putCore("offline", "official", "cached");
  f.http.mockRejectedValueOnce(Error("offline"));
  for (let i = 0; i < 2; i++)
    expect(await f.restart().status()).toMatchObject({ accountId: a, state: "refreshUnknown" });
  expect(JSON.stringify(f.data)).not.toContain("refresh0");
  const restarted = f.restart();
  const partition = await restarted.accountId();
  expect(partition).toBe(a);
  expect(await (await AnalysisCache.open({ accountId: partition })).getCore("offline")).toBe(
    "cached",
  );
  await expect(restarted.access()).rejects.toThrow();
  const clear = vi.fn();
  await expect(restarted.logout(clear)).rejects.toThrow();
  expect(clear).toHaveBeenCalledWith(a);
  expect(await f.restart().accountId()).toBeUndefined();
  expect(f.http).toHaveBeenCalledTimes(3);
});
const id = "a".repeat(32),
  origin = "https://fake.invalid",
  callback = `https://${id}.chromiumapp.org/oauth/callback`,
  accountId = crypto.randomUUID();
it("logout cannot be superseded by a mode change before local erase", async () => {
  const f = fake();
  await f.auth.login();
  await Promise.allSettled([f.auth.logout(), f.auth.select("custom")]);
  expect((await f.restart().status()).state).toBe("signedOut");
});
it("does not rotate the previous account while authorizing its replacement", async () => {
  const f = fake();
  await f.auth.login();
  const auth = f.restart();
  let finish!: (value: string) => void;
  f.launch.mockImplementationOnce(
    () =>
      new Promise((resolve) => {
        finish = resolve;
      }),
  );
  const login = auth.login();
  await vi.waitFor(() => expect(f.launch).toHaveBeenCalledTimes(2));
  await expect(auth.access()).rejects.toThrow();
  expect(f.count()).toBe(0);
  finish(callback + "?error=cancelled");
  await expect(login).rejects.toThrow();
});
function fake() {
  const data: Record<string, unknown> = {};
  const repo = new ConfigRepository({
    get: () => Promise.resolve(data),
    set: (patch) => {
      Object.assign(data, patch);
      return Promise.resolve();
    },
  });
  const launch = vi.fn((url: string) =>
    Promise.resolve(callback + "?code=once&state=" + new URL(url).searchParams.get("state")),
  );
  const allowed = vi.fn((pattern: string) => Promise.resolve(pattern === origin + "/*"));
  let active: string = accountId;
  const switchTo = (id: string) => {
    active = id;
  };
  let refreshCalls = 0;
  const http = vi.fn(async (url: string, init: RequestInit) => {
    expect(init).toMatchObject({ redirect: "error", credentials: "omit" });
    if (url === origin + "/oauth2/token") {
      if (!(init.body instanceof URLSearchParams)) throw Error("expected form");
      const form = init.body;
      expect(form.get("client_id")).toBe("chrome");
      if (form.get("grant_type") === "refresh_token") {
        expect(form.get("refresh_token")).toBe("refresh0");
        refreshCalls++;
      } else {
        expect(form.get("redirect_uri")).toBe(callback);
        const verifier = form.get("code_verifier");
        expect(verifier).toHaveLength(43);
        const digest = await crypto.subtle.digest(
          "SHA-256",
          new TextEncoder().encode(verifier ?? ""),
        );
        expect(new URL(launch.mock.calls.at(-1)![0]).searchParams.get("code_challenge")).toBe(
          Buffer.from(digest).toString("base64url"),
        );
        expect(new URL(launch.mock.calls[0]![0]).searchParams.get("code_challenge_method")).toBe(
          "S256",
        );
      }
      return Response.json({
        access_token: "access" + refreshCalls,
        refresh_token: "refresh" + refreshCalls,
        expires_in: 600,
        token_type: "Bearer",
      });
    }
    if (url === origin + "/api/v1/me")
      return Response.json({ accountId: active, deviceId: crypto.randomUUID() });
    if (url === origin + "/api/v1/quota")
      return Response.json({ remaining: 9, resetAt: new Date().toISOString(), secret: "hidden" });
    if (url === origin + "/oauth2/revoke") return new Response(null, { status: 200 });
    throw Error("unexpected request");
  });
  const restart = () => new OfficialAuth(repo, { origin, id }, { launch, allowed, http });
  return {
    switchTo,
    repo,
    restart,
    auth: restart(),
    launch,
    allowed,
    http,
    data,
    count: () => refreshCalls,
  };
}
it("prefetch consent follows A, never B, signed-out or legacy global settings", async () => {
  const f = fake();
  await f.repo.setPrefetchDetail(true);
  await f.auth.login();
  await f.repo.setPrefetchDetail(true);
  f.switchTo(crypto.randomUUID());
  await f.auth.login();
  expect(await f.repo.getPrefetchDetail()).toBe(false);
  f.data["officialPrefetch.v1"] = true;
  expect(await f.repo.getPrefetchDetail()).toBe(false);
  await f.auth.logout();
  expect(await f.repo.getPrefetchDetail()).toBe(false);
  f.switchTo(accountId);
  await f.auth.login();
  expect(await f.repo.getPrefetchDetail()).toBe(true);
  await f.repo.setPrefetchDetail(false);
  await f.auth.select("custom");
  expect(await f.repo.getPrefetchDetail()).toBe(true);
});
it("staleCallbackAndSingleFlight", async () => {
  const f = fake();
  expect(await f.auth.login()).toBe(accountId);
  expect(JSON.stringify(f.data)).not.toContain("access0");
  const auth = f.restart();
  expect(await Promise.all([auth.access(), auth.access()])).toEqual(["access1", "access1"]);
  const refreshCalls = f.count();
  expect(refreshCalls).toBe(1);
  await auth.logout();
  let finish!: (value: string) => void;
  f.launch.mockImplementationOnce(
    () =>
      new Promise((resolve) => {
        finish = resolve;
      }),
  );
  const pending = auth.login();
  await vi.waitFor(() => expect(f.launch).toHaveBeenCalledTimes(2));
  await auth.logout();
  finish(
    callback + "?code=late&state=" + new URL(f.launch.mock.calls[1]![0]).searchParams.get("state"),
  );
  await expect(pending).rejects.toThrow();
  const stateAfterLateCallback = (await f.restart().status()).state;
  expect(stateAfterLateCallback).toBe("signedOut");
  await expect(auth.access()).rejects.toThrow();
});
it("rejects denied origin, bad state and callback injection after restart", async () => {
  const f = fake();
  f.allowed.mockResolvedValueOnce(false);
  await expect(f.auth.login()).rejects.toThrow();
  expect(f.launch).not.toHaveBeenCalled();
  f.launch.mockResolvedValueOnce(callback + "?code=x&state=wrong");
  await expect(f.auth.login()).rejects.toThrow();
  expect(f.http).not.toHaveBeenCalled();
  await expect(f.restart().access()).rejects.toThrow();
  expect(
    isRequestMessage({
      version: MESSAGE_VERSION,
      requestId: "r",
      type: "OFFICIAL_ACCOUNT",
      action: "login",
      code: "x",
    }),
  ).toBe(false);
});
it("does not replay a lost rotation; offline logout erases local credentials first", async () => {
  const f = fake();
  await f.auth.login();
  f.http.mockRejectedValueOnce(Error("refresh0"));
  await expect(f.restart().access()).rejects.toThrow();
  await expect(f.restart().access()).rejects.toThrow();
  expect(f.http).toHaveBeenCalledTimes(3);
  await f.auth.login();
  f.http.mockRejectedValueOnce(Error("offline"));
  await expect(f.auth.logout()).rejects.toThrow();
  expect(JSON.stringify(f.data)).not.toContain("refresh0");
});
it("waits for the switch barrier after verifying identity but before saving credentials", async () => {
  const f = fake();
  const barrier = () => Promise.reject(Error("switch blocked"));
  await expect(f.auth.login(barrier)).rejects.toThrow("switch blocked");
  expect(f.http).toHaveBeenCalledTimes(2);
  expect(await f.auth.accountId()).toBeUndefined();
  expect(await f.auth.mode()).toBe("custom");
});
const optionsUrl = `chrome-extension://${id}/src/options/options.html`;
it("stale options cannot logoutClear B; current logoutClear erases only B", async () => {
  const f = fake();
  await f.auth.login();
  const send = accountSender(f.auth, "login");
  const old = (await send(optionsUrl, "status")).status.generation;
  const b = crypto.randomUUID();
  f.switchTo(b);
  const current = (await send(optionsUrl, "login", old)).status.generation;
  expect(await f.auth.accountId()).toBe(b);
  const aCache = await AnalysisCache.open({ accountId });
  const bCache = await AnalysisCache.open({ accountId: b });
  await aCache.putCore("key", "official", "A");
  await bCache.putCore("key", "official", "B");
  for (const epoch of [old, undefined])
    expect(await send(optionsUrl, "logoutClear", epoch)).toMatchObject({ type: "ERROR" });
  expect(await f.auth.accountId()).toBe(b);
  expect(await bCache.getCore("key")).toBe("B");
  expect(await send(optionsUrl, "logoutClear", current)).toMatchObject({
    status: { state: "signedOut" },
  });
  expect(await bCache.getCore("key")).toBeUndefined();
  expect(await aCache.getCore("key")).toBe("A");
});
it("failed local logout never refreshes the surviving grant", async () => {
  const f = fake();
  await f.auth.login();
  vi.spyOn(f.repo, "writeGrant").mockRejectedValueOnce(Error("storage"));
  const status = vi.spyOn(f.auth, "status");
  const send = accountSender(f.auth, "logout");
  const result = await send(
    optionsUrl,
    undefined,
    (await send(optionsUrl, "partition")).status.generation,
  );
  expect(status).not.toHaveBeenCalled();
  expect(f.count()).toBe(0);
  expect(result).toMatchObject({ type: "ERROR", error: { code: "AUTH_FAILED" } });
  await expect(f.auth.access()).rejects.toThrow();
  expect(f.count()).toBe(0);
  await f.auth.logout();
  expect((await f.restart().status()).state).toBe("signedOut");
});
it("popup can only read a redacted status and login once; SW leaves tabs alone", async () => {
  const f = fake(),
    open = vi.fn(async () => {}),
    send = accountSender(f.auth, "login", open);
  const popup = `chrome-extension://${id}/src/popup/popup.html`;
  const old = (await send(popup, "status")).status.generation;
  for (const url of [popup + "#x", origin, popup + "?x"])
    expect(await send(url, "login", old)).toMatchObject({ type: "ERROR" });
  for (const action of ["partition", "logout", "logoutClear", "custom", "official"])
    expect(await send(popup, action, action === "partition" ? undefined : old)).toMatchObject({
      type: "ERROR",
    });
  const result = await send(popup, "login", old);
  expect(result).toMatchObject({ status: { mode: "official", remaining: 9 } });
  expect(JSON.stringify(result)).not.toContain(accountId);
  expect(open).not.toHaveBeenCalled();
  expect(await send(popup, "login", old)).toMatchObject({ type: "ERROR" });
  expect(f.launch).toHaveBeenCalledOnce();
});
it.each(["NOT_CONFIGURED", "PAUSED", "EXHAUSTED", "AVAILABLE"])(
  "reads %s despite positive remaining",
  async (serviceStatus) => {
    const f = fake();
    await f.auth.login();
    f.http.mockResolvedValueOnce(
      Response.json({ serviceStatus, remaining: 8, resetAt: new Date().toISOString() }),
    );
    expect(await f.auth.status()).toMatchObject({ serviceStatus, state: "signedIn" });
  },
);
it.each(["SCOPE", "SUPPLIER_CHANGED"])("preserves paused %s", async (limitReason) => {
  const f = fake();
  await f.auth.login();
  f.http.mockResolvedValueOnce(
    Response.json({
      serviceStatus: "PAUSED",
      limitReason,
      remaining: 8,
      resetAt: new Date().toISOString(),
    }),
  );
  expect(await f.auth.status()).toMatchObject({ state: "signedIn", limitReason });
});
it("keeps the site budget reason without treating it as a login error", async () => {
  const f = fake();
  await f.auth.login();
  f.http.mockResolvedValueOnce(
    Response.json({
      serviceStatus: "EXHAUSTED",
      limitReason: "SITE",
      remaining: 8,
      resetAt: new Date(Date.now() + 60000).toISOString(),
    }),
  );
  expect(await f.auth.status()).toMatchObject({ state: "signedIn", limitReason: "SITE" });
  await expect(f.auth.access(undefined, "learning")).rejects.toThrow(/平台共享额度不足/);
  await f.auth.status();
  await expect(f.auth.access(undefined, "learning")).resolves.toBe("access0");
});
it("distinguishes unavailable quota from revoked authorization", async () => {
  const f = fake();
  await f.auth.login();
  f.http.mockRejectedValueOnce(Error());
  expect(await f.auth.status()).toMatchObject({ state: "offline", accountId });
  f.http
    .mockResolvedValueOnce(new Response(null, { status: 401 }))
    .mockResolvedValueOnce(Response.json({ error: "invalid_grant" }, { status: 400 }));
  expect(await f.auth.status()).toMatchObject({ state: "expired", accountId });
  expect(await f.restart().status()).toMatchObject({ state: "expired", accountId });
});
function accountSender(
  auth: OfficialAuth,
  action: "login" | "logout",
  openOptionsPage = vi.fn(async () => {}),
) {
  let listener!: Parameters<typeof chrome.runtime.onMessage.addListener>[0];
  registerServiceWorker(
    { officialAuth: auth } as ServiceWorkerDependencies,
    {
      runtime: {
        id,
        openOptionsPage,
        onMessage: {
          addListener: (fn: typeof listener) => {
            listener = fn;
          },
        },
      },
    } as unknown as typeof chrome,
  );
  return (url: string, command: string = action, generation?: string) =>
    new Promise<{ status: { generation: string } }>((resolve) =>
      listener(
        {
          version: MESSAGE_VERSION,
          type: "OFFICIAL_ACCOUNT",
          requestId: "r",
          action: command,
          ...(generation ? { generation } : {}),
        },
        { id, url, frameId: 0, tab: { id: 1 } as chrome.tabs.Tab },
        resolve,
      ),
    );
}
it("only the options tab gets a safe account summary", async () => {
  const send = accountSender(fake().auth, "login");
  const generation = (await send(optionsUrl, "partition")).status.generation;
  const page = await send(origin, "login", generation);
  expect(page).toMatchObject({ type: "ERROR", error: { code: "UNSUPPORTED_PAGE" } });
  const contentReceivedSecrets = /access0|refresh0/.test(JSON.stringify(page));
  expect(contentReceivedSecrets).toBe(false);
  const result = await send(
    optionsUrl,
    undefined,
    (await send(optionsUrl, "partition")).status.generation,
  );
  expect(result).toMatchObject({
    type: "OFFICIAL_STATUS",
    status: { accountId, remaining: 9, mode: "official" },
  });
  expect(JSON.stringify(result)).not.toMatch(/access0|refresh0|hidden/);
});
