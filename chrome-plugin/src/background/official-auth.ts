import type { ConfigRepository } from "./config-repository";
import type { OfficialStatus } from "../shared/protocol";
import { quotaLimit, requiresConsent } from "../shared/learning-status";

export class QuotaExhausted extends Error {}

export class ConsentRequired extends Error {}

interface BrowserPort {
  launch(url: string): Promise<string | undefined>;
  allowed(pattern: string): Promise<boolean>;
  http(url: string, init: RequestInit): Promise<Response>;
}
const browser: BrowserPort = {
  launch: (url) => chrome.identity.launchWebAuthFlow({ url, interactive: true }),
  allowed: (pattern) => chrome.permissions.contains({ origins: [pattern] }),
  http: (url, init) => fetch(url, init),
};
function encode(bytes: Uint8Array) {
  return btoa(String.fromCharCode(...bytes))
    .replaceAll("+", "-")
    .replaceAll("/", "_")
    .replace(/=+$/, "");
}
function random() {
  return encode(crypto.getRandomValues(new Uint8Array(32)));
}
function check(ok: unknown): asserts ok {
  if (!ok) throw new Error("Authorization unavailable");
}
function uuid(value: unknown): value is string {
  return typeof value === "string" && /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i.test(value);
}
function token(value: unknown): value is string {
  return typeof value === "string" && /^[a-zA-Z0-9._~+/-]+=*$/.test(value);
}

export class RemoteRevokeError extends Error {}
export class ExpiredGrant extends Error {}

