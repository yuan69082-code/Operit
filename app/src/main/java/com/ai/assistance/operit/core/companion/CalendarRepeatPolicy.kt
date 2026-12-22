package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** Calendar arithmetic only: local dates, never a fixed 24-hour timer. */
internal object CalendarRepeatPolicy {
    fun validate(r: JSONObject) {
        require(!r.has("surprise") && !r.has("locked")) { "惊喜只支持一次，不能设为重复安排" }
        val from = LocalDate.parse(r.getString("from"))
        if (r.has("anchor")) LocalDate.parse(r.getString("anchor"))
        val until = r.optString("until").takeIf { it.isNotBlank() }?.let(LocalDate::parse)
        require(until == null || until >= from) { "结束日期不能早于开始日期" }
        require(LocalTime.parse(r.getString("end")) > LocalTime.parse(r.getString("start"))) { "结束时间须晚于开始时间；跨日请分开安排" }
        ZoneId.of(r.getString("zone"))
        require(r.optString("activity", "other") in setOf("other", "wander")) { "重复日程可安排普通事项或漫游" }
        require(r.getString("message").isNotBlank()) { "请填写叫醒留言" }
        require(r.getString("frequency") in setOf("daily", "weekly", "interval", "monthly", "yearly", "dates")) { "请选择每天、每周、每隔几天、每月、每年或指定日期" }
        if (r.getString("frequency") == "dates") {
            val dates = r.getJSONArray("dates").let { a -> (0 until a.length()).map { LocalDate.parse(a.getString(it)) } }
            require(dates.isNotEmpty() && dates.size <= 366 && dates.distinct().size == dates.size) { "请填写1～366个不重复的指定日期" }
            require(dates.all { it >= from && (until == null || it <= until) }) { "指定日期须在开始和结束日期之间" }
        }
        if (r.getString("frequency") == "interval") require(r.getInt("every") in 1..3650) { "间隔天数须为 1～3650" }
        if (r.getString("frequency") == "weekly") {
            val days = r.getJSONArray("days").let { a -> (0 until a.length()).map(a::getInt) }
            require(days.isNotEmpty() && days.distinct().size == days.size && days.all { it in 1..7 }) { "请至少选一个星期，不能重复" }
        }
    }

    fun date(r: JSONObject, at: Long): LocalDate = Instant.ofEpochMilli(at).atZone(ZoneId.of(r.getString("zone"))).toLocalDate()
    fun start(r: JSONObject, date: LocalDate): Long = date.atTime(LocalTime.parse(r.getString("start"))).atZone(ZoneId.of(r.getString("zone"))).toInstant().toEpochMilli()
    fun end(r: JSONObject, date: LocalDate): Long = date.atTime(LocalTime.parse(r.getString("end"))).atZone(ZoneId.of(r.getString("zone"))).toInstant().toEpochMilli()

    /** Inclusive search; weekly uses at most seven checks, interval uses arithmetic. */
    fun occurrence(r: JSONObject, date: LocalDate, forward: Boolean): LocalDate? {
        val from = LocalDate.parse(r.getString("from"))
        val anchor = LocalDate.parse(r.optString("anchor", r.getString("from")))
        val until = r.optString("until").takeIf { it.isNotBlank() }?.let(LocalDate::parse)
        var d = if (forward) maxOf(date, from) else if (until != null) minOf(date, until) else date
        if (d < from || (until != null && d > until)) return null
        when (r.getString("frequency")) {
            "dates" -> {
                val dates = r.getJSONArray("dates").let { a -> (0 until a.length()).map { LocalDate.parse(a.getString(it)) } }
                d = (if (forward) dates.filter { it >= d }.minOrNull() else dates.filter { it <= d }.maxOrNull()) ?: return null
            }
            "monthly", "yearly" -> {
                // Clamp only this occurrence, always calculate from the original anchor:
                // Jan 31 -> Feb 28 -> Mar 31, and Feb 29 returns in the next leap year.
                val monthly = r.getString("frequency") == "monthly"
                var n = if (monthly) ChronoUnit.MONTHS.between(anchor.withDayOfMonth(1), d.withDayOfMonth(1)) else (d.year - anchor.year).toLong()
                fun at(index: Long) = if (monthly) anchor.plusMonths(index) else anchor.plusYears(index)
                var candidate = at(n)
                if (forward && candidate < d) candidate = at(++n)
                if (!forward && candidate > d) candidate = at(--n)
                d = candidate
            }
            "interval" -> {
                val n = r.getInt("every").toLong()
                val rem = Math.floorMod(ChronoUnit.DAYS.between(anchor, d), n)
                d = if (forward && rem != 0L) d.plusDays(n - rem) else if (!forward) d.minusDays(rem) else d
            }
            "weekly" -> {
                val days = r.getJSONArray("days").let { a -> (0 until a.length()).map(a::getInt) }
                repeat(7) { if (d.dayOfWeek.value !in days) d = d.plusDays(if (forward) 1 else -1) }
            }
        }
        return d.takeIf { it >= from && (until == null || it <= until) }
    }

    fun item(r: JSONObject, date: LocalDate): JSONObject = JSONObject()
        .put("id", "r-${r.getString("id")}-${r.getInt("revision")}-$date")
        .put("start", start(r, date)).put("end", end(r, date)).put("activity", r.optString("activity", "other"))
        .put("goal", r.getString("message")).put("message", r.getString("message"))
        .put("checks", JSONArray()).put("targets", JSONArray())

    fun recoveryLimit(duration: Long): Int = when {
        duration <= 30 * 60_000L -> 1
        duration <= LONG_WINDOW_MS -> 2
        else -> 3
    }
    // A long reservation used to wait up to a quarter of its length after a failure.
    // Keep the short-window rules and existing attempt cap. No timer or separate worker.
    const val LONG_WINDOW_MS = 90 * 60_000L
    const val WORK_INTERVAL_MS = 3 * 60_000L

    fun readyAt(start: Long, duration: Long, now: Long, attempts: Int, interrupted: Boolean): Long {
        if (duration > LONG_WINDOW_MS) {
            val delay = if (interrupted) 30_000L shl attempts.coerceIn(0, 2) else WORK_INTERVAL_MS
            return now + delay
        }
        return maxOf(now + 30_000, start + duration * (attempts + 1) / (recoveryLimit(duration) + 1))
    }

    const val GUARD_MS = 120_000L
    const val MIN_GAP_MS = 300_000L
    fun canRecover(now: Long, end: Long): Boolean = end - now > GUARD_MS
}
