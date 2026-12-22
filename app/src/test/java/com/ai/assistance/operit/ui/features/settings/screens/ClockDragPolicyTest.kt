package com.ai.assistance.operit.ui.features.settings.screens

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class ClockDragPolicyTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val date = LocalDate.of(2026, 9, 12)
    private fun at(minute: Int) = date.atStartOfDay(zone).plusMinutes(minute.toLong()).toInstant().toEpochMilli()
    private fun slot(id: String, from: Int, to: Int, author: String = "user", activity: String = "other") =
        JSONObject().put("id", id).put("author", author).put("activity", activity)
            .put("start", at(from)).put("end", at(to)).put("status", "planned")
            .put("_calendar_date", date.toString()).put("_calendar_version", 41)

    private fun day(vararg items: JSONObject) = ClockDay(zone, date, items.toList())

    @Test fun hitUsesThePaintedRadiusAndDetectsShortRoundCaps() {
        val outer = slot("a", 600, 615)
        val inner = slot("b", 600, 615)
        val arcs = day(outer, inner).arcs()
        assertSame(outer, arcs.hit(ClockPoint(610f, .67f))?.item)
        assertSame(inner, arcs.hit(ClockPoint(610f, .55f))?.item)
        assertSame(inner, arcs.hit(ClockPoint(617f, .55f))?.item)
        assertNull(arcs.hit(ClockPoint(610f, .25f)))
        assertNull(arcs.hit(ClockPoint(720f, .67f)))
    }

    @Test fun shortHandlesSeparateAndDoNotRoundWithoutMotion() {
        val d = day(slot("tiny", 602, 603))
        val arc = d.arcs().single()
        val (left, right) = arc.handles(90f)
        assertEquals(180f, right - left, 0f)
        assertEquals(ClockPart.BODY, arc.part(602f, 90f, false))
        assertEquals(ClockPart.START, arc.part(left, 90f, true))
        assertEquals(ClockPart.END, arc.part(right, 90f, true))
        assertEquals(ClockPart.BODY, arc.part(602f, 90f, true))
        assertFalse(d.preview(arc, ClockPart.START, 0f, at(0)).canSubmit)
        assertEquals(at(630), d.preview(arc, ClockPart.END, 26f, at(0)).end)
    }

    @Test fun motionSnapsOnlyTheMovedEdgeAndBodyKeepsExactDuration() {
        val d = day(slot("a", 602, 677))
        val arc = d.arcs().single()
        val move = d.preview(arc, ClockPart.BODY, 24f, at(0))
        assertEquals(at(630), move.start)
        assertEquals(at(705), move.end)
        val left = d.preview(arc, ClockPart.START, -15f, at(0))
        assertEquals(at(585), left.start)
        assertEquals(at(677), left.end)
        val right = d.preview(arc, ClockPart.END, -15f, at(0))
        assertEquals(at(602), right.start)
        assertEquals(at(660), right.end)
        assertFalse(d.preview(arc, ClockPart.END, -90f, at(0)).canSubmit)
        assertFalse(d.preview(arc, ClockPart.BODY, -20f, at(590)).canSubmit)
        assertEquals(at(602), arc.item.getLong("start"))
        assertEquals(at(677), arc.item.getLong("end"))
    }

    @Test fun holdingWithoutMovementPreservesExactMinutesAndCannotCreateAWrite() {
        val d = day(slot("exact", 608, 757))
        val arc = d.arcs().single()
        for (part in ClockPart.entries) {
            val held = d.preview(arc, part, 0f, at(0))
            assertNull(arc.snappedMinute(part, 0f))
            assertEquals(at(608), held.start)
            assertEquals(at(757), held.end)
            assertTrue(runCatching { held.editRequest("occurrence") }.isFailure)
        }
        assertEquals(ClockPart.START, arc.part(608f, 90f, false))
        assertEquals(ClockPart.BODY, arc.part(682f, 90f, false))
        assertEquals(ClockPart.END, arc.part(757f, 90f, false))
    }

    @Test fun suggestionCarriesTheCalendarDateZoneAndBothRanges() {
        val d = day(slot("late", 1350, 1410, author = "assistant"))
        val draft = d.preview(d.arcs().single(), ClockPart.BODY, 30f, at(0))
        val text = draft.suggestion(zone)
        assertTrue(text.contains("2026-09-12"))
        assertTrue(text.contains("Asia/Shanghai"))
        assertTrue(text.contains("22:30 — 23:30"))
        assertTrue(text.contains("23:00 — 24:00"))
        assertTrue(runCatching { draft.editRequest("occurrence") }.isFailure)
    }

    @Test fun matchingVersionAndExplicitScopeAreRequiredForRepeats() {
        val item = slot("a", 600, 660).put("reservation_source", "repeat:abc:1")
        val d = day(item)
        val preview = d.preview(d.arcs().single(), ClockPart.BODY, 30f, at(0))
        assertTrue(preview.needsScope())
        assertTrue(runCatching { preview.editRequest("") }.isFailure)
        for (choice in listOf("occurrence", "following")) {
            val request = preview.editRequest(choice)
            assertEquals(41, request.getInt("expected_version"))
            assertEquals(date.toString(), request.getString("date"))
            assertEquals("a", request.getString("slot_id"))
            assertEquals(choice, request.getString("scope"))
        }
    }

    @Test fun assistantPlanOnlyAllowsSuggestionAndPastOrDeliveredPlansAreLocked() {
        val item = slot("a", 600, 660, author = "assistant")
        val d = day(item)
        val draft = d.preview(d.arcs().single(), ClockPart.END, 45f, at(0))
        assertEquals(ClockAccess.SUGGEST, draft.access)
        assertTrue(draft.canSubmit)
        assertTrue(runCatching { draft.editRequest("occurrence") }.isFailure)
        assertEquals(ClockAccess.READ, clockAccess(item, at(601)))
        item.put("activity", "wander")
        assertEquals(ClockAccess.EDIT, clockAccess(item, at(500)))
        assertEquals(ClockAccess.READ, clockAccess(item, at(660)))
        item.put("activity_ids", JSONArray().put("delivered"))
        assertEquals(ClockAccess.READ, clockAccess(item, at(500)))
        item.put("status", "completed")
        assertEquals(ClockAccess.READ, clockAccess(item, at(620)))
    }

    @Test fun surpriseCanOnlyBeDraggedByItsAuthorOnItsDeviceBeforeStart() {
        val item = slot("gift", 600, 660, "assistant").put("surprise", true).put("locked", true)
        val day = day(item)
        val arc = day.arcs().single()
        assertEquals(ClockAccess.READ, clockAccess(item, at(500)))
        assertFalse(day.preview(arc, ClockPart.BODY, 15f, at(500)).canSubmit)
        item.put("author", "user").put("goal", "hidden-content")
        val move = day.preview(arc, ClockPart.BODY, 15f, at(500))
        assertEquals(ClockAccess.EDIT, move.access)
        assertFalse(move.editRequest("occurrence").toString().contains("hidden-content"))
        assertFalse(day.preview(arc, ClockPart.BODY, 15f, at(600)).canSubmit)
        item.put("_calendar_remote", true)
        assertEquals(ClockAccess.READ, clockAccess(item, at(500)))
    }

    @Test fun ongoingWanderChangesOnlyItsEndAndKeepsExactStartMillis() {
        val item = slot("w", 600, 660, "assistant", "wander").put("status", "working")
            .put("start", at(600) + 2156).put("reservation_source", "repeat:w:1")
        val d = day(item)
        val arc = d.arcs().single()
        for (part in listOf(ClockPart.START, ClockPart.BODY)) assertFalse(d.preview(arc, part, 15f, at(620)).canSubmit)
        assertFalse(d.preview(arc, ClockPart.END, -45f, at(620)).canSubmit)
        val preview = d.preview(arc, ClockPart.END, 30f, at(620))
        assertTrue(preview.canSubmit)
        assertFalse(preview.needsScope())
        assertEquals(at(600) + 2156, preview.editRequest("occurrence").getLong("start"))
        assertTrue(runCatching { preview.editRequest("following") }.isFailure)
    }

    @Test fun fullQuarterConflictsEvenWhenTheOtherTwoEventsDoNotOverlap() {
        val d = day(slot("a", 540, 545), slot("b", 600, 603), slot("c", 609, 610))
        val preview = d.preview(d.arcs().first(), ClockPart.BODY, 60f, at(0))
        assertNotNull(preview.error)
        assertFalse(preview.canSubmit)
        assertTrue(runCatching { preview.editRequest("occurrence") }.isFailure)
        d.items.last().put("status", "cancelled")
        assertTrue(d.preview(d.arcs().first(), ClockPart.BODY, 60f, at(0)).canSubmit)
    }

    @Test fun wanderRequiresFreeTimeIncludingUnmaterializedReservations() {
        val item = slot("w", 540, 570, activity = "wander").put("reservation_source", "calendar")
        val other = slot("a", 600, 660)
        val d = day(item, other)
        assertFalse(d.preview(d.arcs().first(), ClockPart.BODY, 60f, at(0)).canSubmit)
        val projected = day(item).copy(projected = listOf(other))
        assertFalse(projected.preview(projected.arcs().first(), ClockPart.BODY, 60f, at(0)).canSubmit)
        assertTrue(projected.preview(projected.arcs().first(), ClockPart.BODY, 30f, at(0)).canSubmit)
    }

    @Test fun midnightIsAnEndBoundaryAndNeverWrapsToTheOtherSide() {
        assertEquals(10f, clockStep(1435f, 5f), 0f)
        assertEquals(-10f, clockStep(5f, 1435f), 0f)
        val d = day(slot("a", 1380, 1425))
        val arc = d.arcs().single()
        assertEquals(at(1440), d.preview(arc, ClockPart.END, 15f, at(0)).end)
        assertFalse(d.preview(arc, ClockPart.END, 30f, at(0)).canSubmit)
        assertFalse(d.preview(arc, ClockPart.BODY, 30f, at(0)).canSubmit)
        val legacy = day(slot("b", 1380, 1450))
        assertFalse(legacy.preview(legacy.arcs().single(), ClockPart.BODY, -60f, at(0)).canSubmit)
    }

    @Test fun nonexistentAndRepeatedWallTimesAreRejected() {
        val ny = ZoneId.of("America/New_York")
        for ((date, minute) in listOf(LocalDate.of(2026, 3, 8) to 150f, LocalDate.of(2026, 11, 1) to 90f)) {
            val start = date.atStartOfDay(ny).toInstant().toEpochMilli()
            val item = slot("dst", 0, 30).put("start", start).put("end", start + 1800000)
            val d = ClockDay(ny, date, listOf(item))
            assertFalse(d.preview(d.arcs().single(), ClockPart.BODY, minute, start - 1).canSubmit)
        }
    }
}
