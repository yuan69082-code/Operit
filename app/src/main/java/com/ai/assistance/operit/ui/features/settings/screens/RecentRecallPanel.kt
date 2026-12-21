package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.companion.AssistantWindowRouter
import com.ai.assistance.operit.core.companion.CompanionStore
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

private val events = mapOf(
    "surfaced" to "浮现", "opened" to "主动查阅", "associated" to "产生关联", "acted" to "已行动",
    "waking_note" to "留下梦醒随记", "decided" to "作出决定", "continued" to "继续",
    "reinterpreted" to "有了新理解", "rescheduled" to "调整回看时间", "paused" to "暂缓", "released" to "放下"
)
private val reasons = mapOf(
    "WAKING_RECALL" to "梦醒时", "CURRENT_INPUT_RELEVANCE" to "和当前话题有关", "DUE" to "到了回看时间",
    "ACTIVE_CONCERN" to "近期挂心", "UNRESOLVED" to "尚未解决", "AUTONOMOUS_CHOICE" to "自由时间",
    "USER_INPUT_CITED" to "引用了你的话", "COMPLETED_RECEIPT" to "操作成功"
)
private val sources = mapOf(
    "dream_process" to "梦境", "dream" to "梦境", "dream_understanding" to "梦醒理解", "thought" to "念头",
    "episode" to "事件", "experience" to "经历", "decision" to "决定", "direction" to "方向",
    "action" to "行动", "activity_part" to "活动随记", "inner" to "内部状态", "memory" to "记忆"
)
private fun citation(ref: JSONObject): String {
    val kind = ref.getString("kind")
    return (sources[kind] ?: kind) + " · " + ref.getString("id").takeLast(8) + "  第" + ref.getLong("version") + "版"
}

@Composable
internal fun RecentRecallPanel(role: String) {
    val context = LocalContext.current
    var offset by remember(role) { mutableIntStateOf(0) }
    var revision by remember(role) { mutableIntStateOf(0) }
    var filter by remember(role) { mutableStateOf<String?>(null) }
    var rows by remember(role) { mutableStateOf(emptyList<JSONObject>()) }
    var message by remember(role) { mutableStateOf("") }
    val fmt = remember { DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault()) }
    LaunchedEffect(role, offset, revision, filter) {
        message = "读取中…"
        rows = emptyList()
        try {
            val source = filter
            rows = withContext(Dispatchers.IO) {
                val chat = requireNotNull(AssistantWindowRouter.chat(context, role)) { "请先为这位助手建立私聊窗口" }
                val store = CompanionStore(context)
                if (source == null) store.recentRecall(role, chat, offset)
                else store.recallPage(role, chat, source, offset)
            }
            message = if (rows.isEmpty()) "这个窗口还没有回想记录。" else ""
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            message = "读取失败 · " + failure.message.orEmpty()
        }
    }
    Text("浮现表示材料送达过。主动查阅、形成念头或行动会另外记录。查看这里不会增加次数。", style = MaterialTheme.typography.bodySmall)
    if (message.isNotEmpty()) Text(message)
    if (filter != null) TextButton(onClick = { filter = null; offset = 0 }) { Text("返回全部回想") }
    rows.take(8).forEach { row ->
        val origin = row.getJSONObject("origin")
        val target = row.optJSONObject("target")
        val kind = row.getString("kind")
        val reason = reasons[row.optString("reason")]
        HorizontalDivider()
        Text(fmt.format(Instant.ofEpochMilli(row.getLong("at"))) + "   " + (events[kind] ?: kind) +
            reason?.let { " · $it" }.orEmpty(), style = MaterialTheme.typography.labelLarge)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOfNotNull(origin, target).forEach { ref ->
                val source = ref.getString("kind") + ":" + ref.getString("id")
                TextButton(onClick = { filter = source; offset = 0 }, enabled = filter != source, modifier = Modifier.weight(1f)) {
                    Text((if (ref === origin) "来源  " else "后续  ") + citation(ref))
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(enabled = offset > 0, onClick = { offset -= 8 }) { Text("上一页") }
        TextButton(onClick = { offset = 0; revision++ }) { Text("刷新") }
        TextButton(enabled = rows.size > 8, onClick = { offset += 8 }) { Text("下一页") }
    }
}
