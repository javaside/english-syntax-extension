/// <reference types="vite/client" />
import { normalizeBaseUrl } from "./base-url";

export interface ModelProfile {
  id: string;
  name: string;
  baseUrl: string;
  apiKey: string;
  model: string;
  headers: Record<string, string>;
  timeoutMs: number;
  jsonSchemaSupport: "unknown" | "supported" | "unsupported";
  /**
   * 只持久化否定态:某些 OpenAI 兼容端点不接受 stream(尤其与 response_format 同用),
   * 探到一次就记下来别再试。undefined = 值得尝试流式。
   */
  streamSupport?: "unsupported";
  /**
   * 思考模型会为一句话生成上万 token 推理(实测 deepseek-v4-flash 单句 153 秒 /
   * 14789 tok,带 reasoning_effort:"none" 后 1.41 秒 / 135 tok),而 DeepSeek 现存的
   * 两个模型都是思考模型。所以默认下发该字段,只持久化否定态:端点拒绝一次就记下,
   * 之后不再交这笔学费。与 streamSupport 同款套路。
   */
  reasoningControl?: "unsupported";
  /**
   * 思考模型(Qwen3 等)会为一句话生成上万字符推理:实测单句 246 秒,远超本扩展
   * 120 秒的超时上限,于是每句都超时、整页无译文。置位后请求体带
   * `reasoning_effort: "none"`,同一句降到 7 秒。
   * 只持久化肯定态,且**必须由用户显式勾选**——OpenAI 官方 API 不接受 "none"。
   */
  disableReasoning?: true;
}

export type PublicModelProfile = Omit<ModelProfile, "apiKey" | "headers">;

interface StorageArea {
  get(keys: string | string[]): Promise<Record<string, unknown>>;
  set(items: Record<string, unknown>): Promise<void>;
}

const PROFILES_KEY = "profiles.v1";
const ACTIVE_PROFILE_ID_KEY = "activeProfileId.v1";
const CACHE_LIMIT_MB_KEY = "cacheLimitMb.v1";
const PREFETCH_DETAIL_KEY = "prefetchDetail.v1";
const STREAM_RENDERING_KEY = "streamRendering.v1";
const DEFAULT_CACHE_LIMIT_MB = 50;
const CACHE_LIMIT_CHOICES_MB = new Set([10, 50, 100, 200]);
const FORBIDDEN_HEADERS = new Set([
  "authorization",
  "host",
  "content-length",
  "origin",
  "x-syntax-request-id",
]);
const JSON_SCHEMA_SUPPORT = new Set<ModelProfile["jsonSchemaSupport"]>([
  "unknown",
  "supported",
  "unsupported",
]);

function requireNonBlank(value: string, field: string): void {
  if (typeof value !== "string" || value.trim().length === 0) {
    throw new Error(`Model profile ${field} must not be blank`);
  }
}

function validateProfile(profile: ModelProfile): ModelProfile {
  requireNonBlank(profile.id, "id");
  requireNonBlank(profile.name, "name");
  requireNonBlank(profile.model, "model");
  if (typeof profile.apiKey !== "string") {
    throw new Error("Model profile apiKey must be a string");
  }
  if (
    !Number.isInteger(profile.timeoutMs) ||
    profile.timeoutMs < 5_000 ||
    profile.timeoutMs > 120_000
  ) {
    throw new Error("Model profile timeout must be between 5000 and 120000 milliseconds");
  }
  if (!JSON_SCHEMA_SUPPORT.has(profile.jsonSchemaSupport)) {
    throw new Error("Model profile jsonSchemaSupport is invalid");
  }
  if (profile.streamSupport !== undefined && profile.streamSupport !== "unsupported") {
    throw new Error("Model profile streamSupport is invalid");
  }
  if (profile.reasoningControl !== undefined && profile.reasoningControl !== "unsupported") {
    throw new Error("Model profile reasoningControl is invalid");
  }
  if (profile.disableReasoning !== undefined && profile.disableReasoning !== true) {
    throw new Error("Model profile disableReasoning is invalid");
  }
  if (
    typeof profile.headers !== "object" ||
    profile.headers === null ||
    Array.isArray(profile.headers)
  ) {
    throw new Error("Model profile headers must be an object");
  }
  for (const [name, value] of Object.entries(profile.headers)) {
    if (FORBIDDEN_HEADERS.has(name.trim().toLowerCase())) {
      throw new Error(`Custom header ${name} is forbidden`);
    }
    if (typeof value !== "string") {
      throw new Error(`Custom header ${name} must have a string value`);
    }
  }

  return structuredClone({ ...profile, baseUrl: normalizeBaseUrl(profile.baseUrl) });
}

