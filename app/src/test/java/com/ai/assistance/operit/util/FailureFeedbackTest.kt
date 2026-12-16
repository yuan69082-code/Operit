package com.ai.assistance.operit.util

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.model.ChatHistory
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
class FailureFeedbackTest {
    private lateinit var context: Context
    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("bug-notebook.db")
    }

    private fun record(title: String = "保存失败", role: String = "role", chat: String = "chat", event: String = "operation", now: Long = 10) =
        BugNotebook(context).report("tool", title, "参数格式不符", role, chat, event = event, now = now,
            feedback = true, guidance = "按字段规则修正", repairContext = "private draft")

    @Test fun previewsAndRestartsKeepNoticeUntilSuccessfulDeliveryButDoNotResolveBug() = runBlocking {
        val id = record().getString("id")
        val batch = requireNotNull(FailureFeedback.prepare(context, "role", "chat"))
        repeat(3) { assertEquals(batch, FailureFeedback.prepare(context, "role", "chat")) }
        assertEquals(1, BugNotebook(context).pendingFeedback("role", "chat", false).size)
        FailureFeedback.delivered(context, batch)
        assertNull(FailureFeedback.prepare(context, "role", "chat"))
        assertEquals("open", BugNotebook(context).get(id)!!.getString("status"))
        assertEquals("private draft", BugNotebook(context).get(id)!!.getString("repair_context"))
    }

    @Test fun failureWhileReplyingCannotBeAcknowledgedByAnOlderDelivery() = runBlocking {
        record()
        val first = requireNotNull(FailureFeedback.prepare(context, "role", "chat"))
        record(now = 20)
        FailureFeedback.delivered(context, first)
        val second = requireNotNull(FailureFeedback.prepare(context, "role", "chat"))
        assertEquals(2L, second.receipts.single().revision)
        FailureFeedback.delivered(context, second)
        assertNull(FailureFeedback.prepare(context, "role", "chat"))
    }

    @Test fun scopeIsExactAndRoleWideFailuresOnlyEnterTheirOwnersPrivateChat() = runBlocking {
        val privateChat = ChatHistory(title = "private", messages = emptyList(), characterCardId = "role")
        val groupChat = ChatHistory(title = "group", messages = emptyList(), characterCardId = "role", characterGroupId = "group")
        val history = ChatHistoryManager.getInstance(context)
        history.saveChatHistory(privateChat)
        history.saveChatHistory(groupChat)
        val own = record(chat = privateChat.id).getString("id")
        val wide = record("后台失败", chat = "").getString("id")
        record("其他窗口", chat = "elsewhere")
        record("其他助手", role = "other", chat = privateChat.id)
        record("全局日志", role = "", chat = "")
        assertEquals(setOf(own, wide), FailureFeedback.prepare(context, "role", privateChat.id)!!.receipts.map { it.id }.toSet())
        assertNull(FailureFeedback.prepare(context, "role", groupChat.id))
        assertNull(BugNotebook(context).feedbackDetail(wide, "role", groupChat.id, false))
        assertNull(BugNotebook(context).feedbackDetail(own, "other", privateChat.id, true))
        assertNotNull(BugNotebook(context).feedbackDetail(wide, "role", privateChat.id, true))
    }

    @Test fun largeBacklogIsPagedAndDraftsAndSecretsAreNotInjected() = runBlocking {
        repeat(12) { record("失败$it", now = it.toLong()) }
        val batch = requireNotNull(FailureFeedback.prepare(context, "role", "chat"))
        assertEquals(5, batch.receipts.size)
        assertTrue(batch.text.length < 6000)
        assertFalse(batch.text.contains("private draft"))
        FailureFeedback.delivered(context, batch)
        assertEquals(5, FailureFeedback.prepare(context, "role", "chat")!!.receipts.size)
        val row = BugNotebook(context).report("test", "secret", "bad", "role", "chat", feedback = true,
            guidance = "api_key=private-secret", repairContext = "{\"password\":\"draft-secret\"}")
        assertFalse(row.toString().contains("private-secret"))
        assertFalse(row.toString().contains("draft-secret"))
    }

    @Test fun successfulStateRepairOnlyResolvesNoticesForThatFrame() {
        val book = BugNotebook(context)
        for (rule in listOf("array", "object")) book.report("internal_state_report", rule, rule, "role", "chat", event = "frame", feedback = true)
        book.report("internal_state_report", "older", "older", "role", "chat", event = "older", feedback = true)
        record(event = "frame")
        book.dismissStateFeedback("role", "chat", "frame")
        val repaired = book.page(role = "role", chat = "chat").filter { it.optString("source") == "internal_state_report" }
        assertEquals(2, repaired.count { it.optString("disposition").contains("同轮修正并采用") })
        assertEquals(2, repaired.count { it.getString("event") == "frame" && it.getString("status") == "resolved" })
        assertEquals("open", repaired.single { it.getString("event") == "older" }.getString("status"))
        assertFalse(repaired.single { it.getString("event") == "older" }.optString("disposition").contains("同轮修正"))
        assertEquals(setOf("older", "tool"), book.pendingFeedback("role", "chat", false).map {
            if (it.getString("source") == "tool") "tool" else it.getString("event") }.toSet())
    }

    @Test fun migrationPreservesExistingBugsWithoutFloodingNextTurnWithOldHistory() {
        context.openOrCreateDatabase("bug-notebook.db", Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("CREATE TABLE bugs (id TEXT PRIMARY KEY, role TEXT NOT NULL, chat TEXT NOT NULL, updated INTEGER NOT NULL, status TEXT NOT NULL, data TEXT NOT NULL)")
            db.execSQL("INSERT INTO bugs VALUES (?, ?, ?, ?, ?, ?)", arrayOf("old", "role", "chat", 1, "open",
                JSONObject().put("id", "old").put("role", "role").put("chat", "chat").put("title", "historical").toString()))
            db.version = 1
        }
        val book = BugNotebook(context)
        assertEquals("historical", book.get("old")!!.getString("title"))
        assertTrue(book.pendingFeedback("role", "chat", false).isEmpty())
        record()
        assertEquals(1, book.pendingFeedback("role", "chat", false).size)
    }

    @Test fun unreadableNotebookDoesNotPreventPreparingAChatRequest() = runBlocking {
        val blocked = context.getDatabasePath("bug-notebook.db")
        assertTrue(blocked.mkdirs())
        try { assertNull(FailureFeedback.prepare(context, "role", "chat")) }
        finally { blocked.deleteRecursively() }
    }
}
