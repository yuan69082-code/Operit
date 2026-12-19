package com.ai.assistance.operit.core.companion

import org.junit.Assert.*
import org.junit.Test

class InboxHandoffTest {
    @Test fun identitySurvivesRetriesAndSeparatesWindowsAndIdenticalMessages() {
        val id = InboxHandoff.id("a", 41)
        assertEquals(id, InboxHandoff.id("a", 41))
        assertNotEquals(id, InboxHandoff.id("b", 41))
        assertNotEquals(id, InboxHandoff.id("a", 42))
    }

    @Test fun onlyKnownFailuresCanReenterTheQueue() {
        assertTrue(InboxHandoff.mayFinish("failed", "queued"))
        assertTrue(InboxHandoff.mayFinish("sending", "saved"))
        assertTrue(InboxHandoff.mayFinish("saved", "completed"))
        for (terminal in listOf("completed", "unknown")) {
            for (status in listOf("queued", "saved", "completed", "failed", "unknown"))
                assertFalse(InboxHandoff.mayFinish(terminal, status))
        }
        assertFalse(InboxHandoff.mayFinish("sending", "queued"))
        assertFalse(InboxHandoff.mayFinish("saved", "queued"))
    }

    @Test fun handoffRequiresTheSameRunningTurnAndEveryConfirmedResult() {
        val turn = InboxHandoff.Boundary("owner", "chat")
        val done = listOf("completed", "completed")
        assertFalse(turn.canYield(done))
        turn.request("owner", "other")
        turn.request("other", "chat")
        assertFalse(turn.canYield(done))
        turn.request("owner", "chat")
        assertFalse(turn.canYield(emptyList()))
        for (status in listOf("failed", "denied", "cancelled", "partial", "unknown", null))
            assertFalse(turn.canYield(listOf("completed", status)))
        assertTrue(turn.canYield(done))
        assertFalse(InboxHandoff.Boundary("owner", "chat").canYield(done))
    }
}
