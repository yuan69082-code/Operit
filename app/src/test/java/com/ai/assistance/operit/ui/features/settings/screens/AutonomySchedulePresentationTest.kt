package com.ai.assistance.operit.ui.features.settings.screens

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutonomySchedulePresentationTest {
    @Test
    fun summaryKeepsOverlappingCurrentItemsAndSimultaneousNextItems() {
        val recent = item(100, 200, "failed")
        val first = item(250, 400, "working")
        val second = item(300, 350, "paused")
        val nextFirst = item(400, 450, "planned")
        val nextSecond = item(400, 500, "planned")
        val later = item(450, 600, "planned")

        val summary = autonomyDaySummary(listOf(recent, first, second, nextFirst, nextSecond, later), now = 300)

        assertEquals(listOf(first, second), summary.current)
        assertEquals(recent, summary.recent)
        assertEquals(listOf(nextFirst, nextSecond), summary.next)
    }

    @Test
    fun summaryDoesNotCallAnElapsedOrCompletedSlotCurrent() {
        val elapsed = item(100, 300, "planned")
        val completedEarly = item(250, 400, "completed")
        val declined = item(400, 500, "declined")

        val summary = autonomyDaySummary(listOf(elapsed, completedEarly, declined), now = 300)

        assertTrue(summary.current.isEmpty())
        assertEquals(completedEarly, summary.recent)
        assertTrue(summary.next.isEmpty())
        assertEquals(elapsed, autonomyDaySummary(listOf(elapsed), now = 300).recent)
    }

    @Test
    fun lockedSurpriseNeverEntersSummaryOrExposesDerivedDetails() {
        val surprise = item(400, 500, "planned")
            .put("surprise", true).put("locked", true).put("goal", "密封正文")
            .put("progress", "私密进度").put("manual_resume_requested", "private-id")
        val cancelled = item(200, 250, "cancelled")

        val summary = autonomyDaySummary(listOf(surprise, cancelled), now = 300)

        assertTrue(summary.current.isEmpty())
        assertNull(summary.recent)
        assertTrue(summary.next.isEmpty())
        assertNull(autonomyEventEvidence(surprise))
    }

    @Test
    fun evidenceRequiresAKnownPauseReasonAndASavedRequestMarker() {
        val item = item(100, 200, "paused").put("pause_reason", "explicit")
            .put("progress", "记录了一条材料").put("manual_resume_requested", "request-id")

        val evidence = requireNotNull(autonomyEventEvidence(item))
        assertEquals("明确选择暂停", evidence.pause)
        assertEquals("记录了一条材料", evidence.progress)
        assertTrue(evidence.resumeSaved)

        item.put("pause_reason", "unknown").put("manual_resume_requested", JSONObject.NULL)
        val unknown = requireNotNull(autonomyEventEvidence(item))
        assertNull(unknown.pause)
        assertFalse(unknown.resumeSaved)

        item.put("status", "completed").put("manual_resume_requested", "old-id")
        assertFalse(requireNotNull(autonomyEventEvidence(item)).resumeSaved)
    }

    private fun item(start: Long, end: Long, status: String): JSONObject = JSONObject()
        .put("start", start).put("end", end).put("status", status)
}
