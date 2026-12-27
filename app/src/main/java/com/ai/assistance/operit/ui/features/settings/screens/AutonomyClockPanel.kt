package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.ai.assistance.operit.core.companion.*
import com.ai.assistance.operit.ui.components.VioBottomActions
import com.ai.assistance.operit.ui.components.VioDatePill
import com.ai.assistance.operit.ui.components.VioSectionHeader
import com.ai.assistance.operit.ui.features.ledger.LedgerCalendarCard
import com.ai.assistance.operit.util.AppLogger
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import org.json.JSONObject
import java.time.*
import java.time.format.DateTimeFormatter
import kotlin.math.*

private val clockPalette = listOf(Color(0xFF8C9F78), Color(0xFFD99F80), Color(0xFFA38CB9), Color(0xFF7FABB2))
private val clockTime = DateTimeFormatter.ofPattern("HH:mm")
private val clockDate = DateTimeFormatter.ofPattern("M月d日")
internal fun clockItemKey(item: JSONObject) = "${item.getLong("start")}:${item.getString("id")}"
private fun eventColor(item: JSONObject) = clockPalette[Math.floorMod(item.getString("id").hashCode(), clockPalette.size)]
internal fun calendarTitle(item: JSONObject): String = when {
    !CalendarSurprises.locked(item) || item.optString("status") == "cancelled" -> item.getString("goal")
    item.optString("author") == "user" -> "🔒 你准备的惊喜"
    else -> "🔒 他为你准备的惊喜"
}

internal fun autonomyEventStatus(item: JSONObject): String = when (item.optString("status")) {
    "planned" -> "已安排"; "working" -> "进行中"; "paused" -> "已暂停"; "completed" -> if (item.has("recovered_by") || item.has("recovery_root") || item.optInt("recovery_attempt") > 0) "已补做" else "已完成"
    "cancelled" -> "已取消"; "declined" -> "已拒绝"; "failed" -> "未完成"; else -> "暂无进度"
}

/** Presentation only: refreshing a clock never schedules a wake or calls a model. */
@Composable
private fun rememberClockInstant(): State<Instant> {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return produceState(Instant.now(), lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) { value = Instant.now(); delay(1000 - System.currentTimeMillis() % 1000) }
        }
    }
}

@Composable
private fun rememberClockDay(
    role: String, selected: LocalDate?, revision: Int = 0, interactive: Boolean = false, active: Boolean = true,
): Pair<ClockDay?, String> {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var day by remember(role, selected) { mutableStateOf<ClockDay?>(null) }
    var error by remember(role, selected) { mutableStateOf("") }
    LaunchedEffect(role, selected, revision, lifecycle, active) {
        if (!active) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { while (isActive) {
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
                        val status = if (interactive) time.userStatus(role, d.toString()) else time.status(role, d.toString(), menu = false)
                        val plan = status.optJSONObject("plan")
                        jsonRows(plan?.optJSONArray("items")).map { item -> JSONObject(item.toString())
                            .put("_calendar_date", d.toString()).put("_calendar_version", requireNotNull(plan).getInt("version")) }
                    }.filter { it.getLong("start") < end && it.getLong("end") > start }.sortedBy { it.getLong("start") }
                    val projected = if (interactive && items.isNotEmpty()) {
                        val rules = jsonRows(CalendarRepeats(context).read(role).getJSONArray("rules"))
                        WanderCalendarPolicy.project(date, rules, items)
                    } else emptyList()
                    ClockDay(zone, date, items, projected)
                }
                error = ""
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { AppLogger.e("AutonomyClock", "读取日程失败", failure); error = "日程暂时未能读取，请刷新重试。" }
            val now = System.currentTimeMillis()
            val reveal = day?.items?.filter { CalendarSurprises.locked(it) && it.optString("status") == "planned" && it.getLong("start") > now }
                ?.minOfOrNull { it.getLong("start") }
            delay(if (reveal == null) 10_000L else minOf(10_000L, reveal - now))
        } }
    }
    return day to error
}

