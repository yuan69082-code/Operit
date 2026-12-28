package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.core.companion.SurpriseSide.ASSISTANT
import com.ai.assistance.operit.core.companion.SurpriseSide.USER
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LetterDispositionTest {
    private val role = "default_character"
    private val id = "a0000000-0000-4000-8000-000000000001"
    private fun letter(sender: SurpriseSide = USER, opened: Boolean = true): JSONObject {
        val row = JSONObject().put("kind", "letter").put("id", id).put("self", false)
            .put("creator", sender.name).put("created_at", 10L).put("secret", false)
            .put("title", "synthetic-title").put("body", "synthetic-body").put("parts", JSONArray())
            .put("media", "a0000000-0000-4000-8000-000000000002")
        if (opened) row.put(if (sender == USER) "opened_ASSISTANT" else "opened_USER", true)
        return row
    }
    private fun copy(row: JSONObject) = JSONObject(row.toString())
    private fun view(row: JSONObject, side: SurpriseSide, now: Long = 20L) =
        LetterDisposition(role, row).project(side, now, JSONObject().put("can_cancel", true))
    private fun version(row: JSONObject, side: SurpriseSide) = view(row, side).getString("expected_version")
    private fun change(row: JSONObject, side: SurpriseSide, action: String, token: String = version(row, side)) =
        LetterDisposition(role, row).apply(side, 20L, action, id, token)
    private fun merge(a: JSONObject, b: JSONObject) = requireNotNull(LetterDisposition.merge(a, b))
    private fun noContent(row: JSONObject) {
        for (key in listOf("title", "body", "signature", "media", "parts", "reply_to", "at")) {
            assertFalse(key, row.has(key))
        }
    }

    @Test fun bothDirectionsRespectCallerArchiveAndFreshConfirmation() {
        for (sender in listOf(USER, ASSISTANT)) {
            val recipient = if (sender == USER) ASSISTANT else USER
            val row = letter(sender)
            val initial = version(row, sender)
            assertTrue(runCatching { change(row, sender, "collect") }.isFailure)
            assertTrue(runCatching { change(row, sender, "discard") }.isFailure)
            assertTrue(runCatching { change(row, recipient, "delete") }.isFailure)
            noContent(change(row, recipient, "collect"))
            val sent = view(row, sender)
            assertFalse(sent.getBoolean("can_cancel"))
            assertFalse(sent.getBoolean("can_delete"))
            assertTrue(runCatching { change(row, sender, "delete") }.isFailure)
            assertTrue(runCatching { change(row, sender, "uncollect") }.isFailure)
            change(row, recipient, "uncollect")
            assertTrue(runCatching { change(row, sender, "delete", initial) }.isFailure)
            noContent(change(row, sender, "delete"))
            noContent(row)
            assertTrue(LetterDisposition.isDeleted(row))
            assertFalse(LetterDisposition(role, row).visible(recipient, 20L))
            assertFalse(LetterDisposition(role, row).visible(sender, 20L))
        }
    }

    @Test fun sameVersionIsBoundToRoleIdSideAndPayload() {
        val row = letter()
        val token = version(row, USER)
        val before = row.toString()
        assertTrue(runCatching { LetterDisposition("other", row).apply(USER, 20L, "delete", id, token) }.isFailure)
        assertTrue(runCatching { LetterDisposition(role, row).apply(USER, 20L, "delete", "other", token) }.isFailure)
        assertTrue(runCatching { change(row, ASSISTANT, "discard", token) }.isFailure)
        assertTrue(runCatching { LetterDisposition("group:x", row) }.isFailure)
        assertTrue(runCatching { LetterDisposition(role, copy(row).put("kind", "capsule")) }.isFailure)
        assertEquals(before, row.toString())
        row.put("body", "edited")
        assertTrue(runCatching { change(row, USER, "delete", token) }.isFailure)
        assertEquals("edited", row.getString("body"))
    }

    @Test fun discardedEnvelopeDoesNotOpenOrDeleteTheSendersCopy() {
        val row = letter(ASSISTANT, opened = false).put("at", 100L)
        val before = copy(row)
        noContent(view(row, USER))
        assertFalse(view(row, USER).getBoolean("can_collect"))
        val receipt = change(row, USER, "discard")
        noContent(receipt)
        assertTrue(receipt.getBoolean("discarded"))
        for (saved in listOf(copy(row), merge(row, before), merge(before, row))) {
            assertFalse(saved.optBoolean("opened_USER"))
            assertFalse(LetterDisposition(role, saved).visible(USER, 200L))
            assertTrue(LetterDisposition(role, saved).visible(ASSISTANT, 200L))
            assertEquals("synthetic-body", saved.getString("body"))
        }
    }

    @Test fun secretIsNotDiscoverableEvenIfIdIsKnown() {
        val row = letter(opened = false).put("secret", true).put("at", 100L)
        val box = LetterDisposition(role, row)
        assertFalse(box.visible(ASSISTANT, 99L))
        assertTrue(runCatching { view(row, ASSISTANT, 99L) }.isFailure)
        assertTrue(runCatching { box.apply(ASSISTANT, 99L, "discard", id, "fake") }.isFailure)
        noContent(view(row, ASSISTANT, 100L))
        noContent(change(row, USER, "delete"))
        assertFalse(LetterDisposition(role, row).visible(ASSISTANT, 100L))
    }

    @Test fun concurrentCollectionWinsAndUncollectCannotReactivateOldRemoval() {
        val before = letter()
        val deleted = copy(before)
        val kept = copy(before)
        change(deleted, USER, "delete")
        change(kept, ASSISTANT, "collect")
        for (saved in listOf(merge(deleted, kept), merge(kept, deleted))) {
            assertTrue(LetterDisposition.isCollected(saved))
            assertEquals("synthetic-body", saved.getString("body"))
            change(saved, ASSISTANT, "uncollect")
            val released = merge(merge(deleted, saved), kept)
            assertFalse(LetterDisposition.isCollected(released))
            assertTrue(LetterDisposition(role, released).visible(ASSISTANT, 30L))
            change(released, USER, "delete")
            for (stale in listOf(before, kept, saved, deleted)) {
                val result = merge(stale, merge(released, stale))
                assertTrue(LetterDisposition.isDeleted(result))
                noContent(result)
            }
        }
    }

    @Test fun discardAndDeleteCannotBeUndoneByAnOldOpenedOrKeptCopy() {
        val before = letter(ASSISTANT)
        val discarded = copy(before)
        change(discarded, USER, "collect")
        val kept = copy(discarded)
        change(discarded, USER, "discard")
        val merged = merge(discarded, kept)
        assertFalse(LetterDisposition(role, merged).visible(USER, 40L))
        assertTrue(view(merged, ASSISTANT).getBoolean("can_delete"))
        change(merged, ASSISTANT, "delete")
        val oldCancellation = JSONObject().put("id", id).put("withdrawn", true)
        assertNull(LetterDisposition.merge(before, oldCancellation))
        val final = merge(merge(merge(merged, kept), before), oldCancellation)
        assertTrue(LetterDisposition.isDeleted(final))
        assertTrue(runCatching { merge(final, copy(before).put("creator", USER.name)) }.isFailure)
        assertTrue(runCatching { merge(final, copy(before).put("id", "other")) }.isFailure)
    }

    @Test fun simultaneousRecipientDecisionsDoNotRestoreDiscardedMail() {
        val kept = letter()
        val discarded = copy(kept)
        change(kept, ASSISTANT, "collect")
        change(discarded, ASSISTANT, "discard")
        for (saved in listOf(merge(kept, discarded), merge(discarded, kept))) {
            assertFalse(LetterDisposition(role, saved).visible(ASSISTANT, 100L))
            assertFalse(LetterDisposition.isCollected(saved))
            change(saved, USER, "delete")
            noContent(saved)
            assertTrue(LetterDisposition.isDeleted(merge(saved, kept)))
        }
    }

    @Test fun selfLetterIsNeverTheOtherSidesToKeepOrRemove() {
        val row = letter(opened = false).put("self", true).put("at", 100L)
        assertFalse(LetterDisposition(role, row).visible(ASSISTANT, 100L))
        assertFalse(view(row, USER).getBoolean("can_collect"))
        assertFalse(view(row, USER).getBoolean("can_discard"))
        noContent(change(row, USER, "delete"))
        assertTrue(LetterDisposition.isDeleted(row))
    }

    @Test fun restartKeepsDeletionSeparateFromLegacyCancelWithoutPayload() {
        val row = letter()
        val data = JSONObject().put("items", JSONArray().put(row)).put("withdrawn", JSONArray().put("old"))
        change(row, USER, "delete")
        LetterDisposition.retire(data, 0)
        val restored = copy(data)
        assertEquals("old", restored.getJSONArray("withdrawn").getString(0))
        assertEquals(0, restored.getJSONArray("items").length())
        val marker = restored.getJSONArray("deleted_letters").getJSONObject(0)
        noContent(marker)
        assertTrue(LetterDisposition.isDeleted(merge(marker, letter())))
    }
}
