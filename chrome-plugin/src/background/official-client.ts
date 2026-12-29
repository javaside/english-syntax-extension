import type { ModelProfile } from "./config-repository";
import { ExpiredGrant, type OfficialAuth } from "./official-auth";
import type { SentenceInput, ChatTurn, ChatSurroundings } from "../shared/protocol";
import type { CoreAnalysis, TokenRange } from "../shared/grammar";
import type { RepairErrorGroup } from "./repair-errors";
import type { ValidationError } from "../language/analysis-validator";
import { CORE_PROMPT_VERSION, DETAIL_PROMPT_VERSION } from "../shared/versions";
import { ModelRequestError } from "./openai-compatible-adapter";

// Local display/validation identity only. Never persisted or passed to the custom adapter.
export const officialProfile: ModelProfile = {
  id: "official",
  name: "官方服务",
  model: "official",
  baseUrl: "",
  apiKey: "",
  headers: {},
  timeoutMs: 60000,
  jsonSchemaSupport: "unknown",
};
type Verified = { sentence: SentenceInput; core: CoreAnalysis };
type Correction = Verified & { feedback: string };
type Parent = { originalRequestId: string; previousRequestId: string; raw: string };
export type Job =
  | { task: "core"; payload: { sentences: readonly SentenceInput[] } }
  | { task: "detail"; payload: Verified & { focus: TokenRange } }
  | { task: "sentence-details"; payload: Verified & { focuses: TokenRange[] } }
  | {
      task: "chat";
      payload: Verified & {
        history: readonly ChatTurn[];
        question: string;
        surroundings?: ChatSurroundings;
      };
    }
  | { task: "correction"; payload: Correction }
  | {
      task: "repair";
      payload: Parent &
        (
          | { sentences: readonly SentenceInput[]; groups: RepairErrorGroup[] }
          | { correction: Correction; errors: readonly ValidationError[] }
        );
    };
