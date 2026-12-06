package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.ai.assistance.operit.core.companion.*
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.*
import org.json.JSONObject
import java.time.*
import java.time.format.DateTimeFormatter
import kotlin.math.*

private val clockPalette = listOf(Color(0xFF8C9F78), Color(0xFFD99F80), Color(0xFFA38CB9), Color(0xFF7FABB2))
private val clockTime = DateTimeFormatter.ofPattern("HH:mm")
private val clockDate = DateTimeFormatter.ofPattern("M月d日")
private fun clockItemKey(item: JSONObject) = "${item.getLong("start")}:${item.getString("id")}"
private fun eventColor(item: JSONObject) = clockPalette[Math.floorMod(item.getString("id").hashCode(), clockPalette.size)]
internal fun autonomyEventStatus(item: JSONObject): String = when (item.optString("status")) {
    "planned" -> "已安排"; "working" -> "进行中"; "paused" -> "已暂停"; "completed" -> "已完成"
    "cancelled" -> "已取消"; "declined" -> "已拒绝"; "failed" -> "未完成"; else -> "暂无进度"
}

/** Presentation only: refreshing a clock never schedules a wake or calls a model. */
@Composable
private fun rememberClockInstant(): State<Instant> = produceState(Instant.now()) {
    while (isActive) { value = Instant.now(); delay(1000) }
}

private data class ClockDay(val zone: ZoneId, val date: LocalDate, val items: List<JSONObject>)

