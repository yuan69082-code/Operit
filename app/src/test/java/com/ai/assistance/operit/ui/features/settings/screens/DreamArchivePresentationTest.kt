package com.ai.assistance.operit.ui.features.settings.screens

import com.ai.assistance.operit.core.companion.PrivateStateView
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DreamArchivePresentationTest {
    @Test fun initialClaimIsNotAResumeAndUnknownStatusStaysEmpty() {
        assertEquals("等待执行", dreamArchiveStatus("dream_process", "resume_claimed"))
        assertEquals("续梦已安排", dreamArchiveStatus("dream_process", "resume_authorized"))
        assertEquals("已留存", dreamArchiveStatus("dream", "saved"))
        assertNull(dreamArchiveStatus("dream_process", "old_unrecognized_status"))
        assertNull(dreamArchiveStatus("dream", "completed"))
        assertEquals("惊醒", dreamArchiveStatus("dream_process", "ended", "startled_awake"))
        assertEquals("梦境进行中", dreamArchiveStatus("dream_process", "running", "startled_awake"))
        assertEquals("已中断", dreamArchiveStatus("dream_process", "interrupted", "process_recreated"))
    }

    @Test fun excerptOnlyUsesSavedSceneText() {
        fun segment(actor: String, text: String) = JSONObject().put("actor", actor).put("text", text)
        val subjectOnly = JSONArray().put(segment("subject", "主体说的话"))
        assertNull(dreamWindowExcerpt("dream_process", subjectOnly))
        val scene = subjectOnly.put(segment("environment", "\n  路灯映在石板上。\n下一段"))
        assertEquals("路灯映在石板上。", dreamWindowExcerpt("dream_process", scene))
        assertNull(dreamWindowExcerpt("dream", scene))
        val static = JSONArray().put(segment("dream", "👩".repeat(77)))
        assertEquals("👩".repeat(76) + "…", dreamWindowExcerpt("dream", static))
    }

    @Test fun wakingNoteRequiresTheExactVisibleDreamOrigin() {
        val note = visibleNote().put("origins", JSONArray().put(origin("other", "dream", "any"))
            .put(origin("assistant", "dream_process", "one")))
        assertEquals(DreamWakingExcerpt("醒来时留下的随记。", listOf(3L)),
            archivedDreamWakingExcerpt(note, "assistant", "dream_process", "one"))
        assertNull(archivedDreamWakingExcerpt(note, "assistant", "dream", "one"))
        assertNull(archivedDreamWakingExcerpt(note, "assistant", "dream_process", "two"))
        assertNull(archivedDreamWakingExcerpt(note, "other", "dream", "any"))
        assertNull(archivedDreamWakingExcerpt(visibleNote().put("origins", JSONArray().put(
            origin("assistant", "dream_process", "one").put("version", 0))), "assistant", "dream_process", "one"))
        assertNull(archivedDreamWakingExcerpt(visibleNote().apply { remove("origins") }, "assistant", "dream_process", "one"))
    }

    @Test fun wakingNoteNeverShowsWithheldWithdrawnOrUnprovenText() {
        assertNull(archivedDreamWakingExcerpt(visibleNote().put("withdrawn", true), "assistant", "dream_process", "one"))
        assertNull(archivedDreamWakingExcerpt(visibleNote().put("private_original_omitted", true), "assistant", "dream_process", "one"))
        assertNull(archivedDreamWakingExcerpt(visibleNote().put("visibility", "private"), "assistant", "dream_process", "one"))
        assertNull(archivedDreamWakingExcerpt(visibleNote().apply {
            getJSONObject("content").put("origin", "legacy_unattributed")
        }, "assistant", "dream_process", "one"))
    }

    @Test fun sourceProjectionKeepsLegacyPrivateTagsOutOfTheWakingTab() {
        val note = visibleNote().apply {
            getJSONObject("content").put("text", "可见随记。<companion_note>旧私密内容</companion_note>")
        }
        val page = PrivateStateView.project(JSONObject().put("items", JSONArray().put(note)))
        val projected = page.getJSONArray("items").getJSONObject(0)
        assertEquals(DreamWakingExcerpt("可见随记。〔原私密随记未公开〕", listOf(3L)),
            archivedDreamWakingExcerpt(projected, "assistant", "dream_process", "one"))
    }

    private fun origin(owner: String, kind: String, id: String) =
        JSONObject().put("owner", owner).put("kind", kind).put("id", id).put("version", 3)

    private fun visibleNote() = JSONObject().put("storage_kind", "waking_note").put("kind", "waking")
        .put("owner", "assistant").put("visibility", "user_visible_private_domain")
        .put("content", JSONObject().put("origin", "explicit_model_display_note").put("text", "醒来时留下的随记。"))
        .put("origins", JSONArray().put(origin("assistant", "dream_process", "one")))
}
