package com.ai.assistance.operit.core.memory

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.companion.SubjectSubmissionFeedback
import com.ai.assistance.operit.core.companion.SubjectSubmissionForms
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameter
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.IOException
import java.util.UUID

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DailyMemoryFormsTest {
    private val context get() = RuntimeEnvironment.getApplication() as Application
    private val db get() = AppDatabase.getDatabase(context).openHelper.writableDatabase
    private val actor = UUID.randomUUID().toString()
    private val now = 1_800_000_000_000L
    private lateinit var store: DailyMemoryStore
    private lateinit var maintenance: DailyMemoryMaintenance

    @Before fun open() {
        AppDatabase.closeDatabase()
        store = DailyMemoryStore(context)
        store.activate(actor, "Asia/Shanghai", now)
        maintenance = DailyMemoryMaintenance(context)
    }
    @After fun close() { AppDatabase.closeDatabase() }

    private fun tool(op: String?, id: String? = null) = AITool("companion_memory", buildList {
        add(ToolParameter("action", "form"))
        if (op != null) add(ToolParameter("operation", op))
        if (id != null) add(ToolParameter("id", id))
    })
    private fun form(op: String? = null, id: String? = null, owner: String = actor) =
        SubjectSubmissionForms.prepare(context, owner, "chat", tool(op, id))
    private fun execute(action: String, id: String?, details: JSONObject = JSONObject()) = runBlocking {
        DailyMemoryTool.execute(context, actor, "chat", action, id, details, 0)
    }
    private fun record(version: Int, protected: Boolean = false) {
        DailyMemoryIndex(context).put(actor, "memory", version, "标题", "正文", emptyList(), "event", now, now, "", null, JSONArray())
        store.registerRecord(actor, "memory", version, JSONObject().put("title", "标题").put("kind", "event")
            .put("layer", 1).put("protected", protected).put("importance", 0.3).put("state", "active"), now, "op", now)
    }
    private fun task(protected: Boolean = false): String {
        record(2, protected)
        repeat(3) { store.interaction(actor, now + it * 86_400_000L) }
        assertNotNull(maintenance.next(actor, "chat", now))
        return maintenance.status(actor, 0).getJSONArray("items").getJSONObject(0).getString("id")
    }

    @Test fun collectionGuideExplainsWhenReplayedDraftsDeferTheOriginalBatch() {
        val contract = execute("contract", null)
        val limits = contract.getJSONObject("limits")
        val recovery = contract.getString("collection_recovery")
        val window = limits.getInt("repeat_window")
        assertEquals("while_progressing", limits.getString("correction_attempts"))
        assertTrue(recovery.contains("同一批次的一次收集") && recovery.contains("连续${window}份"))
        assertTrue(recovery.contains("每份的校验错误与上次退回时相同"))
        assertTrue("retry_collection" in contract.getString("actions").split('|'))
        assertTrue(recovery.contains("retry_collection") && recovery.contains("顶层 id"))
        assertTrue(recovery.contains("retry 或 blocked") && recovery.contains("collection_blocked"))
        assertTrue(recovery.contains("items") && recovery.contains("next_offset"))
    }

    @Test fun itemThenUntargetedFormIsReadOnlyAndTargetedFormUsesTheJobVersion() {
        val id = task()
        val before = execute("maintenance_item", id)
        val blank = form("maintenance_decision")
        assertTrue(blank.getJSONObject("host").isNull("id"))
        assertFalse(blank.toString().contains(id))
        val schema = blank.getJSONObject("template")
        assertEquals(setOf("decision", "reason", "expected_version"), schema.keys().asSequence().toSet())
        assertTrue(schema.isNull("expected_version"))
        val sheet = form("maintenance_decision", id)
        assertEquals(id, sheet.getJSONObject("host").getString("id"))
        assertTrue(sheet.getString("submit").contains("action=maintenance_decision"))
        val request = sheet.getJSONObject("template")
        assertEquals(2, request.getInt("expected_version"))
        assertTrue(request.isNull("decision") && request.isNull("reason"))
        assertEquals(before.toString(), execute("maintenance_item", id).toString())
        request.put("decision", "keep").put("reason", "核对后仍有用")
        assertEquals("id", assertThrows(DailyMemoryContract.Issue::class.java) {
            execute("maintenance_decision", null, request)
        }.field)
        val saved = execute("maintenance_decision", id, request)
        assertTrue(saved.getBoolean("saved"))
        assertEquals(saved.toString(), execute("maintenance_decision", id, request).toString())
        assertEquals("done", execute("maintenance_item", id).getString("state"))
        assertThrows(DailyMemoryContract.Issue::class.java) { form("maintenance_decision", id) }
    }

    @Test fun wrongOwnerWrongTargetStaleAndProtectedFormsCannotWrite() {
        val id = task(protected = true)
        assertThrows(DailyMemoryContract.Issue::class.java) { form("maintenance_decision", id, "other") }
        assertThrows(DailyMemoryContract.Issue::class.java) { form("maintenance_decision", "memory") }
        assertThrows(DailyMemoryContract.Issue::class.java) { form("save", "memory") }
        assertThrows(DailyMemoryContract.Issue::class.java) { execute("save", "memory", JSONObject().put("quote", "正文")) }
        val request = form("maintenance_decision", id).getJSONObject("template").put("decision", "archive").put("reason", "尝试沉底")
        assertEquals("decision", assertThrows(DailyMemoryContract.Issue::class.java) {
            execute("maintenance_decision", id, request)
        }.field)
        assertEquals("active", store.record(actor, "memory")!!.getString("retention"))
        record(3)
        assertThrows(DailyMemoryContract.Issue::class.java) { form("maintenance_decision", id) }
        assertThrows(DailyMemoryContract.Issue::class.java) { execute("maintenance_decision", id, request.put("decision", "keep")) }
        assertEquals("expected_version", assertThrows(DailyMemoryContract.Issue::class.java) {
            execute("maintenance_decision", id, request.put("expected_version", 3))
        }.field)
        assertEquals("", execute("maintenance_item", id).getString("choice"))
    }

    @Test fun maintenanceUsesOnlyCurrentCitationsAndLateReceiptCannotReviewNewerMemory() {
        val id = task()
        repeat(13) { i ->
            db.execSQL("INSERT INTO dm_point(actor,source,point,start,end,quote,uuid,version,receipt) VALUES(?,?,?,0,1,'文','memory',?,'op')",
                arrayOf<Any>(actor, "source", "p${i.toString().padStart(2, '0')}", if (i == 12) 2 else 1))
        }
        assertEquals(12, execute("get", "memory").getJSONArray("evidence").length())
        val item = execute("maintenance_item", id)
        val points = item.getJSONObject("memory").getJSONArray("evidence")
        assertEquals(1, points.length())
        assertEquals("p12", points.getJSONObject(0).getString("point_id"))
        record(3)
        val before = store.record(actor, "memory")!!
        maintenance.receive(actor, JSONObject().put("job", item).put("choice", "2:keep:核对过")
            .put("result", JSONObject().put("saved", true).put("uuid", "memory").put("version", 2))
            .put("version", 3).put("reviewed_day", 100).put("review_after", 103))
        assertEquals(before.toString(), store.record(actor, "memory")!!.toString())
    }

    @Test fun pausedJobRequiresExplicitResumeAndPreservesInterruptedDecision() {
        val id = task()
        assertThrows(DailyMemoryContract.Issue::class.java) { form("maintenance_resume", id) }
        db.execSQL("UPDATE dm_maintenance SET state='blocked',choice='2:promote:理由:需保留' WHERE actor=? AND id=?",
            arrayOf<Any>(actor, id))
        assertThrows(DailyMemoryContract.Issue::class.java) { form("maintenance_decision", id) }
        val resume = form("maintenance_resume", id).getJSONObject("template")
        assertEquals("blocked", execute("maintenance_item", id).getString("state"))
        execute("maintenance_resume", id, resume.put("reason", "已核实连接恢复"))
        val prior = form("maintenance_decision", id).getJSONObject("template")
        assertEquals("promote", prior.getString("decision"))
        assertEquals("理由:需保留", prior.getString("reason"))
        assertThrows(DailyMemoryContract.Issue::class.java) { execute("maintenance_decision", id, prior.put("decision", "keep")) }
        assertEquals("pending", execute("maintenance_item", id).getString("state"))
    }

    @Test fun revisionDecisionUsesCurrentVersionAndCannotOverwriteCompletedReview() {
        record(2)
        record(3)
        val key = "memory:2"
        val sheet = form("revision_decision", key)
        val details = sheet.getJSONObject("template").put("reason", "核对完毕")
        assertEquals(3, details.getInt("memory_version"))
        assertEquals(key, sheet.getJSONObject("host").getString("id"))
        assertTrue(execute("revision_decision", key, details).getBoolean("saved"))
        assertTrue(execute("revision_decision", key, details).getBoolean("replayed"))
        assertThrows(DailyMemoryContract.Issue::class.java) { execute("revision_decision", key, details.put("reason", "改写旧回执")) }
    }

    @Test fun editFormReturnsOnlyWritableEvidenceWithoutChangingTheDraft() {
        store.putSource(actor, JSONObject().put("id", "s").put("chat", "chat").put("message", 1)
            .put("generation", 1).put("variant", 0).put("author", "user").put("at", now).put("start", 0).put("text", "原话"))
        val batch = requireNotNull(store.nextBatch(actor, now)).getString("id")
        val payload = JSONObject().put("title", "归拢").put("text", "正文").put("kind", "event").put("tags", JSONArray())
            .put("evidence", JSONArray().put(JSONObject().put("source", "s").put("quote", "原话")))
        store.collect(actor, batch, JSONObject().put("events", JSONArray().put(payload)).put("empty_sources", JSONArray()))
        val key = "$batch:0"
        val sheet = form("edit_draft", key)
        val input = sheet.getJSONObject("template").put("reason", "修订说明")
        val edit = input.getJSONObject("payload").put("text", "核实后的正文")
        assertEquals(setOf("source", "start", "quote"), edit.getJSONArray("evidence").getJSONObject(0).keys().asSequence().toSet())
        assertEquals("正文", store.draft(actor, key).getJSONObject("payload").getString("text"))
        execute("edit_draft", key, input)
        val review = form("review_decision", key).getJSONObject("template")
        assertEquals(2, review.getInt("expected_version"))
        assertEquals(key, review.getString("draft_id"))
    }

    @Test fun catalogAndFeedbackDistinguishFieldErrorsFromInterruptedWork() {
        val catalog = form().getJSONArray("operations")
        assertEquals(DailyMemoryTool.contract().getJSONArray("form_operations").toString(), catalog.toString())
        for (op in listOf("maintenance_decision", "thread_save", "save", "quick_save", "repair_index", "review_resume", "discard_batch")) {
            assertTrue(catalog.toString().contains(op))
            assertTrue(form(op).has("template"))
        }
        val failure = assertThrows(DailyMemoryContract.Issue::class.java) { form("maintenance_decison") }
        val feedback = SubjectSubmissionFeedback.rejected(tool("maintenance_decison"), failure, correctableInput = true)
        assertEquals("operation", feedback.getString("field"))
        assertFalse(feedback.getBoolean("saved"))
        assertFalse(feedback.getBoolean("stop_repair"))
        val memoryError = DailyMemoryContract.error(failure)
        assertFalse(memoryError.getBoolean("saved"))
        assertFalse(memoryError.getBoolean("stop_repair"))
        val network = IOException("offline")
        val write = AITool("companion_memory", listOf(ToolParameter("action", "maintenance_decision"), ToolParameter("id", "job")))
        for (unknown in listOf(network, IllegalArgumentException("store rejected its record"), org.json.JSONException("invalid receipt"))) {
            for (receipt in listOf(SubjectSubmissionFeedback.rejected(write, unknown, correctableInput = false), DailyMemoryContract.error(unknown))) {
                assertTrue(receipt.has("saved"))
                assertTrue(receipt.isNull("saved"))
                assertTrue(receipt.getBoolean("stop_repair"))
            }
        }
        val lost = java.io.IOException("lost receipt")
        val save = AITool("companion_diary", listOf(ToolParameter("action", "save")))
        val read = AITool("companion_diary", listOf(ToolParameter("action", "get")))
        assertEquals("unknown", SubjectSubmissionFeedback.storageFailureStatus(save, lost))
        assertNull(SubjectSubmissionFeedback.storageFailureStatus(read, lost))
        assertNull(SubjectSubmissionFeedback.storageFailureStatus(save, IllegalStateException("grant denied")))
        assertThrows(DailyMemoryContract.Issue::class.java) { DailyMemoryContract.date(JSONObject().put("day", "2026-02-30"), "day") }
    }
    @Test fun retryCollectionKeepsOriginalBatchWhenResettingTheScheduleFails() {
        val id = UUID.randomUUID().toString()
        store.setPool(actor, true, now + 1)
        db.execSQL("INSERT INTO dm_batch(id,actor,day,sources,state,attempts,retry_at) VALUES(?,?,'fixture','[]','blocked',3,70)",
            arrayOf<Any>(id, actor))
        db.execSQL("CREATE TEMP TRIGGER reject_retry_schedule BEFORE UPDATE OF next_collect ON dm_config " +
            "WHEN OLD.actor='$actor' BEGIN SELECT RAISE(ABORT, 'synthetic schedule failure'); END")
        try {
            assertThrows(android.database.sqlite.SQLiteException::class.java) { store.retryBatch(actor, id) }
            val row = store.batches(actor, 0).getJSONArray("items").getJSONObject(0)
            assertEquals(id, row.getString("id"))
            assertEquals("blocked", row.getString("state"))
            assertEquals(3, row.getInt("attempts"))
            assertEquals(70, row.getInt("retry_at"))
        } finally {
            db.execSQL("DROP TRIGGER reject_retry_schedule")
        }
    }

}
