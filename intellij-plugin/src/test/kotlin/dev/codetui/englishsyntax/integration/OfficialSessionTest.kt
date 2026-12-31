package dev.codetui.englishsyntax.integration

import com.sun.net.httpserver.HttpServer
import dev.codetui.englishsyntax.analysis.*
import dev.codetui.englishsyntax.cache.*
import dev.codetui.englishsyntax.contract.FixtureLoader
import dev.codetui.englishsyntax.domain.*
import dev.codetui.englishsyntax.language.tokenize
import dev.codetui.englishsyntax.model.*
import dev.codetui.englishsyntax.model.Job
import dev.codetui.englishsyntax.scheduler.RequestScheduler
import dev.codetui.englishsyntax.session.*
import dev.codetui.englishsyntax.settings.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*

class OfficialSessionTest {
  private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
  private val calls = CopyOnWriteArrayList<Pair<String, JsonObject>>()
  private val keys = CopyOnWriteArrayList<String>()
  private val replies = java.util.concurrent.ConcurrentLinkedQueue<Pair<Int,String>>()
  private val fixture = Json.parseToJsonElement(FixtureLoader.text("official-ai-v1.json")).jsonObject
  private val dir = Files.createTempDirectory("official")
  private val partitions = AnalysisCache.Partitions(dir, 5000000)
  private val scheduler = RequestScheduler(concurrency = 4)
  private val origin = "http://127.0.0.1:${server.address.port}"
  private val id = UUID.randomUUID().toString()
  private val input = SentenceInput("s", "Go!", tokenize("Go!"))
  private val core = """{"sentences":[{"sentenceId":"s","components":[{"startToken":0,"endToken":0,"role":"PREDICATE","translation":"走"}]}]}"""
  private var rotations = 0
  private val client = OfficialClient(origin, { if (it != null) rotations++; "access$rotations" })
  private fun reply(text: String) = replies.add(200 to buildJsonObject {
    put("requestId", UUID.randomUUID().toString()); put("text", text)
  }.toString())
  private fun events(vararg indexes: Int) = indexes.joinToString("") { "data: ${fixture.getValue("sse").jsonArray[it]}\n\n" }
  private val release = java.util.concurrent.CountDownLatch(1)

  @BeforeTest fun start() {
    server.createContext("/api/v1/ai/") { e -> e.use {
      check(e.requestHeaders.getFirst("Authorization").startsWith("Bearer access"))
      keys.add(UUID.fromString(e.requestHeaders.getFirst("Idempotency-Key")).toString())
      calls.add(e.requestURI.path.substringAfterLast('/') to Json.parseToJsonElement(e.requestBody.reader().readText()).jsonObject)
      val (status, body) = replies.poll() ?: (503 to "{}")
      e.responseHeaders.add("Content-Type", if (body.startsWith("data:") || body.startsWith(':')) "text/event-stream;charset=UTF-8" else "application/json")
      e.sendResponseHeaders(status, 0)
      e.responseBody.write(body.toByteArray()); e.responseBody.flush()
      if (body == events(0)) {
        release.await(5, java.util.concurrent.TimeUnit.SECONDS)
        e.responseBody.write(events(1).toByteArray())
      }
    } }
    server.start()
  }
  @AfterTest fun close() {
    release.countDown(); server.stop(0); partitions.close(); dir.toFile().deleteRecursively()
  }

  private val heartbeat = ": waiting\r\n\r\n: ping\n\n"
  private fun queuedError(data: String) = heartbeat +
    """data: {"requestId":"$id","seq":0,"type":"error","data":$data}""" + "\n\n"

