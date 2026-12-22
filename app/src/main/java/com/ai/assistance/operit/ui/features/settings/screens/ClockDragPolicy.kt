package com.ai.assistance.operit.ui.features.settings.screens

import com.ai.assistance.operit.core.companion.PrivateTimePolicy
import com.ai.assistance.operit.core.companion.WanderCalendarPolicy
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

internal enum class ClockAccess { READ, EDIT, END_ONLY, SUGGEST }
internal enum class ClockPart { START, BODY, END }

internal fun clockAccess(item: JSONObject, now: Long): ClockAccess = when {
    item.optBoolean("_calendar_remote") -> ClockAccess.READ
    PrivateTimePolicy.runningWander(item, now) -> ClockAccess.END_ONLY
    !PrivateTimePolicy.editableAppointment(item, now) -> ClockAccess.READ
    PrivateTimePolicy.userMayEdit(item) -> ClockAccess.EDIT
    item.optBoolean("surprise") -> ClockAccess.READ
    else -> ClockAccess.SUGGEST
}

internal fun wallMinute(at: Long, date: LocalDate, zone: ZoneId): Float {
    val local = Instant.ofEpochMilli(at).atZone(zone)
    return when {
        local.toLocalDate() < date -> 0f
        local.toLocalDate() > date -> 1440f
        else -> local.hour * 60f + local.minute + local.second / 60f
    }
}

internal data class ClockDay(
    val zone: ZoneId, val date: LocalDate, val items: List<JSONObject>,
    val projected: List<JSONObject> = emptyList(),
) {
    // Painting and hit testing must assign precisely the same ring to each event.
    fun arcs(): List<ClockArc> {
        val ends = floatArrayOf(-1f, -1f)
        return items.mapNotNull { item ->
            val start = wallMinute(item.getLong("start"), date, zone)
            val end = wallMinute(item.getLong("end"), date, zone)
            if (end <= start) return@mapNotNull null
            val lane = if (start >= ends[0]) 0 else 1
            ends[lane] = end
            ClockArc(item, start, end, .67f - lane * .12f)
        }
    }
}

/** Signed incremental motion. Crossing twelve o'clock must not jump across the whole day. */
internal fun clockStep(from: Float, to: Float): Float = (to - from + 2160f) % 1440f - 720f

internal data class ClockPoint(val minute: Float, val radius: Float)

internal data class ClockArc(val item: JSONObject, val start: Float, val end: Float, val radius: Float) {
    // Handles stay apart even for a minute-long slot. Drag deltas refer to the actual
    // endpoint, so pressing an enlarged handle never changes the appointment by itself.
    fun handles(gap: Float): Pair<Float, Float> {
        val mid = (start + end) / 2
        val half = ((end - start) / 2).coerceIn(gap, 720f - gap)
        return mid - half to mid + half
    }

    fun part(minute: Float, gap: Float, selected: Boolean): ClockPart {
        val (left, right) = if (selected) handles(gap) else start to end
        val edge = if (selected) gap * .55f else minOf(gap * .5f, (end - start) * .23f)
        return when {
            !selected && end - start < gap * .5f -> ClockPart.BODY
            abs(clockStep(left, minute)) <= edge -> ClockPart.START
            abs(clockStep(right, minute)) <= edge -> ClockPart.END
            else -> ClockPart.BODY
        }
    }

    fun snappedMinute(part: ClockPart, delta: Float): Int? {
        // Hold still to select an exact-minute appointment. Never round on a tap.
        if (delta == 0f) return null
        val grid = PrivateTimePolicy.GRID_MINUTES
        val anchor = if (part == ClockPart.END) end else start
        return ((anchor + delta) / grid).roundToInt() * grid
    }
}

internal fun List<ClockArc>.hit(point: ClockPoint): ClockArc? {
    fun distance(arc: ClockArc): Float {
        val angular = if (point.minute in arc.start..arc.end) 0f else
            minOf(abs(clockStep(point.minute, arc.start)), abs(clockStep(point.minute, arc.end)))
        return hypot(point.radius - arc.radius, (angular * PI / 720 * arc.radius).toFloat())
    }
    return minByOrNull(::distance)?.takeIf { distance(it) <= .095f }
}

internal data class ClockPreview(
    val arc: ClockArc, val access: ClockAccess, val part: ClockPart,
    val start: Long, val end: Long, val error: String? = null,
) {
    val changed get() = start != arc.item.getLong("start") || end != arc.item.getLong("end")
    val canSubmit get() = changed && error == null && access != ClockAccess.READ
}

