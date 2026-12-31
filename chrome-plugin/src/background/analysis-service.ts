import type { ExtensionError } from "../shared/errors";
import { GrammarRole } from "../shared/grammar";
import type {
  CoreAnalysis,
  CoreComponent,
  DetailAnalysis,
  DetailStructure,
  TokenRange,
} from "../shared/grammar";
import { MAX_SENTENCES_PER_REQUEST } from "../shared/protocol";
import { isLoopbackBaseUrl } from "./base-url";
import type {
  BlockDiagnosis,
  ChatContext,
  ChatTurn,
  DiagnosisExplanation,
  SentenceInput,
} from "../shared/protocol";
import {
  CORE_PROMPT_VERSION,
  CORE_SCHEMA_VERSION,
  DETAIL_PROMPT_VERSION,
} from "../shared/versions";
import { validateCoreBatch, validateDetail } from "../language/analysis-validator";
import type { ValidationError } from "../language/analysis-validator";
import { createCoreCacheKey, createCorrectionCacheKey } from "./analysis-cache";
import { groupRepairErrors } from "./repair-errors";
import type { ModelProfile } from "./config-repository";
import { ModelRequestError } from "./openai-compatible-adapter";
import type { ChatMessage, JsonSchemaSpec } from "./openai-compatible-adapter";
import {
  buildChatPrompt,
  buildCorePrompt,
  buildDetailPrompt,
  buildDiagnosisPrompt,
  buildRepairPrompt,
  buildSentenceDetailsPrompt,
  CORE_OUTPUT_SHAPE,
  DETAIL_OUTPUT_SHAPE,
  PROMPT_FIRST_LINES,
  SENTENCE_DETAILS_OUTPUT_SHAPE,
  serialize,
  serializeSentence,
} from "./prompts";
import type { Job, OfficialClient, Receipt } from "./official-client";
import { DetailStreamParser } from "./detail-stream-parser";
import { CoreStreamParser, type StreamedComponent } from "./core-stream-parser";
import type { ScheduledRequest, SchedulerPriority } from "./request-scheduler";

/**
 * 云端 API 的耗时几乎只由输出 token 决定——实测 TTFT 恒定 ~0.65s 且与输入大小
 * 无关,总时 ≈ 0.65s + 输出token/190。把多句塞进一条请求,就是让这些输出排成
 * 一队串行生成:同样 6 句,1 条 6 句 8.0s,3 条 2 句并发 3.1s。
 *
 * 本地(loopback)模型的取舍相反:它串行处理请求,请求数才是杠杆,合并成大块才快
 * (CHANGELOG 1.0.4 记录的收益)。所以这里按端点分流,不能一刀切。
 */
export const CLOUD_SENTENCES_PER_REQUEST_FOR_CONTRACT = 2;
const CLOUD_SENTENCES_PER_REQUEST = CLOUD_SENTENCES_PER_REQUEST_FOR_CONTRACT;

function sentencesPerRequest(baseUrl: string): number {
  return isLoopbackBaseUrl(baseUrl) ? MAX_SENTENCES_PER_REQUEST : CLOUD_SENTENCES_PER_REQUEST;
}

/**
 * 追问对话的按轮 cacheKey 后缀:调度器按 `documentId\0cacheKey` 合并在飞请求,
 * 同一会话两问在飞时共用 key 会直接拿到第一问的 promise(串答案)。取问题
 * SHA-256 的前 16 个十六进制字符,`crypto.subtle` 用法与 createSentenceId 同款。
 */
async function cacheKeyOf(question: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(question));
  return Array.from(new Uint8Array(digest), (byte) => byte.toString(16).padStart(2, "0"))
    .join("")
    .slice(0, 16);
}

export interface AnalysisCachePort {
  getCore<T>(key: string): Promise<T | undefined>;
  putCore<T>(key: string, profileId: string, value: T): Promise<void>;
  getDetail<T>(key: string): Promise<T | undefined>;
  putDetail<T>(key: string, profileId: string, value: T): Promise<void>;
  getCorrection<T>(key: string): Promise<T | undefined>;
  putCorrection<T>(key: string, profileId: string, value: T): Promise<void>;
}

export interface AnalysisAdapter {
  completeJson(
    profile: ModelProfile,
    messages: readonly ChatMessage[],
    schema: JsonSchemaSpec,
    signal: AbortSignal,
  ): Promise<unknown>;
  completeJsonStreaming?(
    profile: ModelProfile,
    messages: readonly ChatMessage[],
    schema: JsonSchemaSpec,
    signal: AbortSignal,
    onComponent: (streamed: StreamedComponent) => void,
  ): Promise<unknown>;
  completeDetailStreaming?(
    profile: ModelProfile,
    messages: readonly ChatMessage[],
    schema: JsonSchemaSpec,
    signal: AbortSignal,
    onStructure: (structure: Record<string, unknown>) => void,
  ): Promise<unknown>;
  /** 追问对话的纯文本缓冲路径：无 response_format、不做 JSON 解析。 */
  completeText?(
    profile: ModelProfile,
    messages: readonly ChatMessage[],
    signal: AbortSignal,
  ): Promise<string>;
  /** 追问对话的纯文本流式路径：SSE 增量回调 onDelta，返回完整回答。 */
  completeTextStreaming?(
    profile: ModelProfile,
    messages: readonly ChatMessage[],
    signal: AbortSignal,
    onDelta: (chunk: string) => void,
  ): Promise<string>;
}

/** 累积上报某次详解已完成的结构;每次给的都是完整列表，渲染端整块重画即可。 */
export type StreamedStructureSink = (
  sentenceId: string,
  focus: TokenRange,
  structures: readonly DetailStructure[],
) => void;

/** 累积上报某句已接受的暂定成分;每次给的都是完整列表，渲染端整句重画即可。 */
export type StreamedComponentSink = (
  sentenceId: string,
  components: readonly CoreComponent[],
) => void;

export interface AnalysisModelWork {
  profile: ModelProfile;
  messages: readonly ChatMessage[];
  /** chat 是自由文本请求，无 JSON schema——类型层如实可选。 */
  schema?: JsonSchemaSpec;
  requestedAt: number;
  run(signal: AbortSignal): Promise<unknown>;
}

export type AnalysisScheduledRequest = ScheduledRequest<AnalysisModelWork>;

export interface AnalysisScheduler {
  schedule(request: AnalysisScheduledRequest): Promise<unknown>;
  cancelDocument(documentId: string): void;
}

interface AnalysisInputBase {
  profile: ModelProfile;
  documentId: string;
}

export interface CoreBatchInput extends AnalysisInputBase {
  sentences: readonly SentenceInput[];
  priority?: Extract<SchedulerPriority, "visible-core" | "prefetch-core">;
  /** 「重新解析」置位:跳过读缓存,结果照常覆盖写回。 */
  bypassCache?: boolean;
  /** 给出即走流式:边生成边上报暂定成分。缺省保持原来的整块缓冲路径。 */
  onStreamedComponent?: StreamedComponentSink;
}

