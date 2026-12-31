package dev.codetui.englishsyntax.settings

import com.intellij.openapi.util.JDOMUtil
import com.intellij.util.xmlb.XmlSerializer
import kotlinx.coroutines.*
import java.net.*
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.*

class OfficialAuthTest {
  private val id = "12345678-1234-1234-1234-123456789abc"
  private val vault = mutableMapOf<Pair<String, String>, String>()
  private var deleteFails = false
  private var afterPut: suspend (String) -> Unit = {}

  @Test fun serviceNoticesOfferTheRightNextStep() {
    val root = java.io.File("src/main/kotlin/dev/codetui/englishsyntax")
    val ui = root.resolve("settings/EnglishSyntaxConfigurable.kt").readText()
    assertFalse(Regex("回环端口|密码保险箱|模型供应商|预算").containsMatchIn(ui))
    for (hint in listOf("登录未完成", "退出未完成", "切换未完成", "必要上下文", "不自动扫描", "官网账号页")) assertContains(ui, hint)
    val notice = root.resolve("actions/ActionNotifier.kt").readText()
    assertFalse(notice.contains("请先登录"))
    assertContains(notice, "使用自配模型请确认已配置并激活")
    for (action in listOf("StartSyntaxLearningAction", "ParseHoveredBlockAction")) {
      val source = root.resolve("actions/$action.kt").readText()
      assertFalse(source.contains("默认 JCEF 预览") || source.contains("SQLite 缓存初始化"))
    }
    assertContains(ui, "perform(ServiceOperation.LOGIN) { auth!!.login() }")
    assertContains(ui, "perform(ServiceOperation.LOGOUT) { auth.logout(displayedGeneration) }")
    assertEquals(3, Regex("perform\\(ServiceOperation.SWITCH\\)").findAll(ui).count())
    assertFalse(ServiceView(ServiceAction.CUSTOM, "", false, true).hint.contains("官方"))
  }

  @Test fun denialConsumesOnlyMatchingState() = runBlocking {
    val listener = LoopbackCallback()
    val pending = async { runCatching { listener.await("ok") } }
    withContext(Dispatchers.IO) {
      assertTrue(request(listener.uri, "state=x&error=access_denied").contains("400"))
      assertTrue(request(listener.uri, "state=ok&error=access_denied&error_description=private").contains("200"))
    }
    val failure = withTimeout(2000) { pending.await() }.exceptionOrNull()
    assertNotNull(failure)
    assertFalse(failure.toString().contains("private"))
    assertFails { request(listener.uri, "state=ok&code=abc") }
    Unit
  }

  @Test fun failedSwitchRestoresOldAccountAndMode() = runBlocking {
    val old = "12345678-1234-1234-1234-123456789abd"
    val ns = "official:https://test.invalid"
    vault[ns to CredentialStore.OFFICIAL_ACCOUNT] = old
    vault["$ns:$old" to CredentialStore.OFFICIAL_REFRESH] = "old"
    vault["p" to CredentialStore.API_KEY_FIELD] = "custom-key"
    auth.select(false)
    val before = vault.toMap()
    afterPut = { if (it == CredentialStore.OFFICIAL_MODE) { afterPut = {}; error("refresh0") } }
    assertFalse(assertFails { login() }.toString().contains("refresh0"))
    assertEquals(before, vault)
    assertEquals(old, auth.accountId())
  }

  @Test fun cancelledWriteLeavesNoLogin() = runBlocking {
    val written = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    afterPut = { if (it == CredentialStore.OFFICIAL_REFRESH) { written.complete(Unit); release.await() } }
    val pending = async { login() }
    withTimeout(4000) { written.await() }
    pending.cancel()
    release.complete(Unit)
    pending.join()
    assertTrue(vault.isEmpty())
    assertNull(auth.accountId())
  }

