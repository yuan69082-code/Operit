package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.model.ChatHistory
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class InternalStateToggleTest {
    @Test fun localTogglePreservesCardAndToolSelectionsAcrossReopen(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val cards = CharacterCardManager.getInstance(context)
        val role = cards.createCharacterCard(CharacterCard("", "本机状态测试", characterSetting = "保留原设定"))
        val other = cards.createCharacterCard(CharacterCard("", "另一位助手"))
        val chat = ChatHistory(title = "私聊", messages = emptyList(), characterCardId = role)
        ChatHistoryManager.getInstance(context).saveChatHistory(chat)
        val original = cards.getCharacterCard(role)
        // Ordinary card edits resolve inherited tools. Import keeps the disabled selection intact.
        val disabled = original.toolAccessConfig.copy(
            enabled = false, allowedBuiltinTools = listOf("sleep"), allowedSkills = listOf("keep"))
        val fixture = original.copy(toolAccessConfig = disabled)
        assertEquals(1, cards.importAllCharacterCardsFromBackupContent(Gson().toJson(listOf(fixture))).updated)
        val before = cards.getCharacterCard(role)
        assertFalse(before.toolAccessConfig.enabled)
        assertEquals(disabled, before.toolAccessConfig)
        val states = InternalStateStore(context)
        assertFalse(states.enabled(role))
        states.configure(role, true, selectTool = false)
        assertEquals(before, cards.getCharacterCard(role))

        val reopened = InternalStateStore(context)
        assertTrue(reopened.enabled(role))
        assertFalse(reopened.enabled(other))
        val frame = requireNotNull(reopened.prepare(role, chat.id, true, currentInput = "开始").internalStateFrame)
        assertEquals(role, frame.roleId)
        reopened.configure(role, false, selectTool = false)
        assertFalse(InternalStateStore(context).enabled(role))
        assertEquals(before, cards.getCharacterCard(role))
        reopened.configure(role, true, selectTool = false)
        val resumed = requireNotNull(reopened.prepare(role, chat.id, true, currentInput = "继续").internalStateFrame)
        assertNotEquals(frame.id, resumed.id)
        assertEquals(before, cards.getCharacterCard(role))
        assertFalse(reopened.enabled(other))
    }

    @Test fun originalConfigureStillSelectsInternalState(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val cards = CharacterCardManager.getInstance(context)
        val role = cards.createCharacterCard(CharacterCard("", "原入口"))
        val original = cards.getCharacterCard(role)
        // The original entrance should add the tool to an existing explicit selection.
        val selected = original.toolAccessConfig.copy(enabled = true, allowedBuiltinTools = listOf("sleep"))
        cards.updateCharacterCard(original.copy(toolAccessConfig = selected))
        assertEquals(selected, cards.getCharacterCard(role).toolAccessConfig)
        InternalStateStore(context).configure(role, true)
        val access = cards.getCharacterCard(role).toolAccessConfig
        assertTrue(access.enabled)
        assertTrue("companion_internal_state" in access.allowedBuiltinTools)
        assertTrue("sleep" in access.allowedBuiltinTools)
    }
}
