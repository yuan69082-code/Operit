package com.ai.assistance.operit.core.companion

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RecentRecallTest {
    private val now = 1_765_000_000_000L
    private fun thought(id: String, text: String, state: String = "sink") =
        JSONObject().put("id", id).put("owner", "self").put("storage_kind", "thought").put("text", text)
            .put("state", state).put("parent", state).put("updated", now - 5000).put("version", 2)
            .put("surface_at", now + 7200000)

    @Test fun relevantThoughtBeyondFirstPageCanEnterWithoutTouchingTheOriginal() {
        val rows = (0 until 32).map { thought("other-$it", "星球旅行与舞台剧") } + thought("match", "黄昏时的旧码头")
        val before = rows.map { it.toString() }
        val result = RecentRecall.select(rows.asSequence(), "旧码头", now, 0, 8)
        assertTrue(result.size <= 8)
        assertEquals("CURRENT_INPUT_RELEVANCE", result.single { it.getString("id") == "match" }.getString("surface_reason"))
        assertEquals(before, rows.map { it.toString() })
    }

    @Test fun aCueCannotOverridePauseReleaseOrRecentDelivery() {
        for (state in listOf("pause", "drop", "now")) {
            val row = thought("past", "旧码头", state).put("surface_at", now - 10)
            assertTrue(RecentRecall.select(sequenceOf(row), "旧码头", now, 0, 8).isEmpty())
        }
        val justSeen = thought("seen", "旧码头").put("last_surface_at", now - 10)
        assertTrue(RecentRecall.select(sequenceOf(justSeen), "旧码头", now, 0, 8).isEmpty())
        val due = thought("due", "旧码头").put("surface_at", now)
        assertEquals("DUE", RecentRecall.select(sequenceOf(due), "", now, 0, 8).single().getString("surface_reason"))
    }

    @Test fun recentConcernCanSurfaceWithoutAnActionButInactiveOneCannot() {
        val head = JSONObject().put("storage_kind", "attention_index").put("id", "experience:trip")
            .put("owner", "self").put("version", 2).put("brief", "我仍在想旧码头的落日")
            .put("status", "active").put("parent", "short_term:rotating").put("at", now - 60000)
            .put("target", "trip").put("kind", "experience")
        assertEquals(1, RecentRecall.select(sequenceOf(head), "落日", now, 0, 1).size)
        head.put("parent", "inactive").put("status", "ended")
        assertTrue(RecentRecall.select(sequenceOf(head), "落日", now, 0, 1).isEmpty())
    }

    @Test fun earlyCueDoesNotConsumeFutureReviewAndDueReceiptDoesNotRepeatForever() {
        val row = thought("same", "旧码头").put("surface_at", now + 120000)
        assertEquals(1, RecentRecall.select(sequenceOf(row), "旧码头", now, 0, 2).size)
        row.put("last_surface_at", now)
        assertEquals("DUE", RecentRecall.select(sequenceOf(row), "", now + 120000, 0, 2).single().getString("surface_reason"))
        row.put("last_surface_at", now + 120000)
        assertTrue(RecentRecall.select(sequenceOf(row), "", now + 86_400_000, 0, 2).isEmpty())
        assertEquals(1, RecentRecall.select(sequenceOf(row), "旧码头", now + 86_400_000, 0, 2).size)
    }

    @Test fun branchRequiresAnObservedPrivateParentRevision() {
        val row = thought("parent", "我还在想这件事")
        val source = JSONObject().put("type", "subject_thought").put("id", "binding").put("owner", "self")
            .put("status", "retrieved").put("text", "我还在想这件事").put("locator", SubjectOrigins.record(row))
        val frame = InternalStateFrame("frame", "self", "solo", 1L, now, emptySet(), emptyMap(), 1,
            materialSources = mapOf("binding" to source.toString()))
        assertEquals("parent", RecentRecall.branch(frame, row).getString("id"))
        assertThrows(IllegalArgumentException::class.java) { RecentRecall.branch(frame.copy(roleId = "other"), row) }
        assertThrows(IllegalArgumentException::class.java) { RecentRecall.branch(frame.copy(materialSources = emptyMap()), row) }
        assertThrows(IllegalArgumentException::class.java) { RecentRecall.branch(frame, row.put("version", 3)) }
    }

    @Test fun relatedDesireCanUseOneExistingSlotWithoutPromotingOtherConcerns() {
        fun head(id: String) = JSONObject().put("storage_kind", "attention_index").put("id", "experience:$id")
            .put("owner", "self").put("version", 2).put("brief", "一件挂心的事")
            .put("status", "active").put("parent", "short_term:rotating")
            .put("episode_ids", org.json.JSONArray().put(id))
        val heads = listOf(head("ordinary"), head("linked"))
        val before = heads.toString()
        val winner = RecentRecall.select(heads.asSequence(), "", now, 0, 1, mapOf("linked" to "DESIRE")).single()
        assertEquals("experience:linked", winner.getString("id"))
        assertEquals("DESIRE", winner.getString("surface_reason"))
        assertTrue(RecentRecall.select(heads.asSequence(), "", now, 0, 0).isEmpty())
        assertEquals(before, heads.toString())
    }
}
