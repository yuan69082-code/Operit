package com.ai.assistance.operit.ui.features.settings.screens

import com.ai.assistance.operit.core.companion.EstablishedContent
import com.ai.assistance.operit.core.companion.InnerRows
import com.ai.assistance.operit.core.companion.InnerStructure
import com.ai.assistance.operit.core.companion.InternalStateDocument
import com.ai.assistance.operit.core.companion.InternalStateHistoryAccess
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StateJournalSubmissionTest {
    private val heads = mutableMapOf<Pair<String, String>, JSONObject>()
    private val document = InternalStateDocument(JSONObject(), object : InternalStateHistoryAccess {
        override fun definition(id: String, version: Int): JSONObject? = null
        override fun latestContact(chat: String?, at: Long): Long? = null
        override fun contacts(chat: String?, after: Long, until: Long) = emptySequence<Long>()
        override fun categoryRow(kind: String, id: String) = heads[kind to id]
    })
    private val target = "blue"
    private val initial = InnerStructure.hash("A:form:blue")
    private val digest = "blue-content"
    private fun submit(retry: String? = null) = EstablishedContent.withCommittedRows(document) {
        EstablishedContent.resolve(it, "A", initial, digest, target, retry)
    }
    private fun envelope(id: String = initial, closed: Boolean = false): JSONObject {
        val saved = JSONObject().put("owner", "A").put("id", id).put("expected_version", 0)
            .put("submission_digest", digest).put("record", JSONObject().put("id", target))
        return InnerRows.envelope("inner_pending", id, saved, if (closed) "closed" else "open", "submit")
            .put("closed", closed)
    }
    private fun transition(id: String, operation: String) {
        val history = document.optJSONArray("inner_history") ?: JSONArray().also { document.put("inner_history", it) }
        history.put(JSONObject().put("owner", "A").put("candidate_id", id).put("operation", operation))
    }

    @Test fun aReplayNeverRevivesTheClosedSubmissionAndAnExplicitRetryIsIdempotent() {
        assertNull(submit().receipt)
        heads["inner_pending" to initial] = envelope()
        val active = requireNotNull(submit().receipt)
        assertTrue(active.getBoolean("saved"))
        assertTrue(active.getBoolean("replayed"))
        assertEquals("pending", active.getString("candidate_state"))
        heads["inner_pending" to initial] = envelope(closed = true)
        transition(initial, "discarded")
        val closed = requireNotNull(submit().receipt)
        assertFalse(closed.getBoolean("saved"))
        assertTrue(closed.getBoolean("can_propose_again"))
        assertEquals("withdrawn", closed.getString("candidate_state"))
        val successor = submit(initial)
        assertNotEquals(initial, successor.id)
        assertNull(successor.receipt)
        assertEquals(successor.id, submit(initial).id)
        heads["inner_pending" to successor.id] = envelope(successor.id)
        assertEquals("pending", submit(initial).receipt?.getString("candidate_state"))
        assertEquals(successor.id, submit().id)
        heads["inner_pending" to successor.id] = envelope(successor.id, true)
        transition(successor.id, "discarded")
        assertEquals("withdrawn", submit(initial).receipt?.getString("candidate_state"))
        assertNull(submit(successor.id).receipt)
        assertEquals(2, heads.size)
    }

    @Test fun peerClosureWinsOverLastLocalCommitWithoutErasingReplayJournal() {
        val previous = JSONObject().put("id", "local").put("rows", JSONArray().put(envelope()))
        document.put("category_commit", previous)
        heads["inner_pending" to initial] = envelope(closed = true)
        // Old journal-first lookup sees the stale local submission.
        assertNotNull(InnerStructure.candidate(document, initial))
        EstablishedContent.withCommittedRows(document) {
            assertNull(InnerStructure.candidate(it, initial))
        }
        assertEquals("closed", submit().receipt?.getString("candidate_state"))
        assertSame(previous, document.getJSONObject("category_commit"))
        transition(initial, "discarded")
        assertEquals("withdrawn", submit().receipt?.getString("candidate_state"))
        assertNotEquals(initial, submit(initial).id)
        assertSame(previous, document.getJSONObject("category_commit"))
        val newlyWritten = JSONObject().put("id", "renewed").put("rows", JSONArray())
        EstablishedContent.withCommittedRows(document) { it.put("category_commit", newlyWritten) }
        assertSame(newlyWritten, document.getJSONObject("category_commit"))
    }

    @Test fun adoptedReplacedAndOutOfOrderSyncAreNotNewSubmissions() {
        heads["inner_pending" to initial] = envelope()
        transition(initial, "superseded")
        assertEquals("changed", submit().receipt?.getString("candidate_state"))
        heads["inner_pending" to initial] = envelope(closed = true)
        val replaced = requireNotNull(submit(initial).receipt)
        assertEquals("replaced", replaced.getString("candidate_state"))
        assertFalse(replaced.getBoolean("can_propose_again"))
        document.remove("inner_history")
        val record = JSONObject().put("owner", "A").put("candidate_id", initial).put("id", target)
            .put("version", 1).put("content", JSONObject().put("id", target))
        heads["inner_record" to target] = InnerRows.envelope("inner_record", target, record, "other", "adopt")
        val adopted = requireNotNull(submit(initial).receipt)
        assertEquals("adopted", adopted.getString("candidate_state"))
        assertFalse(adopted.getBoolean("saved"))
        assertFalse(adopted.getBoolean("can_propose_again"))
    }

    @Test fun changedOwnerOrDigestCannotBeUsedToReopenAndNoOpRestoresOldCommit() {
        val old = JSONObject().put("id", "local").put("rows", JSONArray())
        document.put("category_commit", old)
        assertTrue(runCatching { submit(initial) }.isFailure)
        val row = envelope(closed = true)
        heads["inner_pending" to initial] = row
        val value = row.getJSONObject("value")
        value.put("owner", "B")
        assertTrue(runCatching { submit(initial) }.isFailure)
        value.put("owner", "A").put("submission_digest", "other")
        assertTrue(runCatching { submit(initial) }.isFailure)
        assertSame(old, document.getJSONObject("category_commit"))
    }

    @Test fun bulkImportCountsActualNewAndRepeatedReceiptsSeparately() {
        val states = listOf("new", "pending", "withdrawn", "replaced", "adopted", "closed", "changed")
        val counts = states.map { EstablishedContent.receipt(initial, it).getString("candidate_state") }
            .associateWith { 1L }
        val summary = journalImportSummary(states.size.toLong(), counts)
        for (part in listOf("新增 1", "已有候选 1", "已撤下 1", "已替换 1", "曾采用 1", "已结束 1", "待核对 1"))
            assertTrue(summary, part in summary)
    }

    @Test fun anOldDeclarationCannotOfferToReopenAnExpiredWindow() {
        val row = envelope(closed = true)
        row.getJSONObject("value").put("origin", EstablishedContent.ORIGIN)
        heads["inner_pending" to initial] = row
        transition(initial, "discarded")
        EstablishedContent.open(document, "A", 1L)
        val receipt = requireNotNull(submit(initial).receipt)
        assertFalse(receipt.getBoolean("saved"))
        assertFalse(receipt.getBoolean("can_propose_again"))
        assertEquals("withdrawn", receipt.getString("candidate_state"))
        assertEquals(0L, EstablishedContent.status(document, Long.MAX_VALUE).getLong("submitted"))
    }

    @Test fun switchingBackToADeclarationReusesItsLiveAndWithdrawnReceipts() {
        val row = JSONObject().put("id", target).put("description", "先听完整的话")
        val legacy = JSONObject().put("record", row).put("raw", JSONObject.NULL)
            .put("label", "").put("previous", "")
        fun id(input: JSONObject) = InnerStructure.hash("A:form:" + InnerStructure.hash(input))
        val originalId = id(legacy)
        val hidden = journalFormSource("已有确定内容", row, "[周五] 先别安排", "只在另一模式输入的说明")
        assertNull(hidden.original)
        assertNull(hidden.label)
        assertEquals(originalId, id(hidden.identity(row, "")))
        assertNotEquals(originalId, id(hidden.identity(row, "edited-version")))
        val prior = envelope(originalId)
        prior.getJSONObject("value").put("origin", EstablishedContent.ORIGIN).put("record", row)
        heads["inner_pending" to originalId] = prior
        EstablishedContent.open(document, "A", System.currentTimeMillis())
        fun replay(again: String? = null) = EstablishedContent.resolve(document, "A",
            id(hidden.identity(row, "")), digest, target, again)
        assertEquals("pending", replay().receipt?.getString("candidate_state"))
        prior.put("closed", true).put("parent", "closed")
        transition(originalId, "discarded")
        val withdrawn = requireNotNull(replay().receipt)
        assertEquals("withdrawn", withdrawn.getString("candidate_state"))
        assertFalse(withdrawn.getBoolean("saved"))
        assertEquals(InnerStructure.hash("A:renew:$originalId"), replay(originalId).id)
    }

    @Test fun attachedEvidenceAndNewChangesKeepTheirOriginalIdentities() {
        val row = JSONObject().put("id", target).put("description", "蓝伞")
        fun legacy(raw: String, label: String) = InnerStructure.hash(JSONObject().put("record", row)
            .put("raw", raw).put("label", label).put("previous", "revision"))
        fun id(source: CandidateFormSource) = InnerStructure.hash(source.identity(row, "revision"))
        val attached = journalFormSource("附原文与来源", row, "[周五] 先别安排", "合成原信")
        assertEquals(legacy("[周五] 先别安排", "合成原信"), id(attached))
        assertNotEquals(id(attached), id(journalFormSource("附原文与来源", row, "[周五] 先别安排", "另一原信")))
        val change = journalFormSource("提出新的变化", row, "隐藏原文", "隐藏出处")
        assertEquals(legacy(row.toString(), "用户在私域提出的完整内容或修订"), id(change))
        assertEquals(change, journalFormSource("提出新的变化", row, "", ""))
    }
}
