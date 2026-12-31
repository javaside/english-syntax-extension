package dev.codetui.englishsyntax.actions

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.project.Project

/**
 * Action 的用户可见反馈：服务未就绪 / 面板缺失时弹 BALLOON 通知，
 * 避免「点了没反应」的静默失败（通知组在 plugin.xml 注册为 EnglishSyntax）。
 */
object ActionNotifier {

  fun setup(project: Project) {
    // 构建支持官方服务不代表用户选了它；通知不读取凭据。
    val supportsOfficial = dev.codetui.englishsyntax.settings.OFFICIAL_ORIGIN != null
    val prompt = if (supportsOfficial) "使用官方服务请确认登录状态；使用自配模型请确认已配置并激活。"
      else "此版本仅支持自配模型，请先配置并激活模型。"
    val group = NotificationGroupManager.getInstance().getNotificationGroup("EnglishSyntax") ?: return
    val notice = group.createNotification("${prompt}设置完成后，请回到 Markdown 预览重新开始。", NotificationType.INFORMATION)
    notice.addAction(com.intellij.notification.NotificationAction.createSimpleExpiring(
      if (supportsOfficial) "打开学习服务设置" else "配置模型"
    ) {
      if (!project.isDisposed) com.intellij.openapi.options.ShowSettingsUtil.getInstance()
        .showSettingsDialog(project, dev.codetui.englishsyntax.settings.EnglishSyntaxConfigurable::class.java)
    })
    Notifications.Bus.notify(notice, project)
  }

  fun info(project: Project?, content: String) {
    val group = NotificationGroupManager.getInstance().getNotificationGroup("EnglishSyntax") ?: return
    Notifications.Bus.notify(group.createNotification(content, NotificationType.INFORMATION), project)
  }

  fun warn(project: Project?, content: String) {
    val group = NotificationGroupManager.getInstance().getNotificationGroup("EnglishSyntax") ?: return
    Notifications.Bus.notify(group.createNotification(content, NotificationType.WARNING), project)
  }
}
