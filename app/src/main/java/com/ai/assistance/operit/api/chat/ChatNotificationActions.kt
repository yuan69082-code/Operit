package com.ai.assistance.operit.api.chat

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import com.ai.assistance.operit.ui.main.MainActivity
import java.util.UUID

/** Each action names its conversation. Extras alone do not distinguish PendingIntents. */
internal object ChatNotificationActions {
    const val REPLY = "com.ai.assistance.operit.action.REPLY_FROM_NOTIFICATION"
    const val DISMISS = "com.ai.assistance.operit.action.DISMISS_CHAT_NOTIFICATION"
    const val OPEN = "com.ai.assistance.operit.action.OPEN_NOTIFICATION_CHAT"
    const val OPEN_FLOATING = "com.ai.assistance.operit.action.OPEN_NOTIFICATION_FLOATING"
    const val CHAT_ID = "notification_chat_id"
    const val REPLY_TEXT = "notification_reply_text"
    const val TAG = "notification_tag"
    const val ID = "notification_id"
    private const val RECEIPT = "notification_reply_receipt"

    fun intent(context: Context, action: String, chat: String, component: Class<*>): Intent =
        Intent(context, component).setAction(action)
            .setData(Uri.Builder().scheme("operit-notification").authority("chat").appendPath(chat).appendPath(action).build())
            .putExtra(CHAT_ID, chat)

    fun open(context: Context, chat: String): PendingIntent = PendingIntent.getActivity(context, 0,
        intent(context, OPEN, chat, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    data class CardActions(val openFloating: PendingIntent, val dismiss: PendingIntent)

    fun attach(builder: NotificationCompat.Builder, context: Context, chat: String, tag: String, id: Int): CardActions {
        val receipt = UUID.randomUUID().toString()
        builder.addExtras(Bundle().apply { putString(RECEIPT, receipt) })
        val reply = intent(context, REPLY, chat, AIForegroundService::class.java).apply {
            // A delivered reply cannot be executed twice by reusing its notification action.
            data = data!!.buildUpon().appendQueryParameter("reply", receipt).build()
            putExtra(RECEIPT, receipt)
            putExtra(TAG, tag); putExtra(ID, id)
        }
        val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val replyAction = PendingIntent.getForegroundService(context, 0, reply, PendingIntent.FLAG_ONE_SHOT or mutable)
        builder.addAction(NotificationCompat.Action.Builder(android.R.drawable.ic_menu_send, "回复", replyAction)
            .addRemoteInput(RemoteInput.Builder(REPLY_TEXT).setLabel("回复这条聊天").build())
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY).setShowsUserInterface(false).build())
        val openFloating = PendingIntent.getActivity(context, 0,
            intent(context, OPEN_FLOATING, chat, ChatNotificationWindowActivity::class.java)
                // The bridge has an empty task affinity. Starting it in the app's task
                // would bring MainActivity over the app the user is currently watching.
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        builder.addAction(android.R.drawable.ic_menu_view, "小窗", openFloating)
        val dismiss = PendingIntent.getBroadcast(context, 0,
            intent(context, DISMISS, chat, ChatNotificationDismissReceiver::class.java).putExtra(TAG, tag).putExtra(ID, id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "清除", dismiss)
            .setDeleteIntent(dismiss)
        return CardActions(openFloating, dismiss)
    }

    fun status(context: Context, intent: Intent, text: String, status: String) {
        try {
            val manager = context.getSystemService(NotificationManager::class.java)
            val tag = intent.getStringExtra(TAG) ?: return
            val id = intent.getIntExtra(ID, -1)
            // A user-cleared notification stays cleared even when delivery finishes later.
            val current = manager.activeNotifications.firstOrNull { it.tag == tag && it.id == id } ?: return
            if (current.notification.extras.getString(RECEIPT) != intent.getStringExtra(RECEIPT)) return
            val updated = Notification.Builder.recoverBuilder(context, current.notification)
                .setRemoteInputHistory(arrayOf(text)).setSubText(status).setOnlyAlertOnce(true).build()
            manager.notify(tag, id, updated)
        } catch (failure: Exception) {
            // Notification permission/UI failures cannot cancel the message that was already saved.
            com.ai.assistance.operit.util.BugNotebook.capture(context, "Notification", "回复通知状态更新失败", failure,
                chat = intent.getStringExtra(CHAT_ID).orEmpty(), feedback = false)
        }
    }
}

class ChatNotificationDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ChatNotificationActions.DISMISS) return
        val tag = intent.getStringExtra(ChatNotificationActions.TAG) ?: return
        context.getSystemService(NotificationManager::class.java).cancel(tag, intent.getIntExtra(ChatNotificationActions.ID, -1))
    }
}
