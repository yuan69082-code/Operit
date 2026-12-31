package com.ai.assistance.operit.core.chronology

import com.ai.assistance.operit.core.chronology.CalendarYears.Context
import com.ai.assistance.operit.core.chronology.CalendarYears.Source
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Revision
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Snapshot
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.State
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LegacyYearsTest {
    @get:Rule val folder = TemporaryFolder()
    private val july = LocalDate.of(2026, 7, 23)
    private val context = Context(Source.PROSE, july)
    private fun migrate(text: String, day: LocalDate = july): String {
        val result = LegacyYears.local(text, Context(Source.PROSE, day)).render()
        if (result != text) assertTrue(CalendarYears.addition(text, result))
        assertEquals(result, LegacyYears.local(result, Context(Source.PROSE, day)).render())
        return result
    }

    @Test fun theSameMarchCanBePastFutureOrUnknown() {
        assertEquals("计划2027年3月份去旅行。还记得2026年3月份那次旅行。三月份自由。",
            migrate("计划三月份去旅行。还记得三月份那次旅行。三月份自由。"))
        assertEquals("打算2027年三月去。回顾2026年三月的开幕式。三月，春天。",
            migrate("打算三月去。回顾三月的开幕式。三月，春天。"))
        assertEquals("这是继【2026年7月12号】我向她求婚以后。", migrate("这是继【7月12号】我向她求婚以后。"))
        assertEquals("2027年3月份见，2026年7月12号再说。", migrate("明年三月份见，今年7月12号再说。"))
    }

    @Test fun directionAndEventIdentityMatterMoreThanTheMonthNumber() {
        assertEquals("2027年3月份我们就能去看海。2026年3月份我们一起去了海边。",
            migrate("三月份我们就能去看海。三月份我们一起去了海边。"))
        val index = LegacyYears()
        index.chat("明年三月份一起去成都参加毕业典礼。", july)
        val copy = "我们三月份一起去成都参加毕业典礼。"
        assertEquals("我们2027年3月份一起去成都参加毕业典礼。",
            index.linked(copy, LegacyYears.local(copy, Context(Source.MARKDOWN))).render())
    }

    @Test fun originalDatesSurviveRolloverAndLeapChecks() {
        val eve = LocalDate.of(2026, 12, 31)
        assertEquals("2027年3月份再聚。明天2027年1月1号。", migrate("明年三月份再聚。明天1月1号。", eve))
        assertEquals("2026年7月份。昨天2026年12月31号。", migrate("去年7月。昨天12月31号。", eve.plusDays(1)))
        assertEquals("计划2月29日见。", migrate("计划2月29日见。", eve))
        assertEquals("计划2028年2月29日见。", migrate("计划2月29日见。", eve.plusYears(1)))
        assertEquals("7月12号那天。", LegacyYears.local("7月12号那天。", Context(Source.MARKDOWN)).render())
    }

    @Test fun skipProtectedAndContradictoryEvidence() {
        val text = "2025年7月12号。每年7月12号。原计划三月份去。旧信写道：明年3月。“计划三月”  \n" +
            "https://example.org/7月12号\n计划三月份那次见面。今天3月1日。三月份（年份待核对）。"
        assertEquals(text, migrate(text))
        assertEquals(text, LegacyYears.local(text, Context(Source.FICTION, july)).render())
        assertTrue(LegacyYears.local(text, Context(Source.ORIGINAL, july)).mentions.isEmpty())
        assertFalse(CalendarYears.addition("打算三月去", "打算2027年三月不去"))
    }

    @Test fun evidenceTravelsOnlyWithTheSameEventAndInOneReview() {
        val index = LegacyYears()
        val sentence = "7月12号在南站第一次见面。7月12号在图书馆借书。"
        fun apply() = index.linked(sentence, LegacyYears.local(sentence, Context(Source.MARKDOWN))).render()
        index.chat("“2024年7月12号在南站第一次见面。”", july)
        assertEquals(sentence, apply())
        index.chat("2026年7月12号在南站第一次见面。", july)
        assertEquals("2026年" + sentence, apply())
        index.chat("2025年7月12号在南站第一次见面。", july)
        assertEquals(sentence, apply())
    }

    @Test fun verifiedOriginalDoesNotUseMidnightPublication() {
        val text = "计划三月份出发。"
        val source = MemoryYearText.Quote(july, text)
        val day = MemoryYearText.context(text, listOf(source), legacy = true)
        assertEquals("计划2027年3月份出发。", LegacyYears.local(text, day).render())
        val mixed = MemoryYearText.context(text, listOf(source, MemoryYearText.Quote(july.plusYears(1), text)), legacy = true)
        assertEquals(text, LegacyYears.local(text, mixed).render())
    }

    private fun field(id: String, text: String, ctx: Context = context) =
        YearReview.Field(id, "body", "测试", Snapshot("1", text), ctx)

    @Test fun modelOnlyGetsDeduplicatedUnresolvedCuesAndNoProtectedText() = runBlocking {
        val q = YearAssistance()
        val text = "“绝不发送”我们约好去看海，三月份出发。明年7月12号出发。三月份自由。"
        val plan = LegacyYears.local(text, context)
        repeat(10) { q.add(YearReview.Item(field("a$it", text), plan, "op$it")) }
        assertEquals(1, q.batches)
        var calls = 0
        val result = q.resolve({ data ->
            calls++
            assertEquals(1, JSONArray(data).length())
            assertFalse(data.contains("绝不发送") || data.contains("7月12号") || data.contains("自由"))
            """{"answers":[{"id":0,"relation":"future","quote":"约好"}]}"""
        }) { _, _ -> }
        assertEquals(1, calls)
        assertEquals(10, result.size)
        assertTrue(result.values.all { it.values.single().year == 2027 })
        assertTrue(q.resolve({ """{"answers":[{"id":0,"relation":"future","quote":"计划"}]}""" }) { _, _ -> }.isEmpty())
        assertTrue(q.resolve({ """{"answers":[{"id":0,"relation":"past","quote":"约好","year":2023}]}""" }) { _, _ -> }.isEmpty())
    }

    @Test fun batchesPersistAcrossRestartAndDoNotUndoAnotherBatchOrNewEdits() = runBlocking {
        val fields = mutableListOf(field("one", "计划三月份出发。还记得3月1号。"), field("two", "去年七月份。"))
        val live = fields.associate { it.recordId to it.original }.toMutableMap()
        val repository = object : YearReview.Repository {
            override suspend fun authorize(role: String, space: String) = Unit
            override suspend fun fields(role: String, space: String) = fields.toList()
            override suspend fun compareAndSet(revision: Revision, expected: Snapshot, replacement: String, mutationId: String): String? {
                if (live[revision.recordId] != expected) return null
                val next = (expected.version.toInt() + 1).toString()
                live[revision.recordId] = Snapshot(next, replacement)
                return next
            }
        }
        fun review() = YearReview("a", "b", YearRevisionJournal(folder.root, "a", "b"), repository)
        suspend fun submit() {
            val r = review()
            val items = r.scan()
            r.apply(items, items.associate { it.key to it.plan.suggestions })
        }
        submit()
        val first = review().logs()
        assertEquals(3, first.sumOf { it.count })
        assertEquals(1, first.map { it.batch }.distinct().size)
        live["two"] = Snapshot("3", "手动编辑")
        fields.clear()
        fields.add(field("three", "明年三月份出发。"))
        live["three"] = fields.single().original
        submit()
        val restart = review()
        assertEquals(2, restart.logs().map { it.batch }.distinct().size)
        val result = restart.perform(first.map { it.id }, true, {}) { it }
        assertEquals(setOf(State.RESTORED, State.RESTORE_CONFLICT), result.map { it.state }.toSet())
        assertEquals("计划三月份出发。还记得3月1号。", live["one"]?.text)
        assertEquals("手动编辑", live["two"]?.text)
        assertEquals("2027年3月份出发。", live["three"]?.text)
    }
}
