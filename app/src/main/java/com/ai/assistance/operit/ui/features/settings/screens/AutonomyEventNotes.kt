package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.ai.assistance.operit.core.companion.ActivityNotes
import com.ai.assistance.operit.core.companion.CalendarSurprises
import com.ai.assistance.operit.core.companion.PrivateStateView
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.core.companion.VisibleActivityArchive
import com.ai.assistance.operit.core.companion.VisibleActivityBrowse
import com.ai.assistance.operit.core.companion.VisibleActivitySource
import kotlinx.coroutines.*
import org.json.JSONObject
import java.time.*
import java.time.format.DateTimeFormatter

@Composable
internal fun AutonomyEventNote(role: String, item: JSONObject, zone: ZoneId, onReservationChanged: () -> Unit) {
    if (CalendarSurprises.locked(item)) {
        AutonomyPaper {
            Text(calendarTitle(item), style = MaterialTheme.typography.titleMedium)
            val format = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(zone)
            Text("${format.format(Instant.ofEpochMilli(item.getLong("start")))} — ${format.format(Instant.ofEpochMilli(item.getLong("end")))}")
            if (item.optString("status") != "cancelled") {
                if (item.optBoolean("_calendar_remote")) {
                    Text("惊喜正文还没同步到本机。请稍后查看，或在创建时使用的手机上修改。")
                } else if (item.optString("author") == "user") {
                    Text("开始前只有你能看到内容。", style = MaterialTheme.typography.bodySmall)
                    SelectionContainer { Text(item.getString("goal")) }
                    AutonomyReservationActions(role, item, zone, onReservationChanged)
                    AutonomyEventActions(role, item, onReservationChanged)
                } else Text("到开始时间再打开。", style = MaterialTheme.typography.bodySmall)
            }
        }
        return
    }
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val ids = item.optJSONArray("activity_ids")?.let { a -> (0 until a.length()).map(a::getString).distinct() }.orEmpty()
    var heads by remember(role, item.getString("id")) { mutableStateOf<List<JSONObject>>(emptyList()) }
    var error by remember(role, item.getString("id")) { mutableStateOf("") }
    var loading by remember(role, item.getString("id")) { mutableStateOf(true) }
    var expanded by remember(role, item.getString("id")) { mutableStateOf(false) }
    LaunchedEffect(role, ids, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { while (isActive) {
            try {
                heads = withContext(Dispatchers.IO) { ids.mapNotNull { id ->
                    PrivateStateView.project(ActivityNotes.page(context, role, "activity", id, 0)).optJSONObject("item")
                } }
                error = ""
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                AppLogger.e("AutonomyNote", "读取事件随记失败", failure)
                heads = emptyList()
                error = "随记暂时未能读取，原记录保留。"
            }
            finally { loading = false }
            delay(10_000)
        } }
    }
    val user = item.optString("author") == "user"
    AutonomyPaper {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(when {
                    item.optBoolean("surprise") -> if (user) "你准备的惊喜 · 已揭晓" else "他为你准备的惊喜 · 已揭晓"
                    user -> "你的留言"
                    else -> "自己安排的"
                }, style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = .6f)) {
                    Text(autonomyEventStatus(item), Modifier.padding(horizontal = 10.dp, vertical = 5.dp), style = MaterialTheme.typography.labelMedium)
                }
            }
            val format = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(zone)
            Text("${format.format(Instant.ofEpochMilli(item.getLong("start")))} — ${format.format(Instant.ofEpochMilli(item.getLong("end")))}", style = MaterialTheme.typography.titleMedium)
            Text("安排", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.secondary)
            if (user) SelectionContainer { Text(item.getString("goal"), style = MaterialTheme.typography.bodyLarge, lineHeight = 29.sp) }
            else AutonomyPlanAnnotations(role, item, onReservationChanged)
            if (user && item.optString("message") != item.getString("goal")) SelectionContainer { Text(item.optString("message")) }
            autonomyEventEvidence(item)?.let { evidence ->
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    evidence.pause?.let { Text("暂停原因 · $it") }
                    evidence.progress?.let { SelectionContainer { Text("记录的进展 · $it") } }
                    evidence.failure?.let { Text("已记录的未完成原因 · $it", color = MaterialTheme.colorScheme.error) }
                    if (evidence.resumeSaved) Text("续做请求已保存，实际进展见活动记录。", style = MaterialTheme.typography.bodySmall)
                }
            }
            AutonomyReservationActions(role, item, zone, onReservationChanged)
            AutonomyEventActions(role, item, onReservationChanged)
            HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .55f))
            Text("活动随记", style = MaterialTheme.typography.titleMedium)
            val notes = heads.filter { it.optString("note_preview").isNotBlank() }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (!loading && notes.isEmpty() && error.isBlank() && heads.size == ids.size) {
                Text("还没有留下可见随记。", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            notes.take(2).forEach { head ->
                SelectionContainer { Text(head.getString("note_preview"), maxLines = 3, overflow = TextOverflow.Ellipsis) }
            }
            if (!loading && error.isBlank() && heads.size < ids.size) {
                Text("有些已关联的活动暂时读不到。", style = MaterialTheme.typography.bodySmall)
            }
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "▴ 收起详细内容" else "▾ 详细内容 · ${heads.size}段活动") }
            AnimatedVisibility(expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (item.has("review_results")) PrivateFold("核对记录") {
                        SelectionContainer { Text(item.getJSONArray("review_results").toString(2), style = MaterialTheme.typography.bodySmall) }
                    }
                    heads.forEach { head -> key(head.getString("id")) { ActivityNoteCard(role, head, showPreview = true, displayZone = zone) } }
                    if (ids.isEmpty()) Text("这条安排尚未关联活动。", style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { expanded = false }) { Text("收起详细内容") }
                }
            }
    }
}

