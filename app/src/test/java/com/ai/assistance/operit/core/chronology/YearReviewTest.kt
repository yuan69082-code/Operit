package com.ai.assistance.operit.core.chronology

import com.ai.assistance.operit.core.chronology.CalendarYears.Context
import com.ai.assistance.operit.core.chronology.CalendarYears.Evidence
import com.ai.assistance.operit.core.chronology.CalendarYears.Source
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Revision
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Snapshot
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.State
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class YearReviewTest {
    @get:Rule val folder = TemporaryFolder()
    private val root get() = File(folder.root, "no_backup")
    private val file get() = ProfileYearFile(File(folder.root, "files"), root, "space")
    private val text = "\uFEFF6月23号相识。11月2号再见。\r\n三月份自由。三月份再聊。"
    private var authorized = true

    private val repository = object : YearReview.Repository {
        override suspend fun authorize(role: String, space: String) {
            check(authorized && role == "actor" && space == "space")
        }
        override suspend fun fields(role: String, space: String): List<YearReview.Field> {
            authorize(role, space)
            val snapshot = requireNotNull(file.snapshot())
            val data = snapshot.text
            val evidence = if (data == text) listOf(
                Evidence(data.indexOf("6月23号"), "6月23号", LocalDate.of(2026, 6, 23), "日历 1"),
                Evidence(data.indexOf("11月2号"), "11月2号", LocalDate.of(2026, 11, 2), "日历 2"),
                Evidence(data.indexOf("三月份"), "三月份", LocalDate.of(2027, 3, 1), "确认未来事件")
            ) else emptyList()
            return listOf(YearReview.Field("space", "user.md", "用户资料", snapshot,
                Context(Source.MARKDOWN, evidence = evidence)))
        }
        override suspend fun compareAndSet(revision: Revision, expected: Snapshot,
                                           replacement: String, mutationId: String): String? {
            authorize(revision.roleId, revision.spaceId)
            require(revision.recordId == "space" && revision.field == "user.md")
            return file.compareAndSet(expected, replacement, mutationId)
        }
    }
    private fun session() = YearReview("actor", "space", YearRevisionJournal(root, "actor", "space"), repository)

    @Test fun previewApplyRestartRetryAndUndoKeepOneOriginal() = runBlocking {
        file.save(text)
        val review = session()
        val items = review.scan()
        assertEquals(1, items.size)
        assertEquals(3, items.single().plan.automatic.size)
        assertEquals(1, items.single().plan.pending.size)
        assertTrue(review.history().isEmpty())
        assertTrue(review.apply(items, emptyMap()).isEmpty())
        val all = items.associate { it.key to it.plan.suggestions }
        val first = review.apply(items, all).single()
        assertEquals(State.APPLIED, first.state)
        assertEquals("\uFEFF2026年6月23号相识。2026年11月2号再见。\r\n2027年3月份自由。三月份再聊。", file.snapshot()?.text)
        assertEquals(first, review.apply(items, all).single())
        assertEquals(1, session().history().size)
        val again = session()
        assertTrue(again.apply(again.scan(), emptyMap()).isEmpty())
        assertEquals(State.RESTORED, again.restore(first.revision.operationId).state)
        assertEquals(text, file.snapshot()?.text)
    }

    @Test fun choicesArePerOccurrenceAndBoundToTheSelectedOwnerAndVersion() = runBlocking {
        file.save(text)
        val review = session()
        val items = review.scan()
        val confirmation = mapOf(items.single().key to mapOf(text.lastIndexOf("三月份") to 2029))
        assertTrue(runCatching { session().apply(items, confirmation) }.isFailure)
        authorized = false
        assertTrue(runCatching { review.apply(items, confirmation) }.isFailure)
        assertTrue(runCatching { review.history() }.isFailure)
        authorized = true
        val result = review.apply(items, confirmation).single()
        assertEquals(text.replace("三月份再聊", "2029年3月份再聊"), file.snapshot()!!.text)
        assertTrue(result.revision.evidence.contains("逐项确认"))
        file.save("手工编辑")
        assertEquals(State.RESTORE_CONFLICT, review.restore(result.revision.operationId).state)
        assertEquals("手工编辑", file.snapshot()?.text)
    }

    @Test fun ordinaryEditAfterPreviewWins() = runBlocking {
        file.save(text)
        val review = session()
        val items = review.scan()
        file.save("手工编辑")
        assertEquals(State.CONFLICT, review.apply(items, items.associate { it.key to it.plan.suggestions }).single().state)
        assertEquals("手工编辑", file.snapshot()?.text)
    }
}
