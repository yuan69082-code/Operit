package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.ui.features.settings.screens.PrivateRecordReference
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ActivityOriginRouteTest {
    private val parent = JSONObject().put("id", "q").put("parent", "private").put("owner", "A").put("source_chat", "X")
    private val part = JSONObject().put("id", "q:n").put("activity_id", "q").put("parent", "q").put("owner", "A")
        .put("source_chat", "X").put("at", 111L).put("version", 1).put("storage_kind", "activity_part")
        .put("kind", "note").put("content", JSONObject().put("text", "原句🌱"))

    private fun pointer(window: String, material: JSONObject = ActivityNotes.material(part)): JSONObject {
        val id = material.getString("id")
        val frame = InternalStateFrame("state-frame:1", "A", window, 1, 222L, emptySet(), emptyMap(), 1,
            materialSources = mapOf(id to material.toString()))
        return SubjectOrigins.resolve(frame, JSONArray().put(id)).getJSONObject(0)
    }

    @Test fun sameOwnerCanCiteTheirActualActivityFromEitherWindow() {
        for (kind in listOf("note", "waking", "message")) for (window in listOf("X", "Y")) {
            val material = ActivityNotes.material(part.put("kind", kind))
            assertEquals("X", material.getString("source_chat"))
            val pointer = pointer(window, material)
            assertFalse(pointer.toString().contains("原句"))
            assertNull(PrivateRecordReference.read("B", pointer))
            val link = requireNotNull(PrivateRecordReference.read("A", pointer))
            val route = requireNotNull(link.external)
            assertEquals(window, route.chat)
            assertEquals("X", route.sourceChat)
            val row = requireNotNull(route.activity(part, parent))
            assertEquals("X", row.getString("source_chat"))
            assertEquals("原句🌱", row.getJSONObject("content").getString("text"))
            assertTrue(link.visibleRecord("A", window, row))
            assertFalse(link.visibleRecord("B", window, row))
        }
    }

    @Test fun legacyLinkCannotGuessAnotherSourceAndInvalidSourceIsNotTreatedAsLegacy() {
        val legacy = ActivityNotes.material(part).apply { remove("source_chat") }
        assertNotNull(requireNotNull(LifeOrigin.read("A", pointer("X", legacy))).activity(part, parent))
        assertNull(requireNotNull(LifeOrigin.read("A", pointer("Y", legacy))).activity(part, parent))
        val changed = pointer("Y")
        val route = changed.getJSONObject("route")
        route.put("source_chat", "Z")
        assertNull(requireNotNull(LifeOrigin.read("A", changed)).activity(part, parent))
        for (invalid in listOf("", 7, JSONObject.NULL)) {
            route.put("source_chat", invalid)
            assertNull(LifeOrigin.read("A", changed))
        }
    }

    @Test fun partAndParentMustAgreeWithOriginalWindowOwnerAndRevision() {
        val route = requireNotNull(LifeOrigin.read("A", pointer("Y")))
        for (field in listOf("owner" to "B", "source_chat" to "Y", "withdrawn" to true, "parent" to "other")) {
            assertNull(route.activity(part, JSONObject(parent.toString()).put(field.first, field.second)))
            assertNull(route.activity(JSONObject(part.toString()).put(field.first, field.second), parent))
        }
        assertNull(route.activity(part.put("version", 2), parent))
    }
}
