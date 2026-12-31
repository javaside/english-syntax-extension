package dev.codetui.englishsyntax.model

import dev.codetui.englishsyntax.analysis.RepairErrorGroup
import dev.codetui.englishsyntax.domain.*
import dev.codetui.englishsyntax.settings.CONSENT_HINT
import dev.codetui.englishsyntax.settings.requiresConsent
import dev.codetui.englishsyntax.settings.JsonSchemaSupport
import dev.codetui.englishsyntax.settings.ModelProfile
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.util.UUID

// Display and validation only; never registered with the profile repository.
internal val officialProfile = ModelProfile("official", "官方服务", "", "official", emptySet(), 60000, JsonSchemaSupport.UNKNOWN)
internal data class OfficialResult(val requestId: String, val text: String)
internal class Job(val task: String, val payload: JsonObject, val stream: Boolean = true) {
  init { require(task in setOf("core", "repair", "detail", "correction", "chat")) }
  fun body() = buildJsonObject {
    put("contract", 1)
    put("templateVersion", if (task == "detail") ContractVersions.DETAIL_PROMPT else ContractVersions.CORE_PROMPT)
    put("payload", payload)
  }.toString()
}

internal fun boundedGroups(groups: List<RepairErrorGroup>): List<RepairErrorGroup> {
  val required = groups.distinctBy { it.sentenceId }
  val selected = if (groups.size <= 64) groups else required + (groups - required.toSet()).take(64 - required.size)
  return selected.map { it.copy(errors = boundedErrors(it.errors)) }
}

internal fun boundedErrors(errors: List<ValidationError>) = errors.take(64).map {
  ValidationError(it.path.take(256), it.message.take(1024))
}

internal fun verified(input: SentenceInput, core: CoreAnalysis) = buildJsonObject {
  put("sentence", Json.encodeToJsonElement(input))
  put("core", core.copy(modelProfileId = "official").toJsonElement())
}

internal fun repairJob(original: String, previous: OfficialResult, payload: JsonObject) = Job("repair", buildJsonObject {
  put("originalRequestId", original); put("previousRequestId", previous.requestId); put("raw", previous.text)
  payload.forEach { (key, value) -> put(key, value) }
}, false)

private fun failure(status: Int = 0, code: String? = null, undispatched: Boolean = false): ExtensionFailure = when {
  (undispatched || status == 403) && requiresConsent(code) -> ExtensionFailure(ErrorCode.CONFIG_MISSING, CONSENT_HINT, false)
  undispatched && code == "ACCESS_REVOKED" -> ExtensionFailure(ErrorCode.AUTH_FAILED, "官方账号授权已撤销，请重新登录", false)
  undispatched && code == "QUEUE_BUSY" -> ExtensionFailure(ErrorCode.RATE_LIMITED, "官方服务队列繁忙，请稍后手动重试", false)
  undispatched && code == "RATE_LIMITED" -> ExtensionFailure(ErrorCode.RATE_LIMITED, "请求过于频繁，请稍后手动重试", false)
  undispatched && code in setOf("AI_PAUSED", "QUOTA_PAUSED", "ACCOUNT_PAUSED") ->
    ExtensionFailure(ErrorCode.CONFIG_MISSING, "官方服务未开通或已暂停，请在学习服务设置中查看状态", false)
  status == 401 || status == 403 || (undispatched && code == "UNAUTHORIZED") -> ExtensionFailure(ErrorCode.AUTH_FAILED, "请重新登录官方账号", false)
  status == 429 || code == "QUOTA_EXHAUSTED" -> ExtensionFailure(ErrorCode.RATE_LIMITED, "官方额度不足或请求受限，请查看剩余积分及重置时间", false)
  code == "UNSUPPORTED_TEMPLATE" -> ExtensionFailure(ErrorCode.CONFIG_MISSING, "请升级插件后重试", false)
  status == 413 || (undispatched && code == "INPUT_TOO_LARGE") -> ExtensionFailure(ErrorCode.SENTENCE_TOO_LONG, "官方请求过长，请缩短输入", false)
  undispatched -> ExtensionFailure(ErrorCode.NETWORK_ERROR, "官方服务未派发请求，请检查服务状态后手动重试", false)
  else -> ExtensionFailure(ErrorCode.NETWORK_ERROR, "官方请求中断，可能已扣费，请确认余额后手动重试", false)
}

private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.also { check(it.isString) }.content
private fun JsonObject.id() = string("requestId").also { check(UUID.fromString(it).toString().equals(it, true)) }

