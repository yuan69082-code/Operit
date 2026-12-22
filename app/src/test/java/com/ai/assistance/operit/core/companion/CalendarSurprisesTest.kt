package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.core.companion.PrivateTimePolicy.objects
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.preferences.AssistantScope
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
import java.time.LocalDate
import java.time.ZoneId

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class CalendarSurprisesTest {
    private lateinit var context: Context
    private lateinit var role: String
    private lateinit var date: String
    private lateinit var time: PrivateTime
    private var at = 0L
    private val duration = 900_000L
    private val body = "SECRET-ORIGAMI"
    private val edited = "SECRET-LANTERN"

    @Before fun setup(): Unit = runBlocking {
        context = RuntimeEnvironment.getApplication()
        CharacterCardManager::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        ChatHistoryManager::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        role = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "惊喜日程测试"))
        InternalStateStore(context).configure(role, true)
        time = PrivateTime(context)
        time.configure(role, JSONObject().put("expected_version", 0).put("enabled", true)
            .put("start", "00:00").put("end", "00:00").put("zone", "UTC"))
        val day = LocalDate.now(ZoneId.of("UTC")).plusDays(2)
        date = day.toString()
        at = day.atTime(9, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
    }

    private fun surprise(start: Long = at) = JSONObject().put("surprise", true).put("activity", "other")
        .put("start", start).put("end", start + duration).put("goal", body)
    private fun ordinary(id: String, start: Long = at) = JSONObject().put("id", id).put("activity", "other")
        .put("start", start).put("end", start + duration).put("goal", "ordinary")
    private fun plan(day: String = date) = time.status(role, day, false).getJSONObject("plan")
    private fun JSONObject.firstSlot() = getJSONArray("items").getJSONObject(0)
    private fun request(id: String) = JSONObject().put("slot_id", id).put("date", date).put("expected_version", plan().getInt("version"))
    private fun save(item: JSONObject, user: Boolean = true) = time.savePlan(role, JSONObject()
        .put("date", date).put("expected_version", time.status(role, date, false).optJSONObject("plan")?.getInt("version") ?: 0)
        .put("items", JSONArray().put(item)), manual = user)
    private fun <T> assistant(block: () -> T) = runBlocking(AssistantScope.executionContext(role)) { block() }
    private fun next(now: Long) = PrivateTime(context).next(role, "test-chat", now) { id, text ->
        SubjectLife.Work(role, "test-chat", id, text)
    }
    private fun hidden(value: Any) {
        assertFalse(value.toString().contains(body))
        assertFalse(value.toString().contains(edited))
    }

    @Test fun userPreviewNeverPollutesTheCacheArchiveOrAssistantAndTheDueNoticeRevealsOnce() {
        val row = save(surprise())
        hidden(row)
        assertTrue(CalendarSurprises.locked(row.firstSlot()))
        assertEquals("user", row.firstSlot().getString("author"))
        assertEquals(body, time.userStatus(role, date).getJSONObject("plan").firstSlot().getString("goal"))
        hidden(PrivateTime(context).status(role, date))
        hidden(requireNotNull(CompanionStore(context).activityRead(role, "private_time_plan", date)))
        assistant {
            hidden(time.assistantStatus(role, date))
            assertThrows(IllegalStateException::class.java) {
                CompanionStore(context).activityTransaction(role) { it.calendarSecret(row.firstSlot()) }
            }
            hidden(time.history(role, 0))
            hidden(time.materials(role))
            hidden(time.failureReminder(role))
            hidden(save(ordinary("extra", at + duration * 2), user = false))
            assertThrows(IllegalStateException::class.java) { time.userStatus(role, date) }
        }
        assertNull(next(at - 1))
        val work = requireNotNull(next(at))
        assertTrue(work.text.contains(body))
        assertFalse(CalendarSurprises.locked(plan().firstSlot()))
        assertEquals(body, plan().firstSlot().getString("message"))
        assertFalse(plan().getJSONArray("items").objects().last().has("surprise"))
        assertNull(next(at + 1))
    }

    @Test fun revealingOneSlotNeverWritesAnotherAuthorsFuturePreviewToTheDay() {
        save(surprise())
        val store = CompanionStore(context)
        val preview = assistant {
            val saved = save(surprise(at + duration).put("goal", edited), user = false)
            CalendarSurprises.visiblePlan(store, role, saved, "assistant", at)
        }
        assertTrue(preview.toString().contains(body))
        assertTrue(preview.toString().contains(edited))
        val publicPlan = requireNotNull(store.activityRead(role, "private_time_plan", date))
        assertTrue(publicPlan.toString().contains(body))
        assertFalse(publicPlan.toString().contains(edited))
        assertTrue(CalendarSurprises.locked(publicPlan.getJSONArray("items").getJSONObject(1)))
    }

    @Test fun anIsolatedSyncedPlaceholderCannotBeOpenedOrRunAsAnActivity() {
        val saved = save(surprise())
        val slot = saved.firstSlot()
        // Simulate the other device, which only receives the calendar row.
        CompanionStore(context).activityTransaction(role) { it.removeCalendarSecret(slot) }
        val preview = time.userStatus(role, date).getJSONObject("plan").firstSlot()
        assertTrue(preview.getBoolean("_calendar_remote"))
        assertThrows(IllegalArgumentException::class.java) {
            time.deleteAppointment(role, date, slot.getString("id"), saved.getInt("version"))
        }
        assertNull(next(at))
        assertNull(next(at + duration))
        assertEquals("planned", plan().firstSlot().getString("status"))
        assertTrue(CalendarRecovery(context).status(role).isEmpty())
    }

    @Test fun assistantCannotReplaceMoveCancelAnnotateOrResumeAnotherAuthorsReservation() {
        val row = save(surprise())
        val slot = row.firstSlot().getString("id")
        assistant {
            assertThrows(IllegalArgumentException::class.java) { save(ordinary(slot), user = false) }
            assertThrows(IllegalArgumentException::class.java) {
                CalendarEventEdits(context).edit(role, request(slot).put("goal", "replacement"))
            }
            assertThrows(IllegalArgumentException::class.java) {
                CalendarAppointmentChanges(context).edit(role, request(slot).put("start", at + duration).put("end", at + duration * 2))
            }
            for (state in listOf("working", "paused", "completed", "declined", "cancelled")) {
                assertThrows(IllegalArgumentException::class.java) {
                    time.progress(role, request(slot).put("status", state).put("note", "test"))
                }
            }
            assertThrows(IllegalArgumentException::class.java) { CalendarRecovery(context).request(role, date, slot) }
            assertThrows(IllegalArgumentException::class.java) { save(surprise()) }
        }
        assertEquals(row.toString(), plan().toString())
        assertEquals(body, time.userStatus(role, date).getJSONObject("plan").firstSlot().getString("goal"))
    }

    @Test fun authorCanEditMoveAcrossDaysAndCancelWithoutAnyLaterReveal() {
        val id = save(surprise()).firstSlot().getString("id")
        val edit = request(id).put("goal", edited)
        hidden(CalendarEventEdits(context).edit(role, edit))
        assertThrows(IllegalArgumentException::class.java) { CalendarEventEdits(context).edit(role, edit) }
        val tomorrow = LocalDate.parse(date).plusDays(1).toString()
        val start = at + 86_400_000L
        val newPlan = CalendarAppointmentChanges(context).edit(role, request(id).put("start", start).put("end", start + duration))
        hidden(newPlan)
        assertNull(next(at))
        hidden(time.userStatus(role, date))
        assertEquals(edited, time.userStatus(role, tomorrow).getJSONObject("plan").firstSlot().getString("goal"))
        val moved = newPlan.firstSlot()
        hidden(time.deleteAppointment(role, tomorrow, moved.getString("id"), newPlan.getInt("version")))
        hidden(time.userStatus(role, tomorrow))
        assertNull(next(start))
        hidden(plan(tomorrow))
        assertEquals("cancelled", plan(tomorrow).firstSlot().getString("status"))
        assertNull(CompanionStore(context).activityTransaction(role) { it.calendarSecret(moved) })
    }

    @Test fun assistantPreviewAndEditingStayPrivateAndCancellationDropsFreeText() {
        val saved = assistant { save(surprise(), user = false) }
        val id = saved.firstSlot().getString("id")
        hidden(saved)
        hidden(time.userStatus(role, date))
        assertThrows(IllegalArgumentException::class.java) { time.deleteAppointment(role, date, id, saved.getInt("version")) }
        assertThrows(IllegalArgumentException::class.java) {
            CalendarEventEdits(context).edit(role, request(id).put("goal", "replacement"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            CalendarComments(context).add(role, date, id, saved.getInt("version"), 0, 2, "🔒", "note")
        }
        assistant {
            hidden(CalendarEventEdits(context).edit(role, request(id).put("goal", edited)))
            val moved = CalendarAppointmentChanges(context).edit(role, request(id).put("start", at + duration).put("end", at + 2 * duration))
            hidden(moved)
            val preview = time.assistantStatus(role, date).getJSONObject("plan").firstSlot()
            assertEquals(edited, preview.getString("goal"))
            assertFalse(preview.has("message"))
            hidden(time.progress(role, request(id).put("status", "cancelled").put("note", edited)))
        }
        assertNull(next(at + duration))
        hidden(time.userStatus(role, date))
        hidden(time.history(role, 0))
        assertEquals("cancelled", plan().firstSlot().getString("status"))
    }

    @Test fun conflictsAndRejectedInputsDoNotLoseOrUnsealTheBooking() {
        val id = save(surprise()).firstSlot().getString("id")
        save(ordinary("first", at + duration), user = false)
        save(ordinary("second", at + duration), user = false)
        val version = plan().getInt("version")
        assertThrows(IllegalArgumentException::class.java) {
            time.editAppointment(role, date, id, version, at + duration, at + 2 * duration)
        }
        assertThrows(IllegalArgumentException::class.java) { save(surprise(at + duration)) }
        assertThrows(IllegalArgumentException::class.java) { save(surprise().put("id", body)) }
        assertThrows(IllegalArgumentException::class.java) { save(surprise().put("checks", JSONArray())) }
        assertThrows(IllegalArgumentException::class.java) { save(surprise().put("activity", "wander")) }
        assertThrows(IllegalArgumentException::class.java) { save(surprise(System.currentTimeMillis() - 10_000)) }
        assertThrows(IllegalArgumentException::class.java) { CalendarRepeatPolicy.validate(surprise()) }
        assertEquals(version, plan().getInt("version"))
        hidden(plan())
        assertTrue(requireNotNull(next(at)).text.contains(body))
    }

    @Test fun advanceHeadsUpDoesNotOpenOrConsumeTheCalendarAndReschedulingNotifiesAgain() {
        val id = save(surprise()).firstSlot().getString("id")
        val now = System.currentTimeMillis()
        val first = assistant { requireNotNull(SurpriseNotices.prepare(context, role, now, true)) }
        hidden(first.text)
        assertEquals(at, first.entries.single().at)
        assertTrue(time.canFitNotice(role, at - 900_000L))
        assertFalse(time.canFitNotice(role, at - 1))
        assertFalse(time.canFitNotice(role, at))
        assertTrue(time.canFitNotice(role, at + duration))
        SurpriseNotices.delivered(context, first)
        assertNull(SurpriseNotices.prepare(context, role, now, true))
        assertTrue(CalendarSurprises.locked(plan().firstSlot()))
        val later = at + 2 * duration
        CalendarAppointmentChanges(context).edit(role, request(id).put("start", later).put("end", later + duration))
        val moved = requireNotNull(SurpriseNotices.prepare(context, role, now, true))
        assertEquals(later, moved.entries.single().at)
        hidden(moved.text)
        SurpriseNotices.delivered(context, first)
        assertNotNull(SurpriseNotices.prepare(context, role, now, true))
        SurpriseNotices.delivered(context, moved)
        assertNull(SurpriseNotices.prepare(context, role, now, true))
        assertNull(next(at))
        assertTrue(requireNotNull(next(later)).text.contains(body))
    }
}
