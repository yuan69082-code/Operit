package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ConcernRecallBudgetTest {
    private fun note(i: Int) = JSONObject().put("id", "note-$i").put("type", "subject_direction")
        .put("owner", "A").put("status", "retrieved").put("selection_reason", "STANDING_CONCERN")
        .put("locator", JSONObject().put("kind", "direction").put("id", "d$i").put("version", 3))
        .put("detail", "companion_internal_state get section=concerns id=direction:d$i")
        .put("excerpt", true).put("full_concern_read", false)
        .put("text", JSONObject().put("brief", "蓝伞$i" + "甲".repeat(110)).put("status", "active")
            .put("progress", "店家改了时间").put("waiting", "等确认").put("pinned", true)
            .put("protected", true).put("focus", "乙".repeat(120)).put("importance", "丙".repeat(120)).toString())

    private fun memory(id: String, lane: String = "related") = JSONObject()
        .put("id", id).put("owner", "A").put("status", "retrieved").put("type", "memory_record")
        .put("text", "下班过桥去取修好的蓝伞").put("excerpt", true).put("memory_lane", lane)
        .put("selection_reason", if (lane == "natural") "NATURAL_RECALL" else "CURRENT_INPUT_RELEVANCE")
        .put("locator", JSONObject().put("uuid", id).put("revision", 1))

    private fun select(rows: List<JSONObject>, limit: Int = 4096, trace: JSONArray = JSONArray()): List<JSONObject> {
        val source = JSONObject().put("inner_structure", JSONObject()).put("category_events", JSONObject())
            .put("unions", JSONObject()).put("retrieved_materials", JSONArray(rows))
        val original = source.toString()
        val result = SubjectMaterialBudget.select(source, limit, trace)
        assertEquals(original, source.toString())
        assertEquals(limit, result.getJSONObject("material_budget").getInt("limit_tokens"))
        assertTrue(SubjectMaterialBudget.estimate(result.toString()) + SubjectMaterialBudget.ENVELOPE_RESERVE <= limit)
        val sent = result.getJSONArray("retrieved_materials")
        return (0 until sent.length()).map { sent.getJSONObject(it) }
    }

    @Test fun directMatchSharesCapWithFourLongNotesAndKeepsTheirVersionAndWait() {
        val notes = List(4, ::note)
        val match = memory("old")
        val input = notes + match
        assertTrue(input.sumOf { SubjectMaterialBudget.estimate(it.toString()) } > 3000)
        for (limit in listOf(4096, 8192)) {
            val trace = JSONArray()
            val sent = select(input, limit, trace)
            assertEquals(5, sent.size)
            assertTrue(sent.sumOf { SubjectMaterialBudget.estimate(it.toString()) } <= 3000)
            assertEquals(match.toString(), sent.single { it.has("memory_lane") }.toString())
            assertTrue((0 until trace.length()).all { trace.getJSONObject(it).getBoolean("selected") })
            notes.forEach { original ->
                val delivered = sent.single { it.getString("id") == original.getString("id") }
                assertEquals(original.get("locator").toString(), delivered.get("locator").toString())
                assertFalse(delivered.getBoolean("full_concern_read"))
                val view = JSONObject(delivered.getString("text"))
                for (key in listOf("brief", "status", "progress", "waiting", "pinned", "protected"))
                    assertEquals(JSONObject(original.getString("text")).get(key), view.get(key))
            }
        }
    }

    @Test fun noReservationForNaturalOrNeighborAndNoExpansionOfSmallRequests() {
        val notes = List(4, ::note)
        val original = select(notes).map { it.toString() }
        for (row in listOf(memory("natural", "natural"), memory("neighbor").put("related_to", "其他事"))) {
            assertEquals(original, select(notes + row).map { it.toString() })
        }
        val roomy = notes.take(2) + memory("old")
        assertEquals(roomy.map { it.toString() }, select(roomy).map { it.toString() })
        val small = select(notes + memory("old"), 2048)
        assertTrue(small.any { it.getString("id") == "note-0" })
        assertTrue(small.all { it.toString() in (notes + memory("old")).map(JSONObject::toString) })
    }

    @Test fun fullWaitAndProgressCannotBeEvictedByAnOrdinaryHit() {
        val notes = List(4) { i ->
            val note = note(i)
            val view = JSONObject(note.getString("text")).put("progress", "改".repeat(120))
                .put("waiting", "等".repeat(120)).put("importance", "重要").put("focus", "注意")
            note.put("text", view.toString())
        }
        val direct = memory("old").put("evidence_keys", JSONArray(List(4) { "key$it".repeat(15) }))
        for (limit in listOf(4096, 8192)) {
            val original = select(notes, limit).map { it.toString() }
            assertEquals(4, original.size)
            assertEquals(original, select(notes + direct, limit).map { it.toString() })
        }
    }

    @Test fun controlAndWakeStayFirstAndRejectedRowsDoNotConsumeRecallCapacity() {
        val rest = JSONObject().put("id", "rest").put("type", "subject_rest").put("control_state", true)
        val wake = JSONObject().put("id", "wake").put("type", "dream_not_reality").put("waking_recall", true)
            .put("text", "梦醒时的材料")
        val oversized = memory("large").put("text", "长".repeat(2000))
        val notes = List(4, ::note)
        val sent = select(notes + listOf(memory("old"), wake, rest))
        assertEquals(listOf("rest", "wake"), sent.take(2).map { it.getString("id") })
        assertTrue(sent.any { it.getString("id") == "old" })
        val trace = JSONArray()
        val rows = select(listOf(oversized, note(0), memory("old")), trace = trace)
        assertEquals(listOf("note-0", "old"), rows.map { it.getString("id") })
        assertFalse(trace.getJSONObject(0).getBoolean("selected"))
        assertEquals(note(0).getString("text"), rows.first().getString("text"))
    }
}
