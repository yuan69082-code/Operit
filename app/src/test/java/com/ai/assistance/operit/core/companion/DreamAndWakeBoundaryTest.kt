package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DreamAndWakeBoundaryTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val role = UUID.randomUUID().toString()
    private val chat = UUID.randomUUID().toString()
    private val store get() = CompanionStore(context)
    private val life get() = SubjectLife(context)
    private val decision get() = SleepWakeDecision(context)
    private val asked = System.currentTimeMillis() - 2_000L

    /** Simulate the two real commits with a crash after the last step and before the cursor write. */
    private fun dream(cursor: Int, completed: Int, pendingTail: Boolean = false): String {
        val id = UUID.randomUUID().toString()
        store.activityTransaction(role) { archive ->
            archive.activityWrite("dream_process", id, "pending") {
                JSONObject().put("id", id).put("owner", role).put("at", asked).put("parent", "pending")
                    .put("status", "interrupted").put("rest_session", "sleep").put("next_step", cursor)
            }
            val count = completed + if (pendingTail) 1 else 0
            for (index in 0 until count) archive.activityWrite("dream_step", "$id:$index", id) {
                JSONObject().put("id", "$id:$index").put("owner", role).put("parent", id).put("step", index)
                    .put("status", if (index < completed) "completed" else "partial")
                    .put("actor", if (index % 2 == 0) "environment" else "subject").put("text", "片段$index")
            }
        }
        return id
    }

    @Test fun committedTailBeyondFullPageCanBeOpenedExactlyOnce() {
        val id = dream(20, 21, pendingTail = true)
        val archive = DreamArchive(context)
        val first = requireNotNull(archive.detail(role, "dream_process", id))
        assertEquals(20, first.getJSONArray("segments").length())
        assertEquals(20, first.optInt("next_segment_offset", -1))
        val last = requireNotNull(archive.detail(role, "dream_process", id, first.getInt("next_segment_offset")))
        assertEquals(1, last.getJSONArray("segments").length())
        assertEquals("片段20", last.getJSONArray("segments").getJSONObject(0).getString("text"))
        assertTrue(last.isNull("next_segment_offset"))
        assertEquals(20, store.activityRead(role, "dream_process", id)!!.getInt("next_step"))
    }

    @Test fun partialTailDoesNotCreateEmptyPageAndCommittedSubjectTurnCounts() {
        val id = dream(19, 20, pendingTail = true)
        val first = requireNotNull(DreamArchive(context).detail(role, "dream_process", id))
        assertEquals(20, first.getJSONArray("segments").length())
        assertTrue(first.isNull("next_segment_offset"))
        assertEquals(10, first.getInt("subject_turns"))
    }

    private fun schedule(version: Int = 1, start: Long = asked): SubjectLife.Work {
        assertTrue(store.preferences.edit().putBoolean("internal_state:$role", true).commit())
        val session = "sleep:$version"
        store.updateSubject(role, "internal-state", "test_rest") { data ->
            val frame = InternalStateFrame(session, role, chat, SubjectStateBoundary.revision(data), start - 10_000,
                emptySet(), emptyMap(), data.optLong("sequence"))
            val content = JSONObject().put("state", "resting").put("mode", "sleep")
                .put("session_id", session).put("started_at", frame.at).put("until", start - 1)
            CategoryEvents.append(data, frame, JSONObject().put("id", "current").put("storage_kind", "rest")
                .put("owner", role).put("parent", "private").put("version", version).put("at", frame.at)
                .put("frame_id", frame.id).put("source", "test_rest").put("source_chat", chat).put("content", content))
        }
        return requireNotNull(life.next(role, chat, start)).also { assertEquals("wake:$session:$version:wake", it.id) }
    }

    private fun rest() = requireNotNull(life.rest(role)).getJSONObject("content")

    @Test fun runtimeDeadlineIsRecordedAsTimeoutEvenOnNormalReturn() {
        val work = schedule(start = asked - 120_000)
        life.finish(work, "completed")
        assertEquals("awake", rest().getString("state"))
        assertTrue(rest().getString("schedule_decision").contains("两分钟"))
    }

    @Test fun earlyFailurePreservesOriginalDeadlineAndDoesNotResubmit() {
        val work = schedule()
        life.finish(work, "failed")
        assertEquals(118_000L, decision.remaining(role, asked + 2_000))
        assertEquals("resting", rest().getString("state"))
        assertEquals("failed", store.activityRead(role, "life_run", work.id)!!.getString("status"))
        assertNull(life.next(role, chat, asked + 2_000))
        assertNull(life.next(role, chat, asked + 119_999))
        assertEquals("resting", rest().getString("state"))
        assertNull(life.next(role, chat, asked + 120_000))
        assertEquals("awake", rest().getString("state"))
        assertEquals("sleep:1", rest().getString("previous_rest"))
        assertEquals(2, life.rest(role)!!.getInt("version"))
    }

    @Test fun interruptedOrPausedWorkDoesNotChooseOnBehalfOfSleeper() {
        val work = schedule()
        decision.finish(work, "interrupted")
        decision.finish(work, "paused")
        assertEquals("resting", rest().getString("state"))
        decision.choose(role, chat, "wake", null)
        life.finish(work, "failed")
        assertEquals("awake", rest().getString("state"))
        assertEquals(2, life.rest(role)!!.getInt("version"))
    }

    @Test fun extensionAndItsDurationKeepTheirOwnDecision() {
        val work = schedule()
        decision.choose(role, chat, "request_extension", null)
        life.finish(work, "completed")
        assertEquals("resting", rest().getString("state"))
        val duration = requireNotNull(life.next(role, chat, System.currentTimeMillis()))
        assertTrue(duration.id.endsWith(":duration"))
        decision.choose(role, chat, "extend_sleep", 12)
        life.finish(duration, "failed")
        assertEquals("sleep:1", rest().getString("session_id"))
        assertTrue(rest().getLong("until") > asked + 600_000)
        assertNull(life.next(role, chat, asked + 120_000))
        assertEquals("resting", rest().getString("state"))
    }

    @Test fun completedQuestionAppliesOnlyToItsOwnArrangement() {
        val old = schedule()
        val current = schedule(2)
        life.finish(old, "completed")
        assertEquals("resting", rest().getString("state"))
        assertEquals("sleep:2", rest().getString("session_id"))
        life.finish(current, "completed")
        assertEquals("awake", rest().getString("state"))
        assertEquals("sleep:2", rest().getString("previous_rest"))
    }
}
