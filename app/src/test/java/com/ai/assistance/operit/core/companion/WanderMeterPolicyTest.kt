package com.ai.assistance.operit.core.companion

import java.time.LocalDate
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WanderMeterPolicyTest {
    private val day = LocalDate.of(2026, 6, 17)
    private val slot = JSONObject().put("id", "evening").put("wander_date", day.toString()).put("start", 1L)
    private var book = JSONObject()

    private fun reserve(
        target: JSONObject = slot, date: LocalDate = day, limit: Int = 0, cost: Double = 0.0,
        priced: Boolean = true, fixed: Double? = null
    ) = WanderMeterPolicy.reserveModel(book, target, date, limit, cost, priced, fixed)

    @Test fun pausedOrRescheduledSessionCannotResetCounters() {
        assertTrue(WanderMeterPolicy.reserveTool(book, slot, 1))
        assertNull(reserve(limit = 1))
        book = JSONObject(book.toString())
        val later = JSONObject(slot.toString()).put("start", 100L)
        val other = JSONObject(slot.toString()).put("id", "next")
        assertTrue(WanderMeterPolicy.reserveTool(book, other, 1))
        assertNull(reserve(target = other, limit = 1))
        repeat(4) {
            assertNotNull(reserve(target = later, limit = 1))
            assertFalse(WanderMeterPolicy.reserveTool(book, later, 1))
        }
        assertNull(reserve(target = later, limit = 2))
        assertTrue(WanderMeterPolicy.reserveTool(book, later, 2))
    }

    @Test fun midnightResetsMoneyButNotTheActiveSession() {
        assertNull(reserve(limit = 1, cost = 1.0))
        WanderMeterPolicy.record(book, day, 1.2)
        val other = JSONObject(slot.toString()).put("id", "next")
        assertNotNull(reserve(target = other, cost = 1.0))
        assertNotNull(reserve(date = day.plusDays(1), limit = 1, cost = 1.0))
        val tomorrow = JSONObject(slot.toString()).put("wander_date", day.plusDays(1).toString())
        assertNull(reserve(target = tomorrow, date = day.plusDays(1), limit = 1, cost = 1.0))
    }

    @Test fun noPriceOrMissingUsageCannotBeCountedAsFree() {
        assertNotNull(reserve(limit = 1, cost = 5.0, priced = false))
        assertNull(reserve(limit = 1, cost = 5.0))
        WanderMeterPolicy.record(book, day, null)
        assertNotNull(reserve(cost = 5.0))
        assertNull(reserve(cost = 0.0, priced = false))
        assertNull(reserve(date = day.plusDays(1), cost = 5.0))
    }

    @Test fun perRequestQuoteCannotExceedRemainderAndExactLimitIsAllowed() {
        WanderMeterPolicy.record(book, day, 0.1)
        assertNotNull(reserve(limit = 1, cost = 0.30, fixed = 0.21))
        assertNull(reserve(limit = 1, cost = 0.30, fixed = 0.20))
        WanderMeterPolicy.record(book, day, 0.2)
        assertNotNull(reserve(cost = 0.30))
    }

    @Test fun zeroLimitsDoNotReinstateTheTwelveToolLimit() {
        repeat(30) {
            assertNull(reserve(priced = false))
            assertTrue(WanderMeterPolicy.reserveTool(book, slot, 0))
        }
    }
}