const TTS_SOURCE_KEY = "tts-source.v1";

/** 云端朗读语音源(独立于模型 profile——LLM 与 TTS 常不同家)。 */
export interface TtsSourceConfig {
  enabled: boolean;
  baseUrl: string;
  apiKey: string;
  model: string;
  voice: string;
}

export function officialBuild(runtimeId: string) {
  const env = import.meta.env;
  const origin: unknown = env.PROD ? env.VITE_OFFICIAL_ORIGIN : env.VITE_DEV_OFFICIAL_ORIGIN;
  const id: unknown = env.PROD ? env.VITE_OFFICIAL_ID : env.VITE_DEV_OFFICIAL_ID;
  if (
    typeof origin !== "string" ||
    !/^https:\/\/[a-z0-9.-]+$/.test(origin) ||
    id !== runtimeId ||
    !/^[a-p]{32}$/.test(runtimeId) ||
    env.VITE_OFFICIAL_ID === env.VITE_DEV_OFFICIAL_ID
  )
    return undefined;
  try {
    if (new URL(origin).origin === origin) return { origin, id: runtimeId };
  } catch {
    return undefined;
  }
  return undefined;
}
const MODE_KEY = "serviceMode.v1";
export class ConfigRepository {
  async serviceMode(): Promise<"custom" | "official"> {
    return (await this.storage.get(MODE_KEY))[MODE_KEY] === "official" ? "official" : "custom";
  }
  async customSelected() {
    return (
      (await this.storage.get(MODE_KEY))[MODE_KEY] === "custom" ||
      (await this.listPublicProfiles()).length > 0
    );
  }
  setServiceMode(mode: "official" | "custom") {
    return this.storage.set({ [MODE_KEY]: mode });
  }
  async readGrant(): Promise<unknown> {
    return (await this.storage.get("officialGrant.v1"))["officialGrant.v1"];
  }
  writeGrant(
    grant: {
      origin: string;
      accountId: string;
      refresh: string | null;
      expired?: true;
      supplierChanged?: true;
    } | null,
  ) {
    // Popup and options may read the preference owner, never the grant.
    return this.storage.set({
      "officialGrant.v1": grant,
      "officialPreferenceOwner.v1": grant?.accountId ?? null,
    });
  }
  constructor(private readonly storage: StorageArea = chrome.storage.local) {}

  async loadTtsSource(): Promise<TtsSourceConfig | undefined> {
    const stored = (await this.storage.get(TTS_SOURCE_KEY))[TTS_SOURCE_KEY];
    const record = stored as Record<string, unknown> | undefined | null;
    if (
      record === null ||
      record === undefined ||
      typeof record.enabled !== "boolean" ||
      typeof record.baseUrl !== "string" ||
      typeof record.apiKey !== "string" ||
      typeof record.model !== "string" ||
      typeof record.voice !== "string"
    ) {
      return undefined;
    }
    return record as unknown as TtsSourceConfig;
  }

  async saveTtsSource(config: TtsSourceConfig): Promise<void> {
    await this.storage.set({ [TTS_SOURCE_KEY]: config });
  }

  async saveProfile(profile: ModelProfile): Promise<void> {
    const validated = validateProfile(profile);
    const profiles = await this.listProfiles();
    const existingIndex = profiles.findIndex(({ id }) => id === validated.id);
    if (existingIndex === -1) {
      profiles.push(validated);
    } else {
      profiles[existingIndex] = validated;
    }
    await this.storage.set({ [PROFILES_KEY]: profiles });
    // A fresh install has no active profile; activate the first one saved so
    // the options page alone is enough to start analyzing.
    if ((await this.getActiveProfileId()) === undefined) {
      await this.storage.set({ [ACTIVE_PROFILE_ID_KEY]: validated.id });
    }
  }

