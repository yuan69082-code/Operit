package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.companion.DreamArchive
import com.ai.assistance.operit.core.companion.DreamContinuation
import com.ai.assistance.operit.core.companion.SubjectLife
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.json.JSONObject

@Composable
internal fun DreamArchivePanel(role: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var offset by remember(role) { mutableIntStateOf(0) }
    var refresh by remember(role) { mutableIntStateOf(0) }
    var page by remember(role) { mutableStateOf<JSONObject?>(null) }
    var selected by remember(role) { mutableStateOf<JSONObject?>(null) }
    var error by remember(role) { mutableStateOf("") }
    LaunchedEffect(role, offset, refresh) {
        page = null
        error = ""
        try { page = withContext(Dispatchers.IO) { DreamArchive(context).page(role, offset) } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: "读取完整梦境失败" }
    }
    PrivateFold("完整梦境") {
        Text("这里可以查看已保存的梦。主体醒来时会自然想起片段或全文。")
        if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
        val items = page?.getJSONArray("items")
        if (items?.length() == 0) Text("还没有已保存的梦境。")
        for (index in 0 until (items?.length() ?: 0)) {
            val row = requireNotNull(items).getJSONObject(index)
            TextButton(onClick = { selected = row }) {
                Text("${DateFormat.getDateTimeInstance().format(Date(row.getLong("at")))} · ${row.getJSONObject("content").getString("title")}")
            }
        }
        Row {
            TextButton(enabled = offset > 0, onClick = { offset -= 8 }) { Text("上一页") }
            TextButton(enabled = page?.isNull("next_offset") == false, onClick = { offset += 8 }) { Text("下一页") }
            TextButton(onClick = { refresh++ }) { Text("刷新") }
        }
    }
    selected?.let { row ->
        var record by remember(role, row) { mutableStateOf<JSONObject?>(null) }
        var detailError by remember(role, row) { mutableStateOf("") }
        var segmentOffset by remember(role, row) { mutableIntStateOf(0) }
        var detailRefresh by remember(role, row) { mutableIntStateOf(0) }
        var busy by remember(role, row) { mutableStateOf(false) }
        LaunchedEffect(role, row, segmentOffset, detailRefresh) {
            while (isActive) {
            try { record = withContext(Dispatchers.IO) {
                requireNotNull(DreamArchive(context).detail(role, row.getString("kind"), row.getString("id"), segmentOffset)) { "找不到这条梦境" }
            } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { detailError = failure.message ?: "读取梦境失败" }
            delay(3_000)
            }
        }
        AlertDialog(onDismissRequest = { selected = null },
            title = { Text(row.getJSONObject("content").getString("title")) },
            text = {
                val segments = record?.getJSONArray("segments")
                LazyColumn(Modifier.heightIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    record?.optJSONObject("design")?.let { design ->
                        val length = when (design.optString("rhythm")) { "short" -> "短梦"; "medium" -> "中梦"; "long" -> "长梦"; "custom" -> "自定次数"; else -> "原安排" }
                        val intensity = when (design.optString("intensity")) { "heavy" -> "重度"; "normal" -> "正常"; else -> "程度未记录" }
                        item { Text("$length · $intensity · 主体已参与 ${record!!.optInt("subject_turns")} / ${record!!.optInt("planned_turns")} 次", style = MaterialTheme.typography.labelLarge) }
                    }
                    record?.takeIf { it.optString("kind") == "dream_process" }?.let { detail ->
                        item {
                            Text(when (detail.optString("status")) {
                                "running" -> "梦境进行中"
                                "resume_authorized", "resume_claimed" -> "已安排续梦，等待执行"
                                else -> "停止原因：${DreamContinuation.reasonLabel(detail.optString("end_reason"))}"
                            })
                            if (detail.optString("last_error").isNotBlank()) Text(detail.getString("last_error"), style = MaterialTheme.typography.bodySmall)
                            if (detail.optInt("manual_resume_count") > 0 || detail.optInt("retry_count") > 0)
                                Text("手动续梦 ${detail.optInt("manual_resume_count")} 次 · 自动重试 ${detail.optInt("retry_count")} / ${DreamContinuation.MAX_RETRIES} 次")
                            if (detail.optBoolean("can_resume") && detail.optLong("next_retry_at") > 0)
                                Text("下次自动续梦：${DateFormat.getTimeInstance().format(Date(detail.getLong("next_retry_at")))}")
                            if (!detail.optBoolean("same_sleep") && detail.optString("status") in DreamContinuation.paused)
                                Text("这场梦所属的睡眠已结束，不再自动续接，也不会影响下次做梦。")
                            if (detail.optBoolean("can_resume")) Row {
                                listOf("resume" to "现在续梦", "end" to "结束续梦").forEach { (choice, label) ->
                                    TextButton(enabled = !busy, onClick = { scope.launch {
                                        busy = true
                                        try {
                                            withContext(Dispatchers.IO) { SubjectLife(context).dreamChoice(role, row.getString("id"), choice,
                                                if (choice == "resume") "用户选择从未完成步骤续梦" else "用户选择保留片段并停止续梦") }
                                            detailError = ""; detailRefresh++
                                        } catch (cancelled: CancellationException) { throw cancelled }
                                        catch (failure: Exception) { detailError = failure.message.orEmpty() }
                                        finally { busy = false }
                                    } }) { Text(label) }
                                }
                            }
                        }
                    }
                    if (detailError.isNotBlank()) item { Text(detailError, color = MaterialTheme.colorScheme.error) }
                    else if (segments == null) item { Text("正在读取…") }
                    else if (segments.length() == 0) item { Text("这次梦没有完成的片段。") }
                    else for (index in 0 until segments.length()) {
                        val segment = segments.getJSONObject(index)
                        val label = when (segment.getString("actor")) {
                            "subject" -> "主体"
                            "environment" -> "梦中场景"
                            else -> "梦境"
                        }
                        item { Text(label, style = MaterialTheme.typography.labelMedium) }
                        for (part in segment.getString("text").chunked(2500))
                            item { SelectionContainer { Text(part) } }
                    }
                    item { Row {
                        TextButton(enabled = segmentOffset > 0, onClick = { segmentOffset = (segmentOffset - 20).coerceAtLeast(0) }) { Text("前面的片段") }
                        TextButton(enabled = record?.isNull("next_segment_offset") == false, onClick = { segmentOffset += 20 }) { Text("后面的片段") }
                    } }
                }
            },
            confirmButton = { TextButton(onClick = { selected = null }) { Text("关闭") } })
    }
}
