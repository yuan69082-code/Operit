package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.ai.assistance.operit.core.memory.MemoryTurnLedger
import com.ai.assistance.operit.core.memory.memoryRows
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

@Composable
internal fun MemoryTurnButton(actor: String) {
    var open by remember(actor) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }) { Text("本轮记忆查看") }
    if (!open) return
    val context = LocalContext.current
    var article by remember(actor) { mutableStateOf<JournalKey?>(null) }
    var turns by remember(actor) { mutableStateOf<List<JSONObject>?>(null) }
    var error by remember(actor) { mutableStateOf(false) }
    var pos by remember(actor) { mutableIntStateOf(0) }
    LaunchedEffect(actor) {
        try {
            turns = withContext(Dispatchers.IO) { MemoryTurnLedger(context).page(actor) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = true }
    }
    article?.let { key -> JournalOriginal(actor, null, key) { article = null } }
    Dialog(onDismissRequest = { open = false }) {
        Surface(shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.fillMaxWidth().heightIn(max = 640.dp).padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("本轮记忆查看", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = { open = false }) { Text("关闭") }
                }
                val pages = turns
                when {
                    error -> Text("暂时读不到本机记录，聊天和记忆仍保留。")
                    pages == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    pages.isEmpty() -> Text("还没有本机记录。开启内部状态后，私聊请求收到响应时会在这里显示。")
                    else -> {
                        val turn = pages[pos]
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween) {
                            TextButton(enabled = pos + 1 < pages.size, onClick = { pos++ }) { Text("上一轮") }
                            Text(if (pos == 0) "最近一轮" else "往前 $pos 轮", style = MaterialTheme.typography.labelMedium)
                            TextButton(enabled = pos > 0, onClick = { pos-- }) { Text("下一轮") }
                        }
                        key(pos) { TurnBody(turn, Modifier.weight(1f, fill = false)) { article = it } }
                    }
                }
            }
        }
    }
}

private val lanes = listOf("concern" to "持续惦记", "related" to "话题关联", "natural" to "自然浮现", "active" to "主动查询与查阅")
private val relations = mapOf("updates" to "后续发展", "about" to "相关经历", "contradicts" to "存在分歧",
    "part_of" to "分支", "participant" to "参与人物", "experience" to "体验", "causes" to "因果记录")
private val actions = mapOf("story" to "展开主题档案", "get" to "核对记录", "history" to "查阅旧版",
    "source" to "查原话", "timeline" to "查发展历程", "search" to "搜索返回的条目", "thread_get" to "查未结事项", "links" to "查关联")

@Composable
internal fun TurnBody(turn: JSONObject, modifier: Modifier, onRead: (JournalKey) -> Unit) {
    val rows = turn.getJSONArray("rows").memoryRows()
    val small = MaterialTheme.typography.bodySmall
    val opened = rows.lastOrNull { it.optString("lane") == "active" && it.optString("why") == "get" &&
        it.optString("uuid").isNotBlank() && it.optInt("revision") > 0 }
    var expanded by remember { mutableStateOf(opened?.optString("lane")) }
    LazyColumn(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Text(turn.getString("window") + if (turn.getBoolean("wake")) " · 自主活动" else " · 私聊")
            Text(DateFormat.getDateTimeInstance().format(Date(turn.getLong("at"))), style = small)
            Text(if (rows.isEmpty()) "本轮没有记忆材料记录。" else "这里能看见哪些材料送达或被查阅。是否采纳还要看后续。", style = small)
            if (opened != null) {
                Text("最近一次核对", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                TextButton(onClick = { onRead(JournalKey(opened.getString("uuid"), opened.getInt("revision"))) }) {
                    Text("《${journalTitle(opened.optString("title"))}》  ›", style = MaterialTheme.typography.titleMedium)
                }
            }
            PrivateFold("传入规模、省略与技术详情") {
                Text("系统提供约 ${turn.getLong("tokens")} Token · 主动查询返回约 ${turn.getLong("tool_tokens")} Token", style = small)
                Text("重复省略 ${turn.getInt("duplicates")} 条 · 篇幅限制省略 ${turn.getInt("omitted")} 条", style = small)
                Text("按文本估算，每份材料计一次。续轮重发与整轮计费另算。", style = small)
                rows.forEach { entry ->
                    val identifier = entry.optString("uuid", entry.optString("reference"))
                    Text("${entry.optString("title")} · $identifier · 版本 ${entry.optInt("revision").takeIf { it > 0 } ?: "未留存"}", style = small)
                }
            }
        }
        for ((lane, label) in lanes) {
            val entries = rows.filter { it.optString("lane") == lane }
            if (entries.isEmpty()) continue
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                        Row(Modifier.fillMaxWidth().clickable(enabled = entries.isNotEmpty()) {
                            expanded = if (expanded == lane) null else lane
                        }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("$label  ${entries.size} 条", Modifier.weight(1f))
                            if (entries.isNotEmpty()) Text(if (expanded == lane) "收起" else "展开",
                                color = MaterialTheme.colorScheme.primary, style = small)
                        }
                        if (expanded == lane) for (entry in entries) {
                            val reason = entry.getString("why")
                            val revision = entry.optInt("revision")
                            val id = if (reason == "history" || reason == "links") entry.optString("reference")
                                else entry.optString("uuid")
                            Text(journalTitle(entry.optString("title")), style = MaterialTheme.typography.titleSmall)
                            Text(actions[reason] ?: reason, style = small)
                            if (entry.optString("related_to").isNotBlank()) {
                                val relation = if (lane == "concern") "进度" else relations[entry.optString("relation")] ?: "关联"
                                Text("$relation · " + journalTitle(entry.getString("related_to")), style = small)
                            }
                            if (entry.has("at")) Text("原记录 · " + privateTime(entry.optLong("at")), style = small)
                            if (revision > 0 && id.isNotBlank()) {
                                TextButton(onClick = { onRead(JournalKey(id, revision)) }) { Text("看这一版原文") }
                            }
                            Spacer(Modifier.height(8.dp))
                        }
                    }
                }
            }
        }
        item {
            Text("回复节选", style = MaterialTheme.typography.titleSmall)
            Text(turn.getString("reply").ifBlank { "本轮暂无可显示的回复节选。" }, style = small)
            Text("显示最近 48 轮。已配对的两台手机同步后合并显示。主动查询按实际返回的记录计，可能含同一条的多次查阅。",
                style = small, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
