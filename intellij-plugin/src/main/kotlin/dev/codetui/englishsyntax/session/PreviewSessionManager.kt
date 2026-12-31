package dev.codetui.englishsyntax.session

import dev.codetui.englishsyntax.analysis.AnalysisServicePort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 项目级会话管理：每个 preview 一个 PreviewSession（child Job 随 preview 消亡）。
 * activePreview 决定优先级映射；Profile 快照在 start 时下发。
 */
class PreviewSessionManager(
  private val scope: CoroutineScope,
  private val analysis: AnalysisServicePort?,
  private val profileProvider: () -> dev.codetui.englishsyntax.settings.ModelProfile?,
  /** F6 AUTH_FAILED 暂停表（profile 级事实，随应用而非 preview 存活）；默认空表门直通。 */
  private val pauseRegistry: ProfilePauseRegistry = ProfilePauseRegistry { null },
  /** 云端朗读语音源仓库;null=用时才构造(默认构造走 service(),无平台测试环境会 NPE)。 */
  private val ttsRepository: dev.codetui.englishsyntax.settings.TtsSourceRepository? = null,
  private val binding: (suspend () -> Binding)? = null,
) {
  class Binding(val port: AnalysisServicePort, val official: Boolean, val current: () -> Boolean,
                val emptyCustomCache: Boolean) {
    constructor(port: AnalysisServicePort, official: Boolean, current: () -> Boolean) : this(port, official, current, false)
  }

  internal fun needsSetup(route: Binding?) = route?.emptyCustomCache == true && profileProvider() == null
  private val resets = mutableMapOf<String, () -> Unit>()
  private val ports = mutableMapOf<String, AnalysisServicePort>()
  @Volatile private var epoch = 0L

  @Synchronized internal fun invalidateSessions() {
    epoch++
    pending.clear()
    sessions.keys.toList().forEach { id ->
      val port = ports.getValue(id)
      val document = sessions.getValue(id).documentId
      scope.launch { port.cancelDocument(document) }
      runCatching { sessions[id]?.stop() }
      runCatching { resets[id]?.invoke() }
      disposePreview(id)
    }
  }

  @Synchronized internal fun attachReset(id: String, session: PreviewSession, reset: () -> Unit) {
    check(sessions[id] === session)
    resets[id] = reset
  }
  internal fun ttsSource(): dev.codetui.englishsyntax.settings.TtsSourceRepository =
    ttsRepository ?: dev.codetui.englishsyntax.settings.TtsSourceRepository()
  private val sessions = LinkedHashMap<String, PreviewSession>()
  private val sessionJobs = LinkedHashMap<String, Job>()

  @Volatile
  var activePreviewId: String? = null

  // Each gesture gets a ticket; stopping a preview drops all its tickets, even before first wire.
  private val pending = mutableMapOf<String, MutableSet<Any>>()

  @Synchronized internal fun hasPendingBinding(previewId: String) = previewId in pending

  @Synchronized private fun consume(previewId: String, ticket: Any): Boolean {
    val tickets = pending[previewId] ?: return false
    val accepted = tickets.remove(ticket)
    if (tickets.isEmpty()) pending.remove(previewId)
    return accepted
  }

  @Synchronized internal fun withBinding(previewId: String, ready: (Binding?) -> Unit, failed: () -> Unit) {
    val resolve = binding ?: return ready(null)
    val captured = epoch
    val ticket = Any()
    pending.getOrPut(previewId) { mutableSetOf() }.add(ticket)
    scope.launch(kotlinx.coroutines.Dispatchers.IO) {
      val route = try { resolve() } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
      } catch (_: Exception) { null }
      javax.swing.SwingUtilities.invokeLater {
        synchronized(this@PreviewSessionManager) {
          if (!consume(previewId, ticket) || scope.coroutineContext[Job]?.isActive == false || epoch != captured) return@invokeLater
          if (route == null) failed() else if (route.current()) ready(route)
        }
      }
    }.invokeOnCompletion { cause -> if (cause != null) consume(previewId, ticket) }
  }

  fun obtain(previewId: String, sender: HostSender, blockRequester: BlockRequester): PreviewSession =
    obtainBound(previewId, sender, null, blockRequester)

  internal fun obtainBound(
    previewId: String,
    sender: HostSender,
    route: Binding?,
    blockRequester: BlockRequester,
  ): PreviewSession {
    val captured = epoch
    return synchronized(this) {
      check(captured == epoch && route?.current?.invoke() != false)
      sessions.getOrPut(previewId) {
        val job = Job(scope.coroutineContext[Job])
        sessionJobs[previewId] = job
        val port = route?.port ?: checkNotNull(analysis)
        ports[previewId] = port
        val guarded = HostSender { json ->
          synchronized(this) {
            val restoring = json["type"] == kotlinx.serialization.json.JsonPrimitive("RESTORE_ALL")
            if (job.isActive && (restoring || (captured == epoch && route?.current?.invoke() != false))) sender.send(json)
          }
        }
        val official = route?.official == true
        PreviewSession(
          previewId, CoroutineScope(scope.coroutineContext + job), port, guarded, blockRequester,
          pauseRegistry = if (official) ProfilePauseRegistry { null } else pauseRegistry,
          ttsRepositoryProvider = ttsRepository?.let { repo -> { repo } },
          speaker = if (official) dev.codetui.englishsyntax.tts.ProcessSpeechSpeaker() else null,
          documentId = if (binding == null) "$previewId-doc" else "$previewId-doc:$captured",
        ).also { session ->
          session.currentProfile = if (official) dev.codetui.englishsyntax.model.officialProfile else profileProvider()
        }
      }
    }
  }

  fun setActive(previewId: String) {
    activePreviewId = previewId
  }

  fun isActive(previewId: String): Boolean = activePreviewId == previewId

  fun start(previewId: String, sender: HostSender, blockRequester: BlockRequester) {
    setActive(previewId)
    obtain(previewId, sender, blockRequester).start()
  }

  fun pause(previewId: String) {
    sessions[previewId]?.pause()
  }

  fun resume(previewId: String) {
    sessions[previewId]?.resume()
  }

  @Synchronized fun stop(previewId: String) {
    pending.remove(previewId)
    sessions[previewId]?.stop()
  }

  /** F3 绕缓存整屏重析：仅会话 RUNNING 时生效（会话内部自判，非 RUNNING 静默拒）。 */
  fun reanalyzeAll(previewId: String) {
    sessions[previewId]?.reanalyzeAll()
  }

  fun onGenerationChanged(previewId: String, generation: Int) {
    sessions[previewId]?.onGenerationChanged(generation)
  }

  @Synchronized fun disposePreview(previewId: String) {
    pending.remove(previewId)
    resets.remove(previewId)
    val port = ports.remove(previewId) ?: analysis ?: return
    val document = sessions[previewId]?.documentId ?: "$previewId-doc"
    // Use the manager's long-lived scope; session cancellation must not swallow cleanup.
    scope.launch { port.cancelDocument("$document:chat") }
    sessions.remove(previewId)?.dispose()
    sessionJobs.remove(previewId)?.cancel()
    if (activePreviewId == previewId) activePreviewId = null
  }

  /** 测试可见：preview 会话的 Job（钉住 disposePreview「先取消 chat 命名空间、后取消 job」的顺序）。 */
  internal fun sessionJobForTest(previewId: String): Job? = sessionJobs[previewId]

  @Synchronized fun disposeAll() {
    pending.clear()
    sessions.keys.toList().forEach { disposePreview(it) }
  }

  @Synchronized fun session(previewId: String): PreviewSession? = sessions[previewId]

  /** 自配快照更新不能改变已绑定的官方路由。 */
  @Synchronized fun refreshProfile() {
    val profile = profileProvider()
    sessions.values.forEach {
      if (it.currentProfile !== dev.codetui.englishsyntax.model.officialProfile) it.currentProfile = profile
    }
  }

  fun launchInScope(block: suspend () -> Unit) {
    scope.launch { block() }
  }
}
