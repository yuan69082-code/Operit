package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.memory.memoryRows
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Composable
internal fun JournalOriginal(actor: String, chat: String?, target: JournalKey, close: () -> Unit) {
    JournalReader(actor, chat, target, close, null, null)
}

@Composable
internal fun <T : Any> JournalLoad(id: Any, failure: String, load: suspend () -> T, show: @Composable (T) -> Unit) {
    key(id) {
        var page by remember { mutableStateOf<T?>(null) }
        var message by remember { mutableStateOf<String?>(null) }
        var retry by remember { mutableIntStateOf(0) }
        LaunchedEffect(retry) {
            message = null
            try { page = withContext(Dispatchers.IO) { load() } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) { message = e.message.orEmpty().take(500) }
        }
        when {
            message != null -> {
                Text(failure, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { retry++ }) { Text("重试") }
                PrivateFold("技术详情") { Text(message.orEmpty()) }
            }
            page == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            else -> show(requireNotNull(page))
        }
    }
}

@Composable
internal fun JournalReader(actor: String, chat: String?, target: JournalKey, close: () -> Unit,
                           previous: (() -> Unit)?, next: (() -> Unit)?) {
    val context = LocalContext.current
    key(actor, chat, target) {
        val archive = remember(context) { JournalArchive(context, actor, chat) }
        var path by remember { mutableStateOf(listOf(target)) }
        val point = path.last()
        fun open(key: JournalKey) {
            // Cyclic story links return to the earlier page without nesting dialogs.
            path = if (key in path) path.take(path.indexOf(key) + 1) else path + key
        }
        fun back() {
            if (path.size == 1) close() else path = path.dropLast(1)
        }
        AutonomySheet(if (point == target) "记忆原文" else "关联原件", ::back, point) {
            if (path.size == 1 && (previous != null || next != null)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(enabled = previous != null, onClick = { previous?.invoke() }) { Text("‹ 上一篇") }
                    TextButton(onClick = close) { Text("收起") }
                    TextButton(enabled = next != null, onClick = { next?.invoke() }) { Text("下一篇 ›") }
                }
            }
            key(point) {
                var quotes by remember { mutableIntStateOf(0) }
                var relations by remember { mutableIntStateOf(0) }
                JournalLoad(quotes to relations, "目前无法核对这篇记忆。换过会话或刚同步过时，请返回刷新。",
                    { archive.article(point, quotes, relations) }) { article ->
                    val item = article.memory
                    if (article.head != point) {
                        Text(if (item == null) "还没读到所指的原件。"
                             else "当时这样记下，之后有过修订。", color = MaterialTheme.colorScheme.primary)
                        TextButton(onClick = { open(article.head) }) { Text("另看当前记录") }
                    }
                    if (item != null) {
                        JournalBody(point, article, item)
                        val evidence = article.sources
                        Text("从哪里记下", style = MaterialTheme.typography.titleMedium)
                        if (evidence.isEmpty()) Text("这份记录没有可核对的引文。")
                        evidence.forEach { proof -> JournalSource(archive, proof, article.zone) }
                        JournalPager(quotes, article.moreSources, 12, "来源") { quotes = it }
                        if (article.links.isNotEmpty() || relations > 0) {
                            Text("相关记忆", style = MaterialTheme.typography.titleMedium)
                            for (link in article.links) {
                                Text(link.description)
                                if (link.key != null) TextButton(onClick = { open(link.key) }) { Text("看《${link.title}》") }
                                else Text("关联原件尚未发布或同步。")
                            }
                            JournalPager(relations, article.moreLinks, 12, "关联") { relations = it }
                        }
                        PrivateFold("回想与后续") { JournalEffects(archive, point, item) }
                    }
                    PrivateFold("查看修订历史") { JournalHistory(archive, point, ::open) }
                    TextButton(onClick = close) { Text("收起并返回列表") }
                }
            }
        }
    }
}

