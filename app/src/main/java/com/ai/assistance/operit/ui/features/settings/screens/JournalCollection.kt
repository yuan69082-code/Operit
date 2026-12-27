package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.memory.DailyMemorySettings
import com.ai.assistance.operit.core.memory.MemoryJournal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.ZoneId

@Composable
internal fun JournalCollection(actor: String, service: DailyMemorySettings, section: String, zone: ZoneId, revision: Int = 0,
                               onTurnPage: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var order by rememberSaveable { mutableStateOf("latest") }
    var day by rememberSaveable { mutableStateOf<String?>(null) }
    var filter by rememberSaveable { mutableStateOf("all") }
    var refresh by remember { mutableIntStateOf(0) }
    val window = remember(actor, section, zone, refresh, revision, query, order, filter, day) { MemoryJournal.Window() }
    var offset by remember(window) { mutableIntStateOf(0) }
    var pendingIndex by remember(window) { mutableStateOf<Int?>(null) }
    val ledger = section == "ledger"
    fun reset() {
        pendingIndex = null
        refresh++
        offset = 0
    }
    JournalFilters(ledger, query, day, filter, order,
        { query = it; reset() },
        { day = it; if (it != null && filter == "undated") filter = "all"; reset() },
        { filter = it; if (it == "undated") day = null; reset() },
        { order = it; reset() })
    if (day != null) Text("按发生日期筛选 · $zone", style = MaterialTheme.typography.bodySmall)
    if (filter == "cold") Text("已沉底的记忆仍可查阅。沉底会降低日常浮现的机会，原文仍保留。", style = MaterialTheme.typography.bodySmall)
    key(window, offset) {
        var entries by remember { mutableStateOf<List<JournalEntry>?>(null) }
        var next by remember { mutableStateOf<Int?>(null) }
        var selected by remember { mutableStateOf<Int?>(null) }
        var error by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(Unit) {
            try {
                val result = withContext(Dispatchers.IO) {
                    val data = service.preview(actor, query, order, filter, offset, section, day, zone, window)
                    val items = data.getJSONArray("items")
                    List(items.length()) { journalEntry(items.getJSONObject(it), zone) } to
                        data.optInt("next_offset", -1).takeIf { it > offset }
                }
                entries = result.first
                next = result.second
                selected = pendingIndex?.takeIf { result.first.isNotEmpty() }?.coerceAtMost(result.first.lastIndex)
                pendingIndex = null
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) { error = e.message.orEmpty() }
        }
        if (error != null) {
            Text("本页还没读到，已保留筛选条件。", color = MaterialTheme.colorScheme.error)
            TextButton(onClick = { reset() }) { Text("重新读取") }
            PrivateFold("技术详情") { Text(error.orEmpty()) }
        } else if (entries == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        entries?.let { page ->
            if (page.isEmpty()) {
                Text(if (query.isNotEmpty() || filter != "all" || day != null || offset > 0) "当前范围里没有记录。"
                     else if (ledger) "暂时没有正式记下的约定或账目。" else "这里还没有正式记忆。可以到今日池查看待整理内容。")
                if (query.isNotEmpty() || filter != "all" || day != null || offset > 0)
                    TextButton(onClick = { query = ""; filter = "all"; day = null; reset() }) { Text("查看全部") }
            }
            fun seek(start: Int, read: Int?) {
                pendingIndex = read
                offset = start
                onTurnPage()
            }
            if (offset > 0 || next != null) {
                Row(Modifier.fillMaxWidth()) {
                    Text("翻过的篇目保留原顺序，刷新后重新排列。", Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { reset(); onTurnPage() }) { Text("刷新排序") }
                }
            }
            JournalShelf(page) { selected = it }
            if (offset > 0 || next != null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(enabled = offset > 0, onClick = { seek((offset - 12).coerceAtLeast(0), null) }) { Text("上一页") }
                TextButton(enabled = next != null, onClick = { next?.let { seek(it, null) } }) { Text("下一页") }
            }
            selected?.let { i ->
                JournalReader(actor, null, page[i].key, close = { selected = null },
                    previous = if (offset == 0 && i == 0) null else ({
                        if (i > 0) selected = i - 1 else seek((offset - 12).coerceAtLeast(0), Int.MAX_VALUE)
                    }),
                    next = if (next == null && i == page.lastIndex) null else ({
                        if (i < page.lastIndex) selected = i + 1 else next?.let { seek(it, 0) }
                    }))
            }
        }
    }
}
