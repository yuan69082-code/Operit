package com.ai.assistance.operit.core.chronology

import com.ai.assistance.operit.core.chronology.ProfileYearFile.Phase
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Revision
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.State
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class ProfileYearFileTest {
    @get:Rule val folder = TemporaryFolder()
    private val files get() = File(folder.root, "files")
    private val privateDir get() = File(folder.root, "no_backup")
    private val doc get() = File(files, "memory-space-profiles/sample/user.md")
    private val before = "\uFEFF# 测试🌱\r\n6月23号\n  保留空格 \r最后一行"
    private val after = before.replace("6月23号", "2026年6月23号")

    private fun store(stop: Phase? = null) = ProfileYearFile(files, privateDir, "sample") {
        if (it == stop) throw IOException("simulated power loss")
    }
    private fun journal() = YearRevisionJournal(privateDir, "actor", "sample")
    private fun target(stop: Phase? = null) = YearRevisionJournal.Target { r, expected, replacement, id ->
        require(r.roleId == "actor" && r.spaceId == "sample" && r.recordId == "sample" && r.field == "user.md")
        store(stop).compareAndSet(expected, replacement, id)
    }

    @Test fun legacyBytesSurviveApplyAndUndoAcrossBothInterruptionPoints() = runBlocking {
        assertNull(store().snapshot())
        assertFalse(doc.exists())
        assertTrue(doc.parentFile!!.mkdirs())
        doc.writeBytes(before.toByteArray())
        val old = checkNotNull(store().snapshot())
        assertEquals(before, old.text)
        journal().prepare(Revision("op", "actor", "sample", "sample", "user.md", old, after, "合成日历 2026-06-23"))
        assertTrue(runCatching { journal().apply("op", target(Phase.INTENT)) }.exceptionOrNull() is IOException)
        assertEquals(old, store().snapshot())
        assertTrue(runCatching { journal().apply("op", target(Phase.DOCUMENT)) }.exceptionOrNull() is IOException)
        assertArrayEquals(after.toByteArray(), doc.readBytes())
        val applied = checkNotNull(store().snapshot())
        assertEquals(applied.version, journal().apply("op", target()).appliedVersion)
        assertEquals(applied, store().snapshot())
        assertTrue(runCatching { journal().restore("op", target(Phase.DOCUMENT)) }.exceptionOrNull() is IOException)
        assertEquals(State.RESTORED, journal().restore("op", target()).state)
        assertArrayEquals(before.toByteArray(), doc.readBytes())
        assertNotEquals(old.version, store().snapshot()?.version)
    }

    @Test fun replayReturnsOldReceiptWithoutTouchingNewerText() {
        store().save(before)
        val old = checkNotNull(store().snapshot())
        assertTrue(runCatching { store(Phase.DOCUMENT).compareAndSet(old, after, "op") }.exceptionOrNull() is IOException)
        val newer = store().save("后来的编辑")
        val receipt = checkNotNull(store().compareAndSet(old, after, "op"))
        assertNotEquals(newer, receipt)
        assertEquals("后来的编辑", store().snapshot()?.text)
        assertEquals(newer, store().snapshot()?.version)
        assertTrue(runCatching { store().compareAndSet(old, after + "!", "op") }.isFailure)
    }

    @Test fun editBackAndDeleteRecreateInvalidateOldPreview() {
        store().save(before)
        val original = checkNotNull(store().snapshot())
        store().save("另一次编辑")
        store().save(before)
        assertNull(store().compareAndSet(original, after, "old"))
        val previous = checkNotNull(store().snapshot())
        assertTrue(runCatching { store(Phase.DOCUMENT).delete() }.exceptionOrNull() is IOException)
        assertNull(store().snapshot())
        store().save(before)
        assertNull(store().compareAndSet(previous, after, "recreated"))
        assertArrayEquals(before.toByteArray(), doc.readBytes())
    }

    @Test fun noSilentReencodingTruncationOrPathEscape() {
        assertTrue(runCatching { ProfileYearFile(files, privateDir, "../foreign") }.isFailure)
        store().save(before)
        val old = checkNotNull(store().snapshot())
        for (bad in listOf(after.removePrefix("\uFEFF"), after.replace("\r\n", "\n"), after + "字".repeat(12001))) {
            assertTrue(runCatching { store().compareAndSet(old, bad, "rejected") }.isFailure)
        }
        assertEquals(old, store().snapshot())
        assertNull(ProfileYearFile(files, privateDir, "other").snapshot())
        assertArrayEquals(before.toByteArray(), doc.readBytes())
    }

    @Test fun restoringLegacyDocumentAdoptsBytesWithoutReusingAnyOlderPreview() {
        store().save(before)
        val first = checkNotNull(store().snapshot())
        val previous = checkNotNull(store().compareAndSet(first, after, "op"))
        doc.writeBytes(before.toByteArray())
        val restored = checkNotNull(store().snapshot())
        assertEquals(before, restored.text)
        assertNotEquals(first.version, restored.version)
        assertNotEquals(previous, restored.version)
        assertNull(store().compareAndSet(first, after, "stale"))
        assertEquals(previous, store().compareAndSet(first, after, "op"))
        assertEquals(restored, store().snapshot())
        store().save("恢复后另存")
        assertEquals("恢复后另存", store().snapshot()?.text)
        store().save("")
        assertEquals("", store().snapshot()?.text)
    }

    @Test fun malformedLegacyUtf8AndUnknownInterruptedContentAreNeverOverwritten() {
        assertTrue(doc.parentFile!!.mkdirs())
        val bad = byteArrayOf(0xC3.toByte(), 0x28)
        doc.writeBytes(bad)
        assertTrue(runCatching { store().snapshot() }.isFailure)
        assertArrayEquals(bad, doc.readBytes())
        doc.writeBytes(before.toByteArray())
        val old = checkNotNull(store().snapshot())
        assertTrue(runCatching { store(Phase.INTENT).compareAndSet(old, after, "op") }.isFailure)
        doc.writeBytes("未登记的修改".toByteArray())
        assertTrue(runCatching { store().compareAndSet(old, after, "op") }.isFailure)
        assertArrayEquals("未登记的修改".toByteArray(), doc.readBytes())
    }
}
