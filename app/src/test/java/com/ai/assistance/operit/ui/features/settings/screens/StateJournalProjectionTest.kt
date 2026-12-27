package com.ai.assistance.operit.ui.features.settings.screens

import com.ai.assistance.operit.core.companion.InnerStructure
import com.ai.assistance.operit.core.companion.PrivateStateView
import com.ai.assistance.operit.core.companion.SubjectOrigins
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StateJournalProjectionTest {
    private fun binding() : JSONObject {
        val locator = JSONObject().put("uuid", "blue-umbrella").put("revision", 4)
        val snapshot = JSONObject().put("id", "memory-ref").put("owner", "A").put("status", "retrieved")
            .put("type", "memory_record").put("locator", locator).put("text", "桥边修伞店换了关门时间")
        return JSONObject().put("source", "retrieved_material").put("type", "memory_record")
            .put("hash", InnerStructure.hash(snapshot)).put("locator", locator).put("snapshot", snapshot)
    }

    @Test fun matchingReceiptOpensOnlyTheOriginalVersion() {
        val projected = PrivateStateView.project(binding())
        val snapshot = projected.getJSONObject("snapshot")
        assertTrue(journalMaterialMatches("A", "window", "memory-ref", snapshot))
        val pointer = requireNotNull(SubjectOrigins.origin(snapshot, "A", "window"))
        assertEquals(JournalKey("blue-umbrella", 4), JournalKey.fromOrigin("A", pointer))
        assertNull(JournalKey.fromOrigin("B", pointer))
        assertNull(SubjectOrigins.origin(snapshot, "B", "window"))
    }

    @Test fun sourceEditOrPrivateDreamCannotBecomeVisibleEvenInTechnicalDetails() {
        val moved = binding()
        moved.getJSONObject("snapshot").put("text", "改过的私密原文")
        val dream = binding()
        dream.getJSONObject("locator").put("kind", "dream")
        for (entry in listOf(moved, dream)) {
            val view = PrivateStateView.project(entry)
            assertFalse(view.has("snapshot"))
            assertTrue(view.has("visibility_notice"))
            assertEquals("受限的材料", journalSourceLabel(view))
            assertFalse(view.toString().contains("私密原文"))
            assertFalse(view.toString().contains("桥边"))
        }
    }

    @Test fun pendingEditorKeepsTheOriginalDigestButNoPrivateNote() {
        val item = JSONObject().put("frame_id", "proposed").put("record", JSONObject().put("family", "personality"))
            .put("expected_version", 0).put("bindings", JSONObject().put("e", JSONObject().put("text",
                "普通内容<companion_note>隐藏的私密随记</companion_note>")))
        val page = PrivateStateView.project(JSONObject().put("items", JSONArray().put(item)))
        val visible = journalPageRows(page).single()
        assertEquals(InnerStructure.hash(item), visible.getString("candidate_hash"))
        assertTrue(visible.toString().contains("普通内容"))
        assertFalse(visible.toString().contains("隐藏的私密随记"))
        assertFalse(item.has("candidate_hash"))
    }

    @Test fun routedDailyMemoryKeepsItsOriginalWindowAndStore() {
        val route = JSONObject().put("chat", "first").put("store", "daily")
        val origin = JSONObject().put("owner", "A").put("kind", "memory")
            .put("id", "blue-umbrella").put("version", 4).put("route", route)
        assertEquals(JournalKey("blue-umbrella", 4), JournalKey.fromOrigin("A", origin, "first"))
        assertNull(JournalKey.fromOrigin("A", origin, "second"))
        assertNull(JournalKey.fromOrigin("B", origin, "first"))
        route.put("store", "legacy")
        assertNull(JournalKey.fromOrigin("A", origin, "first"))
    }
}
