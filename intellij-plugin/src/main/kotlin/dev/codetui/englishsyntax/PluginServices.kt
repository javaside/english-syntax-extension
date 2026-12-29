package dev.codetui.englishsyntax

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import dev.codetui.englishsyntax.analysis.AnalysisService
import dev.codetui.englishsyntax.model.OfficialClient
import dev.codetui.englishsyntax.settings.OfficialAuth
import dev.codetui.englishsyntax.session.PreviewSessionManager
import dev.codetui.englishsyntax.cache.AnalysisCache
import dev.codetui.englishsyntax.model.CapabilityWriter
import dev.codetui.englishsyntax.model.OpenAiCompatibleClient
import dev.codetui.englishsyntax.scheduler.RequestScheduler
import dev.codetui.englishsyntax.settings.Capability
import dev.codetui.englishsyntax.settings.CapabilityState
import dev.codetui.englishsyntax.settings.PasswordSafeCredentialStore
import dev.codetui.englishsyntax.settings.ProfileRepository
import dev.codetui.englishsyntax.settings.ProfileState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * 应用级模型客户端服务。CapabilityWriter 把探测到的降级位写回 ProfileState,
 * 与 Chrome 端「只持久化否定态」的套路一致。
 */
@Service(Service.Level.APP)
class ModelClientService {
  val client: OpenAiCompatibleClient by lazy {
    OpenAiCompatibleClient(
      credentials = PasswordSafeCredentialStore(),
      capabilityWriter = RepositoryCapabilityWriter(),
    )
  }

  class RepositoryCapabilityWriter : CapabilityWriter {
    override suspend fun markJsonSchemaUnsupported(profileId: String) =
      mark(profileId, Capability.JSON_SCHEMA, CapabilityState.UNSUPPORTED)

    override suspend fun markStreamUnsupported(profileId: String) =
      mark(profileId, Capability.STREAM, CapabilityState.UNSUPPORTED)

    override suspend fun markReasoningUnsupported(profileId: String) =
      mark(profileId, Capability.REASONING_CONTROL, CapabilityState.UNSUPPORTED)

    private fun mark(profileId: String, capability: Capability, state: CapabilityState) {
      runCatching { service<ProfileRepository>().updateCapability(profileId, capability, state) }
    }
  }
}

/**
 * 应用级分析服务:SQLite 缓存放在 IDE 系统目录下,调度器并发与 Chrome 端默认一致。
 * Profile 快照由 repository.active() 提供,预览会话在 start 时刻取快照。
 */
@Service(Service.Level.APP)
class AnalysisServiceService : com.intellij.openapi.Disposable {
  internal val partitions = AnalysisCache.Partitions(PathManager.getSystemDir().resolve("english-syntax-learning"),
    service<ProfileState>().state.cacheLimitMb * 1024L * 1024L)
  internal val routes by lazy {
    val repo = service<ProfileRepository>()
    ServiceRoutes(partitions, repo.officialAuth, repo::officialSelected, service<ModelClientService>().client)
  }
  override fun dispose() = partitions.close()
}

/** One immutable route per preview or settings operation, including custom sessions. */
internal class ServiceRoutes(
  private val partitions: AnalysisCache.Partitions,
  private val auth: OfficialAuth?,
  private val selected: suspend () -> Boolean,
  private val custom: OpenAiCompatibleClient,
  private val gatewayFactory: (Long, () -> Boolean) -> OfficialClient = { generation, current ->
    val owner = checkNotNull(auth)
    OfficialClient(owner.origin, { owner.learningAccess(it, generation) }, current)
  },
) {
  private val scheduler = RequestScheduler(concurrency = 4)
  internal inner class Snapshot(val generation: Long, val cache: AnalysisCache) {
    fun current() = generation == (auth?.generation ?: 0L)
    suspend fun <T> commit(block: suspend () -> T): T = if (auth == null) block() else auth.commit(generation, block)
  }

  suspend fun capture(expected: Long = auth?.generation ?: 0L): Snapshot {
    val account = if (auth != null) auth.partition(expected) else {
      check(!selected()) { "官方服务暂不可用，请重新登录" }
      null
    }
    return Snapshot(expected, partitions.open(account)).also { check(it.current()) }
  }

  suspend fun binding(): PreviewSessionManager.Binding {
    val snapshot = capture()
    val gateway = snapshot.cache.officialAccount?.let { gatewayFactory(snapshot.generation, snapshot::current) }
    val port = AnalysisService(custom, snapshot.cache, scheduler, official = gateway, current = snapshot::current,
      commit = { snapshot.commit(it) })
    return dev.codetui.englishsyntax.session.PreviewSessionManager.Binding(port, gateway != null, snapshot::current,
      emptyCustomCache = gateway == null && snapshot.cache.stats().entries == 0)
  }
}

/**
 * 应用级会话管理器。scope 随应用生命周期;每个 preview 的子 Job 在
 * PreviewSessionManager 内部创建与取消。
 */
@Service(Service.Level.APP)
class PreviewSessionManagerService {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

  /**
   * F6 AUTH_FAILED 暂停表：与 manager 同生命周期（应用级单例）。指纹经
   * ProfileRepository 组装（apiKey 与自定义头都在 PasswordSafe，suspend 读取）；
   * 设置页的解除路径（保存指纹比较/测试连接成功/删除清理）也取这同一实例。
   */
  val pauseRegistry: dev.codetui.englishsyntax.session.ProfilePauseRegistry by lazy {
    val repository = service<ProfileRepository>()
    dev.codetui.englishsyntax.session.ProfilePauseRegistry(
      fingerprintOf = { profileId ->
        dev.codetui.englishsyntax.session.ProfilePauseRegistry.credentialFingerprint(repository, profileId)
      },
    )
  }

  val manager: dev.codetui.englishsyntax.session.PreviewSessionManager by lazy {
    val repository = service<ProfileRepository>()
    dev.codetui.englishsyntax.session.PreviewSessionManager(
      scope = scope,
      analysis = null,
      binding = { service<AnalysisServiceService>().routes.binding() },
      profileProvider = { repository.active() },
      pauseRegistry = pauseRegistry,
    ).also { repository.officialAuth?.onInvalidate = it::invalidateSessions }
  }
}
