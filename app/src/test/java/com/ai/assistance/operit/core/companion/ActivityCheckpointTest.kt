package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ActivityCheckpointTest {
    private fun active() = JSONObject().put("owner", "a").put("source_chat", "c").put("id", "task")
        .put("event", "起初只想核对原文").put("phase", "executing").put("parent", "executing")

    private fun resumed() = active().apply {
        ActivityCheckpoint.bind(this, "step", "a1")
        ActivityCheckpoint.transition(this, "paused", 7, "user_message", 2)
        ActivityCheckpoint.decide(this, "continue", "想继续", JSONObject(), 3)
        ActivityCheckpoint.transition(this, "executing", null, null, 4)
    }

    private fun action(status: String) = JSONObject().put("id", "a1").put("owner", "a").put("source_chat", "c")
        .put("activity_id", "task").put("activity_step", "step").put("status", status)
        .put("request", JSONObject().put("tool", "write_file")).apply {
            if (status != "started") put("receipt", JSONObject().put("success", status == "completed").put("text", "仅限原回执"))
        }

    @Test fun progressIsDistinctFromExternalResultsAndSurvivesTheNextFrame() {
        val row = active()
        val details = JSONObject().put("motivation", "弄清引用").put("progress", "我以为保存了")
            .put("obstacle", "仍需校对").put("next_step", "核对页码")
        ActivityCheckpoint.decide(row, "checkpoint", "保留读到的地方", details, 1)
        ActivityCheckpoint.bind(row, "step", "a1")
        ActivityCheckpoint.transition(row, "paused", 7, "process_recreated", 2)
        ActivityCheckpoint.decide(row, "continue", "接着读", JSONObject(), 3)
        ActivityCheckpoint.transition(row, "executing", null, null, 4)
        val summary = ActivityCheckpoint.summary(row) { action("started") }
        assertEquals("起初只想核对原文", row.getString("event"))
        assertEquals(7, summary.getInt("tools_used"))
        assertEquals("process_recreated", summary.getString("last_interruption"))
        ActivityCheckpoint.fields.forEach { assertEquals(details.get(it), summary.get(it)) }
        assertEquals("unknown_or_in_progress", summary.getJSONArray("recent_receipts").getJSONObject(0).getString("status"))
        assertFalse(ActivityCheckpoint.summary(row) { action("completed") }.toString().contains("仅限原回执"))
    }

    @Test fun budgetUpdatesAndLateCompletionNeverUndoAnExplicitDecision() {
        for ((choice, phase) in listOf("pause" to "paused", "end" to "ended", "continue" to "ready")) {
            val row = active()
            ActivityCheckpoint.decide(row, choice, "自主选择", JSONObject(), 9)
            ActivityCheckpoint.transition(row, "executing", 5, null, 10)
            ActivityCheckpoint.transition(row, "completed", 3, null, 11)
            assertEquals(phase, row.getString("phase"))
            assertEquals(if (choice == "pause") "pending" else phase, row.getString("parent"))
            assertEquals(5, row.getInt("tools_used"))
            if (choice != "continue") assertTrue(runCatching {
                ActivityCheckpoint.transition(row, "executing", null, null, 12)
            }.isFailure)
        }
    }

    @Test fun noRepeatedEffectAfterResumeEvenWithAnUncertainReceipt() {
        val row = resumed()
        for (status in listOf("completed", "unknown", "partial", "cancelled", "started")) {
            val original = action(status)
            assertSame(original, ActivityCheckpoint.previous(row, "step", null) { original })
            assertSame(original, ActivityCheckpoint.previous(row, "step", "a1") { original })
        }
        val failed = action("failed")
        assertSame(failed, ActivityCheckpoint.previous(row, "step", "other") { failed })
        assertNull(ActivityCheckpoint.previous(row, "step", "a1") { failed })
        assertNull(ActivityCheckpoint.previous(row, "different", null) { fail("unrelated operation"); null })
    }

    @Test fun cannotBorrowAnOperationFromAnotherActivityOwnerOrWindow() {
        for (key in listOf("owner", "source_chat", "id", "activity_id", "activity_step")) {
            val forged = action("completed").put(key, "another")
            assertTrue(runCatching { ActivityCheckpoint.previous(resumed(), "step", null) { forged } }.isFailure)
        }
        assertTrue(runCatching { ActivityCheckpoint.previous(resumed(), "step", null) { null } }.isFailure)
        assertEquals("unverified", ActivityCheckpoint.summary(resumed()) { null }
            .getJSONArray("recent_receipts").getJSONObject(0).getString("status"))
    }

    @Test fun newCallsWithinOneRunAreNotTreatedAsRecoveryAndPreviewIsBounded() {
        val row = resumed()
        val sameRun = action("completed").put("activity_run", 1)
        assertNull(ActivityCheckpoint.previous(row, "step", null) { sameRun })
        repeat(20) { ActivityCheckpoint.bind(row, "k$it", "a$it") }
        ActivityCheckpoint.fields.forEach { row.put(it, "\"".repeat(600)) }
        var reads = 0
        val index = ActivityCheckpoint.summary(row) { id ->
            reads++
            action("completed").put("id", id).put("activity_step", id.replace("a", "k"))
        }
        assertTrue(index.toString().length <= 1200)
        assertEquals(3, reads)
        assertEquals(21, index.getInt("operation_count"))
        assertEquals("a19", index.getJSONArray("recent_receipts").getJSONObject(0).getString("action_id"))
    }

    @Test fun parameterOrderDoesNotCreateANewStepButDifferentValuesDo() {
        val path = JSONObject().put("name", "path").put("value", "file")
        val body = JSONObject().put("name", "body").put("value", "A")
        fun request(vararg params: JSONObject) = ActivityCheckpoint.requestKey(JSONObject().put("tool", "write_file")
            .put("parameters", JSONArray(params.toList()))).toString()
        assertEquals(request(path, body), request(body, path))
        val original = request(path, body)
        assertNotEquals(original, request(path, body.put("value", "B")))
    }
}
