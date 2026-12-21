package com.ai.assistance.operit.core.companion

import android.app.Application
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AutonomousChoiceMaterialsTest {
    private val role = "one"
    private val now = 1_800_000_000_000L
    private fun payload() = JSONObject().put("frame_id", "f").put("inner_structure", JSONObject())
        .put("category_events", JSONObject()).put("unions", JSONObject()).put("retrieved_materials", JSONArray())
        .put("thoughts", JSONArray()).put("candidates", JSONArray())

    private fun choose(data: JSONObject, recent: List<String> = emptyList(), queue: List<JSONObject> = emptyList(),
                       goal: String? = null, current: (String, String) -> JSONObject? = { _, _ -> null }) =
        AutonomousChoiceMaterials.Opportunity(goal).also {
            AutonomousChoiceMaterials.choose(it, role, data, now, recent, queue, current)
        }

    private fun frame(data: JSONObject): InternalStateFrame {
        val decisions = JSONArray()
        val material = SubjectMaterialBudget.select(data, 2048, decisions)
        return InternalStateFrame("f", role, "chat", 0, now, emptySet(), emptyMap(), 0,
            materialText = material.toString(), materialDecisions = (0 until decisions.length()).map { decisions.getJSONObject(it).toString() })
    }

    @Test fun onlyFreeStartsCanOfferOpenChoicesAndTimedExplorationsKeepTheirGoal() {
        val idle = JSONObject().put("reservation_source", "idle").put("activity", "other").put("id", "idle:ticket")
            .put("author", "assistant").put("start", now).put("end", now + 60_000).put("status", "planned")
            .put("goal", "留点空闲")
        fun opportunity(trigger: String = "free:date:idle:ticket:start", slot: JSONObject? = idle,
                        busy: Boolean = false, resume: Boolean = false) =
            AutonomousChoiceMaterials.opportunity(trigger, slot, null, resume, busy, now)
        assertNull(requireNotNull(opportunity()).goal)
        assertNotNull(opportunity("idle:ticket", null))
        assertNotNull(opportunity("daily-plan:date", null))
        val wander = JSONObject(idle.toString()).put("activity", "wander").put("author", "user")
        assertNull(requireNotNull(opportunity(slot = wander)).goal)
        assertNull(opportunity(slot = wander, busy = true))
        assertNull(opportunity(slot = JSONObject(wander.toString()).put("status", "paused")))
        assertNull(opportunity(slot = JSONObject(wander.toString()).put("end", now)))
        assertNull(opportunity("free:date:idle:ticket:check:1"))
        assertNull(opportunity("contact:ticket", null))
        assertNull(opportunity(busy = true))
        assertNull(opportunity(resume = true))
        assertNull(opportunity(slot = JSONObject(idle.toString()).put("activity", "sleep")))
        assertNull(opportunity(slot = JSONObject(idle.toString()).put("status", "paused")))
        assertNull(opportunity(slot = JSONObject(idle.toString()).put("end", now)))
        assertNull(opportunity(slot = JSONObject(idle.toString()).put("author", "user")))
        val named = JSONObject(idle.toString()).put("activity", "explore").put("goal", "比较旋律的重音")
        assertEquals("比较旋律的重音", opportunity(slot = named)?.goal)
        assertEquals("留点空闲", opportunity(slot = JSONObject(idle.toString()).put("id", "later"))?.goal)
    }

    private fun task() = JSONObject().put("id", "task").put("action", "todo").put("available", true)
        .put("subject_private_material", true).put("status", "open").put("title", "比较旋律").put("next", "比较速度")

    @Test fun progressChangesTheNextChoiceAndOnlyDeliveredRowsEnterTheHistory() {
        fun withTask(t: JSONObject) = payload().put("candidates", JSONArray().put(t))
        val data = withTask(task())
        val offer = choose(data)
        assertNull(offer.shown)
        val sent = frame(data)
        offer.delivered(sent.copy(id = "other"))
        offer.delivered(sent.copy(materialDecisions = emptyList()))
        assertNull(offer.shown)
        offer.delivered(sent)
        val shown = listOf(requireNotNull(offer.shown))
        val repeated = withTask(task().put("score", 100))
        choose(repeated, shown)
        assertFalse(repeated.toString().contains(AutonomousChoiceMaterials.REASON))
        val changed = withTask(task().put("conclusion", "速度一样").put("next", "改听重音"))
        val updated = choose(changed, shown)
        updated.delivered(frame(changed))
        assertNotEquals(shown.single(), requireNotNull(updated.shown))
        val tooLarge = withTask(task().put("title", "旋律".repeat(4000)))
        val omitted = choose(tooLarge)
        omitted.delivered(frame(tooLarge))
        assertNull(omitted.shown)
    }

    @Test fun restingBlockedPendingAndForeignRowsStayOutAndOnlyDueLeadsCompete() {
        for (status in listOf("paused", "done", "archived", "waiting_evidence", "waiting_effect"))
            assertFalse(AutonomousChoiceMaterials.availableTask(task().put("status", status), role))
        for (field in listOf("needs_decision", "blocker", "assignee"))
            assertFalse(AutonomousChoiceMaterials.availableTask(task().put(field, "other"), role))
        assertFalse(AutonomousChoiceMaterials.availableTask(task().put("dispatch_state", "pending"), role))
        assertFalse(AutonomousChoiceMaterials.availableTask(task().put("dispatch", JSONObject().put("state", "running")), role))
        assertFalse(AutonomousChoiceMaterials.availableTask(task().put("blocked", true), role))
        fun thought(id: String) = JSONObject().put("owner", role).put("id", id).put("state", "sink").put("surface_at", now)
            .put("source", "assistant_chat_capture").put("interest_kind", "question").put("text", "为什么最近不想分享？")
        val due = thought("due")
        val data = payload().put("thoughts", JSONArray().put(thought("future").put("surface_at", now + 1))
            .put(thought("dropped").put("state", "drop")).put(thought("other").put("owner", "other")).put(due))
        val offer = choose(data)
        assertEquals("CONTINUE", due.getString("choice_kind"))
        assertEquals("sink", due.getString("state"))
        offer.delivered(frame(data))
        assertNotNull(offer.shown)
    }

    @Test fun newInterestsCanSurfaceWithoutWorkAndNeedNotWaitForTheBoardToEmpty() {
        fun title(id: String) = JSONObject().put("owner", role).put("id", id).put("state", "queued").put("expires", now + 1)
            .put("title", "旋律为什么动听").put("body", "正文不应出现")
        val entries = listOf(title("expired").put("expires", now), title("foreign").put("owner", "other"), title("q"))
        val data = payload()
        val offer = choose(data, queue = entries)
        val row = data.getJSONArray("retrieved_materials").getJSONObject(0)
        assertEquals("q", row.getJSONObject("locator").getString("id"))
        assertEquals("DISCOVER", row.getString("choice_kind"))
        assertFalse(row.getBoolean("body_read"))
        assertFalse(row.toString().contains("正文不应出现"))
        offer.delivered(frame(data))
        assertTrue(requireNotNull(offer.shown).startsWith("DISCOVER:"))
        val busy = payload().put("candidates", JSONArray().put(task()))
        choose(busy, listOf("CONTINUE:old"), entries)
        assertEquals(1, busy.getJSONArray("retrieved_materials").length())
        val unrelated = payload()
        choose(unrelated, queue = entries, goal = "观察潮汐")
        assertEquals(0, unrelated.getJSONArray("retrieved_materials").length())
    }

    @Test fun feedbackLinksTheActualRetryWithoutReplayingItAndRespectsLaterWithdrawal() {
        fun action() = SubjectActions.material(JSONObject().put("id", "a").put("owner", role).put("parent", "private")
            .put("version", 2).put("at", now).put("status", "completed")
            .put("request", JSONObject().put("tool", "companion_reading"))
            .put("receipt", JSONObject().put("text", "找到两段旋律"))
            .put("declaration", JSONObject().put("decision", "比较重音").put("retry_of", "a0")
                .put("intention_refs", JSONArray().put(JSONObject().put("kind", "direction").put("id", "d")))))
        fun feedback() = JSONObject().put("id", "feedback").put("type", "adopted_feedback").put("owner", role)
            .put("text", JSONObject().put("meaning", "下一回换个办法听").put("action_id", "a").toString())
        val first = payload().put("retrieved_materials", JSONArray().put(action()).put(feedback()))
        val direction = JSONObject().put("status", "active")
        val offer = choose(first) { kind, id -> if (kind == "direction" && id == "d") direction else null }
        val check = first.getJSONArray("retrieved_materials").getJSONObject(1).getJSONObject("check_action")
        assertEquals("a", check.getString("id"))
        assertEquals("completed", check.getString("execution"))
        assertEquals("a0", check.getString("retry_of"))
        assertFalse(first.getJSONArray("retrieved_materials").getJSONObject(0).has("choice_kind"))
        offer.delivered(frame(first))
        assertTrue(requireNotNull(offer.shown).startsWith("RESULT:"))
        for (inactive in listOf(JSONObject().put("status", "ended"), JSONObject().put("status", "active").put("review_at", now + 1),
                JSONObject().put("status", "active").put("attention", JSONObject().put("waiting", "等资料")))) {
            val data = payload().put("retrieved_materials", JSONArray().put(action()).put(feedback()))
            choose(data) { _, _ -> inactive }
            assertFalse(data.toString().contains(AutonomousChoiceMaterials.REASON))
        }
    }
}
