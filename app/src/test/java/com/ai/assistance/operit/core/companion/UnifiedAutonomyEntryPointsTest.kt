package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.model.ChatHistory
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.services.ChatServiceCore
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Exercise real tool adapters, calendar storage, prediction tickets and runtime failure handling. */
@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class UnifiedAutonomyEntryPointsTest {
    private lateinit var context: Context
    private lateinit var role: String
    private lateinit var chat: String
    private lateinit var time: PrivateTime

    @Before fun setup(): Unit = runBlocking {
        context = RuntimeEnvironment.getApplication()
        role = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "统一日程测试"))
        InternalStateStore(context).configure(role, true)
        val window = ChatHistory(title = "日程", messages = emptyList(), characterCardId = role)
        ChatHistoryManager.getInstance(context).saveChatHistory(window)
        chat = window.id
        AssistantWindowRouter.selected(context, role, chat)
        time = PrivateTime(context)
        time.configure(role, JSONObject().put("expected_version", 0).put("enabled", true)
            .put("start", "00:00").put("end", "00:00").put("zone", "Asia/Shanghai"))
        CompanionTools.register(AIToolHandler.getInstance(context), context)
    }

    private fun invoke(name: String, vararg params: Pair<String, String>): JSONObject {
        val values = params.toMap() + mapOf("__operit_package_chat_id" to chat, "__operit_package_caller_card_id" to role)
        val result = AIToolHandler.getInstance(context).executeTool(AITool(name, values.map { ToolParameter(it.key, it.value) }))
        assertTrue(result.error, result.success)
        return JSONObject(result.result.toString())
    }

    private fun events(vararg fields: Pair<String, String>) =
        runBlocking(com.ai.assistance.operit.data.preferences.AssistantScope.executionContext(role)) {
            val handler = AIToolHandler.getInstance(context)
            com.ai.assistance.operit.core.group.GroupTools.register(handler, context)
            handler.executeTool(AITool("group_chat", listOf(ToolParameter("action", "events"),
                ToolParameter("__operit_package_chat_id", chat)) + fields.map { ToolParameter(it.first, it.second) }))
        }

    @Test fun diaryLookupAcceptsOmittedOrBlankFiltersButNeverRelaxesOwnership() {
        val all = events()
        assertTrue(all.error, all.success)
        val blanks = events("status" to " \t", "offset" to "", "from" to "", "end" to "", "chat_id" to "")
        assertTrue(blanks.error, blanks.success)
        assertEquals(all.result.toString(), blanks.result.toString())
        for (status in listOf("悬着", "已结束")) assertTrue(events("status" to status, "chat_id" to chat).success)
        for (bad in listOf(events("status" to "open"), events("offset" to "x"),
            events("from" to "120", "end" to "100"))) {
            assertFalse(bad.success)
            assertTrue(bad.error, bad.mayCorrectInput)
        }
        val denied = events("chat_id" to "not-my-window")
        assertFalse(denied.success)
        assertFalse(denied.mayCorrectInput)
    }

    @Test fun companionReadsCanCorrectMissingLocatorsWithoutRetryingAnUnknownWrite() {
        for ((name, action, param) in listOf(
            Triple("companion_diary", "get", ToolParameter("id", "")),
            Triple("companion_life", "free_status", ToolParameter("details", "{")),
            Triple("companion_life", "free_status", ToolParameter("details", "{\"date\":\"bad\"}")),
            Triple("companion_internal_state", "get", ToolParameter("section", "activity_part")),
            Triple("companion_todo", "list", ToolParameter("offset", "x")),
            Triple("companion_library", "search", ToolParameter("query", ""))
        )) {
            val result = AIToolHandler.getInstance(context).executeTool(AITool(name, listOf(
                ToolParameter("action", action), param, ToolParameter("__operit_package_chat_id", chat),
                ToolParameter("__operit_package_caller_card_id", role))))
            assertFalse(result.success)
            assertTrue("$name ${result.error}", result.mayCorrectInput)
            assertFalse(result.copy(executionStatus = "unknown").mayCorrectInput)
        }
    }

    private fun claim(at: Long): SubjectLife.Work = requireNotNull(time.next(role, chat, at) { id, text ->
        SubjectLife.Work(role, chat, id, text)
    })

    @Test fun disabledAndExhaustedLegacyExplorationDoesNotBlockCalendarSchedulingOrDelivery() {
        val store = CompanionStore(context)
        store.update("exploration:$role") {
            it.put("enabled", false).put("limit", 1).put("used", 99)
                .put("day", ExplorationPolicy.day(System.currentTimeMillis()))
        }
        val scheduled = invoke("companion_explore", "action" to "schedule", "minutes" to "1", "purpose" to "查看公开资料")
        assertEquals("shared_daily_calendar", scheduled.getString("schedule_scope"))
        assertTrue(scheduled.getBoolean("enabled"))
        val item = scheduled.getJSONArray("items").getJSONObject(0)
        val work = claim(item.getLong("start"))
        assertEquals("explore", time.slot(role, work.id)!!.second.getString("activity"))
        assertTrue(ExplorationStore(context).activities(role).containsAll(setOf("reading", "web", "mcp", "organize")))
        assertFalse(store.read("exploration:$role").getBoolean("enabled"))
        val contact = invoke("companion_schedule", "action" to "set", "minutes" to "45", "purpose" to "醒来看看")
        assertTrue(contact.getBoolean("calendar"))
        assertEquals("shared_daily_calendar", invoke("companion_schedule", "action" to "get").getString("schedule_scope"))
    }

    @Test fun disablingPredictionRemovesRequirementInvalidatesTicketAndKeepsOtherAppointments(): Unit = runBlocking {
        time.reserve(role, System.currentTimeMillis() + 3_600_000, "读完这一页", "explore", id = "keep")
        val calendarBefore = time.status(role, null, false).apply { remove("now") }.toString()
        val prediction = ReplyPrediction(context)
        prediction.configure(role, true, "")
        val ticket = prediction.requestControl(role, chat, true)!!.getString("ticket")
        val scheduled = prediction.predict(role, chat, ticket, 1, "等她回消息")
        val due = scheduled.getLong("at")
        assertNotNull(prediction.next(role, chat, due))
        val pending = prediction.status(role).getString("ticket")
        assertEquals(pending, prediction.requestControl(role, chat, true, pending)!!.getString("ticket"))
        assertNull(prediction.requestControl(role, chat, true, ticket))
        prediction.configure(role, false, "")
        assertFalse(prediction.valid(role, "prediction:$pending"))
        assertNull(prediction.requestControl(role, chat, true))
        assertNull(prediction.requestControl(role, chat, false))
        assertNull(prediction.next(role, chat, due + 60_000))
        val ignored = invoke("companion_schedule", "action" to "predict", "request_id" to pending,
            "minutes" to "1", "purpose" to "关闭前已生成的预测工具调用")
        assertFalse(ignored.getBoolean("prediction_accepted"))
        assertNull(prediction.complete(role, chat, pending, JSONObject().put("reply_prediction", JSONObject()
            .put("request_id", pending).put("minutes", 1).put("purpose", "迟到的旧报告"))))
        assertEquals(0L, prediction.status(role).getLong("at"))
        assertEquals(calendarBefore, time.status(role, null, false).apply { remove("now") }.toString())
        prediction.configure(role, true, "")
        val fresh = prediction.requestControl(role, chat, true)!!.getString("ticket")
        assertNotEquals(pending, fresh)
        try { prediction.predict(role, chat, pending, 1, "旧回复"); fail("旧ticket不可在重新开启后复活") }
        catch (expected: IllegalStateException) { assertTrue(expected.message!!.contains("过期")) }
    }

    @Test fun interruptedPredictionCannotCancelANewerTurnOrAnAlreadySavedCheck(): Unit = runBlocking {
        val prediction = ReplyPrediction(context)
        prediction.configure(role, true, "")
        fun begin() = prediction.requestControl(role, chat, true)!!.getString("ticket")
        val stale = begin()
        val current = begin()
        assertNull(prediction.complete(role, chat, stale, null))
        assertFalse(prediction.finish(role, stale, interrupted = true))
        assertEquals("awaiting_prediction", prediction.status(role).getString("status"))
        assertNull(prediction.complete(role, chat, current, null))
        assertEquals("prediction_interrupted", prediction.status(role).getString("status"))
        val missing = begin()
        assertNotNull(prediction.complete(role, chat, missing, JSONObject()))
        assertEquals("missing_prediction", prediction.status(role).getString("status"))
        val saved = begin()
        val due = prediction.predict(role, chat, saved, 10, "已预约").getLong("at")
        assertNull(prediction.complete(role, chat, saved, null))
        assertEquals(due, prediction.status(role).getLong("at"))
    }

    @Test fun notificationWakeUsesUnifiedAssistantAndStillHonorsCategoryPreference(): Unit = runBlocking {
        val options = CompanionStore(context)
        options.preferences.edit().putBoolean("proactive_enabled", false).remove("target_role").commit()
        val play = CompanionPlayStore(context)
        play.setPreference(role, "coupon_gift", "next")
        val coupon = play.createCoupon(role, "一起看星星", "找一天一起看看夜空", 1)
        play.giftCoupon(role, coupon.getString("id"))
        assertNull(play.claimWake())
        play.setPreference(role, "coupon_gift", "wake")
        val wake = requireNotNull(play.claimWake())
        assertEquals(role, wake.role)
        assertEquals(chat, wake.chat)
        assertEquals(1, wake.ids.size)
        play.finishWake(wake, "handled")
        assertNull(play.claimWake())
    }

    @Test fun roomClearsOnReassignmentEvenWithoutAnInboxPreferenceChange(): Unit = runBlocking {
        val other = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "另一助手"))
        val dao = com.ai.assistance.operit.data.db.AppDatabase.getDatabase(context).chatDao()
        val observed = mutableListOf<String?>()
        withTimeout(10_000L) {
            RoomLife(context).observe(role, chat).take(3).collect { view ->
                observed += view?.role
                when (observed.size) {
                    1 -> dao.setChatOwner(chat, "另一助手", other, null)
                    2 -> dao.setChatOwner(chat, "统一日程测试", role, null)
                }
            }
        }
        assertEquals(listOf(role, null, role), observed)
    }

    @Test fun reassignmentDoesNotTransferOrConsumeAnOldPrivateWake(): Unit = runBlocking {
        val other = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "另一助手"))
        val dao = com.ai.assistance.operit.data.db.AppDatabase.getDatabase(context).chatDao()
        val play = CompanionPlayStore(context)
        play.setPreference(role, "coupon_gift", "wake")
        play.giftCoupon(role, play.createCoupon(role, "一起看星星", "原助手", 1).getString("id"))
        assertEquals(chat, AssistantWindowRouter.wakeChat(context, role))
        dao.setChatOwner(chat, "另一助手", other, null)
        AssistantWindowRouter.selected(context, other, chat)
        assertEquals(chat, AssistantWindowRouter.chat(context, role)) // stale stored selection
        assertEquals(chat, AssistantWindowRouter.wakeChat(context, other))
        assertNull(AssistantWindowRouter.wakeChat(context, role))
        assertNull(play.claimWake())
        dao.setChatOwner(chat, null, role, "now-a-group")
        assertNull(AssistantWindowRouter.wakeChat(context, role))
        assertNull(play.claimWake())
        dao.setChatOwner(chat, "统一日程测试", role, null)
        val restored = requireNotNull(play.claimWake())
        assertEquals(role, restored.role)
        assertEquals(chat, restored.chat)
        play.finishWake(restored, "handled")
        assertNull(play.claimWake())
    }

    @Test fun rejectedCalendarVersionCanBeCorrectedButNeverAppliedImplicitly() {
        val plan = time.reserve(role, System.currentTimeMillis() + 60_000, "阅读", "other", id = "read")
        val date = plan.getString("date")
        val details = JSONObject().put("date", date).put("slot_id", "read").put("status", "paused").put("note", "稍后继续")
        repeat(4) { attempt ->
            if (attempt == 1) details.put("expected_version", plan.getInt("version") + 1)
            if (attempt == 2) details.put("expected_version", plan.getInt("version") + 0.9)
            if (attempt == 3) details.put("expected_version", "invalid")
            val rejected = AIToolHandler.getInstance(context).executeTool(AITool("companion_life", listOf(
                ToolParameter("action", "free_progress"), ToolParameter("details", details.toString()),
                ToolParameter("__operit_package_chat_id", chat), ToolParameter("__operit_package_caller_card_id", role)
            )))
            assertFalse(rejected.success)
            assertTrue(rejected.error, rejected.correctableInput)
            assertTrue(rejected.error.orEmpty().contains("expected_version"))
            assertEquals("planned", time.planItem(role, date, "read")!!.getString("status"))
        }
        val current = invoke("companion_life", "action" to "free_status", "details" to JSONObject().put("date", date).toString())
        details.put("expected_version", current.getJSONObject("plan").getInt("version"))
        invoke("companion_life", "action" to "free_progress", "details" to details.toString())
        assertEquals("paused", time.planItem(role, date, "read")!!.getString("status"))
    }

    @Test fun ordinaryToolFailureKeepsTurnAliveAllowsClosingAndMarksOnlyThisAppointmentFailed() {
        val now = System.currentTimeMillis()
        time.reserve(role, now, "查看资料", "explore", id = "failing")
        val work = claim(now)
        val later = time.reserve(role, now + 3_600_000, "下一件事", "other", id = "later")
        val turnClass = CompanionRuntime::class.java.declaredClasses.single { it.simpleName == "OwnedTurn" }
        val owner = turnClass.declaredConstructors.single { it.parameterCount == 6 }.apply { isAccessible = true }
            .newInstance(mock<ChatServiceCore>(), chat, 123L, role, "wake-test", work.id)
        @Suppress("UNCHECKED_CAST")
        val owners = CompanionRuntime::class.java.getDeclaredField("owned").apply { isAccessible = true }.get(null) as AtomicReference<Any?>
        val decisionField = CompanionRuntime::class.java.getDeclaredField("decision").apply { isAccessible = true }
        val oldDecision = decisionField.get(null)
        val oldOwner = owners.getAndSet(owner)
        val explorationField = CompanionRuntime::class.java.getDeclaredField("resumedExploration").apply { isAccessible = true }
        val oldExploration = explorationField.get(null)
        explorationField.set(null, role to chat)
        val budget = CompanionRuntime::class.java.getDeclaredField("toolBudget").apply { isAccessible = true }.get(null) as CompanionToolBudget
        val oldBudget = budget.used
        budget.reset()
        val decision = Job()
        decisionField.set(null, decision)
        try {
            assertTrue(CompanionRuntime.isExplorationWake(chat))
            assertNull(CompanionRuntime.beforeTool(context, chat, "companion_todo", "get"))
            val missing = AIToolHandler.getInstance(context).executeTool(AITool("companion_todo", listOf(
                ToolParameter("action", "get"), ToolParameter("id", "missing-task"),
                ToolParameter("__operit_package_chat_id", chat), ToolParameter("__operit_package_caller_card_id", role)
            )))
            assertFalse(missing.success)
            assertTrue(missing.error, missing.correctableInput)
            assertFalse(JSONObject(missing.result.toString()).getBoolean("stop_repair"))
            CompanionRuntime.afterTool(context, chat, missing.toolName, false, missing.error.orEmpty(), missing.correctableInput)
            assertNull(CompanionRuntime.beforeTool(context, chat, "companion_todo", "list"))
            assertEquals(2, budget.used)
            assertNull(CompanionRuntime.beforeTool(context, chat, "group_chat", "events"))
            val rejected = events("status" to "open")
            assertTrue(rejected.mayCorrectInput)
            CompanionRuntime.afterTool(context, chat, rejected.toolName, false, rejected.error.orEmpty(), rejected.mayCorrectInput)
            assertNull(CompanionRuntime.beforeTool(context, chat, "group_chat", "events"))
            assertTrue(events("status" to "").success)
            assertNull(CompanionRuntime.beforeTool(context, chat, "companion_diary", "save"))
            assertEquals(5, budget.used)
            assertNull(CompanionRuntime.beforeTool(context, chat, "web_search", "search"))
            ReadingRoom::class.java.getDeclaredMethod("authorizeNetwork", Boolean::class.javaPrimitiveType, String::class.java)
                .apply { isAccessible = true }.invoke(ReadingRoom(context, role), true, chat)
            budget.reset(12)
            CompanionRuntime.afterTool(context, chat, "web_search", false, "网络暂不可用")
            assertTrue("工具报错不能取消最终回复", decision.isActive)
            assertNotNull(CompanionRuntime.beforeTool(context, chat, "companion_diary", "save"))
            assertNotNull(CompanionRuntime.beforeTool(context, chat, "web_search", "search"))
            assertNull(CompanionRuntime.beforeTool(context, chat, "companion_life", "free_progress"))
            assertNull(CompanionRuntime.beforeTool(context, chat, "companion_bug", "report"))
            assertTrue(decision.isActive)
            time.finishAttempt(role, work.id, "failed", "网络暂不可用")
            assertEquals("failed", time.slot(role, work.id)!!.second.getString("status"))
            val next = claim(now + 3_600_000)
            assertEquals("later", time.slot(role, next.id)!!.second.getString("id"))
            // An hour later can be tomorrow in the configured zone. Its day plan need
            // not contain the failed appointment; assert the actual saved identity.
            val laterItems = later.getJSONArray("items")
            assertTrue((0 until laterItems.length()).any { laterItems.getJSONObject(it).getString("id") == "later" })
        } finally {
            owners.set(oldOwner)
            explorationField.set(null, oldExploration)
            budget.reset(oldBudget)
            decisionField.set(null, oldDecision)
            decision.cancel()
            @Suppress("UNCHECKED_CAST")
            val failures = CompanionRuntime::class.java.getDeclaredField("calendarFailures").apply { isAccessible = true }.get(null) as MutableMap<String, String>
            failures.remove(work.id)
        }
    }
}