  @Test fun queuedRefusalsAreTerminal() = runBlocking {
    val cases = mapOf(
      "QUEUE_BUSY" to ErrorCode.RATE_LIMITED, "RATE_LIMITED" to ErrorCode.RATE_LIMITED,
      "QUOTA_EXHAUSTED" to ErrorCode.RATE_LIMITED, "QUOTA_PAUSED" to ErrorCode.CONFIG_MISSING,
      "CONSENT_REQUIRED" to ErrorCode.CONFIG_MISSING, "SUPPLIER_CHANGED" to ErrorCode.CONFIG_MISSING,
      "ACCESS_REVOKED" to ErrorCode.AUTH_FAILED, "AI_PAUSED" to ErrorCode.CONFIG_MISSING,
      "UNAUTHORIZED" to ErrorCode.AUTH_FAILED, "INPUT_TOO_LARGE" to ErrorCode.SENTENCE_TOO_LONG,
      "ACCOUNT_PAUSED" to ErrorCode.CONFIG_MISSING, "NEW_REFUSAL" to ErrorCode.NETWORK_ERROR,
    )
    for ((code, expected) in cases) {
      val data = """{"code":"$code","message":"access0","dispatched":false}"""
      for (stream in listOf(true, false)) {
        replies.add(200 to if (stream) queuedError(data) else "   $data")
        val error = assertFailsWith<ExtensionFailure> {
          client.execute(Job("core", buildJsonObject {}, stream)) { fail("unexpected delta") }
        }
        assertEquals(expected, error.code, code)
        assertFalse(error.retryable)
        assertFalse("扣费" in error.message || "access0" in error.message)
        if (requiresConsent(code)) assertEquals(CONSENT_HINT, error.message)
      }
    }
    assertEquals(cases.size * 2, calls.size)
    assertEquals(0, rotations)
  }

  @Test fun heartbeatsDoNotImplyRefusalOrDispatch() = runBlocking {
    val job = Job("core", buildJsonObject {})
    replies.add(200 to heartbeat + events(0,1))
    assertEquals("文本", client.execute(job) {}.text)
    replies.add(200 to """    {"requestId":"$id","text":"ok"}""")
    assertEquals("ok", client.execute(Job("repair", buildJsonObject {}, false)) {}.text)
    for (body in listOf(heartbeat, "   ", queuedError("""{"code":"QUEUE_BUSY","dispatched":true}"""),
      queuedError("""{"code":"QUEUE_BUSY","dispatched":false}""").replace(id, "invalid"))) {
      replies.add(200 to body)
      assertContains(assertFailsWith<ExtensionFailure> { client.execute(job) {} }.message, "可能已扣费")
    }
  }

  @Test fun replayAndRetry() = runBlocking {
    replies.add(401 to """{"dispatched":false}""")
    for (v in fixture.getValue("vectors").jsonArray.map { it.jsonObject }) {
      val task = v.getValue("task").jsonPrimitive.content
      if (task == "sentence-details") continue
      val request = v.getValue("request").jsonObject
      replies.add(200 to events(0,1))
      val result = client.execute(Job(task, request.getValue("payload").jsonObject)) { assertEquals("文本", it) }
      assertEquals("文本", result.text)
      assertEquals(task to request, calls.last())
    }
    assertEquals(1, rotations); assertEquals(keys.first(), keys[1]); assertEquals(6, keys.toSet().size)
    val job = Job("core", buildJsonObject {})
    for ((status,body) in listOf(401 to "{}", 401 to """{"dispatched":true}""", 200 to events(0,2),
      200 to """{"requestId":"$id","status":"DONE","usage":1}""", 429 to "{}", 200 to events(1))) {
      replies.add(status to body)
      val error = assertFailsWith<ExtensionFailure> { client.execute(job) {} }
      assertFalse(error.retryable)
      if (status == 200) assertContains(error.message, "可能已扣费")
    }
    assertEquals(13, calls.size); assertEquals(1, rotations)
  }

