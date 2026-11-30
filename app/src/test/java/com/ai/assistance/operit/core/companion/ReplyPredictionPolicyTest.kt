package com.ai.assistance.operit.core.companion

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class ReplyPredictionPolicyTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private fun at(time: String) = Instant.parse("2026-12-01T${time}:00+08:00").toEpochMilli()
    private fun allowed(windows: String, time: String) = ReplyPredictionPolicy.allowed(windows, at(time), zone)
    @Test fun multipleWindowsUseInclusiveStartAndExclusiveEnd() {
        val windows = "09:00-12:00,14:00-20:00"
        assertTrue(allowed(windows, "09:00"))
        assertFalse(allowed(windows, "12:00"))
        assertFalse(allowed(windows, "13:00"))
        assertTrue(allowed(windows, "19:59"))
        assertFalse(allowed(windows, "20:00"))
    }
    @Test fun midnightWindowAndAllDayAreSupported() {
        assertTrue(allowed("22:00-07:00", "00:15"))
        assertTrue(allowed("22:00-07:00", "22:00"))
        assertFalse(allowed("22:00-07:00", "07:00"))
        assertTrue(allowed("", "12:00"))
    }
    @Test fun invalidWindowIsRejectedBeforeSaving() {
        for (value in listOf("25:00-26:00", "12:00", "09:00-10:00,")) {
            try { ReplyPredictionPolicy.validate(value); fail(value) } catch (_: RuntimeException) { }
        }
    }
}
