package com.ai.assistance.operit.ui.features.settings.screens

import org.json.JSONObject

internal data class ActivitySchedulePresentation(
    val label: String,
    val showTime: Boolean,
    val showPurpose: Boolean,
)

/** A saved calendar cancellation is a receipt, distinct from the legacy pause flag. */
internal fun activitySchedulePresentation(record: JSONObject): ActivitySchedulePresentation {
    val source = record.optString("schedule_kind")
    val kind = when (source) {
        "contact" -> "主动联系"
        "exploration" -> "探索"
        "idle" -> "空闲接续"
        else -> ""
    }
    val unavailable = ActivitySchedulePresentation("这次安排的结果暂时无法核对", showTime = false, showPurpose = false)
    if (record.has("saved") && record.opt("saved") != true) return unavailable
    val calendar = record.opt("calendar")
    if (record.has("cancelled")) {
        if (calendar != true || record.opt("saved") != true || source !in setOf("contact", "exploration") ||
            record.has("items") || record.has("reservation") ||
            if (record.has("source")) record.optString("source") != source else record.opt("paused") != true
        ) return unavailable
        val rawCount = record.opt("cancelled") as? Number ?: return unavailable
        val count = rawCount.toInt().takeIf { it >= 0 && it.toDouble() == rawCount.toDouble() } ?: return unavailable
        val label = if (count == 0) "当时没有待取消的${kind}预约" else "已取消 $count 条${kind}预约"
        return ActivitySchedulePresentation(label, showTime = false, showPurpose = false)
    }
    if (calendar == true) {
        val reservation = record.optJSONObject("reservation")
        if (record.opt("saved") != true) return unavailable
        if (reservation == null) {
            if (record.optJSONArray("items") == null && record.opt("legacy_day") != true) return unavailable
            return ActivitySchedulePresentation("旧回执未单独标明这次${kind}预约，请在时间表中核对", showTime = false, showPurpose = false)
        }
        if (record.opt("paused") != false || reservation.optString("source") != source ||
            reservation.optLong("start") <= 0 || reservation.optLong("start") != record.optLong("at") ||
            reservation.optString("goal") != record.optString("purpose") ||
            reservation.optBoolean("locked") || reservation.optBoolean("surprise") || reservation.optBoolean("_calendar_remote")
        ) return unavailable
    }
    if (calendar != null && calendar !is Boolean) return unavailable
    if (calendar != true && record.opt("paused") == true) {
        return ActivitySchedulePresentation("已暂停后续${kind}安排", showTime = false, showPurpose = false)
    }
    val hasTime = record.optLong("at") > 0
    if (!hasTime) return unavailable
    return ActivitySchedulePresentation("已保存的${kind}安排", showTime = true, showPurpose = true)
}
