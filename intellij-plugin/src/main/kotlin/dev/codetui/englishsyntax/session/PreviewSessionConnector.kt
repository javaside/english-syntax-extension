package dev.codetui.englishsyntax.session

import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import dev.codetui.englishsyntax.bridge.BridgeProtocol
import dev.codetui.englishsyntax.bridge.PageMessage
import dev.codetui.englishsyntax.markdown.EnglishSyntaxPreviewPanel
import dev.codetui.englishsyntax.model.ChatSurroundings
import dev.codetui.englishsyntax.model.ChatTurn

/**
 * JS → Kotlin 消息接线：把 Panel 的页面消息派发给对应 preview 的 [PreviewSession]。
 *
 * Start Action 每次经 [connect] 重接（幂等：重复 Start 只保留一个处理器），
 * [kickoff] 触发首轮扫描（PREVIEW_READY）。此前这段接线在「移除自建预览面板」
 * 重构中丢失——VISIBLE_BLOCKS/DETAIL_REQUEST/RETRY_SENTENCE 无任何消费者，
 * 表现为「开始句法学习后一点变化都没有」且无报错。
 *
 * generation 守卫：JS 侧 parseHostMessage 已拦旧代次 host 消息；这里对 page
 * 消息同样校验 previewId/generation（PREVIEW_READY 例外：kickoff 前会话
 * generation 尚为 0，与页面一致）。
 */
object PreviewSessionConnector {

  private val LOGGER = com.intellij.openapi.diagnostic.Logger.getInstance(PreviewSessionConnector::class.java)

  /** 面板关闭钩子只挂一次（connect 随 Start/快捷键重入，Disposer 不去重）。 */
  private val DISPOSAL_HOOK_KEY = Key.create<Disposable>("english-syntax-session-disposal-hook")

  /**
   * Start Action 的完整接线：注册消息分发器 + 启动会话 + 触发首轮扫描。
   * 顺序不可拆——会话初始为 STOPPED，先于 start 到达的 VISIBLE_BLOCKS 会被丢弃。
   */
  fun start(panel: EnglishSyntaxPreviewPanel, manager: PreviewSessionManager,
            failed: () -> Unit = {}, targetCurrent: () -> Boolean = { true }, started: () -> Unit = {}) {
    connect(panel, manager, failed, targetCurrent) { session ->
      panel.autoScan = true
      manager.setActive(panel.previewId)
      session.start()
      started()
    }
  }

  /**
   * 快捷键按段解析的完整接线：先接线（JS 回传的 `PARSE_BLOCK` 必须先有消费者），
   * 再让页面定位悬停段。
   *
   * **不碰 [EnglishSyntaxPreviewPanel.autoScan]**——保持手动模式，除非已有整篇会话把它置过 true。
   * 会话是否已启动也不用管：[PreviewSession.parseExplicitBlock] 会在 STOPPED 时轻量启动。
   */
  fun parseHovered(panel: EnglishSyntaxPreviewPanel, manager: PreviewSessionManager,
                   targetCurrent: () -> Boolean = { true }, failed: () -> Unit = {}) {
    val parseCaptured = panel.captureHover()
    connect(panel, manager, failed, targetCurrent) {
      parseCaptured()
      LOGGER.info("parseHovered: requested for previewId=${panel.previewId}")
    }
  }

  fun connect(panel: EnglishSyntaxPreviewPanel, manager: PreviewSessionManager,
              failed: () -> Unit = {}, targetCurrent: (() -> Boolean)? = null, connected: (PreviewSession) -> Unit = {}) {
    val generation = panel.generation
    fun current() = !panel.isDisposed() && panel.generation == generation && targetCurrent?.invoke() != false
    manager.withBinding(panel.previewId, { route ->
      if (!current()) return@withBinding
      if (targetCurrent != null && manager.needsSetup(route)) failed() else connected(wire(panel, manager, route))
    }, { if (current()) failed() })
  }

