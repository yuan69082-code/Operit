package com.ai.assistance.operit.core.companion

import kotlin.math.exp
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** The same clock must reach a private detail, a prompt excerpt and an adopted union. */
class EpisodeClockTest {
    private val clock = JSONObject()
    private val data = JSONObject().put("foundation_state", clock)
    private val row = JSONObject().put("id", "e").put("at", 1_000L).put("version", 1).put("storage_kind", "episode")
        .put("content", JSONObject().put("category_ref", "foundation:emotion:surprise")
            .put("intensity", 1.0).put("status", "unresolved"))

    private fun value(at: Long, rule: JSONObject? = null): Double {
        val view = CategoryEvents.timeView(data, row, at) { rule }
        val projected = view.getJSONObject("time_projection")
        assertTrue(projected.getBoolean("not_resolved_by_time"))
        assertEquals("unresolved", view.getJSONObject("content").getString("status"))
        return projected.getDouble("intensity")
    }

    @Test fun surpriseStopsAtDisableAndOldRowsKeepTheirActualAnchor() {
        val original = row.toString()
        val frozen = exp(-10.0 / 30)
        assertEquals(frozen, value(11_000L), 1e-9)
        clock.put("paused_at", 11_000L)
        assertEquals(frozen, value(71_000L), 1e-9)
        assertEquals(frozen, CategoryEvents.requestProjection(CategoryEvents.timeView(data, row, 71_000L))
            .getJSONObject("time_projection").getDouble("intensity"), 1e-9)
        assertEquals(original, row.toString())
    }

    @Test fun customLinearAndExponentialCurvesOnlyAdvanceWhileEnabled() {
        row.put("category_family", "feeling")
        row.getJSONObject("content").put("category_ref", "custom")
        val rule = JSONObject().put("curve", "linear").put("seconds", 20).put("target", 0.0)
        row.put("category_time_rule", rule)
        clock.put("paused_at", 11_000L)
        assertEquals(0.5, value(91_000L), 1e-9)
        rule.put("curve", "exponential")
        assertEquals(exp(-0.5), value(91_000L), 1e-9)
        rule.put("curve", "hold")
        assertEquals(1.0, value(91_000L), 0.0)
        row.getJSONObject("content").put("intensity", JSONObject.NULL)
        assertFalse(CategoryEvents.timeView(data, row, 91_000L).has("time_projection"))
    }

    @Test fun noDoublePauseForUnionAndStaleUnionCannotOverrideAReappraisal() {
        val rule = JSONObject().put("version", 1).put("parent", "pair")
            .put("content", JSONObject().put("curve", "natural").put("member_version", 1)
                .put("anchor_value", 2.0).put("anchor_at", 1_000L).put("paused_elapsed", 0L))
        clock.put("paused_at", 11_000L)
        assertEquals(2.0 * exp(-10.0 / 30), value(71_000L, rule), 1e-9)
        row.put("version", 2)
        assertEquals(exp(-10.0 / 30), value(71_000L, rule), 1e-9)
    }

    @Test fun legacyClockTracksOnlyKnownPausesAcrossRestartAndReappraisal() {
        clock.put("paused_elapsed", 500L)
        // There is no record of whether the first 500 ms occurred before the old appraisal.
        assertEquals(10.0, InnerTemporalEffects.episodeSeconds(data, row, 11_000L), 0.0)
        clock.put("paused_at", 11_000L)
        InnerTemporalEffects.beginEpisodeClock(clock, 71_000L) // upgrade with switch off
        clock.remove("paused_at")
        clock.put("paused_elapsed", 60_500L)
        assertEquals(exp(-10.0 / 30), value(71_000L), 1e-9)
        val next = JSONObject(row.toString()).put("at", 72_000L).put("version", 2)
            .put("paused_elapsed", InnerTemporalEffects.pausedElapsed(data, 72_000L))
        InnerTemporalEffects.beginEpisodeClock(clock, 77_000L)
        clock.put("paused_at", 77_000L)
        assertEquals(5.0, InnerTemporalEffects.episodeSeconds(data, next, 88_000L), 0.0)
        clock.remove("paused_at")
        clock.put("paused_elapsed", 71_500L)
        val restored = JSONObject(data.toString())
        assertEquals(18.0, InnerTemporalEffects.episodeSeconds(restored, row, 90_000L), 0.0)
        assertEquals(7.0, InnerTemporalEffects.episodeSeconds(restored, next, 90_000L), 0.0)
        val view = CategoryEvents.requestProjection(CategoryEvents.timeView(restored, next, 90_000L))
        assertFalse(view.has("paused_elapsed"))
        assertEquals(exp(-7.0 / 30), view.getJSONObject("time_projection").getDouble("intensity"), 1e-9)
        assertEquals(60_500L, next.getLong("paused_elapsed"))
    }

