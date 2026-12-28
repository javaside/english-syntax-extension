package dev.codetui.englishsyntax.settings

import com.intellij.ide.BrowserUtil
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID

// Release gate, never a profile or user preference.
internal val OFFICIAL_ORIGIN: String? = null
internal class RemoteRevokeError : Exception("本地已退出，请在官网账号页撤销此设备授权")
internal data class OfficialQuota(val remaining: Long, val resetAt: Instant)

private fun encode(fields: Map<String, String>) = fields.entries.joinToString("&") {
  it.key + "=" + URLEncoder.encode(it.value, Charsets.UTF_8)
}

private class OfficialHttp(private val origin: String) {
  private val timeout = Duration.ofSeconds(15)
  private val client by lazy {
    HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build()
  }

  suspend fun send(path: String, fields: Map<String, String>, bearer: String?): String = runInterruptible {
    val request = HttpRequest.newBuilder(URI(origin + path)).timeout(timeout).header("Cache-Control", "no-store")
    if (bearer != null) request.header("Authorization", "Bearer $bearer")
    else request.header("Content-Type", "application/x-www-form-urlencoded")
      .POST(HttpRequest.BodyPublishers.ofString(encode(fields)))
    val response = client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    check(response.statusCode() in 200..299)
    response.body()
  }
}

