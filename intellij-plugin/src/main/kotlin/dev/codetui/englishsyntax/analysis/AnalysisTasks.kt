package dev.codetui.englishsyntax.analysis

import dev.codetui.englishsyntax.domain.*
import dev.codetui.englishsyntax.model.*
import dev.codetui.englishsyntax.scheduler.RequestScheduler
import dev.codetui.englishsyntax.scheduler.ScheduledRequest
import dev.codetui.englishsyntax.scheduler.SchedulerPriority
import dev.codetui.englishsyntax.settings.ModelProfile
import kotlinx.serialization.json.*
import java.security.MessageDigest

/** One route for the lifetime of the service. Never retry a managed task as a custom prompt. */
internal class AnalysisTasks(
  private val client: OpenAiCompatibleClient,
  private val official: OfficialClient?,
  private val scheduler: RequestScheduler,
  private val current: () -> Boolean,
  private val loopbackDetector: (String) -> Boolean,
  private val coreSchema: JsonSchemaSpec,
  private val detailSchema: JsonSchemaSpec,
) {
  class Output(val raw: JsonElement, val receipt: OfficialResult? = null)

  // Official keys identify text, not the transient Markdown block ID. Revalidate after rebinding.
  fun rebind(raw: JsonObject, sentence: SentenceInput) = if (official == null) raw else
    JsonObject(raw + ("sentenceId" to JsonPrimitive(sentence.sentenceId)))

  fun batchSize(profile: ModelProfile) = if (official != null || loopbackDetector(profile.baseUrl)) {
    ContractVersions.MAX_SENTENCES_PER_REQUEST
  } else {
    ContractVersions.CLOUD_SENTENCES_PER_REQUEST
  }

  private fun guard() {
    if (!current()) throw kotlinx.coroutines.CancellationException("service changed")
  }

  suspend fun secrets(profile: ModelProfile) = if (official == null) client.secretsFor(profile) else emptyList()

  // Schedule the receipt itself: coalesced waiters need the same raw bytes and parent ID.
  private suspend fun managed(job: Job, request: ScheduledRequest, delta: (String) -> Unit = {}): OfficialResult {
    guard()
    val key = chatCacheKey("${job.task}:${request.cacheKey}", job.payload.toString())
    return scheduler.schedule(request.copy(cacheKey = key)) {
      guard()
      checkNotNull(official).execute(job, delta)
    }.also { guard() }
  }

  private fun OfficialResult.output() = Output(try { Json.parseToJsonElement(text) }
    catch (_: IllegalArgumentException) { emptyCore }, this)

  private fun messages(prompt: String) = listOf(ChatMessage("user", prompt))

  private suspend fun custom(profile: ModelProfile, request: ScheduledRequest, prompt: String,
                             schema: JsonSchemaSpec, component: ((StreamedComponent) -> Unit)? = null,
                             structure: ((JsonObject) -> Unit)? = null): JsonElement {
    val messages = messages(prompt)
    return scheduler.schedule(request) {
      guard()
      check(official == null)
      when {
        component != null -> client.completeCoreStreaming(profile, messages, schema) { component(it) }
        structure != null -> client.completeDetailStreaming(profile, messages, schema) { structure(it) }
        else -> client.completeJson(profile, messages, schema)
      }
    }
  }

  // Only custom core requests turn unparseable output into an all-invalid batch for repair.
  private suspend fun customCore(profile: ModelProfile, request: ScheduledRequest, prompt: String,
                                 component: ((StreamedComponent) -> Unit)? = null) = try {
    Output(custom(profile, request, prompt, coreSchema, component))
  } catch (failure: ExtensionFailure) {
    if (failure.code != ErrorCode.INVALID_MODEL_OUTPUT) throw failure
    Output(emptyCore)
  }

  suspend fun core(profile: ModelProfile, request: ScheduledRequest, sentences: List<SentenceInput>,
                   component: ((StreamedComponent) -> Unit)?): Output {
    if (official == null) return customCore(profile, request, buildCorePrompt(sentences), component)
    val parser = CoreStreamParser()
    val job = Job("core", buildJsonObject { put("sentences", Json.encodeToJsonElement(sentences)) }, component != null)
    return managed(job, request) { delta -> if (component != null) parser.push(delta).forEach(component) }.output()
  }

  // A managed repair failure settles only the remaining siblings, not already cached successes.
  val preserveSiblingsOnRepairFailure get() = official != null

  suspend fun repairCore(profile: ModelProfile, request: ScheduledRequest, first: Output, previous: Output,
                         previousBatch: List<SentenceInput>, invalid: List<Pair<SentenceInput, List<ValidationError>>>): Output {
    if (official == null) {
      val subset = invalidRawSubset(previous.raw, invalid.map { it.first.sentenceId }.toSet())
      return customCore(profile, request, buildRepairPrompt(invalid.map { it.first }, groupRepairErrors(invalid, subset), subset))
    }
    val groups = boundedGroups(groupRepairErrors(invalid, previous.raw))
    val job = repairJob(checkNotNull(first.receipt).requestId, checkNotNull(previous.receipt), buildJsonObject {
      put("sentences", Json.encodeToJsonElement(previousBatch))
      putJsonArray("groups") {
        groups.forEach { group -> add(buildJsonObject {
          put("sentenceId", group.sentenceId); put("kind", group.kind)
          group.rawOccurrence?.let { put("rawOccurrence", it) }
          put("errors", group.errors.toJsonElement())
        }) }
      }
    })
    return managed(job, request).output()
  }

  suspend fun detail(profile: ModelProfile, request: ScheduledRequest, sentence: SentenceInput, core: CoreAnalysis,
                     focus: TokenRange, structure: ((JsonObject) -> Unit)?): JsonElement {
    if (official == null) return custom(profile, request, buildDetailPrompt(sentence, core, focus), detailSchema, structure = structure)
    val parser = DetailStreamParser()
    val payload = JsonObject(verified(sentence, core) + ("focus" to focus.toJsonElement()))
    return managed(Job("detail", payload, structure != null), request) { delta ->
      if (structure != null) parser.push(delta).forEach(structure)
    }.output().raw
  }

  suspend fun repairDetail(profile: ModelProfile, request: ScheduledRequest, sentence: SentenceInput, core: CoreAnalysis,
                           focus: TokenRange, errors: List<ValidationError>, invalidJson: JsonElement): JsonElement? {
    if (official != null) return null
    val prompt = listOf(
      "Repair only the structure of the invalid detail-analysis JSON.",
      "Keep the sentence ID, Tokens, verified core analysis, and focus unchanged. Return JSON only.",
      DETAIL_OUTPUT_SHAPE,
      "Selected sentence:", serializeSentence(sentence),
      "Verified core result:", serialize(core.toJsonElement()),
      "Focus:", serialize(focus.toJsonElement()),
      "Validation errors:", serialize(errors.toJsonElement()),
      "Invalid JSON:", serialize(invalidJson),
    ).joinToString("\n\n")
    return custom(profile, request, prompt, detailSchema)
  }

  suspend fun correction(profile: ModelProfile, request: ScheduledRequest, input: SentenceInput, core: CoreAnalysis,
                         feedback: String): Output {
    if (official == null) return Output(custom(profile, request, buildCorrectionPrompt(input, core, feedback), coreSchema))
    return managed(Job("correction", correctionPayload(input, core, feedback), false), request).output()
  }

  private fun correctionPayload(input: SentenceInput, core: CoreAnalysis, feedback: String) =
    JsonObject(verified(input, core) + ("feedback" to JsonPrimitive(feedback)))

  suspend fun repairCorrection(profile: ModelProfile, request: ScheduledRequest, input: SentenceInput, core: CoreAnalysis,
                               feedback: String, errors: List<ValidationError>, first: Output): JsonElement {
    if (official == null) return custom(profile, request,
      buildCorrectionPromptRepair(input, core, feedback, errors, first.raw), coreSchema)
    val receipt = checkNotNull(first.receipt)
    return managed(repairJob(receipt.requestId, receipt, buildJsonObject {
      put("correction", correctionPayload(input, core, feedback)); put("errors", boundedErrors(errors).toJsonElement())
    }), request).output().raw
  }

  suspend fun chat(profile: ModelProfile, documentId: String, conversationId: String, input: SentenceInput, core: CoreAnalysis,
                   surroundings: ChatSurroundings?, history: List<ChatTurn>, question: String, sink: StreamedTextSink?): String {
    val request = ScheduledRequest(cacheKey = chatCacheKey(conversationId, question), documentId = "$documentId:chat",
      priority = SchedulerPriority.DETAIL_CLICK, sentenceCount = 1)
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
      return managed(Job("chat", payload, sink != null), request) { sink?.onText(answer.append(it).toString()) }.text
    }
    val secrets = secrets(profile)
    val messages = messages(buildChatPrompt(input, core, surroundings, history, question))
    return scheduler.schedule(request) {
      guard()
      // Each retry starts its own accumulator.
      val accumulated = StringBuilder()
      val answer = if (sink == null) client.completeText(profile, messages) else {
        client.completeTextStreaming(profile, messages) { delta ->
          sink.onText(redactSecrets(accumulated.append(delta).toString(), secrets))
        }
      }
      redactSecrets(answer, secrets)
    }
  }

  private fun chatCacheKey(conversationId: String, question: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(question.toByteArray(Charsets.UTF_8))
    val hex = digest.joinToString(separator = "") { byte -> "%02x".format(byte) }
    return "$conversationId:${hex.take(16)}"
  }

  private val emptyCore = buildJsonObject { put("sentences", JsonArray(emptyList())) }

  private fun List<ValidationError>.toJsonElement(): JsonElement = buildJsonArray {
    forEach { error -> add(buildJsonObject { put("path", error.path); put("message", error.message) }) }
  }

  private fun invalidRawSubset(raw: JsonElement, sentenceIds: Set<String>): JsonElement {
    val sentences = (raw as? JsonObject)?.get("sentences") as? JsonArray ?: return JsonObject(emptyMap())
    return buildJsonObject {
      putJsonArray("sentences") {
        sentences.forEach { candidate ->
          val id = (candidate as? JsonObject)?.get("sentenceId")?.jsonPrimitive?.contentOrNull
          if (id != null && id in sentenceIds) add(candidate)
        }
      }
    }
  }
}
