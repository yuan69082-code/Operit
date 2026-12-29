package com.ai.assistance.operit.ui.features.settings.screens

import com.ai.assistance.operit.core.companion.CalendarSurprises
import com.ai.assistance.operit.core.companion.PrivateTimePolicy
import org.json.JSONObject

internal data class AutonomyDaySummary(
    val current: List<JSONObject>,
    val recent: JSONObject?,
    val next: List<JSONObject>,
)

/** Selects entries for the displayed local day from the user-visible schedule. */
internal fun autonomyDaySummary(items: List<JSONObject>, now: Long): AutonomyDaySummary {
    val visible = items.filter { !CalendarSurprises.locked(it) && it.optString("status") != "cancelled" }
    val current = visible.filter {
        it.optString("status") !in PrivateTimePolicy.terminal && now in it.getLong("start") until it.getLong("end")
    }
    val recent = visible.filter {
        it.getLong("end") <= now || (it.getLong("start") <= now && it.optString("status") in PrivateTimePolicy.terminal)
    }.maxWithOrNull(compareBy({ minOf(it.getLong("end"), now) }, { it.getLong("start") }))
    val upcoming = visible.filter { it.optString("status") == "planned" && it.getLong("start") > now }
    val nextStart = upcoming.minOfOrNull { it.getLong("start") }
    return AutonomyDaySummary(current, recent, upcoming.filter { it.getLong("start") == nextStart })
}

internal data class AutonomyEventEvidence(
    val pause: String?,
    val progress: String?,
    val failure: String?,
    val resumeSaved: Boolean,
)

internal fun autonomyEventEvidence(item: JSONObject): AutonomyEventEvidence? {
    if (CalendarSurprises.locked(item)) return null
    val status = item.optString("status")
    val pause = if (status == "paused") {
        when (item.optString("pause_reason")) {
            "explicit" -> "明确选择暂停"
            "time_expired" -> "原安排时段已结束"
            "interrupted" -> "本次执行中断"
            else -> null
        }
    } else null
    val progress = (item.opt("progress") as? String)?.takeIf { it.isNotBlank() }
    val failure = (item.opt("failure") as? String)?.takeIf { it.isNotBlank() }
    val request = item.opt("manual_resume_requested") as? String
    val resumeSaved = status !in PrivateTimePolicy.terminal && !request.isNullOrBlank()
    if (pause == null && progress == null && failure == null && !resumeSaved) return null
    return AutonomyEventEvidence(pause, progress, failure, resumeSaved)
}

internal enum class AgendaPeriod(val label: String) {
    CONTINUING("从昨天接续"), MORNING("上午"), AFTERNOON("下午"), EVENING("晚上"),
}

/** The section follows the displayed zone and day, also when the device uses another zone. */
internal fun agendaPeriods(
    items: List<JSONObject>,
    date: java.time.LocalDate,
    zone: java.time.ZoneId,
): Map<AgendaPeriod, List<JSONObject>> = items.groupBy {
    val start = java.time.Instant.ofEpochMilli(it.getLong("start")).atZone(zone)
    when {
        start.toLocalDate().isBefore(date) -> AgendaPeriod.CONTINUING
        start.hour < 12 -> AgendaPeriod.MORNING
        start.hour < 18 -> AgendaPeriod.AFTERNOON
        else -> AgendaPeriod.EVENING
    }
}.toSortedMap()
