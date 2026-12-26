package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.core.companion.PrivateTimePolicy.objects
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

/** Real archive writes and dispatcher selection; the claim callback records delivery attempts. */
@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PrivateTimeAppointmentTest {
    private lateinit var context: Context
    private lateinit var role: String
    private lateinit var time: PrivateTime
    private lateinit var date: String
    private var start = 0L

    @Before fun setup() = runBlocking {
        context = RuntimeEnvironment.getApplication()
        CharacterCardManager::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        ChatHistoryManager::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        role = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "预约编辑测试"))
        InternalStateStore(context).configure(role, true)
        time = PrivateTime(context)
        time.configure(role, JSONObject().put("expected_version", 0).put("enabled", true)
            .put("start", "00:00").put("end", "00:00").put("zone", "Asia/Shanghai"))
        val day = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(2)
        date = day.toString()
        start = day.atTime(9, 0).atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli()
    }

    private fun item(id: String, at: Long = start) = JSONObject().put("id", id).put("start", at).put("end", at + 1_800_000)
        .put("activity", "wander").put("goal", "看看窗外").put("message", "想在约定的时间一起看看窗外")
        .put("checks", JSONArray()).put("targets", JSONArray())
    private fun save(vararg items: JSONObject, version: Int = 0) = time.savePlan(role, JSONObject()
        .put("date", date).put("expected_version", version).put("items", JSONArray(items.toList())), manual = true)
    private fun read() = PrivateTime(context).status(role, date, false).getJSONObject("plan")
    private fun JSONObject.slot(id: String) = getJSONArray("items").objects().first { it.getString("id") == id }
    private fun deliveries(at: Long): List<Pair<String, String>> {
        val sent = mutableListOf<Pair<String, String>>()
        time.next(role, "appointment-test", at) { key, text -> sent += key to text; null }
        return sent
    }
    private fun rejected(message: String, block: () -> Unit) {
        try { block(); fail("应拒绝：$message") }
        catch (failure: IllegalArgumentException) { assertTrue(failure.message.orEmpty(), failure.message.orEmpty().contains(message)) }
    }

    @Test fun midnightPlanSurvivesAnExistingAppointmentAndOnlyClaimsOnce() {
        save(item("morning"))
        val midnight = LocalDate.parse(date).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli()
        val life = SubjectLife(context)
        val prompt = requireNotNull(life.next(role, "appointment-test", midnight + 60_000))
        assertEquals("daily-plan:$date", prompt.id)
        life.finish(prompt, "completed")
        assertNull(PrivateTime(context).dailyPlan(role, midnight + 120_000) { _, _ -> error("duplicate") })
        assertEquals(start, read().slot("morning").getLong("start"))
    }

    @Test fun userWakeShortcutAndAssistantContactKeepTheirOwnAuthors() {
        time.reserve(role, start, "主体打算联系", "other", "own", source = "contact")
        time.reserve(role, start, "用户选择唤醒", "other", "invite", source = "contact", userMessage = "一分钟后唤醒一次")
        val plan = PrivateTime(context).status(role, date, false).getJSONObject("plan")
        val own = plan.slot("own")
        val invite = plan.slot("invite")
        assertEquals("assistant", own.getString("author"))
        assertFalse(own.has("message"))
        assertFalse(PrivateTimePolicy.userMayEdit(own))
        assertEquals("user", invite.getString("author"))
        assertEquals("一分钟后唤醒一次", invite.getString("message"))
        assertTrue(PrivateTimePolicy.userMayEdit(invite))
        assertEquals("invite", PrivateTimePolicy.due(plan, start, invitationsOnly = true)?.slotId)
    }

    @Test fun editPersistsKeepsTheMessageAndOtherPlansAndOnlyDispatchesAtTheNewTime() {
        val before = save(item("move"), item("untouched", start + 3 * 3_600_000))
        val untouched = before.slot("untouched").toString()
        val moved = time.editAppointment(role, date, "move", before.getInt("version"), start + 3_600_000, start + 5_400_000)
        assertEquals(before.getInt("version") + 1, moved.getInt("version"))
        val persisted = read()
        assertEquals(start + 3_600_000, persisted.slot("move").getLong("start"))
        assertEquals("想在约定的时间一起看看窗外", persisted.slot("move").getString("message"))
        assertEquals("user", persisted.slot("move").getString("author"))
        assertEquals("calendar", persisted.slot("move").getString("reservation_source"))
        assertEquals(untouched, persisted.slot("untouched").toString())
        assertTrue(deliveries(start).isEmpty())
        val atNewTime = deliveries(start + 3_600_000)
        assertEquals(1, atNewTime.size)
        assertTrue(atNewTime.single().second.contains("想在约定的时间一起看看窗外"))
        assertTrue(deliveries(start + 3_600_001).isEmpty())
    }

    @Test fun deletingCancelsWakeAcrossInstancesAndRetainsTheOriginalRecord() {
        val before = save(item("remove"))
        val otherInstance = PrivateTime(context)
        otherInstance.status(role, date, false) // Prime the shared read cache before the mutation.
        time.deleteAppointment(role, date, "remove", before.getInt("version"))
        val persisted = otherInstance.status(role, date, false).getJSONObject("plan")
        assertEquals("cancelled", persisted.slot("remove").getString("status"))
        assertEquals(start, persisted.slot("remove").getLong("start"))
        assertEquals("想在约定的时间一起看看窗外", persisted.slot("remove").getString("message"))
        assertTrue(deliveries(start).isEmpty())
        assertTrue(deliveries(start + 1_800_000).isEmpty())
        assertTrue(time.history(role, 0).toString().contains("cancelled"))
    }

    @Test fun staleDialogAndAlreadyDeliveredActivityCannotOverwriteNewProgress() {
        val before = save(item("move"))
        save(item("other", start + 3 * 3_600_000), version = before.getInt("version"))
        val current = read().toString()
        rejected("已发生变化") { time.editAppointment(role, date, "move", before.getInt("version"), start + 3_600_000, start + 5_400_000) }
        rejected("已发生变化") { time.deleteAppointment(role, date, "move", before.getInt("version")) }
        assertEquals(current, read().toString())
        assertEquals(1, deliveries(start).size)
        val delivered = read()
        rejected("已启动") { time.editAppointment(role, date, "move", delivered.getInt("version"), start + 3_600_000, start + 5_400_000) }
        rejected("已启动") { time.deleteAppointment(role, date, "move", delivered.getInt("version")) }
        assertEquals(delivered.toString(), read().toString())
    }

    @Test fun conflictingEditLeavesTheOriginalTimeAndVersionIntact() {
        val full = start + 2 * 3_600_000
        val before = save(item("move"), item("one", full), item("two", full))
        rejected("格子已满") { time.editAppointment(role, date, "move", before.getInt("version"), full, full + 1_800_000) }
        assertEquals(before.toString(), read().toString())
        assertEquals(1, deliveries(start).size)
    }
}
