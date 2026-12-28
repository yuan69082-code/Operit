package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.model.ChatHistory
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.ui.features.settings.screens.PrivateRecordReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ActivityOriginWindowTest {
    @Test fun selectedWindowIsNotTheSourceOfAnEarlierNote(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        for (manager in listOf(ChatHistoryManager::class.java, CharacterCardManager::class.java)) {
            manager.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        }
        val cards = CharacterCardManager.getInstance(context)
        val owner = cards.createCharacterCard(CharacterCard("", "甲"))
        val other = cards.createCharacterCard(CharacterCard("", "乙"))
        val history = ChatHistoryManager.getInstance(context)
        suspend fun window(name: String) = ChatHistory(title = name, messages = emptyList(), characterCardId = owner)
            .also { history.saveChatHistory(it) }.id
        val source = window("X")
        val viewer = window("Y")
        AssistantWindowRouter.selected(context, owner, source)
        val ref = ActivityNotes.begin(context, owner, source, "original", "normal_input")
        try {
            ActivityNotes.note(context, ref, "n", "昨天留下的随记", false)
        } finally {
            ActivityNotes.release(ref)
        }
        AssistantWindowRouter.selected(context, owner, viewer)
        val material = ActivityNotes.materials(context, owner).single {
            it.getJSONObject("locator").getString("id") == ref.id + ":n"
        }
        val pointer = requireNotNull(SubjectOrigins.origin(material, owner, viewer))
        val link = requireNotNull(PrivateRecordReference.read(owner, pointer))
        val route = requireNotNull(link.external)
        val reader = LifeRecordReader(context)
        suspend fun original() = reader.original(owner, viewer, route)
        val row = requireNotNull(original())
        assertTrue(link.visibleRecord(owner, viewer, row))
        assertEquals(source, row.getString("source_chat"))
        assertEquals("昨天留下的随记", row.getJSONObject("content").getString("text"))
        assertEquals(viewer, AssistantWindowRouter.chat(context, owner))
        assertNull(reader.original(other, viewer, route))
        history.updateChatCharacterBinding(source, "乙", null, other)
        assertNull(original())
        history.updateChatCharacterBinding(source, "甲", null, owner)
        assertNotNull(original())
        ActivityNotes.withdraw(context, ref, "n")
        assertNull(original())
    }
}
