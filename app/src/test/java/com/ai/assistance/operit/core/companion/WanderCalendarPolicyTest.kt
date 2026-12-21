package com.ai.assistance.operit.core.companion

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import kotlin.random.Random

class WanderCalendarPolicyTest {
    private val day = PrivateTimePolicy.Window("2027-01-15", 0, 1440 * 60_000L)
    private fun slot(from: Int, to: Int, status: String = "planned") = JSONObject()
        .put("start", from * 60_000L).put("end", to * 60_000L).put("activity", "other").put("status", status)
    private fun choose(items: List<JSONObject>, now: Long = 0L, immediate: Boolean = false, minutes: Int = 30) =
        WanderCalendarPolicy.choose(day, now, minutes, immediate, items, Random(17))

    @Test fun onlyFitsInOneContinuousFutureGap() {
        val taken = listOf(slot(0, 60), slot(80, 140), slot(170, 1440), slot(140, 170, "cancelled"), slot(150, 160, "declined"))
        assertEquals(140 * 60_000L, choose(taken, now = 75 * 60_000L))
        assertThrows(IllegalArgumentException::class.java) { choose(taken, now = 140 * 60_000L + 1) }
        assertThrows(IllegalArgumentException::class.java) { choose(taken, minutes = 31) }
        assertEquals(0L, choose(emptyList(), minutes = 1440))
        for (bad in listOf(-1, 0, 1441))
            assertThrows(IllegalArgumentException::class.java) { choose(emptyList(), minutes = bad) }
    }

    @Test fun immediateRetainsExactTimeAndNeverSlidesOverAnAppointmentOrMidnight() {
        val now = 45_301L
        assertEquals(now, choose(listOf(slot(31, 60)), now, true))
        assertThrows(IllegalArgumentException::class.java) { choose(listOf(slot(30, 35)), now, true) }
        assertThrows(IllegalArgumentException::class.java) { choose(emptyList(), day.end - 60_000L, true) }
        assertThrows(IllegalArgumentException::class.java) { choose(emptyList(), -1, true) }
        assertThrows(IllegalArgumentException::class.java) { choose(emptyList(), day.end) }
        assertEquals(day.end - 30 * 60_000L, choose(emptyList(), day.end - 30 * 60_000L))
    }

    @Test fun fullQuarterBlocksItsUnusedMinutesAndRandomChoiceHasMoreThanOneStart() {
        val items = listOf(slot(0, 1), slot(1, 2), slot(45, 1440))
        assertEquals(15 * 60_000L, choose(items))
        assertThrows(IllegalArgumentException::class.java) { choose(items, 2 * 60_000L, true) }
        val choices = (1..20).map { WanderCalendarPolicy.choose(day, 0, 30, false, emptyList(), Random(it)) }
        assertTrue(choices.distinct().size > 1)
        assertTrue(choices.all { it in 0L..(day.end - 30 * 60_000L) })
    }

    @Test fun projectionUsesLocalDatesAndRespectsCancelledAndMovedInstances() {
        val date = LocalDate.of(2027, 3, 14)
        val rule = JSONObject().put("id", "x").put("revision", 2).put("from", "2027-03-01")
            .put("frequency", "daily").put("activity", "wander").put("zone", "America/New_York")
            .put("start", "09:30").put("end", "10:00").put("message", "漫游")
        val item = WanderCalendarPolicy.project(date, listOf(rule), emptyList()).single()
        assertEquals("wander", item.getString("activity"))
        assertEquals(CalendarRepeatPolicy.start(rule, date), item.getLong("start"))
        val next = WanderCalendarPolicy.project(date.plusDays(1), listOf(rule), emptyList())
        assertTrue(next.single().getString("id") != item.getString("id"))
        assertTrue(WanderCalendarPolicy.project(date, listOf(rule), listOf(item.put("status", "cancelled"))).isEmpty())
        assertTrue(WanderCalendarPolicy.project(date, listOf(rule), listOf(item.put("status", "planned").put("start", 123))).isEmpty())
    }

    @Test fun editingCannotDisplaceARepeatOrOtherBookingButExistingOrdinaryPairsRemainValid() {
        val other = slot(30, 60)
        val wander = slot(0, 30).put("activity", "wander").put("reservation_source", "wander")
        WanderCalendarPolicy.validate(listOf(wander), listOf(other))
        wander.put("end", 31 * 60_000L)
        assertThrows(IllegalArgumentException::class.java) { WanderCalendarPolicy.validate(listOf(wander), listOf(other)) }
        assertThrows(IllegalArgumentException::class.java) { WanderCalendarPolicy.validate(listOf(other), listOf(wander)) }
        assertThrows(IllegalArgumentException::class.java) { PrivateTimePolicy.validateCapacity(listOf(wander, other)) }
        wander.put("reservation_source", "calendar")
        PrivateTimePolicy.validateCapacity(listOf(wander, other))
        assertThrows(IllegalArgumentException::class.java) { PrivateTimePolicy.validateCapacity(listOf(wander, other), changed = wander) }
    }

    @Test fun expiryDistinguishesFinishedMissedFailedAndExplicitlyStopped() {
        val at = 30 * 60_000L
        val active = slot(0, 30, "working").put("activity", "wander").put("started", true).put("progress", "想法")
        assertTrue(PrivateTimePolicy.runningWander(active, at - 1))
        assertFalse(PrivateTimePolicy.runningWander(active, at))
        WanderCalendarPolicy.finish(active, at - 1, "completed")
        assertEquals("working", active.getString("status"))
        WanderCalendarPolicy.finish(active, at, "expired")
        assertEquals("completed", active.getString("status"))
        assertEquals("想法", active.getString("progress"))
        val missed = slot(0, 30)
        WanderCalendarPolicy.finish(missed, at, "expired")
        assertEquals("cancelled", missed.getString("status"))
        val failed = slot(0, 30).put("started", true)
        WanderCalendarPolicy.finish(failed, at - 1, "failed", "中断")
        WanderCalendarPolicy.finish(failed, at, "expired")
        assertEquals("failed", failed.getString("status"))
        assertEquals("中断", failed.getString("failure"))
        val stopped = slot(0, 30, "cancelled").put("started", true)
        WanderCalendarPolicy.finish(stopped, at, "completed")
        assertEquals("cancelled", stopped.getString("status"))
    }
}
