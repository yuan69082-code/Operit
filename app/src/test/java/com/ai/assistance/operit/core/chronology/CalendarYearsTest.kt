package com.ai.assistance.operit.core.chronology

import com.ai.assistance.operit.core.chronology.CalendarYears.Context
import com.ai.assistance.operit.core.chronology.CalendarYears.Evidence
import com.ai.assistance.operit.core.chronology.CalendarYears.Source
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class CalendarYearsTest {
    @Test fun templateClosersProtectOnlyTheTemplateAcrossYearBoundaries() {
        val macros = "{{6月23号}}、\${11月2号}、{{明年三月份}}。"
        val outside = "今年6月23号相识。明年三月份自由。"
        assertEquals(macros + "2026年6月23号相识。2027年3月份自由。",
            CalendarYears.forSave(macros + outside, Context(Source.PROSE, LocalDate.of(2026, 12, 31))))
        val unfinished = "{{未闭合\n11月2号"
        assertTrue(CalendarYears.preview(unfinished, prose).mentions.isEmpty())
    }

    @Test fun relativeHeadingAndRemovedYearNeedReview() {
        val ambiguous = "2026年：明年6月23号"
        assertEquals(ambiguous, CalendarYears.preview(ambiguous, Context(Source.PROSE)).render())
        assertTrue(runCatching { CalendarYears.edited("2026年6月23号", "6月23号") }.isFailure)
        assertEquals("6月23号，新增备注", CalendarYears.edited("6月23号", "6月23号，新增备注"))
    }

    @Test fun reportedDatesAndQuotedSpeechNeverBorrowTheDeliveryYear() {
        val now = Context(Source.MARKDOWN, java.time.LocalDate.of(2027, 1, 1))
        for (text in listOf("🌱2024年12月31日他写道：明年三月份自由。", "转载旧信：明年三月份自由。")) {
            val plan = CalendarYears.preview(text, now)
            assertTrue(plan.automatic.isEmpty())
            assertEquals(text, plan.render())
        }
        assertEquals("2026年6月23号。2027年3月份。", CalendarYears.preview("去年6月23号。今年三月份。", now).render())
        for (text in listOf("‘6月23号’是原话。", "‘今年三月份’", "2026年：6月23号（2027-06-23）来信。",
            "2026年：6月24日（年份待核对）相遇。")) {
            assertEquals(text, CalendarYears.forSave(text, now))
            assertEquals(text, CalendarYears.generatedNarrative(text))
        }
    }

    @Test fun editingBothEndsOfLegacyDocumentDoesNotCreateANewDate() {
        val before = "旧标题。6月23号相识。旧结尾。"
        val after = "新标题。6月23号相识。新结尾。"
        assertEquals(after, CalendarYears.edited(before, after))
        assertTrue(runCatching { CalendarYears.edited(before, after + "6月23号相识。") }.isFailure)
        assertTrue(runCatching { CalendarYears.edited(before, after.replace("23号", "24号")) }.isFailure)
        val loaded = "6月23号相识。\r\n11月2号再见。"
        assertTrue(runCatching { CalendarYears.edited(loaded, "旧稿\r\n" + loaded + "\r\n附注\r\n" + loaded) }.isFailure)
        assertTrue(runCatching { CalendarYears.edited("6月23号（年份待核对）", "6月23号") }.isFailure)
        val marked = "6月23号（年份待核对）再会。11月2号（年份待核对）"
        val plan = CalendarYears.preview(marked, prose)
        val first = plan.pending.first()
        assertEquals("再会。11月2号（年份待核对）", marked.substring(plan.replacementEnd(first)))
        assertEquals("2026年6月23号再会。11月2号（年份待核对）", plan.render(mapOf(0 to 2026)))
    }

    @Test fun numericQuantityIsNeverAnEventEvenUnderYearHeadings() {
        val lines = listOf("2024年：3/4的人出席。", "2024年：3-4次", "2024年：3/4", "2024年：编号 6/23",
            "2024年：约 3-4 人", "今年3/4的人出席", "明年3-4次", "三分之二。2024年：1/2 比例")
        for (line in lines) {
            assertEquals(line, CalendarYears.forSave(line, prose))
            assertEquals(line, CalendarYears.generatedNarrative(line))
            assertTrue(CalendarYears.preview(line, prose).mentions.isEmpty())
        }
    }

    private val issued = LocalDate.of(2026, 12, 28)
    private val prose = Context(Source.PROSE, issued)
    private fun proof(text: String, literal: String, at: String, start: Int = 0) =
        Evidence(text.indexOf(literal, start), literal, LocalDate.parse(at), "event-" + at)

    @Test fun cardAndUserMdUseIndividualEvidenceNotTheFileTimestamp() {
        val text = "🌱6月23号相识，11月2号再见。三月份自由。三月份再聊。"
        val facts = listOf(proof(text, "6月23号", "2026-06-23"),
            proof(text, "11月2号", "2026-11-02"), proof(text, "三月份", "2027-03-01"))
        for (kind in listOf(Source.PROSE, Source.MARKDOWN)) {
            val plan = CalendarYears.preview(text, Context(kind, issued, facts))
            assertEquals(3, plan.automatic.size)
            assertEquals(text.lastIndexOf("三月份"), plan.pending.single().range.first)
            assertEquals("🌱2026年6月23号相识，2026年11月2号再见。2027年3月份自由。三月份再聊。", plan.render())
            assertTrue(plan.audit().contains("event-2027-03-01"))
            assertTrue(plan.render(mapOf(text.lastIndexOf("三月份") to 2028)).endsWith("2028年3月份再聊。"))
            assertEquals(plan.render(), CalendarYears.preview(plan.render(), prose).render())
        }
    }

    @Test fun creationTimeAloneDoesNotDateClaimsOrPromises() {
        val text = "6月23号，11月2号。三月份自由，明天出发。三月，春天。"
        val plan = CalendarYears.preview(text, prose)
        assertEquals(text, plan.render())
        assertEquals(listOf("6月23号", "11月2号", "三月份"), plan.pending.map { it.literal })
        assertThrows(IllegalArgumentException::class.java) { CalendarYears.forSave(text, prose) }
        assertEquals("三月份自由", CalendarYears.forSave("三月份自由", prose))
    }

    @Test fun relativeYearRequiresAuthoringContextAndCanCrossBothWays() {
        val text = "今年6月23号相识。明年三月份自由，去年十一月二日下雨。"
        assertEquals("2026年6月23号相识。2027年3月份自由，2025年十一月二日下雨。", CalendarYears.forSave(text, prose))
        assertEquals(text, CalendarYears.preview(text, Context(Source.PROSE)).render())
        assertEquals("2027年1月1日", CalendarYears.forSave("今年1月1日", Context(Source.PROSE, issued.plusDays(5))))
    }

    @Test fun sameDayDifferentYearsAndContradictionsAreLocal() {
        val text = "6月23号来，6月23号去。明年三月份自由。"
        val proofs = listOf(proof(text, "6月23号", "2025-06-23"), proof(text, "6月23号", "2026-06-23", 1),
            proof(text, "明年三月份", "2026-03-01"))
        val plan = CalendarYears.preview(text, prose.copy(evidence = proofs))
        assertEquals("2025年6月23号来，2026年6月23号去。明年三月份自由。", plan.render())
        assertEquals("时间依据不一致", plan.pending.single().reason)
        assertThrows(IllegalArgumentException::class.java) { plan.render(mapOf(0 to 2020)) }
    }

    @Test fun yearsCodeQuotesLinksAndSourcesAreUntouched() {
        val text = listOf("2026年6月23号，二〇二七年三月份，2026-06-23，2026/11/02",
            "`今年6月23号`，{{明年三月份}}，https://example.org/明年三月份",
            "[今年11月2号](https://example.org/6月23号)", "明年三月份.md", "> 明年三月份",
            "“今年6月23日” «2026» 「明年三月份」", "```kotlin", "今年6月23日", "```",
            "公元前44年3月15日", "农历三月初三", "每年6月23号").joinToString("\n")
        assertTrue(CalendarYears.preview(text, prose).mentions.isEmpty())
        assertTrue(CalendarYears.preview("今年6月23号", Context(Source.ORIGINAL, issued)).mentions.isEmpty())
        assertEquals("明年三月份", CalendarYears.forSave("明年三月份", Context(Source.FICTION, issued)))
    }

    @Test fun noInvalidCalendarOrFabricatedLeapDay() {
        val plan = CalendarYears.preview("今年2月29号。2月30日。13月1日。1月32号。", prose)
        assertTrue(plan.automatic.isEmpty())
        assertEquals("今年2月29号", plan.pending.single().literal)
        assertThrows(IllegalArgumentException::class.java) { plan.render(mapOf(0 to 2027)) }
        assertTrue(plan.render(mapOf(0 to 2028)).startsWith("2028年2月29号"))
        assertEquals("2026年：2026年6月23号", CalendarYears.preview("2026年：6月23号", prose).render())
    }

    @Test fun monthlyPhrasesAreNotDatedByAHistoricalHeading() {
        val original = "2026年：三月份自由。2026 年6月23号。11月2号（2026年）。"
        assertEquals(original, CalendarYears.preview(original, prose).render())
        assertEquals("三月份", CalendarYears.preview(original, prose).pending.single().literal)
        assertEquals("明年6月23号", CalendarYears.forSave("明年6月23号", Context(Source.PROSE)))
    }

    @Test fun generatedNarrationLabelsUnknownsWithoutRedatingQuotesOrDoubleMarking() {
        val original = "11月2号赴约。对方说“6月23号”。三月份自由。2027年3月2日复查。"
        val once = CalendarYears.generatedNarrative(original)
        assertEquals("11月2号（年份待核对）赴约。对方说“6月23号”。三月份自由。2027年3月2日复查。", once)
        assertEquals(once, CalendarYears.generatedNarrative(once))
        assertEquals(once, CalendarYears.forSave(once, prose))
    }

    @Test fun slashDatesNeedEvidenceAndStandardDatesStayStable() {
        val text = "约 6/23，相见。版本 v1.2.3。2026-06-23。"
        val plan = CalendarYears.preview(text, prose.copy(evidence = listOf(proof(text,"6/23","2027-06-23"))))
        assertEquals("约 2027-06-23，相见。版本 v1.2.3。2026-06-23。", plan.render())
        assertEquals(1, plan.mentions.size)
    }
}
