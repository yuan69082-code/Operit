package com.ai.assistance.operit.data.ledger

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class LedgerStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun failedDeletionLeavesFileAndPublishedTotalsUnchanged() = runBlocking {
        val root = temporary.newFolder()
        val store = LedgerStore(root)
        store.saveAccount(LedgerAccount("bank", "银行卡"), 0)
        store.saveEntry(LedgerEntry("income", LedgerEntryKind.INCOME, 10_000, 1_000, "bank"), 1)
        store.saveEntry(LedgerEntry("expense", LedgerEntryKind.EXPENSE, 8_000, 2_000, "bank"), 2)
        val previous = store.exportJson()
        try { store.deleteEntry("income", 3); fail("Must reject negative resulting balance") }
        catch (_: IllegalArgumentException) { }
        assertEquals(previous, store.exportJson())
        assertEquals(2_000L, (store.state.value as LedgerLoadState.Ready).projection.totalBalance)
        assertEquals(3L, (store.state.value as LedgerLoadState.Ready).document.revision)
    }

    @Test fun staleDialogCannotOverwriteARecentChange() = runBlocking {
        val root = temporary.newFolder()
        val store = LedgerStore(root)
        store.saveAccount(LedgerAccount("bank", "银行卡", 1_000), 0)
        val previous = store.exportJson()
        try { store.saveAccount(LedgerAccount("cash", "现金", 2_000), 0); fail("Must reject stale revision") }
        catch (_: IllegalStateException) { }
        assertEquals(previous, store.exportJson())
        assertEquals(1, (store.state.value as LedgerLoadState.Ready).document.accounts.size)
    }

    @Test fun corruptedDocumentIsNeverReplacedWithAnEmptyLedger() = runBlocking {
        val root = temporary.newFolder()
        val file = File(root, "ledger.json")
        val original = "{ damaged ledger".toByteArray()
        file.writeBytes(original)
        val store = LedgerStore(root)
        store.reload()
        assertTrue(store.state.value is LedgerLoadState.Failed)
        try { store.saveAccount(LedgerAccount("bank", "银行卡", 1_000), 0); fail("Must preserve damaged input") }
        catch (_: IOException) { }
        assertArrayEquals(original, file.readBytes())
    }

    @Test fun referencedEntitiesCannotBeDeleted() = runBlocking {
        val store = LedgerStore(temporary.newFolder())
        store.saveAccount(LedgerAccount("bank", "银行卡", 10_000), 0)
        store.saveWish(LedgerWish("wish", "旅行", 20_000), 1)
        store.saveEntry(LedgerEntry("reserve", LedgerEntryKind.RESERVE, 5_000, 1_000, "bank", wishId = "wish"), 2)
        val previous = store.exportJson()
        try { store.deleteWish("wish", 3); fail("Must keep referenced wish") }
        catch (_: IllegalArgumentException) { }
        try { store.deleteAccount("bank", 3); fail("Must keep referenced account") }
        catch (_: IllegalArgumentException) { }
        assertEquals(previous, store.exportJson())
    }

    @Test fun replacementImportArchivesTheOriginalAndUsesALocalRevision() = runBlocking {
        val root = temporary.newFolder()
        val store = LedgerStore(root)
        store.saveAccount(LedgerAccount("bank", "原账户", 10_000), 0)
        val previous = store.exportJson()
        val imported = LedgerDocument(revision = 800, accounts = listOf(LedgerAccount("cash", "导入账户", 8_000)))
        store.importJson(LedgerCodec.encode(imported), 1)
        val loaded = (store.state.value as LedgerLoadState.Ready).document
        assertEquals(2L, loaded.revision)
        assertEquals(imported.accounts, loaded.accounts)
        val archives = requireNotNull(File(root, "import_history").listFiles())
        assertEquals(1, archives.size)
        assertEquals(LedgerCodec.decode(previous), LedgerCodec.decode(archives.single().readText()))
        val reopened = LedgerStore(root)
        reopened.reload()
        assertEquals(loaded, (reopened.state.value as LedgerLoadState.Ready).document)
    }

    @Test fun invalidImportCannotModifyCurrentLedgerOrArchiveHistory() = runBlocking {
        val root = temporary.newFolder()
        val store = LedgerStore(root)
        store.saveAccount(LedgerAccount("bank", "银行卡", 10_000), 0)
        val previous = store.exportJson()
        val invalid = LedgerDocument(accounts = listOf(LedgerAccount("bank", "银行卡", 0)), entries = listOf(
            LedgerEntry("expense", LedgerEntryKind.EXPENSE, 1, 1_000, "bank")
        ))
        try { store.importJson(LedgerCodec.encode(invalid), 1); fail("Must reject invalid imported totals") }
        catch (_: IllegalArgumentException) { }
        assertEquals(previous, store.exportJson())
        assertFalse(File(root, "import_history").exists())
    }

    @Test fun futureEntryAndImportAreRejectedWithoutChangingTheLedger() = runBlocking {
        val root = temporary.newFolder()
        val store = LedgerStore(root)
        store.saveAccount(LedgerAccount("bank", "银行卡", 10_000), 0)
        val previous = store.exportJson()
        val future = LedgerEntry("future", LedgerEntryKind.INCOME, 20_000, System.currentTimeMillis() + 86_400_000, "bank")
        try { store.saveEntry(future, 1); fail("Must reject unreceived future income") }
        catch (_: IllegalArgumentException) { }
        val imported = LedgerCodec.decode(previous).copy(entries = listOf(future))
        try { store.importJson(LedgerCodec.encode(imported), 1); fail("Must reject future import") }
        catch (_: IllegalArgumentException) { }
        assertEquals(previous, store.exportJson())
        assertFalse(File(root, "import_history").exists())
    }
}
