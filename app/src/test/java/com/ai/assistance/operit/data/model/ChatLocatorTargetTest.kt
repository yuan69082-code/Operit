package com.ai.assistance.operit.data.model

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatLocatorTargetTest {
    private val hit = ChatMessageLocatorPreview(
        timestamp = 42L, sender = "ai", previewContent = "原文", contentLength = 2,
        displayMode = "NORMAL", isFavorite = false, timestampOccurrence = 1, selectedVariantIndex = 2,
        timestampCount = 2, sourceHash = ChatLocatorTarget.sourceHash("原文"),
    )
    private val summary = ChatMessage("summary", "原文摘要", timestamp = 42L)
    private val selected = ChatMessage("ai", "原文", timestamp = 42L, selectedVariantIndex = 2)

    @Test fun copiedWindowsWithIdenticalTimesStillHaveDistinctAddresses() {
        val target = ChatLocatorTarget("branch", hit)
        val messages = listOf(summary, selected)
        assertEquals(-1, target.indexIn("parent", messages))
        assertEquals(1, target.indexIn("branch", messages))
        assertEquals(2, target.indexIn("branch", listOf(ChatMessage("user", "早些时候", 1L)) + messages))
    }

    @Test fun aPageBeginningMidTimestampMustLoadBothRowsBeforeJumping() {
        val target = ChatLocatorTarget("a", hit.copy(timestampOccurrence = 0))
        assertEquals(-1, target.indexIn("a", listOf(selected)))
        assertEquals(0, target.indexIn("a", listOf(selected, selected)))
    }

    @Test fun aDeletedChangedOrHiddenHitDoesNotSelectItsNeighbour() {
        val target = ChatLocatorTarget("a", hit)
        assertEquals(-1, target.indexIn("a", listOf(summary)))
        assertEquals(-1, target.indexIn("a", listOf(summary, selected.copy(content = "改写"))))
        assertEquals(-1, target.indexIn("a", listOf(summary, selected.copy(sender = "user"))))
        assertEquals(-1, target.indexIn("a", listOf(summary, selected.copy(selectedVariantIndex = 0))))
        assertEquals(-1, target.indexIn("a", listOf(summary,
            selected.copy(displayMode = ChatMessageDisplayMode.HIDDEN_PLACEHOLDER))))
    }
}
