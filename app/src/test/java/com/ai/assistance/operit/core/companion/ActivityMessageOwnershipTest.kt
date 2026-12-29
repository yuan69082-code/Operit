package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.model.ChatHistory
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageDisplayMode
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.util.stream.emptyStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ActivityMessageOwnershipTest {
    @Test fun historyEditsStayInHistoryAndOnlyCurrentFinalMessagesCount(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        // Keep both singletons on this test's sandbox, as in ActivityNotesEntryPointsTest.
        for (manager in listOf(ChatHistoryManager::class.java, CharacterCardManager::class.java)) {
            manager.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        }
        val role = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "回执"))
        InternalStateStore(context).configure(role, true)
        val history = ChatHistoryManager.getInstance(context)
        val chat = ChatHistory(title = "回执", messages = emptyList(), characterCardId = role)
            .also { history.saveChatHistory(it) }.id
        val old = ChatMessage("ai", "旧正文", timestamp = 800)
        history.addMessage(chat, old)
        history.addMessage(chat, ChatMessage("user", "后来的输入", timestamp = 900))
        val store = CompanionStore(context)
        val ref = ActivityNotes.begin(context, role, chat, "current", "normal_input")
        fun count() = store.activityRead(role, "activity", ref.id)!!.getInt("message_count")
        fun part(at: Long) = store.activityRead(role, "activity_part", "${ref.id}:message:$at")
        try {
            history.updateMessage(chat, old.copy(content = "改过的历史"))
            assertEquals("改过的历史", history.loadChatMessages(chat).single { it.timestamp == 800L }.content)
            assertNull(part(800))
            history.addMessage(chat, ChatMessage("ai", "私人记录", timestamp = 901,
                displayMode = ChatMessageDisplayMode.HIDDEN_PLACEHOLDER))
            assertNull(part(901))
            assertEquals(0, count())
            // The first snapshot uses add for the visible chat, upsert for a background chat.
            // Its timestamp is deliberately earlier than the historical message.
            for ((index, at) in listOf(100L, 101L).withIndex()) {
                val stream = ChatMessage("ai", "开头", timestamp = at, contentStream = emptyStream())
                if (index == 0) history.addMessage(chat, stream) else history.updateMessage(chat, stream)
                assertEquals(index, count())
                val final = stream.copy(content = "终稿", contentStream = null)
                history.updateMessage(chat, final)
                history.updateMessage(chat, final.copy(content = "更正"))
                assertEquals(index + 1, count())
                assertEquals("更正", part(at)!!.getJSONObject("content").getString("text"))
            }
        } finally { ActivityNotes.release(ref) }

        val resumed = ActivityNotes.begin(context, role, chat, "resume", "normal_input", ref.id)
        try {
            history.updateMessage(chat, ChatMessage("ai", "接续后更正", timestamp = 100))
            assertEquals("接续后更正", part(100)!!.getJSONObject("content").getString("text"))
            assertEquals(2, count())
        } finally { ActivityNotes.release(resumed) }

        val next = ActivityNotes.begin(context, role, chat, "next", "normal_input")
        try {
            history.updateMessage(chat, ChatMessage("ai", "再次手改", timestamp = 100))
            ActivityNotes.finish(context, next, "quiet")
            assertEquals(0, store.activityRead(role, "activity", next.id)!!.getInt("message_count"))
            assertNull(store.activityRead(role, "activity_part", "${next.id}:message:100"))
        } finally { ActivityNotes.release(next) }
    }
}
