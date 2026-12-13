package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

private const val SIDE = 20

/** Input stays in the composable until a whole picture is submitted. A stroke
 * creates no game event, network traffic, model turn or chat history. */
@Composable
internal fun GameDrawing(ink: String, submit: ((String) -> Unit)?) {
    if (ink.length != SIDE * SIDE) {
        Text("这幅画的数据不完整，请先重新读取。", color = MaterialTheme.colorScheme.error)
        return
    }
    var dots by remember(ink) { mutableStateOf(ink) }
    var erase by remember { mutableStateOf(false) }
    var undo by remember(ink) { mutableStateOf(emptyList<String>()) }
    val paint = if (submit == null) Modifier else Modifier.pointerInput(erase) {
        awaitEachGesture {
            val first = awaitFirstDown(requireUnconsumed = false)
            first.consume()
            undo = (undo.takeLast(19) + dots)
            var previousX = -1
            var previousY = -1
            fun track(point: Offset) {
                val x = (point.x / size.width * SIDE).toInt().coerceIn(0, SIDE - 1)
                val y = (point.y / size.height * SIDE).toInt().coerceIn(0, SIDE - 1)
                if (x == previousX && y == previousY) return
                if (previousX < 0) { previousX = x; previousY = y }
                val n = max(abs(x - previousX), abs(y - previousY)).coerceAtLeast(1)
                val next = dots.toCharArray()
                for (j in 0..n) {
                    val cellX = previousX + ((x - previousX) * j.toFloat() / n).roundToInt()
                    val cellY = previousY + ((y - previousY) * j.toFloat() / n).roundToInt()
                    next[cellY * SIDE + cellX] = if (erase) '0' else '1'
                }
                previousX = x
                previousY = y
                dots = next.concatToString()
            }
            track(first.position)
            while (true) {
                val change = awaitPointerEvent().changes.firstOrNull { it.id == first.id } ?: break
                if (!change.pressed) break
                change.consume()
                track(change.position)
            }
        }
    }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Canvas(Modifier.widthIn(max = 340.dp).fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(12.dp))
            .background(Color(0xFFFFF7E9)).semantics {
                contentDescription = if (submit == null) "本轮画作" else "用手指在画板上涂画"
            }.then(paint)) {
            val unit = size.width / SIDE
            for (i in 0 until SIDE * SIDE) {
                val x = i % SIDE * unit
                val y = i / SIDE * unit
                if (dots[i] == '1') drawRect(Color(0xFF25343F), Offset(x, y), Size(unit + .5f, unit + .5f))
                else if (submit != null) drawCircle(Color(0x22463B22), .8.dp.toPx(), Offset(x + unit / 2, y + unit / 2))
            }
        }
    }
    if (submit != null) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween) {
        FilterChip(erase, { erase = !erase }, { Text("橡皮") })
        TextButton(onClick = { dots = undo.last(); undo = undo.dropLast(1) }, enabled = undo.isNotEmpty()) { Text("撤一笔") }
        Button(onClick = { submit("画 $dots") }, enabled = dots != ink && '1' in dots) { Text("送出画作") }
    }
}
