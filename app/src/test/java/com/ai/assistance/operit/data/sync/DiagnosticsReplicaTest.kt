package com.ai.assistance.operit.data.sync

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.util.BugNotebook
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DiagnosticsReplicaTest {
    @Test fun onlyOwnAndProcessFailuresTravelWithoutAnyRepairDraftOrFeedback(): Unit = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val book = BugNotebook(app)
        val source = DiagnosticsReplica(app, "mine")
        val before = source.generation()
        val mine = book.report("test", "无法发送", "token=private_token", "mine", "chat", feedback = true,
            disposition = "password=private_password", guidance = "private_hint", repairContext = "private_draft")
        val process = book.report("test", "退出", "process failure")
        val other = book.report("test", "别人的", "other", "another", "room")
        val unknown = book.report("test", "未知", "another chat", chat = "room")
        assertTrue(before < source.generation())
        val key = "bug:" + mine.getString("id")
        assertTrue(source.keys().containsAll(listOf(key, "bug:" + process.getString("id"))))
        for (foreign in listOf(other, unknown)) {
            val foreignKey = "bug:" + foreign.getString("id")
            assertFalse(foreignKey in source.keys())
            assertNull(source.read(foreignKey))
            assertTrue(runCatching { source.unpack(foreignKey, foreign) }.isFailure)
        }
        val sent = requireNotNull(source.read(key))
        assertFalse(sent.toString().contains("private_") || sent.has("feedback_pending"))
        val id = "a".repeat(64)
        val newKey = "bug:$id"
        val incoming = JSONObject(sent.toString()).put("id", id).put("feedback_pending", 99)
            .put("repair_context", "not portable")
        source.apply(newKey, null, source.unpack(newKey, incoming))
        assertEquals(0L, requireNotNull(book.get(id)).getLong("feedback_pending"))
        assertEquals("", requireNotNull(book.get(id)).getString("repair_context"))
        assertEquals(1, book.pendingFeedback("mine", "chat", true).size)
        val resolved = JSONObject(sent.toString()).put("status", "resolved").put("resolved_at", System.currentTimeMillis())
        source.apply(key, sent.toString(), source.merge(key, null, sent, resolved).value)
        assertEquals("resolved", requireNotNull(source.read(key)).getString("status"))
        assertEquals("private_draft", requireNotNull(book.get(mine.getString("id"))).getString("repair_context"))
        assertTrue(book.pendingFeedback("mine", "chat", true).isEmpty())
        assertTrue(runCatching { source.apply(key, sent.toString(), sent) }.isFailure)
    }
}
