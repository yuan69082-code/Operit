package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.math.*

internal fun Density.clockHandleGap(ringRadius: Float) =
    (36.dp.toPx() * 720 / (PI * ringRadius)).toFloat().coerceAtMost(160f)

internal fun Modifier.clockGestures(
    day: ClockDay, arcs: List<ClockArc>, selection: MutableState<ClockPreview?>,
    vibrate: () -> Unit, onTap: (Int, String?) -> Unit, onDrop: (ClockPreview) -> Unit,
) = pointerInput(day.date, day.zone, selection) {
    val r = min(size.width, size.height) * .46f
    fun polar(position: Offset): ClockPoint {
        val x = position.x - size.width / 2f
        val y = position.y - size.height / 2f
        val minute = ((Math.toDegrees(atan2(y.toDouble(), x.toDouble())) + 450) % 360) * 4
        return ClockPoint(minute.toFloat(), hypot(x, y) / r)
    }

    awaitEachGesture {
        val down = awaitFirstDown()
        val from = polar(down.position)
        val selected = selection.value
        val handle = selected?.let { prior ->
            val arc = prior.arc
            arc.part(from.minute, clockHandleGap(arc.radius * r), true).takeIf {
                it != ClockPart.BODY && abs(from.radius - arc.radius) <= .12f &&
                    (prior.access != ClockAccess.END_ONLY || it == ClockPart.END)
            }
        }
        val hit = if (handle != null) requireNotNull(selected).arc else arcs.hit(from)
        down.consume()
        if (handle == null) {
            // Until the long press, a scrolling parent can still consume the movement.
            var finished = false
            val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                waitForUpOrCancellation().also { finished = true }
            }
            if (finished) {
                if (up != null) {
                    up.consume()
                    selection.value = null
                    if (from.radius in .48f..1f) onTap(from.minute.toInt().coerceIn(0, 1439), hit?.let { clockItemKey(it.item) })
                }
                return@awaitEachGesture
            }
        }
        if (hit == null) {
            selection.value = null
            return@awaitEachGesture
        }
        val access = clockAccess(hit.item, System.currentTimeMillis())
        if (access == ClockAccess.READ) {
            selection.value = null
            return@awaitEachGesture
        }
        val part = when {
            access == ClockAccess.END_ONLY -> ClockPart.END
            handle != null -> handle
            else -> hit.part(from.minute, clockHandleGap(hit.radius * r), selected = false)
        }
        if (handle == null) vibrate()
        val origin = day.preview(hit, part, 0f, System.currentTimeMillis())
        selection.value = origin
        val pressed = currentEvent.changes.singleOrNull()
        if (pressed == null || !pressed.pressed || pressed.id != down.id) {
            selection.value = null
            return@awaitEachGesture
        }
        var previous = polar(pressed.position).minute
        var delta = 0f
        var lastTick: Int? = null
        var released = false
        try {
            while (true) {
                val change = awaitPointerEvent().changes.singleOrNull() ?: break
                if (change.id != down.id || change.isConsumed) break
                change.consume()
                if (change.position.x !in 0f..size.width.toFloat() || change.position.y !in 0f..size.height.toFloat()) break
                val point = polar(change.position)
                if (point.radius < .25f) break
                delta += clockStep(previous, point.minute)
                previous = point.minute
                // A stationary long press selects the handles without rounding exact minutes.
                val motion = if (abs(delta) * PI * hit.radius * r / 720 < 2.dp.toPx()) 0f else delta
                // Recheck capacity once per tick and on release, not at pointer sampling rate.
                val tick = hit.snappedMinute(part, motion)
                if (change.pressed && tick == lastTick) continue
                lastTick = tick
                val preview = day.preview(hit, part, motion, System.currentTimeMillis())
                if (!change.pressed) {
                    released = true
                    selection.value = if (preview.canSubmit) null else origin
                    if (preview.canSubmit || preview.error != null) onDrop(preview)
                    break
                }
                selection.value = preview
            }
        } finally {
            if (!released) selection.value = null
        }
    }
}
