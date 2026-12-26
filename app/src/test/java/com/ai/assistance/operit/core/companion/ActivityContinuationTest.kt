package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import java.io.File
import java.time.LocalDate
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
class ActivityContinuationTest {
    private val role = java.util.UUID.randomUUID().toString()
    private val chat = "original"
    private val date = LocalDate.now().toString()
    private val trigger = "free:$date:A:1:start"
    private val id = ActivityNotes.scheduledId(role, "wake:$trigger")
    private val now = System.currentTimeMillis()
    private lateinit var context: Context
    private lateinit var store: CompanionStore
    private lateinit var time: PrivateTime
    private lateinit var life: SubjectLife

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        store = CompanionStore(context)
        time = PrivateTime(context)
        life = SubjectLife(context)
        store.activityWrite(role, "activity", id, "private") {
            JSONObject().put("storage_kind", "activity").put("id", id).put("parent", "private").put("owner", role)
                .put("source_chat", chat).put("trigger", "wake:$trigger")
        }
        val ref = ActivityNotes.Ref(role, chat, id)
        life.checkpoint(ref, "读资料", "executing")
        life.checkpoint(ref, "", "paused", toolsUsed = 7, interruption = "user_message")
        val item = JSONObject().put("id", "A:1").put("activity", "other").put("started", true)
            .put("status", "working").put("activity_ids", JSONArray(listOf("earlier", id)))
            .put("start", now - 60_000).put("end", now + 840_000)
        val adjacent = JSONObject().put("id", "A").put("activity", "other").put("status", "planned")
            .put("start", now + 840_000).put("end", now + 1_740_000)
        store.activityWrite(role, "private_time_plan", date, "calendar") {
            JSONObject().put("id", date).put("date", date).put("parent", "calendar")
                .put("items", JSONArray(listOf(adjacent, item)))
        }
        time.finishAttempt(role, trigger, "interrupted", now = now)
    }

    private fun slot() = requireNotNull(time.planItem(role, date, "A:1"))
    private fun activity() = requireNotNull(store.activityRead(role, "life_activity", id))
    private fun ticket() = requireNotNull(store.activityRead(role, "calendar_recovery", "$date:A:1"))
    private fun choose(choice: String, version: Int = activity().getInt("version")) =
        life.chooseActivity(role, id, choice, "保留前半段", JSONObject().put("expected_version", version), chat)
    private fun progress(status: String) = time.progress(role, JSONObject().put("date", date)
        .put("slot_id", "A:1").put("note", "读完前半段").put("status", status)
        .put("expected_version", store.activityRead(role, "private_time_plan", date)!!.getInt("version")))

    @Test fun interruptIsRecoverableButExplicitPauseSurvivesLateFinishAndRestart() {
        assertEquals("pending", ticket().getString("parent"))
        choose("pause")
        time.finishAttempt(role, trigger, "interrupted", now = now + 1_000)
        assertEquals("paused", activity().getString("phase"))
        assertEquals("explicit", slot().getString("pause_reason"))
        assertEquals("paused", ticket().getString("parent"))
        assertEquals("planned", time.planItem(role, date, "A")!!.getString("status"))
        assertEquals("explicit", CompanionStore(context).activityRead(role, "private_time_plan", date)!!
            .getJSONArray("items").getJSONObject(1).getString("pause_reason"))
    }

    @Test fun continuationOwnsOneClaimAndLateInterruptCannotUndoIt() {
        progress("paused")
        val ready = choose("continue")
        time.finishAttempt(role, trigger, "interrupted", now = now + 1_000)
        assertEquals("ready", ready.getString("phase"))
        assertEquals("working", slot().getString("status"))
        assertEquals("running", ticket().getString("parent"))
        assertEquals(0, ticket().getInt("attempts"))
        assertEquals(JSONArray(listOf("earlier", id)).toString(), slot().getJSONArray("activity_ids").toString())
        assertEquals(7, activity().getInt("tools_used"))
        check(store.preferences.edit().putBoolean("internal_state:$role", true).commit())
        val claimed = requireNotNull(SubjectLife(context).next(role, chat, now + 2_000))
        assertEquals("resume:$id:${ready.getInt("version")}", claimed.id)
        assertEquals(id, claimed.activity)
        assertEquals("executing", activity().getString("phase"))
        assertEquals(1, activity().getInt("resume_count"))
        assertEquals(7, activity().getInt("tools_used"))
        assertEquals(claimed.id, store.activityPage(role, "life_run", "technical", 0).single().getString("id"))
        assertTrue(store.activityPage(role, "life_activity", "ready", 0).isEmpty())
    }

    @Test fun workingAfterCalendarPauseReopensRecoveryWithoutSpendingAnAttempt() {
        progress("paused")
        progress("working")
        time.finishAttempt(role, trigger, "completed", now = now + 1_000)
        assertEquals("pending", ticket().getString("parent"))
        assertEquals(0, ticket().getInt("attempts"))
    }

    @Test fun staleChoiceCannotUndoWinningEnd() {
        progress("paused")
        val v = activity().getInt("version")
        choose("end", v)
        assertTrue(runCatching { choose("continue", v) }.isFailure)
        assertEquals("ended", activity().getString("phase"))
        assertEquals("paused", slot().getString("status"))
        assertEquals("paused", ticket().getString("parent"))
    }

    @Test fun staleEndCannotUndoWinningContinue() {
        progress("paused")
        val v = activity().getInt("version")
        choose("continue", v)
        assertTrue(runCatching { choose("end", v) }.isFailure)
        assertEquals("ready", activity().getString("phase"))
        assertEquals("working", slot().getString("status"))
        assertEquals("running", ticket().getString("parent"))
    }

    @Test fun failedActivityWriteRollsBackCalendarAndRecovery() {
        progress("paused")
        val file = File(context.filesDir, "companion/internal-state-history.sqlite")
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("CREATE TRIGGER abort_decision BEFORE UPDATE ON category_current " +
                "WHEN NEW.kind='life_activity' BEGIN SELECT RAISE(ABORT,'test interruption'); END")
            try {
                assertThrows(SQLiteException::class.java) { choose("continue") }
            } finally {
                db.execSQL("DROP TRIGGER abort_decision")
            }
        }
        assertEquals("paused", activity().getString("phase"))
        assertEquals("paused", store.activityRead(role, "private_time_plan", date)!!
            .getJSONArray("items").getJSONObject(1).getString("status"))
        assertEquals("paused", ticket().getString("parent"))
    }

    @Test fun supersededActivityCannotPauseANewerDeliveryOrClaimItsSlot() {
        time.updateItem(role, date, "A:1") { it.getJSONArray("activity_ids").put("newer") }
        assertTrue(runCatching { choose("continue") }.isFailure)
        choose("pause")
        assertEquals("paused", activity().getString("phase"))
        assertEquals("interrupted", slot().getString("pause_reason"))
        assertEquals("pending", ticket().getString("parent"))
    }

    @Test fun sameVersionEndAndContinueHaveOnlyOneWinner() {
        progress("paused")
        val version = activity().getInt("version")
        val start = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val choices = listOf("end", "continue").map { choice ->
                pool.submit<Boolean> { start.await(); runCatching { choose(choice, version) }.isSuccess }
            }
            start.countDown()
            val results = choices.map { it.get(10, java.util.concurrent.TimeUnit.SECONDS) }
            assertEquals(1, results.count { it })
            assertEquals(if (results.first()) "ended" else "ready", activity().getString("phase"))
            assertEquals(if (results.first()) "paused" else "working", slot().getString("status"))
            assertEquals(if (results.first()) "paused" else "running", ticket().getString("parent"))
        } finally { pool.shutdownNow() }
    }

    @Test fun calendarPauseWithdrawsOnlyTheOriginalContinuation() {
        choose("continue")
        progress("paused")
        assertEquals("paused", activity().getString("phase"))
        assertEquals("paused", ticket().getString("parent"))
        progress("working")
        assertEquals("paused", activity().getString("phase"))
        assertEquals("running", ticket().getString("parent"))
    }

    @Test fun calendarCancellationCannotLeaveAnUnclaimableReadyActivity() {
        choose("continue")
        progress("cancelled")
        assertNotEquals("ready", activity().getString("phase"))
        assertEquals("cancelled", slot().getString("status"))
        assertEquals("done", ticket().getString("parent"))
    }

    @Test fun originalFailureStillReportsItsErrorWithoutOverwritingAnExplicitContinuation() {
        choose("continue")
        time.finishAttempt(role, trigger, "failed", "结果未知", now + 1_000)
        assertEquals("ready", activity().getString("phase"))
        assertEquals("working", slot().getString("status"))
        assertEquals("结果未知", slot().getString("failure"))
        assertTrue(slot().getBoolean("failure_pending"))
        assertEquals("running", ticket().getString("parent"))
    }

    @Test fun checkKeyMustNotSelectTheNeighbourWhoseIdEndsWithCheck() {
        time.updateItem(role, date, "A") { it.put("id", "A:1:check") }
        val check = "free:$date:A:1:check:$now"
        assertEquals("A:1", time.slot(role, check)!!.second.getString("id"))
        assertEquals("A:1:check", time.slot(role, "free:$date:A:1:check:start")!!.second.getString("id"))
    }

    @Test fun aStalePlanCannotBeCommittedWithANewActivityVersion() {
        slot() // Load the old plan version.
        store.activityWrite(role, "private_time_plan", date, "calendar") { old ->
            requireNotNull(old).put("updated_at", now + 1_000)
        }
        assertTrue(runCatching { choose("continue") }.isFailure)
        assertEquals("paused", activity().getString("phase"))
        assertEquals("pending", ticket().getString("parent"))
    }

    @Test fun removedAppointmentCannotTurnIntoAnUnscheduledContinuation() {
        store.activityWrite(role, "private_time_plan", date, "calendar") { old ->
            requireNotNull(old).apply { getJSONArray("items").remove(1) }
        }
        time.invalidate(role, date)
        assertTrue(runCatching { choose("continue") }.isFailure)
        assertEquals("paused", activity().getString("phase"))
    }

    @Test fun staleFinishCannotInterruptANewerDelivery() {
        time.updateItem(role, date, "A:1") {
            it.getJSONArray("activity_ids").put("newer")
            it.put("status", "working").put("pause_reason", "")
        }
        time.finishAttempt(role, trigger, "interrupted", now = now + 1_000)
        assertEquals("working", slot().getString("status"))
    }

    @Test fun otherWindowCannotChooseForThisActivity() {
        assertThrows(IllegalArgumentException::class.java) {
            life.chooseActivity(role, id, "continue", "换个窗口", chat = "not-original")
        }
        assertEquals("paused", activity().getString("phase"))
        assertEquals("interrupted", slot().getString("pause_reason"))
        assertEquals("pending", ticket().getString("parent"))
    }
}