  @Test fun failedRotationDoesNotRestoreConsumedToken() = runBlocking {
    login()
    afterPut = { if (it == CredentialStore.OFFICIAL_ACCOUNT) error("refresh1") }
    assertFails { auth.access("access0") }
    assertFalse(vault.keys.any { it.second == CredentialStore.OFFICIAL_REFRESH })
    assertNull(auth.accountId())
  }
  private val store = object : CredentialStore {
    override suspend fun get(profileId: String, field: String) = vault[profileId to field]
    override suspend fun put(profileId: String, field: String, value: String) {
      vault[profileId to field] = value
      afterPut(field)
    }
    override suspend fun delete(profileId: String, field: String) {
      if (deleteFails) error("refresh0")
      vault.remove(profileId to field)
    }
  }
  private val state = ProfileState()
  private val repo = ProfileRepository(state, store)
  private var refreshCalls = 0
  private var lose = false
  private var offline = false
  private var revoked = ""
  private var delayExchange: CompletableDeferred<Unit>? = null
  private val exchanging = CompletableDeferred<Unit>()
  private val opened = CompletableDeferred<URI>()
  private var challenge = ""
  private var status = "AVAILABLE"
  private var denied = false

  @Test fun recheckCannotTurnCacheOnlyGestureIntoPaidScan() = runBlocking {
    login()
    status = "PAUSED"
    auth.serviceView(false)
    val gen = auth.generation
    var resets = 0
    auth.onInvalidate = { resets++ }
    status = "AVAILABLE"
    val ready = auth.serviceView(false)
    assertEquals(ServiceAction.SAMPLE, ready.primary)
    assertContains(ready.primary.label, "可选")
    assertContains(ready.hint, "Markdown 预览")
    assertContains(ready.hint, "Alt+T")
    assertContains(ready.hint, "开始句法学习")
    assertEquals(1, resets)
    assertFails { auth.learningAccess(null, gen) }
    assertEquals("access0", auth.learningAccess(null, auth.generation))
  }

  private var remaining = "12"
  private var limitReason = ""

  @Test fun signedBalanceHintExplainsSettlementAndReset() {
    val hint = ServiceView(ServiceAction.RECHECK, "", true, cacheReason = Availability.EXHAUSTED.reason).hint
    for (term in listOf("按实际", "负数", "UTC", "不结转", "缓存")) assertContains(hint, term)
  }

  @Test fun signedBalanceGatesOnlyNewRequestsUntilRecheck() = runBlocking {
    login()
    for ((balance, state) in listOf(-7L to "EXHAUSTED", -1L to "AVAILABLE", 0L to "AVAILABLE")) {
      remaining = balance.toString()
      status = state
      val view = auth.serviceView(false)
      assertEquals(ServiceAction.RECHECK, view.primary)
      assertContains(view.message, "剩余 $balance 积分")
      assertContains(view.message, "今日积分不足")
      assertContains(view.hint, "缓存")
      assertEquals(id, auth.partition(auth.generation))
      assertEquals(Availability.EXHAUSTED.reason, assertFailsWith<CacheOnly> {
        auth.learningAccess(null, auth.generation)
      }.reason)
    }
    remaining = "1"
    assertEquals(ServiceAction.SAMPLE, auth.serviceView(false).primary)
    assertEquals("access0", auth.learningAccess(null, auth.generation))
    assertEquals(0, refreshCalls)
  }

  @Test fun signedQuotaStillRequiresAnIntegerAndPreservesPause() = runBlocking {
    login()
    status = "PAUSED"
    remaining = "-3"
    assertEquals(-3L, auth.quota().remaining)
    assertContains(auth.serviceView(false).message, "已暂停")
    for (invalid in listOf("\"-3\"", "-1.5", "null")) {
      remaining = invalid
      assertFails { auth.quota() }
    }
  }
  @Test fun consentPauseKeepsGrantAndRecoversOnRecheck() = runBlocking {
    login()
    status = "PAUSED"
    for (reason in listOf("SCOPE", "UNKNOWN", "CONSENT_REQUIRED", "SUPPLIER_CHANGED")) {
      limitReason = ",\"limitReason\":\"$reason\""
      val view = auth.serviceView(false)
      assertEquals(ServiceAction.RECHECK, view.primary)
      assertEquals(id, auth.partition(auth.generation))
      val expected = if (reason in setOf("SCOPE", "UNKNOWN")) "官方服务已暂停" else "请前往官网账号页确认数据处理"
      assertContains(view.message, expected)
      assertEquals(expected, assertFailsWith<CacheOnly> { auth.learningAccess(null, auth.generation) }.reason)
    }
    status = "AVAILABLE"
    assertEquals(ServiceAction.SAMPLE, auth.serviceView(false).primary)
    assertEquals("access0", auth.learningAccess(null, auth.generation))
    assertEquals(0, refreshCalls)
  }

