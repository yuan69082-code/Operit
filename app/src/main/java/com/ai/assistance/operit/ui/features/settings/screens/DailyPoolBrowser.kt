package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.memory.MemorySpaceClaims
import com.ai.assistance.operit.data.db.AppDatabase
import org.json.JSONArray
import org.json.JSONObject

@Composable
internal fun PoolNote(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun PoolFold(label: String, content: @Composable () -> Unit) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = !open }) { Text(if (open) "收起$label" else label) }
    if (open) content()
}

@Composable
internal fun PoolTechnical(text: String) = PoolFold("技术详情") { PoolNote(text) }

@Composable
internal fun <T : Any> PoolLoad(id: Any, read: () -> T, content: @Composable (T) -> Unit) =
    JournalLoad(id, "暂时无法读取这部分记录。", { read() }, content)

@Composable
internal fun PoolAccess(actor: String, content: @Composable (DailyPoolReader) -> Unit) {
    if (actor.isBlank()) return
    val context = LocalContext.current
    JournalLoad(actor, "暂时无法读取这部分记录。", {
        MemorySpaceClaims.refresh(context)
        DailyPoolReader(AppDatabase.getDatabase(context).openHelper.readableDatabase, actor)
    }, content)
}

@Composable
internal fun PoolArrows(page: Int, more: Boolean, change: (Int) -> Unit) {
    if (page == 0 && !more) return
    Row(Modifier.horizontalScroll(rememberScrollState())) {
        TextButton(enabled = page > 0, onClick = { change(page - 1) }) { Text("上一页") }
        Text("第 ${page + 1} 页", Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
        TextButton(enabled = more, onClick = { change(page + 1) }) { Text("下一页") }
    }
}

@Composable
internal fun PoolPages(
    read: (Int) -> PoolRows,
    empty: String,
    card: (JSONObject) -> DailyPoolCard,
    detail: @Composable (JSONObject) -> Unit
) {
    var page by remember { mutableIntStateOf(0) }
    // Crossing a page from the open reader continues at its nearest edge.
    var edge by remember { mutableIntStateOf(0) }
    val current = page
    PoolLoad(current, {
        val rows = read(current * POOL_PAGE)
        rows to rows.items.map(card)
    }) { (rows, entries) ->
        var selected by remember {
            mutableStateOf(when {
                edge > 0 -> entries.firstOrNull()?.id
                edge < 0 -> entries.lastOrNull()?.id
                else -> null
            })
        }
        if (entries.isEmpty()) PoolNote(empty)
        DailyPoolJournalContent(
            entries, selected, { selected = it },
            previousPage = if (current > 0) ({ edge = -1; page = current - 1 }) else null,
            nextPage = if (rows.more) ({ edge = 1; page = current + 1 }) else null
        ) { item -> detail(rows.items[entries.indexOf(item)]) }
        if (selected == null) PoolArrows(current, rows.more) { edge = 0; page = it }
    }
}

@Composable
private fun PoolChoices(labels: Map<String, String>, selected: String, change: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        labels.forEach { (id, text) ->
            FilterChip(selected = id == selected, onClick = { change(id) }, label = { Text(text) })
        }
    }
}

@Composable
internal fun DailyPoolBrowser(actor: String) = PoolAccess(actor) { reader ->
    var tab by remember { mutableStateOf("draft") }
    var refresh by remember { mutableIntStateOf(0) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        PoolChoices(linkedMapOf("draft" to "草稿", "thread" to "未结事项", "failure" to "整理异常"), tab) { tab = it }
        key(tab) {
            var day by remember { mutableStateOf<String?>(null) }
            var state by remember { mutableStateOf("") }
            val states = when (tab) {
                "draft" -> draftStates
                "thread" -> threadStates
                else -> mapOf("batch" to "收集批次", "review" to "每日整理")
            }
            PoolNote(when (tab) {
                "draft" -> "按原文日期从近到远。刷新可查看新加入的草稿。展开可核对 AI 整理的内容、来源与处理结果。"
                "thread" -> "按下次核对日排列。到期只表示可以再看，不代表事情已解决。"
                else -> "查看未完成的收集或整理。查阅不会触发重试。"
            })
            Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                JournalDayPicker(day) { day = it }
                TextButton(onClick = { day = reader.today() }) { Text("今天") }
                TextButton(onClick = { refresh++ }) { Text("刷新") }
            }
            PoolNote("${day ?: "所有日期"} · ${reader.zone.id}")
            PoolChoices(mapOf("" to "全部") + states, state) { state = it }
            val date = day
            val filter = state
            val section = tab
            key(date, filter, refresh) {
                when (section) {
                    "draft" -> {
                        val drafts = remember(reader) { reader.DraftPages(date, filter) }
                        PoolPages(drafts::read, "本页没有符合条件的草稿。",
                            { poolDraft(it, reader.zone) }) { PoolDraft(actor, reader, it) }
                    }
                    "thread" -> PoolPages({ reader.threads(date, filter, it) }, "当前条件下没有未结事项。",
                        ::poolThread) { PoolThread(actor, reader, it) }
                    else -> PoolPages({ reader.failures(date, filter, it) }, "当前条件下没有收集或整理异常。",
                        { poolFailure(it, reader.zone) }) { row ->
                            PoolProblem(row.getString("error"))
                            val sources = JSONArray(row.getString("sources"))
                            for (i in 0 until sources.length()) PoolSource(reader, sources.getString(i))
                            PoolTechnical("批次或整理日  ${row.getString("id")}")
                        }
                }
            }
        }
    }
}

@Composable
internal fun PoolProblem(message: String) {
    if (message.isNotBlank()) PoolFold("查看错误原文") { PoolNote(message) }
}
