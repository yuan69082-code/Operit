package com.ai.assistance.operit.data.repository

import com.ai.assistance.operit.data.model.MemoryAutoSaveCandidate
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MemoryTaskBindingTest {
    private val first = MemoryTaskBinding("甲", "memory_P", 0, "桥边🌂", null)

    @Test fun autoAndSelectedKeepExactGrantEvenAfterTheSameAssistantReclaimsTheLibrary() {
        val later = first.copy(generation = 2)
        for (source in listOf(MemoryAutoSaveCandidate.SOURCE_TYPE_REPLY_FINALIZED_AUTO,
            MemoryAutoSaveCandidate.SOURCE_TYPE_SELECTED_USER_MESSAGE)) {
            val row = MemoryAutoSaveCandidate(chatId = first.chat, sourceType = source, taskBinding = first.encode())
            val decoded = MemoryTaskBinding.decode(row.taskBinding)
            assertEquals(first, decoded)
            assertNotEquals(later, decoded)
            assertNotEquals(first.copy(actor = "乙"), decoded)
        }
        val group = first.copy(group = "同一把伞", generation = 4294967297L)
        assertEquals(group, MemoryTaskBinding.decode(group.encode()))
    }

    @Test fun oldOrDamagedRowsCannotAcquireAnOwnerFromTheActiveProfile() {
        assertNull(MemoryTaskBinding.decode(MemoryAutoSaveCandidate().taskBinding))
        assertNull(MemoryTaskBinding.decode("{"))
        for (key in listOf("actor", "profile", "generation", "chat", "group")) {
            val incomplete = JSONObject(first.encode()).apply { remove(key) }
            assertNull(MemoryTaskBinding.decode(incomplete.toString()))
        }
        for ((key, value) in listOf("actor" to JSONObject.NULL, "profile" to "", "generation" to -1,
            "generation" to 1.5, "generation" to "1", "chat" to " ", "group" to 12)) {
            assertNull(MemoryTaskBinding.decode(JSONObject(first.encode()).put(key, value).toString()))
        }
    }

    @Test fun evidenceSelectionKeepsLocalGrantOutOfSavedSourceMetadata() {
        val message = MemoryHistory.SourceMessage(1, "user", 0, "蓝伞在门边")
        val original = MemoryHistory.SourceWindow(first.chat, 1, 1, listOf(message))
        val selection = original.copy(binding = first).select(listOf(message.key(first.chat)))
        assertEquals(first, selection.binding)
        assertEquals(original.json().toString(), selection.json().toString())
    }
}