@Composable
internal fun AutonomyHomePanel(
    role: String?,
    onOpen: () -> Unit,
    pollSchedule: Boolean = true,
    identity: @Composable ColumnScope.() -> Unit,
) {
    val now by rememberClockInstant()
    val result = if (role != null) rememberClockDay(role, null, active = pollSchedule) else null
    val day = result?.first
    val error = result?.second.orEmpty()
    val date = when {
        day != null -> now.atZone(day.zone).toLocalDate()
        role == null -> now.atZone(ZoneId.systemDefault()).toLocalDate()
        else -> null
    }
    val staleDay = day != null && day.date != date
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        date?.format(DateTimeFormatter.ofPattern("M月d日 · EEEE", java.util.Locale.CHINA))?.let { VioDatePill(it) }
        identity()
        if (role != null) {
            Surface(onClick = onOpen, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("日程与活动", style = MaterialTheme.typography.titleMedium)
                        Text(when {
                            error.isNotBlank() -> "暂时读不到日程，打开可重试"
                            day == null || staleDay -> "正在读取当天的日程"
                            else -> "查看现在、下一段和当天记录"
                        }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (day != null && !staleDay && error.isBlank()) {
                        AutonomyClock(day.copy(items = day.items.filter { it.optString("status") != "cancelled" }),
                            now, Modifier.size(88.dp), compact = true)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AutonomyDayPanel(role: String) {
    val now by rememberClockInstant()
    var selected by remember(role) { mutableStateOf<LocalDate?>(null) }
    var revision by remember(role) { mutableIntStateOf(0) }
    val (day, error) = rememberClockDay(role, selected, revision, interactive = true)
    val date = day?.date ?: selected
    var calendar by remember(role) { mutableStateOf(false) }
    var cell by remember(role, selected) { mutableStateOf<Int?>(null) }
    var picked by remember(role, selected) { mutableStateOf<String?>(null) }
    var settings by remember(role) { mutableStateOf(false) }
    var records by remember(role) { mutableStateOf(false) }
    var showCancelled by remember(role) { mutableStateOf(false) }
    var dial by remember(role) { mutableStateOf(false) }
    var pending by remember(role, date) { mutableStateOf<ClockPreview?>(null) }
    var conflict by remember(role, date) { mutableStateOf<String?>(null) }
    val agendaList = rememberLazyListState()
    val dialList = rememberLazyListState()
    val list = if (dial) dialList else agendaList
    val displayed = remember(day, showCancelled) {
        val items = day?.items.orEmpty()
        if (showCancelled) items else items.filter { it.optString("status") != "cancelled" }
    }
    val periods = remember(day?.date, day?.zone, displayed) {
        day?.let { agendaPeriods(displayed, it.date, it.zone) }.orEmpty()
    }
    val scope = rememberCoroutineScope()
    val scrolled by remember(list) {
        derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 0 }
    }

    fun changeDate(next: LocalDate?) {
        selected = next
        cell = null
        picked = null
        calendar = false
        revision++
        agendaList.requestScrollToItem(0)
        dialList.requestScrollToItem(0)
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        AutonomyDateControls(date, calendar, onDate = ::changeDate, onCalendar = {
            calendar = !calendar
            if (calendar) list.requestScrollToItem(0)
        })
        if (day != null) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = !dial, onClick = { dial = false }, label = { Text("日程列表") })
                FilterChip(selected = dial, onClick = { dial = true }, label = { Text("钟面") })
                TextButton(onClick = { records = true }) { Text("当天活动与随记") }
            }
        }
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            state = list,
            contentPadding = PaddingValues(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (calendar && date != null) {
                item(key = "calendar") { AutonomyCalendar(date) { changeDate(it) } }
            }
            if (day == null && error.isBlank()) {
                item(key = "loading") {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("正在读取日程", style = MaterialTheme.typography.bodySmall)
                }
            }
            if (error.isNotBlank()) {
                item(key = "read-error") {
                    Text(if (day == null) error else "$error 以下为上次读取的安排。", color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { revision++ }) { Text("重新读取") }
                }
            }
            if (day != null) {
                val nowMillis = now.toEpochMilli()
                if (error.isBlank() && day.date == now.atZone(day.zone).toLocalDate()) {
                    item(key = "summary") {
                        AutonomyScheduleSummary(autonomyDaySummary(day.items, nowMillis), day.zone, nowMillis) {
                            picked = clockItemKey(it)
                            cell = null
                        }
                    }
                }
                if (day.items.any { it.optString("status") == "cancelled" }) {
                    item(key = "cancelled") {
                        TextButton(onClick = { showCancelled = !showCancelled }) { Text(if (showCancelled) "收起已取消安排" else "查看已取消安排") }
                    }
                }
                if (dial) {
                    item(key = "dial") {
                        AutonomyClock(day.copy(items = displayed), now, Modifier.fillMaxWidth(), enabled = pending == null,
                            onTap = { minute, event ->
                                picked = event
                                cell = if (event == null) minute / 15 else null
                                conflict = null
                            },
                            onDrop = { preview ->
                                conflict = preview.error
                                if (preview.canSubmit) pending = preview
                            })
                        conflict?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                        Text("轻点看安排，长按拖动。拖中间移动，拖两端改时长。每格 15 分钟。",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    if (displayed.isEmpty()) {
                        item(key = "empty-day") { Text("这一天没有可显示的安排。") }
                    }
                    periods.forEach { (period, entries) ->
                        stickyHeader(key = "period-${period.name}") {
                            Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxWidth()) {
                                VioDatePill(period.label, modifier = Modifier.padding(vertical = 4.dp))
                            }
                        }
                        items(entries, key = { "event-${it.optString("_calendar_date")}-${clockItemKey(it)}" }) { item ->
                            AgendaEntry(item, day.zone, nowMillis) {
                                picked = clockItemKey(item)
                                cell = null
                            }
                        }
                    }
                }
                item(key = "day-settings") {
                    VioSectionHeader("当天安排")
                    LedgerCalendarCard(date = day.date, zone = day.zone)
                    WanderControls(role, day.date, day.zone) { revision++ }
                }
            }
            item(key = "settings") {
                FilledTonalButton(onClick = { settings = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("留言安排、惊喜和自由时间")
                }
            }
        }
        VioBottomActions(scrolled, onGoUp = { scope.launch { list.animateScrollToItem(0) } })
    }

    day?.let { shown ->
        pending?.let { draft ->
            ClockDragActions(role, draft, shown.zone, onClose = { pending = null }, onSaved = { pending = null; revision++ })
        }
        val chosen = displayed.filter { item -> picked == clockItemKey(item) || cell?.let { quarter ->
            val start = wallMinute(item.getLong("start"), shown.date, shown.zone)
            val end = wallMinute(item.getLong("end"), shown.date, shown.zone)
            start < (quarter + 1) * 15 && end > quarter * 15
        } == true }
        if (picked != null || cell != null) {
            val pages = if (picked != null) displayed else chosen
            AutonomyNoteBook(role, pages, picked, shown.zone, shown.date,
                onClose = { picked = null; cell = null },
                onReservationChanged = { picked = null; cell = null; revision++ })
        }
        if (records) AutonomySheet("当天活动与随记", onClose = { records = false }, scrollKey = shown.date) {
            AutonomyDateRecords(role, shown.date, shown.zone)
        }
    }
    if (settings) AutonomySheet("自主运行 · 设置", onClose = { settings = false; revision++ }) {
        ReplyPredictionPanel(CompanionStore(LocalContext.current), role)
        WanderSettingsPanel(role)
        PrivateTimePanel(role, day?.date?.toString())
        PrivateFold("后台运行与空闲设置") { AutonomousRuntimePanel(role) }
        PrivateFold("通话中的主动接话") { CompanionCallSilencePanel() }
        PrivateFold("唤醒与活动记录") { CompanionActivityPanel(CompanionStore(LocalContext.current), role) }
        PrivateFold("运行日志与诊断") { AutonomousJournalPanel(role) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AutonomyDateControls(
    date: LocalDate?,
    calendarOpen: Boolean,
    onDate: (LocalDate?) -> Unit,
    onCalendar: () -> Unit,
) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.Center) {
        TextButton(enabled = date != null, onClick = { date?.let { onDate(it.minusDays(1)) } }) { Text("上一天") }
        TextButton(enabled = date != null, onClick = onCalendar) {
            Text(if (calendarOpen) "收起月历" else date?.format(clockDate) ?: "选日期")
        }
        TextButton(enabled = date != null, onClick = { date?.let { onDate(it.plusDays(1)) } }) { Text("下一天") }
        TextButton(onClick = { onDate(null) }) { Text("今天") }
    }
}

@Composable
private fun AgendaEntry(item: JSONObject, zone: ZoneId, now: Long, onClick: () -> Unit) {
    Surface(
        onClick = onClick, modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = eventColor(item).copy(alpha = .12f).compositeOver(MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(calendarTitle(item), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(autonomyEventTimeAndStatus(item, zone, now), style = MaterialTheme.typography.bodySmall)
            autonomyEventEvidence(item)?.let { evidence ->
                val summary = listOfNotNull(
                    evidence.pause?.let { "暂停原因 · $it" },
                    evidence.failure?.takeIf { item.optString("status") == "failed" }?.let { "未完成原因 · $it" },
                    evidence.progress?.let { "记录的进展 · $it" },
                ).joinToString("\n")
                if (summary.isNotBlank()) Text(summary, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (evidence.resumeSaved) Text("续做请求已保存", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun AutonomyScheduleSummary(summary: AutonomyDaySummary, zone: ZoneId, now: Long, open: (JSONObject) -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("今天的安排", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            AutonomySummarySection("当前时段", summary.current, "暂无可显示的安排", zone, now, open)
            AutonomySummarySection("最近一段", listOfNotNull(summary.recent), "暂无可显示的记录", zone, now, open)
            AutonomySummarySection("下一段", summary.next, "今天暂无可显示的后续安排", zone, now, open)
        }
    }
}

@Composable
private fun AutonomySummarySection(label: String, items: List<JSONObject>, empty: String, zone: ZoneId, now: Long, open: (JSONObject) -> Unit) {
    var showAll by remember(label) { mutableStateOf(false) }
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (items.isEmpty()) Text(empty, style = MaterialTheme.typography.bodyMedium)
        (if (showAll) items else items.take(2)).forEach { item ->
            Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClickLabel = "打开安排") { open(item) },
                verticalArrangement = Arrangement.Center) {
                Text(calendarTitle(item), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(autonomyEventTimeAndStatus(item, zone, now), style = MaterialTheme.typography.bodySmall)
                autonomyEventEvidence(item)?.let { evidence ->
                    val details = listOfNotNull(
                        if (evidence.resumeSaved) "续做请求已保存" else null,
                        evidence.pause,
                        evidence.failure?.takeIf { item.optString("status") == "failed" },
                        evidence.progress?.let { "进展 · $it" },
                    )
                    if (details.isNotEmpty()) {
                        Text(details.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        if (items.size > 2) {
            TextButton(onClick = { showAll = !showAll }) {
                Text(if (showAll) "收起其他安排" else "查看另外 ${items.size - 2} 项")
            }
        }
    }
}

private fun autonomyEventTimeAndStatus(item: JSONObject, zone: ZoneId, now: Long): String {
    val status = if (!CalendarSurprises.locked(item) && item.optString("status") == "planned" && item.getLong("end") <= now) "已安排，时段已过"
        else autonomyEventStatus(item)
    return "${eventRange(item, zone)} · $status"
}

private fun eventRange(item: JSONObject, zone: ZoneId): String =
    Instant.ofEpochMilli(item.getLong("start")).atZone(zone).format(clockTime) + "—" + Instant.ofEpochMilli(item.getLong("end")).atZone(zone).format(clockTime)

@Composable
private fun AutonomyClock(
    day: ClockDay, now: Instant, modifier: Modifier, compact: Boolean = false, enabled: Boolean = true,
    onTap: ((Int, String?) -> Unit)? = null, onDrop: ((ClockPreview) -> Unit)? = null,
) {
    val ink = MaterialTheme.colorScheme.onSurface
    val quiet = MaterialTheme.colorScheme.outlineVariant
    val accent = MaterialTheme.colorScheme.primary
    val face = MaterialTheme.colorScheme.surface
    val shade = MaterialTheme.colorScheme.surfaceContainerHighest
    val danger = MaterialTheme.colorScheme.error
    val haptic = LocalHapticFeedback.current
    // A clock tick or a poll returning the same versions must not interrupt a drag.
    val snapshot = remember(day.date, day.zone, day.items.map { clockItemKey(it) to it.getInt("_calendar_version") },
        day.projected.map { it.getString("id") }) { day }
    val arcs = remember(snapshot) { snapshot.arcs() }
    val selection = remember(snapshot) { mutableStateOf<ClockPreview?>(null) }
    val preview = selection.value
    val current = now.atZone(day.zone)
    val today = current.toLocalDate() == day.date
    val faceLabel = if (today) current.format(clockTime) else day.date.format(clockDate)
    BoxWithConstraints(modifier.aspectRatio(1f).semantics { contentDescription = "24小时时钟，${day.date}，${day.items.size}件安排，$faceLabel" }, contentAlignment = Alignment.Center) {
        val touch = if (!enabled || onTap == null || onDrop == null) Modifier else
            Modifier.clockGestures(snapshot, arcs, selection, { haptic.performHapticFeedback(HapticFeedbackType.LongPress) }, onTap, onDrop)
        Canvas(Modifier.fillMaxSize().then(touch)) {
            val center = Offset(size.width / 2, size.height / 2)
            val radius = size.minDimension * .46f
            fun point(minute: Float, r: Float): Offset {
                val angle = (minute / 1440 * 2 * PI - PI / 2)
                return center + Offset((cos(angle) * r).toFloat(), (sin(angle) * r).toFloat())
            }
            drawCircle(Brush.radialGradient(listOf(ink.copy(alpha = .13f), Color.Transparent),
                center + Offset(0f, radius * .07f), radius * 1.09f), radius * 1.09f, center + Offset(0f, radius * .07f))
            drawCircle(Brush.linearGradient(listOf(face, shade, face),
                center - Offset(radius, radius), center + Offset(radius, radius)), radius, center)
            drawCircle(Brush.radialGradient(listOf(face, face, shade.copy(alpha = .8f)), center, radius * .96f), radius * .96f, center)
            drawCircle(face.copy(alpha = .8f), radius * .99f, center - Offset(.5.dp.toPx(), .7.dp.toPx()), style = Stroke(1.5.dp.toPx()))
            if (!compact) repeat(96) { tick ->
                drawLine(if (tick % 4 == 0) ink.copy(alpha = .48f) else quiet, point(tick * 15f, radius * .94f),
                    point(tick * 15f, radius * (if (tick % 4 == 0) .90f else .92f)), strokeWidth = .8.dp.toPx())
            }
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = ink.toArgb()
                textAlign = android.graphics.Paint.Align.CENTER
                textSize = size.minDimension * (if (compact) .074f else .035f)
            }
            for (hour in 0 until 24 step (if (compact) 6 else 1)) {
                val p = point(hour * 60f, radius * .82f)
                drawContext.canvas.nativeCanvas.drawText("%02d".format(hour), p.x, p.y - (paint.ascent() + paint.descent()) / 2, paint)
            }
            arcs.forEach { arc ->
                val (item, start, end) = arc
                if (end > start) {
                    val r = radius * arc.radius
                    val faded = item.optString("status") in setOf("cancelled", "declined")
                    val stroke = radius * .075f
                    val alpha = if (faded || preview?.arc == arc) .3f else .85f
                    // Round ceramic blocks, with a shallow lower shadow and light along the top.
                    drawArc(ink.copy(alpha = .12f * alpha), start / 4 - 90, (end - start) / 4,
                        false, Offset(center.x - r, center.y - r + 2.dp.toPx()), Size(r * 2, r * 2), style = Stroke(stroke, cap = StrokeCap.Round))
                    drawArc(eventColor(item).copy(alpha = alpha), start / 4 - 90, (end - start) / 4,
                        false, Offset(center.x - r, center.y - r), Size(r * 2, r * 2), style = Stroke(stroke, cap = StrokeCap.Round))
                    drawArc(face.copy(alpha = .26f * alpha), start / 4 - 90, (end - start) / 4,
                        false, Offset(center.x - r, center.y - r - .8.dp.toPx()), Size(r * 2, r * 2), style = Stroke(stroke * .24f, cap = StrokeCap.Round))
                }
            }
            if (preview != null) {
                val arc = preview.arc
                val r = radius * arc.radius
                val start = wallMinute(preview.start, day.date, day.zone)
                val end = wallMinute(preview.end, day.date, day.zone)
                val color = if (preview.error != null) danger else eventColor(arc.item)
                val selectedArc = arc.copy(start = min(start, end), end = max(start, end))
                val (left, right) = selectedArc.handles(clockHandleGap(r))
                fun segment(from: Float, to: Float, width: Float, tint: Color) {
                    drawArc(tint, from / 4 - 90, (to - from) / 4, false,
                        Offset(center.x - r, center.y - r), Size(r * 2, r * 2), style = Stroke(width, cap = StrokeCap.Round))
                }
                segment(left, right, 2.dp.toPx(), color.copy(alpha = .65f))
                segment(selectedArc.start, selectedArc.end, radius * .11f, color)
                fun handle(minute: Float) {
                    val p = point(minute, r)
                    drawCircle(color, 10.dp.toPx(), p)
                    drawCircle(face, 6.dp.toPx(), p)
                }
                if (preview.access != ClockAccess.END_ONLY) handle(left)
                handle(right)
            } else if (today) {
                val minute = current.hour * 60f + current.minute + current.second / 60f
                drawLine(ink, center, point(minute, radius * .38f), if (compact) 2.dp.toPx() else 3.dp.toPx(), StrokeCap.Round)
                drawLine(ink.copy(alpha = .8f), center, point((current.minute + current.second / 60f) * 24, radius * .57f), 1.5.dp.toPx(), StrokeCap.Round)
                drawLine(accent.copy(alpha = .8f), center, point(current.second * 24f, radius * .75f), .8.dp.toPx(), StrokeCap.Round)
                drawCircle(shade, if (compact) 3.dp.toPx() else 5.dp.toPx(), center + Offset(0f, 1.dp.toPx()))
                drawCircle(accent, if (compact) 2.dp.toPx() else 3.5.dp.toPx(), center)
            }
        }
        if (preview != null) Column(horizontalAlignment = Alignment.CenterHorizontally) {
            val color = if (preview.error == null) ink else danger
            Text(when {
                preview.error != null -> "无法调整"
                preview.access == ClockAccess.SUGGEST -> "建议时间 · 松手留言"
                preview.access == ClockAccess.END_ONLY -> "调整漫游结束时间"
                preview.part == ClockPart.BODY -> "平移时间"
                preview.part == ClockPart.START -> "调整开始时间"
                else -> "调整结束时间"
            }, style = MaterialTheme.typography.labelSmall, color = color)
            Text(preview.range(day.zone), style = MaterialTheme.typography.titleMedium, color = color)
        } else Column(Modifier.offset(y = maxWidth * .16f), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(faceLabel, style = MaterialTheme.typography.headlineMedium, fontSize = if (compact) 14.sp else 28.sp, fontWeight = FontWeight.Light)
            if (!compact) Text(if (today) "今天" else if (day.date < current.toLocalDate()) "当天记录" else "未来安排", style = MaterialTheme.typography.labelMedium)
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
internal fun AutonomySheet(
    title: String,
    onClose: () -> Unit,
    scrollKey: Any? = null,
    scrollBody: Boolean = true,
    headerActions: @Composable (() -> Unit)? = null,
    body: @Composable ColumnScope.() -> Unit,
) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box {
                if (com.ai.assistance.operit.ui.theme.LocalWarmIslandAppearance.current) com.ai.assistance.operit.ui.theme.WarmIslandBackground()
                Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 18.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = onClose) { Text("‹ 返回") }
                        Text(title, modifier = Modifier.weight(1f).semantics { heading() },
                            style = MaterialTheme.typography.titleMedium)
                    }
                    headerActions?.invoke()
                    if (scrollBody) {
                        val scroll = rememberScrollState()
                        val scope = rememberCoroutineScope()
                        val threshold = with(LocalDensity.current) { 240.dp.roundToPx() }
                        val showActions by remember(scroll, threshold) { derivedStateOf { scroll.value > threshold } }
                        var previousKey by remember { mutableStateOf(scrollKey) }
                        LaunchedEffect(scrollKey) {
                            if (previousKey != scrollKey) {
                                previousKey = scrollKey
                                scroll.scrollTo(0)
                            }
                        }
                        Column(Modifier.weight(1f).verticalScroll(scroll).padding(vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp), content = body)
                        VioBottomActions(showActions, onGoUp = { scope.launch { scroll.animateScrollTo(0) } }, onClose = onClose)
                    } else {
                        Column(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp), content = body)
                    }
                }
            }
        }
    }
}
