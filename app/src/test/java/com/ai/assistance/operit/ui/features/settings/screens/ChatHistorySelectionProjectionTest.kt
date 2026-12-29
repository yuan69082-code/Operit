package com.ai.assistance.operit.ui.features.settings.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatHistorySelectionProjectionTest {
    private val catalog = setOf("a1", "a2", "b1")
    private val selected = setOf("a1", "a2")

    @Test
    fun switchingToADifferentFilterDoesNotReplaceOrDiscardSelectedChats() {
        val result = projectChatHistorySelection(catalog, setOf("b1"), selected)

        assertEquals(selected, result.selectedIds)
        assertEquals(1, result.matchingCount)
        assertEquals(0, result.matchingSelectedCount)
        assertEquals(2, result.outsideFilterCount)
        assertTrue(result.removedIds.isEmpty())
    }

    @Test
    fun emptyFilterAndOnlyOneVisibleSelectedChatHaveIndependentCounts() {
        val oneMatch = projectChatHistorySelection(catalog, setOf("a1"), selected)
        val noMatches = projectChatHistorySelection(catalog, emptySet(), selected)

        assertEquals(1, oneMatch.matchingSelectedCount)
        assertEquals(1, oneMatch.outsideFilterCount)
        assertEquals(selected, noMatches.selectedIds)
        assertEquals(0, noMatches.matchingCount)
        assertEquals(0, noMatches.matchingSelectedCount)
        assertEquals(2, noMatches.outsideFilterCount)
    }

    @Test
    fun onlyAnAuthoritativeCatalogCanIdentifyARemovedSelection() {
        val pending = projectChatHistorySelection(null, emptySet(), selected)
        val changed = projectChatHistorySelection(setOf("a2", "b1"), setOf("b1"), selected)
        val empty = projectChatHistorySelection(emptySet(), emptySet(), selected)

        assertTrue(pending.selectedIds.isEmpty())
        assertTrue(pending.removedIds.isEmpty())
        assertEquals(setOf("a2"), changed.selectedIds)
        assertEquals(setOf("a1"), changed.removedIds)
        assertEquals(selected, empty.removedIds)
    }
}
