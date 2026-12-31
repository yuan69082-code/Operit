package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.ai.assistance.operit.core.chronology.askYearModel
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.chronology.CalendarYears.Mention
import com.ai.assistance.operit.core.chronology.YearReview
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Entry
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.State
import kotlinx.coroutines.*

private const val REVIEW_PAGE = 5

private fun <T> List<T>.reviewPage(page: Int) = subList(minOf(page * REVIEW_PAGE, size), minOf((page + 1) * REVIEW_PAGE, size))

private fun State.caption() = when (this) {
    State.PREPARED -> "已准备，尚未写入"
    State.APPLYING -> "写入结果待核对"
    State.APPLIED -> "已补年份"
    State.CANCELLED -> "已取消"
    State.CONFLICT -> "原文已变化或不符合写入条件，已跳过。"
    State.RESTORING -> "撤销结果待核对"
    State.RESTORED -> "已撤销修订"
    State.RESTORE_CONFLICT -> "修订后有新编辑，未覆盖。请核对现稿。"
}

private fun Mention.chosen(input: String): Int? {
    val candidate = input.toIntOrNull() ?: return null
    return try { replacement(candidate); candidate } catch (_: IllegalArgumentException) { null }
}

private fun excerpt(text: String, start: Int, end: Int, replacement: String? = null): String {
    var a = (start - 26).coerceAtLeast(0)
    var b = (end + 26).coerceAtMost(text.length)
    if (a > 0 && text.getOrNull(a)?.isLowSurrogate() == true) a--
    if (b < text.length && text[b].isLowSurrogate()) b++
    return (if (a > 0) "…" else "") + text.substring(a, start) + (replacement ?: text.substring(start, end)) +
        text.substring(end, b) + (if (b < text.length) "…" else "")
}

@Composable
private fun YearPages(count: Int, page: Int, go: (Int) -> Unit) {
    if (count <= REVIEW_PAGE) return
    val last = (count - 1) / REVIEW_PAGE
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically) {
        TextButton(enabled = page > 0, onClick = { go(page - 1) }) { Text("上一页") }
        Text("第 ${page + 1} / ${last + 1} 页")
        TextButton(enabled = page < last, onClick = { go(page + 1) }) { Text("下一页") }
    }
}

private typealias ReviewRow = Pair<YearReview.Item, Mention>

// Construct these lists on the IO dispatcher once, not on each checkbox or keystroke.
private class ReviewList(val items: List<YearReview.Item> = emptyList()) {
    val rows = items.flatMap { item -> item.plan.mentions.map { item to it } }
    val pending = rows.filter { it.second.year == null }
    val suggested = rows.size - pending.size
}

private val unfinished = setOf(State.PREPARED, State.APPLYING, State.RESTORING)

