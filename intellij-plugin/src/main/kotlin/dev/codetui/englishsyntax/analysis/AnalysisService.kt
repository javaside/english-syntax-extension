package dev.codetui.englishsyntax.analysis

import dev.codetui.englishsyntax.cache.AnalysisCache
import dev.codetui.englishsyntax.cache.CacheStore
import dev.codetui.englishsyntax.cache.CoreCacheKeyInput
import dev.codetui.englishsyntax.cache.createCoreCacheKey
import dev.codetui.englishsyntax.domain.ContractVersions
import dev.codetui.englishsyntax.domain.CoreAnalysis
import dev.codetui.englishsyntax.domain.CoreComponent
import dev.codetui.englishsyntax.domain.DetailAnalysis
import dev.codetui.englishsyntax.domain.DetailStructure
import dev.codetui.englishsyntax.domain.ErrorCode
import dev.codetui.englishsyntax.domain.ExtensionFailure
import dev.codetui.englishsyntax.domain.GrammarRole
import dev.codetui.englishsyntax.domain.SentenceInput
import dev.codetui.englishsyntax.domain.TokenRange
import dev.codetui.englishsyntax.domain.ValidationError
import dev.codetui.englishsyntax.language.ValidationResult
import dev.codetui.englishsyntax.language.validateCoreBatch
import dev.codetui.englishsyntax.language.validateDetail
import dev.codetui.englishsyntax.model.OfficialClient
import dev.codetui.englishsyntax.model.OfficialResult
import dev.codetui.englishsyntax.model.Job
import dev.codetui.englishsyntax.model.CoreStreamParser
import dev.codetui.englishsyntax.model.DetailStreamParser
import dev.codetui.englishsyntax.model.boundedErrors
import dev.codetui.englishsyntax.model.boundedGroups
import dev.codetui.englishsyntax.model.verified
import dev.codetui.englishsyntax.model.repairJob
import kotlinx.serialization.json.encodeToJsonElement
import dev.codetui.englishsyntax.model.ChatMessage
import dev.codetui.englishsyntax.model.ChatSurroundings
import dev.codetui.englishsyntax.model.ChatTurn
import dev.codetui.englishsyntax.model.DETAIL_OUTPUT_SHAPE
import dev.codetui.englishsyntax.model.JsonSchemaSpec
import dev.codetui.englishsyntax.model.OpenAiCompatibleClient
import dev.codetui.englishsyntax.model.StreamedComponent
import dev.codetui.englishsyntax.model.buildChatPrompt
import dev.codetui.englishsyntax.model.buildCorePrompt
import dev.codetui.englishsyntax.model.buildCorrectionPrompt
import dev.codetui.englishsyntax.model.buildCorrectionPromptRepair
import dev.codetui.englishsyntax.model.buildDetailPrompt
import dev.codetui.englishsyntax.model.buildRepairPrompt
import dev.codetui.englishsyntax.model.isLoopbackBaseUrl
import dev.codetui.englishsyntax.model.redactSecrets
import dev.codetui.englishsyntax.model.serialize
import dev.codetui.englishsyntax.model.serializeSentence
import dev.codetui.englishsyntax.model.toJsonElement
import dev.codetui.englishsyntax.scheduler.RequestScheduler
import dev.codetui.englishsyntax.scheduler.ScheduledRequest
import dev.codetui.englishsyntax.scheduler.SchedulerPriority
import dev.codetui.englishsyntax.settings.ModelProfile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.security.MessageDigest

data class AnalysisFailure(
  val sentenceId: String,
  val error: ExtensionFailure,
)

data class CoreBatchOutcome(
  val result: List<CoreAnalysis>,
  val failures: List<AnalysisFailure>,
  val cacheHit: Boolean,
)

data class DetailOutcome(
  val result: DetailAnalysis,
  val cacheHit: Boolean,
)

/** 累积上报某句已接受的暂定成分；每次给的都是完整列表，渲染端整句重画即可。 */
fun interface StreamedComponentSink {
  fun accept(sentenceId: String, components: List<CoreComponent>)
}

/** 累积上报本次详解已完成的结构；每次给的都是完整列表。 */
fun interface StreamedStructureSink {
  fun accept(sentenceId: String, focus: TokenRange, structures: List<DetailStructure>)
}

/** 追问对话的流式文本：每次回调给的都是截至目前的完整回答，渲染端整体替换即可。 */
fun interface StreamedTextSink {
  fun onText(textSoFar: String)
}

/**
 * 会话层依赖的分析服务端口（便于测试用假实现替换具体类）。
 */
interface AnalysisServicePort {
  suspend fun analyzeCore(
    profile: ModelProfile,
    documentId: String,
    sentences: List<SentenceInput>,
    priority: SchedulerPriority = SchedulerPriority.ACTIVE_VISIBLE_CORE,
    bypassCache: Boolean = false,
    onStreamedComponent: StreamedComponentSink? = null,
  ): CoreBatchOutcome

  suspend fun lookupCore(sentences: List<SentenceInput>): List<CoreAnalysis>

  suspend fun analyzeDetail(
    profile: ModelProfile,
    documentId: String,
    sentence: SentenceInput,
    core: CoreAnalysis,
    focus: TokenRange,
    onStreamedStructure: StreamedStructureSink? = null,
  ): DetailOutcome

  suspend fun lookupDetail(sentence: SentenceInput, focus: TokenRange): DetailAnalysis?

  /**
   * 追问对话一轮：返回最终全文。无缓存、无修复轮；文本在回调与返回前都已过脱敏。
   * 上下文（句子 + 已核实 core + 可选邻段 surroundings）由调用方取好传入，sentenceId
   * 不进签名。surroundings 为 null 时提示词骨架段以 `none` 占位（与 Chrome 同形）。
   */
  suspend fun chat(
    profile: ModelProfile,
    documentId: String,
    conversationId: String,
    input: SentenceInput,
    core: CoreAnalysis,
    surroundings: ChatSurroundings?,
    history: List<ChatTurn>,
    question: String,
    onStreamedText: StreamedTextSink? = null,
  ): String