internal fun ClockDay.preview(
    arc: ClockArc, part: ClockPart, delta: Float, now: Long,
): ClockPreview {
    val item = arc.item
    val access = clockAccess(item, now)
    val oldStart = item.getLong("start")
    val oldEnd = item.getLong("end")
    val original = ClockPreview(arc, access, part, oldStart, oldEnd)
    if (access == ClockAccess.READ) return original.copy(error = "这条安排已开始或结束")
    if (access == ClockAccess.END_ONLY && part != ClockPart.END)
        return original.copy(error = "进行中的漫游只能改结束时间")
    val minute = arc.snappedMinute(part, delta) ?: return original
    val dayStart = date.atStartOfDay(zone).toInstant().toEpochMilli()
    val dayEnd = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    if (oldStart < dayStart || oldEnd > dayEnd)
        return original.copy(error = "跨日安排请在便签里修改")
    if (minute !in 0..1440) return original.copy(error = "不能拖到另一天")
    val local = date.atStartOfDay().plusMinutes(minute.toLong())
    if (zone.rules.getValidOffsets(local).size != 1) return original.copy(error = "该时间不存在或有重复")
    val target = local.atZone(zone).toInstant().toEpochMilli()
    val start = if (part == ClockPart.END) oldStart else target
    val end = when (part) {
        ClockPart.BODY -> start + (oldEnd - oldStart)
        ClockPart.START -> oldEnd
        ClockPart.END -> target
    }
    val proposed = original.copy(start = start, end = end)
    if (!proposed.changed) return original
    val error = when {
        end > dayEnd -> "不能拖到另一天"
        end <= start -> "结束须晚于开始"
        end <= now || (access != ClockAccess.END_ONLY && start <= now) -> "请选择未来时间"
        item.getString("activity") == "wander" && end - start !in WanderCalendarPolicy.MINUTE..1440 * WanderCalendarPolicy.MINUTE ->
            "漫游时长应为 1 到 1440 分钟"
        wallMinute(end, date, zone) <= wallMinute(start, date, zone) -> "该时间在时钟上有重复"
        else -> {
            // The archive still checks capacity and the captured version under its write lock.
            val moved = JSONObject().put("start", start).put("end", end)
                .put("activity", item.getString("activity")).put("author", item.optString("author"))
                .put("status", item.getString("status")).put("reservation_source", item.optString("reservation_source"))
            try {
                WanderCalendarPolicy.validate(items.filterNot { it === item } + moved, projected, changed = moved)
                null
            } catch (conflict: IllegalArgumentException) { requireNotNull(conflict.message) }
        }
    }
    return proposed.copy(error = error)
}

internal fun appointmentChange(item: JSONObject, start: Long, end: Long, scope: String): JSONObject =
    JSONObject().put("date", item.getString("_calendar_date")).put("slot_id", item.getString("id"))
        .put("expected_version", item.getInt("_calendar_version")).put("start", start).put("end", end)
        .put("scope", scope)

internal fun ClockPreview.needsScope() =
    access == ClockAccess.EDIT && arc.item.optString("reservation_source").startsWith("repeat:")

internal fun ClockPreview.editRequest(scope: String): JSONObject {
    require(canSubmit && access in setOf(ClockAccess.EDIT, ClockAccess.END_ONLY))
    require(if (needsScope()) scope in setOf("occurrence", "following") else scope == "occurrence")
    return appointmentChange(arc.item, start, end, scope)
}

private val clockDragTime = DateTimeFormatter.ofPattern("HH:mm")

internal fun ClockPreview.range(zone: ZoneId): String {
    val from = Instant.ofEpochMilli(start).atZone(zone)
    val to = Instant.ofEpochMilli(end).atZone(zone)
    val endText = if (to.toLocalDate() > from.toLocalDate()) "24:00" else to.format(clockDragTime)
    return "${from.format(clockDragTime)} — $endText"
}

internal fun ClockPreview.suggestion(zone: ZoneId): String {
    val original = copy(start = arc.item.getLong("start"), end = arc.item.getLong("end"))
    val date = Instant.ofEpochMilli(original.start).atZone(zone).toLocalDate()
    return "可以把 $date ${original.range(zone)} 的这件事调整到 ${range(zone)} 吗？（${zone.id}）"
}
