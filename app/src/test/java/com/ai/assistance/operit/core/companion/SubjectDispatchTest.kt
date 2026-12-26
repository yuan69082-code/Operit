package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.model.ChatHistory
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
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
class SubjectDispatchTest {
    private lateinit var context: Context
    private lateinit var role: String
    private lateinit var chat: String
    private lateinit var store: CompanionStore
    private val life get() = SubjectLife(context)
    private val now = System.currentTimeMillis()

    @Before fun setup(): Unit = runBlocking {
        context = RuntimeEnvironment.getApplication()
        CharacterCardManager::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        ChatHistoryManager::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        role = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "续接测试"))
        InternalStateStore(context).configure(role, true)
        DreamSettings(context).saveTrigger(role, DreamTrigger.SUBJECT)
        val window = ChatHistory(title = "私聊", messages = emptyList(), characterCardId = role)
        ChatHistoryManager.getInstance(context).saveChatHistory(window)
        chat = window.id
        AssistantWindowRouter.selected(context, window)
        store = CompanionStore(context)
    }

    private fun adopt(change: JSONObject) = runBlocking {
        val frame = requireNotNull(InnerStructureContext.prepare(context, role, chat, true, input = "休息安排").internalStateFrame)
        val report = JSONObject().put("frame_id", frame.id).put("updates", JSONArray()).put("create", JSONArray())
            .put("rest", change.put("meaning", "自主决定").put("evidence", JSONArray()))
        InnerStructureContext.submit(context, frame, report)
    }

    private fun sleep(dream: Boolean): String {
        adopt(JSONObject().put("expected_version", 0).put("state", "resting").put("mode", "sleep")
            .put("until", now + 3_600_000L).apply {
                if (dream) put("dream_plan", JSONObject().put("steps", 4).put("theme_mode", "single"))
            })
        return requireNotNull(life.rest(role)).getJSONObject("content").getString("session_id")
    }

    private fun row(kind: String, id: String) = requireNotNull(store.activityRead(role, kind, id))
    private fun next(at: Long = now) = life.next(role, chat, at)
    private fun buffer(id: String) = life.buffer(role, chat, id, "study", "原文-$id")
    private fun calendar() = PrivateTime(context).configure(role, JSONObject().put("expected_version", 0)
        .put("enabled", true).put("zone", "UTC").put("start", "00:00").put("end", "00:00"))

    private fun abortWrite(condition: String, operation: String, block: () -> Unit) {
        val file = File(context.filesDir, "companion/internal-state-history.sqlite")
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("CREATE TRIGGER abort_handoff BEFORE $operation ON category_current WHEN $condition " +
                "BEGIN SELECT RAISE(ABORT,'test interruption'); END")
            try { assertThrows(SQLiteException::class.java) { block() } }
            finally { db.execSQL("DROP TRIGGER abort_handoff") }
        }
    }

    private fun seedRun(id: String, dream: Boolean = false, text: String = "曾领取") =
        store.activityWrite(role, "life_run", id, "technical") {
            JSONObject().put("id", id).put("parent", "technical").put("owner", role).put("source_chat", chat)
                .put("status", "claimed").put("at", now).put("dream", dream).put("text", text)
        }

    @Test fun abortOnSecondEventRollsBackTicketAndFirstEvent() {
        buffer("A")
        buffer("B")
        abortWrite("NEW.kind='life_event' AND NEW.id='B'", "UPDATE") { next() }
        assertNull(store.activityRead(role, "life_run", "event:A"))
        for (id in listOf("A", "B")) assertEquals("pending", row("life_event", id).getString("parent"))
        assertEquals("event:A", next()!!.id)
        for (id in listOf("A", "B")) assertEquals("offered", row("life_event", id).getString("parent"))
    }

    @Test fun ticketWriteFailureDoesNotLoseAnyUnclaimedEvent() {
        buffer("A")
        buffer("B")
        abortWrite("NEW.kind='life_run' AND NEW.id='event:A'", "INSERT") { next() }
        for (id in listOf("A", "B")) assertEquals("pending", row("life_event", id).getString("status"))
        assertEquals("event:A", next()!!.id)
        assertNull(next())
    }

    @Test fun lostTurnDoesNotAcknowledgeOrBlockNewEventsAndTomorrow() {
        calendar()
        repeat(8) { buffer("A$it") }
        assertEquals("event:A0", next()!!.id)
        repeat(2) { life.recover(role) }
        buffer("B")
        val nextDay = now + 86_400_000L
        val work = requireNotNull(next(nextDay))
        assertEquals("event:B", work.id)
        life.finish(work, "completed")
        val date = Instant.ofEpochMilli(nextDay).atZone(ZoneOffset.UTC).toLocalDate()
        assertEquals("daily-plan:$date", next(nextDay)!!.id)
        assertNull(next(nextDay))
        repeat(8) {
            val event = life.page(role, "life_event", 0, "A$it").getJSONObject("item")
            assertEquals("claimed_not_acknowledged", event.getString("status"))
            assertEquals("原文-A$it", event.getString("text"))
            assertFalse(event.has("handled_at") || event.has("delivered_at"))
        }
        life.acknowledge(role, listOf("A0"))
        val handled = row("life_event", "A0").toString()
        life.acknowledge(role, listOf("A0"))
        assertEquals(handled, row("life_event", "A0").toString())
        assertEquals("handled", row("life_event", "A0").getString("status"))
        assertEquals(8L, store.activityCount(role, "life_event", "offered"))
    }

    @Test fun oldOrphanTicketOnlyMovesItsOwnEventAndDoesNotReissueIt() {
        calendar()
        buffer("A")
        seedRun("event:A")
        buffer("B")
        val work = listOfNotNull(next(), next(), next())
        assertEquals("event:B", work.first().id)
        assertEquals(2, work.size)
        assertTrue(work.last().id.startsWith("daily-plan:"))
        assertEquals("claimed_not_acknowledged", row("life_event", "A").getString("status"))
        assertFalse(row("life_event", "A").has("handled_at"))
        assertEquals(1, row("life_run", "event:A").getInt("version"))
    }

    @Test fun unconfirmedEventDoesNotPauseAnIndependentContinuation() {
        buffer("A")
        val event = requireNotNull(next())
        life.finish(event, "failed")
        val ready = store.activityWrite(role, "life_activity", "other", "ready") {
            JSONObject().put("id", "other").put("owner", role).put("source_chat", chat)
                .put("phase", "ready").put("choice", "continue").put("parent", "ready").put("event", "独立活动")
        }
        life.recover(role)
        val work = requireNotNull(next())
        assertEquals("resume:other:${ready.getInt("version")}", work.id)
        assertEquals(1, row("life_activity", "other").getInt("resume_count"))
        assertEquals("claimed_not_acknowledged", row("life_event", "A").getString("status"))
        assertEquals("failed", row("life_run", "event:A").getString("status"))
    }

    @Test fun interruptedWakeRequestIsAtomicAndNeverAcknowledgedBySleep() {
        sleep(false)
        val id = "wake-request:test"
        life.buffer(role, chat, id, "user_wake_request", "醒来请求")
        abortWrite("NEW.kind='life_event' AND NEW.id='$id'", "UPDATE") { next() }
        assertNull(store.activityRead(role, "life_run", id))
        assertEquals(id, next()!!.id)
        assertNull(next())
        assertEquals("claimed_not_acknowledged", row("life_event", id).getString("status"))
        assertEquals("resting", life.rest(role)!!.getJSONObject("content").getString("state"))
    }

    @Test fun oldWakeRequestCannotKeepInterruptingAnOtherwiseQuietSleep() {
        sleep(false)
        val id = "wake-request:orphan"
        life.buffer(role, chat, id, "user_wake_request", "旧请求")
        seedRun(id)
        assertNull(next())
        assertFalse(life.shouldPauseDream(role, now))
        assertEquals("claimed_not_acknowledged", row("life_event", id).getString("status"))
    }

    @Test fun oldWakeRequestDoesNotGetASecondTicketAfterWakingUp() {
        sleep(false)
        buffer("A")
        val id = "wake-request:recovered"
        life.buffer(role, chat, id, "user_wake_request", "已判断过的请求")
        seedRun(id)
        adopt(JSONObject().put("expected_version", 1).put("state", "awake"))
        val delivered = listOfNotNull(next(), next(), next())
        assertEquals(listOf("event:A"), delivered.map { it.id })
        assertFalse(delivered.single().text.contains(id))
        assertEquals("claimed_not_acknowledged", row("life_event", id).getString("status"))
        assertNull(store.activityRead(role, "life_run", "event:$id"))
    }

    @Test fun quietRestKeepsEventsUntilAwake() {
        adopt(JSONObject().put("expected_version", 0).put("state", "resting").put("mode", "quiet"))
        buffer("A")
        repeat(2) { life.recover(role) }
        assertNull(next(now + 86_400_000))
        assertEquals("pending", row("life_event", "A").getString("status"))
        adopt(JSONObject().put("expected_version", 1).put("state", "awake"))
        assertEquals("event:A", next()!!.id)
        assertNull(next())
    }

    @Test fun oneJudgementDoesNotTakeTheNextEventInTheSameRest() {
        adopt(JSONObject().put("expected_version", 0).put("state", "resting").put("mode", "quiet")
            .put("wake_sources", JSONArray().put("study")).put("interruption", "judge"))
        buffer("A")
        val work = requireNotNull(next())
        assertTrue(work.id.startsWith("interrupt:"))
        life.finish(work, "completed")
        buffer("B")
        assertNull(next())
        assertEquals("claimed_not_acknowledged", row("life_event", "A").getString("status"))
        assertEquals("pending", row("life_event", "B").getString("status"))
        adopt(JSONObject().put("expected_version", 1).put("state", "awake"))
        assertEquals("event:B", next()!!.id)
    }

    @Test fun dreamClaimAndZeroStepProcessCommitTogether() {
        val session = sleep(true)
        val id = "dream:$session"
        assertNull(store.activityRead(role, "dream_process", id))
        abortWrite("NEW.kind='dream_process'", "INSERT") { next() }
        assertNull(store.activityRead(role, "life_run", id))
        assertNull(store.activityRead(role, "dream_process", id))
        val first = requireNotNull(next())
        assertEquals(id, first.id)
        val process = row("dream_process", id)
        assertEquals("resume_claimed", process.getString("status"))
        assertEquals(session, process.getString("rest_session"))
        assertEquals(0, process.getInt("next_step"))
        assertFalse(process.has("design") || process.has("ingredients") || DreamContinuation.resumed(process))
        assertNull(next())
        life.recover(role)
        val restored = row("dream_process", id)
        val at = restored.getLong("next_retry_at")
        life.recover(role)
        assertEquals(restored.toString(), row("dream_process", id).toString())
        assertNull(next(at - 1))
        assertEquals(id, next(at)!!.id)
        assertEquals(1, row("dream_process", id).getInt("retry_count"))
        assertNull(next(at))
    }

    @Test fun orphanDreamKeepsItsOriginalPlanAndTicket() {
        val id = "dream:${sleep(true)}"
        val original = JSONObject().put("steps", 2).put("theme_mode", "random")
        seedRun(id, dream = true, text = original.toString())
        assertNull(next())
        val recovered = row("dream_process", id)
        assertEquals(original.toString(), recovered.getJSONObject("plan").toString())
        assertEquals(id, next(recovered.getLong("next_retry_at"))!!.id)
        assertEquals(1, row("life_run", id).getInt("version"))
    }

    private fun saveExchange(first: SubjectLife.Work, end: Boolean) {
        for ((index, actor) in listOf("environment", "subject").withIndex()) {
            val id = "${first.id}:$index"
            store.activityWrite(role, "dream_step", id, first.id) {
                JSONObject().put("id", id).put("owner", role).put("parent", first.id).put("status", "completed")
                    .put("actor", actor).put("text", "已保存的片段$index")
                    .put("outcome", if (end && actor == "subject") "end" else "continue")
            }
        }
    }

    @Test fun secondEpisodeKeepsItsChoiceAndCommittedDesignThroughRecovery() {
        val session = sleep(true)
        val first = requireNotNull(next())
        saveExchange(first, end = false)
        store.activityWrite(role, "dream_process", first.id, "pending") {
            requireNotNull(it).put("status", "completed").put("next_step", 2).put("stopped_at", now - DreamSeries.INTERVAL)
                .put("design", JSONObject().put("interactions", 1)).put("end_reason", "planned_turns_reached")
        }
        life.finish(first, "completed")
        val question = requireNotNull(next()?.question)
        DreamSeries(context).answer(role, question, "CONTINUE", now)
        val second = requireNotNull(next())
        assertEquals("dream:$session:part2", second.id)
        assertEquals("dream:$session", row("dream_process", second.id).getJSONObject("plan").getString("continue_from"))
        val choice = row("life_run", "dream-series:$session").toString()
        life.recover(role)
        assertEquals(second.id, next(row("dream_process", second.id).getLong("next_retry_at"))!!.id)
        store.activityWrite(role, "dream_process", second.id, "pending") {
            requireNotNull(it).put("status", "running").put("next_step", 2)
                .put("design", JSONObject().put("marker", "本次抽签")).put("ingredients", JSONObject().put("marker", "原素材"))
        }
        life.recover(role)
        val retry = next(row("dream_process", second.id).getLong("next_retry_at"))!!
        assertEquals(second.id, retry.id)
        val kept = row("dream_process", second.id)
        assertEquals(2, kept.getInt("next_step"))
        assertEquals("本次抽签", kept.getJSONObject("design").getString("marker"))
        assertEquals("原素材", kept.getJSONObject("ingredients").getString("marker"))
        assertEquals(choice, row("life_run", "dream-series:$session").toString())
        life.recover(role)
        assertFalse(row("dream_process", second.id).has("next_retry_at"))
    }

    @Test fun awakeDoesNotTurnAnUnstartedDreamIntoRecallOrRetry() {
        val id = "dream:${sleep(true)}"
        requireNotNull(next())
        adopt(JSONObject().put("expected_version", 1).put("state", "awake"))
        life.recover(role)
        assertFalse(row("dream_process", id).has("next_retry_at"))
        assertNull(DreamRecall(context).pending(role, life.rest(role)))
        assertNull(next(now + DreamContinuation.RETRY_DELAY))
    }

    @Test fun wakeBeforeFirstDrawLeavesTheDreamUnstarted(): Unit = runBlocking {
        sleep(true)
        val first = requireNotNull(next())
        life.buffer(role, chat, "wake-request:before", "user_wake_request", "唤醒")
        try {
            ParticipatoryDreams(context).run(first, ParticipatoryDreams.Model { _, _, _ -> error("不能开始生成") })
            fail("应在抽签前中断")
        } catch (_: kotlinx.coroutines.CancellationException) { }
        val process = row("dream_process", first.id)
        assertEquals("wake_interrupt", process.getString("end_reason"))
        assertFalse(process.has("design") || process.has("ingredients") || process.has("next_retry_at"))
        assertEquals("wake-request:before", next()!!.id)
    }

    @Test fun committedEndWinsBeforeNewWakeWithoutReplayingAStep(): Unit = runBlocking {
        sleep(true)
        val first = requireNotNull(next())
        saveExchange(first, end = true)
        store.activityWrite(role, "dream_process", first.id, "pending") {
            requireNotNull(it).put("status", "running").put("next_step", 1)
                .put("design", JSONObject().put("interactions", 3).put("version", 5))
        }
        life.recover(role)
        val retry = requireNotNull(next(row("dream_process", first.id).getLong("next_retry_at")))
        life.buffer(role, chat, "wake-request:after", "user_wake_request", "唤醒")
        ParticipatoryDreams(context).run(retry, ParticipatoryDreams.Model { _, _, _ -> error("不能重放已保存的步骤") })
        val ended = row("dream_process", retry.id)
        assertEquals("completed", ended.getString("status"))
        assertEquals("subject_ended", ended.getString("end_reason"))
        assertEquals(2, ended.getInt("next_step"))
        assertEquals("wake-request:after", next()!!.id)
    }

    @Test fun failureBeforeRunnerStartsDoesNotForceAnotherAttempt() {
        sleep(true)
        val work = requireNotNull(next())
        life.finish(work, "failed")
        val process = row("dream_process", work.id)
        assertEquals("failed", process.getString("status"))
        assertFalse(process.has("next_retry_at"))
        assertNull(next(now + 1_000L))
    }

    @Test fun lateFailureCannotCancelTheNextClaim() {
        sleep(true)
        val first = requireNotNull(next())
        life.recover(role)
        val retry = requireNotNull(next(row("dream_process", first.id).getLong("next_retry_at")))
        val claimed = row("dream_process", retry.id).toString()
        life.finish(first, "failed")
        assertEquals(claimed, row("dream_process", retry.id).toString())
        assertFalse(row("life_run", retry.id).has("finished_at"))
        life.finish(retry, "interrupted")
        assertEquals("interrupted", row("dream_process", retry.id).getString("status"))
        assertFalse(row("dream_process", retry.id).has("next_retry_at"))
    }

    @Test fun mirroredProcessIsNeitherRecoveredNorRunHere() {
        val session = sleep(true)
        val id = "dream:$session"
        val mirrored = store.activityWrite(role, "dream_process", id, "pending") {
            JSONObject().put("id", id).put("owner", role).put("source_chat", chat)
                .put("rest_session", session).put("status", "resume_claimed").put("parent", "pending")
                .put("replica_only", true).put("next_step", 0)
        }
        repeat(2) { life.recover(role) }
        assertNull(next(now + DreamContinuation.RETRY_DELAY))
        assertEquals(mirrored.toString(), row("dream_process", id).toString())
        assertNull(store.activityRead(role, "life_run", id))
    }

    @Test fun declinedSeriesAndFinishedLegacyTicketDoNotStartOver() {
        val session = sleep(true)
        val id = "dream:$session"
        seedRun(id, dream = true, text = JSONObject().put("steps", 2).toString())
        store.activityWrite(role, "life_run", id, "technical") { requireNotNull(it).put("status", "completed") }
        assertNull(next())
        assertNull(store.activityRead(role, "dream_process", id))
        val key = "dream-series:$session"
        store.activityWrite(role, "life_run", key, "dream_series") {
            JSONObject().put("id", key).put("parent", "dream_series").put("owner", role)
                .put("number", 2).put("choice", "new").put("declined", true)
        }
        assertNull(next())
        assertNull(store.activityRead(role, "life_run", "$id:part2"))
        assertNull(store.activityRead(role, "dream_process", "$id:part2"))
    }
}
