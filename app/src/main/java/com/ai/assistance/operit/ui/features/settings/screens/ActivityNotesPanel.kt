package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import com.ai.assistance.operit.core.companion.ActivityNotes
import com.ai.assistance.operit.core.companion.PrivateStateView
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

internal fun privateTime(at: Long): String = if (at > 0) DateFormat.getDateTimeInstance().format(Date(at)) else "时间未留存"
internal fun jsonRows(rows: JSONArray?) = if (rows == null) emptyList() else (0 until rows.length()).map { rows.getJSONObject(it) }

/** User-visible notes only. Old private companion_note and complete private dreams are not projected. */
@Composable
internal fun ActivityNotesPanel(role: String, wakingOnly: Boolean = false) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var offset by remember(role, wakingOnly) { mutableIntStateOf(0) }
    var revision by remember(role, wakingOnly) { mutableIntStateOf(0) }
    var rows by remember(role, wakingOnly) { mutableStateOf<List<JSONObject>>(emptyList()) }
    var next by remember(role, wakingOnly) { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(role, wakingOnly, offset, revision) {
        busy = true; error = null
        try {
            val page = withContext(Dispatchers.IO) { PrivateStateView.project(ActivityNotes.page(context, role, if (wakingOnly) "waking_note" else "activity", null, offset)) }
            rows = jsonRows(page.getJSONArray("items"))
            next = page.opt("next_offset").let { if (it is Number) it.toInt() else null }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { AppLogger.e("ActivityNotesPanel", "随记读取失败", failure); error = "随记暂时未能读取，原记录没有因此删除。" }
        finally { busy = false }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (wakingOnly) {
            Text("醒来时他愿意留下的话，也可能只是一点印象或感受。", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        } else {
            Text("这段时间", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
        }
        TextButton(enabled = !busy, onClick = { revision++ }) { Text("刷新") }
    }
    if (!wakingOnly) Text("留下的想法和实际做过的事。没有发消息，也可以有自己的随记。", style = MaterialTheme.typography.bodySmall)
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (!busy && error == null && rows.isEmpty()) Text(if (wakingOnly) "尚未留存可见的梦醒随记。旧梦和旧私密随记没有自动公开。" else "这一页没有活动记录。", style = MaterialTheme.typography.bodyMedium)
    if (error == null) rows.forEach { row -> key(row.getString("id"), row.getInt("version")) {
        if (wakingOnly) OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(privateTime(row.optLong("at")), style = MaterialTheme.typography.labelMedium)
                if (row.optBoolean("withdrawn")) Text("这段随记在生成修订时已撤回。原文保留在变更记录中。")
                else SelectionContainer { Text(row.getJSONObject("content").getString("text")) }
                Text("梦中的情节不是现实经历；查看随记也不代表它已在聊天中分享。", style = MaterialTheme.typography.bodySmall)
            }
        } else ActivityNoteCard(role, row)
    } }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(enabled = !busy && offset > 0, onClick = { offset = (offset - 8).coerceAtLeast(0) }) { Text("上一页") }
        TextButton(enabled = !busy && next != null, onClick = { next?.let { offset = it } }) { Text("下一页") }
    }
}

