package com.ai.assistance.operit.core.workflow

import java.util.Calendar
import java.util.TimeZone

/** The workflow UI's five-field schedule, including the relative steps used by released workflows. */
internal object WorkflowCron {
    private const val MINUTE_MS = 60_000L
    private const val HOUR_MS = 60 * MINUTE_MS
    private val whitespace = Regex("\\s+")

    /** A null interval means the next occurrence must be computed from the local calendar. */
    data class Occurrence(val atMillis: Long, val fixedIntervalMillis: Long?)

    fun next(expression: String, afterMillis: Long, zone: TimeZone = TimeZone.getDefault()): Occurrence? {
        val fields = expression.trim().split(whitespace)
        if (fields.size != 5) return null
        val (minute, hour, day, month, weekday) = fields
        if (day != "*" || month != "*") return null

        val calendar = Calendar.getInstance(zone).apply { timeInMillis = afterMillis }
        if (weekday == "*") {
            if (minute.startsWith("*/") && hour == "*") {
                return relativeStep(minute, MINUTE_MS, calendar)
            }
            if (minute == "0" && hour.startsWith("*/")) {
                return relativeStep(hour, HOUR_MS, calendar)
            }
        }

        val m = number(minute)?.takeIf { it in 0..59 } ?: return null
        val h = number(hour)?.takeIf { it in 0..23 } ?: return null
        if (weekday == "*") {
            // Keep the released first local time and its subsequent fixed 24-hour period.
            calendar.setClock(h, m)
            if (calendar.timeInMillis <= afterMillis) calendar.add(Calendar.DAY_OF_MONTH, 1)
            return calendar.timeInMillis.takeIf { it > afterMillis }?.let { Occurrence(it, 24 * HOUR_MS) }
        }

        val first = number(weekday.substringBefore('-')) ?: return null
        val last = number(weekday.substringAfter('-')) ?: return null
        if (first !in 0..7 || last !in first..7) return null
        val days = first..last
        // A missing local time (DST) or skipped civil date may consume this week's only slot.
        repeat(15) {
            val dow = calendar[Calendar.DAY_OF_WEEK] - Calendar.SUNDAY
            if (dow in days || (dow == 0 && 7 in days)) {
                val candidate = (calendar.clone() as Calendar).apply { setClock(h, m) }
                if (candidate.timeInMillis > afterMillis && candidate[Calendar.DAY_OF_WEEK] == calendar[Calendar.DAY_OF_WEEK] &&
                    candidate[Calendar.HOUR_OF_DAY] == h && candidate[Calendar.MINUTE] == m) {
                    return Occurrence(candidate.timeInMillis, null)
                }
            }
            calendar.add(Calendar.DAY_OF_MONTH, 1)
        }
        return null
    }

    private fun number(value: String): Int? =
        if (value.isNotEmpty() && value.all { it in '0'..'9' }) value.toIntOrNull() else null

    private fun Calendar.setClock(hour: Int, minute: Int) {
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, minute)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }

    private fun relativeStep(field: String, unitMillis: Long, calendar: Calendar): Occurrence? {
        val count = number(field.substring(2))?.takeIf { it > 0 } ?: return null
        val interval = count * unitMillis
        val afterMillis = calendar.timeInMillis
        if (afterMillis > Long.MAX_VALUE - interval) return null
        // A saved */15 created at 10:07 starts at 10:22. Do not align it to 10:15.
        calendar.timeInMillis = afterMillis + interval
        if (unitMillis == HOUR_MS) calendar.set(Calendar.MINUTE, 0)
        calendar.set(Calendar.SECOND, 0)
        return calendar.timeInMillis.takeIf { it > afterMillis }?.let { Occurrence(it, interval) }
    }
}