  @Test fun firstLearningUsesOneActionWithoutRevealingIdentity() = runBlocking {
    val first = auth.serviceView(false)
    assertEquals(ServiceAction.LOGIN, first.primary)
    assertFalse(first.custom || first.account)
    assertFalse(first.message.contains("API Key"))
    assertTrue(auth.serviceView(true).custom)
    login()
    assertTrue(auth.official())
    for ((code, reason) in mapOf("AVAILABLE" to "可用", "NOT_CONFIGURED" to "未开通", "PAUSED" to "暂停", "EXHAUSTED" to "今日积分不足，请在账号与用量中查看重置时间")) {
      status = code
      val view = auth.serviceView(true)
      assertEquals(if (code == "AVAILABLE") ServiceAction.SAMPLE else ServiceAction.RECHECK, view.primary)
      assertFalse(view.custom || view.toString().contains(id))
      assertContains(view.message, reason)
      assertContains(view.message, "12 积分")
      assertContains(view.message, "重置")
      if (code != "AVAILABLE") assertFails { auth.learningAccess(null, auth.generation) }
    }
    offline = true
    assertContains(auth.serviceView(false).message, "离线")
    assertEquals(id, auth.accountId())
    offline = false
    denied = true
    val expired = auth.serviceView(false)
    assertEquals(ServiceAction.REAUTHORIZE, expired.primary)
    assertContains(expired.message, "失效")
    assertEquals(id, auth.partition(auth.generation))
    auth.select(false)
    assertTrue(auth.serviceView(false).custom)
    assertEquals(1, refreshCalls)
  }
  private val auth = OfficialAuth(store, "https://test.invalid", { url -> opened.complete(url) }) { path, form, bearer ->
    when (path) {
      "/api/v1/me" -> { check(bearer == "access0"); """{"accountId":"$id"}""" }
      "/api/v1/quota" -> {
        check(!javax.swing.SwingUtilities.isEventDispatchThread())
        check(bearer == "access$refreshCalls")
        if (offline) throw java.io.IOException("access0")
        if (denied) throw GrantRejected()
        """{"remaining":$remaining,"resetAt":"2030-01-01T00:00:00Z","serviceStatus":"$status"$limitReason}"""
      }
      "/oauth2/revoke" -> {
        check(form["client_id"] == "idea")
        revoked = form.getValue("token")
        if (offline) error("refresh0")
        ""
      }
      else -> {
        check(path == "/oauth2/token" && form["client_id"] == "idea")
        if (form["grant_type"] == "refresh_token") {
          refreshCalls++
          check(form["refresh_token"] == "refresh0")
          delay(20)
          if (lose) error("refresh0")
        } else {
          check(form["code"] == "abc" && form["grant_type"] == "authorization_code")
          val hash = MessageDigest.getInstance("SHA-256").digest(form.getValue("code_verifier").toByteArray())
          check(Base64.getUrlEncoder().withoutPadding().encodeToString(hash) == challenge)
          exchanging.complete(Unit)
          delayExchange?.await()
        }
        """{"access_token":"access$refreshCalls","refresh_token":"refresh$refreshCalls","expires_in":600,"token_type":"Bearer"}"""
      }
    }
  }

  private fun request(uri: URI, query: String, host: String = uri.authority, path: String = uri.path) =
    Socket(uri.host, uri.port).use {
      it.soTimeout = 2000
      it.getOutputStream().write("GET $path?$query HTTP/1.1\r\nHost: $host\r\n\r\n".toByteArray())
      it.getInputStream().bufferedReader().readLine()
    }

