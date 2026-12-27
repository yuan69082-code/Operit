package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.random.Random

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AutonomyNoteBook(
    role: String, pages: List<JSONObject>, initialKey: String?, zone: ZoneId, date: LocalDate,
    onClose: () -> Unit, onReservationChanged: () -> Unit,
) {
    // Keep the event identity when a background refresh inserts or removes another page.
    var currentKey by remember(role, initialKey, date) { mutableStateOf(initialKey ?: pages.firstOrNull()?.let(::clockItemKey)) }
    val index = pages.indexOfFirst { clockItemKey(it) == currentKey }
    AutonomySheet(
        date.format(DateTimeFormatter.ofPattern("M月d日")),
        onClose,
        scrollKey = currentKey,
        headerActions = {
            if (index >= 0 && pages.size > 1) {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.Center) {
                    TextButton(enabled = index > 0, onClick = { currentKey = clockItemKey(pages[index - 1]) }) { Text("上一张") }
                    Text("第 ${index + 1} 张，共 ${pages.size} 张", style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(vertical = 14.dp))
                    TextButton(enabled = index < pages.lastIndex, onClick = { currentKey = clockItemKey(pages[index + 1]) }) { Text("下一张") }
                }
                HorizontalDivider()
            }
        },
    ) {
        if (index < 0) Text(if (currentKey == null) "这一刻没有安排。" else "这条安排已发生变化，请返回查看最新安排。")
        else AnimatedContent(targetState = pages[index], contentKey = { clockItemKey(it) },
            transitionSpec = { (slideInVertically { it / 12 } + fadeIn()) togetherWith
                (slideOutVertically { -it / 12 } + fadeOut()) }, label = "paper page") { item ->
            key(clockItemKey(item)) { AutonomyEventNote(role, item, zone, onReservationChanged) }
        }
    }
}

/** All text and controls remain native and selectable; only the paper is decoration. */
@Composable
internal fun AutonomyPaper(content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxWidth().padding(top = 13.dp, bottom = 12.dp)) {
        Column(Modifier.fillMaxWidth().drawWithCache {
            val edge = 2.dp.toPx()
            val fold = 30.dp.toPx()
            val paper = Path().apply {
                moveTo(12.dp.toPx(), edge)
                quadraticBezierTo(size.width * .38f, 0f, size.width - 12.dp.toPx(), edge)
                quadraticBezierTo(size.width - edge, edge, size.width - edge, 14.dp.toPx())
                lineTo(size.width - edge, size.height - fold)
                quadraticBezierTo(size.width - fold * .3f, size.height - fold * .25f, size.width - fold, size.height - edge)
                lineTo(12.dp.toPx(), size.height - edge)
                quadraticBezierTo(edge, size.height - edge, edge, size.height - 12.dp.toPx())
                lineTo(edge, 14.dp.toPx())
                quadraticBezierTo(edge, edge, 12.dp.toPx(), edge)
                close()
            }
            val curled = Path().apply {
                moveTo(size.width - fold, size.height - edge)
                quadraticBezierTo(size.width - fold * .65f, size.height - fold * .7f, size.width - edge, size.height - fold)
                quadraticBezierTo(size.width - fold * .2f, size.height - fold * .2f, size.width - fold, size.height - edge)
                close()
            }
            val random = Random(37)
            val fibers = List((size.width * size.height / 350).toInt().coerceAtMost(2400)) {
                Offset(random.nextFloat() * size.width, random.nextFloat() * size.height)
            }
            onDrawBehind {
                drawRoundRect(colors.onSurface.copy(alpha = .06f), topLeft = Offset(3.dp.toPx(), 8.dp.toPx()),
                    size = Size(size.width - 4.dp.toPx(), size.height), cornerRadius = CornerRadius(14.dp.toPx()))
                drawRoundRect(colors.surfaceContainerLow, topLeft = Offset(6.dp.toPx(), 5.dp.toPx()),
                    size = Size(size.width - 12.dp.toPx(), size.height), cornerRadius = CornerRadius(10.dp.toPx()))
                drawPath(paper, Brush.linearGradient(listOf(colors.surface, colors.surfaceContainerLow,
                    colors.surface), Offset.Zero, Offset(size.width, size.height)))
                clipPath(paper) {
                    fibers.forEachIndexed { i, p ->
                        drawLine(if (i % 2 == 0) colors.outline.copy(alpha = .065f) else colors.surface.copy(alpha = .65f),
                            p, p + Offset(1.6.dp.toPx(), .35.dp.toPx()), .45.dp.toPx())
                    }
                }
                drawPath(curled, Brush.linearGradient(listOf(colors.outlineVariant, colors.surface, colors.surfaceContainerHigh),
                    Offset(size.width - fold, size.height - fold), Offset(size.width, size.height)))
            }
        }.padding(horizontal = 26.dp, vertical = 34.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp), content = content)
        Box(Modifier.align(Alignment.TopCenter).offset(y = (-10).dp).size(104.dp, 24.dp)
            .clip(RoundedCornerShape(2.dp)).background(Brush.linearGradient(listOf(
                colors.secondaryContainer.copy(alpha = .75f), colors.secondaryContainer,
                colors.secondaryContainer.copy(alpha = .6f)))))
    }
}
