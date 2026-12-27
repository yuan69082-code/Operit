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
    fun start(r: JSONObject, date: LocalDate): Long = PrivateTimePolicy.window(r, date).start
    fun end(r: JSONObject, date: LocalDate): Long = PrivateTimePolicy.window(r, date).end

    /** Inclusive search; weekly uses at most seven checks, interval uses arithmetic. */
    fun occurrence(r: JSONObject, date: LocalDate, forward: Boolean): LocalDate? {
        val zone = ZoneId.of(r.getString("zone"))
        val time = LocalTime.parse(r.getString("start"))
        if (LocalTime.parse(r.getString("end")).toNanoOfDay() / 1_000_000 <= time.toNanoOfDay() / 1_000_000) return null
        var candidate = date
        while (true) {
            val day = scheduledDate(r, candidate, forward) ?: return null
            if (day.atTime(time).atZone(zone).toLocalDate() == day) return day
            candidate = day.plusDays(if (forward) 1 else -1)
        }
    }

    private fun scheduledDate(r: JSONObject, date: LocalDate, forward: Boolean): LocalDate? {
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

    fun item(r: JSONObject, date: LocalDate): JSONObject {
        val w = PrivateTimePolicy.window(r, date)
        require(w.end > w.start) { "该日期没有可用的重复时段，请核对当地时间" }
        return JSONObject().put("id", "r-${r.getString("id")}-${r.getInt("revision")}-$date")
            .put("start", w.start).put("end", w.end).put("activity", r.optString("activity", "other"))
            .put("goal", r.getString("message")).put("message", r.getString("message"))
            .put("checks", JSONArray()).put("targets", JSONArray())
    }

    fun legacyEnd(r: JSONObject, day: LocalDate): Long =
        day.atTime(LocalTime.parse(r.getString("end"))).atZone(ZoneId.of(r.getString("zone"))).toInstant().toEpochMilli()

    /** Only the untouched offline ticket created by missed() can prove an old gap inversion.
     * A changed rule, prior work, or an unrelated corrupt interval is not permission to retry. */
    fun correctedMissedEnd(row: JSONObject, rules: List<JSONObject>, original: JSONObject? = null): Long? {
        if (row.optString("parent") != "pending" || row.optInt("version") != 1 || row.optInt("attempts", -1) != 0) return null
        val missedFields = setOf("id", "date", "slot_id", "item", "source", "attempts", "ready_at", "reason", "parent", "version", "storage_kind")
        if (row.keys().asSequence().any { it !in missedFields }) return null
        val source = row.optString("source")
        val rule = rules.singleOrNull { "repeat:${it.getString("id")}:${it.getInt("revision")}" == source } ?: return null
        if (rule.optString("activity") == "wander") return null
        val day = try { LocalDate.parse(row.optString("date")) } catch (_: java.time.format.DateTimeParseException) { return null }
        if (occurrence(rule, day, true) != day) return null
        val w = PrivateTimePolicy.window(rule, day)
        val oldEnd = legacyEnd(rule, day)
        if (oldEnd > w.start || w.end <= w.start || row.optLong("ready_at") != oldEnd || w.start < rule.optLong("created_at")) return null
        val expected = item(rule, day).put("end", oldEnd).put("author", rule.optString("author", "user"))
        if (expected.getString("author") != "user") expected.remove("message")
        val slot = expected.getString("id")
        if (row.optString("slot_id") != slot || row.optString("id") != "$day:$slot" ||
            InnerStructure.serialized(expected) != InnerStructure.serialized(row.optJSONObject("item"))) return null
        if (original != null) {
            // A restart can materialize the repaired appointment before another offline gap.
            // Only an untouched plan or the sweep's expiry marker is still the same omission.
            expected.put("end", w.end).put("reservation_source", source).put("notice_keys", JSONArray()).put("status", "planned")
            if (original.optString("pause_reason") == "time_expired") expected.put("status", "paused").put("pause_reason", "time_expired")
            if (InnerStructure.serialized(expected) != InnerStructure.serialized(original)) return null
        }
        return w.end
    }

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