  /**
   * 纠正反馈（F2）：克隆 Chrome `reanalyzeWithFeedback`——单句、首轮 + **至多一轮修复**
   * （修复 prompt 收平铺 errors，无 RepairErrorGroup 分组）、USER_RETRY 档。相对 Chrome
   * 刻意去掉 correction 缓存读写（spec F2 裁决：SQLite 无 correction 槽位，纠正是一次性
   * 探索输入）。失败抛 [ExtensionFailure]（消息已按 profile 密钥在边界脱敏）。
   */
  suspend fun analyzeWithFeedback(
    profile: ModelProfile,
    documentId: String,
    input: SentenceInput,
    core: CoreAnalysis,
    feedback: String,
  ): CoreAnalysis

  suspend fun cancelDocument(documentId: String)
}

/**
 * 核心编排：查缓存 → 按端点分块 → Prompt → 调度 → 校验 → 至多两轮 core 修复 → 写缓存。
 * 与 Chrome 端 `analysis-service.ts` 同一骨架。
 */
class AnalysisService(
  private val client: OpenAiCompatibleClient,
  private val cache: AnalysisCache,
  private val scheduler: RequestScheduler,
  private val loopbackDetector: (String) -> Boolean = ::isLoopbackBaseUrl,
  private val official: OfficialClient? = null,
  private val current: () -> Boolean = { true },
  private val commit: suspend (suspend () -> Unit) -> Unit = { it() },
) : AnalysisServicePort {
  // Official keys identify text, not the transient Markdown block ID. Always revalidate after rebinding.
  private fun rebind(raw: JsonObject, sentence: SentenceInput) = if (official == null) raw else
    JsonObject(raw + ("sentenceId" to JsonPrimitive(sentence.sentenceId)))

  private fun guard() {
    if (!current()) throw kotlinx.coroutines.CancellationException("service changed")
  }

  private suspend fun secrets(profile: ModelProfile) = if (official == null) client.secretsFor(profile) else emptyList()

  private val coreSchema = JsonSchemaSpec(
    name = "core_analysis",
    schema = buildJsonObject {
      put("type", "object")
      put("additionalProperties", false)
      putJsonArray("required") { add("sentences") }
      put("properties", buildJsonObject {
        put("sentences", buildJsonObject {
          put("type", "array")
          put("items", buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            putJsonArray("required") { add("sentenceId"); add("components") }
            put("properties", buildJsonObject {
              put("sentenceId", buildJsonObject { put("type", "string") })
              put("components", buildJsonObject {
                put("type", "array")
                put("minItems", 1)
                put("items", buildJsonObject {
                  put("type", "object")
                  put("additionalProperties", false)
                  putJsonArray("required") {
                    add("startToken"); add("endToken"); add("role"); add("translation")
                  }
                  put("properties", buildJsonObject {
                    put("startToken", buildJsonObject { put("type", "integer"); put("minimum", 0) })
                    put("endToken", buildJsonObject { put("type", "integer"); put("minimum", 0) })
                    put("role", buildJsonObject {
                      put("type", "string")
                      put("enum", buildJsonArray { GrammarRole.entries.forEach { add(JsonPrimitive(it.name)) } })
                    })
                    put("translation", buildJsonObject { put("type", "string"); put("minLength", 1) })
                  })
                })
              })
            })
          })
        })
      })
    },
  )

  private val detailSchema = JsonSchemaSpec(
    name = "detail_analysis",
    schema = buildJsonObject {
      put("type", "object")
      put("additionalProperties", false)
      putJsonArray("required") {
        add("sentenceId"); add("focus"); add("structures"); add("grammarPoints"); add("explanation")
      }
      put("properties", buildJsonObject {
        put("sentenceId", buildJsonObject { put("type", "string") })
        put("focus", buildJsonObject {
          put("type", "object")
          put("additionalProperties", false)
          putJsonArray("required") { add("startToken"); add("endToken") }
          put("properties", buildJsonObject {
            put("startToken", buildJsonObject { put("type", "integer"); put("minimum", 0) })
            put("endToken", buildJsonObject { put("type", "integer"); put("minimum", 0) })
          })
        })
        put("structures", buildJsonObject {
          put("type", "array")
          put("items", buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            putJsonArray("required") { add("startToken"); add("endToken"); add("role"); add("explanation") }
            put("properties", buildJsonObject {
              put("startToken", buildJsonObject { put("type", "integer"); put("minimum", 0) })
              put("endToken", buildJsonObject { put("type", "integer"); put("minimum", 0) })
              put("role", buildJsonObject { put("type", "string"); put("minLength", 1) })
              put("explanation", buildJsonObject { put("type", "string"); put("minLength", 1) })
              put("translation", buildJsonObject { put("type", "string"); put("minLength", 1); put("maxLength", 120) })
            })
          })
        })
        put("grammarPoints", buildJsonObject {
          put("type", "array")
          put("maxItems", 12)
          put("items", buildJsonObject { put("type", "string"); put("minLength", 1); put("maxLength", 300) })
        })
        put("explanation", buildJsonObject { put("type", "string"); put("minLength", 1) })
      })
    },
  )

  private val serializeMutex = Mutex()
  private val json = Json { prettyPrint = false }

  override suspend fun analyzeCore(
    profile: ModelProfile,
    documentId: String,
    sentences: List<SentenceInput>,
    priority: SchedulerPriority,
    bypassCache: Boolean,
    onStreamedComponent: StreamedComponentSink?,
  ): CoreBatchOutcome {
    val keyed = sentences.map { sentence ->
      sentence to createCoreCacheKey(coreKeyInput(sentence))
    }
    val cached: List<JsonObject?> = if (bypassCache) {
      keyed.map { null }
    } else {
      keyed.map { (_, key) -> cache.getCore(key) }
    }

    val results = mutableMapOf<String, CoreAnalysis>()
    val missing = mutableListOf<Pair<SentenceInput, String>>()
    keyed.forEachIndexed { index, (sentence, key) ->
      val value = cached[index]?.let { raw ->
        validateCoreBatch(cachedCoreEnvelope(rebind(raw, sentence)), listOf(sentence), CACHE_ONLY_PROFILE_ID).let { result ->
          (result as? ValidationResult.Valid)?.value?.firstOrNull()
        }
      }
      if (value == null) missing += sentence to key
      else results[sentence.sentenceId] = value.copy(modelProfileId = profile.id)
    }
    if (missing.isEmpty()) {
      return CoreBatchOutcome(sentences.map { results.getValue(it.sentenceId) }, emptyList(), cacheHit = true)
    }

    val perRequest = if (official != null || loopbackDetector(profile.baseUrl)) {
      ContractVersions.MAX_SENTENCES_PER_REQUEST
    } else {
      ContractVersions.CLOUD_SENTENCES_PER_REQUEST
    }
    val chunks = missing.chunked(perRequest)
    val settled = coroutineScope {
      chunks.map { chunk ->
        async { chunk to runCatching { analyzeCoreChunk(profile, documentId, chunk, priority, onStreamedComponent) } }
      }.awaitAll()
    }

    val failuresBySentence = mutableMapOf<String, AnalysisFailure>()
    // F1：INVALID_MODEL_OUTPUT 的真实校验 summary 现在会直达页面 failure 行（web render
    // 不再按 code 覆写），构造 failures 的边界统一按 profile 密钥脱敏——镜像 Chrome SW
    // 边界脱敏；PreviewSession 不持凭据，桥发送层做不了这件事。client 抛出的
    // ExtensionFailure 多已在 HTTP 边界脱敏过，重复脱敏幂等、无副作用。
    val settleSecrets = secrets(profile)
    settled.forEach { (chunk, outcome) ->
      outcome.onSuccess { value ->
        value.valid.forEach { analysis -> results[analysis.sentenceId] = analysis }
        value.invalid.forEach { (sentence, errors) ->
          failuresBySentence[sentence.sentenceId] = AnalysisFailure(sentence.sentenceId, value.repairFailure ?: invalidOutput(errors, settleSecrets))
        }
      }.onFailure { error ->
        val failure = error as? ExtensionFailure
          ?: ExtensionFailure(ErrorCode.NETWORK_ERROR, error.message ?: "Model request failed", true)
        val redacted = failure.copy(message = redactSecrets(failure.message, settleSecrets))
        chunk.forEach { (sentence, _) ->
          failuresBySentence[sentence.sentenceId] = AnalysisFailure(sentence.sentenceId, redacted)
        }
      }
    }
    return CoreBatchOutcome(
      result = sentences.mapNotNull { results[it.sentenceId] },
      failures = sentences.mapNotNull { failuresBySentence[it.sentenceId] },
      cacheHit = false,
    )
  }

  override suspend fun lookupCore(sentences: List<SentenceInput>): List<CoreAnalysis> {
    return sentences.mapNotNull { sentence ->
      val key = createCoreCacheKey(coreKeyInput(sentence))
      val raw = cache.getCore(key) ?: return@mapNotNull null
      validateCoreBatch(cachedCoreEnvelope(rebind(raw, sentence)), listOf(sentence), CACHE_ONLY_PROFILE_ID).let { result ->
        (result as? ValidationResult.Valid)?.value?.firstOrNull()
      }
    }
  }

  override suspend fun analyzeDetail(
    profile: ModelProfile,
    documentId: String,
    sentence: SentenceInput,
    core: CoreAnalysis,
    focus: TokenRange,
    onStreamedStructure: StreamedStructureSink?,
  ): DetailOutcome {
    val key = detailKey(sentence, focus)
    val cachedRaw = cache.getDetail(key)
    val cached = cachedRaw?.let { raw ->
      validateDetail(cachedDetailEnvelope(rebind(raw, sentence)), sentence, focus, CACHE_ONLY_PROFILE_ID).let { result ->
        (result as? ValidationResult.Valid)?.value
      }
    }
    if (cached != null) return DetailOutcome(cached.copy(modelProfileId = profile.id), cacheHit = true)

    val provisional = onStreamedStructure?.let { ProvisionalStructures(sentence.tokens.size, focus) }
    val raw = if (official != null) {
      val parser = DetailStreamParser()
      val payload = JsonObject(verified(sentence, core) + ("focus" to focus.toJsonElement()))
      officialRequest(Job("detail", payload, provisional != null), documentId, SchedulerPriority.DETAIL_CLICK, key) { delta ->
        if (provisional != null) parser.push(delta).forEach { item ->
          provisional.accept(item)?.let { onStreamedStructure!!.accept(sentence.sentenceId, focus, it) }
        }
      }.parsed()
    } else request(
      profile,
      documentId,
      SchedulerPriority.DETAIL_CLICK,
      key,
      listOf(ChatMessage("user", buildDetailPrompt(sentence, core, focus))),
      detailSchema,
      onDetailStreamed = if (provisional != null) {
        { streamed ->
          val accepted = provisional.accept(streamed)
          if (accepted != null) onStreamedStructure!!.accept(sentence.sentenceId, focus, accepted)
        }
      } else {
        null
      },
    )
    var validation = validateDetail(raw, sentence, focus, profile.id)
    if (validation is ValidationResult.Invalid) {
      // 本地结构修复先于模型修复轮(Chrome 端 sanitizeDetailResponse 同款,2026-11-18
      // 补双端对齐):排序/裁界/去重叠/替换回显键是本地可判的结构错误,模型修复轮对
      // 它们无能为力(v4-pro 实测乱序+重叠+越界稳定复现,修复轮甚至更糟)。
      val sanitized = sanitizeDetailResponse(raw, sentence, focus)
      if (sanitized != null) {
        validation = validateDetail(sanitized, sentence, focus, profile.id)
      }
    }
    if (official == null && validation is ValidationResult.Invalid) {
      val repairRaw = request(
        profile,
        documentId,
        SchedulerPriority.DETAIL_CLICK,
        "${key}:repair",
        listOf(ChatMessage("user", detailRepairPrompt(sentence, core, focus, validation.errors, raw))),
        detailSchema,
        jumpQueue = true,
      )
      validation = validateDetail(repairRaw, sentence, focus, profile.id)
    }
    val valid = validation as? ValidationResult.Valid
      ?: throw invalidOutput((validation as ValidationResult.Invalid).errors, secrets(profile))
    serializeMutex.withLock { commit { cache.putDetail(key, profile.id, detailToJson(valid.value)) } }
    return DetailOutcome(valid.value, cacheHit = false)
  }

  override suspend fun lookupDetail(sentence: SentenceInput, focus: TokenRange): DetailAnalysis? {
    val raw = cache.getDetail(detailKey(sentence, focus)) ?: return null
    return validateDetail(cachedDetailEnvelope(rebind(raw, sentence)), sentence, focus, CACHE_ONLY_PROFILE_ID).let { result ->
      (result as? ValidationResult.Valid)?.value
    }
  }

  /**
   * 追问对话：不查/不写缓存、无修复轮（自由文本无 schema 可校验）；错误原样上抛。
   * 调度走 `"${documentId}:chat"` 独立命名空间（取消绝不连坐该页在跑的 core/detail）、
   * DETAIL_CLICK 优先级、按轮唯一 cacheKey（防同会话两问被调度器去重合并）。
   * 提示词五段（11 元素）由 [buildChatPrompt] 构造——surroundings 原样穿参，null/字段
   * null 都在骨架段落 `none`（与 Chrome 逐字一致）。onStreamedText 每次回调给的都是
   * 截至目前完整回答（先脱敏）——与 CORE_STREAM 的整段重画约定一致,调度器对可重试
   * 错误静默重跑后重试天然无害;前提是累积器声明在调度 run 块内部,每次尝试从零累积。
   */
  override suspend fun chat(
    profile: ModelProfile,
    documentId: String,
    conversationId: String,
    input: SentenceInput,
    core: CoreAnalysis,
    surroundings: ChatSurroundings?,
    history: List<ChatTurn>,
    question: String,
    onStreamedText: StreamedTextSink?,
  ): String {
    if (official != null) {
      val payload = buildJsonObject {
        verified(input, core).forEach { (k,v) -> put(k,v) }
        put("question", question)
        surroundings?.let { s -> put("surroundings", buildJsonObject {
          s.before?.let { put("before", it) }; s.current?.let { put("current", it) }; s.after?.let { put("after", it) }
        }) }
        putJsonArray("history") { history.forEach { turn -> add(buildJsonObject {
          put("role", turn.role); put("content", turn.content)
        }) } }
      }
      val answer = StringBuilder()
      return officialRequest(Job("chat", payload, onStreamedText != null), "$documentId:chat",
        SchedulerPriority.DETAIL_CLICK, chatCacheKey(conversationId, question)) {
        onStreamedText?.onText(answer.append(it).toString())
      }.text
    }
    val secrets = secrets(profile)
    val messages = listOf(ChatMessage("user", buildChatPrompt(input, core, surroundings, history, question)))
    return scheduler.schedule(
      ScheduledRequest(
        cacheKey = chatCacheKey(conversationId, question),
        documentId = "$documentId:chat",
        priority = SchedulerPriority.DETAIL_CLICK,
        sentenceCount = 1,
      ),
    ) {
      guard()
      // 累积器必须声明在 run 块内部：调度器对可重试失败会静默重跑 run()，把它提升到
      // 请求外会让两次尝试的流拼成 "AB…AB…"（Chrome analysis-service.ts 同款教训）。
      val accumulated = StringBuilder()
      val answer = if (onStreamedText == null) {
        client.completeText(profile, messages)
      } else {
        client.completeTextStreaming(profile, messages) { delta ->
          accumulated.append(delta)
          onStreamedText.onText(redactSecrets(accumulated.toString(), secrets))
        }
      }
      redactSecrets(answer, secrets)
    }
  }

  override suspend fun cancelDocument(documentId: String) = scheduler.cancelDocument(documentId)

  /**
   * 纠正反馈（F2）：克隆 Chrome `reanalyzeWithFeedback` 的结构——首轮（correctionPrompt）
   * + 至多一轮修复（correctionRepairPrompt 收**平铺** errors、`jumpQueue` 插队，Chrome
   * requestModel 的 jumpQueue=true 同款）、USER_RETRY 档、文本脱敏在 invalidOutput 失败
   * 边界。刻意分叉：不查/不写任何缓存（spec F2 裁决）。调度 cacheKey 掺 feedback 文本
   * 哈希（chatCacheKey 先例）——纠正与 chat 不同，走页面 documentId 本身（Chrome 同款，
   * 被 stop/换代的 cancelDocument 连坐取消是预期语义），不同反馈文本必须各自成请求。
   */
  override suspend fun analyzeWithFeedback(
    profile: ModelProfile,
    documentId: String,
    input: SentenceInput,
    core: CoreAnalysis,
    feedback: String,
  ): CoreAnalysis {
    val key = correctionCacheKey(input.sentenceId, feedback)
    val correction = official?.let { JsonObject(verified(input, core) + ("feedback" to JsonPrimitive(feedback))) }
    val receipt = correction?.let { officialRequest(Job("correction", it, false), documentId, SchedulerPriority.USER_RETRY, key) }
    val raw = receipt?.parsed() ?: request(
      profile,
      documentId,
      SchedulerPriority.USER_RETRY,
      key,
      listOf(ChatMessage("user", buildCorrectionPrompt(input, core, feedback))),
      coreSchema,
    )
    var validation = validateCoreBatch(raw, listOf(input), profile.id)
    if (validation is ValidationResult.Invalid) {
      val repairRaw = if (receipt != null) {
        val errors = boundedErrors(validation.errors)
        val job = repairJob(receipt.requestId, receipt, buildJsonObject {
          put("correction", checkNotNull(correction)); put("errors", errors.toJsonElement())
        })
        officialRequest(job, documentId, SchedulerPriority.USER_RETRY, "$key:repair").parsed()
      } else request(
        profile,
        documentId,
        SchedulerPriority.USER_RETRY,
        "${key}:repair",
        listOf(ChatMessage("user", buildCorrectionPromptRepair(input, core, feedback, validation.errors, raw))),
        coreSchema,
        jumpQueue = true,
      )
      validation = validateCoreBatch(repairRaw, listOf(input), profile.id)
    }
    return (validation as? ValidationResult.Valid)?.value?.first()
      ?: throw invalidOutput((validation as ValidationResult.Invalid).errors, secrets(profile))
  }

  private suspend fun analyzeCoreChunk(
    profile: ModelProfile,
    documentId: String,
    chunk: List<Pair<SentenceInput, String>>,
    priority: SchedulerPriority,
    onStreamedComponent: StreamedComponentSink?,
  ): ChunkOutcome {
    val sentences = chunk.map { it.first }
    val provisional = onStreamedComponent?.let {
      ProvisionalComponents(chunk.associate { (sentence, _) -> sentence.sentenceId to sentence.tokens })
    }
    val key = chunk.joinToString(":") { it.second }
    val first = official?.let {
      val parser = CoreStreamParser()
      val job = Job("core", buildJsonObject { put("sentences", json.encodeToJsonElement(sentences)) }, provisional != null)
      officialRequest(job, documentId, priority, key, chunk.size) { delta ->
        if (provisional != null) parser.push(delta).forEach { item ->
          provisional.accept(item)?.let { onStreamedComponent!!.accept(item.sentenceId, it) }
        }
      }
    }
    var previous = first
    var previousBatch = sentences
    val raw = first?.parsed() ?: try {
      request(
        profile,
        documentId,
        priority,
        chunk.joinToString(":") { it.second },
        listOf(ChatMessage("user", buildCorePrompt(sentences))),
        coreSchema,
        sentenceCount = chunk.size,
        onComponent = if (provisional != null) {
          { streamed ->
            val accepted = provisional.accept(streamed)
            if (accepted != null) onStreamedComponent!!.accept(streamed.sentenceId, accepted)
          }
        } else {
          null
        },
      )
    } catch (failure: ExtensionFailure) {
      // 首轮输出连救都救不回来(不是 JSON、或一个完整值都没有)时，别把整块判死:
      // 当成「这一批全无效」交给修复轮再要一次。网络/鉴权/超时/取消照旧上抛——
      // 那类失败重发一次也是白发。与 Chrome 侧 analyzeCoreChunk 同一取舍。
      if (failure.code != ErrorCode.INVALID_MODEL_OUTPUT) throw failure
      EMPTY_CORE_OUTPUT
    }
    val firstPass = validateAndCacheCore(profile, chunk, raw)
    val valid = firstPass.valid.toMutableList()
    var invalid = firstPass.invalid
    var invalidRaw = raw
    val keysById = chunk.associate { (sentence, key) -> sentence.sentenceId to key }
    for (repairRound in 1..2) {
      if (invalid.isEmpty()) break
      val repairRaw = if (first != null) {
        val groups = boundedGroups(groupRepairErrors(invalid, invalidRaw))
        val job = repairJob(first.requestId, checkNotNull(previous), buildJsonObject {
          put("sentences", json.encodeToJsonElement(previousBatch))
          putJsonArray("groups") {
            groups.forEach { group -> add(buildJsonObject {
              put("sentenceId", group.sentenceId); put("kind", group.kind)
              group.rawOccurrence?.let { put("rawOccurrence", it) }
              put("errors", group.errors.toJsonElement())
            }) }
          }
        })
        previousBatch = invalid.map { it.first }
        previous = try {
          officialRequest(job, documentId, priority, "$key:repair:$repairRound", invalid.size)
        } catch (failure: ExtensionFailure) {
          return ChunkOutcome(valid, invalid, failure)
        }
        previous.parsed()
      } else try {
        request(
          profile,
          documentId,
          priority,
          "${chunk.joinToString(":") { it.second }}:repair:$repairRound",
          listOf(
            ChatMessage(
              "user",
              buildRepairPrompt(
                invalid.map { it.first },
                // 按 sentenceId 分组序列化:多句 repair 的错误各自可定位,
                // 不再全部挤在 sentences[0] 下让模型猜是哪一句。
                groupRepairErrors(invalid, invalidRawSubset(invalidRaw, invalid.map { it.first.sentenceId }.toSet())),
                invalidRawSubset(invalidRaw, invalid.map { it.first.sentenceId }.toSet()),
              ),
            ),
          ),
          coreSchema,
          sentenceCount = invalid.size,
          jumpQueue = true,
        )
      } catch (failure: ExtensionFailure) {
        if (failure.code != ErrorCode.INVALID_MODEL_OUTPUT) throw failure
        EMPTY_CORE_OUTPUT
      }
      val repaired = validateAndCacheCore(
        profile,
        invalid.map { it.first to (keysById[it.first.sentenceId] ?: error("missing key")) },
        repairRaw,
      )
      valid += repaired.valid
      invalid = repaired.invalid
      invalidRaw = repairRaw
    }
    return ChunkOutcome(valid, invalid)
  }

  private data class ChunkOutcome(
    val valid: List<CoreAnalysis>,
    val invalid: List<Pair<SentenceInput, List<ValidationError>>>,
    val repairFailure: ExtensionFailure? = null,
  )

  private suspend fun validateAndCacheCore(
    profile: ModelProfile,
    entries: List<Pair<SentenceInput, String>>,
    raw: JsonElement,
  ): ChunkOutcome {
    val valid = mutableListOf<CoreAnalysis>()
    val invalid = mutableListOf<Pair<SentenceInput, List<ValidationError>>>()
    for ((sentence, key) in entries) {
      // 与 TS 端 matchingRawSentences 相同：按句过滤，批次里其它句不产生
      // "was not requested" 噪音——块内兄弟句本来就共享一个 envelope。
      val sentenceRaw = matchingSentenceRaw(raw, sentence.sentenceId)
      when (val validation = validateCoreBatch(sentenceRaw, listOf(sentence), profile.id)) {
        is ValidationResult.Valid -> {
          valid += validation.value.first()
          commit { cache.putCore(key, profile.id, analysisToJson(validation.value.first())) }
        }
        is ValidationResult.Invalid -> invalid += sentence to validation.errors
      }
    }
    return ChunkOutcome(valid, invalid)
  }

  private fun matchingSentenceRaw(raw: JsonElement, sentenceId: String): JsonElement {
    val sentences = (raw as? JsonObject)?.get("sentences") as? JsonArray ?: return buildJsonObject { }
    return buildJsonObject {
      put(
        "sentences",
        buildJsonArray {
          sentences.forEach { candidate ->
            val id = (candidate as? JsonObject)?.get("sentenceId")?.jsonPrimitiveOrNull?.contentOrNull
            if (id == sentenceId) add(candidate)
          }
        },
      )
    }
  }

  /** 与 Chrome 端同款：请求经调度器；流式 sink 存在则走流式路径。 */
  private fun OfficialResult.parsed() = try { json.parseToJsonElement(text) }
    catch (_: IllegalArgumentException) { EMPTY_CORE_OUTPUT }

  // Schedule the receipt, not only the parsed tree: coalesced waiters also need the raw bytes and parent ID.
  private suspend fun officialRequest(
    job: Job, documentId: String, priority: SchedulerPriority, key: String, count: Int = 1,
    delta: (String) -> Unit = {},
  ): OfficialResult {
    guard()
    val request = ScheduledRequest(cacheKey = chatCacheKey("${job.task}:$key", job.payload.toString()), documentId = documentId,
      priority = priority, sentenceCount = count, jumpQueue = job.task == "repair")
    return scheduler.schedule(request) {
      guard()
      checkNotNull(official).execute(job, delta)
    }.also { guard() }
  }

  private suspend fun request(
    profile: ModelProfile,
    documentId: String,
    priority: SchedulerPriority,
    cacheKey: String,
    messages: List<ChatMessage>,
    schema: JsonSchemaSpec,
    sentenceCount: Int = 1,
    jumpQueue: Boolean = false,
    onComponent: ((StreamedComponent) -> Unit)? = null,
    onDetailStreamed: ((kotlinx.serialization.json.JsonObject) -> Unit)? = null,
  ): JsonElement {
    return scheduler.schedule(
      ScheduledRequest(
        cacheKey = cacheKey,
        documentId = documentId,
        priority = priority,
        sentenceCount = sentenceCount,
        jumpQueue = jumpQueue,
      ),
    ) {
      guard()
      check(official == null)
      when {
        onComponent != null ->
          client.completeCoreStreaming(profile, messages, schema) { streamed -> onComponent(streamed) }
        onDetailStreamed != null ->
          client.completeDetailStreaming(profile, messages, schema) { structure -> onDetailStreamed(structure) }
        else -> client.completeJson(profile, messages, schema)
      }
    }
  }

  private fun detailRepairPrompt(
    sentence: SentenceInput,
    core: CoreAnalysis,
    focus: TokenRange,
    errors: List<ValidationError>,
    invalidJson: JsonElement,
  ): String = listOf(
    "Repair only the structure of the invalid detail-analysis JSON.",
    "Keep the sentence ID, Tokens, verified core analysis, and focus unchanged. Return JSON only.",
    // DETAIL_PROMPT_VERSION 7：修复轮带上完整输出模板与中文角色词表——兼容模式下
    // response_format 缺失，修复请求若不带 shape，模型只能盲猜信封。
    DETAIL_OUTPUT_SHAPE,
    "Selected sentence:",
    serializeSentence(sentence),
    "Verified core result:",
    serialize(core.toJsonElement()),
    "Focus:",
    serialize(focus.toJsonElement()),
    "Validation errors:",
    serialize(errors.toJsonElement()),
    "Invalid JSON:",
    serialize(invalidJson),
  ).joinToString("\n\n")

  companion object {
    private val LOGGER = com.intellij.openapi.diagnostic.Logger.getInstance(AnalysisService::class.java)
    private val promptJson = Json { prettyPrint = false; encodeDefaults = true }
    private const val CACHE_ONLY_PROFILE_ID = "cached"

    /** 首轮完全解析不了时充当「这一批全无效」的替身，让 core 修复循环真的会跑。 */
    private val EMPTY_CORE_OUTPUT: JsonElement = buildJsonObject { put("sentences", JsonArray(emptyList())) }

    private fun List<ValidationError>.toJsonElement(): JsonElement = buildJsonArray {
      forEach { error ->
        add(
          buildJsonObject {
            put("path", error.path)
            put("message", error.message)
          },
        )
      }
    }

    private fun normalize(text: String): String = text.trim().replace(Regex("\\s+"), " ")

    /** core 结果的身份：句子 + schema 版本 + core 提示词版本（提示词一改，旧粒度结果自然失效）。 */
    private fun coreKeyInput(sentence: SentenceInput): CoreCacheKeyInput = CoreCacheKeyInput(
      normalizedSentence = normalize(sentence.text),
      schemaVersion = ContractVersions.CORE_SCHEMA,
      promptVersion = ContractVersions.CORE_PROMPT,
    )

    /** 详解结果只随详解提示词失效，与 core 提示词各自演进。 */
    private fun detailKey(sentence: SentenceInput, focus: TokenRange): String = createCoreCacheKey(
      CoreCacheKeyInput(
        normalizedSentence = normalize(sentence.text),
        schemaVersion = ContractVersions.CORE_SCHEMA,
        promptVersion = ContractVersions.DETAIL_PROMPT,
        focus = focus,
      ),
    )

    /**
     * 追问对话的按轮 cacheKey：调度器按 `documentId\0cacheKey` 合并在飞请求，
     * 同一会话两问在飞时共用 key 会直接拿到第一问的答案（串答案）。取问题
     * SHA-256 的前 16 个十六进制字符，与 Chrome 端 cacheKeyOf 同款。
     */
    private fun chatCacheKey(conversationId: String, question: String): String {
      val digest = MessageDigest.getInstance("SHA-256").digest(question.toByteArray(Charsets.UTF_8))
      val hex = digest.joinToString(separator = "") { byte -> "%02x".format(byte) }
      return "$conversationId:${hex.take(16)}"
    }

    /**
     * 纠正反馈的调度 cacheKey（[chatCacheKey] 先例）：纠正不写缓存，这个 key 只用于
     * 调度器去重——不掺 feedback 文本哈希时，同一句在飞的两个不同纠正会被合并成一个
     * 请求，第二个用户拿到第一个的划分。repair 后缀与 Chrome `${key}:repair` 同款。
     */
    private fun correctionCacheKey(sentenceId: String, feedback: String): String {
      val digest = MessageDigest.getInstance("SHA-256").digest(feedback.toByteArray(Charsets.UTF_8))
      val hex = digest.joinToString(separator = "") { byte -> "%02x".format(byte) }
      return "correction:$sentenceId:${hex.take(16)}"
    }

    /**
     * 两轮修复仍失败的真实校验 summary（"path: message" 拼接）。F1 之后它不再只进
     * IDEA 日志，而是经 CORE_ERROR.message 直达页面 failure 行——所以在这里（构造
     * failures 的边界，镜像 Chrome SW）按 profile 密钥脱敏后再外发；日志同步用脱敏
     * 后的文本，避免把密钥写进 idea.log。
     */
    /**
     * detail 响应的本地结构修复(Chrome 端 sanitizeDetailResponse 逐条同构):替换
     * sentenceId/focus 回显键、structures 裁到 focus 界内(不相交丢弃、相交裁剪)、
     * 按 startToken 排序、贪心去重叠、grammarPoints 截 12 条。产物必须再过一遍
     * [validateDetail] 才被采用;structures 非数组或全部条目不可救返回 null(照旧
     * 进模型修复轮)。
     */
    private fun sanitizeDetailResponse(raw: JsonElement, sentence: SentenceInput, focus: TokenRange): JsonElement? {
      val envelope = raw as? JsonObject ?: return null
      val structures = envelope["structures"] as? JsonArray ?: return null
      val clamped = mutableListOf<JsonObject>()
      for (structure in structures) {
        val item = structure as? JsonObject ?: continue
        val start = (item["startToken"] as? JsonPrimitive)?.intOrNull ?: continue
        val end = (item["endToken"] as? JsonPrimitive)?.intOrNull ?: continue
        if (start > end) continue
        val from = maxOf(start, focus.startToken)
        val to = minOf(end, focus.endToken)
        if (from > to) continue
        clamped.add(
          buildJsonObject {
            put("startToken", from)
            put("endToken", to)
            item["role"]?.let { put("role", it) }
            item["explanation"]?.let { put("explanation", it) }
            item["translation"]?.let { put("translation", it) }
          },
        )
      }
      if (clamped.isEmpty()) return null
      clamped.sortWith(compareBy({ (it["startToken"] as JsonPrimitive).int }, { (it["endToken"] as JsonPrimitive).int }))
      val disjoint = mutableListOf<JsonObject>()
      var previousEnd = focus.startToken - 1
      for (structure in clamped) {
        val start = (structure["startToken"] as JsonPrimitive).int
        if (start <= previousEnd) continue
        disjoint += structure
        previousEnd = (structure["endToken"] as JsonPrimitive).int
      }
      if (disjoint.isEmpty()) return null
      val grammarPoints = (envelope["grammarPoints"] as? JsonArray)
        ?.filterIsInstance<JsonPrimitive>()
        ?.filter { it.content.isNotBlank() && it.content.length <= 300 }
        ?.take(12)
        ?: emptyList()
      return buildJsonObject {
        put("sentenceId", sentence.sentenceId)
        put("focus", buildJsonObject {
          put("startToken", focus.startToken)
          put("endToken", focus.endToken)
        })
        put("structures", buildJsonArray { disjoint.forEach { add(it) } })
        put("grammarPoints", buildJsonArray { grammarPoints.forEach { add(it) } })
        // 别用 ?.let { put(it) } ?: put(""):buildJsonObject 的 put 返回被替换的旧值
        // (首次添加为 null),elvis 会被误触发把真值覆盖成空串。
        put("explanation", envelope["explanation"] ?: JsonPrimitive(""))
      }
    }

    private fun invalidOutput(errors: List<ValidationError>, secrets: List<String>): ExtensionFailure {
      val summary = errors.joinToString("; ") { "${it.path.ifEmpty { "output" }}: ${it.message}" }
      val message = redactSecrets(
        "Model output remained invalid after two repairs${if (summary.isEmpty()) "" else ": $summary"}",
        secrets,
      )
      LOGGER.warn("Model output remained invalid after two repairs: $message")
      return ExtensionFailure(
        ErrorCode.INVALID_MODEL_OUTPUT,
        message,
        false,
      )
    }

    private fun invalidRawSubset(raw: JsonElement, sentenceIds: Set<String>): JsonElement {
      val sentences = (raw as? JsonObject)?.get("sentences") as? JsonArray ?: return JsonObject(emptyMap())
      return buildJsonObject {
        put(
          "sentences",
          buildJsonArray {
            sentences.forEach { candidate ->
              val id = (candidate as? JsonObject)?.get("sentenceId")?.jsonPrimitive?.contentOrNull
              if (id != null && id in sentenceIds) add(candidate)
            }
          },
        )
      }
    }

    /**
     * 缓存值保持 Chrome 交换格式：CoreAnalysis 领域对象形状（schemaVersion/sentenceId/
     * components/modelProfileId）。读取时由 cachedCoreEnvelope 提取 sentenceId/components
     * 构造校验 envelope；modelProfileId 再改写为当前 profile。
     */
    private fun analysisToJson(analysis: CoreAnalysis): JsonObject = buildJsonObject {
      put("schemaVersion", analysis.schemaVersion)
      put("sentenceId", analysis.sentenceId)
      put(
        "components",
        buildJsonArray {
          analysis.components.forEach { component ->
            add(
              buildJsonObject {
                put("startToken", component.startToken)
                put("endToken", component.endToken)
                put("role", component.role.name)
                put("translation", component.translation)
              },
            )
          }
        },
      )
      put("modelProfileId", analysis.modelProfileId)
    }

    private fun cachedCoreEnvelope(cached: JsonObject): JsonObject = buildJsonObject {
      put(
        "sentences",
        buildJsonArray {
          add(
            buildJsonObject {
              put("sentenceId", cached["sentenceId"] ?: JsonPrimitive(""))
              put("components", cached["components"] ?: JsonArray(emptyList()))
            },
          )
        },
      )
    }

    /** DetailAnalysis 同样保持 Chrome 交换格式；读取校验前去掉 modelProfileId。 */
    private fun detailToJson(analysis: DetailAnalysis): JsonObject = buildJsonObject {
      put("sentenceId", analysis.sentenceId)
      put("focus", buildJsonObject { put("startToken", analysis.focus.startToken); put("endToken", analysis.focus.endToken) })
      put(
        "structures",
        buildJsonArray {
          analysis.structures.forEach { structure ->
            add(
              buildJsonObject {
                put("startToken", structure.startToken)
                put("endToken", structure.endToken)
                put("role", structure.role)
                put("explanation", structure.explanation)
                structure.translation?.let { put("translation", it) }
              },
            )
          }
        },
      )
      put("grammarPoints", buildJsonArray { analysis.grammarPoints.forEach { add(JsonPrimitive(it)) } })
      put("explanation", analysis.explanation)
      put("modelProfileId", analysis.modelProfileId)
    }

    private fun cachedDetailEnvelope(cached: JsonObject): JsonObject = buildJsonObject {
      put("sentenceId", cached["sentenceId"] ?: JsonPrimitive(""))
      put("focus", cached["focus"] ?: JsonObject(emptyMap()))
      put("structures", cached["structures"] ?: JsonArray(emptyList()))
      put("grammarPoints", cached["grammarPoints"] ?: JsonArray(emptyList()))
      put("explanation", cached["explanation"] ?: JsonPrimitive(""))
    }
  }
}

