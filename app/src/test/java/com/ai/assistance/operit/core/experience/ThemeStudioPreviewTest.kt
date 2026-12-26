package com.ai.assistance.operit.core.experience

import com.ai.assistance.operit.data.preferences.ThemePreferenceValues
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ThemeStudioPreviewTest {
    private val base = ThemePreferenceValues(
        ints = mapOf("bubble_user_bubble_color" to 1, "bubble_ai_bubble_color" to 7),
        strings = mapOf("custom_chat_title" to "old title"),
    )
    private fun userColor(theme: ThemePreferenceValues, color: Int) = theme.withInt("bubble_user_bubble_color", color)
    private fun aiColor(theme: ThemePreferenceValues, color: Int) = theme.withInt("bubble_ai_bubble_color", color)

    private fun apply(state: JSONObject, receipt: JSONObject) {
        receipt.put("parent_receipt", state.opt("studio_receipt"))
        assertTrue(ThemeStudio.applyReceipt(state, receipt))
        assertFalse(ThemeStudio.applyReceipt(state, receipt))
    }

    private fun start(state: JSONObject, current: ThemePreferenceValues, next: ThemePreferenceValues, name: String) =
        apply(state, ThemeStudio.startPreview(state, current, next, name))

    private fun finish(state: JSONObject, current: ThemePreferenceValues, accept: Boolean): ThemePreferenceValues {
        val (next, receipt) = ThemeStudio.finishPreview(state, current, accept)
        apply(state, receipt)
        return next
    }

    @Test fun oldSupersededTrialsCannotIdentifyWhichFieldsToUndo() {
        val proposed = aiColor(userColor(base, 3), 99)
        val preview = JSONObject().put("original", ThemeStudio.encode(base)).put("proposed", ThemeStudio.encode(proposed))
            .put("id", "b").put("baseline_for", "a") // Also occurs on a downgrade to +435 and back.
        val sessions = JSONArray().put(JSONObject().put("id", "a").put("status", "superseded"))
            .put(JSONObject().put("id", "b").put("status", "preview"))
        val state = JSONObject().put("preview", preview).put("sessions", sessions)
        val retry = JSONObject(state.toString())
        assertEquals(proposed, finish(state, proposed, false))
        assertTrue(sessions.getJSONObject(1).has("notice"))
        val next = userColor(proposed, 4)
        start(retry, proposed, next, "fresh")
        assertEquals(proposed, finish(retry, next, false))
    }

    @Test fun replayIgnoresANewerLegacyTrialAndAnUnrelatedBackupGeneration() {
        val state = JSONObject()
        val first = userColor(base, 2)
        start(state, base, first, "first")
        val receipt = ThemeStudio.finishPreview(state, first, false).second
            .put("parent_receipt", state.opt("studio_receipt"))
        val olderBackup = JSONObject(state.toString()).put("studio_receipt", "earlier")
        assertFalse(ThemeStudio.applyReceipt(olderBackup, receipt))
        state.getJSONObject("preview").put("id", "legacy-new-preview")
        assertFalse(ThemeStudio.applyReceipt(state, receipt))
        assertEquals("legacy-new-preview", state.getJSONObject("preview").getString("id"))
    }

    @Test fun cancelAfterRestartRestoresOnlyPreviewEdits() {
        val state = JSONObject()
        val first = userColor(base, 2)
        start(state, base, first, "first")
        val current = aiColor(first, 99).withString("custom_chat_title", null)
        val reopened = JSONObject(state.toString())
        assertEquals(aiColor(base, 99).withString("custom_chat_title", null), finish(reopened, current, false))
        assertFalse(reopened.has("preview"))
        assertEquals("cancelled", reopened.getJSONArray("sessions").getJSONObject(0).getString("status"))
    }

    @Test fun retryPreservesEarlierIndependentAndSameFieldEdits() {
        val first = userColor(base, 2)
        val state = JSONObject().put("preview", JSONObject().put("id", "legacy")
            .put("original", ThemeStudio.encode(base)).put("proposed", ThemeStudio.encode(first)))
            .put("sessions", JSONArray().put(JSONObject().put("id", "legacy").put("status", "preview")))
        val manual = aiColor(userColor(first, 88), 99)
        val next = userColor(manual, 3)
        start(state, manual, next, "retry")
        val reopened = JSONObject(state.toString())
        assertEquals(manual, finish(reopened, next, false))
        assertEquals("superseded", reopened.getJSONArray("sessions").getJSONObject(0).getString("status"))
    }

    @Test fun keepSavesTheRenderedAppearanceAndARebasedHistory() {
        val state = JSONObject()
        val first = userColor(base, 2).withBoolean("studio_bubble_tail", true)
        start(state, base, first, "first")
        val second = first.withFloat("studio_bubble_corner", 13f)
        start(state, first, second, "second")
        val latest = aiColor(userColor(second, 42), 99)
        assertEquals(latest, finish(state, latest, true))
        assertEquals(aiColor(userColor(base, 42), 99), ThemeStudio.decode(state.getJSONArray("history").getJSONObject(0).getJSONObject("values")))
        assertEquals("applied", state.getJSONArray("sessions").getJSONObject(1).getString("status"))
        assertFalse(state.has("preview"))
    }

    @Test fun editorOpenedDuringPreviewSavesOnlyItsOwnEditsAfterCancel() {
        val state = JSONObject()
        val first = userColor(base, 2)
        start(state, base, first, "first")
        val draft = aiColor(first, 99)
        val cancelled = finish(state, first, false)
        assertEquals(aiColor(base, 99), cancelled.withChangesFrom(first, draft))
        val manualBeforeCancel = first.withChangesFrom(first, draft)
        start(state, base, first, "again")
        assertEquals(aiColor(base, 99), finish(state, manualBeforeCancel, false))
    }
}
