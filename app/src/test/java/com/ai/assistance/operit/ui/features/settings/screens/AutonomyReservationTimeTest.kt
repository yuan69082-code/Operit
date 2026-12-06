package com.ai.assistance.operit.ui.features.settings.screens

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class AutonomyReservationTimeTest {
    @Test fun editedWallTimeUsesTheCalendarZoneAndRejectsInvalidOrAmbiguousTimes() {
        val zone = ZoneId.of("Asia/Shanghai")
        assertEquals(LocalDate.of(2026, 12, 7).atTime(9, 30).atZone(zone).toInstant().toEpochMilli(),
            parseAppointmentTime("2026-12-07", "09:30", zone))
        for (value in listOf("24:00", "12:60", "9:30", "09:30:10", "上午九点")) {
            try { parseAppointmentTime("2026-12-07", value, zone); fail("应拒绝 $value") }
            catch (_: IllegalArgumentException) {}
        }
        for ((date, time) in listOf("2026-03-08" to "02:30", "2026-11-01" to "01:30")) {
            try { parseAppointmentTime(date, time, ZoneId.of("America/New_York")); fail("不应静默移动夏令时时间") }
            catch (_: IllegalArgumentException) {}
        }
    }
}