  @Test fun splitEchoNeverReleasesPrefixToChat() = runBlocking {
    fun stream(vararg parts: String) = parts.mapIndexed { index, part ->
      "data: {\"requestId\":\"$id\",\"seq\":$index,\"type\":\"delta\",\"data\":{\"content\":\"$part\"}}\n\n"
    }.joinToString("") + "data: {\"requestId\":\"$id\",\"seq\":${parts.size},\"type\":\"done\",\"data\":{}}\n\n"
    val job = Job("chat", buildJsonObject {})
    val seen = mutableListOf<String>()
    replies.add(401 to """{"dispatched":false}""")
    for (suffix in listOf("0", "1")) {
      replies.add(200 to stream("安全ac", "cess", suffix))
      assertFailsWith<ExtensionFailure> { client.execute(job) { seen.add(it) } }
      assertEquals(listOf("安全"), seen)
      seen.clear()
    }
    replies.add(200 to stream("安全ac", "tionac"))
    assertEquals("安全actionac", client.execute(job) { seen.add(it) }.text)
    assertEquals("安全actionac", seen.joinToString(""))
  }

  @Test fun consentIsNotAnAuthFailureAndNeverRotates() = runBlocking {
    for (code in listOf("CONSENT_REQUIRED", "SUPPLIER_CHANGED", "REVOKED")) {
      replies.add(403 to """{"code":"$code","message":"access0","dispatched":false}""")
      val error = assertFailsWith<ExtensionFailure> { client.execute(Job("core", buildJsonObject {})) {} }
      if (code == "REVOKED") assertEquals(ErrorCode.AUTH_FAILED, error.code)
      else {
        assertEquals(ErrorCode.CONFIG_MISSING, error.code)
        assertEquals("请前往官网账号页确认数据处理", error.message)
      }
      assertFalse(error.retryable)
    }
    assertEquals(3, calls.size)
    assertEquals(0, rotations)
  }

  @Test fun pausedGatewayIsNotALostPaidStream() = runBlocking {
    replies.add(503 to """{"code":"AI_PAUSED","dispatched":false}""")
    val failure = assertFailsWith<ExtensionFailure> { client.execute(Job("core", buildJsonObject {})) {} }
    assertContains(failure.message.orEmpty(), "学习服务设置")
    assertEquals(1, calls.size)
    assertEquals(0, rotations)
  }

  @Test fun firstGestureOffersSetupInsteadOfScanningEmptyCache() = runBlocking {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val routes = dev.codetui.englishsyntax.ServiceRoutes(partitions, null, { false }, OpenAiCompatibleClient())
    val manager = PreviewSessionManager(scope, null, { null }, binding = routes::binding)
    val scripts = CopyOnWriteArrayList<String>()
    val panel = dev.codetui.englishsyntax.markdown.EnglishSyntaxPreviewPanel(transportOverride = dev.codetui.englishsyntax.markdown.HostMessageTransport { scripts.add(it) })
    try {
      val result = CompletableDeferred<Boolean>()
      PreviewSessionConnector.start(panel, manager, failed = { result.complete(true) }) { result.complete(false) }
      assertTrue(withTimeout(3000) { result.await() })
      val hover = CompletableDeferred<Unit>()
      PreviewSessionConnector.parseHovered(panel, manager) { hover.complete(Unit) }
      withTimeout(3000) { hover.await() }
      assertFalse(panel.autoScan)
      assertTrue(scripts.isEmpty())
      assertNull(manager.session(panel.previewId))
    } finally { scope.cancel() }
  }

  @Test fun staleTargetNeverStartsAfterBinding() = runBlocking {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val service = AnalysisService(OpenAiCompatibleClient(), partitions.open(id), scheduler, official = client)
    val manager = PreviewSessionManager(scope, null, { null }, binding = { PreviewSessionManager.Binding(service, true) { true } })
    val panel = dev.codetui.englishsyntax.markdown.EnglishSyntaxPreviewPanel(transportOverride = dev.codetui.englishsyntax.markdown.HostMessageTransport {})
    val checked = CompletableDeferred<Unit>()
    try {
      PreviewSessionConnector.start(panel, manager, targetCurrent = { checked.complete(Unit); false })
      withTimeout(3000) { checked.await() }
      javax.swing.SwingUtilities.invokeAndWait { assertFalse(panel.autoScan) }
      assertNull(manager.session(panel.previewId))
    } finally { scope.cancel() }
  }