export type Receipt = { requestId: string; text: string };
function lost() {
  return new ModelRequestError(
    "NETWORK_ERROR",
    "官方请求中断，可能已扣费，请确认余额后手动重试",
    false,
  );
}
function failure(status: number, code: unknown) {
  if (status === 401) return new ModelRequestError("AUTH_FAILED", "请重新登录官方账号", false);
  if (code === "SITE_BUDGET")
    return new ModelRequestError("RATE_LIMITED", "全站预算不足，请等待重置或联系管理员", false);
  if (code === "QUOTA_EXHAUSTED")
    return new ModelRequestError(
      "RATE_LIMITED",
      "个人积分或追问额度不足，请缩短输入或等待重置",
      false,
    );
  if (code === "ACCOUNT_PAUSED")
    return new ModelRequestError("RATE_LIMITED", "账号暂时保护性暂停，请一小时后再试", false);
  if (code === "QUOTA_PAUSED" || code === "ADMISSION_UNAVAILABLE" || code === "AI_PAUSED")
    return new ModelRequestError(
      "NETWORK_ERROR",
      "官方服务尚未开通或已暂停，请在扩展中查看状态",
      false,
    );
  if (status === 429)
    return new ModelRequestError(
      "RATE_LIMITED",
      "请求限流，请减少并发并稍后再试，无需重新登录",
      false,
    );
  if (code === "UNSUPPORTED_TEMPLATE")
    return new ModelRequestError("CONFIG_MISSING", "请升级扩展后重试", false);
  return lost();
}
function parse(text: string) {
  return JSON.parse(text) as Record<string, unknown>;
}
function uuid(id: unknown): id is string {
  return typeof id === "string" && /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i.test(id);
}
export class OfficialClient {
  constructor(
    private origin: string,
    private auth: Pick<OfficialAuth, "access">,
    private http: (url: string, init: RequestInit) => Promise<Response> = (url, init) =>
      fetch(url, init),
  ) {}
  async execute(
    job: Job,
    signal: AbortSignal,
    onDelta: (text: string) => void,
    stream = true,
  ): Promise<Receipt> {
    const key = crypto.randomUUID();
    const body = JSON.stringify({
      contract: 1,
      templateVersion:
        job.task === "detail" || job.task === "sentence-details"
          ? DETAIL_PROMPT_VERSION
          : CORE_PROMPT_VERSION,
      payload: job.payload,
    });
    let rejected: string | undefined;
    for (;;) {
      signal.throwIfAborted();
      const token = await this.auth.access(rejected).catch((error: unknown) => {
        if (error instanceof ExpiredGrant) throw failure(401, null);
        throw new ModelRequestError(
          "NETWORK_ERROR",
          "无法连接官方服务，请检查网络或在扩展中查看账号状态",
          false,
        );
      });
      signal.throwIfAborted();
      const idle = new AbortController();
      const combined = AbortSignal.any([idle.signal, signal]);
      let timer: ReturnType<typeof setTimeout>;
      const reset = () => {
        clearTimeout(timer);
        timer = setTimeout(() => idle.abort(), officialProfile.timeoutMs);
      };
      reset();
      let reader: ReadableStreamDefaultReader<Uint8Array> | undefined;
      const cancel = () => {
        void reader?.cancel().catch(() => undefined);
      };
      try {
        const response = await this.http(`${this.origin}/api/v1/ai/${job.task}`, {
          method: "POST",
          credentials: "omit",
          redirect: "error",
          cache: "no-store",
          signal: combined,
          headers: {
            Authorization: `Bearer ${token}`,
            "Idempotency-Key": key,
            "Content-Type": "application/json",
            Accept: stream ? "text/event-stream" : "application/json",
          },
          body,
        });
        const sse =
          response.ok &&
          response.headers.get("Content-Type")?.split(";")[0] === "text/event-stream";
        reader = response.body?.getReader();
        if (!reader) throw lost();
        combined.addEventListener("abort", cancel);
        const decoder = new TextDecoder("utf-8", { fatal: true });
        let pending = "",
          text = "",
          seq = 0,
          requestId: string | undefined,
          size = 0;
        for (;;) {
          combined.throwIfAborted();
          const chunk = await reader.read();
          combined.throwIfAborted();
          if (chunk.done) break;
          reset();
          size += chunk.value.length;
          if (size > 8 * 1024 * 1024) throw lost();
          pending += decoder.decode(chunk.value, { stream: true });
          if (!sse) continue;
          const frames = pending.split(/\r?\n\r?\n/);
          pending = frames.pop()!;
          for (const frame of frames) {
            if (frame.startsWith(":")) continue;
            if (!frame.startsWith("data:")) throw lost();
            const event = parse(frame.slice(5));
            if (
              !uuid(event.requestId) ||
              // Gateway.Event uses seq, the original fixture uses sequence.
              ("seq" in event ? event.seq : event.sequence) !== seq++ ||
              (requestId && requestId !== event.requestId)
            )
              throw lost();
            requestId = event.requestId;
            const data = event.data as Record<string, unknown>;
            if (event.type === "done" && text.length) return { requestId, text };
            if (event.type === "error") {
              if (data.dispatched === true)
                throw new ModelRequestError(
                  "NETWORK_ERROR",
                  `请求 #${requestId.slice(0, 8)}… 已进入派发流程，结果未确认，请联系管理员核对积分后再试`,
                  false,
                );
              throw failure(200, data.code);
            }
            if (event.type !== "delta" || typeof data.content !== "string") throw lost();
            text += data.content;
            combined.throwIfAborted();
            onDelta(data.content);
          }
        }
        if (sse) throw lost();
        const result = parse(pending + decoder.decode());
        if (response.status === 401 && result.dispatched === false && rejected === undefined) {
          rejected = token;
          continue;
        }
        if (
          !response.ok ||
          !uuid(result.requestId) ||
          typeof result.text !== "string" ||
          !result.text
        )
          throw result.dispatched === true ? lost() : failure(response.status, result.code);
        return { requestId: result.requestId, text: result.text };
      } catch (error) {
        if (signal.aborted) throw new ModelRequestError("REQUEST_CANCELLED", "已取消", false);
        if (error instanceof ModelRequestError) throw error;
        throw lost();
      } finally {
        clearTimeout(timer!);
        combined.removeEventListener("abort", cancel);
        cancel();
      }
    }
  }
}
