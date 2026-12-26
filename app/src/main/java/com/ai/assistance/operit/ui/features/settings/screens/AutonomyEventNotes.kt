package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.ai.assistance.operit.core.companion.ActivityNotes
import com.ai.assistance.operit.core.companion.AutonomousJournal
import com.ai.assistance.operit.core.companion.CalendarSurprises
import com.ai.assistance.operit.core.companion.PrivateStateView
import com.ai.assistance.operit.util.AppLogger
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
            catch (failure: Exception) { AppLogger.e("AutonomyNote", "读取事件随记失败", failure); error = "随记暂时未能读取，原记录保留。" }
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
            Text("碎碎念", style = MaterialTheme.typography.titleMedium)
            val notes = heads.filter { it.optString("note_preview").isNotBlank() }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (!loading && notes.isEmpty() && error.isBlank()) Text("还没有留下可见随记。", color = MaterialTheme.colorScheme.onSurfaceVariant)
            notes.forEach { head -> SelectionContainer { Text(head.getString("note_preview")) } }
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "▴ 收起详细内容" else "▾ 详细内容 · ${heads.size}段活动") }
            if (expanded) {
                if (item.has("review_results")) SelectionContainer { Text(item.getJSONArray("review_results").toString(2), style = MaterialTheme.typography.bodySmall) }
                heads.forEach { head -> key(head.getString("id")) { ActivityNoteCard(role, head, showPreview = false, displayZone = zone) } }
                if (heads.isEmpty()) Text("尚无关联的活动记录。没有记录不表示已经完成。", style = MaterialTheme.typography.bodySmall)
            }
    }
}

/** Date selection filters existing user-visible records; it never changes their identity or audience. */
@Composable
internal fun AutonomyDateRecords(role: String, date: LocalDate, zone: ZoneId) {
    val context = LocalContext.current
    var revision by remember(role, date) { mutableIntStateOf(0) }
    var busy by remember(role, date) { mutableStateOf(true) }
    var error by remember(role, date) { mutableStateOf("") }
    var activities by remember(role, date) { mutableStateOf<List<JSONObject>>(emptyList()) }
    var journal by remember(role, date) { mutableStateOf<List<JSONObject>>(emptyList()) }
    LaunchedEffect(role, date, zone, revision) {
        busy = true
        try {
            val result = withContext(Dispatchers.IO) {
                val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
                val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                suspend fun readDay(page: (Int) -> JSONObject): List<JSONObject> {
                    val result = mutableListOf<JSONObject>()
                    var offset = 0
                    do {
                        currentCoroutineContext().ensureActive()
                        val data = page(offset)
                        result += jsonRows(data.getJSONArray("items")).filter { it.optLong("at") in start until end }
                        if (data.isNull("next_offset")) break
                        offset = data.getInt("next_offset")
                    } while (true)
                    return result
                }
                readDay { PrivateStateView.project(ActivityNotes.page(context, role, "activity", null, it)) } to
                    readDay { PrivateStateView.project(AutonomousJournal(context).page(role, it)) }
            }
            activities = result.first; journal = result.second; error = ""
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { AppLogger.e("AutonomyRecords", "读取当天记录失败", failure); error = "当天记录读取失败，请刷新重试。" }
        finally { busy = false }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("当天唤醒记录", style = MaterialTheme.typography.titleMedium)
        TextButton(enabled = !busy, onClick = { revision++ }) { Text("刷新") }
    }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
    if (!busy && error.isBlank() && activities.isEmpty() && journal.isEmpty()) Text("这一天没有留存唤醒记录。")
    activities.forEach { head -> key(head.getString("id")) { ActivityNoteCard(role, head, displayZone = zone) } }
    if (journal.isNotEmpty()) PrivateFold("执行记录 · ${journal.size}条") {
        journal.forEach { row ->
            Text("${Instant.ofEpochMilli(row.getLong("at")).atZone(zone).format(DateTimeFormatter.ofPattern("HH:mm"))} · ${row.getString("source")}", style = MaterialTheme.typography.titleSmall)
            Text(row.optString("detail"))
            if (row.has("error")) Text(row.getString("error"), color = MaterialTheme.colorScheme.error)
        }
    }
}