@Composable
private fun rememberClockDay(role: String, selected: LocalDate?, revision: Int = 0): Pair<ClockDay?, String> {
    val context = LocalContext.current
    var day by remember(role, selected) { mutableStateOf<ClockDay?>(null) }
    var error by remember(role, selected) { mutableStateOf("") }
    LaunchedEffect(role, selected, revision) {
        while (isActive) {
            try {
                day = withContext(Dispatchers.IO) {
                    val time = PrivateTime(context)
                    val configuration = time.status(role, menu = false).optJSONObject("configuration")
                    val zone = if (configuration == null) ZoneId.systemDefault() else ZoneId.of(configuration.getString("zone"))
                    val date = selected ?: LocalDate.now(zone)
                    val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
                    val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                    // Preserve existing cross-midnight plans; no copying or migration of records.
                    val items = listOf(date.minusDays(1), date).flatMap { d ->
                        val plan = time.status(role, d.toString(), menu = false).optJSONObject("plan")
                        jsonRows(plan?.optJSONArray("items")).map { item -> JSONObject(item.toString())
                            .put("_calendar_date", d.toString()).put("_calendar_version", requireNotNull(plan).getInt("version")) }
                    }.filter { it.getLong("start") < end && it.getLong("end") > start }.sortedBy { it.getLong("start") }
                    ClockDay(zone, date, items)
                }
                error = ""
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { AppLogger.e("AutonomyClock", "读取日程失败", failure); error = "日程暂时未能读取，请刷新重试。" }
            delay(10_000)
        }
    }
    return day to error
}

@Composable
internal fun AutonomyClockCard(role: String, onOpen: () -> Unit) {
    val now by rememberClockInstant()
    val (day, error) = rememberClockDay(role, null)
    Card(Modifier.fillMaxWidth().clickable(onClick = onOpen), shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("自主运行", style = MaterialTheme.typography.headlineSmall)
            Text("时间安排 · 自由时间 · 唤醒记录", style = MaterialTheme.typography.bodySmall)
            if (day == null) LinearProgressIndicator(Modifier.fillMaxWidth()) else {
                AutonomyClock(day.copy(items = day.items.filter { it.optString("status") != "cancelled" }), now,
                    Modifier.sizeIn(maxWidth = 270.dp).fillMaxWidth().align(Alignment.CenterHorizontally))
                Text("今天 · ${day.date.format(clockDate)}", style = MaterialTheme.typography.titleMedium)
                val current = day.items.filter { now.toEpochMilli() in it.getLong("start") until it.getLong("end") &&
                    it.optString("status") !in setOf("cancelled", "declined", "completed") }
                if (current.isEmpty()) Text("此刻没有日程安排", style = MaterialTheme.typography.bodyMedium)
                current.take(2).forEach { Text("${autonomyEventStatus(it)} · ${it.getString("goal")}", maxLines = 2) }
                Text("点开时钟，看看这一天  ›", color = MaterialTheme.colorScheme.primary)
            }
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
internal fun AutonomyDayPanel(role: String) {
    val now by rememberClockInstant()
    var selected by remember(role) { mutableStateOf<LocalDate?>(null) }
    var revision by remember(role) { mutableIntStateOf(0) }
    val (day, error) = rememberClockDay(role, selected, revision)
    var calendar by remember(role) { mutableStateOf(false) }
    var cell by remember(role, selected) { mutableStateOf<Int?>(null) }
    var picked by remember(role, selected) { mutableStateOf<String?>(null) }
    var settings by remember(role) { mutableStateOf(false) }
    var records by remember(role) { mutableStateOf(false) }
    var showCancelled by remember(role) { mutableStateOf(false) }
    if (day == null) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (error.isNotBlank()) {
        Text(error, color = MaterialTheme.colorScheme.error)
        TextButton(onClick = { revision++ }) { Text("重新读取") }
    }
    day?.let { shown ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { calendar = !calendar }) { Text("${shown.date.year}年${shown.date.monthValue}月  ▾") }
            TextButton(onClick = { selected = null; revision++ }) { Text("今天") }
        }
        if (calendar) AutonomyCalendar(shown.date) { selected = it; cell = null; picked = null }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { selected = shown.date.minusDays(1) }) { Text("‹") }
            Text("${shown.date.format(clockDate)} · ${listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")[shown.date.dayOfWeek.value - 1]}", style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = { selected = shown.date.plusDays(1) }) { Text("›") }
        }
        val displayed = if (showCancelled) shown.items else shown.items.filter { it.optString("status") != "cancelled" }
        AutonomyClock(shown.copy(items = displayed), now, Modifier.fillMaxWidth()) { minute -> cell = minute / 15; picked = null }
        Text("一圈24小时 · 色带是已安排的时间 · 点色带打开便签", style = MaterialTheme.typography.bodySmall)
        if (displayed.isEmpty()) Text("这一天没有待显示的安排，可以留白。", style = MaterialTheme.typography.bodyLarge)
        if (shown.items.any { it.optString("status") == "cancelled" }) TextButton(onClick = { showCancelled = !showCancelled }) {
            Text(if (showCancelled) "收起已取消安排" else "查看已取消安排")
        }
        // Text entries are also touch/accessibility targets for very short reservations.
        displayed.forEach { item ->
            Surface(Modifier.fillMaxWidth().clickable { picked = clockItemKey(item); cell = null },
                shape = RoundedCornerShape(16.dp), color = eventColor(item).copy(alpha = .15f).compositeOver(MaterialTheme.colorScheme.surface)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(item.getString("goal"), style = MaterialTheme.typography.titleMedium)
                    Text("${eventRange(item, shown.zone)} · ${autonomyEventStatus(item)}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        FilledTonalButton(onClick = { settings = true }, modifier = Modifier.fillMaxWidth()) { Text("＋ 留言安排 / 自由时间设置") }
        TextButton(onClick = { records = !records }) { Text(if (records) "收起当天唤醒记录" else "查看当天唤醒记录") }
        if (records) key(shown.date, shown.zone) { AutonomyDateRecords(role, shown.date, shown.zone) }
        val chosen = displayed.filter { item -> picked == clockItemKey(item) || cell?.let { quarter ->
            val start = wallMinute(item.getLong("start"), shown.date, shown.zone)
            val end = wallMinute(item.getLong("end"), shown.date, shown.zone)
            start < (quarter + 1) * 15 && end > quarter * 15
        } == true }
        if (picked != null || cell != null) AutonomySheet("${shown.date.format(clockDate)} · ${cell?.let { LocalTime.MIDNIGHT.plusMinutes(it * 15L).format(clockTime) } ?: "事件便签"}",
            onClose = { picked = null; cell = null }) {
            if (chosen.isEmpty()) Text("这一刻没有安排。")
            chosen.forEach { item -> key(clockItemKey(item)) { AutonomyEventNote(role, item, shown.zone) {
                picked = null; cell = null; revision++
            } } }
        }
    }
    if (day == null) TextButton(onClick = { settings = true }) { Text("自主运行设置") }
    if (settings) AutonomySheet("自主运行 · 设置", onClose = { settings = false; revision++ }) {
        PrivateTimePanel(role, day?.date?.toString())
        PrivateFold("后台运行与空闲设置") { AutonomousRuntimePanel(role) }
        PrivateFold("预测回复、原有唤醒设置与记录") { CompanionActivityPanel(CompanionStore(LocalContext.current), role) }
        PrivateFold("运行诊断") { AutonomousJournalPanel(role) }
    }
}

private fun eventRange(item: JSONObject, zone: ZoneId): String =
    Instant.ofEpochMilli(item.getLong("start")).atZone(zone).format(clockTime) + "—" + Instant.ofEpochMilli(item.getLong("end")).atZone(zone).format(clockTime)

private fun wallMinute(at: Long, date: LocalDate, zone: ZoneId): Float {
    val local = Instant.ofEpochMilli(at).atZone(zone)
    return when { local.toLocalDate() < date -> 0f; local.toLocalDate() > date -> 1440f
        else -> local.hour * 60f + local.minute + local.second / 60f }
}

@Composable
private fun AutonomyClock(day: ClockDay, now: Instant, modifier: Modifier, onMinute: ((Int) -> Unit)? = null) {
    val ink = MaterialTheme.colorScheme.onSurface
    val quiet = MaterialTheme.colorScheme.outlineVariant
    val accent = MaterialTheme.colorScheme.primary
    val current = now.atZone(day.zone)
    val today = current.toLocalDate() == day.date
    val faceLabel = if (today) current.format(clockTime) else day.date.format(clockDate)
    Box(modifier.aspectRatio(1f).semantics { contentDescription = "24小时时钟，${day.date}，${day.items.size}件安排，$faceLabel" }, contentAlignment = Alignment.Center) {
        val touch = if (onMinute == null) Modifier else Modifier.pointerInput(day.date, day.items.toString()) {
            detectTapGestures { point ->
                val dx = point.x - size.width / 2f; val dy = point.y - size.height / 2f
                val radius = min(size.width, size.height) * .38f
                if (hypot(dx, dy) in radius * .72f..radius * 1.13f) {
                    val angle = (Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())) + 450) % 360
                    onMinute((angle * 4).toInt().coerceIn(0, 1439))
                }
            }
        }
        Canvas(Modifier.fillMaxSize().then(touch)) {
            val center = Offset(size.width / 2, size.height / 2)
            val radius = size.minDimension * .38f
            fun point(minute: Float, r: Float): Offset {
                val angle = (minute / 1440 * 2 * PI - PI / 2)
                return center + Offset((cos(angle) * r).toFloat(), (sin(angle) * r).toFloat())
            }
            drawCircle(quiet.copy(alpha = .5f), radius, center, style = Stroke(1.dp.toPx()))
            repeat(96) { tick ->
                drawLine(if (tick % 4 == 0) ink.copy(alpha = .5f) else quiet, point(tick * 15f, radius),
                    point(tick * 15f, radius - if (tick % 4 == 0) 7.dp.toPx() else 3.dp.toPx()), strokeWidth = 1.dp.toPx())
            }
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.argb((ink.alpha * 255).toInt(), (ink.red * 255).toInt(), (ink.green * 255).toInt(), (ink.blue * 255).toInt())
                textAlign = android.graphics.Paint.Align.CENTER
                textSize = size.minDimension * .045f
            }
            for (hour in 0 until 24 step 2) {
                val p = point(hour * 60f, radius + 17.dp.toPx())
                drawContext.canvas.nativeCanvas.drawText("%02d".format(hour), p.x, p.y - (paint.ascent() + paint.descent()) / 2, paint)
            }
            val ends = floatArrayOf(-1f, -1f)
            day.items.forEach { item ->
                val start = wallMinute(item.getLong("start"), day.date, day.zone)
                val end = wallMinute(item.getLong("end"), day.date, day.zone)
                if (end > start) {
                    val lane = if (start >= ends[0]) 0 else 1
                    ends[lane] = end
                    val r = radius - (14 + lane * 10).dp.toPx()
                    val faded = item.optString("status") in setOf("cancelled", "declined")
                    drawArc(eventColor(item).copy(alpha = if (faded) .3f else .9f), start / 4 - 90, (end - start) / 4,
                        false, Offset(center.x - r, center.y - r), Size(r * 2, r * 2), style = Stroke(5.dp.toPx(), cap = StrokeCap.Round))
                }
            }
            if (today) {
                val minute = current.hour * 60f + current.minute + current.second / 60f
                // A short radial pointer leaves the center text readable.
                drawLine(accent, point(minute, radius * .46f), point(minute, radius - 7.dp.toPx()), 1.5.dp.toPx(), StrokeCap.Round)
                drawCircle(accent, 3.5.dp.toPx(), point(minute, radius - 7.dp.toPx()))
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(faceLabel, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Light)
            Text(if (today) "今天" else if (day.date < current.toLocalDate()) "当天记录" else "未来安排", style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun AutonomyCalendar(selected: LocalDate, onSelect: (LocalDate) -> Unit) {
    var month by remember(selected) { mutableStateOf(YearMonth.from(selected)) }
    Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.padding(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { month = month.minusMonths(1) }) { Text("‹") }
                Text("${month.year}年${month.monthValue}月")
                TextButton(onClick = { month = month.plusMonths(1) }) { Text("›") }
            }
            Row { listOf("一", "二", "三", "四", "五", "六", "日").forEach { Text(it, Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center) } }
            val leading = month.atDay(1).dayOfWeek.value - 1
            val weeks = (leading + month.lengthOfMonth() + 6) / 7
            repeat(weeks) { week -> Row(Modifier.fillMaxWidth()) {
                repeat(7) { weekday ->
                    val number = week * 7 + weekday - leading + 1
                    Box(Modifier.weight(1f).heightIn(min = 44.dp), contentAlignment = Alignment.Center) {
                        if (number in 1..month.lengthOfMonth()) {
                            val date = month.atDay(number)
                            Surface(Modifier.fillMaxWidth().clickable { onSelect(date) }.semantics { contentDescription = date.toString() },
                                shape = RoundedCornerShape(12.dp), color = if (date == selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent) {
                                Text(number.toString(), Modifier.padding(vertical = 12.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                            }
                        }
                    }
                }
            } }
        }
    }
}

@Composable
private fun AutonomySheet(title: String, onClose: () -> Unit, body: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.safeDrawingPadding().imePadding().padding(horizontal = 20.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onClose) { Text("‹ 返回") }
                    Text(title, style = MaterialTheme.typography.titleMedium)
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp), content = body)
            }
        }
    }
}