export interface DetailInput extends AnalysisInputBase {
  sentence: SentenceInput;
  core: CoreAnalysis;
  focus: TokenRange;
  /** 给出即走流式:边生成边上报已完成的结构。缺省保持整段缓冲路径。 */
  onStreamedStructure?: StreamedStructureSink;
}

export interface DetailLookupInput {
  sentence: SentenceInput;
  focus: TokenRange;
}

export interface SentenceDetailsInput extends AnalysisInputBase {
  sentence: SentenceInput;
  core: CoreAnalysis;
}

export interface SentenceDetailsOutcome {
  succeeded: number;
  failed: number;
}

export interface CorrectionInput extends AnalysisInputBase {
  sentence: SentenceInput;
  core: CoreAnalysis;
  pageUrl: string;
  sentenceInstanceId: string;
  feedback: string;
}

export interface DiagnosisInput extends AnalysisInputBase {
  diagnosis: BlockDiagnosis;
}

export interface ChatInput extends AnalysisInputBase {
  conversationId: string;
  context: ChatContext;
  history: readonly ChatTurn[];
  question: string;
  /** 给出即走流式:每次回调给截至目前的完整回答（累积全量），渲染端整段重画。 */
  onStreamedText?: (text: string) => void;
}

export interface ChatOutcome {
  answer: string;
}

export interface AnalysisFailure {
  sentenceId: string;
  error: ModelRequestError;
}

export interface CoreBatchOutcome {
  result: CoreAnalysis[];
  failures: AnalysisFailure[];
  cacheHit: boolean;
}

export interface CoreOutcome {
  result: CoreAnalysis;
  cacheHit: boolean;
}

export interface DetailOutcome {
  result: DetailAnalysis;
  cacheHit: boolean;
}

export interface AnalysisService {
  analyzeCore(input: CoreBatchInput, signal: AbortSignal): Promise<CoreBatchOutcome>;
  analyzeDetail(input: DetailInput, signal: AbortSignal): Promise<DetailOutcome>;
  reanalyzeWithFeedback(input: CorrectionInput, signal: AbortSignal): Promise<CoreOutcome>;
  /** 纯缓存查找:只回命中,不进调度器、不需要 profile(popup「查看缓存」模式)。 */
  lookupCore(sentences: readonly SentenceInput[]): Promise<CoreAnalysis[]>;
  lookupDetail(input: DetailLookupInput): Promise<DetailAnalysis | undefined>;
  /** 详解预载(按句合批):只补缺失成分,一次整句请求,结果逐成分写入现有缓存键。 */
  analyzeSentenceDetails(
    input: SentenceDetailsInput,
    signal: AbortSignal,
  ): Promise<SentenceDetailsOutcome>;
  /**
   * 段落诊断解释:detail-click 档、调度命名空间用 `:diagnosis` 后缀隔离 abort,
   * 结果不写任何缓存(诊断解释随目标与时间变化,缓存意义为零)。
   */
  explainDiagnosis(input: DiagnosisInput, signal: AbortSignal): Promise<DiagnosisExplanation>;
  /**
   * 追问对话一轮:detail-click 档、调度命名空间用 `${documentId}:chat` 后缀隔离
   * abort,不查/不写缓存、无修复轮(自由文本,无 schema 校验),模型错误原样上抛。
   */
  chat(input: ChatInput, signal: AbortSignal): Promise<ChatOutcome>;
}

type Submission = { job: Job; record?: (result: Receipt) => void };
function verified({ sentence, core }: { sentence: SentenceInput; core: CoreAnalysis }) {
  return { sentence, core: { ...core, modelProfileId: "official" } };
}
export interface CachedAnalysisServiceOptions {
  official?: Pick<OfficialClient, "execute">;
  generation?: AbortSignal;
  cache: AnalysisCachePort;
  adapter: AnalysisAdapter;
  scheduler: AnalysisScheduler;
  now?: () => number;
}

/** 纯缓存模式没有真实 profile,命中值统一改写为该占位 id。 */
const CACHE_ONLY_PROFILE_ID = "cached";

interface InvalidCoreSentence {
  sentence: SentenceInput;
  errors: ValidationError[];
}

const CORE_SCHEMA: JsonSchemaSpec = {
  name: "core_analysis",
  schema: {
    type: "object",
    additionalProperties: false,
    required: ["sentences"],
    properties: {
      sentences: {
        type: "array",
        items: {
          type: "object",
          additionalProperties: false,
          required: ["sentenceId", "components"],
          properties: {
            sentenceId: { type: "string" },
            components: {
              type: "array",
              minItems: 1,
              items: {
                type: "object",
                additionalProperties: false,
                required: ["startToken", "endToken", "role", "translation"],
                properties: {
                  startToken: { type: "integer", minimum: 0 },
                  endToken: { type: "integer", minimum: 0 },
                  role: { type: "string", enum: Object.values(GrammarRole) },
                  translation: { type: "string", minLength: 1 },
                },
              },
            },
          },
        },
      },
    },
  },
};

const DETAIL_SCHEMA: JsonSchemaSpec = {
  name: "detail_analysis",
  schema: {
    type: "object",
    additionalProperties: false,
    required: ["sentenceId", "focus", "structures", "grammarPoints", "explanation"],
    properties: {
      sentenceId: { type: "string" },
      focus: {
        type: "object",
        additionalProperties: false,
        required: ["startToken", "endToken"],
        properties: {
          startToken: { type: "integer", minimum: 0 },
          endToken: { type: "integer", minimum: 0 },
        },
      },
      structures: {
        type: "array",
        items: {
          type: "object",
          additionalProperties: false,
          required: ["startToken", "endToken", "role", "explanation"],
          properties: {
            startToken: { type: "integer", minimum: 0 },
            endToken: { type: "integer", minimum: 0 },
            role: { type: "string", minLength: 1 },
            explanation: { type: "string", minLength: 1 },
            // 译文由提示词强制要求，但 schema 层不列入 required：兼容模式下模型
            // 偶发缺失时按渐进增强降级为两行标注，而非整次 INVALID_MODEL_OUTPUT。
            translation: { type: "string", minLength: 1, maxLength: 120 },
          },
        },
      },
      grammarPoints: {
        type: "array",
        maxItems: 12,
        items: { type: "string", minLength: 1, maxLength: 300 },
      },
      explanation: { type: "string", minLength: 1 },
    },
  },
};

const SENTENCE_DETAILS_SCHEMA: JsonSchemaSpec = {
  name: "sentence_details_analysis",
  schema: {
    type: "object",
    additionalProperties: false,
    required: ["details"],
    properties: {
      details: { type: "array", items: DETAIL_SCHEMA.schema },
    },
  },
};

export const DIAGNOSIS_SCHEMA: JsonSchemaSpec = {
  name: "diagnosis_explanation",
  schema: {
    type: "object",
    properties: {
      likelyCause: { type: "string" },
      explanation: { type: "string" },
      suggestions: { type: "array", items: { type: "string" } },
    },
    required: ["likelyCause", "explanation", "suggestions"],
    additionalProperties: false,
  },
};