internal class OfficialAuth(
  private val store: CredentialStore,
  val origin: String,
  private val browse: (URI) -> Unit = { BrowserUtil.browse(it.toString()) },
  private val send: suspend (String, Map<String, String>, String?) -> String = OfficialHttp(origin)::send,
) {
  init {
    val uri = URI(origin)
    require(uri.host != null && uri.userInfo == null && origin == "https://${uri.rawAuthority}")
  }

  private val namespace = "official:$origin"
  private val random = SecureRandom()
  private val base64 = Base64.getUrlEncoder().withoutPadding()
  private fun nonce() = base64.encodeToString(ByteArray(32).also(random::nextBytes))
  private val token = Regex("[a-zA-Z0-9._~+/-]+=*")
  private val commits = Mutex()
  private val refresh = Mutex()
  @Volatile var generation = 0L
    private set
  private var blocked = false
  private var listener: LoopbackCallback? = null
  private var authorizing = false
  private var cached: String? = null
  private var expires = Instant.MIN
  private var rotating: String? = null

  @Volatile var onInvalidate: () -> Unit = {}
  private var lastAccount: String? = null

  suspend fun partition(expected: Long): String? = safe {
    commits.withLock {
      check(expected == generation && !authorizing)
      if (!selected()) return@withLock null
      check(!blocked)
      checkNotNull(storedId() ?: lastAccount).also { lastAccount = it }
    }
  }

  suspend fun <T> commit(expected: Long, block: suspend () -> T): T = commits.withLock {
    check(expected == generation && !authorizing) { "服务或账号已切换" }
    block()
  }

  private fun invalidate() {
    generation++
    onInvalidate()
    cached = null
    authorizing = false
    listener?.close()
    listener = null
  }

  // No raw transport, parser or PasswordSafe exception reaches diagnostics/UI.
  private suspend fun <T> safe(work: suspend () -> T): T = withContext(Dispatchers.IO) {
    try { work() }
    catch (e: CancellationException) { throw e }
    catch (e: RemoteRevokeError) { throw e }
    catch (_: Exception) { error("授权不可用，请检查本机回环端口或重新登录") }
  }

  private suspend fun storedId() = store.get(namespace, CredentialStore.OFFICIAL_ACCOUNT)?.also {
    check(UUID.fromString(it).toString().equals(it, true))
  }

  suspend fun accountId(): String? = safe {
    refresh.withLock { commits.withLock { if (blocked || authorizing) null else storedId() } }
  }

  suspend fun official() = safe { commits.withLock { selected() } }
  private suspend fun selected() = store.get("service", CredentialStore.OFFICIAL_MODE) == "official"
  suspend fun select(official: Boolean) = safe {
    commits.withLock {
      invalidate()
      store.put("service", CredentialStore.OFFICIAL_MODE, if (official) "official" else "custom")
    }
  }

  suspend fun login(): String = safe {
    val callback = LoopbackCallback()
    callback.use {
      val gen = commits.withLock {
        invalidate()
        listener = callback
        authorizing = true
        generation
      }
      try {
        val state = nonce()
        val verifier = nonce()
        val challenge = base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        val redirect = callback.uri.toString()
        val query = encode(mapOf(
          "client_id" to "idea", "redirect_uri" to redirect, "response_type" to "code",
          "scope" to "learning quota.read", "state" to state,
          "code_challenge" to challenge, "code_challenge_method" to "S256",
        ))
        check(gen == generation)
        browse(URI("$origin/oauth2/authorize?$query"))
        val code = callback.await(state)
        exchange(gen, null, mapOf("grant_type" to "authorization_code", "redirect_uri" to redirect,
          "code_verifier" to verifier, "code" to code)).first
      } finally {
        withContext(NonCancellable) {
          commits.withLock {
            if (generation == gen) {
              // A file dialog opened during login cannot commit against the new account.
              generation++
              authorizing = false
              listener = null
            }
          }
        }
      }
    }
  }

  private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.also { check(it.isString) }.content
  private fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.also { check(!it.isString) }.long
  private suspend fun get(path: String, value: String) = Json.parseToJsonElement(send(path, emptyMap(), value)).jsonObject

  private suspend fun exchange(gen: Long, known: String?, fields: Map<String, String>): Pair<String, String> {
    check(generation == gen)
    val started = Instant.now()
    val raw = send("/oauth2/token", fields + ("client_id" to "idea"), null)
    val reply = Json.parseToJsonElement(raw).jsonObject
    val value = reply.text("access_token")
    val next = reply.text("refresh_token")
    val ttl = reply.number("expires_in")
    check(reply.text("token_type") == "Bearer" && ttl in 1..600 && token.matches(value) &&
      token.matches(next) && next != fields["refresh_token"] && gen == generation)
    val id = known ?: get("/api/v1/me", value).text("accountId")
    check(UUID.fromString(id).toString().equals(id, true))
    currentCoroutineContext().ensureActive()
    commits.withLock {
      check(gen == generation)
      persistGrant(id, next, known == null)
      lastAccount = id
      blocked = false
      cached = value
      expires = started.plusSeconds(ttl - 30)
    }
    return id to value
  }

  // Called under commits. Snapshot after rotation consumption: never restore a spent token.
  private suspend fun persistGrant(id: String, next: String, login: Boolean) {
    val old = storedId()
    val undo = mutableListOf<suspend () -> Unit>()
    suspend fun write(key: String, field: String, value: String?) {
      val before = store.get(key, field)
      if (before == value) return
      currentCoroutineContext().ensureActive()
      // PasswordSafe may mutate before throwing or observing cancellation.
      undo.add {
        if (before == null) store.delete(key, field) else store.put(key, field, before)
      }
      if (value == null) store.delete(key, field) else store.put(key, field, value)
      currentCoroutineContext().ensureActive()
    }
    try {
      write("$namespace:$id", CredentialStore.OFFICIAL_REFRESH, next)
      write(namespace, CredentialStore.OFFICIAL_ACCOUNT, id)
      if (login) write("service", CredentialStore.OFFICIAL_MODE, "official")
      if (old != null && old != id) write("$namespace:$old", CredentialStore.OFFICIAL_REFRESH, null)
      currentCoroutineContext().ensureActive()
    } catch (failure: Throwable) {
      withContext(NonCancellable) {
        for (restore in undo.asReversed()) {
          try { restore() } catch (_: Exception) { blocked = true; cached = null }
        }
      }
      throw failure
    }
  }

  suspend fun access(): String = access(null)
  suspend fun access(rejected: String?, gen: Long = generation): String {
    return safe {
      refresh.withLock {
        val (id, previous) = commits.withLock {
          check(gen == generation && !blocked && !authorizing && selected())
          cached?.let { if (it != rejected && Instant.now() < expires) return@safe it }
          cached = null
          val id = checkNotNull(storedId())
          lastAccount = id
          val key = "$namespace:$id"
          val previous = checkNotNull(store.get(key, CredentialStore.OFFICIAL_REFRESH))
          check(token.matches(previous))
          // Consume before dispatch: a lost rotation can only be recovered by a new login.
          store.delete(key, CredentialStore.OFFICIAL_REFRESH)
          store.delete(namespace, CredentialStore.OFFICIAL_ACCOUNT)
          rotating = previous
          id to previous
        }
        try {
          exchange(gen, id, mapOf("grant_type" to "refresh_token", "refresh_token" to previous)).second
        } finally {
          withContext(NonCancellable) { commits.withLock { rotating = null } }
        }
      }
    }
  }

  suspend fun quota(): OfficialQuota {
    val gen = generation
    return safe {
      val reply = get("/api/v1/quota", access())
      val remaining = reply.number("remaining")
      check(remaining >= 0 && gen == generation)
      OfficialQuota(remaining, Instant.parse(reply.text("resetAt")))
    }
  }

  suspend fun logout(expected: Long? = null, clear: suspend (String) -> Unit = {}): Unit = withContext(Dispatchers.IO) {
    val previous = try { erase(expected, clear) } catch (_: Exception) {
      error("本地凭据清除失败，请在官网撤销此设备并重试退出")
    }
    if (previous != null) {
      try { send("/oauth2/revoke", mapOf("client_id" to "idea", "token" to previous), null) }
      catch (e: CancellationException) { throw e }
      catch (_: Exception) { throw RemoteRevokeError() }
    }
  }

  private suspend fun erase(expected: Long?, clear: suspend (String) -> Unit) = withContext(NonCancellable) {
    commits.withLock {
      check(expected == null || expected == generation)
      invalidate()
      blocked = true
      val id = storedId() ?: lastAccount ?: return@withLock rotating
      val key = "$namespace:$id"
      val value = try { store.get(key, CredentialStore.OFFICIAL_REFRESH) }
      finally { store.delete(key, CredentialStore.OFFICIAL_REFRESH) }
      store.delete(namespace, CredentialStore.OFFICIAL_ACCOUNT)
      lastAccount = null
      clear(id)
      value ?: rotating
    }
  }
}
