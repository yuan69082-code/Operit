package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.companion.DreamMaterialCatalog
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId

/** Selection is an immutable original excerpt; search never sends private records to a model. */
@Composable
internal fun DreamMaterialPicker(role: String, onDismiss: () -> Unit, onChoose: (JSONObject) -> Unit) {
    val context = LocalContext.current
    val catalog = remember(role) { DreamMaterialCatalog(context, role) }
    var kind by remember { mutableStateOf("memory") }
    var query by remember { mutableStateOf("") }
    var from by remember { mutableStateOf("") }
    var until by remember { mutableStateOf("") }
    var offset by remember { mutableIntStateOf(0) }
    var refresh by remember { mutableIntStateOf(0) }
    var page by remember { mutableStateOf<JSONObject?>(null) }
    var id by remember { mutableStateOf<String?>(null) }
    var start by remember { mutableIntStateOf(0) }
    var position by remember { mutableStateOf("0") }
    var fragment by remember { mutableStateOf<JSONObject?>(null) }
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(kind, offset, refresh, id, start) {
        busy = true; error = ""; fragment = null
        try {
            if (id == null) {
                page = null
                val zone = ZoneId.systemDefault()
                val begin = if (from.isBlank()) 0L else LocalDate.parse(from).atStartOfDay(zone).toInstant().toEpochMilli()
                val end = if (until.isBlank()) Long.MAX_VALUE else LocalDate.parse(until).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                page = catalog.page(kind, query.trim(), begin, end, offset)
            } else fragment = catalog.fragment(kind, requireNotNull(id), start)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: "读取素材失败，请重新查询" }
        finally { busy = false }
    }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(if (id == null) "从历史里挑选" else "原文片段") },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (id == null) {
                    DreamMaterialCatalog.kinds.entries.chunked(2).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            row.forEach { (value, label) -> FilterChip(selected = kind == value,
                                onClick = { kind = value; offset = 0 }, label = { Text(label) }) }
                        }
                    }
                    OutlinedTextField(query, { query = it }, label = { Text("关键词（标题或正文）") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(from, { from = it }, label = { Text("开始日期 YYYY-MM-DD（可留空）") }, singleLine = true)
                    OutlinedTextField(until, { until = it }, label = { Text("结束日期 YYYY-MM-DD（可留空）") }, singleLine = true)
                    TextButton(onClick = { offset = 0; refresh++ }, enabled = !busy) { Text("查询") }
                    page?.let { result ->
                        Text("共 ${result.getLong("total")} 条 · 第 ${offset / 12 + 1} 页")
                        if (result.has("notice")) Text(result.getString("notice"))
                        val rows = result.getJSONArray("items")
                        repeat(rows.length()) { i ->
                            val row = rows.getJSONObject(i)
                            OutlinedCard(onClick = { id = row.getString("id"); start = 0; position = "0" }, modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(10.dp)) {
                                    Text(row.optString("title").ifBlank { DreamMaterialCatalog.kinds.getValue(kind) })
                                    Text(row.optString("preview"), maxLines = 3, style = MaterialTheme.typography.bodySmall)
                                    Text("查看原文", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                        Row {
                            TextButton(onClick = { offset = (offset - 12).coerceAtLeast(0) }, enabled = !busy && offset > 0) { Text("上一页") }
                            TextButton(onClick = { offset = result.getInt("next_offset") }, enabled = !busy && !result.isNull("next_offset")) { Text("下一页") }
                        }
                    }
                } else {
                    Text("每段最多600字，可移动起点定位原文。选中的这一段将贯穿整场梦，原资料不会改变。")
                    OutlinedTextField(position, { position = it }, label = { Text("从第几字开始（0为开头）") }, singleLine = true)
                    TextButton(onClick = {
                        val value = position.toIntOrNull()
                        if (value == null || value < 0) error = "请输入大于等于0的数字" else { start = value; refresh++ }
                    }, enabled = !busy) { Text("定位") }
                    fragment?.let { row ->
                        Text(row.optString("title"), style = MaterialTheme.typography.titleSmall)
                        Text("原文共 ${row.getInt("total_chars")} 字 · 当前从 $start 开始")
                        Text(row.getString("text"))
                        Row {
                            TextButton(enabled = !busy && start > 0, onClick = { start = (start - 600).coerceAtLeast(0); position = start.toString() }) { Text("前一段") }
                            TextButton(enabled = !busy && !row.isNull("next_start"), onClick = { start = row.getInt("next_start"); position = start.toString() }) { Text("后一段") }
                        }
                    }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        }, confirmButton = {
            if (id != null) TextButton(enabled = !busy && fragment?.optString("text")?.isNotBlank() == true,
                onClick = { onChoose(requireNotNull(fragment)) }) { Text("选用这一段") }
        }, dismissButton = {
            TextButton(onClick = { if (id == null) onDismiss() else { id = null; start = 0 } }) { Text(if (id == null) "关闭" else "返回列表") }
        })
}
