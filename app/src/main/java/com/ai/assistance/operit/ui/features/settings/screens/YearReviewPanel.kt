package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
    State.CONFLICT -> "原文有变化，未覆盖。请重新预览。"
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

@Composable
internal fun YearReviewPanel(review: YearReview) {
    // Keep all excerpts, inputs, dialogs and work scoped to this binding, never saved state.
    key(review) {
        val scope = rememberCoroutineScope()
        var items by remember { mutableStateOf(emptyList<YearReview.Item>()) }
        var history by remember { mutableStateOf(emptyList<Entry>()) }
        var inputs by remember { mutableStateOf(emptyMap<Pair<String, Int>, String>()) }
        var page by remember { mutableIntStateOf(0) }
        var records by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf("") }
        var dialog by remember { mutableStateOf<Pair<String, Entry?>?>(null) }
        var task by remember { mutableStateOf<Job?>(null) }
        val busy = task != null
        val rows = remember(items) { items.flatMap { item -> item.plan.mentions.map { item to it } } }
        val suggestions = remember(rows) {
            rows.mapNotNull { (item, mention) ->
                mention.year?.let { (item.key to mention.range.first) to it.toString() }
            }.toMap()
        }
        val automatic = suggestions.keys.count { it in inputs }
        val confirmed = remember(rows, inputs) {
            val result = mutableMapOf<String, MutableMap<Int, Int>>()
            for ((item, mention) in rows) {
                val offset = mention.range.first
                val input = inputs[item.key to offset] ?: continue
                val year = mention.chosen(input) ?: continue
                result.getOrPut(item.key) { mutableMapOf() }[offset] = year
            }
            result
        }
        val selected = confirmed.values.sumOf { it.size }
        val total = selected
        val invalid = inputs.size - selected

        fun start(action: String, entry: Entry? = null) {
            if (task != null) return
            val batch = items
            val choices = confirmed
            val job = scope.launch(start = CoroutineStart.LAZY) {
                message = ""
                if (action != "刷新") {
                    items = emptyList()
                    inputs = emptyMap()
                }
                history = emptyList()
                page = 0
                try {
                    when (action) {
                        "预览" -> {
                            records = false
                            items = withContext(Dispatchers.IO) { review.scan() }
                            message = if (items.isEmpty()) "已核对的内容中没有待补日期。" else "请逐处核对，原文尚未修改。"
                            if (review.unavailable.isNotEmpty()) {
                                message += "本次未能读取" + review.unavailable.joinToString("、") + "，已跳过，请稍后重试。"
                            }
                        }
                        "刷新" -> Unit
                        else -> {
                            records = true
                            val result = withContext(Dispatchers.IO) {
                                when (action) {
                                    "补年份" -> review.apply(batch, choices)
                                    "继续" -> listOf(review.resume(requireNotNull(entry).revision.operationId))
                                    "撤销修订" -> listOf(review.restore(requireNotNull(entry).revision.operationId))
                                    "取消修订" -> listOf(review.cancel(requireNotNull(entry).revision.operationId))
                                    else -> error("未知操作")
                                }
                            }
                            message = result.groupingBy { it.state }.eachCount().entries.joinToString("  ") {
                                "${it.key.caption()} ${it.value} 条"
                            }
                        }
                    }
                    history = withContext(Dispatchers.IO) { review.history() }
                } catch (cancelled: CancellationException) {
                    message = "已停止。已提交的修订请在记录中刷新核对。"
                    throw cancelled
                } catch (_: Exception) {
                    items = emptyList()
                    inputs = emptyMap()
                    message = "未能核实全部结果。请核对当前助手，刷新修订记录后再继续。"
                } finally {
                    task = null
                }
            }
            task = job
            job.start()
        }
        LaunchedEffect(review) { start("刷新") }

        Text("只修改勾选或填写了年份的日期。可以一次勾选所有有依据的建议，再逐处取消。未选和留空处保留原文。")
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(enabled = !busy, onClick = { start("预览") }) {
                Text(if (items.isEmpty()) "扫描并预览" else "重新扫描")
            }
            TextButton(enabled = !busy, onClick = { records = !records; page = 0 }) {
                Text(if (records) "返回预览" else "修订记录（${history.size}）")
            }
        }
        if (busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            TextButton(onClick = { task?.cancel() }) { Text("停止后续处理") }
        }
        if (message.isNotBlank()) Text(message, color = MaterialTheme.colorScheme.primary)
        if (records) {
            TextButton(enabled = !busy, onClick = { start("刷新") }) { Text("刷新修订记录") }
            YearPages(history.size, page) { page = it }
            history.reviewPage(page).forEach { entry ->
                val r = entry.revision
                val before = r.before.text
                val i = remember(entry) { before.commonPrefixWith(r.after).length }
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("${r.field} · ${entry.state.caption()}", style = MaterialTheme.typography.titleSmall)
                        // A previously reviewed letter may now be discarded, or the
                        // corresponding diary or chapter may no longer be visible.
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
                            if (next != null) TextButton(enabled = !busy, onClick = { dialog = next to entry }) { Text(next) }
                            if (entry.state == State.PREPARED)
                                TextButton(enabled = !busy, onClick = { dialog = "取消修订" to entry }) { Text("取消修订") }
                        }
                    }
                }
            }
        } else if (rows.isNotEmpty()) {
            if (suggestions.isNotEmpty()) {
                val all = automatic == suggestions.size
                TextButton(enabled = !busy, onClick = {
                    inputs = if (all) inputs - suggestions.keys else inputs + suggestions
                }) { Text(if (all) "取消全部建议" else "勾选全部有依据的建议（${suggestions.size} 处）") }
            }
            Text("已勾选建议 $automatic 处，手填 ${selected - automatic} 处，保留 ${rows.size - total} 处")
            if (invalid > 0) Text("有 $invalid 处年份无效，请修正或清空。", color = MaterialTheme.colorScheme.error)
            Button(enabled = !busy && total > 0 && invalid == 0, onClick = { dialog = "补年份" to null }) {
                Text("一键补年份（$total 处）")
            }
            YearPages(rows.size, page) { page = it }
            rows.reviewPage(page).forEachIndexed { index, (item, mention) ->
                val start = mention.range.first
                val end = mention.range.last + 1
                val id = item.key to start
                val input = inputs[id].orEmpty()
                val year = confirmed[item.key]?.get(start)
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
                                    Checkbox(checked = id in inputs, enabled = !busy, onCheckedChange = { checked ->
                                        inputs = if (checked) inputs + (id to suggestions.getValue(id)) else inputs - id
                                    })
                                    Text("使用建议 · " + mention.replacement(mention.year))
                                }
                            } else {
                                OutlinedTextField(value = input, onValueChange = { value ->
                                    if (value.length <= 4 && value.all { it in '0'..'9' })
                                        inputs = if (value.isEmpty()) inputs - id else inputs + (id to value)
                                }, label = { Text("为“${mention.literal}”填四位年份") }, singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    isError = input.isNotEmpty() && year == null, enabled = !busy)
                                TextButton(enabled = !busy && input.isNotEmpty(), onClick = { inputs = inputs - id }) { Text("保留原文") }
                            }
                        }
                    }
                }
            }
        }
        dialog?.let { (action, entry) ->
            AlertDialog(onDismissRequest = { dialog = null }, title = { Text("确认$action？") },
                text = { Text(when (action) {
                    "补年份" -> "仅修改所有页面中已勾选的 $automatic 处建议和手填的 ${selected - automatic} 处日期。保留 ${rows.size - total} 处。修订前的原文会保存在本机。"
                    "撤销修订" -> "仅恢复本条修订前的原文。后续编辑不会被覆盖。"
                    "取消修订" -> "取消这条尚未写入的修订。"
                    else -> "核对这条修订的状态并继续未完成的操作。"
                }) },
                confirmButton = { TextButton(onClick = { dialog = null; start(action, entry) }) { Text("确认") } },
                dismissButton = { TextButton(onClick = { dialog = null }) { Text("返回") } })
        }
    }
}