@Composable
private fun JournalBody(point: JournalKey, article: JournalArticle, item: JSONObject) {
    val clipboard = LocalClipboardManager.current
    val title = item.getString("title")
    val kind = item.optString("kind")
    val tags = item.optJSONArray("tags")
    val meta = listOfNotNull(
        item.optLong("source_at").takeIf { it > 0 }?.let { journalDay(it, article.zone) },
        journalKinds[kind], journalStates[item.optString("state")]?.takeIf {
            kind in setOf("commitment","account") || item.optString("state") == "uncertain" },
        if (item.optBoolean("protected")) "受保护" else null,
        if (item.optString("retention") == "cold") "已沉底" else null
    )
    if (meta.isNotEmpty()) Text(meta.joinToString(" · "), style = MaterialTheme.typography.labelLarge)
    Text(journalTitle(title), style = MaterialTheme.typography.headlineSmall)
    if (article.sources.any { it.source?.optString("author") == "legacy_record" } || journalTitle(title) != title.trim())
        Text("历史迁入的记录，内容沿用当时的陈述。", style = MaterialTheme.typography.bodySmall)
    SelectionContainer { Text(journalText(item.getString("text")), style = MaterialTheme.typography.bodyLarge) }
    if (tags != null && tags.length() > 0) Text(List(tags.length()) { tags.optString(it) }.joinToString(" · "))
    article.reason?.takeIf { it.isNotBlank() && !it.contains("import_original") }?.let { Text("修订说明 · $it") }
    TextButton(onClick = {
        clipboard.setText(AnnotatedString("请核对这条记忆，编号 ${point.uuid}，版本 ${point.version}，标题《$title》。" +
            "请先用 companion_memory get 核对当前原文和来源，有修订时另查 history，再与我讨论纠正。请不要把核对当成新经历。"))
    }) { Text("复制给 AI 核对") }
    PrivateFold("记忆技术详情") {
        Text("编号 ${point.uuid} · 版本 ${point.version}")
        Text(title)
        article.reason?.takeIf { it.contains("import_original") }?.let { Text(it) }
        if (item.has("layer")) Text("层级 ${item.optInt("layer")} · 重要程度 ${item.opt("importance")}")
        if (item.optLong("recorded_at") > 0) Text("登记于 ${privateTime(item.getLong("recorded_at"))}")
        if (journalText(item.getString("text")) != item.getString("text")) Text(item.getString("text").substringBefore('\n'))
    }
}

@Composable
internal fun JournalPager(offset: Int, next: Boolean, step: Int, label: String, move: (Int) -> Unit) {
    if (offset > 0 || next) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(enabled = offset > 0, onClick = { move((offset - step).coerceAtLeast(0)) }) { Text("上一页$label") }
        TextButton(enabled = next, onClick = { move(offset + step) }) { Text("下一页$label") }
    }
}

@Composable
private fun JournalHistory(archive: JournalArchive, point: JournalKey, open: (JournalKey) -> Unit) {
    var offset by remember { mutableIntStateOf(0) }
    if (offset > 0) TextButton(onClick = { offset = (offset - 3).coerceAtLeast(0) }) { Text("上一页修订") }
    JournalLoad(offset, "暂时读不到修订记录。", { archive.history(point, offset) }) { history ->
        val items = history.getJSONArray("items").memoryRows()
        if (items.isEmpty()) Text("这一页没有可查看的旧版。")
        items.forEach { entry ->
            val key = point.copy(version = entry.getInt("version"))
            val memory = journalHistoryMemory(archive.actor, key, entry)
            if (memory == null) { Text("这一版缺少可核对的正文。"); return@forEach }
            Text(journalTitle(memory.getString("title")), style = MaterialTheme.typography.titleSmall)
            Text(journalText(memory.optString("text")), maxLines = 2)
            if (point == key) Text("正在阅读")
            else TextButton(onClick = { open(key) }) { Text("阅读当时的记录与来源") }
        }
        if (!history.isNull("next_offset")) TextButton(onClick = { offset = history.getInt("next_offset") }) { Text("下一页修订") }
    }
}
