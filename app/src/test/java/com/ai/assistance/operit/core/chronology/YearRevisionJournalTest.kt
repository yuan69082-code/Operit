package com.ai.assistance.operit.core.chronology

import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Revision
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Snapshot
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.State
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class YearRevisionJournalTest {
    @get:Rule val folder = TemporaryFolder()
    private val id = "../synthetic/op-1"
    private val plan = Revision(id, "role-A", "space-A", "card-1", "characterSetting",
        Snapshot("1", "测试🌱\r\n三月份自由。"), "测试🌱\r\n2027年三月份自由。", "合成样本，计划表明确为 2027-03")
    private fun journal(role: String = plan.roleId, space: String = plan.spaceId) =
        YearRevisionJournal(folder.root, role, space)

    /** The target survives simulated process death, including its transactional receipts. */
    private inner class Store : YearRevisionJournal.Target {
        var current = plan.before
        var failAfterCommit = false
        val receipts = mutableMapOf<String, String>()

        override suspend fun compareAndSet(revision: Revision, expected: Snapshot, replacement: String, mutationId: String): String? {
            assertEquals(plan, revision)
            val saved = checkNotNull(journal().read(id))
            assertEquals(plan, saved.revision)
            assertEquals(if (expected == plan.before) State.APPLYING else State.RESTORING, saved.state)
            receipts[mutationId]?.let { return it }
            if (current != expected) return null
            current = Snapshot((current.version.toInt() + 1).toString(), replacement)
            receipts[mutationId] = current.version
            if (failAfterCommit) throw IOException("simulated interruption")
            return current.version
        }
    }

    @Test fun cancellationAndOwnerIsolationSurviveRestart() = runBlocking {
        val store = Store()
        val entry = journal().prepare(plan)
        assertEquals(entry, journal().prepare(plan))
        assertEquals(listOf(id), journal().operationIds())
        assertNull(journal(role = "role-B").read(id))
        assertTrue(journal(space = "space-B").operationIds().isEmpty())
        assertTrue(runCatching { journal(role = "role-B").prepare(plan) }.isFailure)
        assertTrue(runCatching { journal().prepare(plan.copy(field = "description")) }.isFailure)
        assertFalse(entry.toString().contains(plan.evidence))
        assertFalse(folder.root.walkTopDown().any { it.name.contains("synthetic") })
        assertEquals(State.CANCELLED, journal().cancel(id).state)
        assertEquals(State.CANCELLED, journal().apply(id, store).state)
        assertTrue(store.receipts.isEmpty())
        assertEquals(plan.before, store.current)
    }

    @Test fun interruptedApplyAndUndoUseDistinctDurableReceipts() = runBlocking {
        val store = Store()
        journal().prepare(plan)
        store.failAfterCommit = true
        assertTrue(runCatching { journal().apply(id, store) }.exceptionOrNull() is IOException)
        assertEquals(State.APPLYING, journal().cancel(id).state)
        assertEquals(Snapshot("2", plan.after), store.current)
        assertEquals("2", journal().apply(id, store).appliedVersion)
        assertEquals(State.APPLIED, journal().apply(id, store).state)
        assertTrue(runCatching { journal().restore(id, store) }.exceptionOrNull() is IOException)
        assertEquals(State.RESTORING, journal().read(id)?.state)
        assertEquals("3", journal().restore(id, store).restoredVersion)
        assertEquals(State.RESTORED, journal().restore(id, store).state)
        assertEquals(State.RESTORED, journal().apply(id, store).state)
        assertEquals(Snapshot("3", plan.before.text), store.current)
        assertEquals(2, store.receipts.size)
    }

    @Test fun stalePreviewIsNotAppliedEvenWithIdenticalText() = runBlocking {
        val store = Store()
        journal().prepare(plan)
        store.current = Snapshot("2", plan.before.text)
        assertEquals(State.CONFLICT, journal().apply(id, store).state)
        assertEquals(State.CONFLICT, journal().restore(id, store).state)
        assertTrue(store.receipts.isEmpty())
    }

    @Test fun exactTextIsCheckedEvenIfVersionWasReused() = runBlocking {
        val store = Store()
        journal().prepare(plan)
        store.current = Snapshot("1", "手工修订")
        assertEquals(State.CONFLICT, journal().apply(id, store).state)
        assertEquals("手工修订", store.current.text)
    }

    @Test fun recoveryCannotOverwriteLaterEdits() = runBlocking {
        val store = Store()
        journal().prepare(plan)
        store.failAfterCommit = true
        assertTrue(runCatching { journal().apply(id, store) }.exceptionOrNull() is IOException)
        store.current = Snapshot("3", "另一端已修改")
        assertEquals("2", journal().apply(id, store).appliedVersion)
        assertEquals(State.RESTORE_CONFLICT, journal().restore(id, store).state)
        assertEquals(State.RESTORE_CONFLICT, journal().restore(id, store).state)
        assertEquals(Snapshot("3", "另一端已修改"), store.current)
        assertEquals(1, store.receipts.size)
    }
}
