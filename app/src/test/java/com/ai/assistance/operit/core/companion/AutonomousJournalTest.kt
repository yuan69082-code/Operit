package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AutonomousJournalTest {
    private lateinit var context: Context
    private lateinit var store: CompanionStore
    private val role = "journal-role"
    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        store = CompanionStore(context)
        store.preferences.edit().putBoolean("autonomous_enabled", true).remove("autonomous_pause_until").commit()
        store.update("autonomous-runtime") { it.put("phase", "waiting") }
    }
    @Test fun failedRequestIsRecordedAndSkippedWithoutAutomaticRetry() = runBlocking {
        var calls = 0
        try {
            AutonomousJournal(context).execute(role, "chat", "activity", "自主学习") {
                calls++; throw IOException("connection reset")
            }
            fail()
        } catch (_: IOException) { }
        assertEquals(1, calls)
        val rows = AutonomousJournal(context).page(role).getJSONArray("items")
        assertEquals(1, rows.length())
        assertEquals("skipped", rows.getJSONObject(0).getString("status"))
        assertTrue(rows.getJSONObject(0).getString("stack").contains("connection reset"))
        val bugs = com.ai.assistance.operit.util.BugNotebook(context).page(role = role, chat = "chat")
        assertEquals(1, bugs.size)
        assertEquals("activity", bugs.single().getString("event"))
    }
    @Test fun missingDecisionIsRejectedAfterCleanupAndDoesNotBlockNextWake(): Unit = runBlocking {
        val journal = AutonomousJournal(context)
        val order = mutableListOf<String>()
        try {
            journal.executeWake(role, "chat", "no-decision", "生活安排") {
                try {
                    AutonomousJournal.responseCompleted(context, "chat")
                    order.add("response")
                    val invalid = WakeReply.parse("<tool_result>已保存</tool_result>") as WakeReply.Invalid
                    AutonomousResponseException(invalid.reason)
                } finally {
                    yield()
                    order.add("released")
                }
            }
            fail("missing decision was accepted")
        } catch (failure: AutonomousResponseException) {
            assertEquals("没有明确的主动消息或安静决定", failure.message)
            order.add("rejected")
        }
        val failed = journal.page(role).getJSONArray("items").getJSONObject(0)
        assertEquals("skipped", failed.getString("status"))
        assertTrue(failed.getBoolean("response_completed"))
        assertEquals("AutonomousResponseException", failed.getString("error_type"))
        journal.executeWake(role, "chat", "next", "生活安排") { order.add("next"); null }
        assertEquals(listOf("response", "released", "rejected", "next"), order)
    }

    @Test fun failedEventDoesNotBlockNextActivity() = runBlocking {
        var calls = 0
        try { AutonomousJournal(context).execute(role, "chat", "bad", "主动唤醒") {
            calls++; throw IOException("offline")
        }; fail() } catch (_: IOException) { }
        assertEquals(1, calls)
        assertTrue(AutonomousRuntimeControl(context).allowed())
        AutonomousJournal(context).execute(role, "chat", "next", "生活安排") { }
        assertEquals("next", AutonomousJournal(context).page(role).getJSONArray("items").getJSONObject(0).getString("activity"))
    }
    @Test fun toolsAreNeverReplayedAndFailureStillHasStepAndStack() = runBlocking {
        var calls = 0
        try { AutonomousJournal(context).execute(role, "chat", "side-effect", "空闲接续") {
            calls++
            AutonomousJournal.progress(context, "chat", "正在调用工具", "send_message")
            throw InternalStateReportStream.ProtocolException(InternalStateReportStream.ErrorCode.INVALID_JSON)
        }; fail() } catch (_: InternalStateReportStream.ProtocolException) { }
        assertEquals(1, calls)
        val row = AutonomousJournal(context).page(role).getJSONArray("items").getJSONObject(0)
        assertEquals("skipped", row.getString("status"))
        assertTrue(row.getJSONArray("steps").toString().contains("send_message"))
        assertTrue(row.getString("error").contains("INVALID_JSON"))
    }
    @Test fun cancellationDoesNotRetryAndLateFailureDoesNotLeakOwnership() = runBlocking {
        var calls = 0
        try { AutonomousJournal(context).execute(role, "chat", "cancelled", "主动唤醒") {
            calls++; throw CancellationException("user arrived")
        }; fail() } catch (_: CancellationException) { }
        assertEquals(1, calls)
        assertEquals("interrupted", AutonomousJournal(context).page(role).getJSONArray("items").getJSONObject(0).getString("status"))
        AutonomousJournal(context).execute(role, "chat", "next", "生活安排") { }
    }
    @Test fun storageFailureAfterModelCompletionDoesNotReplayAdoptedState() = runBlocking {
        var calls = 0
        try { AutonomousJournal(context).execute(role, "chat", "adopted", "生活安排") {
            calls++
            AutonomousJournal.responseCompleted(context, "chat")
            throw IOException("save failed after model completion")
        }; fail() } catch (_: IOException) { }
        assertEquals(1, calls)
        val row = AutonomousJournal(context).page(role).getJSONArray("items").getJSONObject(0)
        assertTrue(row.getBoolean("response_completed"))
        assertEquals("skipped", row.getString("status"))
    }
    @Test fun programmingErrorsDoNotRetryAndHistoryIsPagedNewestFirst() = runBlocking {
        for (i in 1..10) AutonomousJournal(context).execute(role, "chat", "work-$i", "空闲接续") { }
        val first = AutonomousJournal(context).page(role)
        assertEquals(8, first.getJSONArray("items").length())
        assertEquals("work-10", first.getJSONArray("items").getJSONObject(0).getString("activity"))
        val second = AutonomousJournal(context).page(role, first.getInt("next_offset"))
        assertEquals(2, second.getJSONArray("items").length())
        assertTrue(second.isNull("next_offset"))
        assertEquals(0, AutonomousJournal(context).page("another-role").getJSONArray("items").length())
    }
    @Test fun restartMarksInterruptedRunButDoesNotReplayOrLoseError() {
        store.activityWrite(role, "runtime_run", "old-run", "private") {
            JSONObject().put("id", "old-run").put("parent", "private").put("source_chat", "chat").put("activity", "unfinished")
                .put("status", "running").put("tools_touched", true)
        }
        AutonomousRuntimeControl(context).begin(role, "unfinished")
        AutonomousRuntimeControl(context).recover()
        assertTrue(AutonomousRuntimeControl(context).allowed())
        val row = AutonomousJournal(context).page(role).getJSONArray("items").getJSONObject(0)
        assertEquals("interrupted", row.getString("status"))
        SubjectLife.recordFailure(context, role, "测试错误", IllegalStateException("exact reason"))
        assertTrue(SubjectLife.failure(context, role)!!.contains("测试错误"))
        assertEquals("exact reason", CompanionStore(context).activityRead(role, "runtime_failure", "latest")!!.getString("error"))
    }
    @Test fun startupAlsoClosesAnAttemptThatNeverReachedTheExecutionClaim() {
        store.activityWrite(role, "runtime_run", "preparing-run", "private") {
            JSONObject().put("id", "preparing-run").put("parent", "private").put("source_chat", "chat")
                .put("activity", "not-started").put("status", "preparing")
        }
        AutonomousJournal(context).recover(role)
        assertEquals("interrupted", AutonomousJournal(context).page(role).getJSONArray("items").getJSONObject(0).getString("status"))
    }
    @Test fun timeoutReleasesTheRunAndDoesNotRepeatAnUncertainRequest() = runBlocking {
        var calls = 0
        try {
            AutonomousJournal(context).execute(role, "chat", "timeout", "主动唤醒") {
                calls++; withTimeout(10) { delay(1000) }
            }
            fail()
        } catch (_: TimeoutCancellationException) { }
        assertEquals(1, calls)
        assertTrue(AutonomousRuntimeControl(context).allowed())
        assertEquals("skipped", AutonomousJournal(context).page(role).getJSONArray("items").getJSONObject(0).getString("status"))
        AutonomousJournal(context).execute(role, "chat", "after-timeout", "生活安排") { }
    }
}
