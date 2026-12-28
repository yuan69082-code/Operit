package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.core.companion.SurpriseSide.ASSISTANT
import com.ai.assistance.operit.core.companion.SurpriseSide.USER
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LetterReceiptsTest {
    @get:Rule val dir = TemporaryFolder()
    private val role = "synthetic-role"
    private fun disk() = LetterReceipts(dir.root, role)
    private fun JSONObject.copy() = JSONObject(toString())
    private fun JSONObject.item() = getJSONArray("items").getJSONObject(0)
    private fun JSONObject.tombstone() = getJSONArray("deleted_letters").getJSONObject(0)
    private fun create(kind: String = "letter", at: Long = 0): JSONObject = JSONObject().also {
        SurpriseMailbox(it, USER, 10, role).execute("create", JSONObject().put("kind", kind)
            .put("body", "synthetic-body").put("title", "synthetic-title").put("signature", "synthetic-signature")
            .put("media", "11111111-1111-4111-8111-111111111111").put("at", at), "id")
    }
    private fun change(data: JSONObject, side: SurpriseSide, action: String) {
        val box = SurpriseMailbox(data, side, 12, role)
        val query = JSONObject().put("id", "id")
        if (action == "send") query.put("kind", "letter")
        if (action in setOf("collect", "uncollect", "discard", "delete"))
            query.put("expected_version", box.execute("get", query).getString("expected_version"))
        box.execute(action, query)
    }

    @Test fun sameEpochIndependentEventsSurviveReceiptRestartAndRawRestores() {
        val base = create().also { change(it, ASSISTANT, "open") }
        val first = base.copy().also { change(it, ASSISTANT, "collect") }
        val second = base.copy().also { change(it, ASSISTANT, "collect") }
        val release = first.copy().also { change(it, ASSISTANT, "uncollect") }
        val tomb = release.copy().also { change(it, USER, "delete") }
        for ((a, b) in listOf(first to second, second to first)) {
            val root = dir.newFolder()
            fun restart() = LetterReceipts(root, role)
            assertFalse(restart().reconcile(a.copy()))
            val both = b.copy()
            assertTrue(restart().reconcile(both))
            assertFalse(restart().reconcile(both.copy()))
            assertFalse(LetterDisposition.sameHistory(both.item(), a.item()))
            val restored = release.copy()
            assertTrue(restart().reconcile(restored))
            assertTrue(LetterDisposition.isCollected(restored.item()))
            val stale = tomb.copy()
            assertTrue(restart().reconcile(stale))
            assertFalse(stale.has("deleted_letters"))
            val live = base.copy()
            assertTrue(restart().reconcile(live))
            assertEquals("synthetic-body", live.item().getString("body"))
            assertTrue(LetterDisposition.isCollected(live.item()))
            assertThrows(IllegalStateException::class.java) { change(live, USER, "delete") }
            change(live, ASSISTANT, "uncollect")
            restart().reconcile(live)
            assertTrue(restart().reconcile(tomb.copy()))
            val clear = first.copy()
            assertTrue(restart().reconcile(clear))
            assertFalse(LetterDisposition.isCollected(clear.item()))
            change(clear, USER, "delete")
            restart().reconcile(clear)
            repeat(3) {
                for (old in listOf(first, second, release, base, both, tomb)) {
                    val copy = old.copy()
                    restart().reconcile(copy)
                    assertTrue(LetterDisposition.isDeleted(copy.tombstone()))
                    assertTrue(copy.getJSONArray("items").length() == 0)
                    assertFalse(copy.toString().contains("synthetic-body"))
                }
            }
        }
    }

    @Test fun restoreAndRestartDoNotExposeDeletedContentOrOtherRoles() {
        val raw = create()
        val deleted = raw.copy()
        change(deleted, USER, "delete")
        disk().reconcile(deleted) { raw }
        assertFalse(LetterReceipts(dir.root, "other").reconcile(raw))
        val unrelated = raw.copy()
        unrelated.item().put("creator", "ASSISTANT")
        assertFalse(disk().reconcile(unrelated))
        val changed = raw.copy()
        changed.item().put("body", "replacement")
        assertFalse(disk().reconcile(changed))
        assertEquals("replacement", changed.item().getString("body"))
        assertTrue(disk().reconcile(raw))
        assertFalse(disk().reconcile(raw.copy()))
        assertTrue(LetterDisposition.isDeleted(raw.tombstone()))
        assertEquals(0, raw.getJSONArray("items").length())
        val empty = JSONObject()
        assertTrue(disk().reconcile(empty))
        LetterDisposition.validate(empty.tombstone())
        val file = dir.root.walkTopDown().single { it.isFile }
        for (privateText in listOf("synthetic", "11111111", "title", "media", "signature", "body", "parts", "_recover"))
            assertFalse(privateText, (file.name + file.readText() + raw.toString()).contains(privateText))
    }

    @Test fun concurrentCollectionAndLaterReleaseDefeatAStaleDeletionInEitherOrder() {
        val raw = create()
        val deleted = raw.copy().also { change(it, USER, "delete") }
        disk().reconcile(deleted) { raw }
        val kept = raw.copy()
        change(kept, ASSISTANT, "open")
        change(kept, ASSISTANT, "collect")
        disk().reconcile(kept)
        val restored = raw.copy()
        assertTrue(disk().reconcile(restored))
        assertTrue(LetterDisposition.isCollected(restored.item()))
        assertTrue(restored.item().getBoolean("opened_ASSISTANT"))
        assertThrows(IllegalStateException::class.java) { change(restored, USER, "delete") }
        val stale = deleted.copy()
        assertTrue(disk().reconcile(stale))
        assertFalse(stale.has("deleted_letters"))
        assertEquals(0, stale.getJSONArray("items").length())
        change(kept, ASSISTANT, "uncollect")
        disk().reconcile(kept)
        assertTrue(disk().reconcile(deleted.copy()))
        assertTrue(disk().reconcile(restored))
        assertEquals(2, restored.item().getLong("mail_epoch"))
        assertFalse(LetterDisposition.isCollected(restored.item()))
        change(restored, USER, "delete")
        disk().reconcile(restored)
        assertTrue(disk().reconcile(raw))
        assertEquals(2, raw.tombstone().getLong("mail_epoch"))
    }

    @Test fun anOlderCancellationCannotBlockACollectedLetter() {
        val live = create()
        change(live, ASSISTANT, "open")
        change(live, ASSISTANT, "collect")
        disk().reconcile(live)
        val cancelled = create()
        change(cancelled, USER, "cancel")
        cancelled.getJSONArray("withdrawn").put("another-id")
        assertTrue(disk().reconcile(cancelled))
        assertEquals("another-id", cancelled.getJSONArray("withdrawn").getString(0))
        assertEquals(1, cancelled.getJSONArray("withdrawn").length())
        assertEquals(0, cancelled.getJSONArray("items").length())
        val restored = create()
        assertTrue(disk().reconcile(restored))
        assertTrue(LetterDisposition.isCollected(restored.item()))
    }

    @Test fun discardDoesNotOpenOrRearmScheduledMail() {
        val raw = create(at = 100)
        val discarded = raw.copy()
        change(discarded, ASSISTANT, "discard")
        disk().reconcile(discarded)
        assertTrue(disk().reconcile(raw))
        assertFalse(raw.item().has("opened_ASSISTANT"))
        val box = SurpriseMailbox(raw, ASSISTANT, 13, role)
        assertFalse(box.hasFutureDelivery())
        assertTrue(box.notices().isEmpty())
        assertEquals("synthetic-body", raw.item().getString("body"))
        assertFalse(disk().reconcile(raw.copy()))
    }

    @Test fun olderSentCopyWithoutDraftMetadataStillMatchesItsOriginal() {
        val sent = create("draft")
        change(sent, USER, "send")
        val older = sent.copy()
        older.item().remove("draft_source")
        val deleted = sent.copy()
        change(deleted, USER, "delete")
        disk().reconcile(deleted) { sent }
        assertTrue(disk().reconcile(older))
        assertEquals(0, older.getJSONArray("items").length())
        assertTrue(older.tombstone().has("draft_source"))
        assertFalse(older.tombstone().has("_recover"))
    }

    @Test fun oldBackupOfIndependentSendKeepsItsOwnDispositionAndNeverAbsorbsTheDeletion() {
        val source = create("draft")
        val a = source.copy()
        val b = source.copy()
        change(a, USER, "send")
        change(a, USER, "delete")
        SurpriseMailbox(b, USER, 12, role).execute("send",
            JSONObject().put("id", "id").put("kind", "letter").put("body", "independent"))
        change(b, ASSISTANT, "open")
        change(b, ASSISTANT, "collect")
        disk().reconcile(a)
        val old = b.copy()
        assertTrue(disk().reconcile(b))
        assertTrue(LetterDisposition.isDeleted(b.tombstone()))
        assertTrue(LetterDisposition.isCollected(b.item()))
        assertEquals("independent", b.item().getString("body"))
        assertNotEquals("id", b.item().getString("id"))
        assertFalse(disk().reconcile(b.copy()))
        assertTrue(disk().reconcile(old))
        assertEquals(b.item().getString("id"), old.item().getString("id"))
        assertFalse(old.toString().contains("_recover"))
        assertFalse(dir.root.walkTopDown().single { it.isFile }.readText().contains("independent"))
    }

    @Test fun draftRecoveryIsPrivateDeterministicAndNeverPartOfTombstone() {
        val raw = create("draft")
        val deleted = raw.copy()
        change(deleted, USER, "send")
        change(deleted, USER, "delete")
        disk().reconcile(deleted)
        val unchanged = raw.copy()
        assertTrue(disk().reconcile(unchanged))
        assertEquals(0, unchanged.getJSONArray("items").length())
        val changed = raw.copy()
        changed.item().put("body", "offline edit")
        val again = changed.copy()
        for (data in listOf(changed, again)) {
            assertTrue(disk().reconcile(data))
            assertEquals("draft", data.item().getString("kind"))
            assertEquals("offline edit", data.item().getString("body"))
            assertNotEquals("id", data.item().getString("id"))
            assertFalse(data.tombstone().has("_recover"))
            LetterDisposition.validate(data.tombstone())
            assertFalse(disk().reconcile(data))
        }
        assertEquals(changed.item().getString("id"), again.item().getString("id"))
        val collision = raw.copy()
        collision.item().put("body", "offline edit")
        collision.getJSONArray("items").put(changed.item().copy().put("body", "different revision"))
        assertTrue(disk().reconcile(collision))
        val drafts = collision.getJSONArray("items")
        assertEquals(2, drafts.length())
        assertEquals("different revision", drafts.getJSONObject(1).getString("body"))
        assertEquals("offline edit", drafts.getJSONObject(0).getString("body"))
        assertNotEquals(drafts.getJSONObject(0).getString("id"), drafts.getJSONObject(1).getString("id"))
        val old = LetterReceipts(dir.root, "legacy")
        deleted.tombstone().remove("draft_source")
        old.reconcile(deleted)
        assertTrue(old.reconcile(raw))
        assertEquals("draft", raw.item().getString("kind"))
        assertFalse(raw.tombstone().has("_recover"))
    }
}
