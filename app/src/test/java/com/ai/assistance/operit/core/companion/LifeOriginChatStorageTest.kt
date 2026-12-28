package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.model.ChatHistory
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.ui.features.settings.screens.PrivateRecordReference
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class LifeOriginChatStorageTest {
    @Test fun ordinaryAndWakeMessagesUseTheSameVerifiedPrivateRoute(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        for (manager in listOf(ChatHistoryManager::class.java, CharacterCardManager::class.java)) {
            manager.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        }
        val role = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "原件"))
        val history = ChatHistoryManager.getInstance(context)
        val chat = ChatHistory(title = "私聊", messages = emptyList(), characterCardId = role)
            .also { history.saveChatHistory(it) }.id
        AssistantWindowRouter.selected(context, role, chat)
        history.addMessage(chat, ChatMessage("user", "like", timestamp = 12345L))
        val message = ChatMessage("ai", "早安")
        assertTrue(history.persistWakeMessage(chat, role, "one", message).newlySaved)
        assertFalse(history.persistWakeMessage(chat, role, "one", message).newlySaved)
        val rows = history.recentAssistantActivity(role).filter { it.chatId == chat }
        assertEquals(2, rows.size)
        assertTrue(rows.single { it.sender == "user" }.messageId > 0)
        assertTrue(rows.single { it.sender == "ai" }.messageId < 0)
        val reader = LifeRecordReader(context)
        for (row in rows) {
            val locator = JSONObject().put("chat_id", chat).put("message_id", row.messageId)
                .put("variant", row.variantIndex).put("start", row.sourceStart)
            val source = JSONObject().put("type", "saved_chat_excerpt").put("status", "retrieved")
                .put("owner", role).put("author", if (row.sender == "user") "user" else role)
                .put("text", row.content).put("at", row.timestamp).put("locator", locator)
            val pointer = requireNotNull(SubjectOrigins.origin(source, role, chat))
            val ref = requireNotNull(PrivateRecordReference.read(role, pointer)?.external)
            val actual = requireNotNull(reader.original(role, chat, ref))
            assertEquals(row.content, actual.getJSONObject("content").getString("text"))
            assertNull(reader.original("other", chat, ref))
            assertNull(reader.original(role, "other", ref))
            assertNull(PrivateRecordReference.read("other", pointer))
        }
    }
}
