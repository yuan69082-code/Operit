package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PausedDirectionTest {
    private fun direction(status: String) = JSONObject().put("owner", "self").put("storage_kind", "direction")
        .put("id", "work").put("version", 2).put("at", 5L).put("parent", "private")
        .put("content", JSONObject().put("status", status).put("text", "原来的目的仍保留").put("review_at", 6L))

    private fun materials(row: JSONObject, input: String = ""): List<JSONObject> {
        val history = object : InternalStateHistoryAccess {
            override fun definition(id: String, version: Int): JSONObject? = null
            override fun latestContact(chat: String?, at: Long): Long? = null
            override fun contacts(chat: String?, after: Long, until: Long) = emptySequence<Long>()
            override fun categoryPage(kind: String, offset: Int, limit: Int, parent: String?) =
                if (kind == "direction" && parent == "private" && offset == 0) listOf(row) else emptyList()
            override fun relevantSubjectRows(kind: String, input: String, chat: String, limit: Int) =
                if (kind == "direction" && input.isNotBlank()) listOf(row) else emptyList()
        }
        return LifeUnderstandings.materials(InternalStateDocument(JSONObject(), history), input, "chat")
    }

    private fun delivered(item: JSONObject) = SubjectOrigins.delivered(
        InternalStateFrame("f", "self", "chat", 1L, 10L, emptySet(), emptyMap(), 0L,
            materialSources = mapOf(item.getString("id") to item.toString())), 11L)

    @Test fun pausedPurposeIsVisibleWithoutOfferingAChoiceOrCountingAutomaticRecall() {
        val row = direction("paused")
        val before = row.toString()
        for (input in listOf("", "原来的目的")) {
            val payload = JSONObject().put("frame_id", "f").put("retrieved_materials", JSONArray(materials(row, input)))
                .put("inner_structure", JSONObject()).put("category_events", JSONObject()).put("unions", JSONObject())
                .put("_concern_config", JSONObject().put("old", 1).put("mode", "rotation"))
            AutonomousChoiceMaterials.choose(AutonomousChoiceMaterials.Opportunity(null), "self", payload, 10L,
                emptyList(), emptyList()) { _, _ -> row.getJSONObject("content") }
            val result = SubjectMaterialBudget.select(payload).getJSONArray("retrieved_materials")
            assertEquals(1, result.length())
            val item = result.getJSONObject(0)
            assertTrue(item.getString("text").contains("原来的目的仍保留"))
            assertTrue(item.getString("text").contains("status: paused"))
            assertEquals(2, item.getJSONObject("locator").getInt("version"))
            assertFalse(item.has("choice_kind"))
            assertFalse(item.optBoolean("old_recall"))
            assertTrue(delivered(item).isEmpty())
        }
        assertEquals(before, row.toString())
        val opened = LifeUnderstandings.material(row, detail = true).put("_opened_by", "explicit")
        assertEquals("opened", delivered(opened).single().getString("kind"))
    }

    @Test fun pausedConcernsAndReleasedDirectionsStayOutOfTheOrdinaryDirectory() {
        val paused = direction("paused")
        paused.getJSONObject("content").put("attention", JSONObject())
        assertTrue(materials(paused, "原来的目的").isEmpty())
        for (status in listOf("ended", "abandoned")) {
            val row = direction(status)
            assertTrue(materials(row, "原来的目的").isEmpty())
            assertTrue(LifeUnderstandings.material(row, detail = true).getString("text").contains("status: $status"))
        }
        assertEquals("surfaced", delivered(materials(direction("active")).single()).single().getString("kind"))
    }
}
