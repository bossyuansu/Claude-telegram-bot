package com.claudebot.app

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import com.claudebot.app.ui.QuestionNotice

/**
 * With several questions waiting, show one "N questions waiting" notification in place of the
 * "Action Required" ones. Returns false when there is just one, so the caller posts it as usual.
 */
internal fun postQuestionSummary(context: Context, sessions: List<String>, tap: PendingIntent): Boolean {
    val (title, text) = QuestionNotice.summary(sessions) ?: return false
    val manager = context.getSystemService(NotificationManager::class.java)
    manager.activeNotifications
        .filter { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == "Action Required" }
        .forEach { manager.cancel(it.tag, it.id) }
    manager.notify(QuestionNotice.TAG, QuestionNotice.ID, Notification.Builder(context, "bot_messages")
        .setContentTitle(title)
        .setContentText(text)
        .setStyle(Notification.BigTextStyle().bigText(text))
        .setSmallIcon(android.R.drawable.ic_dialog_info)
        .setContentIntent(tap)
        .setAutoCancel(true)
        .build())
    return true
}
