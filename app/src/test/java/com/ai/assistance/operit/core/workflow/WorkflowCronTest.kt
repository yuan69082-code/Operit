package com.ai.assistance.operit.core.workflow

import java.time.Instant
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkflowCronTest {
    private val utc = TimeZone.getTimeZone("UTC")
    private fun ms(timestamp: String) = Instant.parse(timestamp).toEpochMilli()

    private fun assertOccurrence(
        expression: String,
        after: String,
        expected: String,
        intervalMinutes: Long? = null,
        zone: TimeZone = utc,
    ) {
        assertEquals(expression, WorkflowCron.Occurrence(ms(expected), intervalMinutes?.times(60_000L)),
            WorkflowCron.next(expression, ms(after), zone))
    }

    @Test fun allTenUiPresetsProduceAnOccurrenceWithTheRightRepeatPolicy() {
        val after = "2025-04-01T10:07:42.123Z"
        assertOccurrence("0 0 * * *", after, "2025-04-02T00:00:00Z", 1440)
        assertOccurrence("0 9 * * *", after, "2025-04-02T09:00:00Z", 1440)
        assertOccurrence("0 12 * * *", after, "2025-04-01T12:00:00Z", 1440)
        assertOccurrence("0 18 * * *", after, "2025-04-01T18:00:00Z", 1440)
        assertOccurrence("0 */2 * * *", after, "2025-04-01T12:00:00.123Z", 120)
        assertOccurrence("0 */6 * * *", after, "2025-04-01T16:00:00.123Z", 360)
        assertOccurrence("*/15 * * * *", after, "2025-04-01T10:22:00.123Z", 15)
        assertOccurrence("*/30 * * * *", after, "2025-04-01T10:37:00.123Z", 30)
        assertOccurrence("0 0 * * 1", after, "2025-04-07T00:00:00Z")
        assertOccurrence("0 9 * * 1-5", after, "2025-04-02T09:00:00Z")
    }

    @Test fun stepsKeepTheirReleasedAnchorsAndCanCrossAnHourDayOrMonth() {
        assertOccurrence("0 */2 * * *", "2025-01-30T11:18:23.017Z", "2025-01-30T13:00:00.017Z", 120)
        assertOccurrence("*/90 * * * *", "2025-01-31T23:45:59.987Z", "2025-02-01T01:15:00.987Z", 90)
        assertOccurrence("0 */24 * * *", "2025-12-31T23:44:59.001Z", "2026-01-01T23:00:00.001Z", 1440)
        assertOccurrence("  05\t08 * * * ", "2024-02-28T08:05:00Z", "2024-02-29T08:05:00Z", 1440)
    }

    @Test fun exactSlotIsConsumedAndWeekendsAreSkippedAcrossMonthAndYear() {
        assertOccurrence("0 0 * * 1", "2025-01-26T23:59:59.999Z", "2025-01-27T00:00:00Z")
        assertOccurrence("0 0 * * 1", "2025-01-27T00:00:00Z", "2025-02-03T00:00:00Z")
        assertOccurrence("0 9 * * 1-5", "2027-12-31T08:59:59.999Z", "2027-12-31T09:00:00Z")
        assertOccurrence("0 9 * * 1-5", "2027-12-31T09:00:00Z", "2028-01-03T09:00:00Z")
        assertOccurrence("0 9 * * 1-5", "2028-01-03T09:00:00.001Z", "2028-01-04T09:00:00Z")
    }

    @Test fun weekdaysUseDeviceLocalDatesAndAllowBothSundaySpellings() {
        val shanghai = TimeZone.getTimeZone("Asia/Shanghai")
        val beforeMonday = "2025-02-02T15:59:59.999Z"
        assertOccurrence("0 0 * * 1", beforeMonday, "2025-02-02T16:00:00Z", zone = shanghai)
        for (weekday in listOf("0", "7", "7-7", "0-0", "6-7")) {
            assertOccurrence("5 8 * * $weekday", "2025-02-01T23:59:00Z", "2025-02-02T00:05:00Z", zone = shanghai)
        }
    }

    @Test fun wallClockWeekdaysStayAtNineAcrossDaylightSavingChanges() {
        val newYork = TimeZone.getTimeZone("America/New_York")
        assertOccurrence("0 9 * * 1-5", "2025-03-07T14:00:00Z", "2025-03-10T13:00:00Z", zone = newYork)
        assertOccurrence("0 9 * * 1-5", "2025-10-31T13:00:00Z", "2025-11-03T14:00:00Z", zone = newYork)
        assertOccurrence("30 2 * * 0", "2025-03-02T07:30:00Z", "2025-03-16T06:30:00Z", zone = newYork)
    }

    @Test fun malformedUnsupportedAndOverflowingSchedulesDoNotBecomeOtherSchedules() {
        for (expression in listOf("", "0 9 * *", "0 9 * * 1 *", "*/0 * * * *", "0 */0 * * *",
            "*/-1 * * * *", "*/2147483648 * * * *", "0 */bogus * * *", "60 9 * * *", "0 24 * * *",
            "0 9 * * 8", "0 9 * * 5-1", "0 9 * * 1-", "0 9 * * 1-4-5", "0 9 1 * 1", "0 9 * 5 1")) {
            assertNull(expression, WorkflowCron.next(expression, ms("2025-01-01T00:00:00Z"), utc))
        }
        assertNull(WorkflowCron.next("*/15 * * * *", Long.MAX_VALUE - 1, utc))
    }
}
