package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.core.companion.PrivateTimePolicy.objects
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.preferences.AssistantScope
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class WanderCalendarTest {
    private lateinit var context: Context
    private lateinit var role: String
    private lateinit var time: PrivateTime
    // Exercise a real immediate start even if the tests run at the end of a local day.
    private val zone = ZoneOffset.ofHours(11 - LocalTime.now(ZoneOffset.UTC).hour)
    private val today = LocalDate.now(zone)
    private val minute = 60_000L

    @Before fun setup(): Unit = runBlocking {
        context = RuntimeEnvironment.getApplication()
        CharacterCardManager::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        ChatHistoryManager::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        role = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "漫游日程测试"))
        InternalStateStore(context).configure(role, true)
        time = PrivateTime(context)
        time.configure(role, JSONObject().put("enabled", true).put("expected_version", 0)
            .put("start", "00:00").put("end", "00:00").put("zone", zone.id))
        WanderSettings.save(context, role, WanderOptions(allowExtend = false))
    }

    private fun at(day: LocalDate, hour: Int) = day.atTime(hour, 0).toInstant(zone).toEpochMilli()
    private fun plan(date: String) = time.status(role, date, false).getJSONObject("plan")
    private fun slot(date: String, id: String) = requireNotNull(time.planItem(role, date, id))
    private fun request(date: String, id: String) = JSONObject().put("date", date).put("slot_id", id)
        .put("expected_version", plan(date).getInt("version"))
    private fun next(now: Long) = time.next(role, "wander-test", now) { key, text -> SubjectLife.Work(role, "wander-test", key, text) }
    private fun rule() = JSONObject().put("from", today.plusDays(1).toString()).put("frequency", "daily")
        .put("zone", zone.id).put("start", "10:00").put("end", "11:00").put("message", "今天的约定")

    @Test fun randomReservesTheOnlyGapAfterAnUnexpandedRepeatWithoutOverwritingAnything() {
        CalendarRepeats(context).save(role, 0, rule())
        val day = today.plusDays(4)
        val date = day.toString()
        fun other(id: String, start: Long, end: Long) = JSONObject().put("id", id).put("activity", "other")
            .put("goal", id).put("start", start).put("end", end)
        val first = other("first", at(day, 0), at(day, 10))
        val last = other("last", at(day, 11) + 30 * minute, at(day.plusDays(1), 0))
        time.savePlan(role, JSONObject().put("date", date).put("expected_version", 0).put("items", JSONArray(listOf(first, last))))
        val item = WanderCalendar(context).schedule(role, date)
        assertEquals(at(day, 11), item.getLong("start"))
        assertEquals(at(day, 11) + 30 * minute, item.getLong("end"))
        assertEquals("user", item.getString("author"))
        assertEquals(WanderCalendarPolicy.TITLE, item.getString("message"))
        val before = plan(date).toString()
        assertThrows(IllegalArgumentException::class.java) { WanderCalendar(context).schedule(role, date) }
        assertThrows(IllegalArgumentException::class.java) {
            CalendarAppointmentChanges(context).edit(role, request(date, item.getString("id"))
                .put("start", at(day, 10)).put("end", at(day, 11)))
        }
        assertEquals(before, plan(date).toString())
    }

    @Test fun immediateWorkingCheckpointContinuesOnceThenEndsWithoutCatchup() {
        val date = today.toString()
        val item = WanderCalendar(context).schedule(role, date, immediate = true)
        val id = item.getString("id")
        val start = item.getLong("start")
        val first = requireNotNull(next(start))
        assertEquals(id, time.slot(role, first.id)!!.second.getString("id"))
        assertTrue(first.text.contains("安静结束"))
        assertFalse(first.text.contains("给园园留言"))
        time.progress(role, request(date, id).put("status", "working").put("note", "想再看看潮汐"))
        time.finishAttempt(role, first.id, "completed", now = start + minute)
        assertNull(next(start + 3 * minute))
        val continued = requireNotNull(next(start + 4 * minute))
        assertEquals(id, time.slot(role, continued.id)!!.second.getString("id"))
        assertNotEquals(first.id, continued.id)
        time.progress(role, request(date, id).put("status", "working").put("note", "看过潮汐，也想看看月相"))
        time.finishAttempt(role, continued.id, "completed", now = start + 5 * minute)
        assertNull(next(item.getLong("end")))
        assertNull(next(item.getLong("end") + 5 * minute))
        assertEquals("completed", slot(date, id).getString("status"))
        assertEquals("看过潮汐，也想看看月相", slot(date, id).getString("progress"))
        assertEquals(1, plan(date).getJSONArray("items").length())
        assertTrue(CalendarRecovery(context).status(role).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { CalendarRecovery(context).request(role, date, id) }
    }

    @Test fun activeEndIsVersionedAndLimitsOnlyAssistantExtensions(): Unit = runBlocking {
        val date = today.toString()
        val item = WanderCalendar(context).schedule(role, date, immediate = true)
        val id = item.getString("id")
        val start = item.getLong("start")
        val changes = CalendarAppointmentChanges(context)
        val work = requireNotNull(next(start))
        fun edit(minutes: Int) = request(date, id).put("start", start).put("end", start + minutes * minute)
        val stale = edit(40)
        withContext(AssistantScope.executionContext(role)) {
            assertThrows(IllegalArgumentException::class.java) { changes.edit(role, edit(40)) }
            changes.edit(role, edit(20))
        }
        assertThrows(IllegalArgumentException::class.java) { changes.edit(role, stale) }
        assertThrows(IllegalArgumentException::class.java) { changes.edit(role, edit(45).put("start", start + minute)) }
        changes.edit(role, edit(45))
        WanderSettings.save(context, role, WanderOptions(allowExtend = true))
        withContext(AssistantScope.executionContext(role)) { changes.edit(role, edit(60)) }
        assertEquals(start + 60 * minute, time.slot(role, work.id)!!.second.getLong("end"))
        time.progress(role, request(date, id).put("status", "working").put("note", "上一段的念头"))
        time.deleteAppointment(role, date, id, plan(date).getInt("version"))
        time.finishAttempt(role, work.id, "completed", now = start + minute)
        assertEquals("cancelled", slot(date, id).getString("status"))
        assertTrue(slot(date, id).getString("progress").contains("上一段的念头"))
        assertNull(next(start + 5 * minute))
    }

    @Test fun userCanChangeAssistantWanderAndDisabledSelfSchedulingCoversEveryCreationPath(): Unit = runBlocking {
        val day = today.plusDays(2)
        val date = day.toString()
        val quick = JSONObject().put("date", date).put("expected_version", 0).put("wander", "random")
        val saved = withContext(AssistantScope.executionContext(role)) { time.savePlan(role, quick) }
        val id = saved.getString("wander_slot_id")
        assertEquals("assistant", slot(date, id).getString("author"))
        assertFalse(slot(date, id).has("message"))
        CalendarEventEdits(context).edit(role, request(date, id).put("goal", "留一会儿给自己"))
        CalendarAppointmentChanges(context).edit(role, request(date, id).put("start", at(day, 8)).put("end", at(day, 9)))
        assertEquals("assistant", slot(date, id).getString("author"))
        time.deleteAppointment(role, date, id, plan(date).getInt("version"))
        WanderSettings.save(context, role, WanderOptions(selfSchedule = false))
        quick.put("expected_version", plan(date).getInt("version"))
        val explicit = JSONObject().put("expected_version", quick.getInt("expected_version")).put("date", date)
            .put("items", JSONArray().put(JSONObject().put("activity", "wander").put("id", "self")
                .put("start", at(day, 10)).put("end", at(day, 11)).put("goal", "漫游")))
        withContext(AssistantScope.executionContext(role)) {
            assertThrows(IllegalArgumentException::class.java) { time.savePlan(role, quick) }
            assertThrows(IllegalArgumentException::class.java) { time.savePlan(role, explicit) }
            assertThrows(IllegalArgumentException::class.java) { CalendarRepeats(context).save(role, 0, rule().put("activity", "wander")) }
        }
        assertEquals("user", WanderCalendar(context).schedule(role, date).getString("author"))
    }

    @Test fun disablingSelfSchedulingAlsoGuardsRewritingExistingUserSeries(): Unit = runBlocking {
        val repeats = CalendarRepeats(context)
        val saved = repeats.save(role, 0, rule().put("activity", "wander").put("frequency", "yearly"))
        val original = saved.getJSONArray("rules").getJSONObject(0)
        val changed = rule().put("activity", "wander").put("id", original.getString("id"))
        WanderSettings.save(context, role, WanderOptions(selfSchedule = false))
        withContext(AssistantScope.executionContext(role)) {
            assertThrows(IllegalArgumentException::class.java) {
                repeats.save(role, saved.getInt("version"), changed)
            }
        }
        assertEquals("yearly", repeats.read(role).getJSONArray("rules").getJSONObject(0).getString("frequency"))
        assertEquals("daily", repeats.save(role, saved.getInt("version"), changed)
            .getJSONArray("rules").getJSONObject(0).getString("frequency"))
    }

    @Test fun whenTwoRulesFirstIntersectTheOrdinaryOccurrenceStillRuns() {
        val repeats = CalendarRepeats(context)
        val first = today.plusDays(1)
        val ordinary = rule().put("frequency", "interval").put("every", 2)
        val wander = rule().put("from", first.plusDays(1).toString()).put("activity", "wander")
        val saved = repeats.save(role, 0, ordinary)
        repeats.save(role, saved.getInt("version"), wander)
        val conflict = first.plusDays(2)
        val work = requireNotNull(next(at(conflict, 10)))
        assertEquals("other", time.slot(role, work.id)!!.second.getString("activity"))
        assertEquals(1, plan(conflict.toString()).getJSONArray("items").length())
        assertTrue(repeats.errors(role).single().contains("重叠"))
    }

    @Test fun failureAndQuietEndLeaveNoRecoveryOrSpuriousReminder() {
        val date = today.toString()
        val item = WanderCalendar(context).schedule(role, date, immediate = true)
        val work = requireNotNull(next(item.getLong("start")))
        time.finishAttempt(role, work.id, "failed", "网络不可用", item.getLong("start") + minute)
        assertNull(next(item.getLong("end")))
        assertEquals("failed", slot(date, item.getString("id")).getString("status"))
        assertEquals("网络不可用", slot(date, item.getString("id")).getString("failure"))
        assertEquals(0, CalendarRecovery(context).page(role, 0).getJSONArray("items").length())
        val later = WanderCalendar(context).schedule(role, today.plusDays(1).toString())
        val quiet = requireNotNull(next(later.getLong("start")))
        time.finishAttempt(role, quiet.id, "completed", now = later.getLong("start") + minute)
        assertEquals("completed", time.slot(role, quiet.id)!!.second.getString("status"))
        assertNull(next(later.getLong("start") + 5 * minute))
    }

    @Test fun offlineRepeatedWandersDoNotTurnIntoRecoveryWork() {
        val repeats = CalendarRepeats(context)
        repeats.save(role, 0, rule().put("activity", "wander"))
        val missed = today.plusDays(1).toString()
        val now = at(today.plusDays(4), 12)
        assertNull(next(now))
        assertEquals("cancelled", plan(missed).getJSONArray("items").getJSONObject(0).getString("status"))
        val future = plan(today.plusDays(5).toString()).getJSONArray("items").objects().single()
        assertEquals("wander", future.getString("activity"))
        assertTrue(CalendarRecovery(context).status(role).isEmpty())
        assertEquals(0, CalendarRecovery(context).page(role, 0).getJSONArray("items").length())
        WanderSettings.save(context, role, WanderOptions(enabled = false))
        assertNull(next(future.getLong("start")))
        assertFalse(time.occupied(role, future.getLong("start")))
    }
}
