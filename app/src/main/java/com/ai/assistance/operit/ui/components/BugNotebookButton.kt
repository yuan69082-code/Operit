package com.ai.assistance.operit.ui.components

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.ai.assistance.operit.util.BugNotebook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

@Composable
fun BugNotebookButton() {
    var open by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }) { Text("Bug 本 · 查看与导出") }
    if (open) BugNotebookDialog { open = false }
}

@Composable
private fun BugNotebookDialog(close: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val book = remember(context) { BugNotebook(context) }
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf(emptyList<JSONObject>()) }
    var offset by remember { mutableStateOf(0) }
    var openOnly by remember { mutableStateOf(true) }
    var refresh by remember { mutableStateOf(0) }
    var selected by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) scope.launch {
            busy = true
            try {
                withContext(Dispatchers.IO) {
                    requireNotNull(context.contentResolver.openOutputStream(uri, "wt")) { "无法打开导出文件" }
                        .bufferedWriter().use { book.export(it) }
                }
                message = "全部问题已导出"
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { message = "导出失败：${failure.message}" }
            finally { busy = false }
        }
    }
    LaunchedEffect(offset, openOnly, refresh) {
        try { rows = withContext(Dispatchers.IO) { book.page(offset, openOnly) } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { message = "读取失败：${failure.message}"; rows = emptyList() }
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().systemBarsPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Bug 本", style = MaterialTheme.typography.headlineSmall)
                    TextButton(onClick = close) { Text("关闭") }
                }
                Text("系统报错与模型主动报告保存在本机；同类问题累计次数。记录问题不等于已经修好。", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = openOnly, onClick = { openOnly = !openOnly; offset = 0 }, label = { Text(if (openOnly) "仅未处理" else "全部问题") })
                    TextButton(onClick = { refresh++ }) { Text("刷新") }
                    TextButton(enabled = !busy, onClick = { export.launch("operit-bugs.json") }) { Text("导出全部") }
                }
                if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall)
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (rows.isEmpty()) item { Text("当前没有问题记录") }
                    items(rows, key = { it.getString("id") }) { row ->
                        val id = row.getString("id")
                        OutlinedCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(row.getString("title"), style = MaterialTheme.typography.titleMedium)
                                val status = when {
                                    row.optBoolean("auto_repaired") -> "已自动修正"
                                    row.optString("status") == "resolved" -> "已处理"
                                    else -> "未处理"
                                }
                                Text("$status · ${row.optLong("count")} 次 · ${row.optString("source")}", style = MaterialTheme.typography.bodySmall)
                                Text(DateFormat.getDateTimeInstance().format(Date(row.optLong("last_at"))), style = MaterialTheme.typography.bodySmall)
                                Text(row.optString("detail").take(240))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(onClick = { selected = if (selected == id) null else id }) { Text(if (selected == id) "收起" else "详情") }
                                    TextButton(onClick = { clipboard.setText(AnnotatedString(describe(row))); message = "问题详情已复制" }) { Text("复制") }
                                    TextButton(enabled = !busy, onClick = {
                                        scope.launch {
                                            busy = true
                                            try {
                                                withContext(Dispatchers.IO) { book.resolve(id, row.optString("status") != "resolved") }
                                                refresh++
                                            } catch (cancelled: CancellationException) { throw cancelled }
                                            catch (failure: Exception) { message = "状态未保存：${failure.message}" }
                                            finally { busy = false }
                                        }
                                    }) { Text(if (row.optString("status") == "resolved") "重新打开" else "标记处理") }
                                }
                                if (selected == id) SelectionContainer { Text(describe(row), style = MaterialTheme.typography.bodySmall) }
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(enabled = offset > 0, onClick = { offset = (offset - 20).coerceAtLeast(0) }) { Text("上一页") }
                    Text("第 ${offset / 20 + 1} 页")
                    TextButton(enabled = rows.size == 20, onClick = { offset += 20 }) { Text("下一页") }
                }
            }
        }
    }
}

private fun describe(row: JSONObject): String = buildString {
    listOf("title" to "问题", "id" to "编号", "version" to "版本", "source" to "来源", "status" to "状态",
        "role" to "助手", "chat" to "窗口", "event" to "事件/回执", "detail" to "实际现象",
        "expected" to "预期", "steps" to "复现步骤", "disposition" to "处理情况", "stack" to "异常堆栈").forEach { (key, label) ->
        row.optString(key).takeIf { it.isNotBlank() }?.let { append(label).append("：").append(it).append("\n\n") }
    }
    append("出现次数：${row.optLong("count")}\n")
    append("首次：${DateFormat.getDateTimeInstance().format(Date(row.optLong("first_at")))}\n")
    append("最近：${DateFormat.getDateTimeInstance().format(Date(row.optLong("last_at")))}")
}