const GRAMMAR_ROLES: ReadonlySet<string> = new Set(Object.values(GrammarRole));

/**
 * 流式分片是未校验的模型输出:role 可能不在枚举里、区间可能越界或与前一个成分重叠。
 * 渲染层要求成分有序、不重叠、在 token 界内且不能是纯标点，违反会直接抛错，所以这里逐个把关，
 * 只放行能安全画出来的。整句覆盖率仍然只能等完整响应到齐后校验。
 */
class ProvisionalComponents {
  readonly #accepted: CoreComponent[] = [];
  #lastEnd = -1;

  constructor(private readonly punctuationByToken: readonly boolean[]) {}

  /** 接受则返回累积列表，否则返回 undefined。 */
  accept(raw: Record<string, unknown>): readonly CoreComponent[] | undefined {
    const { startToken, endToken, role, translation } = raw;
    if (
      !Number.isSafeInteger(startToken) ||
      !Number.isSafeInteger(endToken) ||
      typeof role !== "string" ||
      !GRAMMAR_ROLES.has(role)
    ) {
      return undefined;
    }
    const start = startToken as number;
    const end = endToken as number;
    if (
      start < 0 ||
      end < start ||
      end >= this.punctuationByToken.length ||
      this.punctuationByToken.slice(start, end + 1).every(Boolean) ||
      start <= this.#lastEnd
    ) {
      return undefined;
    }
    this.#lastEnd = end;
    this.#accepted.push({
      startToken: start,
      endToken: end,
      role: role as GrammarRole,
      translation: typeof translation === "string" ? translation : "",
    });
    return [...this.#accepted];
  }
}

/**
 * 流式结构同样是未校验输出。渲染层要求区间在句子 token 界内、解释非空，
 * 违反会画不出来。整次详解的完整性仍只能等完整响应后由 validateDetail 判定。
 */
class ProvisionalStructures {
  readonly #accepted: DetailStructure[] = [];
  #lastEnd: number;

  constructor(
    private readonly tokenCount: number,
    private readonly focus: TokenRange,
  ) {
    this.#lastEnd = focus.startToken - 1;
  }

  accept(raw: Record<string, unknown>): readonly DetailStructure[] | undefined {
    const { startToken, endToken, role, explanation, translation } = raw;
    if (
      !Number.isSafeInteger(startToken) ||
      !Number.isSafeInteger(endToken) ||
      typeof role !== "string" ||
      role.trim().length === 0 ||
      typeof explanation !== "string" ||
      explanation.trim().length === 0
    ) {
      return undefined;
    }
    const start = startToken as number;
    const end = endToken as number;
    if (
      start < this.focus.startToken ||
      end < start ||
      end > this.focus.endToken ||
      end >= this.tokenCount ||
      start <= this.#lastEnd
    ) {
      return undefined;
    }
    this.#lastEnd = end;
    this.#accepted.push({
      startToken: start,
      endToken: end,
      role,
      explanation,
      ...(typeof translation === "string" && translation.length > 0 ? { translation } : {}),
    });
    return [...this.#accepted];
  }
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function normalizedSentenceText(sentence: SentenceInput): string {
  return sentence.text.trim().replace(/\s+/gu, " ");
}

function cancellationError(): ModelRequestError {
  return new ModelRequestError("REQUEST_CANCELLED", "解析请求已取消", false);
}

/**
 * 分块后一块失败不得连坐:兄弟块已拿到的译文要保住,失败块转成 failures。
 * SW 靠 failures 里的 AUTH_FAILED 暂停 profile,所以错误码必须原样带过去。
 */
function asModelRequestError(error: unknown): ModelRequestError {
  if (error instanceof ModelRequestError) return error;
  if (typeof error === "object" && error !== null) {
    const shape = error as Partial<ExtensionError>;
    if (typeof shape.code === "string") {
      return new ModelRequestError(
        shape.code,
        shape.message ?? "模型请求失败",
        shape.retryable === true,
      );
    }
  }
  return new ModelRequestError(
    "NETWORK_ERROR",
    error instanceof Error ? error.message : "模型请求失败",
    true,
  );
}

// Job.subset 和 Job.issues 分别限制组数和每份错误列表的长度。
const OFFICIAL_REPAIR_LIMIT = 64;

function officialRepairGroups(remaining: readonly InvalidCoreSentence[], raw: unknown) {
  const groups = groupRepairErrors(remaining, raw);
  // 每个失败句预留首组，避免前句大量重复实例挤掉后句。
  const unseen = new Set(groups.map((group) => group.sentenceId));
  const selected = [];
  for (const group of groups) {
    if (!unseen.delete(group.sentenceId) && selected.length + unseen.size >= OFFICIAL_REPAIR_LIMIT)
      continue;
    selected.push({ ...group, errors: group.errors.slice(0, OFFICIAL_REPAIR_LIMIT) });
  }
  return selected;
}

function invalidOutput(errors: readonly ValidationError[]): ModelRequestError {
  const summary = errors.map(({ path, message }) => `${path || "output"}: ${message}`).join("; ");
  return new ModelRequestError(
    "INVALID_MODEL_OUTPUT",
    `模型输出经两轮修复后仍不合格${summary.length === 0 ? "" : `：${summary}`}`,
    false,
  );
}

function rawSentences(raw: unknown): readonly unknown[] {
  return isRecord(raw) && Array.isArray(raw.sentences) ? raw.sentences : [];
}

function matchingRawSentences(raw: unknown, sentenceId: string): unknown[] {
  return rawSentences(raw).filter(
    (candidate) => isRecord(candidate) && candidate.sentenceId === sentenceId,
  );
}

function invalidRawSubset(raw: unknown, sentenceIds: ReadonlySet<string>): unknown {
  return {
    sentences: rawSentences(raw).filter(
      (candidate) =>
        isRecord(candidate) &&
        typeof candidate.sentenceId === "string" &&
        sentenceIds.has(candidate.sentenceId),
    ),
  };
}

function validateCachedCore(
  cached: unknown,
  sentence: SentenceInput,
  modelProfileId: string,
): CoreAnalysis | undefined {
  const validation = validateCoreBatch(
    {
      sentences: [
        {
          sentenceId: sentence.sentenceId,
          components: isRecord(cached) ? cached.components : undefined,
        },
      ],
    },
    [sentence],
    modelProfileId,
  );
  return validation.ok ? validation.value[0] : undefined;
}

function isMatchingFocus(value: unknown, focus: TokenRange): boolean {
  return (
    isRecord(value) && value.startToken === focus.startToken && value.endToken === focus.endToken
  );
}

function validateCachedDetail(
  cached: unknown,
  sentence: SentenceInput,
  focus: TokenRange,
  modelProfileId: string,
): DetailAnalysis | undefined {
  if (!isRecord(cached) || !isMatchingFocus(cached.focus, focus)) return undefined;
  const validation = validateDetail(
    {
      sentenceId: sentence.sentenceId,
      focus,
      structures: cached.structures,
      grammarPoints: cached.grammarPoints,
      explanation: cached.explanation,
    },
    sentence,
    focus,
    modelProfileId,
  );
  return validation.ok ? validation.value : undefined;
}

