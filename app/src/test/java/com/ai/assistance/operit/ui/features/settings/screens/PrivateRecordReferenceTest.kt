package com.ai.assistance.operit.ui.features.settings.screens

import com.ai.assistance.operit.core.companion.PrivateStateView
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivateRecordReferenceTest {
    private fun pointer(kind: String = "thought", owner: String = "A", version: Any = 2) =
        JSONObject().put("kind", kind).put("owner", owner).put("id", "same").put("version", version)

    private fun saved(version: Any, owner: String = "A", chat: String = "a") =
        JSONObject().put("storage_kind", "thought").put("owner", owner).put("id", "same")
            .put("version", version).put("local_chat", chat).put("text", "fake version $version")

    private fun page(vararg rows: JSONObject) = JSONObject().put("items", JSONArray(rows.toList()))

    @Test fun matchedHistoryDoesNotSubstituteCurrentOrAnotherScope() {
        val link = checkNotNull(PrivateRecordReference.read("A", pointer()))
        val archive = page(saved(4), saved(3), saved(2, owner = "B"), saved(2, chat = "b"), saved(2))
        assertEquals("fake version 2", link.originalIn("A", "a", archive)?.optString("text"))
        assertNull(link.originalIn("A", "a", page(saved(3), saved(1))))
    }

    @Test fun readRejectsAnUnlinkedOrUnsupportedItem() {
        listOf("dream", "dream_process", "dream_step", "dream_understanding", "memory", "message", "activity_part", "action")
            .forEach { assertNull(it, PrivateRecordReference.read("A", pointer(kind = it))) }
        assertNull(PrivateRecordReference.read("B", pointer()))
        assertNull(PrivateRecordReference.read("A", pointer(version = "2")))
        assertNull(PrivateRecordReference.read("A", pointer(version = 2.5)))
        assertNull(PrivateRecordReference.read("A", pointer(version = 0)))
        assertNull(PrivateRecordReference.read("A", pointer().put("id", JSONObject.NULL)))
    }

    @Test fun withdrawnHiddenAndGroupRecordsStayUnavailable() {
        val link = checkNotNull(PrivateRecordReference.read("A", pointer()))
        val hidden = PrivateStateView.project(saved(2).put("locator", JSONObject().put("kind", "dream")))
        assertFalse(hidden.has("text"))
        val archive = page(saved(2).put("withdrawn", true), hidden, saved(2).put("parent", "group:a"))
        assertNull(link.originalIn("A", "a", archive))
    }

    @Test fun selectorUsesPersistedIdentityAndExplicitVersion() {
        val link = checkNotNull(PrivateRecordReference.read("A", pointer()))
        assertTrue(link.visibleRecord("A", "a", saved(4).put("local_chat", "")))
        assertFalse(link.visibleRecord("A", "a", saved(2).put("id", "same-prefix")))
        assertFalse(link.visibleRecord("A", "a", saved(2).put("storage_kind", "decision")))
        assertNull(link.originalIn("A", "a", page(saved("2"), saved(2.5))))
    }
}
