package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CalendarActivityReceiptTest {
    private val role = "actor"
    private val date = "2027-01-02"
    private val slot = "contact:1:check"
    private val partId = "activity:schedule:key"
    private val rows = mutableMapOf<Pair<String, String>, JSONObject>()
    private val start = java.time.Instant.parse("2027-01-02T00:15:00Z").toEpochMilli()
    private fun item(id: String, source: String, goal: String) = JSONObject()
        .put("id", id).put("reservation_source", source).put("start", start).put("end", start + 900000L)
        .put("activity", if (source == "contact") "other" else "explore").put("goal", goal).put("status", "planned")

    private fun day(source: String = "contact") = JSONObject()
        .put("storage_kind", "private_time_plan").put("id", date).put("owner", role).put("parent", "calendar")
        .put("version", 9).put("date", date).put("zone", "Asia/Shanghai")
        .put("items", JSONArray().put(item("first", source, "同一时间的其他预约"))
            .put(item(slot, source, "核对原件"))
            .put(item("gift", "calendar", "不应显示的惊喜").put("locked", true).put("surprise", true)))

    private fun save(plan: JSONObject, source: String = "contact"): JSONObject {
        val response = CalendarActivityReceipt.reservation(role, plan, slot, source).put("schedule_kind", source)
        val content = CalendarActivityReceipt.content(role, JSONObject(response.toString()))
        val head = JSONObject().put("owner", role).put("source_chat", "chat").put("id", "activity").put("parent", "private")
        rows["activity" to "activity"] = head
        rows["activity_part" to partId] = JSONObject().put("owner", role).put("source_chat", "chat").put("parent", "activity")
            .put("id", partId).put("activity_id", "activity").put("storage_kind", "activity_part")
            .put("kind", "schedule").put("content", content)
        rows["private_time_plan" to date] = plan
        return content
    }

    private fun resolve() = CalendarActivityReceipt.resolve(role, partId) { kind, id -> rows[kind to id] }

    @Test fun historicalAndCurrentStatusSurviveProjectionWithoutConfusingPlanChanges() {
        for (source in listOf("contact", "exploration")) {
            for (status in listOf("planned", "working", "paused", "completed", "declined", "cancelled", "failed", "future-state")) {
                val plan = day(source)
                save(plan, source)
                plan.put("version", 10).getJSONArray("items").getJSONObject(1).put("status", status)
                val result = PrivateStateView.project(requireNotNull(resolve()))
                assertEquals("planned", result.getJSONObject("original").getString("status"))
                assertEquals(status, result.getJSONObject("current").getString("status"))
                assertEquals(if (status == "planned") "plan_changed" else "slot_changed", result.getString("state"))
                assertFalse(result.toString().contains("不应显示的惊喜"))
                if (status != "planned") {
                    plan.put("version", 9)
                    val conflict = requireNotNull(resolve())
                    assertEquals("unavailable", conflict.getString("state"))
                    assertFalse(conflict.has("current"))
                }
            }
        }
    }

    @Test fun withdrawnParentsAndUnverifiableCurrentSlotsDoNotRevealTargets() {
        val plan = day()
        save(plan)
        val head = rows.getValue("activity" to "activity")
        head.put("withdrawn", true)
        assertNull(resolve())
        head.put("withdrawn", false).put("owner", "other")
        assertNull(resolve())
        head.put("owner", role)
        val item = plan.put("version", 10).getJSONArray("items").getJSONObject(1)
        for (flag in listOf("withdrawn", "locked", "surprise", "_calendar_remote")) {
            item.put(flag, true).put("goal", "隐藏预约")
            val result = requireNotNull(resolve())
            assertEquals("unavailable", result.getString("state"))
            assertFalse(result.toString().contains("隐藏预约"))
            item.remove(flag)
        }
        item.remove("status")
        assertFalse(requireNotNull(resolve()).has("current"))
    }

    @Test fun onlyTheActualSlotIsShownAndTheDayIsNotChanged() {
        for (source in listOf("contact", "exploration")) {
            val plan = day(source)
            val before = plan.toString()
            val content = save(plan, source)
            assertEquals(before, plan.toString())
            assertEquals(start, content.getLong("at"))
            assertEquals("核对原件", content.getString("purpose"))
            assertFalse(content.getBoolean("paused"))
            assertFalse(content.has("items"))
            assertFalse(content.toString().contains("其他预约"))
            assertFalse(content.toString().contains("惊喜"))
            val receipt = requireNotNull(resolve())
            assertEquals("matched", receipt.getString("state"))
            assertEquals(slot, receipt.getJSONObject("original").getString("slot_id"))
            assertEquals(date, receipt.getJSONObject("current").getString("date"))
            val result = CalendarActivityReceipt.reservation(role, plan, slot, source).toString()
            val tool = if (source == "contact") "companion_schedule" else "companion_explore"
            val copy = CalendarActivityReceipt.operation(role, tool, result)
            assertEquals(slot, JSONObject(copy).getJSONObject("reservation").getString("slot_id"))
            assertFalse(copy.contains("其他预约"))
            assertFalse(copy.contains("惊喜"))
            assertEquals(result, CalendarActivityReceipt.operation(role, "another_tool", result))
        }
    }

    @Test fun anotherSlotAnEditAndACancellationAreDistinguishable() {
        val plan = day()
        save(plan)
        plan.put("version", 10).getJSONArray("items").getJSONObject(0).put("goal", "改的是另一项")
        assertEquals("plan_changed", resolve()?.getString("state"))
        val item = plan.put("version", 11).getJSONArray("items").getJSONObject(1)
        item.put("goal", "新的约定").put("start", start + 1000)
        val changed = requireNotNull(resolve())
        assertEquals("slot_changed", changed.getString("state"))
        assertEquals("核对原件", changed.getJSONObject("original").getString("goal"))
        assertEquals("新的约定", changed.getJSONObject("current").getString("goal"))
        plan.put("version", 12)
        item.put("status", "cancelled").put("moved_to", "2027-01-03")
        assertEquals("cancelled", resolve()?.getJSONObject("current")?.getString("status"))
        plan.getJSONArray("items").remove(1)
        assertEquals("unavailable", resolve()?.getString("state"))
        assertFalse(requireNotNull(resolve()).has("current"))
    }

    @Test fun wrongRoleDateSourceSurpriseOrRollbackCannotReplaceTheOriginal() {
        val plan = day()
        save(plan)
        for (key in listOf("owner", "date", "id", "parent", "version")) {
            val original = plan.get(key)
            plan.put(key, if (key == "version") 8 else "other")
            assertFalse(requireNotNull(resolve()).has("current"))
            plan.put(key, original)
        }
        val item = plan.put("version", 10).getJSONArray("items").getJSONObject(1)
        item.put("reservation_source", "other")
        assertFalse(requireNotNull(resolve()).has("current"))
        item.put("reservation_source", "contact").put("goal", "隐藏原文").put("surprise", true).put("locked", true)
        assertFalse(requireNotNull(resolve()).has("current"))
        assertFalse(requireNotNull(resolve()).toString().contains("隐藏原文"))
        assertFalse(CalendarActivityReceipt.reservation(role, plan, slot, "contact").has("reservation"))
    }

    @Test fun oldPlansWithdrawnPartsAndForeignWindowsCannotSelectAnAppointment() {
        val plan = day()
        save(plan)
        val part = rows.getValue("activity_part" to partId)
        part.put("withdrawn", true)
        assertNull(resolve())
        part.put("withdrawn", false).put("source_chat", "other")
        assertNull(resolve())
        part.put("source_chat", "chat").put("content", plan.put("calendar", true).put("saved", true))
        assertNull(resolve())
        assertNull(CalendarActivityReceipt.resolve("other", partId) { k, id -> rows[k to id] })
    }

    @Test fun oldCancellationsAreReadableWithoutRewritingTheOriginalOrInferringSlots() {
        val old = JSONObject().put("owner", role).put("kind", "schedule").put("content", JSONObject()
            .put("calendar", true).put("saved", true).put("schedule_kind", "exploration")
            .put("source", "exploration").put("cancelled", 2))
        val card = CalendarActivityReceipt.present(role, old).getJSONObject("content")
        assertFalse(card.has("paused"))
        assertEquals(CalendarActivityReceipt.State.CANCELLED, CalendarActivityReceipt.summary(card).state)
        assertTrue(card.getString("purpose").contains("2"))
        assertFalse(old.getJSONObject("content").has("paused"))
        assertSame(old, CalendarActivityReceipt.present("other", old))
        val wholeDay = day().put("calendar", true).put("saved", true).put("schedule_kind", "contact")
        old.put("content", wholeDay)
        val shown = CalendarActivityReceipt.present(role, old).getJSONObject("content")
        assertFalse(shown.has("items"))
        assertFalse(shown.has("reservation"))
        assertTrue(shown.getString("purpose").contains("未单独标明"))
        assertEquals(CalendarActivityReceipt.State.LEGACY_DAY, CalendarActivityReceipt.summary(shown).state)
        old.put("kind", "operation").put("content", JSONObject().put("actual_tool", "companion_schedule")
            .put("receipt", wholeDay.toString()).put("status", "completed"))
        assertFalse(CalendarActivityReceipt.present(role, old).toString().contains("不应显示的惊喜"))
        assertTrue(old.toString().contains("不应显示的惊喜"))
    }

    @Test fun cancellationNeverBecomesACreationAndIndependentSchedulesStayIntact() {
        for (n in listOf(0, 3)) {
            val cancelled = JSONObject().put("source", "contact").put("calendar", true).put("cancelled", n)
                .put("schedule_kind", "contact")
            val result = CalendarActivityReceipt.content(role, cancelled)
            assertFalse(result.has("paused"))
            assertEquals(n, result.getInt("cancelled"))
            assertFalse(result.has("reservation"))
            assertFalse(result.has("at"))
            val summary = CalendarActivityReceipt.summary(result)
            assertEquals(n, summary.cancelled)
            assertEquals(if (n == 0) CalendarActivityReceipt.State.NOTHING_TO_CANCEL else CalendarActivityReceipt.State.CANCELLED,
                summary.state)
            assertTrue(summary.title.contains(if (n == 0) "没有" else "3"))
            assertFalse(summary.title.contains("暂停"))
            assertNull(summary.at)
            assertNull(summary.purpose)
        }
        val legacy = JSONObject().put("paused", false).put("at", start).put("purpose", "保留单次预约")
        val expected = JSONObject(legacy.toString()).put("saved", true)
        assertEquals(expected.toString(), CalendarActivityReceipt.content(role, legacy).toString())
        assertFalse(legacy.has("saved"))
    }

    @Test fun mixedVersionsDistinguishAnActualPauseFromACalendarCancellation() {
        for (source in listOf("exploration", "contact")) {
            val c = JSONObject().put("schedule_kind", source).put("saved", true).put("paused", true)
                .put("at", start).put("purpose", "暂停前的旧目的")
            val paused = CalendarActivityReceipt.summary(c)
            assertEquals(CalendarActivityReceipt.State.PAUSED, paused.state)
            assertNull(paused.at)
            assertNull(paused.purpose)
            assertNull(paused.cancelled)
            c.put("calendar", true).put("cancelled", 3)
            val part = JSONObject().put("kind", "schedule").put("owner", role).put("content", c)
            val shown = CalendarActivityReceipt.present(role, part).getJSONObject("content")
            assertFalse(shown.has("paused"))
            assertEquals(3, CalendarActivityReceipt.summary(shown).cancelled)
            assertEquals(CalendarActivityReceipt.summary(c), CalendarActivityReceipt.summary(shown))
            assertTrue(c.getBoolean("paused"))
            val reservation = CalendarActivityReceipt.summary(save(day(source), source))
            assertEquals(CalendarActivityReceipt.State.SCHEDULED, reservation.state)
            assertEquals(start, reservation.at)
            assertEquals("核对原件", reservation.purpose)
            val independent = CalendarActivityReceipt.summary(JSONObject().put("schedule_kind", source)
                .put("saved", true).put("paused", false).put("at", start))
            assertEquals(CalendarActivityReceipt.State.SCHEDULED, independent.state)
        }
    }

    @Test fun badCountsAndConflictingReceiptsAreNotPausedOrSuccessful() {
        val c = JSONObject().put("calendar", true).put("saved", true).put("schedule_kind", "contact")
            .put("source", "contact").put("paused", true)
        for (bad in listOf(-1, 0.2, "7", 2147483648L, JSONObject.NULL)) {
            assertEquals(CalendarActivityReceipt.State.UNAVAILABLE, CalendarActivityReceipt.summary(c.put("cancelled", bad)).state)
        }
        c.put("cancelled", 3).put("source", "exploration")
        assertEquals(CalendarActivityReceipt.State.UNAVAILABLE, CalendarActivityReceipt.summary(c).state)
        c.put("source", "contact").put("saved", false)
        assertEquals(CalendarActivityReceipt.State.UNAVAILABLE, CalendarActivityReceipt.summary(c).state)
        assertEquals(CalendarActivityReceipt.State.UNAVAILABLE, CalendarActivityReceipt.summary(save(day()).put("cancelled", 1)).state)
    }
}