  @Test fun stopFencesOnlyPendingBindingsForThatPreview() = runBlocking {
    val parent = SupervisorJob()
    val scope = CoroutineScope(parent + Dispatchers.Default)
    val gate = CompletableDeferred<Unit>()
    val service = AnalysisService(OpenAiCompatibleClient(), partitions.open(id), scheduler, official = client)
    val manager = PreviewSessionManager(scope, null, { null }, binding = {
      gate.await()
      PreviewSessionManager.Binding(service, true) { true }
    })
    fun panel() = dev.codetui.englishsyntax.markdown.EnglishSyntaxPreviewPanel(
      transportOverride = dev.codetui.englishsyntax.markdown.HostMessageTransport {})
    val stopped = panel()
    val other = panel()
    try {
      PreviewSessionConnector.start(stopped, manager)
      PreviewSessionConnector.parseHovered(stopped, manager)
      PreviewSessionConnector.start(other, manager)
      val pending = parent.children.toList()
      manager.stop(stopped.previewId)
      gate.complete(Unit)
      withTimeout(3000) { pending.joinAll() }
      javax.swing.SwingUtilities.invokeAndWait {}
      assertTrue(other.autoScan)
      assertFalse(stopped.autoScan)
      assertNull(manager.session(stopped.previewId))
      val restarted = CompletableDeferred<Unit>()
      PreviewSessionConnector.start(stopped, manager) { restarted.complete(Unit) }
      withTimeout(3000) { restarted.await() }
      assertTrue(stopped.autoScan)
    } finally { scope.cancel() }
  }

  @Test fun stopAlsoDropsHoverAwaitingBundleInjection() = runBlocking {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val service = AnalysisService(OpenAiCompatibleClient(), partitions.open(id), scheduler, official = client)
    val manager = PreviewSessionManager(scope, service, { null })
    val scripts = CopyOnWriteArrayList<String>()
    val panel = dev.codetui.englishsyntax.markdown.EnglishSyntaxPreviewPanel(
      transportOverride = dev.codetui.englishsyntax.markdown.HostMessageTransport { scripts.add(it) })
    try {
      PreviewSessionConnector.parseHovered(panel, manager)
      manager.stop(panel.previewId)
      panel.injectForTest()
      assertFalse(scripts.any { it.startsWith("window.__englishSyntaxParseHoveredBlock&&") })
      PreviewSessionConnector.parseHovered(panel, manager)
      assertTrue(scripts.last().startsWith("window.__englishSyntaxConsumeHover"))
    } finally { scope.cancel() }
  }

  @Test fun bindingDoesNotRunOnEdt() = runBlocking {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val observed = CompletableDeferred<Boolean>()
    val allowBinding = CompletableDeferred<Unit>()
    val started = CompletableDeferred<Boolean>()
    val service = AnalysisService(OpenAiCompatibleClient(), partitions.open(id), scheduler, official = client)
    val manager = PreviewSessionManager(scope, null, { null }, binding = {
      observed.complete(javax.swing.SwingUtilities.isEventDispatchThread())
      withTimeout(5000) { allowBinding.await() }
      PreviewSessionManager.Binding(service, true) { true }
    })
    val panel = dev.codetui.englishsyntax.markdown.EnglishSyntaxPreviewPanel(transportOverride = dev.codetui.englishsyntax.markdown.HostMessageTransport {})
    try {
      val returned = CompletableDeferred<Unit>()
      javax.swing.SwingUtilities.invokeLater {
        PreviewSessionConnector.start(panel, manager) { started.complete(javax.swing.SwingUtilities.isEventDispatchThread()) }
        returned.complete(Unit)
      }
      withTimeout(3000) {
        assertFalse(observed.await())
        returned.await()
        assertNull(manager.session(panel.previewId))
        allowBinding.complete(Unit)
        assertTrue(started.await())
      }
    } finally {
      manager.invalidateSessions()
      scope.cancel()
    }
  }

