package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class CalendarRepeatPolicyTest {
    private fun rule(frequency: String = "daily") = JSONObject().put("id", "rule").put("revision", 1)
        .put("frequency", frequency).put("from", "2026-12-07").put("until", "")
        .put("start", "10:15").put("end", "10:30").put("zone", "Asia/Shanghai")
        .put("message", "看看昨天读到哪儿了").put("every", 3).put("days", JSONArray(listOf(2, 5)))

    @Test fun weeklyFindsSelectedWeekdaysBothDirections() {
        val r = rule("weekly")
        CalendarRepeatPolicy.validate(r)
        assertEquals(LocalDate.parse("2026-12-08"), CalendarRepeatPolicy.occurrence(r, LocalDate.parse("2026-12-07"), true))
        assertEquals(LocalDate.parse("2026-12-11"), CalendarRepeatPolicy.occurrence(r, LocalDate.parse("2026-12-12"), false))
        assertNull(CalendarRepeatPolicy.occurrence(r, LocalDate.parse("2026-12-07"), false))
    }
    @Test fun intervalStaysAnchoredAcrossMonthAndYear() {
        val r = rule("interval")
        assertEquals(LocalDate.parse("2027-01-03"), CalendarRepeatPolicy.occurrence(r, LocalDate.parse("2027-01-01"), true))
        assertEquals(LocalDate.parse("2026-12-31"), CalendarRepeatPolicy.occurrence(r, LocalDate.parse("2027-01-01"), false))
    }
    @Test fun inclusiveEndDateAndNoEarlierOccurrences() {
        val r = rule().put("until", "2026-12-09")
        assertNull(CalendarRepeatPolicy.occurrence(r, LocalDate.parse("2026-12-10"), true))
        assertEquals(LocalDate.parse("2026-12-09"), CalendarRepeatPolicy.occurrence(r, LocalDate.parse("2027-01-01"), false))
        assertEquals(LocalDate.parse("2026-12-07"), CalendarRepeatPolicy.occurrence(r, LocalDate.parse("2026-11-01"), true))
    }
    @Test fun dailyUsesLocalTimeAcrossDstAndIdsAreStable() {
        val r = rule().put("zone", "America/New_York")
        val before = LocalDate.parse("2027-03-13")
        assertEquals(23 * 3_600_000L, CalendarRepeatPolicy.start(r, before.plusDays(1)) - CalendarRepeatPolicy.start(r, before))
        assertEquals(CalendarRepeatPolicy.item(r, before).toString(), CalendarRepeatPolicy.item(r, before).toString())
        assertNotEquals(CalendarRepeatPolicy.item(r, before).getString("id"), CalendarRepeatPolicy.item(r.put("revision", 2), before).getString("id"))
    }
    @Test fun emptyWeekAndBackwardRangesAreRejected() {
        for (r in listOf(rule("weekly").put("days", JSONArray()), rule().put("until", "2026-12-06"), rule("interval").put("every", 0))) {
            try { CalendarRepeatPolicy.validate(r); fail("invalid repeat accepted") } catch (_: IllegalArgumentException) { }
        }
    }
    @Test fun shortWindowDoesNotStartARecoveryNearItsEnd() {
        assertTrue(CalendarRepeatPolicy.canRecover(0, 180_000))
        assertFalse(CalendarRepeatPolicy.canRecover(60_000, 180_000))
        assertEquals(1, CalendarRepeatPolicy.recoveryLimit(15 * 60_000))
        assertEquals(2, CalendarRepeatPolicy.recoveryLimit(60 * 60_000))
        assertEquals(3, CalendarRepeatPolicy.recoveryLimit(120 * 60_000))
    }
    @Test fun monthEndDoesNotDriftAfterFebruaryOrTimeOnlyEdit() {
        val r = rule("monthly").put("from", "2027-01-31")
        assertEquals(LocalDate.parse("2027-02-28"), CalendarRepeatPolicy.occurrence(r, LocalDate.parse("2027-02-01"), true))
        assertEquals(LocalDate.parse("2027-03-31"), CalendarRepeatPolicy.occurrence(r, LocalDate.parse("2027-03-01"), true))
        r.put("anchor", "2027-01-31").put("from", "2027-02-28")
        assertEquals(LocalDate.parse("2027-03-31"), CalendarRepeatPolicy.occurrence(r, LocalDate.parse("2027-03-30"), true))
        assertEquals(LocalDate.parse("2027-02-28"), CalendarRepeatPolicy.occurrence(r, LocalDate.parse("2027-03-30"), false))
    }
    @Test fun leapDayReturnsInALeapYear() {
        val r = rule("yearly").put("from", "2024-02-29")
        assertEquals(LocalDate.parse("2027-02-28"), CalendarRepeatPolicy.occurrence(r, LocalDate.parse("2027-01-01"), true))
        assertEquals(LocalDate.parse("2028-02-29"), CalendarRepeatPolicy.occurrence(r, LocalDate.parse("2027-03-01"), true))
    }
    @Test fun explicitDatesAreFiniteAndSortedBySearchNotInputOrder() {
        val r = rule("dates").put("dates", JSONArray(listOf("2027-01-02", "2026-12-09", "2026-12-30")))
        CalendarRepeatPolicy.validate(r)
        assertEquals(LocalDate.parse("2026-12-09"), CalendarRepeatPolicy.occurrence(r, LocalDate.parse("2026-12-07"), true))
        assertEquals(LocalDate.parse("2026-12-30"), CalendarRepeatPolicy.occurrence(r, LocalDate.parse("2027-01-01"), false))
        assertNull(CalendarRepeatPolicy.occurrence(r, LocalDate.parse("2027-01-03"), true))
    }
}
