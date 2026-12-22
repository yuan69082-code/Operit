package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.model.ChatHistory
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class LastWakeProgressTest {
    private lateinit var context: Context
    private lateinit var role: String
    private lateinit var chat: String
    private lateinit var store: CompanionStore
    private val exit = 1_800_000_000_000L

    @Before fun setup(): Unit = runBlocking {
        context = RuntimeEnvironment.getApplication()
        CharacterCardManager::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        ChatHistoryManager::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        role = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "测试助手"))
        val window = ChatHistory(title = "私聊", messages = emptyList(), characterCardId = role)
        ChatHistoryManager.getInstance(context).saveChatHistory(window)
        chat = window.id
        AssistantWindowRouter.selected(context, window)
        store = CompanionStore(context)
    }

    private fun entry(id: String, parent: String) = JSONObject().put("id", id).put("parent", parent)
        .put("owner", role).put("source_chat", chat).put("at", exit - 1000)

    private fun wake(id: String, source: String, window: String = chat, at: Long = exit - 1000) {
        store.activityWrite(role, "runtime_run", id, "private") {
            entry(id, "private").put("source_chat", window).put("activity", id).put("source", source)
                .put("at", at).put("updated_at", exit + 100).put("status", "interrupted")
                .put("steps", JSONArray()
                    .put(JSONObject().put("status", "running").put("detail", "正在核对和保存结果").put("at", exit - 1))
                    .put(JSONObject().put("status", "interrupted").put("detail", "重启后恢复").put("at", exit + 100)))
        }
    }

    private fun describe() = LastWakeProgress.describe(context, role, chat, exit)

    @Test fun skipsRecoveryDiagnosticsNewerWorkAndOtherWindowsAcrossPages() {
        assertTrue(describe().contains("进度未知"))
        wake("source", "书房活动")
        repeat(9) { wake("excluded-$it", "退出恢复") }
        wake("diagnostic", "读取失败", "")
        wake("other", "另一个窗口", "other-chat")
        wake("later", "启动后的活动", at = exit + 10)
        val text = describe()
        assertTrue(text, text.contains("书房活动"))
        assertFalse(listOf("退出恢复", "读取失败", "另一个窗口", "启动后的活动").any { it in text })
        AssistantWindowRouter.selected(context, role, "other-chat")
        assertTrue(describe().contains("进度未知"))
    }

    @Test fun distinguishesSavedCalendarProgressFromUnfinishedTurnWithoutCopyingToolData() {
        wake("review", "生活安排")
        val date = "2026-12-22"
        store.activityWrite(role, "activity", "review", "private") {
            entry("review", "private").put("storage_kind", "activity").put("trigger", "wake:free:$date:slot:start").put("source", "隐私原文")
        }
        store.activityWrite(role, "private_time_plan", date, "calendar") {
            entry(date, "calendar").put("date", date).put("items", JSONArray().put(JSONObject()
                .put("id", "slot").put("goal", "整理资料").put("status", "completed").put("progress", "四组已归档")))
        }
        store.activityWrite(role, "life_activity", "review", "executing") {
            entry("review", "executing").put("phase", "executing").put("event", "隐私原文").apply {
                ActivityCheckpoint.bind(this, "step", "tool")
                ActivityCheckpoint.bind(this, "missing", "unconfirmed")
            }
        }
        store.actionWrite(role, "tool") {
            entry("tool", "private").put("version", 1).put("activity_id", "review").put("activity_step", "step")
                .put("request", JSONObject().put("tool", "companion_library").put("parameters", JSONArray().put(JSONObject().put("name", "query").put("value", "隐私参数"))))
                .put("status", "completed").put("receipt", JSONObject().put("text", "隐私回执").put("success", true))
                .put("finished_at", exit - 10)
        }
        val text = describe()
        for (field in listOf("整理资料", "四组已归档", "已保存为完成", "未确认收尾", "核对和保存", "companion_library成功",
            "结果未确认", "不可重放")) assertTrue(text, field in text)
        assertFalse("隐私" in text)
    }

    @Test fun dreamDetailsStayInTheDreamArchive() {
        wake("dream", "梦境")
        store.activityWrite(role, "life_activity", "dream", "executing") {
            entry("dream", "executing").put("progress_note", "梦里原文")
        }
        val text = describe()
        assertTrue("梦境" in text)
        assertFalse("梦里原文" in text)
    }
}
