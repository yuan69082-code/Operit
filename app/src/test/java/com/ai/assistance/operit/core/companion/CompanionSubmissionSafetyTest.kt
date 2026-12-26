package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.model.ChatHistory
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class CompanionSubmissionSafetyTest {
    private lateinit var context: Context
    private lateinit var role: String
    private lateinit var chat: String

    @Before fun setup(): Unit = runBlocking {
        context = RuntimeEnvironment.getApplication()
        for (type in listOf(ChatHistoryManager::class.java, CharacterCardManager::class.java)) {
            type.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        }
        role = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "工具回执测试"))
        val window = ChatHistory(title = "工具验证", messages = emptyList(), characterCardId = role)
        ChatHistoryManager.getInstance(context).saveChatHistory(window)
        chat = window.id
        InternalStateStore(context).configure(role, true)
        CompanionTools.register(AIToolHandler.getInstance(context), context)
    }

    private fun call(tool: String, action: String, vararg args: Pair<String, String>): ToolResult {
        val parameters = args.toMap() + mapOf("action" to action, "__operit_package_caller_card_id" to role,
            "__operit_package_chat_id" to chat)
        return AIToolHandler.getInstance(context).executeTool(AITool(tool, parameters.map { ToolParameter(it.key, it.value) }))
    }

    private fun ToolResult.json(): JSONObject {
        assertTrue(error, success)
        return JSONObject(result.toString())
    }

    @Test fun moveRetainsLibraryTextAndTagsWhileExplicitEditorClearStillWorks() {
        val args = arrayOf("title" to "游记", "kind" to "knowledge")
        val saved = call("companion_library", "save", *args, "category" to "旧分类", "content" to "完整正文", "tags" to "路途").json()
        val id = saved.getString("id")
        call("companion_library", "save", *args, "id" to id, "category" to "新分类").json()
        val moved = call("companion_library", "get", "id" to id).json()
        assertEquals("新分类", moved.getString("category"))
        assertEquals("完整正文", moved.getString("content"))
        assertEquals("路途", moved.getJSONArray("tags").getString(0))
        val editor = CompanionStore(context).saveEntry("role:$role", id, "游记", "新分类", "knowledge", "", null)
        assertEquals("", editor.getString("content"))
    }

    @Test fun missingOrFractionalWaitMustNotPauseOrReschedule() {
        val control = AutonomousRuntimeControl(context)
        control.configureIdle(role, true, 10, 3)
        val before = control.idleConfig(role).toString()
        for (raw in listOf("""{"note":"稍后"}""", """{"minutes":2.9,"note":"稍后"}""",
            """{"minutes":0,"note":"稍后"}""", """{"minutes":null,"note":null}""")) {
            val rejected = call("companion_life","runtime_wait","details" to raw)
            assertFalse(rejected.success)
            assertTrue(rejected.error, rejected.mayCorrectInput)
            assertEquals(before, control.idleConfig(role).toString())
        }
        val form = call("companion_life","form","operation" to "runtime_wait").json().getJSONObject("template")
        assertFalse(form.isNull("minutes"))
        val paused = call("companion_life","runtime_wait","details" to """{"minutes":null,"note":"明确暂停"}""").json()
        assertTrue(paused.getBoolean("held"))
    }

    @Test fun acknowledgementIsAtomicAndRepeatedAcknowledgementKeepsOriginalReceipt() {
        val life = SubjectLife(context)
        life.buffer(role, chat, "first", "user_message", "已读")
        fun current() = life.page(role, "life_event", 0, "first").getJSONObject("item")
        assertThrows(IllegalArgumentException::class.java) { life.acknowledge(role, listOf("first", "absent")) }
        assertEquals("pending", current().getString("status"))
        life.acknowledge(role, listOf("first"))
        val saved = current()
        assertEquals("handled", saved.getString("status"))
        life.acknowledge(role, listOf("first"))
        assertEquals(saved.getInt("version"), current().getInt("version"))
        assertEquals(saved.getLong("handled_at"), current().getLong("handled_at"))
    }

    @Test fun gearBindsBothReadsAndWritesToTheCorrectEnabledObserver() {
        val store = CompanionStore(context)
        store.preferences.edit().putBoolean("phone_enabled", true).putString("phone_role", role)
            .putBoolean("capabilities_enabled", false).putString("software_role", role).commit()
        assertFalse(call("software_awareness","gear").success)
        assertFalse(call("software_awareness","gear","level" to "tight").success)
        call("phone_awareness","gear","level" to "tight","hours" to "1").json()
        val key = SubjectStateBoundary.scope(role,"attention")
        val before = store.read(key)
        assertTrue(before.getLong("until") > 0)
        val invalid = call("phone_awareness","gear","level" to "normal","hours" to "xyz")
        assertFalse(invalid.success)
        assertTrue(invalid.mayCorrectInput)
        assertEquals(before.toString(), store.read(key).toString())
    }

    @Test fun repeatedEditNeedsAnExplicitScopeBeforeTheToolReportsSuccess() {
        val zone = java.time.ZoneId.of("Asia/Shanghai")
        val day = java.time.LocalDate.now(zone).plusDays(2)
        val at = day.atTime(10, 15).atZone(zone).toInstant().toEpochMilli()
        val time = PrivateTime(context)
        time.configure(role, JSONObject().put("expected_version", 0).put("enabled", true)
            .put("start", "00:00").put("end", "00:00").put("zone", zone.id))
        CalendarRepeats(context).save(role, 0, JSONObject().put("frequency", "daily").put("from", day.toString())
            .put("start", "10:15").put("end", "10:30").put("zone", zone.id).put("message", "共读"), at - 60_000)
        fun plan() = time.status(role, day.toString(), false).getJSONObject("plan")
        val before = plan()
        val slot = before.getJSONArray("items").getJSONObject(0)
        val edit = JSONObject().put("date", day.toString()).put("slot_id", slot.getString("id"))
            .put("expected_version", before.getInt("version")).put("start", at + 3_600_000).put("end", at + 4_500_000)
        val result = call("companion_life", "free_edit", "details" to edit.toString())
        assertFalse(result.success)
        assertTrue(result.error, result.mayCorrectInput)
        val receipt = JSONObject(result.result.toString())
        assertFalse(receipt.getBoolean("saved"))
        assertEquals(listOf("occurrence", "following"), receipt.getJSONArray("choices").let { listOf(it.getString(0), it.getString(1)) })
        assertEquals(before.toString(), plan().toString())
        call("companion_life", "free_edit", "details" to edit.put("scope", "occurrence").toString()).json()
        assertEquals(at + 3_600_000, plan().getJSONArray("items").objects().single { it.optString("status") != "cancelled" }.getLong("start"))
    }

    @Test fun toolHelpDescribesPairedNotesAndAllSupportedMemoryBindings() {
        val notes = call("companion_study", "help").json().getString("guide")
        assertTrue(notes.contains("配对设备"))
        val maintenance = com.ai.assistance.operit.core.memory.DailyMemoryTool.contract().getString("maintenance")
        val kinds = maintenance.substringAfter("state_refs:[{kind:").substringBefore(",id,version").split("|").toSet()
        assertEquals(com.ai.assistance.operit.core.memory.DailyMemoryBindings.kinds, kinds)
    }

    @Test fun formsRequireActualTargetsAndUseExistingVersions() {
        for ((tool, operation) in listOf("companion_todo" to "comment","companion_todo" to "submit",
            "companion_life" to "activity","companion_life" to "dream")) {
            val error = call(tool,"form","operation" to operation)
            assertFalse(error.success)
            assertTrue(error.error,error.mayCorrectInput)
            assertEquals("id", JSONObject(error.result.toString()).getString("field").substringAfterLast('.'))
        }
        val missingDiary = call("companion_diary","form","operation" to "save","id" to "missing")
        assertTrue(missingDiary.error, missingDiary.mayCorrectInput)
        for (op in listOf("free_progress", "free_edit", "free_edit_content", "free_resume")) {
            val missingPlan = call("companion_life","form","operation" to op,"id" to "missing",
                "details" to JSONObject().put("date","2026-01-01").toString())
            assertTrue(missingPlan.error, missingPlan.mayCorrectInput)
            assertTrue(missingPlan.error, missingPlan.error.orEmpty().contains("details.date"))
        }
        val saved = call("companion_todo","save","title" to "新增").json().getJSONObject("saved_item")
        val form = call("companion_todo","form","operation" to "save","id" to saved.getString("id")).json()
        assertEquals(saved.getInt("version"), form.getJSONObject("template").getJSONObject("details").getInt("expected_version"))
        assertTrue(call("companion_schedule","form","operation" to "predict").json().getJSONObject("template").has("request_id"))
        val retired = call("companion_internal_state","deactivate")
        assertTrue(retired.mayCorrectInput)
        assertTrue(retired.error.orEmpty().contains("get section=contract id=legacy"))
    }

    @Test fun blankChapterCannotPublishANewChapterBeforeReturningAnError() {
        val books = StudyStore(context, role)
        val book = books.create("笔记", "writing", "daily", role).getString("id")
        val invalid = call("companion_study","write","id" to book,"details" to """{"title":"一","text":"正文","chapter":""}""")
        assertFalse(invalid.success)
        assertTrue(invalid.mayCorrectInput)
        assertEquals(0, books.book(book).getJSONArray("chapters").length())
        val receipt = call("companion_study","write","id" to book,"details" to """{"title":"一","text":"正文"}""").json()
        val chapters = books.book(book).getJSONArray("chapters")
        assertEquals(1, chapters.length())
        assertEquals(chapters.getJSONObject(0).getString("version"), receipt.getString("version"))
    }
}
