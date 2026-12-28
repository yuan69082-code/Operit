package com.ai.assistance.operit.ui.features.settings.screens

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivitySchedulePresentationTest {
    @Test fun confirmedZeroAndConfirmedTwoOverrideTheCompatibilityPauseFlag() {
        val zero = activitySchedulePresentation(calendarReceipt(0, "contact"))
        val two = activitySchedulePresentation(calendarReceipt(2, "contact"))
        assertEquals("当时没有待取消的主动联系预约", zero.label)
        assertEquals("已取消 2 条主动联系预约", two.label)
        assertFalse(two.showTime)
        assertEquals("已取消 2 条探索预约", activitySchedulePresentation(calendarReceipt(2, "exploration")).label)
        assertEquals("已取消 2 条探索预约",
            activitySchedulePresentation(calendarReceipt(2, "exploration").apply { remove("paused") }).label)
        assertEquals("当时没有待取消的探索预约",
            activitySchedulePresentation(calendarReceipt(0, "exploration").apply { remove("source") }).label)
    }

    @Test fun oldPauseCanStillBeShownWithoutAnInventedCount() {
        val pause = JSONObject().put("paused", true).put("schedule_kind", "exploration")
        assertEquals("已暂停后续探索安排", activitySchedulePresentation(pause).label)
        val unavailable = "这次安排的结果暂时无法核对"
        assertEquals(unavailable, activitySchedulePresentation(calendarReceipt("2", "exploration")).label)
        assertEquals(unavailable, activitySchedulePresentation(calendarReceipt(2, "exploration").put("saved", false)).label)
        assertEquals(unavailable, activitySchedulePresentation(calendarReceipt(2, "unknown")).label)
        assertEquals(unavailable, activitySchedulePresentation(calendarReceipt(2, "contact").put("source", "exploration")).label)
    }

    @Test fun legacyDayAndSurpriseAreNotShownAsAConfirmedSingleAppointment() {
        val calendar = JSONObject().put("at", 123L).put("schedule_kind", "contact").put("calendar", true).put("saved", true)
        val legacy = activitySchedulePresentation(calendar.put("legacy_day", true))
        assertTrue(legacy.label.contains("旧回执"))
        assertFalse(legacy.showPurpose)
        val slot = JSONObject().put("start", 123L).put("source", "contact").put("goal", "合成留言")
        val scheduled = calendar.put("paused", false).put("purpose", "合成留言").put("reservation", slot)
        assertTrue(activitySchedulePresentation(scheduled).showPurpose)
        assertFalse(activitySchedulePresentation(scheduled.apply { slot.put("surprise", true) }).showPurpose)
    }

    @Test fun anOrdinarySavedAppointmentKeepsItsTime() {
        val saved = JSONObject().put("at", 123L).put("schedule_kind", "contact")
        val receipt = activitySchedulePresentation(saved)
        assertEquals("已保存的主动联系安排", receipt.label)
        assertTrue(receipt.showTime)
        assertTrue(receipt.showPurpose)
        assertEquals("这次安排的结果暂时无法核对", activitySchedulePresentation(saved.put("saved", false)).label)
    }

    private fun calendarReceipt(count: Any, source: String) = JSONObject()
        .put("calendar", true).put("saved", true).put("paused", true)
        .put("cancelled", count).put("source", source).put("schedule_kind", source)
}