  async listProfiles(): Promise<ModelProfile[]> {
    const stored = (await this.storage.get(PROFILES_KEY))[PROFILES_KEY];
    if (stored === undefined) {
      return [];
    }
    if (!Array.isArray(stored)) {
      throw new Error("Stored model profiles are invalid");
    }
    return stored.map((value) => validateProfile(value as ModelProfile));
  }

  async getProfile(profileId: string): Promise<ModelProfile | undefined> {
    const profile = (await this.listProfiles()).find(({ id }) => id === profileId);
    return profile === undefined ? undefined : structuredClone(profile);
  }

  async setActiveProfile(profileId: string): Promise<void> {
    if ((await this.getProfile(profileId)) === undefined) {
      throw new Error(`Unknown model profile: ${profileId}`);
    }
    await this.storage.set({ [ACTIVE_PROFILE_ID_KEY]: profileId });
  }

  async getActiveProfile(): Promise<ModelProfile | undefined> {
    const profileId = await this.getActiveProfileId();
    return profileId === undefined ? undefined : this.getProfile(profileId);
  }

  async getActiveProfileId(): Promise<string | undefined> {
    const profileId = (await this.storage.get(ACTIVE_PROFILE_ID_KEY))[ACTIVE_PROFILE_ID_KEY];
    return typeof profileId === "string" ? profileId : undefined;
  }

  async listPublicProfiles(): Promise<PublicModelProfile[]> {
    return (await this.listProfiles()).map((profile) => ({
      id: profile.id,
      name: profile.name,
      baseUrl: profile.baseUrl,
      model: profile.model,
      timeoutMs: profile.timeoutMs,
      jsonSchemaSupport: profile.jsonSchemaSupport,
      ...(profile.reasoningControl === undefined
        ? {}
        : { reasoningControl: profile.reasoningControl }),
    }));
  }

  async getCacheLimitBytes(): Promise<number> {
    const stored = (await this.storage.get(CACHE_LIMIT_MB_KEY))[CACHE_LIMIT_MB_KEY];
    const limitMb =
      typeof stored === "number" && CACHE_LIMIT_CHOICES_MB.has(stored)
        ? stored
        : DEFAULT_CACHE_LIMIT_MB;
    return limitMb * 1024 * 1024;
  }

  async setCacheLimitMb(limitMb: number): Promise<void> {
    if (!CACHE_LIMIT_CHOICES_MB.has(limitMb)) {
      throw new Error("Analysis cache limit must be 10, 50, 100, or 200 MB");
    }
    await this.storage.set({ [CACHE_LIMIT_MB_KEY]: limitMb });
  }

  private async prefetchKey(expected?: string | null) {
    if ((await this.serviceMode()) === "custom")
      return expected == null ? PREFETCH_DETAIL_KEY : undefined;
    const owner = (await this.storage.get("officialPreferenceOwner.v1"))[
      "officialPreferenceOwner.v1"
    ];
    if (typeof owner !== "string" || (expected !== undefined && owner !== expected))
      return undefined;
    return `officialPrefetch.v2:${owner}`;
  }
  async getPrefetchDetail(): Promise<boolean> {
    const key = await this.prefetchKey();
    return !!key && (await this.storage.get(key))[key] === true;
  }

  async setPrefetchDetail(enabled: boolean, expected?: string | null): Promise<void> {
    const key = await this.prefetchKey(expected);
    if (!key) throw Error("No matching preference owner");
    await this.storage.set({ [key]: enabled === true });
  }

  /** 「流式渲染」开关;默认开,只有显式存过 false 才关(provider 异常时的退路)。 */
  async getStreamRendering(): Promise<boolean> {
    return (await this.storage.get(STREAM_RENDERING_KEY))[STREAM_RENDERING_KEY] !== false;
  }

  async setStreamRendering(enabled: boolean): Promise<void> {
    await this.storage.set({ [STREAM_RENDERING_KEY]: enabled === true });
  }
}