/**
 * detail 响应的**本地结构修复**:排序/裁界/去重叠/替换回显键/截超量语法点。
 * 这些都是本地可判的结构错误,模型修复轮对它们无能为力——2026-11-16 真机实测
 * deepseek-v4-pro 流式稳定输出乱序+重叠+越界的 structures,修复轮甚至更糟
 * (乱序×3 + 越界),表现为「重试永远 INVALID_MODEL_OUTPUT」。
 *
 * 保守边界:structures 非数组、或全部条目不可救时返回 undefined,照旧交给模型
 * 修复轮;构造出的对象仍要过一遍 `validateDetail`(字段级烂输出让修复轮兜),
 * 通过才采用——本函数只负责把「结构合法但顺序/边界乱」的输出救回来。
 */
function sanitizeDetailResponse(raw: unknown, input: DetailInput): unknown {
  if (!isRecord(raw) || !Array.isArray(raw.structures)) {
    return undefined;
  }
  const focus = input.focus;
  const clamped: Array<Record<string, unknown>> = [];
  for (const structure of raw.structures) {
    if (!isRecord(structure)) continue;
    const { startToken, endToken, role, explanation, translation } = structure;
    // typeof 先把 unknown 收窄成 number(Number.isInteger 的签名不做类型守卫)。
    if (typeof startToken !== "number" || typeof endToken !== "number") continue;
    if (!Number.isInteger(startToken) || !Number.isInteger(endToken)) continue;
    // 反转区间无意义;与 focus 不相交的条目(模型把冒号后文也拆进来了)直接丢。
    if (startToken > endToken) continue;
    const from = Math.max(startToken, focus.startToken);
    const to = Math.min(endToken, focus.endToken);
    if (from > to) continue;
    clamped.push({ startToken: from, endToken: to, role, explanation, translation });
  }
  if (clamped.length === 0) {
    return undefined;
  }
  clamped.sort(
    (a, b) =>
      (a.startToken as number) - (b.startToken as number) ||
      (a.endToken as number) - (b.endToken as number),
  );
  // 贪心去重叠:排序后保留每段新区间的第一条,与已保留区间重叠的丢弃。
  const disjoint: Array<Record<string, unknown>> = [];
  let previousEnd = focus.startToken - 1;
  for (const structure of clamped) {
    if ((structure.startToken as number) <= previousEnd) continue;
    disjoint.push(structure);
    previousEnd = structure.endToken as number;
  }
  if (disjoint.length === 0) {
    return undefined;
  }
  const grammarPoints = Array.isArray(raw.grammarPoints)
    ? raw.grammarPoints
        .filter(
          (point): point is string =>
            typeof point === "string" && point.trim().length > 0 && point.length <= 300,
        )
        .slice(0, 12)
    : [];
  return {
    sentenceId: input.sentence.sentenceId,
    focus: { startToken: focus.startToken, endToken: focus.endToken },
    structures: disjoint,
    grammarPoints,
    explanation: typeof raw.explanation === "string" ? raw.explanation : "",
  };
}

/** 形状门的数组分支:≤10 条、每条非空且 ≤500 字符;类型谓词让返回值免于 any[]。 */
function isSuggestionList(value: unknown): value is string[] {
  return (
    Array.isArray(value) &&
    value.length <= 10 &&
    value.every((item) => typeof item === "string" && item.trim().length > 0 && item.length <= 500)
  );
}

/** 只做形状校验（spec D4）：不进 grammar/译文门、不占 repair 配额、无第二轮。 */
export function validateDiagnosisExplanation(raw: unknown): DiagnosisExplanation {
  if (!isRecord(raw)) throw new Error("diagnosis explanation must be an object");
  const { likelyCause, explanation, suggestions } = raw;
  if (
    typeof likelyCause !== "string" ||
    likelyCause.trim().length === 0 ||
    likelyCause.length > 500
  ) {
    throw new Error("diagnosis likelyCause must be a non-empty string (≤500 chars)");
  }
  if (
    typeof explanation !== "string" ||
    explanation.trim().length === 0 ||
    explanation.length > 4000
  ) {
    throw new Error("diagnosis explanation must be a non-empty string (≤4000 chars)");
  }
  if (!isSuggestionList(suggestions)) {
    throw new Error(
      "diagnosis suggestions must be an array of non-empty strings (≤10 items, ≤500 chars each)",
    );
  }
  return { likelyCause, explanation, suggestions };
}

function correctionPrompt(input: CorrectionInput): string {
  return [
    "Reanalyze the supplied sentence using the reader's correction feedback.",
    "Keep the sentence ID and Tokens unchanged. Return core-analysis JSON only.",
    CORE_OUTPUT_SHAPE,
    `Sentence and Tokens:\n${serializeSentence(input.sentence)}`,
    `Previously verified core analysis:\n${serialize(input.core)}`,
    `Reader feedback:\n${input.feedback}`,
  ].join("\n\n");
}

function correctionRepairPrompt(
  input: CorrectionInput,
  errors: readonly ValidationError[],
  invalidJson: unknown,
): string {
  return [
    "Repair only the structure of the invalid correction analysis while preserving the entire correction context below.",
    correctionPrompt(input),
    `Validation errors:\n${serialize(errors)}`,
    `Invalid JSON:\n${serialize(invalidJson)}`,
    "Return the repaired core-analysis JSON only. Do not add sentences or change sentence IDs or Tokens.",
  ].join("\n\n");
}

function detailRepairPrompt(
  input: DetailInput,
  errors: readonly ValidationError[],
  invalidJson: unknown,
): string {
  return [
    PROMPT_FIRST_LINES.detailRepair,
    "Keep the sentence ID, Tokens, verified core analysis, and focus unchanged. Return JSON only.",
    // DETAIL_PROMPT_VERSION 7:修复轮带上完整输出模板与中文角色词表——兼容模式下
    // response_format 缺失,修复请求若不带 shape,模型只能盲猜信封。
    DETAIL_OUTPUT_SHAPE,
    `Sentence and Tokens:\n${serializeSentence(input.sentence)}`,
    `Verified core analysis:\n${serialize(input.core)}`,
    `Focus:\n${serialize(input.focus)}`,
    `Validation errors:\n${serialize(errors)}`,
    `Invalid JSON:\n${serialize(invalidJson)}`,
  ].join("\n\n");
}

function sentenceDetailsRepairPrompt(
  input: SentenceDetailsInput,
  focuses: readonly TokenRange[],
  errors: readonly ValidationError[],
  invalidJson: unknown,
): string {
  return [
    "Repair only the structure of the invalid sentence-details JSON so every requested focus has one valid entry.",
    "Keep the sentence ID, Tokens, verified core analysis, and focus ranges unchanged. Return JSON only.",
    SENTENCE_DETAILS_OUTPUT_SHAPE,
    `Sentence and Tokens:\n${serializeSentence(input.sentence)}`,
    `Verified core analysis:\n${serialize(input.core)}`,
    `Validation errors:\n${serialize(errors)}`,
    `Invalid JSON:\n${serialize(invalidJson)}`,
    `Requested focus ranges:\n${serialize(focuses)}`,
  ].join("\n\n");
}