  private fun wire(panel: EnglishSyntaxPreviewPanel, manager: PreviewSessionManager,
                   route: PreviewSessionManager.Binding?): PreviewSession {
    val sender = HostSender { json -> panel.send(json) }
    val session = manager.obtainBound(panel.previewId, sender, route) { panel.requestScan() }
    manager.attachReset(panel.previewId, session, panel::resetService)
    if (session.generation < panel.generation) session.onGenerationChanged(panel.generation)
    panel.onGenerationChanged = { generation -> manager.onGenerationChanged(panel.previewId, generation) }
    registerDisposalHook(panel, manager)
    panel.attachPageMessageDispatcher { json ->
      val message = BridgeProtocol.parsePageMessage(json) ?: return@attachPageMessageDispatcher
      if (message.previewId != panel.previewId || message.generation != panel.generation ||
        manager.session(panel.previewId) !== session || session.generation != message.generation) return@attachPageMessageDispatcher
      when (message) {
        is PageMessage.VisibleBlocks -> session.onVisibleBlocks(message.blocks.map { it.blockId to it.text })
        // 显式手势：页面已定位好段落，单块派发（轻量启动、穿透暂停、不合批）。
        is PageMessage.ParseBlock -> session.parseExplicitBlock(message.blockId, message.text)
        is PageMessage.DetailRequest ->
          session.launchDetailRequest(message.sentenceId, message.focusStart, message.focusEnd)
        // 追问对话：句子锚点与已核实 core 不过桥（Kotlin 侧从 SentenceRecord 重建，防伪造
        // 面不扩大），邻段 surroundings 过桥；history/surroundings 的桥类型
        // （PageMessage.ChatAsk.ChatTurn / ChatSurroundings）在这里换成服务层模型
        // （model.*）——沿用 ChatTurn 的桥/模型分层先例，surroundings 映射自 Task 5 裁决
        // 随本任务 launchChatAsk 新签名一起落。
        is PageMessage.ChatAsk ->
          session.launchChatAsk(
            message.conversationId,
            message.sentenceId,
            message.surroundings?.let { ChatSurroundings(it.before, it.current, it.after) },
            message.history.map { ChatTurn(it.role, it.content) },
            message.question,
          )
        // 纠正反馈（F2）：feedback 已在桥的防伪造门 trim 到 1..2000，成功复用 CORE_RESULT、
        // 失败回 FEEDBACK_ERROR（session 内部处理，无额外载荷过桥）。
        is PageMessage.FeedbackRequest -> session.launchFeedback(message.sentenceId, message.feedback)
        is PageMessage.RetrySentence -> session.retrySentence(message.sentenceId)
        is PageMessage.TtsSpeak -> session.launchTts(message.sentenceId, message.text)
        is PageMessage.TtsStop -> session.stopSpeech()
        is PageMessage.PreviewReady, is PageMessage.PreviewRendered -> Unit
      }
    }
    LOGGER.info("connect: dispatcher attached for previewId=${panel.previewId}")
    return session
  }

  /**
   * 预览关闭 → 会话回收：[EnglishSyntaxPreviewPanel.dispose] 此前不通知 manager，
   * disposePreview 没有任何生产调用方——面板关走后在飞请求（尤其 chat 的长流式回答）
   * 从不被取消。挂 Disposer 把「预览编辑器关走」真正路由到回收（wrap 路径下官方面板
   * dispose 会级联到本包装，从而触发这里的钩子）。
   */
  private fun registerDisposalHook(panel: EnglishSyntaxPreviewPanel, manager: PreviewSessionManager) {
    if (panel.getUserData(DISPOSAL_HOOK_KEY) != null) return
    val hook = Disposable { manager.disposePreview(panel.previewId) }
    panel.putUserData(DISPOSAL_HOOK_KEY, hook)
    Disposer.register(panel, hook)
  }

  /** 触发首轮扫描：经 initialize 全局入口驱动 JS 侧 rescan + VISIBLE_BLOCKS 上报。 */
  fun kickoff(panel: EnglishSyntaxPreviewPanel) {
    panel.requestScan()
  }
}
