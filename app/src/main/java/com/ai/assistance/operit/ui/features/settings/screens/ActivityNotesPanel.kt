package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import com.ai.assistance.operit.core.companion.ActivityNotes
import com.ai.assistance.operit.core.companion.CalendarActivityReceipt
import com.ai.assistance.operit.core.companion.PrivateStateView
import com.ai.assistance.operit.core.companion.VisibleActivityArchive
import com.ai.assistance.operit.core.companion.VisibleActivityBrowse
import com.ai.assistance.operit.core.companion.VisibleActivitySource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
    val archive = remember(context) { VisibleActivityArchive(context) }
    val source = if (wakingOnly) VisibleActivitySource.WAKING_NOTES else VisibleActivitySource.NOTES
    var browse by remember(role, source) { mutableStateOf<VisibleActivityBrowse?>(null) }
    var offset by remember(role, source) { mutableIntStateOf(0) }
    var revision by remember(role, source) { mutableIntStateOf(0) }
    val read = readVisibleActivity(listOf(context, role, source, offset, revision)) {
        val snapshot = browse ?: withContext(Dispatchers.IO) { archive.open(role, source) }.also { browse = it }
        withContext(Dispatchers.IO) { PrivateStateView.project(archive.page(snapshot, offset)) }
    }
    val rows = jsonRows(read.value?.getJSONArray("items"))
    val next = (read.value?.opt("next_offset") as? Number)?.toInt()
    val busy = read.loading
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (wakingOnly) {
            Text("醒来时他愿意留下的话，也可能只是一点印象或感受。", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        } else {
            Text("这段时间", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
        }
        TextButton(enabled = !busy, onClick = {
            if (!read.failed) { browse = null; offset = 0 }
            revision++
        }) { Text(if (read.failed) "重新读取此页" else "从最新刷新") }
    }
    if (!wakingOnly) Text("留下的想法和实际做过的事。没有发消息，也可以有自己的随记。", style = MaterialTheme.typography.bodySmall)
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (read.failed) Text("随记暂时未能读取。", color = MaterialTheme.colorScheme.error)
    if (!busy && !read.failed && rows.isEmpty()) Text(if (wakingOnly) "尚未留存可见的梦醒随记。旧梦和旧私密随记没有自动公开。" else "这一页没有活动记录。", style = MaterialTheme.typography.bodyMedium)
    rows.forEach { row -> key(row.getString("id"), row.getInt("version")) {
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ActivityNoteCard(role: String, head: JSONObject, showPreview: Boolean = true, displayZone: java.time.ZoneId? = null) {
    val context = androidx.compose.ui.platform.LocalContext.current
    fun displayTime(at: Long): String = if (displayZone == null || at <= 0) privateTime(at) else
        java.time.Instant.ofEpochMilli(at).atZone(displayZone).format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm:ss"))
    val activityId = head.getString("id")
    val archive = remember(context) { VisibleActivityArchive(context) }
    var expanded by remember(role, activityId) { mutableStateOf(false) }
    var returnToSummary by remember(role, activityId) { mutableStateOf(false) }
    val summaryAnchor = remember(role, activityId) { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    var offset by remember(role, activityId) { mutableIntStateOf(0) }
    var reload by remember(role, activityId) { mutableIntStateOf(0) }
    var browse by remember(role, activityId) { mutableStateOf<VisibleActivityBrowse?>(null) }
    val summary = readVisibleActivity(listOf(context, role, activityId, head.optInt("version")), enabled = showPreview && !expanded) {
        withContext(Dispatchers.IO) { PrivateStateView.project(ActivityNotes.page(context, role, "activity", activityId, 0)) }
    }
    val read = readVisibleActivity(listOf(context, role, activityId, head.optInt("version"), offset, reload), enabled = expanded) {
        val snapshot = browse ?: withContext(Dispatchers.IO) {
            archive.open(role, VisibleActivitySource.PARTS, activityId)
        }.also { browse = it }
        withContext(Dispatchers.IO) {
            val page = archive.page(snapshot, offset)
            val visible = jsonRows(page.getJSONArray("items")).map { CalendarActivityReceipt.present(role, it) }
            PrivateStateView.project(page.put("items", JSONArray(visible)))
        }
    }
    val parts = jsonRows(read.value?.getJSONArray("items")).asReversed()
    val next = (read.value?.opt("next_offset") as? Number)?.toInt()
    val busy = read.loading

    // Wait for the collapsed card and its scroll container to have their new bounds.
    val restoreModifier = if (!expanded && returnToSummary) Modifier.onGloballyPositioned {
        if (returnToSummary) {
            returnToSummary = false
            scope.launch { summaryAnchor.bringIntoView() }
        }
    } else Modifier
    OutlinedCard(Modifier.fillMaxWidth().then(restoreModifier)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(displayTime(head.optLong("at")), modifier = Modifier.bringIntoViewRequester(summaryAnchor),
                style = MaterialTheme.typography.labelMedium)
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
                val preview = summary.value?.optJSONObject("item")?.optString("note_preview").orEmpty()
                when {
                    summary.failed -> Text("随记暂时无法核对。", style = MaterialTheme.typography.bodySmall)
                    preview.isNotBlank() -> Text(preview, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    !summary.loading -> Text("未留存可见随记。", style = MaterialTheme.typography.bodyMedium)
                }
            }
            TextButton(onClick = {
                returnToSummary = false
                expanded = !expanded
            }) { Text(if (expanded) "收起" else "展开当时的记录") }
            if (expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (read.failed) {
                        Text("这一页片段暂时读不到。", color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { reload++ }) { Text("重试读取片段") }
                    }
                    if (!busy && !read.failed && parts.isEmpty()) Text("这一页没有可见片段。")
                    parts.forEach { row -> key(row.getString("id")) {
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
                                    val receipt = activitySchedulePresentation(c)
                                    val time = if (receipt.showTime) " · " + displayTime(c.getLong("at")) else ""
                                    Text(receipt.label + time, style = MaterialTheme.typography.labelMedium)
                                    val purpose = c.optString("purpose")
                                    if (receipt.showPurpose && purpose.isNotBlank()) {
                                        Text(purpose, style = MaterialTheme.typography.bodyMedium)
                                    }
                                    ActivityCalendarOriginal(role, row)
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
                        TextButton(enabled = next != null && !busy && !read.failed, onClick = { next?.let { offset = it } }) { Text("更早片段") }
                    }
                    if (parts.isNotEmpty()) TextButton(onClick = {
                        returnToSummary = true
                        expanded = false
                    }) { Text("收起活动记录") }
                }
            }
        }
    }
}