/** 流式暂定成分的安全过滤：角色在枚举内、区间在界内、非纯标点且与已发成分有序不重叠。 */
private class ProvisionalComponents(private val tokensBySentence: Map<String, List<dev.codetui.englishsyntax.domain.Token>>) {
  private val acceptedBySentence = mutableMapOf<String, MutableList<CoreComponent>>()

  fun accept(streamed: StreamedComponent): List<CoreComponent>? {
    val tokens = tokensBySentence[streamed.sentenceId] ?: return null
    val list = acceptedBySentence.getOrPut(streamed.sentenceId) { mutableListOf() }
    val start = streamed.component["startToken"]?.jsonPrimitiveOrNull?.contentOrNull?.toIntOrNull() ?: return null
    val end = streamed.component["endToken"]?.jsonPrimitiveOrNull?.contentOrNull?.toIntOrNull() ?: return null
    val roleText = streamed.component["role"]?.jsonPrimitiveOrNull?.contentOrNull ?: return null
    val role = runCatching { GrammarRole.valueOf(roleText) }.getOrNull() ?: return null
    val translation = streamed.component["translation"]?.jsonPrimitiveOrNull?.contentOrNull ?: return null
    if (start < 0 || end < start || end >= tokens.size) return null
    if (tokens.subList(start, end + 1).all { it.punctuation }) return null
    if (list.isNotEmpty() && start <= list.last().endToken) return null
    list += CoreComponent(start, end, role, translation)
    return list.toList()
  }
}

