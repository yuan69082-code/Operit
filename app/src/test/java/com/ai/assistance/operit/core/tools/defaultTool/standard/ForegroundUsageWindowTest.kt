package com.ai.assistance.operit.core.tools.defaultTool.standard

import android.app.usage.UsageEvents.Event
import com.ai.assistance.operit.core.tools.defaultTool.standard.StandardSystemOperationTools.ForegroundUsageWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundUsageWindowTest {
    @Test
    fun clipsAnOngoingSessionToTheRequestedDay() {
        val hour = 3_600_000L
        val window = ForegroundUsageWindow(4 * hour, 28 * hour)
        window.accept(4 * hour, Event.ACTIVITY_RESUMED, "app", "Main")
        window.accept(28 * hour, Event.ACTIVITY_PAUSED, "app", "Main")

        assertEquals(ForegroundUsageWindow.Usage(24 * hour, 28 * hour), window.finish()["app"])
    }

    @Test
    fun countsOverlappingActivitiesOnceAndKeepsSeparatePackages() {
        val window = ForegroundUsageWindow(100L, 200L)
        window.accept(100L, Event.ACTIVITY_RESUMED, "app", "Main")
        window.accept(110L, Event.ACTIVITY_RESUMED, "app", "Detail")
        window.accept(115L, Event.ACTIVITY_RESUMED, "app", "Detail")
        window.accept(120L, Event.ACTIVITY_PAUSED, "app", "Main")
        window.accept(125L, Event.ACTIVITY_STOPPED, "app", "Main")
        window.accept(130L, Event.ACTIVITY_RESUMED, "other", "Main")
        window.accept(140L, Event.ACTIVITY_PAUSED, "app", "Detail")
        window.accept(160L, Event.ACTIVITY_RESUMED, "app", "Main")
        window.accept(170L, Event.ACTIVITY_STOPPED, "app", "Main")

        val totals = window.finish()
        assertEquals(ForegroundUsageWindow.Usage(50L, 170L), totals["app"])
        assertEquals(ForegroundUsageWindow.Usage(70L, 200L), totals["other"])
    }

    @Test
    fun screenOffAndShutdownEndSessionsWithoutChargingIdleTime() {
        val window = ForegroundUsageWindow(100L, 200L)
        window.accept(100L, Event.ACTIVITY_RESUMED, "app", "Main")
        window.accept(110L, Event.SCREEN_NON_INTERACTIVE, null, null)
        window.accept(115L, Event.ACTIVITY_RESUMED, "app", "Main")
        window.accept(120L, Event.SCREEN_INTERACTIVE, null, null)
        window.accept(130L, Event.ACTIVITY_PAUSED, "other", "Main")
        window.accept(140L, Event.ACTIVITY_RESUMED, "app", "Main")
        window.accept(150L, Event.DEVICE_SHUTDOWN, null, null)
        window.accept(170L, Event.DEVICE_STARTUP, null, null)
        window.accept(190L, Event.ACTIVITY_PAUSED, "third", "Main")

        assertEquals(mapOf("app" to ForegroundUsageWindow.Usage(20L, 150L)), window.finish())
    }

    @Test
    fun onlyFirstPauseCanCloseASessionFromBeforeTheWindow() {
        val window = ForegroundUsageWindow(100L, 200L)
        window.accept(130L, Event.ACTIVITY_PAUSED, "app", "Main")
        window.accept(140L, Event.ACTIVITY_PAUSED, "app", "Main")
        window.accept(160L, Event.ACTIVITY_RESUMED, "app", "Detail")
        window.accept(180L, Event.ACTIVITY_PAUSED, "app", "Detail")
        window.accept(190L, Event.ACTIVITY_PAUSED, "app", "Main")

        assertEquals(ForegroundUsageWindow.Usage(50L, 180L), window.finish()["app"])
    }

    @Test
    fun ignoresEarlierSessionsStopsAndExclusiveEnd() {
        val window = ForegroundUsageWindow(100L, 200L)
        window.accept(20L, Event.ACTIVITY_RESUMED, "app", "Main")
        window.accept(100L, Event.ACTIVITY_PAUSED, "app", "Main")
        window.accept(110L, Event.ACTIVITY_PAUSED, "app", "Main")
        window.accept(140L, Event.ACTIVITY_STOPPED, "other", "Main")
        window.accept(150L, Event.ACTIVITY_PAUSED, "other", "Main")
        window.accept(200L, Event.ACTIVITY_RESUMED, "third", "Main")

        assertTrue(window.finish().isEmpty())
    }
}