  private suspend fun login() = coroutineScope {
    val pending = async { auth.login() }
    val url = withTimeout(3000) { opened.await() }
    assertEquals("https://test.invalid/oauth2/authorize", url.toString().substringBefore('?'))
    val q = url.rawQuery.split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8) }
    assertEquals("idea", q["client_id"])
    assertEquals("learning quota.read", q["scope"])
    assertEquals("S256", q["code_challenge_method"])
    challenge = q.getValue("code_challenge")
    val uri = URI(q.getValue("redirect_uri"))
    assertEquals("http://127.0.0.1:${uri.port}/oauth/callback", uri.toString())
    val query = "state=${q.getValue("state")}&code=abc"
    assertTrue(request(uri, query, "localhost:${uri.port}").contains("400"))
    assertTrue(request(uri, query, path = "/oauth/callback/").contains("400"))
    assertTrue(request(uri, "state=x&code=abc").contains("400"))
    assertTrue(request(uri, "$query&code=z").contains("400"))
    assertTrue(request(uri, query).contains("200"))
    val result = pending.await()
    assertFails { request(uri, query) }
    result
  }

  @Test fun oneCallbackPerGrant() = runBlocking {
    assertNull(repo.officialAuth)
    repo.save(ModelProfile("p", "custom", "https://custom.invalid", "m", emptySet(), 30000, JsonSchemaSupport.UNKNOWN), "key")
    assertEquals(id, login())
    assertEquals(12L, auth.quota().remaining)
    assertTrue(vault.any { it.key.first.contains(id) && it.value == "refresh0" })
    assertFalse(vault.containsValue("access0"))
    assertFalse(JDOMUtil.writeElement(XmlSerializer.serialize(state.state)!!).contains(Regex("refresh0|access0")))
    assertEquals("p", repo.active()?.id)
    assertEquals("key", repo.apiKey("p"))
    val (key, field) = vault.entries.single { it.value == "refresh0" }.key
    state.state.profiles.add(StoredProfile(id = key, headers = mutableMapOf("X-Test" to field)))
    assertTrue(repo.headerValues(key).isEmpty())
    assertEquals(listOf("access1", "access1"), List(2) { async { auth.access("access0") } }.awaitAll())
    assertEquals(1, refreshCalls)
    auth.logout()
    assertEquals("refresh1", revoked)
    assertNull(auth.accountId())
    assertFails { auth.access() }
    assertEquals(1, refreshCalls)
  }

  @Test fun lostRotationNeverReplays() = runBlocking {
    login()
    auth.select(false)
    assertFails { auth.access() }
    auth.select(true)
    lose = true
    repeat(2) { assertFalse(assertFails { auth.access() }.toString().contains("refresh0")) }
    assertEquals(1, refreshCalls)
    assertNull(auth.accountId())
  }

  @Test fun logoutWinsLateExchange() = runBlocking {
    delayExchange = CompletableDeferred()
    val pending = async { runCatching { login() } }
    withTimeout(4000) { exchanging.await() }
    auth.logout()
    delayExchange!!.complete(Unit)
    assertTrue(pending.await().isFailure)
    val accountAfterLateCallback = auth.accountId()
    assertNull(accountAfterLateCallback)
    assertFalse(vault.containsValue("refresh0"))
  }

  @Test fun failedEraseBlocksRefreshAndWarns() = runBlocking {
    login()
    deleteFails = true
    val error = assertFails { auth.logout() }
    assertTrue(error.message.orEmpty().contains("官网"))
    assertFalse(error.toString().contains("refresh0"))
    auth.select(true)
    assertFails { auth.access() }
    assertEquals(0, refreshCalls)
    assertNull(auth.accountId())
  }

  @Test fun defaultBuildOffersCustomWithoutShowingLoginOrOverridingOfficialChoice() = runBlocking {
    val first = repo.serviceView()
    assertFalse(first.custom)
    assertEquals(ServiceAction.CUSTOM, first.primary)
    login()
    assertFalse(repo.serviceView().custom)
    assertTrue(repo.officialSelected())
    repo.selectCustom()
    assertTrue(repo.serviceView().custom)
    assertFalse(repo.officialSelected())
  }

  @Test fun disabledBuildStillKnowsOfficialSelection() = runBlocking {
    login()
    assertNull(repo.officialAuth)
    assertTrue(repo.officialSelected())
    auth.select(false)
    assertFalse(repo.officialSelected())
  }

  @Test fun offlineLogoutDeletesBeforeWarning() = runBlocking {
    login()
    offline = true
    assertFailsWith<RemoteRevokeError> { auth.logout() }
    assertNull(auth.accountId())
    assertFalse(vault.containsValue("refresh0"))
  }

  @Test fun occupiedTimeoutAndCancellationCloseListener() = runBlocking {
    val listener = LoopbackCallback()
    val uri = listener.uri
    assertFailsWith<BindException> { LoopbackCallback(uri.port).close() }
    assertFails { listener.await("state", 80) }
    assertFails { request(uri, "") }
    val pending = launch { auth.login() }
    val url = withTimeout(3000) { opened.await() }
    pending.cancelAndJoin()
    val callback = URI(URLDecoder.decode(url.rawQuery.substringAfter("redirect_uri=").substringBefore('&'), Charsets.UTF_8))
    assertFails { request(callback, "") }
    Unit
  }
}