/** 流式暂定结构的安全过滤：区间限于 focus、有序不重叠，role/explanation 非空。 */
private class ProvisionalStructures(
  private val tokenCount: Int,
  private val focus: TokenRange,
) {
  private val accepted = mutableListOf<DetailStructure>()
  private var lastEnd = focus.startToken - 1

  fun accept(raw: JsonObject): List<DetailStructure>? {
    val start = raw["startToken"]?.jsonPrimitiveOrNull?.contentOrNull?.toIntOrNull() ?: return null
    val end = raw["endToken"]?.jsonPrimitiveOrNull?.contentOrNull?.toIntOrNull() ?: return null
    val role = raw["role"]?.jsonPrimitiveOrNull?.contentOrNull?.takeUnless { it.trim().isEmpty() } ?: return null
    val explanation = raw["explanation"]?.jsonPrimitiveOrNull?.contentOrNull?.takeUnless { it.trim().isEmpty() } ?: return null
    val translation = raw["translation"]?.jsonPrimitiveOrNull?.contentOrNull
    if (
      start < focus.startToken ||
      end < start ||
      end > focus.endToken ||
      end >= tokenCount ||
      start <= lastEnd
    ) return null
    lastEnd = end
    accepted += DetailStructure(start, end, role, explanation, translation?.takeUnless { it.isEmpty() })
    return accepted.toList()
  }
}

private val JsonElement.jsonPrimitiveOrNull: JsonPrimitive?
  get() = this as? JsonPrimitive