function prompt(content: string): ChatMessage[] {
  return [{ role: "user", content }];
}

type ModelSubmission = Submission | readonly ChatMessage[];

// 一次分析链独享回执，不能在并行块、不同纠错之间共享。官方只构造白名单 Job。
class ModelTasks {
  private originalRequestId?: string;
  private previous?: Receipt;
  private readonly record = (receipt: Receipt) => {
    this.originalRequestId ??= receipt.requestId;
    this.previous = receipt;
  };

  constructor(readonly managed: boolean) {}

  private parent() {
    if (!this.previous || !this.originalRequestId) throw cancellationError();
    return {
      originalRequestId: this.originalRequestId,
      previousRequestId: this.previous.requestId,
      raw: this.previous.text,
    };
  }

  core(sentences: SentenceInput[]): ModelSubmission {
    return this.managed
      ? { job: { task: "core", payload: { sentences } }, record: this.record }
      : prompt(buildCorePrompt(sentences));
  }

  repairCore(
    sentences: SentenceInput[],
    remaining: InvalidCoreSentence[],
    raw: unknown,
  ): ModelSubmission {
    if (this.managed)
      return {
        job: {
          task: "repair",
          payload: { ...this.parent(), sentences, groups: officialRepairGroups(remaining, raw) },
        },
        record: this.record,
      };
    const failed = remaining.map(({ sentence }) => sentence);
    return prompt(
      buildRepairPrompt(
        failed,
        groupRepairErrors(remaining, raw),
        invalidRawSubset(raw, new Set(failed.map((s) => s.sentenceId))),
      ),
    );
  }

  detail(input: DetailInput): ModelSubmission {
    return this.managed
      ? { job: { task: "detail", payload: { ...verified(input), focus: input.focus } } }
      : prompt(buildDetailPrompt(input.sentence, input.core, input.focus));
  }

  sentenceDetails(input: SentenceDetailsInput, focuses: TokenRange[]): ModelSubmission {
    return this.managed
      ? { job: { task: "sentence-details", payload: { ...verified(input), focuses } } }
      : prompt(buildSentenceDetailsPrompt(input.sentence, input.core, focuses));
  }

  // 官方没有详解修复任务，不能改发新的计费请求。
  repairDetail(input: DetailInput, errors: ValidationError[], raw: unknown) {
    return this.managed ? undefined : prompt(detailRepairPrompt(input, errors, raw));
  }

  repairSentenceDetails(
    input: SentenceDetailsInput,
    focuses: TokenRange[],
    errors: ValidationError[],
    raw: unknown,
  ) {
    return this.managed
      ? undefined
      : prompt(sentenceDetailsRepairPrompt(input, focuses, errors, raw));
  }

  correction(input: CorrectionInput): ModelSubmission {
    return this.managed
      ? {
          job: { task: "correction", payload: { ...verified(input), feedback: input.feedback } },
          record: this.record,
        }
      : prompt(correctionPrompt(input));
  }

  repairCorrection(
    input: CorrectionInput,
    errors: ValidationError[],
    raw: unknown,
  ): ModelSubmission {
    if (!this.managed) return prompt(correctionRepairPrompt(input, errors, raw));
    const correction = { ...verified(input), feedback: input.feedback };
    return {
      job: {
        task: "repair",
        payload: { correction, ...this.parent(), errors: errors.slice(0, OFFICIAL_REPAIR_LIMIT) },
      },
    };
  }

  diagnosis(input: DiagnosisInput) {
    if (this.managed) throw cancellationError();
    return prompt(buildDiagnosisPrompt(input.diagnosis));
  }

  chat({ context, history, question }: ChatInput): ModelSubmission {
    return this.managed
      ? {
          job: {
            task: "chat",
            payload: {
              ...verified(context),
              surroundings: context.surroundings,
              history,
              question,
            },
          },
        }
      : prompt(buildChatPrompt({ context, history, question }));
  }
}

export class CachedAnalysisService implements AnalysisService {
  private modelTasks() {
    return new ModelTasks(!!this.options.official);
  }
  private readonly now: () => number;

  constructor(private readonly options: CachedAnalysisServiceOptions) {
    this.now = options.now ?? Date.now;
  }

  async analyzeCore(input: CoreBatchInput, signal: AbortSignal): Promise<CoreBatchOutcome> {
    if (signal.aborted) throw cancellationError();
    const keyedSentences = await Promise.all(
      input.sentences.map(async (sentence) => ({
        sentence,
        key: await this.coreKey(sentence),
      })),
    );
    const cached =
      input.bypassCache === true
        ? keyedSentences.map(() => undefined)
        : await Promise.all(
            keyedSentences.map(({ key }) => this.options.cache.getCore<unknown>(key)),
          );
    if (signal.aborted) throw cancellationError();

    const resultsById = new Map<string, CoreAnalysis>();
    const missing: Array<{ sentence: SentenceInput; key: string }> = [];
    keyedSentences.forEach((entry, index) => {
      const value = validateCachedCore(cached[index], entry.sentence, input.profile.id);
      if (value === undefined) missing.push(entry);
      else resultsById.set(entry.sentence.sentenceId, value);
    });
    if (missing.length === 0) {
      return {
        result: input.sentences.map(({ sentenceId }) => resultsById.get(sentenceId)!),
        failures: [],
        cacheHit: true,
      };
    }

    const perRequest = this.options.official
      ? MAX_SENTENCES_PER_REQUEST
      : sentencesPerRequest(input.profile.baseUrl);
    const chunks: Array<typeof missing> = [];
    for (let index = 0; index < missing.length; index += perRequest) {
      chunks.push(missing.slice(index, index + perRequest));
    }
    const settled = await Promise.allSettled(
      chunks.map((chunk) => this.analyzeCoreChunk(input, chunk, signal)),
    );
    if (this.options.official) {
      for (const part of settled) {
        if (
          part.status === "rejected" &&
          asModelRequestError(part.reason).code === "REQUEST_CANCELLED"
        )
          throw part.reason;
      }
      if (signal.aborted || this.options.generation?.aborted) throw cancellationError();
    }
    // 每块都失败时按原样抛出首个原因:单块(绝大多数)场景与分块前的行为完全一致。
    const firstRejection = settled.find((outcome) => outcome.status === "rejected");
    if (
      (!this.options.official || resultsById.size === 0) &&
      firstRejection?.status === "rejected" &&
      !settled.some(({ status }) => status === "fulfilled")
    ) {
      throw firstRejection.reason;
    }

    const failuresById = new Map<string, AnalysisFailure>();
    settled.forEach((outcome, index) => {
      if (outcome.status === "fulfilled") {
        outcome.value.valid.forEach((analysis) => resultsById.set(analysis.sentenceId, analysis));
        for (const { sentence, errors } of outcome.value.invalid) {
          failuresById.set(sentence.sentenceId, {
            sentenceId: sentence.sentenceId,
            error: outcome.value.repairError ?? invalidOutput(errors),
          });
        }
        return;
      }
      const error = asModelRequestError(outcome.reason);
      for (const { sentence } of chunks[index]!) {
        failuresById.set(sentence.sentenceId, { sentenceId: sentence.sentenceId, error });
      }
    });
    return {
      result: input.sentences.flatMap(({ sentenceId }) => {
        const result = resultsById.get(sentenceId);
        return result === undefined ? [] : [result];
      }),
      failures: input.sentences.flatMap(({ sentenceId }) => {
        const failure = failuresById.get(sentenceId);
        return failure === undefined ? [] : [failure];
      }),
      cacheHit: false,
    };
  }

