package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.model.ChatHistory
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageDisplayMode
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ContactPersistenceTest {
    @Test fun hiddenNotesBelongToTheirAuthorAcrossReassignment(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        for (manager in listOf(ChatHistoryManager::class.java, CharacterCardManager::class.java)) {
            manager.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        }
        val cards = CharacterCardManager.getInstance(context)
        val owner = cards.createCharacterCard(CharacterCard("", "甲"))
        val other = cards.createCharacterCard(CharacterCard("", "乙"))
        val history = ChatHistoryManager.getInstance(context)
        val chat = ChatHistory(title = "窗口", messages = emptyList(), characterCardId = owner)
            .also { history.saveChatHistory(it) }.id
        history.persistWakeMessage(chat, owner, "wake:one:public", ChatMessage("ai", "公开"))
        val note = ChatMessage("ai", "甲随记", displayMode = ChatMessageDisplayMode.HIDDEN_PLACEHOLDER)
        history.persistWakeMessage(chat, owner, "wake:one:note", note)
        suspend fun assertHistory(vararg expected: String) {
            val complete = history.loadRuntimeChatMessages(chat)
            assertEquals(expected.toList(), complete.map { it.content })
            assertEquals(complete, history.loadRuntimeChatMessagesUpTo(chat, Long.MAX_VALUE))
            assertEquals(complete, history.loadMessagesAfterLatestSummaryInRange(chat))
        }
        assertHistory("公开", "甲随记")
        history.updateChatCharacterBinding(chat, "乙", null, other)
        assertHistory("公开")
        history.persistWakeMessage(chat, other, "wake:one:note", note.copy(content = "乙随记"))
        assertHistory("公开", "乙随记")
        history.updateChatCharacterBinding(chat, "甲", null, owner)
        assertHistory("公开", "甲随记")
        assertEquals(1, ContactLedger.read(context, owner, chat).optInt("unanswered"))
        assertEquals(0, ContactLedger.read(context, other, chat).optInt("unanswered"))
    }

    @Test fun upsertAfterWakeAndReplayDoNotReviveAnAnsweredContact(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        for (manager in listOf(ChatHistoryManager::class.java, CharacterCardManager::class.java)) {
            manager.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        }
        val role = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "联系回执"))
        val history = ChatHistoryManager.getInstance(context)
        val chat = ChatHistory(title = "计数", messages = emptyList(), characterCardId = role)
            .also { history.saveChatHistory(it) }.id
        fun count() = ContactLedger.read(context, role, chat).optInt("unanswered")
        val message = ChatMessage("ai", "hello")
        history.persistWakeMessage(chat, role, "first:note", message.copy(displayMode = ChatMessageDisplayMode.HIDDEN_PLACEHOLDER))
        assertEquals(0, count())
        val wake = history.persistWakeMessage(chat, role, "first:public", message)
        assertTrue(wake.newlySaved)
        assertEquals(1, count())
        assertEquals(wake.message.timestamp, ContactLedger.read(context, role, chat).getLong("last_contact_at"))
        val user = ChatMessage("user", "收到")
        history.updateMessage(chat, user)
        assertEquals(0, count())
        assertFalse(history.persistWakeMessage(chat, role, "first:public", message).newlySaved)
        assertEquals(0, count())
        history.persistWakeMessage(chat, role, "second:public", message)
        history.updateMessage(chat, user.copy(content = "更正旧消息"))
        assertEquals(1, count())
        history.addMessage(chat, ChatMessage("user", "新消息"))
        assertEquals(0, count())
    }
}
