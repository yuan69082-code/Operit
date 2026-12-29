package com.ai.assistance.operit.data.preferences

import org.junit.Assert.assertThrows
import org.junit.Test

class EditorMemoryChoiceTest {
    @Test fun initialSelectionCanStartWithoutALibrary() {
        CharacterCardManager.EditorMemoryChoice(null, 0, "memory_Q").checkCurrent(null, 0)
    }

    @Test fun rejectConcurrentSwitchIncludingAChangeBackToTheOriginal() {
        val choice = CharacterCardManager.EditorMemoryChoice("memory_R", 3, "memory_Q")
        choice.checkCurrent("memory_R", 3)
        assertThrows(IllegalArgumentException::class.java) { choice.checkCurrent("daily_A", 4) }
        assertThrows(IllegalArgumentException::class.java) { choice.checkCurrent("memory_R", 5) }
        assertThrows(IllegalArgumentException::class.java) { choice.checkCurrent(null, 3) }
    }
}
