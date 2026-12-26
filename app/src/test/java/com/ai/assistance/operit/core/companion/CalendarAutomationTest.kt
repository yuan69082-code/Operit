package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.core.companion.PrivateTimePolicy.objects
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.services.ChatServiceCore
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class CalendarAutomationTest {
    private lateinit var context: Context
    private lateinit var role: String
    private lateinit var date: String
    private lateinit var time: PrivateTime
    private var at = 0L // 10:15, two days in the future; simulated dispatcher time.
    private val minute = 60_000L
    @Before fun setup(): Unit = runBlocking {
        context = RuntimeEnvironment.getApplication()
        role = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "重复日历测试"))
        InternalStateStore(context).configure(role, true)
        time = PrivateTime(context)
        time.configure(role, JSONObject().put("expected_version", 0).put("enabled", true)
            .put("start", "00:00").put("end", "00:00").put("zone", "Asia/Shanghai"))
        val day = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(2)
        date = day.toString(); at = day.atTime(10, 15).atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli()
    }
    private fun item(id: String, start: Long = at, end: Long = at + 15 * minute) = JSONObject()
        .put("id", id).put("start", start).put("end", end).put("activity", "other")
        .put("goal", "读取资料").put("message", "到点继续读资料").put("checks", JSONArray()).put("targets", JSONArray())
    private fun save(vararg items: JSONObject) = time.savePlan(role, JSONObject().put("date", date)
        .put("expected_version", time.status(role, date, false).optJSONObject("plan")?.optInt("version") ?: 0)
        .put("items", JSONArray(items.toList())), manual = true)
    private fun plan() = time.status(role, date, false).getJSONObject("plan")
    private fun progress(id: String, status: String) = time.progress(role, JSONObject().put("date", date)
        .put("expected_version", plan().getInt("version")).put("slot_id", id).put("status", status).put("note", "明确选择"))
    private fun next(now: Long) = time.next(role, "test-chat", now) { id, text -> SubjectLife.Work(role, "test-chat", id, text) }
    private fun rule() = JSONObject().put("frequency", "daily").put("from", date).put("until", "")
        .put("start", "10:15").put("end", "10:30").put("zone", "Asia/Shanghai")
        .put("message", "每日读取资料").put("every", 1).put("days", JSONArray(listOf(1)))

    @Test fun assistantCanCreateRepeatsWithoutImpersonatingAUser() = runBlocking {
        val saved = kotlinx.coroutines.withContext(com.ai.assistance.operit.data.preferences.AssistantScope.executionContext(role)) {
            CalendarRepeats(context).save(role, 0, rule(), at - minute)
        }
        assertEquals("assistant", saved.getJSONArray("rules").getJSONObject(0).getString("author"))
        val item = plan().getJSONArray("items").getJSONObject(0)
        assertEquals("assistant", item.getString("author"))
        assertFalse(item.has("message"))
        assertEquals("每日读取资料", item.getString("goal"))
    }

    @Test fun repeatingMoveAsksForScopeThenMovesOnlyTheChosenOccurrence() {
        val repeats = CalendarRepeats(context)
        val saved = repeats.save(role, 0, rule(), at - minute)
        assertEquals("user", saved.getJSONArray("rules").getJSONObject(0).getString("author"))
        val original = plan()
        val occurrence = original.getJSONArray("items").getJSONObject(0)
        assertEquals("user", occurrence.getString("author"))
        assertEquals("每日读取资料", occurrence.getString("message"))
        val id = occurrence.getString("id")
        val a = JSONObject().put("date", date).put("slot_id", id).put("expected_version", original.getInt("version"))
            .put("start", at + 86_400_000).put("end", at + 86_400_000 + 15 * minute)
        val changes = CalendarAppointmentChanges(context)
        assertEquals("scope_required", changes.edit(role, a).getString("status"))
        assertEquals(original.toString(), plan().toString())
        val moved = changes.edit(role, a.put("scope", "occurrence"))
        assertEquals("cancelled", time.planItem(role, date, id)!!.getString("status"))
        assertEquals("user", moved.getJSONArray("items").getJSONObject(0).getString("author"))
        repeats.prepare(role, at - minute)
        assertEquals(1, plan().getJSONArray("items").length())
        assertEquals(1, repeats.read(role).getJSONArray("rules").length())
        // Moving back is a new reservation; the cancelled source remains historical.
        val movedItem = moved.getJSONArray("items").getJSONObject(0)
        changes.edit(role, JSONObject().put("date", moved.getString("date")).put("slot_id", movedItem.getString("id"))
            .put("expected_version", moved.getInt("version")).put("scope", "occurrence")
            .put("start", at + minute).put("end", at + 16 * minute))
        assertEquals(1, plan().getJSONArray("items").objects().count { it.getString("status") == "planned" })
    }

    @Test fun invalidMoveLeavesBothDaysAndRuleUnchanged() {
        val repeats = CalendarRepeats(context)
        repeats.save(role, 0, rule(), at - minute)
        val original = plan()
        val tomorrow = LocalDate.parse(date).plusDays(1).toString()
        time.savePlan(role, JSONObject().put("date", tomorrow).put("expected_version", 0).put("items", JSONArray()
            .put(item("one", at + 86_400_000, at + 86_400_000 + 15 * minute))
            .put(item("two", at + 86_400_000, at + 86_400_000 + 15 * minute))), manual = true)
        val before = time.status(role, tomorrow, false).getJSONObject("plan").toString()
        val rules = repeats.read(role).toString()
        for (scope in listOf("occurrence", "following")) {
            val failure = runCatching { CalendarAppointmentChanges(context).edit(role, JSONObject().put("date", date)
                .put("slot_id", original.getJSONArray("items").getJSONObject(0).getString("id"))
                .put("expected_version", original.getInt("version")).put("scope", scope)
                .put("start", at + 86_400_000).put("end", at + 86_400_000 + 15 * minute)) }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertEquals(original.toString(), plan().toString())
            assertEquals(before, time.status(role, tomorrow, false).getJSONObject("plan").toString())
            assertEquals(rules, repeats.read(role).toString())
        }
    }

    @Test fun seriesEditAfterSingleMoveUsesTheOriginalRepeatDate() {
        val repeats = CalendarRepeats(context)
        repeats.save(role, 0, rule().put("frequency", "weekly")
            .put("days", JSONArray(listOf(LocalDate.parse(date).dayOfWeek.value))), at - minute)
        val original = plan()
        val changes = CalendarAppointmentChanges(context)
        val moved = changes.edit(role, JSONObject().put("date", date)
            .put("slot_id", original.getJSONArray("items").getJSONObject(0).getString("id"))
            .put("expected_version", original.getInt("version")).put("scope", "occurrence")
            .put("start", at + 86_400_000L).put("end", at + 86_400_000L + 15 * minute))
        val movedItem = moved.getJSONArray("items").getJSONObject(0)
        assertEquals(date, movedItem.getString("repeat_date"))
        val saved = changes.edit(role, JSONObject().put("date", moved.getString("date"))
            .put("slot_id", movedItem.getString("id")).put("expected_version", moved.getInt("version"))
            .put("scope", "following").put("start", at + 2 * 86_400_000L)
            .put("end", at + 2 * 86_400_000L + 15 * minute))
        val rule = saved.getJSONArray("rules").getJSONObject(0)
        val target = LocalDate.parse(date).plusDays(2)
        assertEquals(target.dayOfWeek.value, rule.getJSONArray("days").getInt(0))
        assertEquals(target, CalendarRepeatPolicy.occurrence(rule, target, true))
        assertEquals(target.plusWeeks(1), CalendarRepeatPolicy.occurrence(rule, target.plusDays(1), true))
        assertEquals("cancelled", time.planItem(role, moved.getString("date"), movedItem.getString("id"))!!.getString("status"))
    }

    @Test fun assistantReschedulingPreservesTheUsersOriginalMessage() = runBlocking {
        val repeats = CalendarRepeats(context)
        val saved = repeats.save(role, 0, rule(), at - minute)
        val changed = JSONObject(saved.getJSONArray("rules").getJSONObject(0).toString())
            .put("message", "替换用户留言")
        val failure = kotlinx.coroutines.withContext(com.ai.assistance.operit.data.preferences.AssistantScope.executionContext(role)) {
            runCatching { repeats.save(role, saved.getInt("version"), changed, at - minute) }.exceptionOrNull()
        }
        assertTrue(failure is IllegalArgumentException)
        assertEquals(saved.toString(), repeats.read(role).toString())
    }

    @Test fun archiveBatchRollsBackTheFirstWriteIfTheSecondFails() {
        val store = CompanionStore(context)
        val failure = runCatching { store.activityTransaction(role) { archive ->
            archive.activityWrite("calendar_repeat_cursor", "batch", "active") {
                JSONObject().put("id", "batch").put("parent", "active")
            }
            error("second write failed")
        } }.exceptionOrNull()
        assertEquals("second write failed", failure?.message)
        assertNull(store.activityRead(role, "calendar_repeat_cursor", "batch"))
    }

    @Test fun repeatsAreIdempotentAndDeletingOnlyOneOccurrenceKeepsTheRule() {
        val repeats = CalendarRepeats(context)
        repeats.save(role, 0, rule(), at - minute)
        val initial = plan()
        repeats.prepare(role, at - minute)
        assertEquals(initial.toString(), plan().toString())
        val id = initial.getJSONArray("items").getJSONObject(0).getString("id")
        time.deleteAppointment(role, date, id, initial.getInt("version"))
        CalendarRepeats(context).prepare(role, at)
        assertEquals("cancelled", time.planItem(role, date, id)!!.getString("status"))
        assertEquals(1, repeats.read(role).getJSONArray("rules").length())
        repeats.prepare(role, at + 86_400_000L)
        val tomorrow = LocalDate.parse(date).plusDays(1).toString()
        assertEquals(1, time.status(role, tomorrow, false).getJSONObject("plan").getJSONArray("items").length())
    }

    @Test fun editingFutureRuleDoesNotRewriteAStartedOccurrence() {
        val repeats = CalendarRepeats(context)
        val saved = repeats.save(role, 0, rule(), at - minute)
        val work = requireNotNull(next(at))
        val original = time.slot(role, work.id)!!.second.getString("id")
        val changed = JSONObject(saved.getJSONArray("rules").getJSONObject(0).toString()).put("start", "11:15").put("end", "11:30")
        repeats.save(role, saved.getInt("version"), changed, at + minute)
        assertTrue(time.planItem(role, date, original)!!.getBoolean("started"))
        assertEquals("planned", time.planItem(role, date, original)!!.getString("status"))
        assertEquals(2, plan().getJSONArray("items").length())
    }

    @Test fun offlineDaysCoalesceToLatestWithoutRegeneratingCancelledOrOldDays() {
        val repeats = CalendarRepeats(context)
        repeats.save(role, 0, rule(), at - minute)
        val resumed = at + 3 * 86_400_000L + 16 * minute
        repeats.prepare(role, resumed)
        CalendarRecovery(context).sweep(role, resumed)
        repeats.prepare(role, resumed)
        val pending = CalendarRecovery(context).status(role).filter { it.getString("parent") == "pending" }
        assertEquals(1, pending.size)
        assertEquals(LocalDate.parse(date).plusDays(3).toString(), pending.single().getString("date"))
        assertEquals(1, time.status(role, LocalDate.parse(date).plusDays(4).toString(), false).getJSONObject("plan").getJSONArray("items").length())
    }

    @Test fun missingMessageDecisionDoesNotMislabelCompletedCalendarProgress() {
        save(item("reading"))
        val work = requireNotNull(next(at))
        val admitted = requireNotNull(time.slot(role, work.id))
        fun failure() = AutonomousResponseException("没有明确的主动消息或安静决定").apply {
            checkProgress(time, role, admitted)
        }
        assertNull(failure().completedSlotNotice)
        progress("reading", "completed")
        val error = failure()
        assertTrue(requireNotNull(error.completedSlotNotice).contains("进度已完成"))
        assertEquals("没有明确的主动消息或安静决定", error.message)
        time.finishAttempt(role, work.id, "failed", error.message.orEmpty(), at + minute)
        val row = requireNotNull(time.planItem(role, date, "reading"))
        assertEquals("completed", row.getString("status"))
        assertFalse(row.getBoolean("failure_pending"))
        assertNull(next(at + 2 * minute))
    }

    @Test fun delayedRecoveryCannotExecuteAt1030OrDisplaceThe1031Task() {
        save(item("A"), item("B", at + 16 * minute, at + 30 * minute))
        val original = requireNotNull(next(at))
        time.finishAttempt(role, original.id, "failed", "network stalled", at + 12 * minute)
        val recovery = requireNotNull(next(at + 12 * minute + 30_000))
        assertTrue(recovery.id.contains("recover:"))
        val turnClass = CompanionRuntime::class.java.declaredClasses.single { it.simpleName == "OwnedTurn" }
        val owner = turnClass.declaredConstructors.single { it.parameterCount == 6 }.apply { isAccessible = true }
            .newInstance(mock<ChatServiceCore>(), "test-chat", 123L, role, "wake-test", recovery.id)
        @Suppress("UNCHECKED_CAST")
        val owners = CompanionRuntime::class.java.getDeclaredField("owned").apply { isAccessible = true }.get(null) as AtomicReference<Any?>
        val previous = owners.getAndSet(owner)
        try {
            assertNull(CompanionRuntime.toolTimeDenial(context, "test-chat", "web_search", at + 13 * minute))
            assertNotNull(CompanionRuntime.toolTimeDenial(context, "test-chat", "web_search", at + 15 * minute))
            assertNull(CompanionRuntime.toolTimeDenial(context, "test-chat", "companion_life", at + 15 * minute))
        } finally { owners.set(previous) }
        time.finishAttempt(role, recovery.id, "paused", now = at + 15 * minute)
        assertNull(next(at + 15 * minute)) // One-minute gap is not enough to start catch-up.
        val b = requireNotNull(next(at + 16 * minute))
        assertEquals("B", time.slot(role, b.id)!!.second.getString("id"))
        progress("B", "completed")
        time.finishAttempt(role, b.id, "completed", now = at + 30 * minute)
        val catchup = requireNotNull(next(at + 30 * minute))
        val slot = time.slot(role, catchup.id)!!.second
        assertEquals("catchup", slot.getString("reservation_source"))
        assertEquals("$date:A", slot.getString("recovery_root"))
        assertTrue(catchup.text.contains("真实回执"))
    }

    @Test fun sevenHourDiaryContinuesOnlyFromFreshCheckpointsAndStopsAtCompletion() {
        save(item("journal", at, at + 420 * minute).put("activity", "diary"))
        var work = requireNotNull(next(at))
        var now = at
        val deliveries = mutableSetOf(work.id)
        repeat(5) { turn ->
            time.progress(role, JSONObject().put("date", date).put("slot_id", "journal")
                .put("expected_version", plan().getInt("version")).put("status", "working")
                .put("note", "已核对第 $turn 段，沿原记录继续"))
            now += minute
            time.finishAttempt(role, work.id, "completed", now = now)
            val row = CalendarRecovery(context).status(role).single()
            assertEquals(0, row.getInt("attempts"))
            assertNull(next(now + 3 * minute - 1))
            now += 3 * minute
            work = requireNotNull(next(now))
            assertTrue(deliveries.add(work.id))
            assertTrue(work.text.contains("真实回执"))
            assertEquals("journal", time.slot(role, work.id)!!.second.getString("id"))
        }
        progress("journal", "completed")
        time.finishAttempt(role, work.id, "completed", now = now + minute)
        assertNull(next(now + 10 * minute))
        assertTrue(CalendarRecovery(context).status(role).isEmpty())
    }

    @Test fun longFailureDoesNotWaitForAQuarterOfTheWindowOrReplayTheSameFailure() {
        save(item("journal", at, at + 420 * minute).put("activity", "diary"))
        val first = requireNotNull(next(at))
        val failedAt = at + 3 * minute
        time.finishAttempt(role, first.id, "failed", "网络中断", failedAt)
        assertNull(next(failedAt + 29_999))
        val retry = requireNotNull(next(failedAt + 30_000))
        assertTrue(retry.id.contains(":recover:"))
        assertTrue(retry.text.contains("结果未知"))
        time.finishAttempt(role, retry.id, "failed", "网络中断", failedAt + minute)
        assertEquals("blocked", CalendarRecovery(context).status(role).single().getString("parent"))
        assertNull(next(at + 120 * minute))
    }

    @Test fun longActivityHonoursChosenChecksAndPausedState() {
        save(item("work", at, at + 420 * minute).put("checks", JSONArray().put(at + 60 * minute)))
        val first = requireNotNull(next(at))
        progress("work", "working")
        time.finishAttempt(role, first.id, "completed", now = at + minute)
        assertNull(next(at + 5 * minute))
        val check = requireNotNull(next(at + 60 * minute))
        assertTrue(check.id.contains(":check:"))
        progress("work", "paused")
        time.finishAttempt(role, check.id, "completed", now = at + 61 * minute)
        assertNull(next(at + 70 * minute))
    }

    @Test fun unchangedNoteDoesNotBuyUnboundedWorkRounds() {
        save(item("work", at, at + 420 * minute))
        var work = requireNotNull(next(at))
        var now = at
        repeat(4) {
            progress("work", "working")
            time.finishAttempt(role, work.id, "completed", now = now + minute)
            now += 4 * minute
            work = requireNotNull(next(now))
        }
        progress("work", "working")
        time.finishAttempt(role, work.id, "completed", now = now + minute)
        assertNull(next(now + 10 * minute))
        val row = CalendarRecovery(context).status(role).single()
        assertEquals("blocked", row.getString("parent"))
        assertEquals(3, row.getInt("attempts"))
        assertEquals(1, row.getInt("work_steps"))
    }

    @Test fun explicitPauseIsNeverAutomaticallyResumed() {
        save(item("A"))
        val work = requireNotNull(next(at))
        progress("A", "paused")
        time.finishAttempt(role, work.id, "interrupted", now = at + 3 * minute)
        assertNull(next(at + 8 * minute))
        assertNull(next(at + 20 * minute))
        assertEquals("paused", CalendarRecovery(context).status(role).single().getString("parent"))
        assertEquals("explicit", time.planItem(role, date, "A")!!.getString("pause_reason"))
    }

    @Test fun sameErrorStopsAutomaticCallsButUserCanRequestAnotherAttempt() {
        save(item("A"))
        val first = requireNotNull(next(at))
        time.finishAttempt(role, first.id, "failed", "permission denied", at + minute)
        val retry = requireNotNull(next(at + 8 * minute))
        time.finishAttempt(role, retry.id, "failed", "permission denied", at + 9 * minute)
        val blocked = CalendarRecovery(context).status(role).single()
        assertEquals("blocked", blocked.getString("parent"))
        assertNull(next(at + 20 * minute))
        CalendarRecovery(context).retry(role, blocked.getString("id"))
        assertNotNull(next(at + 25 * minute))
    }

    @Test fun reminderResumesPausedProgressOnceAndNewPauseCancelsTheRequest() {
        save(item("A"))
        val work = requireNotNull(next(at))
        progress("A", "paused")
        time.updateItem(role, date, "A") { it.put("activity_ids", JSONArray(listOf("saved-step"))).put("progress", "已读前三段") }
        val recovery = CalendarRecovery(context)
        assertTrue(recovery.reminder(role).contains("A"))
        val first = recovery.request(role, date, "A")
        val again = recovery.request(role, date, "A")
        assertEquals(first.getString("manual_request_id"), again.getString("manual_request_id"))
        // A late completion callback from the old turn must not swallow the new reminder.
        time.finishAttempt(role, work.id, "interrupted", now = at + minute)
        val continued = requireNotNull(next(at + 2 * minute))
        assertTrue(continued.text.contains("先free_status"))
        assertTrue(continued.text.contains("用户点击了提醒"))
        assertEquals("saved-step", time.planItem(role, date, "A")!!.getJSONArray("activity_ids").getString(0))
        assertEquals("已读前三段", time.planItem(role, date, "A")!!.getString("progress"))
        progress("A", "paused")
        time.finishAttempt(role, continued.id, "interrupted", now = at + 3 * minute)
        assertNull(next(at + 10 * minute))
        assertFalse(time.planItem(role, date, "A")!!.has("manual_resume_requested"))
    }

    @Test fun manualCatchupUsesEditedContentAndCompletesTheOriginalWithItsReceiptsIntact() {
        save(item("A"))
        requireNotNull(next(at))
        progress("A", "paused")
        time.updateItem(role, date, "A") { it.put("activity_ids", JSONArray(listOf("original-receipt"))).put("progress", "已完成前半段") }
        CalendarEventEdits(context).edit(role, JSONObject().put("date", date).put("slot_id", "A")
            .put("expected_version", plan().getInt("version")).put("goal", "只核对余下两段"))
        CalendarRecovery(context).request(role, date, "A")
        val continued = requireNotNull(next(at + 20 * minute))
        val child = time.slot(role, continued.id)!!.second
        assertEquals("补做：只核对余下两段", child.getString("goal"))
        assertEquals("A", child.getJSONObject("recovery_previous").getString("id"))
        assertEquals("$date:A", child.getString("recovery_root"))
        val completed = progress(child.getString("id"), "completed")
        assertEquals(plan().getInt("version"), completed.getInt("version"))
        time.finishAttempt(role, continued.id, "completed", now = at + 22 * minute)
        val original = time.planItem(role, date, "A")!!
        assertEquals("completed", original.getString("status"))
        assertEquals(child.getString("id"), original.getJSONObject("recovered_by").getString("id"))
        assertEquals("original-receipt", original.getJSONArray("activity_ids").getString(0))
        assertTrue(CalendarRecovery(context).status(role).isEmpty())
    }

    @Test fun contentEditsEnforceOwnershipAndVersionWithoutClearingExecutionState() = runBlocking {
        save(item("user"))
        val assistantItem = item("assistant").apply { remove("message") }
        time.savePlan(role, JSONObject().put("date", date).put("expected_version", plan().getInt("version"))
            .put("items", JSONArray().put(assistantItem)))
        val edits = CalendarEventEdits(context)
        fun request(id: String) = JSONObject().put("date", date).put("slot_id", id).put("expected_version", plan().getInt("version")).put("goal", "新目标")
        val before = plan().toString()
        assertThrows(IllegalArgumentException::class.java) { edits.edit(role, request("assistant")) }
        assertEquals(before, plan().toString())
        time.updateItem(role, date, "user") { it.put("progress", "前半段已完成").put("activity_ids", JSONArray(listOf("receipt"))) }
        val stale = request("user")
        edits.edit(role, request("user"))
        assertThrows(IllegalArgumentException::class.java) { edits.edit(role, stale) }
        kotlinx.coroutines.withContext(com.ai.assistance.operit.data.preferences.AssistantScope.executionContext(role)) {
            edits.edit(role, request("user").put("goal", "主体调整后的目标"))
            edits.edit(role, request("assistant"))
            assertThrows(IllegalArgumentException::class.java) { edits.edit(role, request("user").put("message", "伪造留言")) }
        }
        val updated = time.planItem(role, date, "user")!!
        assertEquals("user", updated.getString("author"))
        assertEquals("到点继续读资料", updated.getString("message"))
        assertEquals("前半段已完成", updated.getString("progress"))
        assertEquals("receipt", updated.getJSONArray("activity_ids").getString(0))
    }

    @Test fun commentsKeepSignedAnchorsAfterEditingAndMovingAndOnlyAIReadAcknowledgesThem() = runBlocking {
        time.savePlan(role, JSONObject().put("date", date).put("expected_version", 0)
            .put("items", JSONArray().put(item("A").apply { remove("message") })))
        val comments = CalendarComments(context)
        val expected = plan().getInt("version")
        comments.add(role, date, "A", expected, 0, 2, "读取", "先看后半段")
        assertThrows(IllegalArgumentException::class.java) { comments.add(role, date, "A", expected, 0, 2, "读取", "迟到的草稿") }
        assertThrows(IllegalArgumentException::class.java) { comments.add(role, date, "A", plan().getInt("version"), 0, 2, "不符", "错误锚点") }
        assertEquals("user", comments.page(role, date, "A", 0).getJSONArray("items").getJSONObject(0).getString("author"))
        assertTrue(comments.reminder(role).isNotBlank())
        kotlinx.coroutines.withContext(com.ai.assistance.operit.data.preferences.AssistantScope.executionContext(role)) {
            assertThrows(IllegalStateException::class.java) { comments.add(role, date, "A", plan().getInt("version"), 0, 2, "读取", "冒写用户") }
            CalendarEventEdits(context).edit(role, JSONObject().put("date", date).put("slot_id", "A")
                .put("expected_version", plan().getInt("version")).put("goal", "核对后半段"))
            val moved = CalendarAppointmentChanges(context).edit(role, JSONObject().put("date", date).put("slot_id", "A")
                .put("expected_version", plan().getInt("version")).put("start", at + 86_400_000).put("end", at + 86_400_000 + 15 * minute))
            val id = moved.getJSONArray("items").getJSONObject(0).getString("id")
            val note = comments.page(role, moved.getString("date"), id, 0, true).getJSONArray("items").getJSONObject(0)
            assertEquals("读取资料", note.getString("source_text"))
            assertEquals("读取", note.getString("quote"))
            assertTrue(comments.reminder(role).isBlank())
        }
    }

    @Test fun assistantCanChooseToResumeWithoutImpersonatingAUser() = runBlocking {
        save(item("A")); requireNotNull(next(at)); progress("A", "paused")
        kotlinx.coroutines.withContext(com.ai.assistance.operit.data.preferences.AssistantScope.executionContext(role)) {
            CalendarRecovery(context).request(role, date, "A")
        }
        val work = requireNotNull(next(at + 2 * minute))
        assertTrue(work.text.contains("你明确选择"))
        assertFalse(work.text.contains("用户点击了提醒"))
    }

    @Test fun catchupCompletionClosesOriginalAndRetainsReceiptLinks() {
        save(item("A"))
        val first = requireNotNull(next(at))
        time.finishAttempt(role, first.id, "interrupted", now = at + 15 * minute)
        val catchup = requireNotNull(next(at + 20 * minute))
        val child = time.slot(role, catchup.id)!!.second
        assertEquals("A", child.getJSONObject("recovery_previous").getString("id"))
        progress(child.getString("id"), "completed")
        time.finishAttempt(role, catchup.id, "completed", now = at + 22 * minute)
        assertEquals("completed", time.planItem(role, date, "A")!!.getString("status"))
        assertEquals(child.getString("id"), time.planItem(role, date, "A")!!.getJSONObject("recovered_by").getString("id"))
        assertTrue(CalendarRecovery(context).status(role).isEmpty())
        assertNull(next(at + 40 * minute))
    }

    @Test fun recurringRuleRemovalCancelsOnlyFutureAndKeepsHistory() {
        val repeats = CalendarRepeats(context)
        val saved = repeats.save(role, 0, rule(), at - minute)
        val id = plan().getJSONArray("items").getJSONObject(0).getString("id")
        repeats.remove(role, saved.getInt("version"), saved.getJSONArray("rules").getJSONObject(0).getString("id"), at - minute)
        assertEquals("cancelled", time.planItem(role, date, id)!!.getString("status"))
        repeats.prepare(role, at + 86_400_000)
        assertEquals(0, repeats.read(role).getJSONArray("rules").length())
        assertTrue(time.status(role, LocalDate.parse(date).plusDays(1).toString(), false).isNull("plan"))
    }

    @Test fun threeAutomaticResumptionsAreAnUpperBoundAcrossCatchupSlots() {
        save(item("A"))
        var work = requireNotNull(next(at))
        var now = at + 15 * minute
        time.finishAttempt(role, work.id, "interrupted", now = now)
        repeat(3) {
            now += 5 * minute
            work = requireNotNull(next(now))
            now = time.slot(role, work.id)!!.second.getLong("end")
            time.finishAttempt(role, work.id, "interrupted", now = now)
        }
        assertNull(next(now + 10 * minute))
        assertEquals("blocked", CalendarRecovery(context).status(role).single().getString("parent"))
    }

    @Test fun missedDaysDoNotDiscardAnOlderTaskThatAlreadyMadeProgress() {
        CalendarRepeats(context).save(role, 0, rule(), at - minute)
        val first = requireNotNull(next(at))
        progress(time.slot(role, first.id)!!.second.getString("id"), "working")
        time.finishAttempt(role, first.id, "interrupted", now = at + 10 * minute)
        val later = at + 3 * 86_400_000L + 16 * minute
        CalendarRepeats(context).prepare(role, later)
        CalendarRecovery(context).sweep(role, later)
        val pending = CalendarRecovery(context).status(role)
        assertEquals(2, pending.size)
        assertTrue(pending.any { it.getString("date") == date && it.getJSONObject("item").getBoolean("started") })
    }

    @Test fun manualRetryInsideSameWindowHasANewDeliveryIdentity() {
        save(item("A"))
        val first = requireNotNull(next(at))
        time.finishAttempt(role, first.id, "failed", "offline", at + minute)
        val retry = requireNotNull(next(at + 8 * minute))
        time.finishAttempt(role, retry.id, "failed", "offline", at + 9 * minute)
        CalendarRecovery(context).retry(role, CalendarRecovery(context).status(role).single().getString("id"))
        val manual = requireNotNull(next(at + 10 * minute))
        assertNotEquals(retry.id, manual.id)
        assertEquals("A", time.slot(role, manual.id)!!.second.getString("id"))
    }

    @Test fun capacityConflictKeepsOriginalPlansAndShowsTheRuleError() {
        save(item("one"), item("two"))
        val before = plan().toString()
        val repeats = CalendarRepeats(context)
        repeats.save(role, 0, rule(), at - minute)
        assertEquals(before, plan().toString())
        assertTrue(repeats.errors(role).single().contains("最多两件"))
    }
}