    @Test fun olderPeerAndClockRollbackDoNotInventElapsedTime() {
        InnerTemporalEffects.beginEpisodeClock(clock, 0L)
        clock.put("paused_elapsed", 90_000L)
        row.put("at", 100_000L) // a later appraisal from a phone that predates pause counters
        assertEquals(exp(-10.0 / 30), value(110_000L), 1e-9)
        assertEquals(1.0, value(80_000L), 0.0)
        clock.put("paused_at", 110_000L)
        row.put("paused_elapsed", 200_000L) // peer state and category rows may arrive separately
        assertEquals(exp(-10.0 / 30), value(190_000L), 1e-9)
    }

    private fun disable(now: Long) {
        InnerTemporalEffects.beginEpisodeClock(clock, now)
        clock.put("paused_at", now)
    }

    private fun enable(now: Long) {
        InnerTemporalEffects.beginEpisodeClock(clock, now)
        clock.put("paused_elapsed", clock.optLong("paused_elapsed") + (now - clock.getLong("paused_at")).coerceAtLeast(0))
        clock.remove("paused_at")
    }

    @Test fun laterOldPhoneEpisodeKeepsItsAgeAcrossRepeatedResumes() {
        disable(1_000); enable(91_000)
        row.put("at", 100_000L)
        disable(110_000)
        val prior = value(170_000)
        enable(170_000)
        assertEquals(exp(-10.0 / 30), prior, 1e-9)
        assertEquals(prior, value(170_000), 1e-9)
        disable(185_000); enable(205_000)
        val restored = JSONObject(data.toString())
        fun age(at: Long) = InnerTemporalEffects.episodeSeconds(restored, JSONObject(row.toString()).put("at", at), 206_000)
        assertEquals(26.0, age(100_000), 0.0)
        assertEquals(16.0, age(150_000), 0.0) // arrived during the previous pause
        assertEquals(8.0, age(178_000), 0.0)
        assertEquals(1.0, age(201_000), 0.0)
        assertFalse(row.has("paused_elapsed"))
    }

    @Test fun oldCountersExcludeOnlyTheProvableOverlapAndBoundClockStorage() {
        InnerTemporalEffects.beginEpisodeClock(clock, 1_000)
        clock.put("paused_elapsed", 60_000L)
        row.put("at", 11_000L)
        // At most 10 s of these 60 s can predate the episode. The exact intervals were not saved.
        assertEquals(10.0, InnerTemporalEffects.episodeSeconds(data, row, 71_000L), 0.0)
        repeat(200) { index ->
            val start = 100_000L + index * 2_000
            disable(start); enable(start + 1_000)
        }
        val origin = clock.getJSONObject(InnerTemporalEffects.EPISODE_CLOCK)
        assertTrue(origin.getJSONArray("spans").length() <= 128)
        assertEquals(260_000L, clock.getLong("paused_elapsed"))
        assertEquals(1.5, InnerTemporalEffects.episodeSeconds(data, row.put("at", 497_500L), 500_000L), 0.0)
    }

    @Test fun restAloneDoesNotPauseOrResolveAnEpisode() {
        data.put("category_commit", JSONObject().put("rows", org.json.JSONArray()
            .put(JSONObject().put("id", "current").put("storage_kind", "rest")
                .put("content", JSONObject().put("state", "resting")))))
        assertEquals(exp(-70.0 / 30), value(71_000L), 1e-9)
        row.getJSONObject("content").put("category_ref", "foundation:sentiment:love")
        assertFalse(CategoryEvents.timeView(data, row, 71_000L).has("time_projection"))
    }
}
