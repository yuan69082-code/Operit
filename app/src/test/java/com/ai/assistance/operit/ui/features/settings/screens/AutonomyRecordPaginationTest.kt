package com.ai.assistance.operit.ui.features.settings.screens

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class AutonomyRecordPaginationTest {
    @Test fun archiveReadsABoundedBatchEvenWhenThereAreNoMatches() = runBlocking {
        val scanned = mutableListOf<Int>()
        val page = readAutonomyRecordBatch(100, 200, 0) { offset ->
            scanned.add(offset)
            archivePage(offset + 8, record("different-day", 300))
        }
        assertTrue(page.items.isEmpty())
        assertEquals(listOf(0, 8, 16, 24), scanned)
        assertEquals(32, page.nextOffset)
    }

    @Test fun olderArchivePageCanContainNewerOccurrenceAndTheDayEndIsExclusive() = runBlocking {
        val result = readAutonomyRecordBatch(100, 200, 32) { offset ->
            if (offset == 32) archivePage(40, record("old-occurrence", 50))
            else archivePage(null, record("at-start", 100), record("last-minute", 199), record("next-day", 200))
        }
        assertEquals(listOf("at-start", "last-minute"), result.items.map { it.getString("id") })
        assertNull(result.nextOffset)
    }

    @Test fun nonIncreasingArchiveCursorIsRejectedInsteadOfLooping() = runBlocking {
        val failure = runCatching { readAutonomyRecordBatch(100, 200, 8) { archivePage(8) } }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
    }

    @Test fun sectionDateUsesScheduleZoneAndKeepsCrossMidnightEntries() {
        val zone = ZoneId.of("America/New_York")
        val date = LocalDate.parse("2025-11-02")
        val carry = agendaItem("continued", "2025-11-02T02:30:00Z")
        val first = agendaItem("first 1:30", "2025-11-02T05:30:00Z")
        val second = agendaItem("second 1:30", "2025-11-02T06:30:00Z")
        val afternoon = agendaItem("afternoon", "2025-11-02T17:30:00Z")
        val evening = agendaItem("evening", "2025-11-02T23:30:00Z")
        val sections = agendaPeriods(listOf(carry, first, second, afternoon, evening), date, zone)

        assertEquals(AgendaPeriod.entries, sections.keys.toList())
        assertEquals(listOf(carry), sections[AgendaPeriod.CONTINUING])
        assertEquals(listOf(first, second), sections[AgendaPeriod.MORNING])
        assertEquals(listOf(afternoon), sections[AgendaPeriod.AFTERNOON])
        assertEquals(listOf(evening), sections[AgendaPeriod.EVENING])
        assertFalse(first.getLong("start") == second.getLong("start"))
    }

    private fun record(id: String, at: Long) = JSONObject().put("id", id).put("at", at)

    private fun agendaItem(id: String, start: String) =
        JSONObject().put("id", id).put("start", Instant.parse(start).toEpochMilli())

    private fun archivePage(next: Int?, vararg records: JSONObject) =
        JSONObject().put("items", JSONArray(records.toList())).put("next_offset", next ?: JSONObject.NULL)
}
