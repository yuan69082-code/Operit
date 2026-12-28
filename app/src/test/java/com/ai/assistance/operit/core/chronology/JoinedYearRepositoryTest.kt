package com.ai.assistance.operit.core.chronology

import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Revision
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Snapshot
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.State
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlinx.coroutines.runBlocking

class JoinedYearRepositoryTest {
    @get:Rule val folder = TemporaryFolder()
    private val context = CalendarYears.Context(CalendarYears.Source.PROSE)
    private val version = "profile-generation"
    private var boundTo = version
    private val profile = object : YearReview.Repository {
        override suspend fun authorize(role: String, space: String) {
            check(role == "r" && space == boundTo)
        }
        override suspend fun fields(role: String, space: String) = listOf(
            YearReview.Field(role, "characterSetting", "设定", Snapshot("1", "三月份自由"), context)
        )
        override suspend fun compareAndSet(revision: Revision, expected: Snapshot, replacement: String, mutationId: String): String {
            check(revision.field == "characterSetting" && replacement == "2027年3月份自由")
            return "2"
        }
    }
    private inner class Source(override val prefix: String) : YearSource {
        var text = "2026年：6月23号到访。"
        private var n = 1
        override suspend fun fields(): List<YearReview.Field> {
            if (prefix == "letters:") throw java.io.IOException()
            return listOf(YearReview.Field(prefix + "a", "body", "正文", Snapshot(n.toString(), text), context))
        }
        override suspend fun compareAndSet(revision: Revision, expected: Snapshot, replacement: String, mutationId: String): String? {
            require(revision.recordId == prefix + "a")
            if (expected != Snapshot(n.toString(), text)) return null
            text = replacement
            return (++n).toString()
        }
    }

    @Test fun explicitProfileAndAutomaticIndependentRecordsResumeWithoutCrossingSources() = runBlocking {
        val sources = listOf("summary:", "memory:", "letters:", "material:", "room:", "study:").map { Source(it) }
        fun review() = YearReview("r", version, YearRevisionJournal(folder.root, "r", version),
            JoinedYearRepository(profile, sources) { _, run -> check(boundTo == version); run() })
        val session = review()
        val items = session.scan()
        assertEquals(listOf("信件"), session.unavailable)
        assertEquals(6, items.size)
        sources.first().text = "另一台手机改过"
        val results = session.apply(items, items.associate { it.key to it.plan.suggestions } +
            (items.first().key to mapOf(0 to 2027)))
        assertEquals(5, results.count { it.state == State.APPLIED })
        assertEquals(1, results.count { it.state == State.CONFLICT })
        assertEquals("另一台手机改过", sources.first().text)
        val entry = review().history().single { it.revision.recordId == "study:a" }
        boundTo = "other"
        assertTrue(runCatching { review().restore(entry.revision.operationId) }.isFailure)
        assertEquals("2026年：2026年6月23号到访。", sources.last().text)
        boundTo = version
        assertEquals(State.RESTORED, review().restore(entry.revision.operationId).state)
        assertEquals("2026年：6月23号到访。", sources.last().text)
    }
}
