package com.ai.assistance.operit.core.workflow

import android.content.Context
import com.ai.assistance.operit.data.model.TriggerNode
import com.ai.assistance.operit.data.model.Workflow
import java.time.Instant
import java.util.TimeZone
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.mock

class WorkflowScheduleTimeTest {
    private val utc = TimeZone.getTimeZone("UTC")
    private val now = Instant.parse("2028-02-28T10:07:00Z").toEpochMilli()
    private val scheduler = WorkflowScheduler(mock(Context::class.java), { now }, { utc })
    private fun scheduled(vararg config: Pair<String, String>) =
        Workflow(id = "synthetic", name = "fixture", nodes = listOf(TriggerNode(id = "clock",
            triggerType = "schedule", triggerConfig = mapOf(*config))))

    @Test fun strictDatesPreserveSupportedFormatsAndRejectRolloverOrTrailingText() {
        for ((source, iso) in mapOf(
            "2028-02-29T09:00:01" to "2028-02-29T09:00:01Z",
            "2028-02-29 09:00:01" to "2028-02-29T09:00:01Z",
            "2028-02-29 09:00" to "2028-02-29T09:00:00Z",
            "2028-02-29" to "2028-02-29T00:00:00Z"
        )) assertEquals(Instant.parse(iso).toEpochMilli(), WorkflowScheduler.parseDateTime(source, utc))
        for (source in listOf("2028-02-30", "2029-02-29", "2028-02-29 junk", "2028-02-29 25:00",
            "2028-02-29T09:00:01x", "2028-02-27")) {
            val bad = scheduled("schedule_type" to "specific_time", "specific_time" to source)
            assertNull(scheduler.getNextExecutionTime(bad))
            assertThrows(IllegalArgumentException::class.java) { scheduler.validateSchedule(bad) }
        }
    }

    @Test fun aShortCronMayRunOnceWhileItsRequestedUnsupportedPeriodReportsAnError() {
        val once = scheduled("schedule_type" to "cron", "cron_expression" to "*/5 * * * *", "repeat" to "false")
        assertEquals(now + 5 * 60_000L, scheduler.getNextExecutionTime(once))
        val repeating = scheduled("schedule_type" to "cron", "cron_expression" to "*/5 * * * *", "repeat" to "true")
        assertThrows(IllegalArgumentException::class.java) { scheduler.validateSchedule(repeating) }
    }

    @Test fun explicitDisableAndMalformedEnabledAreDistinct() {
        val off = scheduled("enabled" to "false", "schedule_type" to "cron", "cron_expression" to "invalid")
        assertFalse(WorkflowScheduler.enabled(off))
        val typo = scheduled("enabled" to "fasle", "schedule_type" to "interval", "interval_ms" to "900000")
        assertThrows(IllegalArgumentException::class.java) { WorkflowScheduler.enabled(typo) }
        val oldInterval = scheduled("schedule_type" to "interval", "interval_ms" to "60000")
        assertEquals(now + 15 * 60_000L, scheduler.getNextExecutionTime(oldInterval))
    }
}