  @Test fun echoedAccessNeverReachesCallbacksOrCache() = runBlocking {
    val service = AnalysisService(OpenAiCompatibleClient(), partitions.open(id), scheduler, official = client)
    val seen = mutableListOf<String>()
    replies.add(200 to events(0,1).replace("文本", "access0"))
    val result = service.analyzeCore(officialProfile,"d",listOf(input),onStreamedComponent = StreamedComponentSink { _, c -> seen.add(c.toString()) })
    assertEquals(1,calls.size)
    assertFalse(seen.toString().contains("access0"))
    assertFalse(result.toString().contains("access0"))
    assertEquals(0,partitions.open(id).stats().entries)
  }

  @Test fun allOperationsAndRawRepair() = runBlocking {
    val service = AnalysisService(OpenAiCompatibleClient(), partitions.open(id), scheduler, official = client)
    val raw = "  {\"sentences\":[]}\n"
    reply(raw); reply("broken"); reply(core)
    val result = service.analyzeCore(officialProfile, "d", listOf(input)).result.single()
    assertEquals(raw, calls[1].second["payload"]!!.jsonObject["raw"]!!.jsonPrimitive.content)
    assertEquals("broken", calls[2].second["payload"]!!.jsonObject["raw"]!!.jsonPrimitive.content)
    assertTrue(service.analyzeCore(officialProfile, "d", listOf(input)).cacheHit)
    reply("""{"sentenceId":"s","focus":{"startToken":0,"endToken":0},"structures":[{"startToken":0,"endToken":0,"role":"动词","explanation":"动词"}],"grammarPoints":[],"explanation":"动词"}""")
    service.analyzeDetail(officialProfile,"d",input,result,TokenRange(0,0))
    reply("{}"); reply(core)
    service.analyzeWithFeedback(officialProfile,"d",input,result,"检查")
    assertNotNull(calls.last().second["payload"]!!.jsonObject["correction"])
    replies.add(200 to events(0,1).replace("sequence", "seq"))
    assertEquals("文本",service.chat(officialProfile,"d","c",input,result,null,emptyList(),"why"))
    assertEquals(listOf("core","repair","repair","detail","correction","repair","chat"),calls.map { it.first })
    assertEquals(2, partitions.open(id).stats().entries)
    assertFalse(calls.toString().contains("prompt"))
  }

  @Test fun duplicateStreamThenOfflineInAnotherBlock() = runBlocking {
    val service = AnalysisService(OpenAiCompatibleClient(), partitions.open(id), scheduler, official = client)
    val seen = CompletableDeferred<Unit>()
    replies.add(200 to events(0))
    val first = async { service.chat(officialProfile,"d","c",input,Json.decodeFromJsonElement<CoreAnalysis>(
      JsonObject(Json.parseToJsonElement(core).jsonObject["sentences"]!!.jsonArray.single().jsonObject +
        ("modelProfileId" to JsonPrimitive("official")))),null,emptyList(),"why") { seen.complete(Unit) } }
    withTimeout(3000) { seen.await() }
    val duplicate = async(start = CoroutineStart.UNDISPATCHED) {
      service.chat(officialProfile,"d","c",input,CoreAnalysis(sentenceId="s",components=listOf(
        CoreComponent(0,0,GrammarRole.PREDICATE,"走")),modelProfileId="official"),null,emptyList(),"why")
    }
    release.countDown()
    assertEquals(first.await(),duplicate.await()); assertEquals(1,calls.size)
    reply(core)
    service.analyzeCore(officialProfile,"d",listOf(input))
    replies.add(429 to "{}")
    val other = input.copy(sentenceId = "another")
    val cached = service.analyzeCore(officialProfile,"d",listOf(other))
    assertTrue(cached.cacheHit); assertEquals("another",cached.result.single().sentenceId)
    assertEquals(2,calls.size)
    val denied = service.analyzeCore(officialProfile,"d",listOf(other),bypassCache = true)
    assertEquals(ErrorCode.RATE_LIMITED,denied.failures.single().error.code); assertEquals(3,calls.size)
  }

