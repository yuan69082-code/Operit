package com.ai.assistance.operit.data.sync

import com.ai.assistance.operit.core.companion.StudyRemoval
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StudyContinuityTest {
    private fun book(version: String, vararg history: String) = JSONObject()
        .put("id", "book").put("section", "writing").put("title", "三月份").put("author", "user")
        .put("chapters", JSONArray().put(JSONObject().put("id", "chapter").put("version", version)
            .put("history", JSONArray(history.toList())).put("author", "user").put("published", false)))
        .put("notes", JSONArray().put(JSONObject().put("id", "note").put("text", "11月2号")
            .put("author", "user").put("operation", "op")))
        .put("events", JSONArray())

    private fun merge(a: JSONObject, b: JSONObject): JSONObject {
        val result = StudyContinuity.preserve(CompanionMerge.merge("book:book", a, a, b), a, b)
        return StudyRemoval.mergeBook("role", requireNotNull(result.value), a, b)
    }

    @Test fun rawOldPeerDoesNotReplaceCalendarEditsOrSubsequentDraft() {
        val old = book("v1")
        val revised = book("v2", "v1").put("year_title", "t").put("title", "2027年3月份")
            .put("year_receipts", JSONObject().put("a", "t").put("b", "n"))
        revised.getJSONArray("notes").getJSONObject(0).put("year_text", "n").put("text", "2026年11月2号")
        val draft = JSONObject(revised.toString()).put("chapters", book("v3", "v1", "v2").getJSONArray("chapters"))
        for (before in listOf(old, revised)) for (row in listOf(merge(before,draft), merge(draft,before))) {
            val chapter = row.getJSONArray("chapters").getJSONObject(0)
            assertEquals("v3", chapter.getString("version"))
            assertEquals("[\"v1\",\"v2\"]", chapter.getJSONArray("history").toString())
            assertEquals("2027年3月份", row.getString("title"))
            assertEquals("2026年11月2号", row.getJSONArray("notes").getJSONObject(0).getString("text"))
        }
        // The undo tokens deliberately sort before their predecessors.
        val undo = JSONObject(revised.toString()).put("year_title", "a").put("title", "三月份")
        undo.getJSONArray("notes").getJSONObject(0).put("year_text", "b").put("text", "11月2号")
        undo.getJSONObject("year_receipts").put("c", "a").put("d", "b")
        for (row in listOf(merge(revised, undo), merge(undo, revised))) {
            assertEquals("三月份", row.getString("title"))
            assertEquals("11月2号", row.getJSONArray("notes").getJSONObject(0).getString("text"))
            assertEquals(4, row.getJSONObject("year_receipts").length())
        }
    }

    @Test fun independentDraftAndExactDeletionSurviveBothDirections() {
        val a = book("branch-a", "ancestor")
        val b = book("branch-b", "ancestor")
        for (row in listOf(merge(a,b),merge(b,a))) {
            val tip = row.getJSONArray("chapters").getJSONObject(0)
            assertEquals("branch-b", tip.getString("version"))
            assertTrue(tip.getJSONArray("history").toString().contains("branch-a"))
        }
        val removed = StudyRemoval.removeBook("role", "user", a, StudyRemoval.revision(a), "book", "book")
        for (row in listOf(merge(removed,b),merge(b,removed))) {
            val tip = row.getJSONArray("chapters").getJSONObject(0)
            assertEquals("branch-b", tip.getString("version"))
            assertEquals(0, tip.getJSONArray("history").length())
            assertEquals(0, row.getJSONArray("notes").length())
        }
    }
}
