package com.ai.assistance.operit.core.chronology

import com.ai.assistance.operit.core.memory.DailyMemoryContract
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class MemoryYearTextTest {
    @Test fun titleAndBodyShareOneRevisionButRetainTheirOwnLineBreaks() {
        val title = "第一行\r\n6月23号"
        val body = "\n11月2号\r\n文本🌱\n"
        val merged = MemoryYearText.join(title, body)
        val plan = CalendarYears.preview(merged, MemoryYearText.context(merged, emptyList()))
        val new = plan.render(plan.pending.associate { it.range.first to 2026 })
        val parts = MemoryYearText.split(title, body, new)
        assertEquals("第一行\r\n2026年6月23号", parts.first)
        assertEquals("\n2026年11月2号\r\n文本🌱\n", parts.second)
        assertTrue(runCatching { MemoryYearText.split(title, body, new.trimEnd()) }.isFailure)
    }

    @Test fun ambiguousAndConflictingDatesStayPending() {
        val day = LocalDate.of(2026, 12, 28)
        fun plan(text: String, vararg sources: Pair<LocalDate, String>) =
            CalendarYears.preview(text, MemoryYearText.context(text, sources.map { MemoryYearText.Quote(it.first, it.second) }))
        assertEquals("2027年3月份自由", plan("明年三月份自由", day to "约在明年三月份自由").render())
        assertEquals("三月份自由", plan("三月份自由", day to "三月份自由").render())
        assertEquals("6月23号", plan("6月23号", day to "6月23号").render())
        assertTrue(plan("明年三月份", day to "明年三月份", day.plusYears(1) to "明年三月份").automatic.isEmpty())
        assertTrue(plan("明年三月份，明年三月份", day to "明年三月份").automatic.isEmpty())
    }

    @Test fun sourceContextIsRetainedEvenWhenTheQuoteOmitsItsDelimiters() {
        val day = LocalDate.of(2026, 12, 28)
        val literal = "明年三月份"
        fun found(raw: String, offset: Int = raw.indexOf(literal)) =
            MemoryYearText.Quote(day, literal, raw, offset).year(literal)
        assertNull(found("旧信写着“明年三月份”"))
        assertNull(found("示例 `明年三月份`"))
        assertNull(found("架空世界的明年三月份"))
        assertNull(found("🌱明年三月份", -1))
        assertEquals(2027, found("🌱明年三月份"))
        val heading = MemoryYearText.Quote(day, "6月23号", "2025年：6月23号", 6)
        assertEquals(2025, heading.year("6月23号"))
    }

    @Test fun aReportedRelativeDateCannotBorrowTheRetellingYear() {
        val day = LocalDate.of(2027, 1, 1)
        val literal = "明年三月份自由。"
        val raw = "🌱2024年12月31日他写道：" + literal
        fun date(source: String) = MemoryYearText.Quote(day, literal, source, source.indexOf(literal))
        fun plan(body: String, vararg sources: String) =
            CalendarYears.preview(body, MemoryYearText.context(body, sources.map(::date)))
        for (source in listOf(raw, "2024-12-31\n" + literal, "二〇二四年\n" + literal, "转述旧信：" + literal)) {
            assertNull(date(source).year("明年三月份"))
            val preview = plan(literal, source)
            assertEquals(literal, preview.render())
            assertEquals("2025年3月份自由。", preview.render(mapOf(preview.pending.single().range.first to 2025)))
        }
        assertTrue(plan(literal, raw, literal).automatic.isEmpty())
        assertTrue(plan("2024年旧信\n" + literal, literal).automatic.isEmpty())
        assertEquals("2028年3月份自由。", plan(literal, literal).render())
        val direct = "去年6月23号相识。今年三月份自由。"
        val point = MemoryYearText.Quote(day, direct, "🌱" + direct, 2)
        val confirmed = CalendarYears.preview(direct, MemoryYearText.context(direct, listOf(point)))
        assertEquals("2026年6月23号相识。2027年3月份自由。", confirmed.render())
    }

    @Test fun draftWireInputRoundTripsRepeatedUtf16EvidenceWithoutHostFields() {
        val source = JSONObject().put("text","🌱见面，见面").put("author","user").put("at", 88L)
        val quote = JSONObject().put("source","q").put("start",5).put("quote","见面")
        val original = JSONObject().put("title","日期").put("text","6月23号").put("kind","event")
            .put("tags",JSONArray()).put("evidence",JSONArray().put(quote))
        val stored = DailyMemoryContract.draft(original, mapOf("q" to source))
        val request = MemoryYearText.draftInput(stored,"日期\n2026年6月23号")
        val point = request.getJSONArray("evidence").getJSONObject(0)
        assertEquals(3, point.length())
        assertEquals(5, point.getInt("start"))
        val updated = DailyMemoryContract.draft(request, mapOf("q" to source))
        assertTrue(MemoryYearText.sameEvidence(stored, updated) { it.toString() })
        assertEquals("6月23号", stored.getString("text"))
        assertEquals("2026年6月23号", updated.getString("text"))
        assertFalse(MemoryYearText.sameEvidence(stored, updated.put("kind","fact")) { it.toString() })
    }

    @Test fun newNarrativeNeverRewritesQuotedEvidenceOrStructuredData() {
        val quote = "11月2号"
        val row = JSONObject().put("title","日期").put("text","6月23号“11月2号”")
            .put("evidence",JSONArray().put(JSONObject().put("quote",quote)))
        repeat(2) { MemoryYearText.generated(row) }
        assertEquals("6月23号（年份待核对）“11月2号”", row.getString("text"))
        assertEquals(quote, row.getJSONArray("evidence").getJSONObject(0).getString("quote"))
        assertTrue(runCatching { MemoryYearText.forSave("6月23号") }.isFailure)
        assertEquals("2026年6月23号", MemoryYearText.forSave("2026年6月23号"))
        assertFalse(MemoryYearText.isProse("application/json"))
        assertEquals("6月23号，新增", MemoryYearText.edited("6月23号", "6月23号，新增"))
        assertTrue(runCatching { MemoryYearText.edited("6月23号", "6月23号，新增11月2号") }.isFailure)
    }

    @Test fun editingAroundAnImportedPassageKeepsDatesButDoesNotExemptNewOnes() {
        val original = "6月23号相识。\r\n11月2号再见。"
        val edited = "旧稿\r\n" + original + "\r\n附注"
        assertEquals(edited, MemoryYearText.edited(original, edited))
        assertTrue(runCatching { MemoryYearText.edited(original, edited + "6月23号出发。") }.isFailure)
        assertTrue(runCatching { MemoryYearText.edited(original, edited + "\r\n" + original) }.isFailure)
    }

    @Test fun onlyTheMostRecentRevisionOfTheSameIdCountsAsYearCorrection() {
        fun version(id: String, number: Int, reason: String) =
            JSONObject().put("key","continuity:revision:$id:$number").put("value",
                JSONObject().put("uuid",id).put("version",number).put("reason",reason)
                    .put("replaced_by_kind","repair").toString())
        val properties = JSONArray().put(version("other", 99, "user")).put(version("id", 9, MemoryYearText.REASON))
        val row = JSONObject().put("uuid","id").put("properties",properties)
        assertTrue(MemoryYearText.isLatestCorrection(row))
        properties.put(version("id", 10, "user"))
        assertFalse(MemoryYearText.isLatestCorrection(row))
    }
}