  /** 一块的首轮 + 至多两次修复;每轮只携带仍失败的句子，块之间互不影响。 */
  private async analyzeCoreChunk(
    input: CoreBatchInput,
    chunk: readonly { sentence: SentenceInput; key: string }[],
    signal: AbortSignal,
  ): Promise<{
    valid: CoreAnalysis[];
    invalid: InvalidCoreSentence[];
    repairError?: ModelRequestError;
  }> {
    const priority = input.priority ?? "visible-core";
    const chunkKey = chunk.map(({ key }) => key).join(":");
    let previousBatch = chunk.map(({ sentence }) => sentence);
    const tasks = this.modelTasks();
    let firstRaw: unknown;
    try {
      firstRaw = await this.requestModel(
        input.profile,
        input.documentId,
        priority,
        chunkKey,
        chunk.length,
        tasks.core(previousBatch),
        CORE_SCHEMA,
        signal,
        false,
        this.streamHandler(input, chunk),
      );
    } catch (error) {
      // 首轮输出连救都救不回来(不是 JSON、或一个完整值都没有)时，别把整块判死:
      // 当成「这一批全无效」交给修复轮再要一次。网络/鉴权/超时/取消照旧上抛——
      // 那类失败重发一次也是白发,且 AUTH_FAILED 必须原样传到 SW 去暂停 profile。
      if (tasks.managed || asModelRequestError(error).code !== "INVALID_MODEL_OUTPUT") throw error;
      firstRaw = { sentences: [] };
    }
    const firstPass = await this.validateAndCacheCore(input.profile, chunk, firstRaw);
    const valid = [...firstPass.valid];

    let remaining = firstPass.invalid;
    let invalidRaw = firstRaw;
    const keysById = new Map(chunk.map(({ sentence, key }) => [sentence.sentenceId, key]));
    for (let repairRound = 1; repairRound <= 2 && remaining.length > 0; repairRound += 1) {
      let repairRaw: unknown;
      try {
        repairRaw = await this.requestModel(
          input.profile,
          input.documentId,
          priority,
          `${chunkKey}:repair:${repairRound}`,
          remaining.length,
          tasks.repairCore(previousBatch, remaining, invalidRaw),
          CORE_SCHEMA,
          signal,
          true,
        );
      } catch (error) {
        const repairError = asModelRequestError(error);
        // 官方请求失败没有新回执，不能复用旧父请求再发一轮。
        if (this.options.official) {
          if (!valid.length || repairError.code === "REQUEST_CANCELLED") throw error;
          return { valid, invalid: remaining, repairError };
        }
        if (repairError.code !== "INVALID_MODEL_OUTPUT") throw error;
        repairRaw = { sentences: [] };
      }
      const repairEntries = remaining.map(({ sentence }) => ({
        sentence,
        key: keysById.get(sentence.sentenceId)!,
      }));
      const repaired = await this.validateAndCacheCore(input.profile, repairEntries, repairRaw);
      valid.push(...repaired.valid);
      previousBatch = remaining.map(({ sentence }) => sentence);
      remaining = repaired.invalid;
      invalidRaw = repairRaw;
    }
    return { valid, invalid: remaining };
  }

  /** 无 sink 或适配器不支持详解流式时返回 undefined，requestModel 便退回缓冲路径。 */
  private detailStreamHandler(
    input: DetailInput,
  ): ((structure: Record<string, unknown>) => void) | undefined {
    const sink = input.onStreamedStructure;
    if (sink === undefined || this.options.adapter.completeDetailStreaming === undefined) {
      return undefined;
    }
    const provisional = new ProvisionalStructures(input.sentence.tokens.length, input.focus);
    return (structure) => {
      const accepted = provisional.accept(structure);
      if (accepted !== undefined) sink(input.sentence.sentenceId, input.focus, accepted);
    };
  }

  /** 无 sink 或适配器不支持流式时返回 undefined，requestModel 便退回缓冲路径。 */
  private streamHandler(
    input: CoreBatchInput,
    chunk: readonly { sentence: SentenceInput; key: string }[],
  ): ((streamed: StreamedComponent) => void) | undefined {
    const sink = input.onStreamedComponent;
    if (sink === undefined || this.options.adapter.completeJsonStreaming === undefined) {
      return undefined;
    }
    const provisional = new Map<string, ProvisionalComponents>(
      chunk.map(({ sentence }) => [
        sentence.sentenceId,
        new ProvisionalComponents(sentence.tokens.map((token) => token.punctuation)),
      ]),
    );
    return ({ sentenceId, component }) => {
      const accepted = provisional.get(sentenceId)?.accept(component);
      if (accepted !== undefined) sink(sentenceId, accepted);
    };
  }

  async analyzeDetail(input: DetailInput, signal: AbortSignal): Promise<DetailOutcome> {
    if (signal.aborted) throw cancellationError();
    const key = await this.detailKey(input);
    const cached = validateCachedDetail(
      await this.options.cache.getDetail<unknown>(key),
      input.sentence,
      input.focus,
      input.profile.id,
    );
    if (signal.aborted) throw cancellationError();
    if (cached !== undefined) return { result: cached, cacheHit: true };

    const raw = await this.requestModel(
      input.profile,
      input.documentId,
      "detail-click",
      key,
      1,
      this.modelTasks().detail(input),
      DETAIL_SCHEMA,
      signal,
      false,
      undefined,
      this.detailStreamHandler(input),
    );
    let validation = validateDetail(raw, input.sentence, input.focus, input.profile.id);
    if (!validation.ok) {
      const sanitized = sanitizeDetailResponse(raw, input);
      if (sanitized !== undefined) {
        validation = validateDetail(sanitized, input.sentence, input.focus, input.profile.id);
      }
    }
    if (!validation.ok) {
      const repair = this.modelTasks().repairDetail(input, validation.errors, raw);
      if (!repair) throw invalidOutput(validation.errors);
      const repairRaw = await this.requestModel(
        input.profile,
        input.documentId,
        "detail-click",
        `${key}:repair`,
        1,
        repair,
        DETAIL_SCHEMA,
        signal,
        true,
      );
      validation = validateDetail(repairRaw, input.sentence, input.focus, input.profile.id);
    }
    if (!validation.ok) throw invalidOutput(validation.errors);
    await this.options.cache.putDetail(key, input.profile.id, validation.value);
    return { result: validation.value, cacheHit: false };
  }