@Composable
internal fun YearReviewPanel(review: YearReview, role: String) {
    key(review) {
        val scope = rememberCoroutineScope()
        val context = LocalContext.current.applicationContext
        var data by remember { mutableStateOf(ReviewList()) }
        var history by remember { mutableStateOf(emptyList<YearReview.Log>()) }
        var entries by remember { mutableStateOf(emptyList<Entry>()) }
        var inputs by remember { mutableStateOf(emptyMap<ReviewRow, String>()) }
        var defaultChecked by remember { mutableStateOf(true) }
        var exceptions by remember { mutableStateOf(emptySet<Pair<String, Int>>()) }
        var pendingOnly by remember { mutableStateOf(false) }
        var page by remember { mutableIntStateOf(0) }
        var records by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf("") }
        var dialog by remember { mutableStateOf<Pair<String, Entry?>?>(null) }
        var task by remember { mutableStateOf<Job?>(null) }
        val busy = task != null
        val rows = if (pendingOnly) data.pending else data.rows
        val automatic = if (defaultChecked) data.suggested - exceptions.size else exceptions.size
        val invalid = inputs.count { (row, value) -> row.second.chosen(value) == null }
        val total = automatic + inputs.size - invalid
        val kept = data.rows.size - total
        val progress: (String) -> Unit = { message = it }
        val batches = remember(history) { history.groupBy { it.batch } }
        fun batchOf(entry: Entry) = batches.getValue(entry.revision.operationId.substringBefore(':'))
        fun reset() {
            data = ReviewList()
            inputs = emptyMap()
            defaultChecked = true
            exceptions = emptySet()
            pendingOnly = false
        }

        fun start(action: String, entry: Entry? = null, targetPage: Int = 0) {
            if (task != null) return
            val job = scope.launch(start = CoroutineStart.LAZY) {
                message = ""
                page = targetPage
                try {
                    when (action) {
                        "预览" -> {
                            records = false
                            reset()
                            data = withContext(Dispatchers.IO) { ReviewList(review.scan(progress)) }
                            message = when {
                                data.rows.isEmpty() -> "已核对的内容里没有待补的日期。"
                                data.suggested == 0 -> "没有足够依据自动补年。可以保留全部原文。"
                                else -> "已自动选中有依据的日期，可直接整批确认。原文尚未修改。"
                            }
                        }
                        "辅助核对" -> {
                            val oldCount = data.suggested
                            data = withContext(Dispatchers.IO) {
                                ReviewList(review.assist({ askYearModel(context, role, it) }) { n, count ->
                                    progress("记忆辅助模型核对中 $n / $count 批")
                                })
                            }
                            message = "辅助核对新增建议 " + (data.suggested - oldCount) + " 处。原文尚未修改。"
                        }
                        "刷新", "翻页" -> records = true
                        else -> {
                            records = true
                            entries = emptyList()
                            fun count(entry: Entry) = entry.state to (entry.revision.evidence.count { it == '\n' } + 1)
                            val result = withContext(Dispatchers.IO) {
                                when (action) {
                                    "补年份" -> {
                                        val choices = mutableMapOf<String, MutableMap<Int, Int>>()
                                        for (row in data.rows) {
                                            val (item, mention) = row
                                            val pos = mention.range.first
                                            val year = if (mention.year != null) {
                                                if (defaultChecked == ((item.key to pos) in exceptions)) continue
                                                mention.year
                                            } else mention.chosen(inputs[row] ?: continue) ?: continue
                                            choices.getOrPut(item.key) { mutableMapOf() }[pos] = year
                                        }
                                        check(choices.values.sumOf { it.size } == total)
                                        val ids = review.prepare(data.items, choices, progress)
                                        review.perform(ids, false, progress, ::count)
                                    }
                                    "继续本批", "撤销本批" -> {
                                        val undo = action == "撤销本批"
                                        val ids = batchOf(requireNotNull(entry)).filter {
                                            if (undo) it.state == State.APPLIED || it.state == State.RESTORING
                                            else it.state in unfinished
                                        }.map { it.id }
                                        review.perform(ids, undo, progress, ::count)
                                    }
                                    "继续" -> listOf(count(review.resume(requireNotNull(entry).revision.operationId)))
                                    "撤销修订" -> listOf(count(review.restore(requireNotNull(entry).revision.operationId)))
                                    "取消修订" -> listOf(count(review.cancel(requireNotNull(entry).revision.operationId)))
                                    else -> error("未知操作")
                                }
                            }
                            val counts = result.groupBy { it.first }.entries.joinToString("  ") { (state, group) ->
                                state.caption() + " " + group.sumOf { it.second } + " 处"
                            }
                            message = counts + if (action == "补年份") "。另保留 $kept 处。可重新扫描查看剩余项。" else ""
                        }
                    }
                    if (records) {
                        entries = emptyList()
                        if (action != "翻页") history = withContext(Dispatchers.IO) { review.logs() }
                        entries = withContext(Dispatchers.IO) { review.page(history.reviewPage(page)) }
                    }
                } catch (cancelled: CancellationException) {
                    message = "已停止。写入进度可在修订记录中刷新查看。"
                    throw cancelled
                } catch (_: Exception) {
                    message = if (action == "辅助核对") "辅助核对未完成，保留本地预览，未写入。"
                        else "未能核实全部结果。请核对当前助手，刷新修订记录后继续未完成的一批。"
                } finally {
                    if (records && action !in setOf("刷新", "翻页")) {
                        reset()
                        review.clear()
                    }
                    task = null
                }
            }
            task = job
            job.start()
        }

        Text("按原记录时间、前后文和同一事件判断年份，拿不准的保留原文。扫描在本机完成。")
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(enabled = !busy, onClick = { start("预览") }) {
                Text(if (data.rows.isEmpty()) "扫描并预览" else "重新扫描")
            }
            TextButton(enabled = !busy, onClick = {
                if (records) { records = false; page = 0; message = "" } else start("刷新")
            }) { Text(if (records) "返回预览" else "修订记录") }
        }
        if (busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            TextButton(onClick = { task?.cancel() }) { Text("停止后续处理") }
        }
        if (message.isNotBlank()) Text(message, color = MaterialTheme.colorScheme.primary)
        if (!busy && review.unavailable.isNotEmpty()) Text("未能读取，已跳过：" + review.unavailable.joinToString("、"))
        if (records) {
            TextButton(enabled = !busy, onClick = { start("刷新") }) { Text("刷新修订记录") }
            if (!busy && history.isEmpty()) Text("还没有修订记录。")
            YearPages(history.size, page) { if (!busy) start("翻页", targetPage = it) }
            if (!busy) entries.forEachIndexed { index, entry ->
                val r = entry.revision
                if (index == 0 || entries[index - 1].revision.operationId.substringBefore(':') != r.operationId.substringBefore(':')) {
                    val batch = batchOf(entry)
                    val applied = batch.filter { it.state == State.APPLIED }.sumOf { it.count }
                    val remaining = batch.count { it.state in unfinished }
                    val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.ROOT)
                        .format(java.util.Date(batch.first().time))
                    Text("$stamp · 本批已补 $applied 处", style = MaterialTheme.typography.titleMedium)
                    if (remaining > 0) TextButton(onClick = { dialog = "继续本批" to entry }) { Text("继续本批（$remaining 条未完成）") }
                    if (applied > 0) OutlinedButton(onClick = { dialog = "撤销本批" to entry }) { Text("一键撤销本批（$applied 处）") }
                }
                val before = r.before.text
                val i = remember(entry) { before.commonPrefixWith(r.after).length }
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("${r.field} · ${entry.state.caption()}", style = MaterialTheme.typography.titleSmall)
                        if (r.recordId.substringBefore(':') !in setOf("letters", "room", "study", "summary", "memory", "material")) {
                            Text("原文  " + excerpt(before, i, i))
                            Text("修订  " + excerpt(r.after, i, i))
                        } else Text("原文留在私有修订记录中。已删除的内容不会因撤销补年而恢复。")
                        Text(r.evidence.take(220), style = MaterialTheme.typography.bodySmall)
                        Row {
                            val next = when (entry.state) {
                                State.PREPARED, State.APPLYING, State.RESTORING -> "继续"
                                State.APPLIED -> "撤销修订"
                                else -> null
                            }
                            if (next != null) TextButton(onClick = { dialog = next to entry }) { Text(next) }
                            if (entry.state == State.PREPARED)
                                TextButton(onClick = { dialog = "取消修订" to entry }) { Text("取消修订") }
                        }
                    }
                }
            }
        } else if (data.rows.isNotEmpty() && !busy) {
            Text("自动选中 $automatic 处 · 手填 ${inputs.size - invalid} 处 · 保留 $kept 处")
            if (invalid > 0) Text("有 $invalid 处年份无效，请修正或清空。", color = MaterialTheme.colorScheme.error)
            Button(enabled = total > 0 && invalid == 0, onClick = { dialog = "补年份" to null }) {
                Text("一键补年份（$total 处）")
            }
            if (review.modelBatches > 0 && inputs.isEmpty()) {
                OutlinedButton(onClick = { dialog = "辅助核对" to null }) {
                    Text("用记忆模型核对疑难项（${review.modelBatches} 批）")
                }
            }
            Row {
                if (data.suggested > 0) TextButton(onClick = {
                    defaultChecked = automatic != data.suggested
                    exceptions = emptySet()
                }) { Text(if (automatic == data.suggested) "取消全部建议" else "选中全部建议") }
                if (data.pending.isNotEmpty()) TextButton(onClick = { pendingOnly = !pendingOnly; page = 0 }) {
                    Text(if (pendingOnly) "查看全部" else "只看未确定（${data.pending.size}）")
                }
            }
            YearPages(rows.size, page) { page = it }
            rows.reviewPage(page).forEachIndexed { index, row ->
                val (item, mention) = row
                val start = mention.range.first
                val end = mention.range.last + 1
                val id = item.key to start
                val input = inputs[row].orEmpty()
                val checked = defaultChecked != (id in exceptions)
                val year = if (mention.year != null) mention.year.takeIf { checked } else mention.chosen(input)
                key(id) {
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("${page * REVIEW_PAGE + index + 1} · ${item.label}", style = MaterialTheme.typography.titleSmall)
                            Text("原文  " + excerpt(item.before, start, end, "【${mention.literal}】"))
                            if (year != null) {
                                val value = mention.replacement(year)
                                Text("改为  " + excerpt(item.before, start, item.plan.replacementEnd(mention), "【$value】"), color = MaterialTheme.colorScheme.primary)
                            } else Text("保留原文")
                            Text(mention.reason, style = MaterialTheme.typography.bodySmall)
                            if (mention.year != null) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(checked = checked, onCheckedChange = {
                                        exceptions = if (it == defaultChecked) exceptions - id else exceptions + id
                                    })
                                    Text("使用建议 · " + mention.replacement(mention.year))
                                }
                            } else {
                                OutlinedTextField(value = input, onValueChange = { value ->
                                    if (value.length <= 4 && value.all { it in '0'..'9' })
                                        inputs = if (value.isEmpty()) inputs - row else inputs + (row to value)
                                }, label = { Text("可选，留空保留原文") }, singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    isError = input.isNotEmpty() && year == null)
                            }
                        }
                    }
                }
            }
        }
        dialog?.let { (action, entry) ->
            AlertDialog(onDismissRequest = { dialog = null }, title = { Text("确认$action？") },
                text = { Text(when (action) {
                    "补年份" -> "跨全部页面补 $total 处，保留 $kept 处。原文留在本机，可在修订记录中撤销本批。"
                    "辅助核对" -> "将有时间线索的疑难短句和记录日期发给已配置的记忆模型，预计 ${review.modelBatches} 批，可能产生费用。只更新预览。"
                    "撤销本批" -> "恢复这一批已补年份的记录，后续编辑不会被覆盖。未开始的条目不会写入。"
                    "继续本批" -> "按这批原来确认的选择，继续未完成的写入或撤销。"
                    "撤销修订" -> "仅恢复本条修订前的原文。后续编辑不会被覆盖。"
                    "取消修订" -> "取消这条尚未写入的修订。"
                    else -> "核对这条修订的状态并继续未完成的操作。"
                }) },
                confirmButton = { TextButton(onClick = { dialog = null; start(action, entry) }) { Text("确认") } },
                dismissButton = { TextButton(onClick = { dialog = null }) { Text("返回") } })
        }
    }
}