@Composable
internal fun ActivityNoteCard(role: String, head: JSONObject, showPreview: Boolean = true, displayZone: java.time.ZoneId? = null) {
    val context = androidx.compose.ui.platform.LocalContext.current
    fun displayTime(at: Long): String = if (displayZone == null || at <= 0) privateTime(at) else
        java.time.Instant.ofEpochMilli(at).atZone(displayZone).format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm:ss"))
    val activityId = head.getString("id")
    var expanded by remember(role, activityId) { mutableStateOf(false) }
    var offset by remember(role, activityId) { mutableIntStateOf(0) }
    var reload by remember(role, activityId) { mutableIntStateOf(0) }
    var parts by remember(role, activityId, offset) { mutableStateOf<List<JSONObject>?>(null) }
    var next by remember(role, activityId, offset) { mutableStateOf<Int?>(null) }
    var error by remember(role, activityId, offset) { mutableStateOf(false) }
    var busy by remember(role, activityId, offset) { mutableStateOf(true) }
    LaunchedEffect(role, activityId, expanded, offset, reload) {
        if (!expanded) return@LaunchedEffect
        busy = true
        error = false
        try {
            val page = withContext(Dispatchers.IO) {
                PrivateStateView.project(ActivityNotes.page(context, role, "activity_part", activityId, offset))
            }
            parts = jsonRows(page.getJSONArray("items")).asReversed()
            next = (page.opt("next_offset") as? Number)?.toInt()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            AppLogger.e("ActivityNoteCard", "活动片段读取失败", failure)
            error = true
        } finally { busy = false }
    }

    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(displayTime(head.optLong("at")), style = MaterialTheme.typography.labelMedium)
            val status = when (head.optString("status")) {
                "quiet" -> "安静 · 未发消息"
                "message_saved" -> "聊天消息已保存"
                "wake_deadline" -> "到点询问 · 等待已结束"
                "not_started", "received" -> "已接收 · 尚无开始记录"
                "interrupted" -> "本次活动中断"
                "cancelled" -> "本次活动已取消"
                "failed" -> "本次活动未正常完成"
                "finished" -> if (head.optInt("message_count") == 0) "安静 · 未发消息" else "本次活动已结束"
                "started" -> "已开始 · 尚无结束记录"
                else -> "结束情况未留存"
            }
            Text(status, style = MaterialTheme.typography.titleSmall)
            if (head.optInt("message_count") > 0) {
                Text("已保存 ${head.getInt("message_count")} 条聊天表达", style = MaterialTheme.typography.bodySmall)
            }
            if (!expanded && showPreview) {
                if (head.optString("note_preview").isNotBlank()) {
                    Text(head.getString("note_preview"), maxLines = 3, overflow = TextOverflow.Ellipsis)
                } else Text("未留存可见随记。", style = MaterialTheme.typography.bodyMedium)
            }
            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起" else "展开当时的记录") }
            AnimatedVisibility(expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (error) {
                        Text("这一页片段暂时读不到。", color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { reload++ }) { Text("重试读取片段") }
                    }
                    if (!busy && !error && parts?.isEmpty() == true) Text("这一页没有可见片段。")
                    parts.orEmpty().forEach { row -> key(row.getString("id")) {
                        if (row.optBoolean("withdrawn")) Text("一段输出已由生成修订撤回", style = MaterialTheme.typography.labelSmall)
                        else {
                            val c = row.getJSONObject("content")
                            when (row.getString("kind")) {
                                "note", "waking" -> SelectionContainer { Text(c.getString("text")) }
                                "private_choice" -> Text("这一次，他明确选择不公开随记。", style = MaterialTheme.typography.bodySmall)
                                "report_failure" -> Text("本次内部状态回报未能采用，原状态保留；已保存的表达和操作不会重做。", style = MaterialTheme.typography.bodySmall)
                                "message" -> {
                                    Text("已保存的聊天表达 · ${displayTime(c.getLong("timestamp"))}", style = MaterialTheme.typography.labelMedium)
                                    SelectionContainer { Text(c.getString("text")) }
                                }
                                "schedule" -> {
                                    val kind = if (c.optString("schedule_kind") == "exploration") "探索" else "主动联系"
                                    Text(if (c.optBoolean("paused")) "已暂停后续${kind}安排" else "已保存的${kind}安排 · ${displayTime(c.optLong("at"))}",
                                        style = MaterialTheme.typography.labelMedium)
                                    if (!c.optBoolean("paused")) Text(c.optString("purpose"), style = MaterialTheme.typography.bodyMedium)
                                }
                                "operation" -> {
                                    val outcome = when (c.optString("status")) { "started" -> "开始尝试"; "completed" -> "已完成"; "failed" -> "未成功"; "cancelled" -> "已取消"; "partial" -> "部分完成"; else -> "结果尚未确认" }
                                    Text("${c.getString("tool")} · $outcome", style = MaterialTheme.typography.bodySmall)
                                    var technical by remember(row.getString("id")) { mutableStateOf(false) }
                                    TextButton(onClick = { technical = !technical }) { Text(if (technical) "收起回执" else "实际回执") }
                                    if (technical) SelectionContainer { Text(c.toString(2), style = MaterialTheme.typography.bodySmall) }
                                }
                            }
                        }
                    } }
                    if (offset > 0 || next != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(enabled = offset > 0 && !busy, onClick = { offset = (offset - 8).coerceAtLeast(0) }) { Text("较新片段") }
                        TextButton(enabled = next != null && !busy && !error, onClick = { next?.let { offset = it } }) { Text("更早片段") }
                    }
                    if (parts.orEmpty().isNotEmpty()) TextButton(onClick = { expanded = false }) { Text("收起活动记录") }
                }
            }
        }
    }
}
