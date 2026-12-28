package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.data.sync.LetterReplicaMerge
import com.ai.assistance.operit.core.chronology.CalendarYears
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LetterYearsTest {
    private fun letter(side: SurpriseSide = SurpriseSide.ASSISTANT) = JSONObject().put("id", "one")
        .put("kind", "letter").put("creator", side.name).put("created_at", 11L).put("title", "11月2号")
        .put("body", "6月23号").put("self", false).put("parts", JSONArray()).put("secret", false)
    private fun data(letter: JSONObject) = JSONObject().put("items", JSONArray().put(letter))
    private fun get(row: JSONObject, side: SurpriseSide) =
        SurpriseMailbox(data(row), side, 100L, "role").execute("get", JSONObject().put("id", "one"))

    @Test fun noPendingPreviewOrMutationOfTimedUnreadSelfOrDiscardedMail() {
        for (row in listOf(letter(), letter().put("secret", true).put("at", 500L),
            letter(SurpriseSide.USER).put("self", true).put("at", 500L),
            letter().put("mail_discarded", true).put("opened_USER", true))) {
            for (field in listOf("title", "body")) assertNull(LetterYears.snapshot("role", row, field, 100L))
        }
    }

    @Test fun deliveredPersonalTextSurvivesMergeUndoAndOpeningWithoutChangingRecipientArchive() {
        val row = letter(SurpriseSide.USER).put("opened_ASSISTANT", true).put("mail_epoch", 1L)
        val old = JSONObject(row.toString())
        val before = checkNotNull(LetterYears.snapshot("role", row, "body", 100L))
        val title = checkNotNull(LetterYears.snapshot("role", row, "title", 100L))
        val doc = data(row)
        val version = LetterYears.apply(doc, "role", "one", "body", 100, before, "2026年6月23号", "op")
        assertNotNull(version)
        assertEquals(version, LetterYears.apply(doc, "role", "one", "body", 100, before, "2026年6月23号", "op"))
        assertNotNull(LetterYears.apply(doc, "role", "one", "title", 100, title, "2026年11月2号", "title"))
        assertEquals("2026年6月23号", get(row, SurpriseSide.USER).getString("body"))
        assertEquals("6月23号", get(row, SurpriseSide.ASSISTANT).getString("body"))
        val current = checkNotNull(LetterYears.snapshot("role", row, "body", 100L))
        assertNotNull(LetterYears.apply(doc, "role", "one", "body", 100, current, before.text, "restore"))
        assertNull(LetterYears.apply(doc, "role", "one", "body", 100, before, "2028年6月23号", "stale"))
        for (merged in listOf(LetterReplicaMerge.merge("one", old, old, row),
            LetterReplicaMerge.merge("one", old, row, old))) {
            assertTrue(LetterDisposition.isCollected(merged.value))
            val user = get(merged.value, SurpriseSide.USER)
            assertEquals("2026年11月2号", user.getString("title"))
            assertEquals("6月23号", user.getString("body"))
            assertFalse(user.getBoolean("can_delete"))
        }
    }

    @Test fun bareQuantitiesSurviveRealComposeAndMarkedDatesClearOnConfirmation() {
        val body = "2024年：3/4的人出席。2024年：3-4次。"
        val result = SurpriseMailbox(JSONObject(), SurpriseSide.USER, 100L, "role").execute("create",
            JSONObject().put("kind","letter").put("title","2024年：3/4").put("body", body), "one")
        assertEquals(body, result.getString("body"))
        val raw = "约在6月23号（年份待核对），原话“11月2号”"
        val plan = CalendarYears.preview(raw, CalendarYears.Context(CalendarYears.Source.PROSE))
        val fixed = plan.render(mapOf(raw.indexOf("6月") to 2026))
        assertEquals("约在2026年6月23号，原话“11月2号”", fixed)
        assertTrue(CalendarYears.addition(raw, fixed))
        assertFalse(CalendarYears.addition(raw, fixed + "多写"))
        assertFalse(CalendarYears.addition(raw, fixed.replace("11月", "2026年11月")))
        assertFalse(CalendarYears.addition(raw, fixed.replace("23号", "24号")))
    }
}