class OfficialClient internal constructor(
  private val origin: String,
  private val access: suspend (String?) -> String,
  private val current: () -> Boolean = { true },
) {
  init {
    val uri = URI(origin)
    require(uri.host != null && uri.userInfo == null && (origin == "https://${uri.rawAuthority}" ||
      origin == "http://127.0.0.1:${uri.port}"))
  }
  private companion object {
    val http: HttpClient by lazy { HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build() }
    const val IDLE = 60000L
  }
  private suspend fun guard() {
    currentCoroutineContext().ensureActive()
    if (!current()) throw CancellationException("service changed")
  }

  internal suspend fun execute(job: Job, onDelta: (String) -> Unit): OfficialResult = withContext(Dispatchers.IO) {
    val key = UUID.randomUUID().toString()
    val body = job.body()
    if (body.toByteArray().size > 262144) throw failure(413)
    var rejected: String? = null
    repeat(2) {
      guard()
      val token = try { access(rejected) } catch (e: CancellationException) { throw e }
        catch (e: dev.codetui.englishsyntax.settings.CacheOnly) {
          throw ExtensionFailure(ErrorCode.CONFIG_MISSING, e.reason, false)
        }
        catch (_: dev.codetui.englishsyntax.settings.GrantRejected) { throw failure(401) }
        catch (_: Exception) { throw ExtensionFailure(ErrorCode.NETWORK_ERROR, "官方服务连接失败，请检查网络和学习服务设置", false) }
      guard()
      try {
        val request = HttpRequest.newBuilder(URI("$origin/api/v1/ai/${job.task}"))
          .header("Authorization", "Bearer $token").header("Idempotency-Key", key)
          .header("Content-Type", "application/json").header("Cache-Control", "no-store")
          .header("Accept", if (job.stream) "text/event-stream" else "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        // A malformed gateway must not turn a bearer echo into a delta, cache value or repair input.
        val secrets = listOfNotNull(token, rejected)
        var tail = ""
        val result = exchange(request, rejected == null) { part ->
          val joined = tail + part
          check(secrets.none(joined::contains))
          // Only withhold the longest suffix that could still complete either bearer.
          val pending = secrets.maxOf { secret ->
            (minOf(joined.length, secret.length - 1) downTo 1).firstOrNull { size ->
              joined.regionMatches(joined.length - size, secret, 0, size)
            } ?: 0
          }
          tail = joined.takeLast(pending)
          if (joined.length > pending) onDelta(joined.dropLast(pending))
        }
        guard()
        if (result != null) {
          check(secrets.none(result.text::contains))
          if (tail.isNotEmpty()) onDelta(tail)
          return@withContext result
        }
        rejected = token
      } catch (e: ExtensionFailure) { throw e }
      catch (_: Exception) { guard(); throw failure() }
    }
    throw failure(401)
  }

  // null is exclusively the first explicitly undispatched 401. Interrupting send/read
  // cancels the JDK exchange; use closes the response even on a terminal SSE event.
  private suspend fun exchange(request: HttpRequest, mayRefresh: Boolean, delta: (String) -> Unit): OfficialResult? {
    val response = withTimeout(IDLE) { runInterruptible { http.send(request, HttpResponse.BodyHandlers.ofInputStream()) } }
    val status = response.statusCode()
    val sse = status == 200 && response.headers().firstValue("Content-Type").orElse("").substringBefore(';') == "text/event-stream"
    val bytes = ByteArrayOutputStream()
    fun decode() = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString().also { bytes.reset() }
    val buffer = ByteArray(8192)
    var total = 0
    var id: String? = null
    var seq = 0
    var line: String? = null
    val text = StringBuilder()
    response.body().use { input ->
      while (true) {
        val n = withTimeout(IDLE) { runInterruptible { input.read(buffer) } }
        if (n < 0) break
        total += n
        check(total <= 8 * 1024 * 1024)
        if (!sse) { bytes.write(buffer, 0, n); continue }
        for (i in 0 until n) {
          if (buffer[i].toInt() != 10) { bytes.write(buffer[i].toInt()); continue }
          val value = decode().removeSuffix("\r")
          if (value.startsWith(':')) continue
          if (value.isNotEmpty()) {
            check(value.startsWith("data:") && line == null)
            line = value.substring(5)
            continue
          }
          val event = Json.parseToJsonElement(line ?: continue).jsonObject
          line = null
          guard()
          val next = event.id()
          check(id == null || id == next)
          id = next
          check((event["seq"] ?: event["sequence"]) == JsonPrimitive(seq))
          val data = event.getValue("data").jsonObject
          when (event.string("type")) {
            "done" -> { check(text.isNotEmpty()); return OfficialResult(next, text.toString()) }
            // Heartbeats commit HTTP 200 but do not consume sequence numbers.
            "error" -> throw failure(status, data.string("code"), seq == 0 && data["dispatched"] == JsonPrimitive(false))
            "delta" -> { val part = data.string("content"); text.append(part); delta(part); seq++ }
            else -> throw failure()
          }
        }
      }
    }
    check(!sse)
    val result = Json.parseToJsonElement(decode()).jsonObject
    guard()
    val undispatched = result["dispatched"] == JsonPrimitive(false)
    if (status == 401 && mayRefresh && undispatched) return null
    if (undispatched || status != 200 || "text" !in result || "status" in result) {
      throw failure(status, result["code"]?.jsonPrimitive?.content, undispatched)
    }
    return OfficialResult(result.id(), result.string("text").also { check(it.isNotEmpty()) })
  }
}
