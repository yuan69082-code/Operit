package com.ai.assistance.operit.api.chat

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import com.ai.assistance.operit.R
import com.ai.assistance.operit.ui.main.MainActivity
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
        assertEquals(ChatNotificationWindowActivity::class.java.name, opened.component?.className)
        assertTrue(opened.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(opened.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK != 0)
        val info = context.packageManager.getActivityInfo(opened.component!!, 0)
        assertTrue("The bridge must not reuse the main app's task", info.taskAffinity.isNullOrEmpty())
        assertTrue(info.flags and ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS != 0)
        val mainInfo = context.packageManager.getActivityInfo(ComponentName(context, MainActivity::class.java), 0)
        assertFalse(mainInfo.taskAffinity.isNullOrEmpty())
        assertEquals(actions.dismiss, notification.deleteIntent)
    }

    @Test @Config(sdk = [28, 34])
    fun longReplyUsesCompactHeadsUpContentAndKeepsWindowAndDismissActions() {
        val context = RuntimeEnvironment.getApplication() as Application
        val text = "这是很长的回复，顶部通知也应该保持紧凑。".repeat(50)
        val builder = NotificationCompat.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
        val actions = ChatNotificationActions.attach(builder, context, "heads-up", "chat:heads-up", 3)
        ChatNotificationAppearance.apply(builder, context, "沈知屿", text, null,
            actions.openFloating, actions.dismiss)
        val notification = builder.build()
        val headsUp = notification.headsUpContentView.apply(context, FrameLayout(context))
        val card = headsUp.findViewById<ViewGroup>(R.id.chat_notice_card)
        val density = context.resources.displayMetrics.density
        headsUp.measure(View.MeasureSpec.makeMeasureSpec((320 * density).toInt(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        // SystemUI adds padding to decorated custom content (82dp on API 28/34).
        // Verify the actual heads-up budget, not the unwrapped XML root height.
        assertTrue("Heads-up content must fit 88dp, measured ${card.measuredHeight / density}dp",
            card.measuredHeight in (48 * density).toInt()..(88 * density).toInt())
        assertEquals(1, card.findViewById<TextView>(R.id.chat_notice_text).maxLines)
        assertEquals(text, card.findViewById<TextView>(R.id.chat_notice_text).text.toString())
        assertTrue(card.performClick())
        assertEquals("heads-up", shadowOf(context).nextStartedActivity.getStringExtra(ChatNotificationActions.CHAT_ID))
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("test", "test", NotificationManager.IMPORTANCE_HIGH))
        manager.notify("chat:heads-up", 3, notification)
        assertTrue(card.findViewById<View>(R.id.chat_notice_close).performClick())
        // Deliver the recorded broadcast, just as SystemUI does when the user taps close.
        ChatNotificationDismissReceiver().onReceive(context, shadowOf(actions.dismiss).savedIntent)
        assertTrue(manager.activeNotifications.isEmpty())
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
