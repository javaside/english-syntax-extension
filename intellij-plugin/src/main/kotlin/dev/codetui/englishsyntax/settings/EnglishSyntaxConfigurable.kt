package dev.codetui.englishsyntax.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindIntText
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import dev.codetui.englishsyntax.AnalysisServiceService
import dev.codetui.englishsyntax.EnglishSyntaxBundle
import dev.codetui.englishsyntax.PreviewSessionManagerService
import dev.codetui.englishsyntax.actions.ActionNotifier
import dev.codetui.englishsyntax.cache.CacheTransfer
import dev.codetui.englishsyntax.cache.ImportReport
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** 硅基流动预置音色(与 Chrome options 页同表;请求时拼模型前缀,这里只存短名)。 */
private val TTS_VOICES = listOf("anna", "alex", "benjamin", "charles", "david", "diana")

class EnglishSyntaxConfigurable(
  private val repository: ProfileRepository = service(),
  private val profileState: ProfileState = service(),
  private val connectionProbe: ConnectionProbe = ServiceConnectionProbe(),
  private val cacheOperations: CacheOperations = ServiceCacheOperations(),
  private val clearConfirmation: ClearConfirmation = DialogClearConfirmation(),
  private val cacheTransfer: CacheTransferOperations = ServiceCacheTransferOperations(),
  private val transferUi: CacheTransferUi = IdeaCacheTransferUi(),
  private val background: BackgroundDispatcher = BackgroundDispatcher { task ->
    ApplicationManager.getApplication().executeOnPooledThread { task() }
  },
  private val profileRefresh: ProfileRefresh = ProfileRefresh {
    service<PreviewSessionManagerService>().manager.refreshProfile()
  },
  private val pauseControl: PauseControl = ServicePauseControl(),
  /** 云端朗读语音源(独立于 profile);null = 用时才构造(默认构造走 service(),测试环境会 NPE)。 */
  private val ttsRepository: TtsSourceRepository? = null,
  /** 「测试语音」的合成 seam:生产打真端点,测试注入 fake。 */
  private val ttsTester: suspend (dev.codetui.englishsyntax.tts.TtsSourceConfig, String) -> ByteArray =
    { config, text -> dev.codetui.englishsyntax.tts.HttpTtsFetcher(config, text) },
) : BoundConfigurable(EnglishSyntaxBundle.message("settings.display.name")) {

  data class CacheSummary(val entries: Int, val estimatedBytes: Long)

  interface CacheOperations {
    suspend fun stats(): CacheSummary
    suspend fun clear()
  }

  fun interface ClearConfirmation {
    fun confirm(): Boolean
  }

  private class ServiceCacheOperations : CacheOperations {
    override suspend fun stats(): CacheSummary {
      val route = service<AnalysisServiceService>().routes.capture()
      val stats = route.commit { route.cache.stats() }
      return CacheSummary(stats.entries, stats.estimatedBytes)
    }

    override suspend fun clear() {
      val route = service<AnalysisServiceService>().routes.capture()
      route.commit { route.cache.clear() }
    }
  }

  private class DialogClearConfirmation : ClearConfirmation {
    override fun confirm(): Boolean = Messages.showYesNoDialog(
      EnglishSyntaxBundle.message("settings.cache.clear.confirmation"),
      EnglishSyntaxBundle.message("settings.cache.clear.title"),
      Messages.getQuestionIcon(),
    ) == Messages.YES
  }

  /** F4 缓存导入导出的 IO 抽象：包装 CacheTransfer 与文件读写，只允许在后台线程调用。 */
  interface CacheTransferOperations {
    /** 导出全部缓存到 path；返回导出条数。IO 失败抛异常。 */
    suspend fun exportTo(path: Path): Int

    /** 从 path 读取并导入；格式/版本问题以 [ImportReport.Failure] 返回，IO 失败抛异常。 */
    suspend fun importFrom(path: Path): ImportReport
  }

  private fun transferSnapshot(): CacheTransferOperations = if (cacheTransfer is ServiceCacheTransferOperations)
    ServiceCacheTransferOperations(repository.officialAuth?.generation ?: 0L) else cacheTransfer

  private class ServiceCacheTransferOperations(private val generation: Long = 0) : CacheTransferOperations {
    override suspend fun exportTo(path: Path): Int {
      val route = service<AnalysisServiceService>().routes.capture(generation)
      val entries = route.cache.stats().entries
      val text = CacheTransfer.exportJson(route.cache)
      route.commit { Files.writeString(path, text) }
      return entries
    }

    override suspend fun importFrom(path: Path): ImportReport {
      val route = service<AnalysisServiceService>().routes.capture(generation)
      val text = Files.readString(path)
      return route.commit { CacheTransfer.importCacheFile(route.cache, text) }
    }
  }

  /** F4 文件选择与结果 balloon 的抽象：对话框留在 EDT，balloon（Notifications.Bus）线程安全。 */
  interface CacheTransferUi {
    fun chooseExportFile(): Path?

    fun chooseImportFile(): Path?

    fun balloon(text: String, error: Boolean)
  }

  private class IdeaCacheTransferUi : CacheTransferUi {
    override fun chooseExportFile(): Path? {
      val descriptor = FileSaverDescriptor(
        "Export analysis cache",
        "English Syntax Learning cache exchange file",
        "json",
      )
      return FileChooserFactory.getInstance()
        .createSaveFileDialog(descriptor, null as Project?)
        .save(null as VirtualFile?, "english-syntax-cache.json")
        ?.file
        ?.toPath()
    }

    override fun chooseImportFile(): Path? {
      val descriptor = FileChooserDescriptorFactory.createSingleFileDescriptor("json")
      return FileChooser.chooseFile(descriptor, null as Project?, null)?.toNioPath()
    }

    override fun balloon(text: String, error: Boolean) {
      if (error) ActionNotifier.warn(null, text) else ActionNotifier.info(null, text)
    }
  }

  /** 设置页后台线程派发（EDT 规矩：导入导出的 IO 不得占用 EDT）；测试捕获以断言派发形态。 */
  fun interface BackgroundDispatcher {
    fun dispatch(task: () -> Unit)
  }

  /** F5：profile 切换/保存后刷新已开会话的 profile 快照（无会话时是幂等 no-op）。 */
  fun interface ProfileRefresh {
    fun refresh()
  }

  /**
   * F6：AUTH_FAILED 暂停表的解除路径（保存后指纹比较 / 测试连接成功 / profile 删除）。
   * 生产实现指向应用级 ProfilePauseRegistry；测试注入记录桩。
   */
  interface PauseControl {
    /**
     * 凭据指纹变化时解除；返回是否真的解除。指纹组装要读 PasswordSafe——只能在后台
     * 线程调用（未暂停时内部短路，无凭据读取）。
     */
    suspend fun releaseIfFingerprintChanged(profileId: String): Boolean

    /** 无条件解除（测试连接成功 / profile 删除清理；纯内存操作）。 */
    fun release(profileId: String)
  }

  private class ServicePauseControl : PauseControl {
    override suspend fun releaseIfFingerprintChanged(profileId: String): Boolean =
      service<PreviewSessionManagerService>().pauseRegistry.releaseIfFingerprintChanged(profileId)

    override fun release(profileId: String) =
      service<PreviewSessionManagerService>().pauseRegistry.release(profileId)
  }

  /** 测试连接的抽象：生产打真模型探测，测试注入假实现。 */
  fun interface ConnectionProbe {
    suspend fun probe(profile: ModelProfile): ConnectionProbeResult
  }

  data class ConnectionProbeResult(val success: Boolean, val message: String)

  /** 生产实现：先保存 profile（probe 要从 PasswordSafe 拿 key），再调模型客户端。 */
  private class ServiceConnectionProbe : ConnectionProbe {
    override suspend fun probe(profile: ModelProfile): ConnectionProbeResult {
      val client = service<dev.codetui.englishsyntax.ModelClientService>().client
      return try {
        when (client.probeJsonCapability(profile)) {
          dev.codetui.englishsyntax.settings.JsonSchemaSupport.SUPPORTED ->
            ConnectionProbeResult(true, "Connection OK, JSON schema supported")
          dev.codetui.englishsyntax.settings.JsonSchemaSupport.UNSUPPORTED ->
            ConnectionProbeResult(true, "Connection OK, JSON schema unsupported (compatibility mode)")
          else -> ConnectionProbeResult(true, "Connection OK")
        }
      } catch (error: Exception) {
        ConnectionProbeResult(false, error.message ?: error.javaClass.simpleName)
      }
    }
  }

  data class Form(
    var id: String = "",
    var name: String = "",
    var baseUrl: String = "",
    var model: String = "",
    var headers: String = "",
    var timeoutMs: Int = 30_000,
    var apiKey: String = "",
    var cacheLimitMb: Int = 50,
    var streamRendering: Boolean = true,
    var ttsEnabled: Boolean = false,
    var ttsBaseUrl: String = "https://api.siliconflow.cn/v1",
    var ttsModel: String = "FunAudioLLM/CosyVoice2-0.5B",
    var ttsVoice: String = "anna",
    var ttsApiKey: String = "",
  )

  val form = Form(cacheLimitMb = profileState.state.cacheLimitMb, streamRendering = profileState.state.streamRendering)
  var actionStatus: String = ""
    private set
  var cacheStatus: String = ""
    private set
  private var baseline = form.copy()

  /** 状态反馈可见组件；createPanel 时绑定。 */
  private var statusLabel: javax.swing.JLabel? = null
  private var cacheStatusLabel: javax.swing.JLabel? = null

  /** 注入优先;默认实现要 service(),拖到真正读写配置时才构造。 */
  private fun tts(): TtsSourceRepository = ttsRepository ?: TtsSourceRepository()

  private fun setStatus(text: String) {
    actionStatus = text
    val label = statusLabel ?: return
    if (javax.swing.SwingUtilities.isEventDispatchThread()) label.text = text
    else javax.swing.SwingUtilities.invokeLater { if (label === statusLabel && actionStatus == text) label.text = text }
  }

  private fun setCacheStatus(text: String) {
    cacheStatus = text
    cacheStatusLabel?.text = text
  }

  private var customVisible = repository.officialAuth == null
  // Apply must complete before Settings closes. Pump modal events while IO unlocks the vault.
  private fun <T> settingsIo(work: suspend () -> T): T {
    fun run() = runBlocking(kotlinx.coroutines.Dispatchers.IO) { work() }
    if (statusLabel == null || !javax.swing.SwingUtilities.isEventDispatchThread()) return run()
    return com.intellij.openapi.progress.ProgressManager.getInstance().runProcessWithProgressSynchronously(
      com.intellij.openapi.util.ThrowableComputable<T, Exception> { run() }, "更新句法学习设置", false, null as Project?)
  }

  init {
    // No vault access while constructing the configurable on the EDT.
    if (!javax.swing.SwingUtilities.isEventDispatchThread()) resetForm()
  }

  private var loginJob: kotlinx.coroutines.Job? = null
  private var statusRevision = 0

  override fun disposeUIResources() {
    statusRevision++
    loginJob?.cancel()
    super.disposeUIResources()
  }

  private enum class ServiceOperation(val failure: String) {
    READ("无法读取学习服务，请点击“重新检查”。"),
    LOGIN("登录未完成，请检查网络后重试，并在浏览器中完成授权。"),
    LOGOUT("退出未完成，请在官网账号页撤销此设备授权，再重试退出。"),
    SWITCH("切换未完成，请重新打开设置，确认当前学习服务后再试。"),
  }

  override fun createPanel() = panel {
    customVisible = false
    val auth = repository.officialAuth
    val status = javax.swing.JLabel("正在读取学习服务…")
    var showCustom: (Boolean) -> Unit = {}
    var cacheReady: (Boolean) -> Unit = {}
    var loaded = false
    var view: ServiceView? = null
    var displayedGeneration = auth?.generation
    val primary = javax.swing.JButton().apply { isVisible = false }
    var renderLinks: (ServiceView?) -> Unit = {}
    fun perform(operation: ServiceOperation = ServiceOperation.READ, action: suspend () -> Unit = {}) {
      val login = operation == ServiceOperation.LOGIN
      val revision = ++statusRevision
      val expected = displayedGeneration
      val job = kotlinx.coroutines.Job()
      loginJob = if (login) job else null
      status.text = if (login) "请在系统浏览器中授权…" else "正在读取学习服务…"
      primary.isVisible = false
      renderLinks(null)
      showCustom(false)
      cacheReady(false)
      val needsLoad = !loaded
      background.dispatch {
        var generation = expected
        var warning = ""
        var stats = "暂无缓存信息"
        var snapshot: Form? = null
        val next = try {
          runBlocking(job) {
            try {
              if (expected == auth?.generation) action()
            } catch (e: RemoteRevokeError) {
              warning = e.message.orEmpty()
            } catch (_: Exception) {
              warning = operation.failure
            }
            generation = auth?.generation
            val state = repository.serviceView()
            generation = state.revision ?: generation
            if (state.custom && needsLoad) snapshot = readForm()
            stats = runCatching { cacheOperations.stats().let { "${it.entries} entries, ${formatBytes(it.estimatedBytes)}" } }.getOrDefault(stats)
            state
          }
        } catch (_: Exception) {
          ServiceView(ServiceAction.RECHECK, ServiceOperation.READ.failure, false)
        } finally { job.complete() }
        javax.swing.SwingUtilities.invokeLater {
          if (revision != statusRevision) return@invokeLater
          displayedGeneration = auth?.generation
          if (generation != displayedGeneration) return@invokeLater perform()
          showCustom(next.custom)
          snapshot?.let { installForm(it); this@EnglishSyntaxConfigurable.reset(); loaded = true }
          view = next
          status.text = next.message
          setStatus(warning)
          setCacheStatus(stats)
          cacheReady(true)
          primary.text = next.primary.label
          primary.isVisible = !next.custom || auth != null
          renderLinks(next)
        }
      }
    }
    fun browse(path: String) { auth?.let { com.intellij.ide.BrowserUtil.browse(it.origin + path) } }
    primary.addActionListener {
      when (view?.primary) {
        ServiceAction.LOGIN, ServiceAction.REAUTHORIZE -> perform(ServiceOperation.LOGIN) { auth!!.login() }
        ServiceAction.SAMPLE -> browse("/sample")
        ServiceAction.OFFICIAL -> perform(ServiceOperation.SWITCH) { auth!!.select(true) }
        ServiceAction.CUSTOM -> perform(ServiceOperation.SWITCH) { repository.selectCustom() }
        else -> perform()
      }
    }
    group("账号与学习服务（立即生效）") {
      row { cell(status) }
      if (auth != null) {
        row { label("登录后可查询积分，不自动扫描。个人积分大于 0 才能发起新请求；追问和全站用量另有限额。") }
        row { label("使用官方服务解析时，文本及必要上下文会发给平台和合作方。数据处理详情见官网账号页。") }
        row { label("每日积分与 Chrome 共享；官方仅本地朗读。退出保留缓存，清除请在退出前单独操作。") }
      }
      row { cell(primary) }
      val hint = javax.swing.JLabel()
      row { cell(hint) }
      if (auth != null) {
        val account = row {
          link("账号与用量") { browse("/account") }
          link("退出账号") { perform(ServiceOperation.LOGOUT) { auth.logout(displayedGeneration) } }
        }.visible(false)
        val custom = row { link("自行配置模型") { perform(ServiceOperation.SWITCH) { auth.select(false) } } }.visible(false)
        renderLinks = { state ->
          account.visible(state?.account == true)
          custom.visible(state?.custom == false)
          hint.text = state?.hint.orEmpty()
        }
      }
    }
    val profiles = group(EnglishSyntaxBundle.message("settings.profile.group")) {
      row(EnglishSyntaxBundle.message("settings.profile.active")) {
        button(EnglishSyntaxBundle.message("settings.profile.new")) { newProfile() }
      }
      // 已存 profile 列表：saveForm/deleteForm 后调 refreshPanel() 重建整个面板。
      row {
        label("") // 占位：profile 按钮行由 refreshProfileButtons 动态生成
          .visible(false)
      }
      row(EnglishSyntaxBundle.message("settings.profile.name")) {
        textField().bindText(form::name).align(AlignX.FILL)
      }
      row(EnglishSyntaxBundle.message("settings.profile.baseUrl")) {
        textField().bindText(form::baseUrl).align(AlignX.FILL)
      }
      row(EnglishSyntaxBundle.message("settings.profile.model")) {
        textField().bindText(form::model).align(AlignX.FILL)
      }
      row(EnglishSyntaxBundle.message("settings.profile.headers")) {
        textArea()
          .bindText(form::headers)
          .align(AlignX.FILL)
          .comment(EnglishSyntaxBundle.message("settings.profile.headers.comment"))
      }
      row(EnglishSyntaxBundle.message("settings.profile.timeout")) {
        intTextField(5_000..120_000).bindIntText(form::timeoutMs).align(AlignX.FILL)
      }
      row(EnglishSyntaxBundle.message("settings.profile.apiKey")) {
        passwordField().bindText(form::apiKey).align(AlignX.FILL)
      }
      row {
        button(EnglishSyntaxBundle.message("settings.profile.save")) { saveForm() }
        button(EnglishSyntaxBundle.message("settings.profile.testConnection")) { runConnectionAction() }
        button(EnglishSyntaxBundle.message("settings.profile.activate")) { activateForm() }
      }
    }
    val behavior = group(EnglishSyntaxBundle.message("settings.behavior.group")) {
      row(EnglishSyntaxBundle.message("settings.cache.limit")) {
        intTextField(10..200).bindIntText(form::cacheLimitMb).align(AlignX.FILL)
      }
      row(EnglishSyntaxBundle.message("settings.cache.usage")) {
        cacheStatusLabel = javax.swing.JLabel(cacheStatus) as javax.swing.JLabel?
        cell(cacheStatusLabel!!)
        button(EnglishSyntaxBundle.message("settings.cache.clear")) { runClearCacheAction() }
        button(EnglishSyntaxBundle.message("settings.cache.export")) { runExportCacheAction() }
        button(EnglishSyntaxBundle.message("settings.cache.import")) { runImportCacheAction() }
      }
      row {
        checkBox(EnglishSyntaxBundle.message("settings.streamRendering")).bindSelected(form::streamRendering)
      }
    }
    val speech = group(EnglishSyntaxBundle.message("settings.tts.group")) {
      row {
        checkBox(EnglishSyntaxBundle.message("settings.tts.enabled")).bindSelected(form::ttsEnabled)
      }
      row(EnglishSyntaxBundle.message("settings.tts.baseUrl")) {
        textField().bindText(form::ttsBaseUrl).align(AlignX.FILL)
      }
      row(EnglishSyntaxBundle.message("settings.tts.apiKey")) {
        passwordField().bindText(form::ttsApiKey).align(AlignX.FILL)
      }
      row(EnglishSyntaxBundle.message("settings.tts.model")) {
        textField().bindText(form::ttsModel).align(AlignX.FILL)
      }
      row(EnglishSyntaxBundle.message("settings.tts.voice")) {
        comboBox(TTS_VOICES).bindItem(
          { form.ttsVoice },
          { form.ttsVoice = it ?: TTS_VOICES.first() },
        ).align(AlignX.FILL)
      }
      row {
        button(EnglishSyntaxBundle.message("settings.tts.save")) { saveTtsSourceOnly() }
        button(EnglishSyntaxBundle.message("settings.tts.test")) { runTtsTestAction() }
      }
    }
    row {
      statusLabel = javax.swing.JLabel("") as javax.swing.JLabel?
      cell(statusLabel!!)
    }
    cacheReady = { behavior.enabled(it) }
    showCustom = { visible ->
      customVisible = visible
      profiles.visible(visible)
      speech.visible(visible)
    }
    perform()
  }

  /** profile 列表变化后重建面板（BoundConfigurable 支持 revalidate）。 */
  fun refreshPanel() {
    // BoundConfigurable 的面板在 Settings 对话框生命周期内是单个实例;
    // profile 按钮行改为在 createPanel 时静态生成,保存新 profile 后
    // 用户关闭重开设置页即可看到。这里先保证表单与状态正确。
    setStatus(actionStatus)
  }

  fun selectProfile(id: String) = runBlocking {
    require(repository.list().any { it.id == id }) { "Unknown model profile: $id" }
    loadProfile(id)
  }

  fun newProfile() {
    form.id = UUID.randomUUID().toString()
    form.name = ""
    form.baseUrl = ""
    form.model = ""
    form.headers = ""
    form.timeoutMs = 30_000
    form.apiKey = ""
    baseline = form.copy(id = "")
    setStatus("")
  }

  fun saveForm(): Boolean = try {
    applyForm()
    setStatus("Profile saved: ${form.name}")
    true
  } catch (error: IllegalArgumentException) {
    setStatus("Save failed: ${error.message}")
    false
  } catch (error: IllegalStateException) {
    setStatus("Save failed: ${error.message}")
    false
  }

  fun refreshCacheStatus(): Boolean = try {
    val stats = settingsIo { cacheOperations.stats() }
    setCacheStatus("${stats.entries} entries, ${formatBytes(stats.estimatedBytes)}")
    true
  } catch (error: Exception) {
    setCacheStatus("Unavailable")
    setStatus("Cache status failed: ${error.message ?: error.javaClass.simpleName}")
    false
  }

  fun runClearCacheAction(): Boolean {
    val generation = repository.officialAuth?.generation ?: 0L
    if (!clearConfirmation.confirm()) return false
    return try {
      val before = settingsIo {
        if (cacheOperations is ServiceCacheOperations) {
          val route = service<AnalysisServiceService>().routes.capture(generation)
          route.commit {
            val stats = route.cache.stats()
            route.cache.clear()
            CacheSummary(stats.entries, stats.estimatedBytes)
          }
        } else cacheOperations.stats().also { cacheOperations.clear() }
      }
      refreshCacheStatus()
      setStatus("Cleared ${before.entries} cache entries")
      true
    } catch (error: Exception) {
      setStatus("Clear cache failed: ${error.message ?: error.javaClass.simpleName}")
      false
    }
  }

  /**
   * F4 导出缓存：EDT 只弹保存对话框；序列化与文件写入全部经 [BackgroundDispatcher]
   * 在后台线程执行（runBlocking 只允许出现在后台块内），结果以 balloon 反馈「已导出 N 条」。
   */
  fun runExportCacheAction(): Boolean {
    val cacheTransfer = transferSnapshot()
    val target = transferUi.chooseExportFile() ?: return false
    background.dispatch {
      try {
        val exported = runBlocking { cacheTransfer.exportTo(target) }
        transferUi.balloon("已导出 $exported 条缓存", error = false)
      } catch (error: Exception) {
        transferUi.balloon("导出失败：${error.message ?: error.javaClass.simpleName}", error = true)
      }
    }
    return true
  }

  /**
   * F4 导入缓存：同 [runExportCacheAction] 的线程规矩；导入报告按 Chrome 选项页同款
   * 口径反馈（新增/跳过/无效丢弃），格式校验失败整体拒绝并说明原因。缓存用量标签的
   * 刷新刻意不做——它写 Swing 组件，只能留在 EDT，而结果已在后台以 balloon 呈现。
   */
  fun runImportCacheAction(): Boolean {
    val cacheTransfer = transferSnapshot()
    val source = transferUi.chooseImportFile() ?: return false
    background.dispatch {
      try {
        when (val report = runBlocking { cacheTransfer.importFrom(source) }) {
          is ImportReport.Ok -> transferUi.balloon(
            if (report.invalid > 0) {
              "已导入 ${report.added} 条，跳过 ${report.skipped} 条，无效丢弃 ${report.invalid} 条"
            } else {
              "已导入 ${report.added} 条，跳过 ${report.skipped} 条"
            },
            error = false,
          )
          is ImportReport.Failure -> transferUi.balloon(importFailureText(report.reason), error = true)
        }
      } catch (error: Exception) {
        transferUi.balloon("导入失败：${error.message ?: error.javaClass.simpleName}", error = true)
      }
    }
    return true
  }

  /** 与 Chrome 选项页 `importFailureMessage` 同款的整体拒绝文案。 */
  private fun importFailureText(reason: String): String = when (reason) {
    "not-json" -> "导入失败：文件不是有效的 JSON。"
    "bad-format" -> "导入失败：文件格式不符，不是本插件导出的缓存文件。"
    "schema-mismatch" -> "导入失败：缓存 schema 版本不匹配，请让对方升级扩展或插件后重新导出。"
    else -> "导入失败：$reason"
  }

  fun activateForm(): Boolean {
    if (!saveForm()) return false
    return try {
      repository.setActive(form.id)
      // F5：切换激活后已开会话的新请求立即用新 profile（refreshProfile 无会话时幂等 no-op）。
      profileRefresh.refresh()
      setStatus("Profile activated: ${form.name}")
      true
    } catch (error: IllegalArgumentException) {
      setStatus("Activate failed: ${error.message}")
      false
    } catch (error: IllegalStateException) {
      setStatus("Activate failed: ${error.message}")
      false
    }
  }

  fun deleteForm(): Boolean = try {
    settingsIo { repository.delete(form.id) }
    // F6：profile 删除时清掉暂停表条目（纯内存操作）——死 key 不得让同 id 重建的新
    // profile 继承旧暂停。
    pauseControl.release(form.id)
    resetForm()
    setStatus("Profile deleted")
    true
  } catch (error: IllegalArgumentException) {
    setStatus("Delete failed: ${error.message}")
    false
  }

  private suspend fun loadProfile(id: String) {
    val profile = repository.list().first { it.id == id }
    form.id = profile.id
    form.name = profile.name
    form.baseUrl = profile.baseUrl
    form.model = profile.model
    form.timeoutMs = profile.timeoutMs
    form.apiKey = repository.apiKey(profile.id).orEmpty()
    val values = repository.headerValues(profile.id)
    form.headers = profile.headerNames.sortedWith(String.CASE_INSENSITIVE_ORDER)
      .joinToString("\n") { name -> "$name: ${values[name].orEmpty()}" }
    baseline = form.copy()
  }

  fun resetForm() = installForm(runBlocking(kotlinx.coroutines.Dispatchers.IO) { readForm() })

  private suspend fun readForm(): Form {
    val form = Form()
    val profile = repository.active() ?: repository.list().firstOrNull()
    if (profile == null) {
      form.id = "default"
      form.name = ""
      form.baseUrl = ""
      form.model = ""
      form.headers = ""
      form.timeoutMs = 30_000
      form.apiKey = ""
    } else {
      form.id = profile.id
      form.name = profile.name
      form.baseUrl = profile.baseUrl
      form.model = profile.model
      form.timeoutMs = profile.timeoutMs
      form.apiKey = repository.apiKey(profile.id).orEmpty()
      val values = repository.headerValues(profile.id)
      form.headers = profile.headerNames.sortedWith(String.CASE_INSENSITIVE_ORDER)
        .joinToString("\n") { name -> "$name: ${values[name].orEmpty()}" }
    }
    form.cacheLimitMb = profileState.state.cacheLimitMb
    form.streamRendering = profileState.state.streamRendering
    // 生产 service() 恒可用;runCatching 只为无平台的单测环境兜底(回落表单默认)。
    val tts = runCatching { tts() }.getOrNull()?.load()
    form.ttsEnabled = tts?.enabled ?: false
    form.ttsBaseUrl = tts?.baseUrl ?: form.ttsBaseUrl
    form.ttsModel = tts?.model ?: form.ttsModel
    form.ttsVoice = tts?.voice ?: form.ttsVoice
    // IDEA 沿用 profile 的密钥回显现状(Chrome 端不回显是它自己的取舍)。
    form.ttsApiKey = tts?.apiKey ?: ""
    return form
  }

  private fun installForm(snapshot: Form) {
    form.id = snapshot.id
    form.name = snapshot.name
    form.baseUrl = snapshot.baseUrl
    form.model = snapshot.model
    form.headers = snapshot.headers
    form.timeoutMs = snapshot.timeoutMs
    form.apiKey = snapshot.apiKey
    form.ttsEnabled = snapshot.ttsEnabled
    form.ttsBaseUrl = snapshot.ttsBaseUrl
    form.ttsApiKey = snapshot.ttsApiKey
    form.ttsModel = snapshot.ttsModel
    form.ttsVoice = snapshot.ttsVoice
    form.cacheLimitMb = snapshot.cacheLimitMb
    form.streamRendering = snapshot.streamRendering
    baseline = form.copy()
    actionStatus = ""
  }

  fun isFormModified(): Boolean = form != baseline

  /**
   * 设置对话框点 OK/Apply 的正确接线:DSL 绑定写回 form 后全量持久化。
   * 此前 applyForm 只挂在「Save profile」按钮上——填完 Speech source 点 OK
   * 什么都不保存,改动直接丢弃(真机:「配置了云端还是本地」的根因)。
   */
  override fun apply() {
    super.apply()
    try {
      applyForm()
    } catch (error: IllegalArgumentException) {
      throw com.intellij.openapi.options.ConfigurationException(error.message ?: "配置无效")
    } catch (error: IllegalStateException) {
      throw com.intellij.openapi.options.ConfigurationException(error.message ?: "配置无效")
    }
  }

  override fun isModified(): Boolean = super.isModified() || isFormModified()

  fun applyForm(): Unit {
    if (!customVisible || settingsIo { repository.officialSelected() }) {
      profileState.state.cacheLimitMb = form.cacheLimitMb
      profileState.state.streamRendering = form.streamRendering
      baseline = form.copy()
      return
    }
    settingsIo {
      // tts 独立保存，不与 profile 校验互相连坐。
      runCatching { persistTtsSource() }.onFailure { setStatus("Speech source not saved: ${it.message}") }
      val headers = parseHeaders(form.headers)
      val current = repository.list().firstOrNull { it.id == form.id }
      repository.save(
        ModelProfile(
          id = form.id,
          name = form.name,
          baseUrl = form.baseUrl,
          model = form.model,
          headerNames = headers.keys,
          timeoutMs = form.timeoutMs,
          jsonSchemaSupport = current?.jsonSchemaSupport ?: JsonSchemaSupport.UNKNOWN,
          streamSupport = current?.streamSupport,
          reasoningControl = current?.reasoningControl,
        ),
        apiKey = form.apiKey,
        headerValues = headers,
      )
      profileState.state.cacheLimitMb = form.cacheLimitMb
      profileState.state.streamRendering = form.streamRendering
      baseline = form.copy()
      // F5（apply 路径）：保存的正是当前激活 profile 时，已开会话的快照需要刷新——
      // 只改 baseUrl/model 等字段不换激活也算 profile 变更；保存非激活 profile 不触发。
      if (repository.active()?.id == form.id) profileRefresh.refresh()
    }
    // F6：保存后凭据指纹若已变化（改 key/模型/地址/头），解除该 profile 的 AUTH_FAILED
    // 暂停（activateForm 的 setActive 路径也先经 saveForm 走到这里）。指纹组装要读
    // PasswordSafe，派发到后台线程执行，不占 EDT；未暂停时内部短路为零开销。
    // id 先取值再进闭包——后台块执行时用户可能已切到别的 profile。
    val savedProfileId = form.id
    background.dispatch {
      runBlocking { pauseControl.releaseIfFingerprintChanged(savedProfileId) }
    }
  }

  /**
   * 「测试语音」：用表单当前值打一次 5 字符合成(spec 2026-11-18),IO 派发后台,
   * 结果 balloon(复用连接测试的先例)。不保存——试音不该有副作用。
   */
  /**
   * Speech source 组自己的保存按钮:只存语音源,不碰 profile(用户直觉是
   * 「配置了就该有个保存按钮」,而非依赖对话框 OK——真机多轮反馈)。
   * 与 applyForm 共用同一持久化实现,两条路写入完全一致。
   */
  fun saveTtsSourceOnly(): Boolean = try {
    settingsIo { persistTtsSource() }
    setStatus("Speech source saved: ${form.ttsModel}")
    true
  } catch (error: Exception) {
    setStatus("Save speech source failed: ${error.message ?: error.javaClass.simpleName}")
    false
  }

  /** 当前表单的语音源持久化(保存按钮与 applyForm 共用)。 */
  private suspend fun persistTtsSource() {
    tts().save(
      dev.codetui.englishsyntax.tts.TtsSourceConfig(
        enabled = form.ttsEnabled,
        baseUrl = form.ttsBaseUrl,
        apiKey = "",
        model = form.ttsModel,
        voice = form.ttsVoice,
      ),
      apiKey = form.ttsApiKey,
    )
  }

  fun runTtsTestAction(): Boolean {
    if (settingsIo { repository.officialSelected() }) {
      setStatus("官方模式仅支持本地朗读")
      return false
    }
    // 立即在设置页状态行给反应——balloon 可能被通知中心折叠,用户会以为按钮没反应。
    if (form.ttsApiKey.isBlank()) {
      setStatus("语音源不可用：未填写 API Key（Speech API key 一栏）")
      transferUi.balloon("语音源不可用：未填写 API Key", error = true)
      return false
    }
    setStatus("正在后台合成测试音频…")
    val config = dev.codetui.englishsyntax.tts.TtsSourceConfig(
      enabled = true,
      baseUrl = form.ttsBaseUrl,
      apiKey = form.ttsApiKey,
      model = form.ttsModel,
      voice = form.ttsVoice,
    )
    background.dispatch {
      // 顺带核对持久化状态:表单测通 ≠ 已保存——「Test 可用但朗读走本地」
      // 的用户需要一个屏幕上的直接答案。
      val stored = runCatching { runBlocking { tts().load() } }.getOrNull()
      val storedLine = when {
        stored == null || !stored.enabled -> "｜⚠ 已保存配置：未启用（朗读走本地）——填好后点 OK/Apply 保存"
        else -> "｜✓ 已保存配置：启用中"
      }
      try {
        runBlocking { ttsTester(config, "Hello") }
        setStatus("语音源可用$storedLine")
        transferUi.balloon("语音源可用$storedLine", error = stored?.enabled != true)
      } catch (error: Exception) {
        val message = "语音源不可用：${error.message ?: error.javaClass.simpleName}$storedLine"
        setStatus(message)
        transferUi.balloon(message, error = true)
      }
    }
    return true
  }

  /** 测试连接：先保存（probe 需要 PasswordSafe 里的 key），再探测端点能力。 */
  fun runConnectionAction(): Boolean {
    if (!saveForm()) return false
    val profile = runBlocking {
      repository.list().firstOrNull { it.id == form.id }
    } ?: run {
      setStatus("Test connection failed: profile not found")
      return false
    }
    if (javax.swing.SwingUtilities.isEventDispatchThread()) {
      val revision = statusRevision
      val auth = repository.officialAuth
      val generation = auth?.generation
      setStatus("正在测试连接…")
      background.dispatch {
        val result = runBlocking {
          if (repository.officialSelected() || generation != auth?.generation) return@runBlocking null
          connectionProbe.probe(profile)
        }
        javax.swing.SwingUtilities.invokeLater {
          if (result != null && revision == statusRevision && generation == auth?.generation) finishProbe(profile, result)
        }
      }
      return true
    }
    return finishProbe(profile, runBlocking { connectionProbe.probe(profile) })
  }

  private fun finishProbe(profile: ModelProfile, result: ConnectionProbeResult): Boolean {
    val text = if (result.success) "Test connection: ${result.message}" else "Test connection failed: ${result.message}"
    setStatus(text)
    if (result.success) {
      // F6：连接成功 = 凭据已验证可用，解除该 profile 的 AUTH_FAILED 暂停（对齐 Chrome
      // TEST_PROFILE 的 resumeProfile——修好服务端后无需重载插件）。纯内存操作，EDT 安全。
      pauseControl.release(profile.id)
    }
    return result.success
  }

  private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024 -> String.format("%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
  }

  private fun parseHeaders(value: String): Map<String, String> {
    val headers = linkedMapOf<String, String>()
    val normalizedNames = mutableSetOf<String>()
    value.lineSequence().filter(String::isNotBlank).forEach { line ->
      val separator = line.indexOf(':')
      require(separator > 0) { "Custom headers must use Name: value format" }
      val name = line.substring(0, separator).trim()
      require(normalizedNames.add(name.lowercase())) { "Custom header names must be unique" }
      headers[name] = line.substring(separator + 1).trim()
    }
    return headers
  }
}
