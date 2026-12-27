package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class CalendarDaylightSavingTest {
    private val spring = LocalDate.parse("2027-03-14")
    private val autumn = LocalDate.parse("2027-11-07")
    private val minute = 60_000L
    private fun at(value: String) = Instant.parse(value).toEpochMilli()
    private fun rule(start: String = "02:45", end: String = "03:15", zone: String = "America/New_York") =
        JSONObject().put("id", "walk").put("revision", 7).put("from", "2011-01-01").put("frequency", "daily")
            .put("zone", zone).put("start", start).put("end", end).put("message", "去散步").put("author", "user")

    @Test fun gapInversionKeepsDurationLocalDateAndIdentity() {
        val r = rule()
        val item = CalendarRepeatPolicy.item(r, spring)
        assertEquals("r-walk-7-2027-03-14", item.getString("id"))
        assertEquals(at("2027-03-14T07:45:00Z"), item.getLong("start"))
        assertEquals(at("2027-03-14T08:15:00Z"), item.getLong("end"))
        val day = PrivateTimePolicy.window(r, spring)
        assertEquals(day, PrivateTimePolicy.upcoming(r, day.start + minute))
        assertEquals(day.end, CalendarRepeatPolicy.end(r, spring))
        assertEquals("02:45", r.getString("start"))
        assertEquals("03:15", r.getString("end"))
        assertEquals(at("2027-03-13T07:45:00Z"), CalendarRepeatPolicy.start(r, spring.minusDays(1)))
        assertEquals(at("2027-03-15T06:45:00Z"), CalendarRepeatPolicy.start(r, spring.plusDays(1)))
        assertEquals(at("2027-03-15T07:15:00Z"), CalendarRepeatPolicy.end(r, spring.plusDays(1)))
    }

    @Test fun zeroGapAndHalfHourTransitionsHaveNoFixedHourAssumption() {
        val collapsed = PrivateTimePolicy.window(rule("02:30", "03:30"), spring)
        assertEquals(60 * minute, collapsed.end - collapsed.start)
        val island = PrivateTimePolicy.window(rule("02:25", "02:35", "Australia/Lord_Howe"), LocalDate.parse("2027-10-03"))
        assertEquals(10 * minute, island.end - island.start)
    }

    @Test fun validEndpointsAndOvernightWindowsKeepTheirOffsets() {
        val r = rule("01:45", "03:15")
        assertEquals(30 * minute, CalendarRepeatPolicy.end(r, spring) - CalendarRepeatPolicy.start(r, spring))
        assertEquals(150 * minute, CalendarRepeatPolicy.end(r, autumn) - CalendarRepeatPolicy.start(r, autumn))
        val overnight = rule("23:00", "07:00")
        val march = PrivateTimePolicy.window(overnight, spring.minusDays(1))
        val november = PrivateTimePolicy.window(overnight, autumn.minusDays(1))
        assertEquals(7 * 60 * minute, march.end - march.start)
        assertEquals(9 * 60 * minute, november.end - november.start)
        assertEquals(november, PrivateTimePolicy.upcoming(overnight, at("2027-11-07T06:15:00Z")))
    }

    @Test fun autumnUsesFirstOccurrenceOnlyAndHonorsPauseAfterRestart() {
        val r = rule("01:10", "01:50")
        val item = CalendarRepeatPolicy.item(r, autumn)
        val start = at("2027-11-07T05:10:00Z")
        assertEquals(start, item.getLong("start"))
        assertEquals(at("2027-11-07T05:50:00Z"), item.getLong("end"))
        val plan = PrivateTimePolicy.plan(rule("00:00", "00:00"), JSONObject().put("date", autumn.toString())
            .put("expected_version", 0).put("items", JSONArray().put(item)), null, start - 1).put("version", 1)
        val id = item.getString("id")
        assertEquals(id, PrivateTimePolicy.due(plan, start)!!.slotId)
        assertNull(PrivateTimePolicy.due(JSONObject(plan.toString()), start + 1))
        PrivateTimePolicy.progress(plan, JSONObject().put("slot_id", id).put("expected_version", 1)
            .put("status", "paused").put("note", "等我决定")) { null }
        assertNull(PrivateTimePolicy.due(JSONObject(plan.toString()), start + 60 * minute))
    }

    @Test fun projectionsUseCorrectedEndAndKeepNeighboringWanderIndependent() {
        val projected = WanderCalendarPolicy.project(spring, listOf(rule()), emptyList()).single()
        val end = projected.getLong("end")
        assertEquals(at("2027-03-14T08:15:00Z"), end)
        val next = JSONObject().put("id", "next").put("start", end).put("end", end + 15 * minute)
            .put("activity", "wander").put("status", "planned")
        WanderCalendarPolicy.validate(listOf(next), listOf(projected))
        next.put("start", end - 1)
        assertThrows(IllegalArgumentException::class.java) { WanderCalendarPolicy.validate(listOf(next), listOf(projected)) }
        assertTrue(WanderCalendarPolicy.project(spring, listOf(rule()), listOf(projected.put("status", "cancelled"))).isEmpty())
    }

    @Test fun skippedLocalDateDoesNotMoveAnExplicitOccurrenceToAnotherDate() {
        val skip = LocalDate.parse("2011-12-30")
        val r = rule("09:00", "10:00", "Pacific/Apia").put("frequency", "dates")
            .put("dates", JSONArray(listOf("2011-12-29", "2011-12-30", "2011-12-31")))
        assertEquals(skip.minusDays(1), CalendarRepeatPolicy.occurrence(r, skip, false))
        assertEquals(skip.plusDays(1), CalendarRepeatPolicy.occurrence(r, skip, true))
        assertTrue(WanderCalendarPolicy.project(skip, listOf(r), emptyList()).isEmpty())
        assertEquals("r-walk-7-2011-12-31", WanderCalendarPolicy.project(skip.plusDays(1), listOf(r), emptyList()).single().getString("id"))
        r.put("dates", JSONArray(listOf("2011-12-30")))
        assertNull(CalendarRepeatPolicy.occurrence(r, skip, true))
        assertNull(CalendarRepeatPolicy.occurrence(r, skip, false))
        val overnight = rule("23:00", "07:00", "Pacific/Apia")
        val active = PrivateTimePolicy.window(overnight, skip.minusDays(1))
        assertEquals(active, PrivateTimePolicy.upcoming(overnight, at("2011-12-30T11:00:00Z")))
        assertEquals(skip.plusDays(1).toString(), PrivateTimePolicy.upcoming(overnight, active.end).date)
    }

    @Test fun absoluteQuarterHoursAreSeparateFromClockLabels() {
        val zone = ZoneId.of("America/New_York")
        assertEquals(92, PrivateTimePolicy.irregularDay(zone, spring)!!.getInt("elapsed_grid_count"))
        assertEquals(100, PrivateTimePolicy.irregularDay(zone, autumn)!!.getInt("elapsed_grid_count"))
        assertNull(PrivateTimePolicy.irregularDay(zone, spring.plusDays(1)))
        assertEquals(0, PrivateTimePolicy.irregularDay(ZoneId.of("Pacific/Apia"), LocalDate.parse("2011-12-30"))!!.getInt("elapsed_grid_count"))
    }

    @Test fun onlyProvenUntouchedOfflineTicketsCanRecover() {
        val r = rule()
        val id = "r-walk-7-2027-03-14"
        val oldEnd = at("2027-03-14T07:15:00Z")
        val item = CalendarRepeatPolicy.item(r, spring).put("author", "user").put("end", oldEnd)
        val ticket = JSONObject().put("id", "$spring:$id").put("slot_id", id).put("date", spring.toString())
            .put("source", "repeat:walk:7").put("version", 1).put("parent", "pending").put("storage_kind", "calendar_recovery")
            .put("item", item).put("attempts", 0).put("ready_at", oldEnd)
        fun corrected(row: JSONObject) = CalendarRepeatPolicy.correctedMissedEnd(row, listOf(r))
        assertEquals(at("2027-03-14T08:15:00Z"), corrected(ticket))
        assertEquals(oldEnd, item.getLong("end"))
        val restored = CalendarRepeatPolicy.item(r, spring).put("author", "user").put("status", "paused")
            .put("reservation_source", "repeat:walk:7").put("notice_keys", JSONArray()).put("pause_reason", "time_expired")
        assertEquals(corrected(ticket), CalendarRepeatPolicy.correctedMissedEnd(ticket, listOf(r), restored))
        assertNull(CalendarRepeatPolicy.correctedMissedEnd(ticket, listOf(r), restored.put("pause_reason", "explicit")))
        restored.put("pause_reason", "time_expired").put("activity_ids", JSONArray(listOf("already-dispatched")))
        assertNull(CalendarRepeatPolicy.correctedMissedEnd(ticket, listOf(r), restored))
        assertNull(corrected(JSONObject(ticket.toString()).put("source", "repeat:walk:6")))
        assertNull(corrected(JSONObject(ticket.toString()).put("active_id", "other")))
        assertNull(corrected(JSONObject(ticket.toString()).put("version", 2)))
        assertNull(corrected(JSONObject(ticket.toString()).put("parent", "paused")))
        assertNull(corrected(JSONObject(ticket.toString()).put("attempts", 1)))
        item.put("start", item.getLong("start") + minute)
        assertNull(corrected(ticket))
        item.put("start", item.getLong("start") - minute).put("activity_ids", JSONArray(listOf("written")))
        assertNull(corrected(ticket))
    }
}
