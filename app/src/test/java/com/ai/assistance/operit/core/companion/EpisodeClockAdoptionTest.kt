package com.ai.assistance.operit.core.companion

import kotlin.math.exp
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EpisodeClockAdoptionTest {
    @Test fun aNewAppraisalStartsAtItsOwnClockAndKeepsTheOriginalEvidence() {
        val history = object : InternalStateHistoryAccess {
            override fun definition(id: String, version: Int): JSONObject? = null
            override fun latestContact(chat: String?, at: Long): Long? = null
            override fun contacts(chat: String?, after: Long, until: Long) = emptySequence<Long>()
        }
        val data = InternalStateDocument(JSONObject(), history)
        val clock = JSONObject().put("paused_elapsed", 25_000L)
        data.put("foundation_state", clock)
        data.put("events", JSONArray().put(JSONObject().put("id", "evidence").put("at", 26_000L)
            .put("source", "assistant_reply").put("sequence", 1).put("chat", "chat").put("detail", "合成记录")))
        fun appraise(previous: Int, now: Long): JSONObject {
            val frame = InternalStateFrame("state-frame:$previous", "one", "chat", 0L, now,
                setOf("evidence"), emptyMap(), 1L)
            val action = JSONObject().put("op", "appraise").put("id", "surprise").put("expected_version", previous)
                .put("category_ref", "foundation:emotion:surprise").put("intensity", 1.0)
                .put("importance", "待观察").put("long_term_impact", "尚不清楚").put("attention", "background")
                .put("status", "unresolved").put("basis", "recollection").put("evidence", JSONArray().put("evidence"))
                .put("reason", "重新看待").put("understanding", "感到意外")
            assertTrue(CategoryEvents.apply(data, frame, JSONArray().put(action), now))
            return requireNotNull(CategoryEvents.row(data, "episode", "surprise"))
        }
        val first = appraise(0, 30_000L)
        val original = first.toString()
        InnerTemporalEffects.beginEpisodeClock(clock, 35_000L)
        clock.put("paused_elapsed", 85_000L)
        val revised = appraise(1, 105_000L)
        assertEquals(25_000L, first.getLong("paused_elapsed"))
        assertEquals(85_000L, revised.getLong("paused_elapsed"))
        assertEquals(2, revised.getInt("version"))
        assertEquals(first.getJSONObject("content").getJSONObject("original_sources").toString(),
            revised.getJSONObject("content").getJSONObject("original_sources").toString())
        assertEquals(exp(-20.0 / 30), CategoryEvents.timeView(data, first, 110_000L)
            .getJSONObject("time_projection").getDouble("intensity"), 1e-9)
        assertEquals(exp(-5.0 / 30), CategoryEvents.timeView(data, revised, 110_000L)
            .getJSONObject("time_projection").getDouble("intensity"), 1e-9)
        assertEquals(original, first.toString())
    }
}