  @Test fun mixedRepairFailureKeepsGoodSibling() = runBlocking {
    val service = AnalysisService(OpenAiCompatibleClient(),partitions.open(id),scheduler,official = client)
    reply(core)
    replies.add(429 to "{}")
    val result = service.analyzeCore(officialProfile,"d",listOf(input, SentenceInput("t","Stop!",tokenize("Stop!"))))
    val payload = calls.last().second.getValue("payload").jsonObject
    assertEquals(2,payload.getValue("sentences").jsonArray.size)
    assertEquals(JsonPrimitive("t"),payload.getValue("groups").jsonArray.single().jsonObject["sentenceId"])
    assertEquals("s",result.result.single().sentenceId)
    assertEquals("t",result.failures.single().sentenceId)
    assertEquals(ErrorCode.RATE_LIMITED,result.failures.single().error.code)
  }

  @Test fun visibilityDoesNotRetryLostStream() = runBlocking {
    val service = AnalysisService(OpenAiCompatibleClient(),partitions.open(id),scheduler,official = client)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val failed = CompletableDeferred<Unit>()
    val session = PreviewSessionManager(scope,service,{officialProfile}).obtain("pv",HostSender {
      if (it["type"] == JsonPrimitive("CORE_ERROR")) failed.complete(Unit)
    }) {}
    replies.add(200 to events(0,2))
    session.parseExplicitBlock("b","Go!")
    withTimeout(3000) { failed.await() }
    session.onVisibleBlocks(listOf("b" to "Go!"))
    session.flushBatch(false)
    assertEquals(SentencePhase.FAILED,session.sentences.values.single().phase)
    assertEquals(1,calls.size)
    scope.cancel()
  }

  @Test fun boundedGroupsKeepLastSentence() {
    val errors = List(90) { ValidationError("x", "bad") }
    val groups = List(90) { RepairErrorGroup("a",it,"duplicate",errors) } + RepairErrorGroup("b",null,"missing",errors)
    val bounded = boundedGroups(groups)
    assertEquals(64,bounded.size); assertEquals(setOf("a","b"),bounded.map { it.sentenceId }.toSet())
    assertTrue(bounded.all { it.errors.size == 64 })
  }

