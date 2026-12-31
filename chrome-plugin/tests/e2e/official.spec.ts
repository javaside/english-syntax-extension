import { test as base, expect } from "./fixtures";
import { fakeOfficialServer } from "../support/fake-official-server";
import { createHash, randomUUID } from "node:crypto";
import { execFileSync } from "node:child_process";
import {
  readFileSync,
  writeFileSync,
  mkdtempSync,
  rmSync,
  cpSync,
  renameSync,
  existsSync,
} from "node:fs";
import { resolve } from "node:path";
const origin = "https://official.invalid";
const test = base.extend<object, { patchedExtensionDir: string }>({
  patchedExtensionDir: [
    // eslint-disable-next-line no-empty-pattern
    async ({}, use) => {
      const dir = mkdtempSync(resolve("test-results", "official-"));
      try {
        const id = createHash("sha256")
          .update(dir)
          .digest("hex")
          .slice(0, 32)
          .replace(/./g, (c) => String.fromCharCode(97 + parseInt(c, 16)));
        const env = {
          ...process.env,
          SYNTAX_OFFLINE_E2E: "1",
          VITE_OFFICIAL_ID: id,
          VITE_OFFICIAL_ORIGIN: origin,
        };
        // The extension plugin builds nested entries in dist even with --outDir.
        const backup = dir + "-dist";
        if (existsSync("dist")) renameSync("dist", backup);
        try {
          execFileSync("npm", ["run", "build"], { env, stdio: "inherit" });
          cpSync("dist", dir, { recursive: true });
        } finally {
          rmSync("dist", { recursive: true, force: true });
          if (existsSync(backup)) renameSync(backup, "dist");
        }
        const file = dir + "/manifest.json";
        const manifest = JSON.parse(readFileSync(file, "utf8")) as { host_permissions: string[] };
        manifest.host_permissions = [origin + "/*", "http://127.0.0.1/*"];
        writeFileSync(file, JSON.stringify(manifest));
        await use(dir);
      } finally {
        rmSync(dir, { force: true, recursive: true });
      }
    },
    { scope: "worker" },
  ],
});
test("official SSE, switchDuringStream, buffered second account and no custom fallback", async ({
  harness: h,
}) => {
  const fake = await fakeOfficialServer();
  try {
    await h.seedProfiles(
      [
        {
          id: "x",
          apiKey: "custom-key",
          model: "custom-model",
          name: "custom",
          baseUrl: h.fakeModel.baseUrl,
        },
      ],
      "x",
    );
    await h.serviceWorker.evaluate(
      ({ origin, local }) => {
        const http = globalThis.fetch;
        globalThis.fetch = (url, init) =>
          http(
            (typeof url === "string" ? url : url instanceof URL ? url.href : url.url).replace(
              origin,
              local,
            ),
            init,
          );
      },
      { origin, local: fake.origin },
    );
    const grant = async (stream: boolean) =>
      h.serviceWorker.evaluate(
        async ({ accountId, origin, stream }) =>
          chrome.storage.local.set({
            "officialGrant.v1": { origin, refresh: "seed", accountId },
            "serviceMode.v1": "official",
            "streamRendering.v1": stream,
            "prefetchDetail.v1": true,
          }),
        { origin, accountId: randomUUID(), stream },
      );
    await grant(true);
    const options = await h.context.newPage();
    await options.goto(h.optionsUrl);
    await expect(options.getByText(/个人积分不足.*今日剩余 0 积分.*重置/)).toBeVisible();
    await expect(options.locator("form:visible")).toHaveCount(0);
    Object.assign(fake.quota, { remaining: 78, serviceStatus: "AVAILABLE" });
    await options.locator("#official-status").click();
    await expect(options.getByText(/今日剩余 78/)).toBeVisible();
    const exported = async (source = options) => {
      const [file] = await Promise.all([
        source.waitForEvent("download"),
        source.locator("[data-action=export-cache]").click(),
      ]);
      const raw = readFileSync(await file.path(), "utf8");
      expect(raw).not.toMatch(/access1|refresh1|custom-key/);
      return JSON.parse(raw) as { core: unknown[]; officialAccount: string };
    };
    const page = await h.context.newPage();
    await page.goto(h.pagesOrigin + "/error-single.html");
    const tabId = await h.tabIdFor(page.url());
    const start = async () => {
      const { status } = (await h.dispatchFromUi({
        version: 1,
        requestId: "read",
        type: "OFFICIAL_ACCOUNT",
        action: "status",
      })) as { status: { generation: string } };
      expect(
        await h.dispatchFromUi({
          requestId: "r",
          version: 1,
          type: "START_SESSION",
          generation: status.generation,
          tabId,
          documentId: randomUUID(),
        }),
      ).toMatchObject({ type: "SESSION_STATUS" });
      await expect(page.locator("[data-syntax-chat-ask]")).toBeVisible();
    };
    await start();
    // An actual content sender, not an options-page URL, cannot submit account commands or model overrides.
    const forged = await h.serviceWorker.evaluate(async (tabId) => {
      const [injection] = await chrome.scripting.executeScript({
        target: { tabId },
        args: [tabId],
        func: async (tabId: number) => {
          const base = { version: 1, requestId: "bad" };
          return Promise.all(
            [
              { ...base, type: "OFFICIAL_ACCOUNT", action: "logout" },
              {
                ...base,
                type: "ANALYZE_CORE",
                documentId: "evil",
                tabId,
                sentences: [],
                prompt: "override",
              },
            ].map((message) => chrome.runtime.sendMessage<unknown, unknown>(message)),
          );
        },
      });
      return injection?.result;
    }, tabId);
    expect(forged).toMatchObject([{ type: "ERROR" }, { type: "ERROR" }]);
    expect(JSON.stringify(forged)).not.toMatch(/access1|refresh1/);
    const first = await exported();
    expect(first.core).toHaveLength(1);
    await page.reload();
    await start();
    expect(fake.requests.filter((r) => r.path.endsWith("/core"))).toHaveLength(1);
    expect(
      await h.dispatchFromUi({
        version: 1,
        type: "OFFICIAL_ACCOUNT",
        action: "logout",
        requestId: "evil",
      }),
    ).toMatchObject({ type: "ERROR" });
    await page.locator("[data-syntax-chat-ask]").click();
    const panel = page.locator("[data-syntax-chat-panel]");
    await panel.locator("textarea").fill("hold");
    await panel.locator("textarea").press("Enter");
    await expect(panel.locator(".assistant")).toContainText("官方回答");
    const other = await h.context.newPage();
    await other.goto(h.optionsUrl);
    await expect(other.getByText(/今日剩余 78/)).toBeVisible();
    for (const p of [options, other]) await p.getByText("账号与退出").click();
    await other.locator("#official-clear").check();
    await options.locator("#official-logout").click();
    await expect(other.getByText(/未登录 · 授权后自动使用官方服务/)).toBeVisible();
    await expect(other.locator("#official-clear")).not.toBeChecked();
    await expect(panel).toHaveCount(0);
    await expect(options.getByText(/未登录 · 授权后自动使用官方服务/)).toBeVisible();
    await h.serviceWorker.evaluate(async () => {
      await chrome.storage.local.set({ "streamRendering.v1": false });
      Object.defineProperty(chrome.identity, "launchWebAuthFlow", {
        value: ({ url }: { url: string }) => {
          const params = new URL(url).searchParams;
          return Promise.resolve(
            `${params.get("redirect_uri")}?code=fake&state=${params.get("state")}`,
          );
        },
      });
    });
    await options.locator("#official-login").click();
    await expect(options.getByText(/今日剩余 78/)).toBeVisible();
    const second = await exported();
    expect(second.officialAccount).not.toBe(first.officialAccount);
    await expect(other.getByText(/今日剩余 78/)).toBeVisible();
    expect((await exported(other)).officialAccount).toBe(second.officialAccount);
    await expect(other.locator("body")).not.toContainText(second.officialAccount);
    expect(second.core).toEqual([]);
    await start();
    expect(
      fake.requests.filter((r) => r.path.includes("/ai/")).map((r) => [r.path, r.stream, r.auth]),
    ).toEqual([
      ["/api/v1/ai/core", true, "Bearer access1"],
      ["/api/v1/ai/chat", true, "Bearer access1"],
      ["/api/v1/ai/core", false, "Bearer access2"],
    ]);
    expect(JSON.stringify(fake.requests)).not.toContain("custom-key");
    expect(h.fakeModel.recordedOfKind("core")).toHaveLength(0);
    await options.locator("#official-custom").click();
    await expect(options.getByText(/当前使用自配模型/)).toBeVisible();
    await expect(options.locator("form")).toBeVisible();
    const before = fake.requests.length;
    await start();
    expect(h.fakeModel.recordedOfKind("core")).toHaveLength(1);
    expect(fake.requests.length - before).toBe(0);
  } finally {
    fake.close();
  }
});
