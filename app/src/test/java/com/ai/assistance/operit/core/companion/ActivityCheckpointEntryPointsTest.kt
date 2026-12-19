package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
import com.ai.assistance.operit.core.tools.*
import com.ai.assistance.operit.data.model.*
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.ui.permissions.PermissionLevel
import com.ai.assistance.operit.util.stream.StreamCollector
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ActivityCheckpointEntryPointsTest {
    @Test fun newFrameUsesOriginalReceiptAndDoesNotReplayTheExecutor(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        for (type in listOf(ChatHistoryManager::class.java, CharacterCardManager::class.java)) {
            type.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        }
        val cards = CharacterCardManager.getInstance(context)
        val role = cards.createCharacterCard(CharacterCard("", "续读"))
        InternalStateStore(context).configure(role, true)
        val window = ChatHistory(title = "进度", messages = emptyList(), characterCardId = role)
        ChatHistoryManager.getInstance(context).saveChatHistory(window)
        val chat = window.id
        com.ai.assistance.operit.data.preferences.initAndroidPermissionPreferences(context)
        val handler = AIToolHandler.getInstance(context)
        handler.registerDefaultTools()
        registerAllTools(handler, context)
        handler.getToolPermissionSystem().saveMasterSwitch(PermissionLevel.ALLOW)
        handler.getToolPermissionSystem().saveToolPermission("sleep", PermissionLevel.ALLOW)
        cards.setToolSelected(role, "builtin", "sleep", true)
        var executed = 0
        handler.registerTool("sleep", executor = { _: AITool ->
            executed++
            ToolResult("sleep", true, StringResultData("本步骤已完成"))
        })
        val life = SubjectLife(context)
        suspend fun runStep(ref: ActivityNotes.Ref): ToolResult {
            val frame = requireNotNull(InnerStructureContext.prepare(context, role, chat, true, wake = true,
                input = "本次核对").internalStateFrame)
            life.recordRequest(ref, frame, 1)
            return ToolExecutionManager.executeInvocations(
                listOf(ToolInvocation(AITool("sleep", emptyList()), "", 0..0)), context, handler,
                handler.getOrCreatePackageManager(), object : StreamCollector<String> {
                    override suspend fun emit(value: String) {}
                }, callerCardId = role, callerChatId = chat, subjectFrame = frame,
                subjectRound = 1, activityId = ref.id
            ).results.single()
        }
        val first = ActivityNotes.begin(context, role, chat, "read", "想核对一处引用")
        val receipt = try {
            life.checkpoint(first, "想核对一处引用", "executing")
            val result = runStep(first)
            assertTrue(result.success)
            life.chooseActivity(role, first.id, "checkpoint", "读到第三节",
                JSONObject().put("motivation", "核对引用").put("next_step", "比较两个版本"), chat)
            life.checkpoint(first, "", "paused", toolsUsed = 4, interruption = "user_message")
            requireNotNull(result.subjectActionId)
        } finally { ActivityNotes.release(first) }
        assertTrue(runCatching {
            life.chooseActivity(role, first.id, "continue", "不同窗口", chat = "different")
        }.isFailure)
        life.chooseActivity(role, first.id, "continue", "接着核对", chat = chat)
        val ticket = requireNotNull(life.next(role, chat, System.currentTimeMillis()))
        assertEquals(first.id, ticket.activity)
        // Simulate a process death before a second provider request can start.
        life.recover(role)
        val interrupted = life.page(role, "life_activity", 0, first.id).getJSONObject("item")
        assertEquals("paused", interrupted.getString("phase"))
        assertEquals("process_recreated", interrupted.getString("last_interruption"))
        life.chooseActivity(role, first.id, "continue", "继续旧计划", chat = chat)
        assertEquals(first.id, life.next(role, chat, System.currentTimeMillis())?.activity)
        val resumed = ActivityNotes.begin(context, role, chat, "resume", "续读", first.id)
        try {
            life.checkpoint(resumed, "续读", "executing")
            val index = life.materials(role, chat).first { it.getString("type") == "life_activity" }
            val summary = JSONObject(index.getString("text"))
            assertEquals("process_recreated", summary.getString("last_interruption"))
            assertEquals("比较两个版本", summary.getString("next_step"))
            assertEquals(receipt, summary.getJSONArray("recent_receipts").getJSONObject(0).getString("action_id"))
            assertTrue(life.materials(role, "different").none { it.getString("type") == "life_activity" })
            assertEquals(receipt, runStep(resumed).subjectActionId)
            assertEquals(1, executed)
            life.chooseActivity(role, first.id, "pause", "想过一阵再读", chat = chat)
            life.checkpoint(resumed, "续读", "completed", toolsUsed = 4)
            assertEquals("paused", life.page(role, "life_activity", 0, first.id).getJSONObject("item").getString("phase"))
        } finally { ActivityNotes.release(resumed) }
    }
}
