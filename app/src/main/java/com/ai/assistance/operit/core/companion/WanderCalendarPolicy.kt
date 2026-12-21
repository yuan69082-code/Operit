package com.ai.assistance.operit.core.companion

import org.json.JSONObject
import java.time.LocalDate
import kotlin.random.Random

/** A wander needs a continuous gap, even where a second ordinary reservation would fit. */
internal object WanderCalendarPolicy {
    const val TITLE = "无目的漫游与未解念头"
    const val MINUTE = 60_000L
    private const val GRID = PrivateTimePolicy.GRID_MINUTES * MINUTE

    /** The recorded occurrence, including a cancellation or move, supersedes the rule. */
    fun project(date: LocalDate, rules: List<JSONObject>, items: List<JSONObject>): List<JSONObject> {
        val recorded = items.mapTo(mutableSetOf()) { it.getString("id") }
        return rules.mapNotNull { rule ->
            if (CalendarRepeatPolicy.occurrence(rule, date, true) != date) return@mapNotNull null
            val item = CalendarRepeatPolicy.item(rule, date)
            if (item.getString("id") in recorded) return@mapNotNull null
            item.put("status", "planned").put("author", rule.optString("author", "user"))
        }
    }

    /** Do not let unrelated conflicts between two as-yet unmaterialized rules block a day. */
    fun validate(recorded: List<JSONObject>, projected: List<JSONObject>, changed: JSONObject? = null) {
        PrivateTimePolicy.validateCapacity(recorded, changed)
        if (projected.isEmpty()) return
        val active = recorded.filter { it.optString("status") !in setOf("cancelled", "declined") }
        for (wander in active.filter { it.optString("activity") == "wander" }) {
            val start = wander.getLong("start")
            val end = wander.getLong("end")
            require(projected.none { it.getLong("start") < end && it.getLong("end") > start }) { "漫游与重复安排重叠" }
            for (cell in setOf(Math.floorDiv(start, GRID), Math.floorDiv(end - 1, GRID))) {
                require((active + projected).count { it.getLong("start") < (cell + 1) * GRID && it.getLong("end") > cell * GRID }
                    <= PrivateTimePolicy.GRID_CAPACITY) { "重复安排已占满此格，请调整漫游时间" }
            }
        }
        for (wander in projected.filter { it.optString("activity") == "wander" }) {
            require(active.none { it.getLong("start") < wander.getLong("end") && it.getLong("end") > wander.getLong("start") }) {
                "与重复漫游时间重叠"
            }
        }
    }

    fun choose(day: PrivateTimePolicy.Window, now: Long, minutes: Int, immediate: Boolean,
        items: List<JSONObject>, random: Random = Random.Default): Long {
        require(minutes in 1..1440) { "漫游时长应为 1 到 1440 分钟" }
        require(day.end > now) { "请选择今天或未来的日期" }
        require(!immediate || now >= day.start) { "立即漫游只能安排在今天" }
        val duration = minutes * MINUTE
        val taken = mutableListOf<Pair<Long, Long>>()
        val cells = mutableMapOf<Long, Int>()
        for (item in items) {
            if (item.optString("status") in setOf("cancelled", "declined")) continue
            val start = maxOf(item.getLong("start"), day.start)
            val end = minOf(item.getLong("end"), day.end)
            if (end <= start) continue
            taken += start to end
            // Two disjoint bookings in a quarter-hour also fill that cell.
            for (cell in Math.floorDiv(start, GRID)..Math.floorDiv(end - 1, GRID)) {
                val count = (cells[cell] ?: 0) + 1
                cells[cell] = count
                if (count == PrivateTimePolicy.GRID_CAPACITY) taken += cell * GRID to (cell + 1) * GRID
            }
        }
        if (immediate) {
            require(now + duration <= day.end && taken.none { (s, e) -> s < now + duration && e > now }) {
                "从现在起没有连续的 ${minutes} 分钟空档，请缩短时长或另选时间"
            }
            return now
        }
        val candidates = mutableListOf<Long>()
        var cursor = maxOf(day.start, now)
        for ((start, end) in taken.sortedBy { it.first } + (day.end to day.end)) {
            if (start - cursor >= duration) {
                val first = Math.floorDiv(cursor + MINUTE - 1, MINUTE) * MINUTE
                val last = start - duration
                // Keep exact-fit gaps that happen to begin between minute boundaries.
                if (first > last) candidates += cursor
                else for (at in first..last step MINUTE) candidates += at
            }
            cursor = maxOf(cursor, end)
        }
        require(candidates.isNotEmpty()) { "当天没有连续的 ${minutes} 分钟空档，请缩短时长或另选日期" }
        return candidates.random(random)
    }

    /** Never infer a successful tool result from the passage of time. */
    fun finish(item: JSONObject, now: Long, outcome: String, error: String = "") {
        if (item.optString("status") in PrivateTimePolicy.terminal || item.optString("pause_reason") == "explicit") return
        val expired = now >= item.getLong("end")
        when {
            outcome == "failed" -> item.put("status", "failed").put("failure", error.take(1200)).put("failure_at", now)
            item.optString("status") == "failed" -> return
            expired && !item.optBoolean("started") -> item.put("status", "cancelled").put("pause_reason", "missed")
            expired -> item.put("status", "completed").put("pause_reason", "time_expired")
            outcome != "completed" -> item.put("status", "paused").put("pause_reason", outcome)
            item.optString("status") != "working" -> item.put("status", "completed")
        }
        item.put("failure_pending", false)
    }
}
