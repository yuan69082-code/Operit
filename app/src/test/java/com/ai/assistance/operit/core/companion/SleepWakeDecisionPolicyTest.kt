package com.ai.assistance.operit.core.companion

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SleepWakeDecisionPolicyTest {
    @Test fun preparingAQuestionDoesNotRestartItsTwoMinuteDeadline() {
        assertEquals(90_000L, SleepWakeDecisionPolicy.remaining(5_000L, 35_000L))
        assertEquals(0L, SleepWakeDecisionPolicy.remaining(5_000L, 125_000L))
        assertEquals(0L, SleepWakeDecisionPolicy.remaining(5_000L, 150_000L))
    }

    private fun rest() = JSONObject().put("version", 7).put("content", JSONObject()
        .put("state", "resting").put("mode", "sleep").put("until", 1000L)
        .put("session_id", "original-sleep").put("started_at", 100L)
        .put("dream_trigger", JSONObject().put("selected", true)))

    @Test fun wakeKeepsRecallIdentityAndActualEnd() {
        val old = rest()
        val next = SleepWakeDecisionPolicy.apply(old, 7, 2000, null)!!
        assertEquals("awake", next.getString("state"))
        assertEquals("original-sleep", next.getString("previous_rest"))
        assertEquals(7, next.getInt("previous_rest_version"))
        assertEquals(2000L, next.getLong("actual_end"))
        assertEquals("resting", old.getJSONObject("content").getString("state"))
    }
    @Test fun extensionKeepsTheSameDreamAndOriginalStart() {
        val next = SleepWakeDecisionPolicy.apply(rest(), 7, 2000, 20)!!
        assertEquals(1_202_000L, next.getLong("until"))
        assertEquals(100L, next.getLong("started_at"))
        assertEquals("original-sleep", next.getString("session_id"))
        assertTrue(next.getJSONObject("dream_trigger").getBoolean("selected"))
        assertFalse(SubjectRestPolicy.due(next, 2001))
    }
    @Test fun staleOrEarlyTimersCannotOverwriteNewArrangements() {
        assertNull(SleepWakeDecisionPolicy.apply(rest(), 6, 2000, null))
        assertNull(SleepWakeDecisionPolicy.apply(rest(), 7, 999, null))
        val awake = rest().put("content", JSONObject().put("state", "awake"))
        assertNull(SleepWakeDecisionPolicy.apply(awake, 7, 2000, 10))
    }
}