  @Test fun accountEpochFencesExportAndLogout() = runBlocking {
    val values = mutableMapOf<Pair<String,String>,String>()
    val store = object : CredentialStore {
      override suspend fun get(profileId: String, field: String) = values[profileId to field]
      override suspend fun put(profileId: String, field: String, value: String) { values[profileId to field] = value }
      override suspend fun delete(profileId: String, field: String) { values.remove(profileId to field) }
    }
    val auth = OfficialAuth(store,"https://test.invalid",send = { _,_,_ -> "{}" })
    store.put("official:https://test.invalid",CredentialStore.OFFICIAL_ACCOUNT,id)
    auth.select(true)
    val routes = dev.codetui.englishsyntax.ServiceRoutes(partitions, auth, { true }, OpenAiCompatibleClient()) { _, current ->
      OfficialClient(origin, { "access0" }, current)
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val manager = PreviewSessionManager(scope,null,{ null },binding = routes::binding)
    auth.onInvalidate = manager::invalidateSessions
    val ready = CompletableDeferred<Unit>()
    val scripts = CopyOnWriteArrayList<String>()
    val panel = dev.codetui.englishsyntax.markdown.EnglishSyntaxPreviewPanel(transportOverride = dev.codetui.englishsyntax.markdown.HostMessageTransport {
      scripts.add(it)
      if ("CORE_RESULT" in it) ready.complete(Unit)
    })
    val started = CompletableDeferred<Unit>()
    PreviewSessionConnector.start(panel,manager) { started.complete(Unit) }
    withTimeout(3000) { started.await() }
    manager.refreshProfile()
    assertSame(officialProfile,manager.session(panel.previewId)?.currentProfile)
    val page = """{"version":1,"type":"PARSE_BLOCK","previewId":"${panel.previewId}","generation":0,"blockId":"b","text":"Go!"}"""
    reply(core.replace("\"s\"","\"s-b-0\""))
    panel.onPageMessage(page)
    withTimeout(3000) { ready.await() }
    assertEquals(1,calls.size)
    val captured = routes.capture()
    val export = CacheTransfer.exportJson(captured.cache)
    auth.select(false)
    assertFalse(panel.autoScan); assertTrue(panel.generation > 0); assertNull(manager.session(panel.previewId))
    assertTrue(scripts.any { "RESTORE_ALL" in it })
    assertContains(scripts.last(),", false);")
    assertFalse(scripts.toString().contains("access0"))
    val connected = CompletableDeferred<Unit>()
    PreviewSessionConnector.connect(panel,manager) { connected.complete(Unit) }
    withTimeout(3000) { connected.await() }
    panel.onPageMessage(page)
    assertTrue(manager.session(panel.previewId)!!.sentences.isEmpty())
    var published = false
    assertFails { captured.commit { published = export.isNotEmpty() } }
    assertFalse(published)
    assertEquals(0,routes.capture().cache.stats().entries)
    auth.select(true)
    assertEquals(1,routes.capture().cache.stats().entries)
    auth.logout { partitions.open(it).clear() }
    assertEquals(0,partitions.open(id).stats().entries)
    assertFails { routes.capture() }
    assertFails { dev.codetui.englishsyntax.ServiceRoutes(partitions,null,{true},OpenAiCompatibleClient()).capture() }
    scope.cancel()
  }

  @Test fun switchInvalidatesCallbacks() = runBlocking {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val cache = partitions.open(id)
    val service = AnalysisService(OpenAiCompatibleClient(),cache,scheduler,official = client)
    val manager = PreviewSessionManager(scope,service,{ officialProfile })
    val ready = CompletableDeferred<Unit>(); val streaming = CompletableDeferred<Unit>()
    val messages = CopyOnWriteArrayList<JsonObject>()
    val session = manager.obtain("p",HostSender {
      messages.add(it)
      when (it["type"]!!.jsonPrimitive.content) {
        "CORE_RESULT" -> ready.complete(Unit)
        "CHAT_STREAM" -> streaming.complete(Unit)
      }
    }) {}
    reply(core.replace("\"s\"","\"s-b-0\""))
    session.parseExplicitBlock("b", "Go!")
    withTimeout(4000) { ready.await() }
    replies.add(200 to events(0))
    session.launchChatAsk("c",session.sentences.keys.single(),null,emptyList(),"why")
    withTimeout(4000) { streaming.await() }
    manager.invalidateSessions()
    withTimeout(3000) { while (scheduler.activeCountForTest() != 0) yield() }
    val cancelledChat = release.count == 1L && !session.sentences.any()
    release.countDown()
    val staleCallbacks = messages.dropWhile { it["type"]!!.jsonPrimitive.content != "RESTORE_ALL" }.drop(1).size
    val other = partitions.open(UUID.randomUUID().toString())
    val export = CacheTransfer.exportJson(cache)
    assertIs<ImportReport.Failure>(CacheTransfer.importCacheFile(other,export))
    assertIs<ImportReport.Failure>(CacheTransfer.importCacheFile(partitions.open(null),export))
    val otherAccountRows = other.stats().entries
    assertEquals(0, staleCallbacks); assertEquals(0, otherAccountRows); assertTrue(cancelledChat)
    assertEquals(1, cache.stats().entries); assertEquals(2,calls.size)
    scope.cancel()
  }
}
