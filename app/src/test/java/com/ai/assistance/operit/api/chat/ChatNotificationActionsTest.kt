package com.ai.assistance.operit.api.chat

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.widget.FrameLayout
import android.widget.TextView
import com.ai.assistance.operit.R
import androidx.core.app.NotificationCompat
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ChatNotificationActionsTest {
    @Test fun creamCardKeepsNativeReplyAndOpensItsOwnConversation() {
        val context = RuntimeEnvironment.getApplication() as Application
        val builder = NotificationCompat.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("沈知屿").setContentText("等你回来")
        val actions = ChatNotificationActions.attach(builder, context, "cream-chat", "chat:cream-chat", 3)
        ChatNotificationAppearance.apply(builder, context, "沈知屿", "等你回来", null,
            actions.openFloating, actions.dismiss)
        val notification = builder.build()
        assertEquals(ChatNotificationActions.REPLY_TEXT, notification.actions[0].remoteInputs.single().resultKey)
        val card = notification.bigContentView.apply(context, FrameLayout(context))
        assertEquals("等你回来", card.findViewById<TextView>(R.id.chat_notice_text).text.toString())
        assertTrue(card.findViewById<android.view.View>(R.id.chat_notice_card).performClick())
        val opened = shadowOf(context).nextStartedActivity
        assertEquals(ChatNotificationActions.OPEN_FLOATING, opened.action)
        assertEquals("cream-chat", opened.getStringExtra(ChatNotificationActions.CHAT_ID))
        assertEquals(actions.dismiss, notification.deleteIntent)
    }

    @Test fun actionsAreBoundToTheNotifiedChatAndClearOnlyThatNotification() {
        val context = RuntimeEnvironment.getApplication() as Context
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("test", "test", NotificationManager.IMPORTANCE_HIGH))
        fun notification(chat: String) = NotificationCompat.Builder(context, "test").setSmallIcon(android.R.drawable.ic_dialog_info)
            .also { ChatNotificationActions.attach(it, context, chat, "chat:$chat", 3) }.build()
        val a = notification("A"); val b = notification("B")
        assertEquals(listOf("回复", "小窗", "清除"), a.actions.map { it.title.toString() })
        val replyA = shadowOf(a.actions[0].actionIntent).savedIntent
        val replyB = shadowOf(b.actions[0].actionIntent).savedIntent
        assertFalse(replyA.filterEquals(replyB))
        assertEquals("A", replyA.getStringExtra(ChatNotificationActions.CHAT_ID))
        assertEquals(ChatNotificationActions.REPLY_TEXT, a.actions[0].remoteInputs.single().resultKey)
        assertEquals("A", shadowOf(a.actions[1].actionIntent).savedIntent.getStringExtra(ChatNotificationActions.CHAT_ID))
        assertNotEquals(ChatNotificationActions.open(context, "A"), ChatNotificationActions.open(context, "B"))
        manager.notify("chat:A", 3, a); manager.notify("chat:B", 3, b)
        ChatNotificationDismissReceiver().onReceive(context, shadowOf(a.actions[2].actionIntent).savedIntent)
        assertEquals(listOf("chat:B"), manager.activeNotifications.map { it.tag })
        ChatNotificationActions.status(context, replyA, "发送的文字", "已保存")
        assertEquals(listOf("chat:B"), manager.activeNotifications.map { it.tag })
    }

    @Test fun lateAcknowledgementDoesNotOverwriteANewerReplyNotification() {
        val context = RuntimeEnvironment.getApplication() as Context
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("test", "test", NotificationManager.IMPORTANCE_HIGH))
        fun notification(text: String) = NotificationCompat.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info).setContentText(text)
            .also { ChatNotificationActions.attach(it, context, "A", "chat:A", 3) }.build()
        val first = notification("第一条")
        manager.notify("chat:A", 3, notification("新的回复"))
        ChatNotificationActions.status(context, shadowOf(first.actions[0].actionIntent).savedIntent, "旧回复", "已保存")
        assertEquals("新的回复", manager.activeNotifications.single().notification.extras.getCharSequence("android.text"))
    }
}
