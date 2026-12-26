package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class CalendarIdleOpportunityTest {
    private lateinit var context: Context
    private lateinit var time: PrivateTime
    private val role = UUID.randomUUID().toString()
    private val zone = ZoneId.of("Asia/Shanghai")
    private val day = LocalDate.now(zone).plusDays(2)
    private val start = day.atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
    private val ticket = "idle:${UUID.randomUUID()}"

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        time = PrivateTime(context)
        time.configure(role, JSONObject().put("expected_version", 0).put("enabled", true)
            .put("zone", zone.id).put("start", "00:00").put("end", "00:00"))
    }

    private fun next(at: Long) = time.next(role, "chat", at) { id, text -> SubjectLife.Work(role, "chat", id, text) }

    // Exercise actual reservation, dispatch and recovery. Supply the saved activity
    // receipt directly to avoid making a model request.
    private fun begin(id: String = ticket, source: String = "idle", receipt: String? = "quiet",
                      phase: String? = null, checkpoint: Boolean = false): String {
        time.reserve(role, start, "空闲判断", "other", id, source)
        val trigger = requireNotNull(next(start)).id
        val activity = ActivityNotes.scheduledId(role, "wake:$trigger")
        val store = CompanionStore(context)
        if (receipt != null) store.activityWrite(role, "activity", activity, "private") {
            JSONObject().put("storage_kind", "activity").put("id", activity).put("parent", "private")
                .put("owner", role).put("source_chat", "chat").put("trigger", "wake:$trigger")
                .put("status", receipt).put("finished_at", start + 10_000)
        }
        if (phase != null) store.activityWrite(role, "life_activity", activity, phase) {
            JSONObject().put("id", activity).put("owner", role).put("source_chat", "chat")
                .put("phase", phase).put("parent", phase).apply { if (checkpoint) put("progress_note", "已读到第二页") }
        }
        return trigger
    }

    @Test fun quietAutomaticOpportunityDoesNotRepeatOrCatchUpTomorrow() {
        time.finishAttempt(role, begin(phase = "completed"), "completed", now = start + 10_000)
        time = PrivateTime(context)
        assertNull(next(start + 450_000))
        assertNull(next(start + 1_200_000))
        assertNull(next(start + 86_400_000))
        assertTrue(CalendarRecovery(context).status(role).isEmpty())
        assertEquals("completed", time.planItem(role, day.toString(), ticket)!!.getString("status"))
    }

    @Test fun aQuietReceiptAloneSufficesWhenInternalStateIsOff() {
        time.finishAttempt(role, begin(), "completed", now = start + 10_000)
        assertNull(next(start + 450_000))
    }

    @Test fun aNamedWaitIsStillAnAppointmentEvenWhenQuiet() {
        time.finishAttempt(role, begin(id = UUID.randomUUID().toString()), "completed", now = start + 10_000)
        assertNotNull(next(start + 450_000))
    }

    @Test fun anOrdinaryAppointmentCannotBecomeAutomaticByChoosingAnIdleLookingId() {
        time.finishAttempt(role, begin(source = "calendar"), "completed", now = start + 10_000)
        assertNotNull(next(start + 450_000))
    }

    @Test fun missingReceiptDoesNotImplyQuiet() {
        time.finishAttempt(role, begin(receipt = null), "completed", now = start + 10_000)
        assertNotNull(next(start + 450_000))
    }

    @Test fun interruptedWorkKeepsItsRecovery() {
        time.finishAttempt(role, begin(), "interrupted", now = start + 10_000)
        assertNotNull(next(start + 450_000))
    }

    @Test fun failureOverridesAQuietReply() {
        time.finishAttempt(role, begin(), "failed", "network", start + 10_000)
        assertNotNull(next(start + 450_000))
    }

    @Test fun aQuietReplyDoesNotCloseAnExplicitCheckpoint() {
        time.finishAttempt(role, begin(phase = "completed", checkpoint = true), "completed", now = start + 10_000)
        assertNotNull(next(start + 450_000))
    }

    @Test fun aMessageReceiptIsNotAQuietDecision() {
        time.finishAttempt(role, begin(receipt = "message_saved"), "completed", now = start + 10_000)
        assertNotNull(next(start + 450_000))
    }

    @Test fun keepingQuietDoesNotOverwriteCalendarProgress() {
        val trigger = begin()
        time.updateItem(role, day.toString(), ticket) { it.put("status", "working").put("progress", "还有一页") }
        time.finishAttempt(role, trigger, "completed", now = start + 10_000)
        val item = requireNotNull(time.planItem(role, day.toString(), ticket))
        assertEquals("working", item.getString("status"))
        assertEquals("还有一页", item.getString("progress"))
    }

    @Test fun explicitCalendarPauseRemainsPaused() {
        val trigger = begin()
        time.updateItem(role, day.toString(), ticket) { it.put("status", "paused").put("pause_reason", "explicit") }
        time.finishAttempt(role, trigger, "completed", now = start + 10_000)
        assertNull(next(start + 450_000))
        assertEquals("paused", time.planItem(role, day.toString(), ticket)!!.getString("status"))
    }
}
