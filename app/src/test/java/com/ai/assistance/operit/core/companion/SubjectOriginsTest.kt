package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SubjectOriginsTest {
    private fun source(ref: String, dream: String = "winter", version: Int = 2) =
        JSONObject().put("id", ref).put("owner", "a").put("status", "retrieved").put("text", "此处有私域原文")
            .put("type", "dream_not_reality").put("locator", JSONObject().put("kind", "dream_process")
                .put("id", dream).put("version", version))

    private fun frame(vararg rows: JSONObject) = InternalStateFrame("f1", "a", "solo", 1L, 1L, setOf("real"), emptyMap(), 0L,
        materialSources = rows.associate { it.getString("id") to it.toString() })

    @Test fun multipleRootsAndRevisionsArePreservedWithoutCopyingText() {
        val f = frame(source("a"), source("b"), source("c", "spring"), source("d", version = 3))
        val resolved = SubjectOrigins.resolve(f, JSONArray(listOf("a", "b", "c", "d", "real")))
        assertEquals(4, resolved.length())
        assertFalse(resolved.toString().contains("私域原文"))
        assertEquals(setOf("dream_process/winter/2", "dream_process/winter/3", "dream_process/spring/2", "event/real/1"),
            (0 until resolved.length()).map { val row = resolved.getJSONObject(it)
                assertEquals("a", row.getString("owner"))
                listOf(row.getString("kind"), row.getString("id"), row.getInt("version")).joinToString("/")
            }.toSet())
    }

    @Test fun guessesFailedReadsAndForeignEvidenceNeverEnterHistory() {
        for (item in listOf(source("x").put("owner", "b"), source("x").put("local_chat", "different"),
                source("x").put("status", "failed"), source("x").put("type", "dream_index"),
                source("x").put("body_read", false), source("x", version = 0), source("x").apply {
                    getJSONObject("locator").put("owner", "b") })) {
            assertThrows(IllegalArgumentException::class.java) { SubjectOrigins.resolve(frame(item), JSONArray().put("x")) }
            assertTrue(SubjectOrigins.delivered(frame(item), 2L).isEmpty())
        }
        assertThrows(IllegalArgumentException::class.java) { SubjectOrigins.resolve(frame(), JSONArray().put("unknown")) }
        assertThrows(IllegalArgumentException::class.java) { SubjectOrigins.resolve(frame(), JSONArray().put(source("x"))) }
    }

    @Test fun projectionAndExplicitVisitHaveDistinctReceiptsAndRetriesDoNotCountTwice() {
        val f = frame(source("a").put("waking_recall", true), source("b").put("waking_recall", true))
        val first = SubjectOrigins.delivered(f, 2L).single()
        assertEquals("surfaced", first.getString("kind"))
        assertEquals("WAKING_RECALL", first.getString("reason"))
        assertEquals(first.getString("id"), SubjectOrigins.delivered(f, 8L).single().getString("id"))
        val opened = frame(source("c").put("_opened_by", "tool-1"))
        val read = SubjectOrigins.delivered(opened, 3L).single()
        assertEquals("opened", read.getString("kind"))
        assertNotEquals(first.getString("id"), read.getString("id"))
        assertEquals(read.getString("id"), SubjectOrigins.delivered(opened.copy(id = "retry"), 4L).single().getString("id"))
        assertFalse(read.toString().contains("私域原文"))
        assertFalse(read.has("importance"))
        assertTrue(SubjectOrigins.delivered(frame(source("d").put("_write_receipt", true)), 5L).isEmpty())
    }

    @Test fun adoptedReinterpretationKeepsItsSourcesWithoutCountingAnUnsuccessfulAction() {
        val first = source("a")
        val second = source("b", "another")
        val bindings = JSONObject().put("a", JSONObject().put("snapshot", first))
            .put("b", JSONObject().put("snapshot", second))
        val row = JSONObject().put("owner", "a").put("source_chat", "solo").put("storage_kind", "episode")
            .put("id", "reappraisal").put("version", 4).put("at", 111L)
            .put("content", JSONObject().put("basis", "reinterpretation").put("source_bindings", bindings))
        SubjectOrigins.bind(row, frame(first, second))
        val changed = SubjectOrigins.changes(row)
        assertEquals(2, changed.size)
        assertTrue(changed.all { it.getString("kind") == "reinterpreted" })
        assertTrue(changed.all { it.getJSONObject("target").getInt("version") == 4 })
        assertFalse(changed.toString().contains("原文"))
        val action = JSONObject(row.toString()).put("storage_kind", "action").put("finished_at", 199L)
            .put("status", "completed").put("receipt", JSONObject().put("success", false))
        assertTrue(SubjectOrigins.changes(action).isEmpty())
        action.getJSONObject("receipt").put("success", true)
        assertEquals(2, SubjectOrigins.changes(action).count { it.getString("kind") == "acted" })
        action.put("status", "unknown")
        assertTrue(SubjectOrigins.changes(action).isEmpty())
    }
}
