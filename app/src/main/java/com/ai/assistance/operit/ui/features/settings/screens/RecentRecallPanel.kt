package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.companion.AssistantWindowRouter
import com.ai.assistance.operit.core.companion.CompanionStore
import com.ai.assistance.operit.core.companion.InternalStateStore
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal val recallEventNames = mapOf(
    "surfaced" to "浮现", "opened" to "主动查阅", "associated" to "产生关联", "acted" to "已行动",
    "waking_note" to "留下梦醒随记", "decided" to "作出决定", "continued" to "继续",
    "reinterpreted" to "有了新理解", "rescheduled" to "调整回看时间", "paused" to "暂缓", "released" to "放下"
)
private val reasons = mapOf(
    "WAKING_RECALL" to "梦醒时", "CURRENT_INPUT_RELEVANCE" to "和当前话题有关", "DUE" to "到了回看时间",
    "ACTIVE_CONCERN" to "近期挂心", "UNRESOLVED" to "尚未解决", "AUTONOMOUS_CHOICE" to "自由时间",
    "USER_INPUT_CITED" to "引用了你的话", "COMPLETED_RECEIPT" to "操作成功"
)
@Composable
internal fun RecentRecallPanel(role: String) {
    val context = LocalContext.current
    val window = rememberJournalWindow(role)
    var offset by remember(role, window) { mutableIntStateOf(0) }
    var revision by remember(role) { mutableIntStateOf(0) }
    var filter by remember(role, window) { mutableStateOf<String?>(null) }
    val request = listOf(role, window, offset, revision, filter)
    var rows by remember(request) { mutableStateOf(emptyList<JSONObject>()) }
    var readChat by remember(request) { mutableStateOf<String?>(null) }
    var memory by remember(request) { mutableStateOf<Pair<String, JournalKey>?>(null) }
    var selection by remember(request) { mutableStateOf<Pair<String, PrivateRecordReference>?>(null) }
    var message by remember(request) { mutableStateOf("读取中…") }
    val fmt = remember { DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault()) }
    LaunchedEffect(request) {
        message = "读取中…"
        rows = emptyList()
        try {
            val source = filter
            val position = offset
            val (chat, page) = withContext(Dispatchers.IO) {
                val chat = requireNotNull(window) { "请先为这位助手建立私聊窗口" }
                check(!InternalStateStore(context).requireRecipient(role, chat))
                val store = CompanionStore(context)
                val events = if (source == null) store.recentRecall(role, chat, position)
                    else store.recallPage(role, chat, source, position)
                check(AssistantWindowRouter.chat(context, role) == chat) { "私聊窗口已变化，请刷新" }
                chat to events
            }
            readChat = chat
            rows = page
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
        Text(fmt.format(Instant.ofEpochMilli(row.getLong("at"))) + "   " + (recallEventNames[kind] ?: "回想记录") +
            reason?.let { " · $it" }.orEmpty(), style = MaterialTheme.typography.labelLarge)
        listOfNotNull(origin, target).forEach link@{ other ->
            if (!visibleJournalOrigin(role, readChat, other)) {
                Text("这条关联没有可打开的原件。", style = MaterialTheme.typography.bodySmall)
                return@link
            }
            val sourceKind = other.getString("kind")
            val sourceId = other.getString("id")
            val sourceKey = "$sourceKind:$sourceId"
            val label = if (other === origin) "来源" else "后续"
            val type = privateReferenceNames[sourceKind] ?: "记录"
            val pointer = PrivateRecordReference.read(role, other)
            Column(Modifier.fillMaxWidth()) {
                Text("$label · $type", style = MaterialTheme.typography.bodySmall)
                val chat = readChat
                val key = JournalKey.fromOrigin(role, other, chat)
                if (key != null && chat != null) {
                    TextButton(onClick = { memory = chat to key }) { Text("查看${label}记忆原文") }
                } else if (pointer != null && chat != null) {
                    TextButton(onClick = { selection = chat to pointer }) { Text("查看${label}这版原件") }
                } else {
                    Text("这里没有可打开的原件。", style = MaterialTheme.typography.bodySmall)
                }
                PrivateFold("技术详情") { Text("$sourceKey · 版本 ${other.optLong("version")}") }
                if (filter != sourceKey) {
                    TextButton(onClick = { filter = sourceKey; offset = 0 }) { Text("筛选这条${label}的回想") }
                }
            }
        }
        if (target == null) Text("这条记录没有附上后续变化。", style = MaterialTheme.typography.bodySmall)
    }
    memory?.let { (chat, point) -> JournalOriginal(role, chat, point) { memory = null } }
    selection?.let { (chat, pointer) ->
        PrivateReferencedRecord(role, chat, pointer) { selection = null }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(enabled = offset > 0, onClick = { offset -= 8 }) { Text("上一页") }
        TextButton(onClick = { offset = 0; revision++ }) { Text("刷新") }
        TextButton(enabled = rows.size > 8, onClick = { offset += 8 }) { Text("下一页") }
    }
}