  async lookupCore(sentences: readonly SentenceInput[]): Promise<CoreAnalysis[]> {
    const cached = await Promise.all(
      sentences.map(async (sentence) => ({
        sentence,
        value: await this.options.cache.getCore<unknown>(await this.coreKey(sentence)),
      })),
    );
    return cached.flatMap(({ sentence, value }) => {
      const analysis = validateCachedCore(value, sentence, CACHE_ONLY_PROFILE_ID);
      return analysis === undefined ? [] : [analysis];
    });
  }

  async lookupDetail(input: DetailLookupInput): Promise<DetailAnalysis | undefined> {
    const key = await this.detailKey(input);
    return validateCachedDetail(
      await this.options.cache.getDetail<unknown>(key),
      input.sentence,
      input.focus,
      CACHE_ONLY_PROFILE_ID,
    );
  }

  async analyzeSentenceDetails(
    input: SentenceDetailsInput,
    signal: AbortSignal,
  ): Promise<SentenceDetailsOutcome> {
    if (signal.aborted) throw cancellationError();
    const targets = await Promise.all(
      input.core.components.map(async (component) => {
        const focus = { startToken: component.startToken, endToken: component.endToken };
        const key = await this.detailKey({ sentence: input.sentence, focus });
        const cached = validateCachedDetail(
          await this.options.cache.getDetail<unknown>(key),
          input.sentence,
          focus,
          input.profile.id,
        );
        return { focus, key, cached };
      }),
    );
    if (signal.aborted) throw cancellationError();
    let missing: { focus: TokenRange; key: string }[] = targets.filter(
      ({ cached }) => cached === undefined,
    );
    let succeeded = targets.length - missing.length;
    if (missing.length === 0) return { succeeded, failed: 0 };

    const cacheKey = `${missing.map(({ key }) => key).join(":")}:sentence-details`;
    const raw = await this.requestModel(
      input.profile,
      input.documentId,
      "prefetch-detail",
      cacheKey,
      1,
      this.modelTasks().sentenceDetails(
        input,
        missing.map(({ focus }) => focus),
      ),
      SENTENCE_DETAILS_SCHEMA,
      signal,
    );
    const firstPass = await this.validateAndCacheDetails(input, missing, raw);
    succeeded += firstPass.valid;
    missing = firstPass.invalid;
    if (missing.length > 0) {
      const repair = this.modelTasks().repairSentenceDetails(
        input,
        missing.map(({ focus }) => focus),
        firstPass.errors,
        raw,
      );
      if (!repair) return { succeeded, failed: missing.length };
      const repairRaw = await this.requestModel(
        input.profile,
        input.documentId,
        "prefetch-detail",
        `${cacheKey}:repair`,
        1,
        repair,
        SENTENCE_DETAILS_SCHEMA,
        signal,
        true,
      );
      const secondPass = await this.validateAndCacheDetails(input, missing, repairRaw);
      succeeded += secondPass.valid;
      missing = secondPass.invalid;
    }
    return { succeeded, failed: missing.length };
  }

  /** 逐 focus 从原始响应里捞对应条目、校验并写缓存;返回合格数与失败目标。 */
  private async validateAndCacheDetails(
    input: SentenceDetailsInput,
    targets: readonly { focus: TokenRange; key: string }[],
    raw: unknown,
  ): Promise<{
    valid: number;
    invalid: { focus: TokenRange; key: string }[];
    errors: ValidationError[];
  }> {
    const rawDetails =
      isRecord(raw) && Array.isArray(raw.details) ? (raw.details as unknown[]) : [];
    let valid = 0;
    const invalid: { focus: TokenRange; key: string }[] = [];
    const errors: ValidationError[] = [];
    for (const target of targets) {
      const candidate = rawDetails.find(
        (item) => isRecord(item) && isMatchingFocus(item.focus, target.focus),
      );
      const validation =
        candidate === undefined
          ? undefined
          : validateDetail(candidate, input.sentence, target.focus, input.profile.id);
      if (validation !== undefined && validation.ok) {
        await this.options.cache.putDetail(target.key, input.profile.id, validation.value);
        valid += 1;
        continue;
      }
      invalid.push(target);
      if (validation !== undefined) errors.push(...validation.errors);
      else
        errors.push({
          path: `details[focus ${target.focus.startToken}-${target.focus.endToken}]`,
          message: "missing entry for requested focus",
        });
    }
    return { valid, invalid, errors };
  }

  async reanalyzeWithFeedback(input: CorrectionInput, signal: AbortSignal): Promise<CoreOutcome> {
    if (signal.aborted) throw cancellationError();
    const key = await this.correctionKey(input);
    const cached = validateCachedCore(
      await this.options.cache.getCorrection<unknown>(key),
      input.sentence,
      input.profile.id,
    );
    if (signal.aborted) throw cancellationError();
    if (cached !== undefined) return { result: cached, cacheHit: true };

    const tasks = this.modelTasks();
    const raw = await this.requestModel(
      input.profile,
      input.documentId,
      "user-retry",
      key,
      1,
      tasks.correction(input),
      CORE_SCHEMA,
      signal,
    );
    let validation = validateCoreBatch(raw, [input.sentence], input.profile.id);
    if (!validation.ok) {
      const repairRaw = await this.requestModel(
        input.profile,
        input.documentId,
        "user-retry",
        `${key}:repair`,
        1,
        tasks.repairCorrection(input, validation.errors, raw),
        CORE_SCHEMA,
        signal,
        true,
      );
      validation = validateCoreBatch(repairRaw, [input.sentence], input.profile.id);
    }
    if (!validation.ok) throw invalidOutput(validation.errors);
    const result = validation.value[0]!;
    await this.options.cache.putCorrection(key, input.profile.id, result);
    return { result, cacheHit: false };
  }

  async explainDiagnosis(
    input: DiagnosisInput,
    signal: AbortSignal,
  ): Promise<DiagnosisExplanation> {
    if (signal.aborted) throw cancellationError();
    const raw = await this.requestModel(
      input.profile,
      // abort 隔离后缀：requestModel 的 abort 监听会 cancelDocument(documentId)，
      // 诊断绝不能连坐取消该页正在跑的 core 请求（spec D3/重要7）。
      `${input.documentId}:diagnosis`,
      "detail-click",
      `diagnosis:${input.diagnosis.target.selectorPath}:${input.diagnosis.capturedAt}`,
      1,
      this.modelTasks().diagnosis(input),
      DIAGNOSIS_SCHEMA,
      signal,
    );
    // 单轮、不修复、不写任何缓存:诊断解释只做形状校验(spec D4)。
    return validateDiagnosisExplanation(raw);
  }