/** Date selection filters published projections and preserves the sequence cursor. */
@Composable
internal fun AutonomyDateRecords(role: String, date: LocalDate, zone: ZoneId) {
    val context = LocalContext.current
    val title = date.format(DateTimeFormatter.ofPattern("M月d日"))
    val archive = remember(context) { VisibleActivityArchive(context) }
    com.ai.assistance.operit.ui.components.VioDatePill(title)
    key(role, date, zone) {
        AutonomyRecordFeed(
            date, zone, title = "可见活动与随记", archive = archive,
            open = { archive.open(role, VisibleActivitySource.NOTES) },
        ) { head -> ActivityNoteCard(role, head, displayZone = zone) }
        AutonomyRecordFeed(
            date, zone, title = "唤醒与运行记录", archive = archive,
            open = { archive.open(role, VisibleActivitySource.RUN_LOG) },
        ) { row ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("${Instant.ofEpochMilli(row.getLong("at")).atZone(zone).format(DateTimeFormatter.ofPattern("HH:mm"))} · ${row.getString("source")}",
                    style = MaterialTheme.typography.titleSmall)
                val detail = row.optString("detail")
                if (detail.isNotBlank()) Text(detail, maxLines = 3, overflow = TextOverflow.Ellipsis)
                val problem = row.optString("error")
                if (problem.isNotBlank() || detail.isNotBlank()) PrivateFold("查看运行详情") {
                    if (detail.isNotBlank()) SelectionContainer { Text(detail) }
                    if (problem.isNotBlank()) SelectionContainer { Text(problem, color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
}

@Composable
private fun AutonomyRecordFeed(
    date: LocalDate,
    zone: ZoneId,
    title: String,
    archive: VisibleActivityArchive,
    open: () -> VisibleActivityBrowse,
    showRecord: @Composable (JSONObject) -> Unit,
) {
    var browse by remember { mutableStateOf<VisibleActivityBrowse?>(null) }
    var next by remember { mutableStateOf<Int?>(0) }
    var rows by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf(false) }
    var replaceOnSuccess by remember { mutableStateOf(false) }
    var request by remember { mutableIntStateOf(0) }
    fun identity(row: JSONObject) = row.optString("storage_kind") + ":" + row.getString("id")

    LaunchedEffect(request) {
        var offset = next ?: return@LaunchedEffect
        busy = true
        error = false
        try {
            val snapshot = browse ?: withContext(Dispatchers.IO) { open() }.also { browse = it }
            val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
            val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            while (true) {
                val result = withContext(Dispatchers.IO) {
                    readAutonomyRecordBatch(start, end, offset) {
                        PrivateStateView.project(archive.page(snapshot, it))
                    }
                }
                next = result.nextOffset
                if (result.items.isNotEmpty() || result.nextOffset == null) {
                    rows = (if (replaceOnSuccess) result.items else rows + result.items)
                        .associateBy(::identity).values.sortedByDescending { it.optLong("at") }
                    replaceOnSuccess = false
                    break
                }
                offset = result.nextOffset
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AppLogger.e("AutonomyRecords", "读取当天记录失败", failure)
            error = true
        } finally {
            busy = false
        }
    }
    com.ai.assistance.operit.ui.components.VioSectionHeader(title)
    if (busy) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Text("正在查找当天的记录", style = MaterialTheme.typography.bodySmall)
    } else if (error) {
        Text(if (rows.isEmpty()) "这一批记录未能读取。" else "这一批记录未能读取。以下保留上一批成功读取的记录。",
            color = MaterialTheme.colorScheme.error)
        TextButton(onClick = { request++ }) { Text("重新读取这一批") }
    } else if (rows.isEmpty()) {
        Text(if (next == null) "这一天没有留存这类记录。" else "已读的几页里没有找到当天记录。")
    }
    rows.forEach { row -> key(identity(row)) { showRecord(row) } }
    if (!busy && !error && next != null) {
        TextButton(onClick = { request++ }) { Text("继续查更早的记录") }
    }
    if (!busy) {
        TextButton(onClick = { browse = null; next = 0; replaceOnSuccess = true; request++ }) {
            Text("从最新记录重新查看")
        }
    }
}
