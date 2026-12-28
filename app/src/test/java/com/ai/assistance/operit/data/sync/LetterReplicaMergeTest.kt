package com.ai.assistance.operit.data.sync

import com.ai.assistance.operit.core.companion.LetterDisposition
import com.ai.assistance.operit.core.companion.SurpriseMailbox
import com.ai.assistance.operit.core.companion.SurpriseSide
import com.ai.assistance.operit.core.companion.SurpriseSide.ASSISTANT
import com.ai.assistance.operit.core.companion.SurpriseSide.USER
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LetterReplicaMergeTest {
    private val id = "0b8714e2-0528-4a14-b27a-92f3f307e4a0"
    private fun letter() = JSONObject().put("id", id).put("kind", "letter").put("creator", "USER")
        .put("self", false).put("created_at", 10L).put("secret", false).put("body", "synthetic-a")
        .put("parts", JSONArray())
    private fun copy(row: JSONObject) = JSONObject(row.toString())
    private fun merge(local: JSONObject, remote: JSONObject, base: JSONObject? = null) =
        LetterReplicaMerge.merge(id, base, local, remote)
    private fun act(source: JSONObject, side: SurpriseSide, action: String): JSONObject {
        val row = copy(source)
        val state = LetterDisposition("role", row)
        val version = state.project(side, 20L, JSONObject()).getString("expected_version")
        state.apply(side, 20L, action, id, version)
        return row
    }

    @Test fun observedReleaseDoesNotCancelAnIndependentRecipientClick() {
        for (sender in listOf(USER, ASSISTANT)) {
            val recipient = if (sender == USER) ASSISTANT else USER
            val before = letter().put("creator", sender.name).put("opened_$recipient", true)
            val old = act(before, recipient, "collect")
            val released = act(old, recipient, "uncollect")
            val independent = act(before, recipient, "collect")
            val gone = act(released, sender, "delete")
            assertEquals(old.getLong("mail_epoch"), independent.getLong("mail_epoch"))
            assertFalse(LetterDisposition.sameHistory(old, independent))
            assertTrue(LetterDisposition.isDeleted(merge(old, gone).value))
            val together = merge(old, independent).value
            assertTrue(LetterDisposition.sameHistory(together, merge(independent, old).value))
            val staleVersion = LetterDisposition("role", old).project(recipient, 20L, JSONObject())
                .getString("expected_version")
            assertThrows(IllegalStateException::class.java) {
                LetterDisposition("role", together).apply(recipient, 20L, "uncollect", id, staleVersion)
            }
            for (peer in listOf(independent, together, merge(released, independent).value)) {
                for (result in listOf(merge(gone, peer, before), merge(peer, gone, before))) {
                    assertFalse(result.preserve)
                    val kept = copy(result.value)
                    assertTrue(LetterDisposition.isCollected(kept))
                    assertEquals("synthetic-a", kept.getString("body"))
                    assertThrows(IllegalStateException::class.java) { act(kept, sender, "delete") }
                    val clear = act(kept, recipient, "uncollect")
                    for (stale in listOf(old, independent, released, before, gone, together)) {
                        val visible = merge(stale, merge(clear, stale).value).value
                        assertFalse(LetterDisposition.isDeleted(visible))
                        assertFalse(LetterDisposition.isCollected(visible))
                    }
                    var final = act(clear, sender, "delete")
                    repeat(3) {
                        for (stale in listOf(before, old, released, independent, gone, together, kept, clear)) {
                            final = merge(stale, merge(final, stale).value).value
                            assertTrue(LetterDisposition.isDeleted(final))
                            assertFalse(final.has("body") || final.has("_recover"))
                        }
                    }
                }
            }
        }
    }

    @Test fun legacyEpochCoversOldReplaysButCannotRetireFreshEventIds() {
        val opened = letter().put("opened_ASSISTANT", true)
        val legacyKeep = copy(opened).put("mail_epoch", 1L)
        val legacyRelease = copy(opened).put("mail_epoch", 2L)
        val legacyDelete = act(legacyRelease, USER, "delete")
        assertFalse(legacyDelete.has(LetterDisposition.COLLECTIONS))
        val fresh = act(opened, ASSISTANT, "collect")
        for (candidate in listOf(merge(fresh, legacyDelete), merge(legacyDelete, fresh))) {
            assertTrue(LetterDisposition.isCollected(candidate.value))
            val released = act(candidate.value, ASSISTANT, "uncollect")
            assertFalse(LetterDisposition.isDeleted(merge(legacyDelete, released).value))
            val removed = act(released, USER, "delete")
            for (prior in listOf(legacyKeep, legacyRelease, legacyDelete, opened, fresh, candidate.value)) {
                assertTrue(LetterDisposition.isDeleted(merge(prior, removed).value))
                assertTrue(LetterDisposition.isDeleted(merge(removed, prior).value))
            }
        }
        assertTrue(LetterDisposition.isDeleted(merge(legacyKeep, legacyDelete).value))
        assertTrue(LetterDisposition.isDeleted(merge(legacyDelete, legacyKeep).value))
        assertThrows(IllegalArgumentException::class.java) {
            merge(legacyDelete, copy(fresh).put("mail_epoch", 2L))
        }
        assertThrows(IllegalArgumentException::class.java) {
            val corrupt = copy(fresh)
            corrupt.getJSONObject(LetterDisposition.COLLECTIONS).getJSONObject("events").put("not-an-event", 1)
            merge(legacyDelete, corrupt)
        }
    }

    @Test fun originalCancelStillLosesToOpenOrContributionButNotToNotification() {
        val old = JSONObject().put("id", id).put("withdrawn", true)
        val delivered = letter().put("notify_receipts", JSONArray().put("ready"))
        val opened = copy(delivered).put("opened_ASSISTANT", true)
        val answered = letter().put("kind", "question")
            .put("parts", JSONArray().put(JSONObject().put("by", "ASSISTANT").put("body", "answer")))
        for (result in listOf(merge(old, delivered), merge(delivered, old))) {
            assertFalse(result.preserve)
            assertEquals(old.toString(), result.value.toString())
        }
        for (live in listOf(opened, answered)) {
            assertEquals(live.toString(), merge(old, live).value.toString())
            assertEquals(live.toString(), merge(live, old).value.toString())
        }
    }

    @Test fun deleteSurvivesOpenedCopyOldDraftOldCancelAndRepeatedReplay() {
        val opened = letter().put("opened_ASSISTANT", true)
        val deleted = act(opened, USER, "delete")
        val draft = letter().put("kind", "draft").put("created_at", 5L).put("body", "draft")
        val cancelled = JSONObject().put("id", id).put("withdrawn", true)
        var saved = copy(deleted)
        repeat(2) {
            for (old in listOf(opened, draft, letter(), cancelled)) {
                val incoming = merge(saved, old, deleted)
                assertFalse(incoming.preserve)
                saved = merge(old, incoming.value).value
                assertTrue(LetterDisposition.isDeleted(saved))
                assertFalse(saved.has("body") || saved.has("media") || saved.has("_recover"))
            }
        }
    }

    @Test fun protectedRecipientWinsBothDirectionsAndReleaseNeedsFreshDeletion() {
        val before = letter().put("opened_ASSISTANT", true)
        val kept = act(before, ASSISTANT, "collect")
        val deleted = act(before, USER, "delete")
        val a = merge(deleted, kept, before).value
        val b = merge(kept, deleted, before).value
        assertTrue(LetterDisposition.isCollected(a))
        assertTrue(LetterDisposition.isCollected(b))
        assertEquals("synthetic-a", b.getString("body"))
        val released = act(b, ASSISTANT, "uncollect")
        val synced = merge(a, merge(deleted, released).value).value
        assertFalse(LetterDisposition.isCollected(synced))
        assertFalse(LetterDisposition.isDeleted(synced))
        val removed = act(synced, USER, "delete")
        for (old in listOf(before, a, b, released, deleted)) {
            assertTrue(LetterDisposition.isDeleted(merge(removed, old).value))
            assertTrue(LetterDisposition.isDeleted(merge(old, removed).value))
        }
    }

    @Test fun sameLetterUnionsOnlyItsOwnReceiptsAndRespectsDiscard() {
        val a = letter().put("notify_receipts", JSONArray().put("sealed").put("ready"))
        val b = act(letter().put("opened_ASSISTANT", true), ASSISTANT, "collect")
            .put("notify_receipts", JSONArray().put("ready").put("later"))
        val oldA = a.toString()
        val oldB = b.toString()
        for (result in listOf(merge(a, b), merge(b, a))) {
            assertFalse(result.preserve)
            assertEquals("""["later","ready","sealed"]""", result.value.getJSONArray("notify_receipts").toString())
            assertTrue(result.value.getBoolean("opened_ASSISTANT"))
            assertTrue(LetterDisposition.isCollected(result.value))
            val discarded = act(result.value, ASSISTANT, "discard")
            val replay = merge(b, merge(discarded, a).value).value
            assertFalse(LetterDisposition("role", replay).visible(ASSISTANT, 50L))
            assertTrue(LetterDisposition("role", replay).visible(USER, 50L))
        }
        assertEquals(oldA, a.toString())
        assertEquals(oldB, b.toString())
    }

    @Test fun changedPayloadNeverInheritsOpenCollectionOrDeliveryReceipts() {
        val original = act(letter().put("opened_ASSISTANT", true), ASSISTANT, "collect")
            .put("notify_receipts", JSONArray().put("ready"))
        for (candidate in listOf(letter().put("body", "synthetic-b"), letter().put("media", "different"),
            letter().put("at", 500L).put("secret", true), letter().put("reply_to", "different"))) {
            val result = merge(original, candidate)
            assertTrue(result.preserve)
            assertFalse(result.value.has("opened_ASSISTANT"))
            assertFalse(result.value.has("mail_epoch"))
            assertFalse(result.value.has("notify_receipts"))
            val reversed = merge(candidate, original)
            assertTrue(reversed.preserve)
            assertTrue(LetterDisposition.isCollected(reversed.value))
            assertEquals("synthetic-a", reversed.value.getString("body"))
            assertFalse(reversed.value.has("media") || reversed.value.has("reply_to") || reversed.value.has("at"))
        }
        assertTrue(runCatching { merge(original, letter().put("id", "unrelated")) }.isFailure)
    }

    @Test fun sentDraftRetriesAndConcurrentDraftEditsStayPrivate() {
        val base = letter().put("kind", "draft").put("body", "draft")
        val sent = letter().put("created_at", 30L)
        val edit = copy(base).put("body", "parallel")
        for (result in listOf(merge(base, sent, base), merge(sent, base, base))) {
            assertFalse(result.preserve)
            assertFalse(result.value.has("_recover"))
            assertEquals("letter", result.value.getString("kind"))
        }
        for (result in listOf(merge(edit, sent, base), merge(sent, edit, base))) {
            assertTrue(result.preserve)
            assertEquals("letter", result.value.getString("kind"))
            assertEquals("parallel", result.value.getJSONObject("_recover").getString("body"))
        }
    }

    @Test fun sentThenDeletedKeepsConcurrentDraftPrivateInEitherDirection() {
        for (side in SurpriseSide.values()) {
            val draft = letter().put("kind", "draft").put("creator", side.name).put("created_at", 3L)
            val changed = copy(draft).put("body", "parallel edit").put("media", "local-id")
            val sent = letter().put("creator", side.name)
            val deleted = act(sent, side, "delete")
            for (ancestor in listOf(draft, null)) {
                val removed = copy(deleted)
                if (ancestor == null) removed.put("draft_source", LetterDisposition.draftFingerprint(draft))
                assertFalse(merge(removed, draft, ancestor).value.has("_recover"))
                for (decision in listOf(merge(removed, changed, ancestor), merge(changed, removed, ancestor))) {
                    assertTrue(decision.preserve)
                    val row = decision.value
                    val recovery = row.remove("_recover") as JSONObject
                    assertEquals("parallel edit", recovery.getString("body"))
                    assertEquals("local-id", recovery.getString("media"))
                    assertEquals(side.name, recovery.getString("creator"))
                    assertEquals("draft", recovery.getString("kind"))
                    assertEquals(LetterDisposition.draftFingerprint(changed), LetterDisposition.draftFingerprint(recovery))
                    LetterDisposition.validate(row)
                    assertTrue(LetterDisposition.isDeleted(row))
                    assertFalse(row.has("body") || row.has("media"))
                }
            }
        }
    }

    @Test fun deleteOnlyRetiresTheMatchingDeliveryOfASharedDraft() {
        for (sender in SurpriseSide.values()) {
            val original = JSONObject()
            SurpriseMailbox(original, sender, 1L, "role").execute("create",
                JSONObject().put("kind", "draft").put("body", "shared"), id)
            val draft = original.getJSONArray("items").getJSONObject(0)
            fun send(at: Long, body: String, capsule: Boolean = false): JSONObject {
                val data = copy(original)
                val fields = JSONObject().put("id", id).put("body", body).put("kind", "letter")
                if (capsule) fields.put("kind", "capsule").put("at", 500L)
                SurpriseMailbox(data, sender, at, "role").execute("send", fields)
                return data.getJSONArray("items").getJSONObject(0)
            }
            val sent = send(10, "A")
            val retired = act(sent, sender, "delete")
            val legacy = copy(sent).also { it.remove("delivery_id"); it.remove("draft_source") }
            for (same in listOf(legacy, sent)) {
                assertTrue(LetterDisposition.isDeleted(merge(retired, same).value))
                assertFalse(merge(same, retired).value.has("_recover"))
            }
            for (distinct in listOf(send(11, "B", true), send(10, "B"), send(12, "B"), send(10, "A"),
                send(10, "old").also { it.remove("delivery_id"); it.remove("draft_source") })) {
                distinct.put("notify_receipts", JSONArray().put("ready"))
                for (decision in listOf(merge(retired, distinct, draft), merge(distinct, retired, draft),
                    merge(retired, distinct), merge(distinct, retired))) {
                    assertTrue(decision.preserve)
                    val primary = decision.value
                    val independent = primary.remove("_recover") as JSONObject
                    LetterDisposition.validate(primary)
                    assertTrue(LetterDisposition.isDeleted(primary))
                    assertFalse(primary.has("body"))
                    val target = mutableMapOf(id to primary)
                    repeat(3) { LetterReplicaMerge.installFork(target, id, independent) }
                    assertEquals(2, target.size)
                    val key = LetterReplicaMerge.forkId(id, independent)
                    val live = target.getValue(key)
                    assertEquals(distinct.getString("body"), live.getString("body"))
                    assertEquals(distinct.getString("kind"), live.getString("kind"))
                    assertEquals("ready", live.getJSONArray("notify_receipts").getString(0))
                    assertFalse(live.has("_recover") || live.has("withdrawn"))
                    if (live.getString("kind") == "letter") {
                        val state = LetterDisposition("role", live)
                        val token = state.project(sender, 20L, JSONObject()).getString("expected_version")
                        state.apply(sender, 20L, "delete", key, token)
                        LetterReplicaMerge.installFork(target, id, independent)
                        assertTrue(LetterDisposition.isDeleted(target.getValue(key)))
                    }
                }
            }
        }
    }

    @Test fun ambiguousLegacyDeletionCannotReSendOrSilentlyDropAnIndependentLetter() {
        val draft = letter().put("kind", "draft").put("created_at", 1L)
        val deleted = act(letter(), USER, "delete").also { it.remove("envelope_hash") }
        val independent = letter().put("body", "ambiguous").put("opened_ASSISTANT", true)
        for (result in listOf(merge(deleted, independent, draft), merge(independent, deleted, draft))) {
            val copy = result.value.remove("_recover") as JSONObject
            assertEquals("draft", copy.getString("kind"))
            assertEquals("ambiguous", copy.getString("body"))
            assertFalse(copy.has("opened_ASSISTANT"))
            val data = JSONObject().put("items", JSONArray().put(copy))
            val query = JSONObject().put("id", id)
            assertEquals("ambiguous", SurpriseMailbox(data, USER, 100L, "role").execute("get", query).getString("body"))
            val recipient = SurpriseMailbox(data, ASSISTANT, 100L, "role")
            assertTrue(recipient.notices().isEmpty())
            assertTrue(runCatching { recipient.execute("get", query) }.isFailure)
            assertTrue(result.preserve)
            LetterDisposition.validate(result.value)
            assertTrue(LetterDisposition.isDeleted(result.value))
        }
        assertFalse(merge(deleted, letter(), letter()).value.has("_recover"))
    }

    @Test fun repeatedCapsuleMergeKeepsLegacyPrefixAndDistinctNewPartIds() {
        val legacy = JSONObject().put("body", "same").put("by", "USER")
        val base = letter().put("kind", "capsule").put("parts", JSONArray().put(legacy))
        fun contribute(part: String) = copy(base).also {
            it.getJSONArray("parts").put(copy(legacy).put("part_id", part))
        }
        val a = contribute("one")
        val b = contribute("two")
        val result = merge(a, b, base).value
        assertEquals(3, result.getJSONArray("parts").length())
        assertEquals(3, merge(result, b, base).value.getJSONArray("parts").length())
    }
}