  /**
   * 追问对话:不查/不写缓存、无修复轮(自由文本,无 schema 校验);错误原样上抛
   * (AUTH_FAILED 等照既有 pauseProfile 语义由 SW 处理)。onStreamedText 每次回调
   * 给的都是截至目前的完整回答——与 CORE_STREAM/DETAIL_STREAM 的整段重画约定一致,
   * 调度器对可重试错误静默重跑后重试天然无害。
   */
  async chat(input: ChatInput, signal: AbortSignal): Promise<ChatOutcome> {
    if (signal.aborted) throw cancellationError();
    const answer = await this.requestModel(
      input.profile,
      // abort 隔离后缀(:diagnosis 先例):chat 的取消绝不连坐该页在跑的 core/detail。
      `${input.documentId}:chat`,
      "detail-click",
      `${input.conversationId}:${await cacheKeyOf(input.question)}`,
      1,
      this.modelTasks().chat(input),
      undefined,
      signal,
      false,
      undefined,
      undefined,
      input.onStreamedText,
    );
    return { answer: answer as string };
  }

  private async validateAndCacheCore(
    profile: ModelProfile,
    entries: readonly { sentence: SentenceInput; key: string }[],
    raw: unknown,
  ): Promise<{ valid: CoreAnalysis[]; invalid: InvalidCoreSentence[] }> {
    const valid: CoreAnalysis[] = [];
    const invalid: InvalidCoreSentence[] = [];
    for (const { sentence, key } of entries) {
      const validation = validateCoreBatch(
        { sentences: matchingRawSentences(raw, sentence.sentenceId) },
        [sentence],
        profile.id,
      );
      if (validation.ok) {
        const analysis = validation.value[0]!;
        valid.push(analysis);
        await this.options.cache.putCore(key, profile.id, analysis);
      } else {
        invalid.push({ sentence, errors: validation.errors });
      }
    }
    return { valid, invalid };
  }

  private async requestModel(
    profile: ModelProfile,
    documentId: string,
    priority: SchedulerPriority,
    cacheKey: string,
    sentenceCount: number,
    submission: ModelSubmission,
    // schema 默认 undefined 即纯文本请求(chat):自由文本不进 JSON 路径。
    schema: JsonSchemaSpec | undefined = undefined,
    signal: AbortSignal,
    jumpQueue = false,
    onComponent?: (streamed: StreamedComponent) => void,
    onStructure?: (structure: Record<string, unknown>) => void,
    onText?: (text: string) => void,
  ): Promise<unknown> {
    if (signal.aborted) throw cancellationError();
    if (this.options.generation) signal = AbortSignal.any([signal, this.options.generation]);
    if (signal.aborted) throw cancellationError();
    const messages = "job" in submission ? [] : submission;
    const work: AnalysisModelWork = {
      profile,
      messages,
      schema,
      requestedAt: this.now(),
      run: (schedulerSignal) => {
        if ("job" in submission) {
          const core = new CoreStreamParser();
          const requestSignal = AbortSignal.any([signal, schedulerSignal]);
          let detail = onStructure ? new DetailStreamParser() : undefined;
          let answer = "";
          return this.options.official!.execute(
            submission.job,
            requestSignal,
            (delta) => {
              if (onComponent) for (const part of core.push(delta)) onComponent(part);
              if (detail && onStructure) {
                try {
                  for (const part of detail.push(delta)) onStructure(part);
                } catch (error) {
                  if (requestSignal.aborted || error instanceof ModelRequestError) throw error;
                  if (error instanceof Error && error.name === "AbortError")
                    throw cancellationError();
                  // 预览失败只停本轮预览；继续接收完整回执，交给 validateDetail。
                  detail = undefined;
                }
              }
              if (onText) {
                answer += delta;
                onText(answer);
              }
            },
            !!(onComponent || onStructure || onText),
          );
        }
        if (this.options.official) throw cancellationError();
        if (onComponent !== undefined) {
          return this.options.adapter.completeJsonStreaming!(
            profile,
            messages,
            schema!,
            schedulerSignal,
            onComponent,
          );
        }
        if (onStructure !== undefined) {
          return this.options.adapter.completeDetailStreaming!(
            profile,
            messages,
            schema!,
            schedulerSignal,
            onStructure,
          );
        }
        if (schema === undefined) {
          // 纯文本请求(chat):有 sink 且适配器带文本流式端口时走流式——内部累积
          // 增量后回调全量;否则整段缓冲。
          if (onText !== undefined && this.options.adapter.completeTextStreaming !== undefined) {
            let accumulated = "";
            return this.options.adapter.completeTextStreaming(
              profile,
              messages,
              schedulerSignal,
              (chunk) => {
                accumulated += chunk;
                onText(accumulated);
              },
            );
          }
          return this.options.adapter.completeText!(profile, messages, schedulerSignal);
        }
        return this.options.adapter.completeJson(profile, messages, schema, schedulerSignal);
      },
    };
    const onAbort = () => this.options.scheduler.cancelDocument(documentId);
    signal.addEventListener("abort", onAbort, { once: true });
    try {
      // Different sentence IDs or parent receipts must not share an in-flight response.
      const scheduledKey =
        "job" in submission
          ? `${cacheKey}:${await cacheKeyOf(JSON.stringify(submission.job))}`
          : cacheKey;
      if (signal.aborted) throw cancellationError();
      const result = await this.options.scheduler.schedule({
        cacheKey: scheduledKey,
        documentId,
        priority,
        sentenceCount,
        input: work,
        ...(jumpQueue ? { jumpQueue: true as const } : {}),
      });
      if (signal.aborted) throw cancellationError();
      if (!("job" in submission)) return result;
      const receipt = result as Receipt;
      submission.record?.(receipt);
      if (submission.job.task === "chat") return receipt.text;
      try {
        return JSON.parse(receipt.text) as unknown;
      } catch {
        return null;
      }
    } finally {
      signal.removeEventListener("abort", onAbort);
    }
  }

  private coreKey(sentence: SentenceInput): Promise<string> {
    return createCoreCacheKey({
      normalizedSentence: normalizedSentenceText(sentence),
      schemaVersion: CORE_SCHEMA_VERSION,
      promptVersion: CORE_PROMPT_VERSION,
    });
  }

  private detailKey(input: { sentence: SentenceInput; focus: TokenRange }): Promise<string> {
    return createCoreCacheKey({
      normalizedSentence: normalizedSentenceText(input.sentence),
      schemaVersion: CORE_SCHEMA_VERSION,
      promptVersion: DETAIL_PROMPT_VERSION,
      focus: input.focus,
    });
  }

  private correctionKey(input: CorrectionInput): Promise<string> {
    return createCorrectionCacheKey({
      normalizedSentence: normalizedSentenceText(input.sentence),
      schemaVersion: CORE_SCHEMA_VERSION,
      promptVersion: CORE_PROMPT_VERSION,
      pageUrl: input.pageUrl,
      sentenceInstanceId: input.sentenceInstanceId,
      correctionContext: input.feedback,
    });
  }
}
