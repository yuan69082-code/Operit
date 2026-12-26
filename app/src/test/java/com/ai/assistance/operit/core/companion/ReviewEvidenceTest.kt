package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReviewEvidenceTest {
    private val role = "r"
    private val chat = "private-chat"
    private val activity = "today"
    private val entries = mutableMapOf<Pair<String, String>, JSONObject>()
    private val actions = mutableMapOf<String, JSONObject>()
    private val memories = mutableMapOf<String, JSONObject>()
    private val proof = ReviewEvidence(role, { kind, id -> entries[kind to id] }, { id, frame ->
        entries["activity_part" to "$id:request:$frame:1"]
    }, memories)

    init {
        entries["activity" to activity] = JSONObject().put("owner", role).put("source_chat", chat)
            .put("id", activity).put("parent", "private")
    }

    private fun part(kind: String) = JSONObject().put("owner", role).put("source_chat", chat)
        .put("parent", activity).put("activity_id", activity).put("kind", kind)

    private fun action(id: String, tool: String, op: String, target: String, result: JSONObject, details: JSONObject = JSONObject(),
                       arguments: List<Pair<String, String>>? = null): JSONObject {
        val params = arguments ?: listOf("action" to op, "id" to target, "details" to details.toString()).filter { it.second.isNotEmpty() }
        val parameters = JSONArray(params.map { (name, value) ->
            JSONObject().put("name", name).put("value", value)
        })
        val request = JSONObject().put("tool", tool).put("parameters", parameters)
        val step = InnerStructure.hash(ActivityCheckpoint.requestKey(request))
        val life = entries.getOrPut("life_activity" to activity) { JSONObject().put("owner", role)
            .put("source_chat", chat).put("id", activity).put("operation_refs", JSONArray()) }
        ActivityCheckpoint.bind(life, step, id)
        return JSONObject().put("owner", role).put("source_chat", chat).put("parent", "private")
            .put("id", id).put("activity_id", activity).put("activity_step", step).put("request", request)
            .put("at", 100).put("finished_at", 120).put("status", "completed")
            .put("receipt", JSONObject().put("success", true).put("text", result.toString())).also { actions[id] = it }
    }

    private fun review(target: String, id: String) = JSONObject().put("target", target).put("reviewed", "核对原件")
        .put("organization", "changed").put("reason", "整理索引").put("action_ids", JSONArray().put(id)).put("refinement", "none")

    private fun finish(vararg results: JSONObject): JSONObject {
        val slot = JSONObject().put("id", "s").put("activity", "review").put("status", "working")
            .put("targets", JSONArray(results.map { it.getString("target") })).put("activity_ids", JSONArray().put(activity))
        val plan = JSONObject().put("owner", role).put("version", 3).put("items", JSONArray().put(slot))
        val report = JSONObject().put("slot_id", "s").put("expected_version", 3).put("status", "completed")
            .put("note", "核对完毕").put("review_results", JSONArray(results.toList()))
        val before = plan.toString()
        try { PrivateTimePolicy.progress(plan, report, proof) { actions[it] } }
        catch (invalid: IllegalArgumentException) {
            assertEquals(before, plan.toString())
            throw invalid
        }
        return slot
    }

    private fun annotation() = action("op", "companion_study", "annotate", "book",
        JSONObject().put("saved", true).put("book", "book").put("author", role).put("saved_at", 110)
            .put("operation_id", "note").put("version", "v1").put("reply_id", "reply"),
        JSONObject().put("operation_id", "note").put("version", "v1"))

    @Test fun oldOrUnrelatedAnnotationCannotCompleteTwoAreas() {
        val original = annotation()
        val reading = review("reading", "op")
        assertThrows(IllegalArgumentException::class.java) { finish(review("todos", "op"), review("memory", "op")) }
        original.put("activity_id", "yesterday")
        assertThrows(IllegalArgumentException::class.java) { finish(reading) }
        original.put("activity_id", activity).put("parent", "group:g")
        assertThrows(IllegalArgumentException::class.java) { finish(reading) }
        original.put("parent", "private").put("source_chat", "other")
        assertThrows(IllegalArgumentException::class.java) { finish(reading) }
        original.put("source_chat", chat)
        assertEquals("completed", finish(reading).getString("status"))
        assertEquals("completed", original.getString("status"))
    }

    @Test fun aReplayedPostCanStillBeCitedAsHistoryWithoutClaimingANewChange() {
        val old = annotation().getJSONObject("receipt")
        old.put("text", JSONObject(old.getString("text")).put("saved_at", 1).toString())
        val result = review("reading", "op").put("reviewed", "重新看过昨天对旧版的批注 op")
        assertThrows(IllegalArgumentException::class.java) { finish(result) }
        result.put("organization", "not_needed").put("reason", "仍保留原意")
        assertEquals("completed", finish(result).getString("status"))
        assertEquals(1, JSONObject(old.getString("text")).getInt("saved_at"))
    }

    @Test fun fileClaimsRequireTheStructuredHostOperationAndOriginalPath() {
        val receipt = action("file", "write_file", "", "", JSONObject(),
            arguments = listOf("path" to "/notes", "content" to "保存")).getJSONObject("receipt")
        val data = JSONObject().put("__type", "com.ai.assistance.operit.core.tools.FileOperationData")
            .put("operation", "write").put("path", "/notes").put("successful", true)
        receipt.put("text", "操作回执").put("data", data.toString())
        assertEquals("completed", finish(review("files", "file")).getString("status"))
        assertThrows(IllegalArgumentException::class.java) { finish(review("todos", "file")) }
        receipt.put("data", data.put("path", "/other").toString())
        assertThrows(IllegalArgumentException::class.java) { finish(review("files", "file")) }
        receipt.put("data", data.put("path", "/notes").put("successful", false).toString())
        assertThrows(IllegalArgumentException::class.java) { finish(review("files", "file")) }
    }

    @Test fun fileTransfersRequireTheirDestinationAndCannotClaimANoOp() {
        for (op in listOf("move", "copy")) {
            val data = JSONObject().put("__type", "com.ai.assistance.operit.core.tools.FileOperationData")
                .put("operation", op).put("path", "/notes").put("successful", true)
            fun checkResult(suffix: String, to: String, actual: String?, changed: Boolean?, status: String = "completed") {
                val id = "$op-$suffix"
                val row = action(id, "${op}_file", "", "", JSONObject(),
                    arguments = listOf("source" to "/notes", "destination" to to))
                row.put("status", status).getJSONObject("receipt").put("data",
                    data.put("destination", actual).put("changed", changed).toString())
                if (suffix == "confirmed") assertEquals("completed", finish(review("files", id)).getString("status"))
                else assertThrows(IllegalArgumentException::class.java) { finish(review("files", id)) }
            }
            checkResult("confirmed", "/saved", "/saved", true)
            checkResult("unchanged", "/alias", "/alias", false)
            checkResult("same", "/notes", "/notes", true)
            checkResult("different", "/saved", "/other", true)
            checkResult("legacy", "/saved", null, null)
            checkResult("partial", "/saved", "/saved", true, "partial")
            checkResult("unknown", "/saved", "/saved", true, "unknown")
        }
    }

    @Test fun readingAddReturningThePriorEntryIsNotANewSave() {
        val url = "https://example.invalid/chapter"
        val entry = JSONObject().put("id", "article").put("owner", role).put("url", url).put("added", 110)
        val receipt = action("add", "companion_reading", "add", "", entry,
            arguments = listOf("action" to "add", "url" to url, "title" to "文章", "text" to "摘要")).getJSONObject("receipt")
        assertEquals("completed", finish(review("reading", "add")).getString("status"))
        receipt.put("text", entry.put("added", 1).toString())
        assertThrows(IllegalArgumentException::class.java) { finish(review("reading", "add")) }
    }

    @Test fun quickQuoteAndMaintenanceNeedTheHostsCurrentPublication() {
        val memory = JSONObject().put("uuid", "m").put("version", 1).put("receipt", "quote:point").put("saved", true)
            .put("already_saved_points", JSONArray().put("point"))
        memories["m"] = JSONObject(memory.toString()).put("recorded_at", 111)
        action("quote", "companion_memory", "save", "", memory, JSONObject().put("quote", "原话"))
        assertEquals("completed", finish(review("memory", "quote")).getString("status"))
        val operation = "maint:" + com.ai.assistance.operit.core.memory.DailyMemoryContract.hash("r:review-1")
        memory.put("version", 2).put("receipt", operation)
        memories["m"] = JSONObject(memory.toString()).put("recorded_at", 115)
        val decision = JSONObject().put("decision", "promote").put("expected_version", 1)
        action("maintenance", "companion_memory", "maintenance_decision", "review-1", memory, decision)
        action("other", "companion_memory", "maintenance_decision", "review-2", memory, decision)
        assertEquals("completed", finish(review("memory", "maintenance")).getString("status"))
        assertThrows(IllegalArgumentException::class.java) { finish(review("memory", "other")) }
        memories.getValue("m").put("recorded_at", 1)
        assertThrows(IllegalArgumentException::class.java) { finish(review("memory", "maintenance")) }
    }

    @Test fun missingOrChangedCheckpointCannotBorrowAnotherAction() {
        val original = annotation()
        val reading = review("reading", "op")
        val life = entries.getValue("life_activity" to activity)
        life.getJSONArray("operation_refs").getJSONObject(0).put("action_id", "other")
        assertThrows(IllegalArgumentException::class.java) { finish(reading) }
        original.remove("activity_id")
        assertThrows(IllegalArgumentException::class.java) { finish(reading) }
        entries["activity_part" to "$activity:tool:op:completed"] = part("operation")
            .put("content", JSONObject().put("status", "completed").put("action_id", "op"))
        assertEquals("completed", finish(reading).getString("status"))
        original.put("status", "unknown")
        assertThrows(IllegalArgumentException::class.java) { finish(reading) }
        assertEquals("unknown", original.getString("status"))
    }

    @Test fun currentActionsRequireTheirOwnObjectsAndVersions() {
        val saved = JSONObject().put("id", "task").put("saved", true).put("updated", 110).put("version", 4)
        val todo = action("todo", "companion_todo", "save", "task", JSONObject().put("saved_item", saved),
            JSONObject().put("expected_version", 3))
        val memory = JSONObject().put("uuid", "m").put("version", 5).put("receipt", "save-m").put("saved", true)
        memories["m"] = JSONObject(memory.toString()).put("recorded_at", 115)
        action("memory", "companion_memory", "save", "m", memory,
            JSONObject().put("operation_id", "save-m").put("target_uuid", "m").put("expected_version", 4))
        fun submit() = finish(review("todos", "todo"), review("memory", "memory"))
        assertEquals("completed", submit().getString("status"))
        memories.getValue("m").put("recorded_at", 1)
        assertThrows(IllegalArgumentException::class.java) { submit() }
        memories.getValue("m").put("recorded_at", 115)
        for (wrong in listOf(saved.put("id", "other").toString(), saved.put("id", "task").put("version", 2).toString())) {
            todo.getJSONObject("receipt").put("text", JSONObject().put("saved_item", JSONObject(wrong)).toString())
            assertThrows(IllegalArgumentException::class.java) { submit() }
        }
    }

    @Test fun onlyTheAdoptionFrameCanLinkAnInternalRecordAcrossRounds() {
        val record = JSONObject().put("id", "stance").put("owner", role).put("version", 2)
            .put("content", JSONObject().put("family", "stance"))
        val envelope = JSONObject().put("value", record).put("frame_id", "adopted")
        entries["inner_record" to "stance"] = envelope
        val ref = JSONObject().put("kind", "inner").put("id", "stance").put("version", 2)
        val result = review("personality", "unused").put("action_ids", JSONArray()).put("record_refs", JSONArray().put(ref))
        assertThrows(IllegalArgumentException::class.java) { finish(result) }
        entries["activity_part" to "$activity:request:adopted:1"] = part("request")
            .put("content", JSONObject().put("frame_id", "adopted"))
        assertEquals("completed", finish(result).getString("status"))
        assertThrows(IllegalArgumentException::class.java) { finish(result.put("target", "relationships")) }
        result.put("target", "personality")
        record.put("version", 3)
        assertThrows(IllegalArgumentException::class.java) { finish(result) }
        record.put("version", 2)
        envelope.put("frame_id", "other")
        assertThrows(IllegalArgumentException::class.java) { finish(result) }
    }
}
