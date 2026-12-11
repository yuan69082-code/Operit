package com.ai.assistance.operit.data.ledger

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class LedgerCollaborationTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun initial() = LedgerStorage(
        ledger = LedgerDocument(revision = 1, accounts = listOf(LedgerAccount("bank", "银行卡", 10_000))),
        participation = LedgerParticipation("assistant-a")
    )

    @Test fun publishedV1MigratesOnlyOnWriteAndExportsTheSameFinancialFormat() = runBlocking {
        val root = temporary.newFolder()
        val original = LedgerDocument(revision = 3, accounts = listOf(LedgerAccount("bank", "银行卡", 10_000)))
        val text = LedgerCodec.encode(original)
        File(root, "ledger.json").writeText(text)
        val store = LedgerStore(root)
        store.reload()
        assertEquals(original, (store.state.value as LedgerLoadState.Ready).document)
        assertEquals(text, File(root, "ledger.json").readText())
        store.setParticipation(LedgerParticipation("assistant-a"), 3)
        assertEquals(1, JSONObject(File(root, "ledger.json").readText()).getInt("storageVersion"))
        assertFalse(JSONObject(store.exportJson()).has("participation"))
        assertEquals(original.copy(revision = 4), LedgerCodec.decode(store.exportJson()))
    }

    @Test fun successfulRetryAfterOtherChangesReturnsOriginalReceiptWithoutWritingAgain() {
        val mutation = LedgerMutation.SaveEntry(LedgerEntry("lunch", LedgerEntryKind.EXPENSE, 2_000, 1_000, "bank"))
        val saved = initial().applyAssistantMutation("assistant-a", "lunch-op", 1, mutation, 2_000)
        val later = saved.storage.afterUserChange(saved.storage.ledger.copy(revision = 3,
            accounts = listOf(LedgerAccount("bank", "改名的银行卡", 10_000))), 3_000)
        val replay = later.applyAssistantMutation("assistant-a", "lunch-op", 1, mutation, 4_000)
        assertTrue(replay.receipt.replayed)
        assertEquals(2L, replay.receipt.revision)
        assertEquals(later, replay.storage)
        assertEquals(8_000L, LedgerRules.project(replay.storage.ledger).totalBalance)
        assertEquals(1, replay.storage.ledger.entries.size)
    }

    @Test fun reusedOperationIdWithChangedMoneyIsRejected() {
        val mutation = LedgerMutation.SaveEntry(LedgerEntry("lunch", LedgerEntryKind.EXPENSE, 2_000, 1_000, "bank"))
        val saved = initial().applyAssistantMutation("assistant-a", "lunch-op", 1, mutation, 2_000).storage
        try {
            saved.applyAssistantMutation("assistant-a", "lunch-op", 1,
                LedgerMutation.SaveEntry(mutation.record.copy(amountCents = 3_000)), 3_000)
            fail("A successful operation cannot be reused with a different request")
        } catch (_: IllegalArgumentException) { }
        assertEquals(8_000L, LedgerRules.project(saved.ledger).totalBalance)
    }

    @Test fun assistantMutationDoesNotCreateOrExtendItsOwnNotification() {
        val mutation = LedgerMutation.SaveEntry(LedgerEntry("lunch", LedgerEntryKind.EXPENSE, 2_000, 1_000, "bank"))
        val quiet = initial().applyAssistantMutation("assistant-a", "lunch-op", 1, mutation, 2_000).storage
        assertNull(quiet.pending)
        val pending = initial().afterUserChange(initial().ledger.copy(revision = 2), 3_000)
        val changed = pending.applyAssistantMutation("assistant-a", "lunch-op", 2, mutation, 4_000).storage
        assertEquals(pending.pending, changed.pending)
    }

    @Test fun unauthorizedAndStaleAssistantMutationsCannotProduceACommit() {
        val storage = initial()
        val mutation = LedgerMutation.SaveAccount(LedgerAccount("cash", "现金", 1_000))
        try { storage.applyAssistantMutation("assistant-b", "op", 1, mutation, 2_000); fail("Wrong assistant") }
        catch (_: IllegalArgumentException) { }
        try { storage.applyAssistantMutation("assistant-a", "op", 0, mutation, 2_000); fail("Stale revision") }
        catch (_: IllegalStateException) { }
        assertEquals(1, storage.ledger.accounts.size)
        assertTrue(storage.receipts.isEmpty())
    }

    @Test fun expiredReceiptStillCannotReplayTheOldRevision() {
        val mutation = LedgerMutation.SaveAccount(LedgerAccount("bank", "银行卡", 10_000))
        val receipts = (1..LedgerStorageCodec.RECEIPT_LIMIT).map { index ->
            LedgerReceipt("assistant-a", "op-$index", mutation.requestHash(index.toLong() - 1), index.toLong(),
                mutation.action, mutation.entityId, 1_000)
        }
        val storage = initial().copy(ledger = initial().ledger.copy(revision = 1_024), receipts = receipts)
        val next = storage.applyAssistantMutation("assistant-a", "op-new", 1_024, mutation, 2_000).storage
        assertEquals(1_024, next.receipts.size)
        assertFalse(next.receipts.any { it.operationId == "op-1" })
        try { next.applyAssistantMutation("assistant-a", "op-1", 0, mutation, 3_000); fail("Expired original revision must remain stale") }
        catch (_: IllegalStateException) { }
    }

    @Test fun repeatedUserChangesKeepOneBatchAndWaitThirtySecondsAfterTheLastChange() {
        val first = initial().afterUserChange(initial().ledger.copy(revision = 2), 10_000)
        val second = first.afterUserChange(first.ledger.copy(revision = 3), 20_000)
        assertEquals(first.pending?.batchId, second.pending?.batchId)
        assertEquals(2, second.pending?.changeCount)
        assertEquals(2L, second.pending?.fromRevision)
        assertEquals(3L, second.pending?.toRevision)
        assertEquals(50_000L, second.pending?.dueAt)
        assertFalse(requireNotNull(second.pending).notice().body.contains("10_000"))
    }

    @Test fun interruptedPublicationKeepsFrozenBatchAndDoesNotConsumeLaterUserEdits() = runBlocking {
        val root = temporary.newFolder()
        val store = LedgerStore(root)
        store.setParticipation(LedgerParticipation("assistant-a"), 0)
        store.saveAccount(LedgerAccount("bank", "银行卡", 10_000), 1)
        val due = requireNotNull(store.nextNoticeDueAt())
        assertFalse(store.deliverNotice(due - 1) { fail("Not due") })
        var frozen: LedgerNotice? = null
        try { store.deliverNotice(due) { frozen = it; throw IOException("Publisher interrupted") }; fail("Must retain pending work") }
        catch (_: IOException) { }
        store.saveAccount(LedgerAccount("cash", "现金", 2_000), 2)
        val reopened = LedgerStore(root)
        var delivered: LedgerNotice? = null
        assertTrue(reopened.deliverNotice(Long.MAX_VALUE) { delivered = it })
        assertEquals(frozen?.batchId, delivered?.batchId)
        assertEquals(1, delivered?.changeCount)
        assertEquals(2L, delivered?.toRevision)
        val later = requireNotNull(reopened.nextNoticeDueAt())
        var second: LedgerNotice? = null
        assertTrue(reopened.deliverNotice(later) { second = it })
        assertNotEquals(delivered?.batchId, second?.batchId)
        assertEquals(3L, second?.fromRevision)
        assertNull(reopened.nextNoticeDueAt())
    }

    @Test fun revokingAndRebindingCannotRevivePendingOrFrozenBatches() = runBlocking {
        val root = temporary.newFolder()
        val store = LedgerStore(root)
        store.setParticipation(LedgerParticipation("assistant-a"), 0)
        store.saveAccount(LedgerAccount("bank", "银行卡", 10_000), 1)
        try { store.deliverNotice(Long.MAX_VALUE) { throw IOException("Publisher interrupted") } }
        catch (_: IOException) { }
        store.saveAccount(LedgerAccount("cash", "现金", 2_000), 2)
        store.setParticipation(LedgerParticipation(), 3)
        store.setParticipation(LedgerParticipation("assistant-a"), 4)
        val reopened = LedgerStore(root)
        assertNull(reopened.nextNoticeDueAt())
        assertFalse(reopened.deliverNotice(Long.MAX_VALUE) { fail("Revoked batch must not return") })
    }

    @Test fun importingFinancialDataKeepsTheLocalGrantAndSuccessfulReceipts() = runBlocking {
        val root = temporary.newFolder()
        val mutation = LedgerMutation.SaveAccount(LedgerAccount("bank", "银行卡", 20_000))
        val previous = initial().applyAssistantMutation("assistant-a", "op", 1, mutation, 2_000).storage
        File(root, "ledger.json").writeText(LedgerStorageCodec.encode(previous))
        val store = LedgerStore(root)
        store.importJson(LedgerCodec.encode(LedgerDocument(accounts = listOf(LedgerAccount("cash", "现金", 500)))), 2)
        val loaded = LedgerStorageCodec.decode(File(root, "ledger.json").readText())
        assertEquals(previous.participation, loaded.participation)
        assertEquals(previous.receipts, loaded.receipts)
        assertEquals(3L, loaded.ledger.revision)
        assertEquals("cash", loaded.ledger.accounts.single().id)
        assertEquals(1, loaded.pending?.changeCount)
        assertFalse(JSONObject(store.exportJson()).has("receipts"))
    }

    @Test fun importingAnEnvelopeCannotGrantAccessOrReplaceTheFinancialFile() = runBlocking {
        val root = temporary.newFolder()
        val store = LedgerStore(root)
        store.saveAccount(LedgerAccount("bank", "银行卡", 10_000), 0)
        val previous = File(root, "ledger.json").readText()
        try { store.importJson(LedgerStorageCodec.encode(initial()), 1); fail("Only the public financial format is importable") }
        catch (_: IllegalArgumentException) { }
        assertEquals(previous, File(root, "ledger.json").readText())
        assertFalse(File(root, "import_history").exists())
    }

    @Test fun assistantParametersAloneCannotImpersonateAnExecutingRuntime() = runBlocking {
        val root = temporary.newFolder()
        val store = LedgerStore(root)
        store.setParticipation(LedgerParticipation("assistant-a"), 0)
        val previous = File(root, "ledger.json").readText()
        try { store.snapshotForAssistant("assistant-a", "chat-a"); fail("No authenticated runtime") }
        catch (_: IllegalArgumentException) { }
        try {
            store.mutateForAssistant("assistant-a", "chat-a", "op", 1, LedgerMutation.SaveAccount(LedgerAccount("bank", "银行卡", 10_000)))
            fail("Supplied identities are not authorization")
        } catch (_: IllegalArgumentException) { }
        assertEquals(previous, File(root, "ledger.json").readText())
    }
}