export class OfficialAuth {
  private logoutBlocked = false;
  private generation = 0;
  private cached?: { value: string; expires: number };
  private flight?: Promise<string>;
  private writes = Promise.resolve();
  constructor(
    private repo: ConfigRepository,
    private build: { origin: string; id: string },
    private port: BrowserPort = browser,
  ) {}
  // Only serialize local commits; never hold logout behind an interactive browser window.
  private commit<T>(generation: number | "erase", work: () => Promise<T>) {
    const result = this.writes.then(() => {
      check(generation === "erase" || this.generation === generation);
      return work();
    });
    this.writes = result.then(
      () => undefined,
      () => undefined,
    );
    return result;
  }
  // Consent gates learning only. Quota checks and revocation still use the same grant.
  private consent?: "pending" | "clear";
  private quotaFlight?: Promise<OfficialStatus>;
  blockLearning(token: string) {
    if (this.cached?.value === token) this.consent = "pending";
  }
  private exhausted?: { reason: string; resetAt: number };
  // QUOTA_EXHAUSTED 也可能只是追问子限。下一次学习前合并复查，不重放被拒的请求。
  recheckQuota(token: string) {
    if (this.cached?.value === token && this.consent === "clear" && !this.exhausted)
      this.consent = undefined;
  }
  private checkQuota() {
    if (this.exhausted)
      throw new QuotaExhausted(`${this.exhausted.reason}，请等待重置，本机缓存仍可用`);
  }
  private async learningAccess(rejected?: string) {
    const gen = this.generation;
    if (!this.consent || (this.exhausted && Date.now() >= this.exhausted.resetAt)) {
      const status = await this.status();
      if (status.state === "expired") throw new ExpiredGrant();
      check(gen === this.generation && status.state === "signedIn" && status.mode === "official");
    }
    if (this.consent === "pending") throw new ConsentRequired();
    this.checkQuota();
    const token = await this.access(rejected);
    check(gen === this.generation && this.consent === "clear");
    this.checkQuota();
    return token;
  }
  private invalidate() {
    this.exhausted = undefined;
    this.consent = undefined;
    this.quotaFlight = undefined;
    this.cached = undefined;
    this.flight = undefined;
    return ++this.generation;
  }
  private async grant() {
    const g = await this.repo.readGrant();
    if (
      g &&
      typeof g === "object" &&
      "origin" in g &&
      g.origin === this.build.origin &&
      "accountId" in g &&
      uuid(g.accountId) &&
      "refresh" in g &&
      (g.refresh === null || token(g.refresh))
    )
      return {
        accountId: g.accountId,
        refresh: g.refresh,
        expired: "expired" in g && g.expired === true,
      };
    return undefined;
  }
  private async permit(gen: number) {
    check(await this.port.allowed(this.build.origin + "/*"));
    check(gen === this.generation);
  }
  private async request(gen: number, path: string, init: RequestInit) {
    await this.permit(gen);
    const result = await this.port.http(this.build.origin + path, {
      ...init,
      credentials: "omit",
      redirect: "error",
      cache: "no-store",
      signal: AbortSignal.timeout(15000),
    });
    check(gen === this.generation);
    if (result.status === 401) throw new ExpiredGrant();
    if (
      path === "/oauth2/token" &&
      result.status === 400 &&
      ((await result.json()) as { error?: unknown }).error === "invalid_grant"
    )
      throw new ExpiredGrant();
    check(result.ok);
    return result;
  }
  private async get(gen: number, path: string, bearer: string) {
    const result = await this.request(gen, path, {
      headers: { Authorization: `Bearer ${bearer}` },
    });
    return (await result.json()) as Record<string, unknown>;
  }
  private async exchange(
    gen: number,
    fields: Record<string, string>,
    knownAccount?: string,
    beforeCommit?: () => Promise<void>,
  ) {
    const started = Date.now();
    const response = await this.request(gen, "/oauth2/token", {
      method: "POST",
      body: new URLSearchParams({ client_id: "chrome", ...fields }),
    });
    const {
      access_token: value,
      refresh_token: refresh,
      expires_in: ttl,
      token_type: type,
    } = (await response.json()) as Record<string, unknown>;
    check(
      token(value) &&
        token(refresh) &&
        refresh !== fields.refresh_token &&
        typeof ttl === "number" &&
        ttl > 0 &&
        ttl <= 600 &&
        type === "Bearer",
    );
    const accountId = knownAccount ?? (await this.get(gen, "/api/v1/me", value)).accountId;
    check(uuid(accountId));
    await this.commit(gen, async () => {
      if (beforeCommit) await beforeCommit();
      check(gen === this.generation);
      await this.repo.writeGrant({ origin: this.build.origin, accountId, refresh });
    });
    check(gen === this.generation);
    this.cached = { value, expires: started + ttl * 1000 - 30000 };
    return { accountId, value };
  }
  private authorizing?: number;
  async login(beforeCommit?: () => Promise<void>): Promise<string> {
    const gen = this.invalidate();
    this.authorizing = gen;
    try {
      return await this.authorize(gen, beforeCommit);
    } finally {
      if (this.authorizing === gen) this.authorizing = undefined;
    }
  }
  private async authorize(gen: number, beforeCommit?: () => Promise<void>) {
    await this.permit(gen);
    const state = random(),
      verifier = random();
    const challenge = encode(
      new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(verifier))),
    );
    const redirect_uri = `https://${this.build.id}.chromiumapp.org/oauth/callback`;
    const query = new URLSearchParams({
      client_id: "chrome",
      redirect_uri,
      response_type: "code",
      scope: "learning quota.read",
      state,
      code_challenge: challenge,
      code_challenge_method: "S256",
    });
    check(gen === this.generation);
    const returned = await this.port.launch(`${this.build.origin}/oauth2/authorize?${query}`);
    check(
      gen === this.generation &&
        returned &&
        returned.startsWith(redirect_uri + "?") &&
        !returned.includes("#"),
    );
    const params = new URL(returned).searchParams,
      code = params.get("code");
    check(
      params.getAll("state").length === 1 &&
        params.get("state") === state &&
        params.getAll("code").length === 1 &&
        code &&
        !params.has("error"),
    );
    const { accountId } = await this.exchange(
      gen,
      {
        grant_type: "authorization_code",
        redirect_uri,
        code_verifier: verifier,
        code,
      },
      undefined,
      beforeCommit,
    );
    await this.commit(gen, () => this.repo.setServiceMode("official"));
    check(gen === this.generation);
    this.logoutBlocked = false;
    return accountId;
  }
  async select(mode: "custom" | "official") {
    const gen = this.invalidate();
    await this.commit(gen, () => this.repo.setServiceMode(mode));
  }
  mode() {
    return this.repo.serviceMode();
  }
  async accountId() {
    const gen = this.generation;
    await this.flight?.catch(() => undefined);
    const grant = await this.grant();
    check(!this.logoutBlocked && gen === this.generation && this.authorizing !== gen);
    return grant?.accountId;
  }
  access(rejected?: string, purpose?: "learning"): Promise<string> {
    if (purpose === "learning") return this.learningAccess(rejected);
    if (rejected && this.cached?.value === rejected) this.cached = undefined;
    if (this.flight) return this.flight;
    const gen = this.generation;
    const pending = this.obtain(gen).finally(() => {
      if (this.flight === pending) this.flight = undefined;
    });
    this.flight = pending;
    return pending;
  }
  private async obtain(gen: number) {
    check(!this.logoutBlocked && this.authorizing !== gen);
    check((await this.mode()) === "official");
    await this.permit(gen);
    if (this.cached && Date.now() < this.cached.expires) return this.cached.value;
    // Consume before dispatch. A lost rotation (including SW termination) requires login, never replay.
    const grant = await this.commit(gen, async () => {
      const grant = await this.grant();
      check(grant?.refresh);
      await this.repo.writeGrant({
        origin: this.build.origin,
        accountId: grant.accountId,
        refresh: null,
      });
      return { accountId: grant.accountId, refresh: grant.refresh };
    });
    try {
      return (
        await this.exchange(
          gen,
          { grant_type: "refresh_token", refresh_token: grant.refresh },
          grant.accountId,
        )
      ).value;
    } catch (error) {
      if (error instanceof ExpiredGrant)
        await this.commit(gen, () =>
          this.repo.writeGrant({
            origin: this.build.origin,
            accountId: grant.accountId,
            refresh: null,
            expired: true,
          }),
        );
      throw error;
    }
  }
  async logout(onAccount?: (id: string) => void): Promise<void> {
    const gen = this.invalidate();
    this.logoutBlocked = true;
    // FIFO erase must survive even a synchronous subsequent mode switch.
    const refresh = await this.commit("erase", async () => {
      const grant = await this.grant();
      if (grant) onAccount?.(grant.accountId);
      await this.repo.writeGrant(null);
      return grant?.refresh;
    });
    if (refresh === null) throw new RemoteRevokeError();
    if (!refresh) return;
    try {
      await this.request(gen, "/oauth2/revoke", {
        method: "POST",
        body: new URLSearchParams({ client_id: "chrome", token: refresh }),
      });
    } catch {
      throw new RemoteRevokeError();
    }
  }
  async status(): Promise<OfficialStatus> {
    if (!this.quotaFlight) {
      const pending = this.readStatus().finally(() => {
        if (this.quotaFlight === pending) this.quotaFlight = undefined;
      });
      this.quotaFlight = pending;
    }
    // Popup redaction must not mutate the options page's copy.
    return { ...(await this.quotaFlight) };
  }
  private async readStatus(): Promise<OfficialStatus> {
    const gen = this.generation;
    await this.flight?.catch(() => undefined);
    const mode = await this.mode(),
      grant = await this.grant();
    check(gen === this.generation);
    const customSelected = mode === "custom" && (await this.repo.customSelected());
    check(gen === this.generation);
    if (!grant) return { mode, state: "signedOut", customSelected };
    check(!this.logoutBlocked);
    if (!grant.refresh)
      return {
        mode,
        state: grant.expired ? "expired" : "refreshUnknown",
        accountId: grant.accountId,
        customSelected,
      };
    const summary: OfficialStatus = {
      mode,
      state: "signedIn",
      accountId: grant.accountId,
      customSelected,
    };
    if (mode === "official") {
      try {
        const access = await this.access();
        const { remaining, resetAt, serviceStatus, limitReason } = await this.get(
          gen,
          "/api/v1/quota",
          access,
        ).catch(async (error: unknown) => {
          if (!(error instanceof ExpiredGrant)) throw error;
          check(gen === this.generation);
          return this.get(gen, "/api/v1/quota", await this.access(access));
        });
        check(
          serviceStatus === undefined ||
            serviceStatus === "AVAILABLE" ||
            serviceStatus === "NOT_CONFIGURED" ||
            serviceStatus === "PAUSED" ||
            serviceStatus === "EXHAUSTED",
        );
        summary.serviceStatus = serviceStatus;
        if (
          limitReason === "SITE" ||
          limitReason === "PERSONAL" ||
          limitReason === "SCOPE" ||
          requiresConsent(limitReason) ||
          limitReason === "COOLDOWN"
        )
          summary.limitReason = limitReason;
        check(gen === this.generation);
        const pending = serviceStatus === "PAUSED" && requiresConsent(limitReason);
        if (pending) this.consent = "pending";
        if (
          typeof remaining === "number" &&
          Number.isSafeInteger(remaining) &&
          typeof resetAt === "string" &&
          Number.isFinite(Date.parse(resetAt))
        ) {
          summary.remaining = remaining;
          summary.resetAt = new Date(resetAt).toISOString();
          const reason = quotaLimit(summary);
          this.exhausted = reason ? { reason, resetAt: Date.parse(resetAt) } : undefined;
          if (!pending) this.consent = "clear";
        } else if (!pending) summary.state = "offline";
      } catch (error) {
        summary.state =
          error instanceof ExpiredGrant
            ? "expired"
            : (await this.grant())?.refresh === null
              ? "refreshUnknown"
              : "offline";
      }
    }
    check(gen === this.generation);
    return summary;
  }
}
