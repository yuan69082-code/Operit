package com.ai.assistance.operit.core.companion

import kotlinx.coroutines.channels.Channel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import kotlin.math.exp

class RoomMomentTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val now = Instant.parse("2026-12-26T16:03:00Z").toEpochMilli()
    private val records = mutableMapOf<Pair<String, String>, JSONObject>()
    private val episodes = mutableListOf<JSONObject>()
    private val concerns = mutableListOf<JSONObject>()
    private val inspected = mutableListOf<String>()
    private val clock = JSONObject().put("foundation_state", JSONObject().put("paused_elapsed", 60_000L))
    private fun row(kind: String, id: String) = JSONObject().put("id", id).put("storage_kind", kind)
        .put("version", 2).put("owner", "A").put("source_chat", "c").put("parent", "private")
        .put("at", now - 70_000).put("content", JSONObject()).also { records[kind to id] = it }

    private fun view(at: Long = now, enabled: Boolean = true, calendar: Boolean = true) =
        RoomMoment.read("A", "c", at, zone, enabled, calendar, false, { kind, id ->
            check(enabled || kind == "private_time_plan")
            records[kind to id]
        }, { kind, visit ->
            check(enabled)
            for (row in if (kind == "episode") episodes else concerns) {
                inspected += row.getString("id")
                if (!visit(row)) break
            }
        }) { CategoryEvents.timeView(clock, it, at) { null } }

    private fun slot(id: String, at: Long, state: String) = JSONObject().put("id", id)
        .put("start", at).put("end", at + 900_000).put("status", state).put("activity", "review")

    @Test fun midnightAndSimultaneousAppointmentsDoNotOverrideAQuietChoice() {
        val old = slot("a", now - 300_000, "working")
        val today = slot("b", now, "planned")
        row("private_time_plan", "2026-12-26").put("date", "2026-12-26").put("parent", "calendar")
            .put("items", JSONArray().put(old))
        row("private_time_plan", "2026-12-27").put("date", "2026-12-27").put("parent", "calendar")
            .put("items", JSONArray().put(today).put(slot("secret", now, "planned").put("surprise", true))
                .put(slot("paused", now, "paused")).put(slot("next", now + 10_000, "planned"))
                .put(slot("wandering", now, "working").put("activity", "wander")))
        row("rest", "current").getJSONObject("content").put("state", "resting").put("mode", "quiet")
            .put("until", now + 3_000).put("meaning", "不公开的休息原因")
        val moment = view()
        assertEquals(listOf("a", "b"), moment.appointments.map { it.slotId })
        assertEquals(listOf("working", "planned"), moment.appointments.map { it.status })
        assertEquals("quiet", moment.rest?.mode)
        assertFalse(moment.toString().contains("不公开"))
        assertEquals(now + 3_000, moment.nextBoundaryAt)
        val after = view(now + 3_000)
        assertTrue(requireNotNull(after.rest).due)
        assertEquals("resting", after.rest?.state)
        assertEquals(now + 10_000, after.nextBoundaryAt)
        old.put("status", "cancelled")
        assertEquals(listOf("b"), view().appointments.map { it.slotId })
        assertNull(view(enabled = false).rest)
        assertEquals("b", view(enabled = false).appointments.single().slotId)
        assertTrue(view(calendar = false).appointments.isEmpty())
    }

    @Test fun readOnlyAtmosphereCarriesReferencesAndPreservesUnknownIntensity() {
        val episode = row("episode", "e").put("paused_elapsed", 0)
        val content = episode.getJSONObject("content").put("category_ref", "foundation:emotion:surprise")
            .put("intensity", 1.0).put("status", "unresolved").put("understanding", "不在房间展示的正文")
        episodes += episode
        val direction = row("direction", "d")
        val index = row("attention_index", "direction:d").put("parent", "long_term:pinned").put("kind", "direction").put("target", "d")
        concerns += index
        val before = episode.toString()
        val result = view()
        assertEquals(before, episode.toString())
        assertEquals(exp(-10.0 / 30), requireNotNull(result.feelings.single().projected), 1e-9)
        assertFalse(result.toString().contains("不在房间"))
        assertEquals("d", result.concerns.single().id)
        content.put("intensity", JSONObject.NULL)
        assertNull(view().feelings.single().projected)
        direction.put("version", 3)
        assertTrue(view().concerns.isEmpty())
        index.put("version", 3)
        assertEquals(3L, view().concerns.single().version)
        content.put("status", "resolved")
        assertTrue(view().feelings.isEmpty())
        content.put("status", "unresolved").put("subject_private_material", true)
        assertTrue(view().feelings.isEmpty())
        content.remove("subject_private_material")
        episode.put("source_chat", "other")
        assertTrue(view().feelings.isEmpty())
        direction.put("owner", "B")
        assertTrue(view().concerns.isEmpty())
        assertTrue(view(enabled = false).feelings.isEmpty())
    }

    @Test fun eightResolvedEpisodesDoNotHideTheNextProcessingOne() {
        fun episode(id: String, status: String) {
            val row = row("episode", id)
            row.getJSONObject("content").put("category_ref", "foundation:emotion:surprise").put("status", status)
            episodes += row
        }
        repeat(8) { episode("old$it", "resolved") }
        episode("ongoing", "processing")
        assertEquals("ongoing", view().feelings.single().reference.id)
        episode("other", "unresolved")
        episodes.last().put("source_chat", "other")
        episode("aside", "processing")
        episodes.last().getJSONObject("content").put("attention", "aside")
        episode("private", "processing")
        episodes.last().put("subject_private_material", true)
        repeat(8) { episode("active$it", "unresolved") }
        val result = view()
        assertEquals(listOf("ongoing") + (0..6).map { "active$it" }, result.feelings.map { it.reference.id })
        assertFalse("active7" in inspected)
    }

    @Test fun staleAttentionHeadsDoNotSpendTheIndependentConcernWindow() {
        repeat(17) { i ->
            row("direction", "d$i").put("version", if (i < 8) 3 else 2)
            concerns += row("attention_index", "index$i").put("kind", "direction").put("target", "d$i")
        }
        val result = view()
        assertEquals((8..15).map { "d$it" }, result.concerns.map { it.id })
        assertFalse("index16" in inspected)
    }

    @Test fun notificationsAreScopedCoalescedAndDoNotReplayClosedRooms() {
        val seen = Channel<Unit>(Channel.CONFLATED)
        RoomLifeChanges.register("A", seen)
        try {
            RoomLifeChanges.committed("internal-state:B", setOf("episode:e"))
            RoomLifeChanges.committed("internal-state:A", setOf("runtime_run:r", "recall_history:e"))
            assertTrue(seen.tryReceive().isFailure)
            val event = JSONObject().put("category_commit", JSONObject().put("id", "f1")
                .put("rows", JSONArray().put(JSONObject().put("storage_kind", "rest"))))
            RoomLifeChanges.document("internal-state:A", null, event)
            RoomLifeChanges.committed("internal-state:A", setOf("private_time_plan:date"))
            assertTrue(seen.tryReceive().isSuccess)
            RoomLifeChanges.document("internal-state:A", event, event)
            assertTrue(seen.tryReceive().isFailure)
        } finally {
            RoomLifeChanges.unregister("A", seen)
        }
        RoomLifeChanges.committed("internal-state:A", setOf("rest:current"))
        assertTrue(seen.tryReceive().isFailure)
        seen.close()
    }
}
