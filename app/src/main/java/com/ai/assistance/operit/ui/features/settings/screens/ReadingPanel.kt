package com.ai.assistance.operit.ui.features.settings.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ai.assistance.operit.core.companion.AssistantRoom
import com.ai.assistance.operit.core.companion.ReadingRoom
import com.ai.assistance.operit.core.companion.RoomRecordPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject

private data class StudyShelfPage(
    val archive: Boolean,
    val diaries: List<JSONObject>,
    val queued: List<JSONObject>,
    val history: List<JSONObject>,
    val retained: List<JSONObject>,
    val sources: List<JSONObject>,
    val pages: Map<String, JSONObject>,
    val offsets: Map<String, Int>,
)

private enum class StudyRecordKind { Diary, Entry, Source }
private data class StudyRecordKey(val id: String, val kind: StudyRecordKind)

@Composable
internal fun ReadingPanel(
    role: String, chat: String, name: String, revision: Long, tab: String, changeSection: (String) -> Unit,
    query: String?, changeQuery: (String?) -> Unit, work: (suspend () -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val reading = remember(role) { ReadingRoom(context, role) }
    val room = remember(role) { AssistantRoom(context, role) }
    var selected by remember(role) { mutableStateOf<JSONObject?>(null) }
    var diary by remember(role) { mutableStateOf<JSONObject?>(null) }
    var editingDiary by remember(role) { mutableStateOf(false) }
    var removalNotice by remember(role) { mutableStateOf("") }
    fun diaryRemoved() {
        editingDiary = false
        diary = null
        removalNotice = "已删除这篇日记。"
    }
    val filter = query.orEmpty().trim()
    val searching = query != null
    val section = if (searching) "搜索" else tab
    var menu by remember { mutableStateOf(false) }
    var sourceId by remember(role) { mutableStateOf<String?>(null) }
    var title by remember(role) { mutableStateOf("") }; var address by remember(role) { mutableStateOf("") }
    var kind by remember(role) { mutableStateOf("rss") }; var hours by remember(role) { mutableStateOf("24") }
    var add by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var queueOffset by rememberSaveable(role, filter) { mutableIntStateOf(0) }
    var historyOffset by rememberSaveable(role, filter) { mutableIntStateOf(0) }
    var sourceOffset by rememberSaveable(role, filter) { mutableIntStateOf(0) }
    var retainedOffset by rememberSaveable(role, filter) { mutableIntStateOf(0) }
    var selectedSource by remember(role) { mutableStateOf<JSONObject?>(null) }
    var recordKey by remember(role, section, filter) { mutableStateOf<StudyRecordKey?>(null) }
    var recordRetry by remember(role) { mutableIntStateOf(0) }
    var recordError by remember(role, recordKey, recordRetry) { mutableStateOf<String?>(null) }
    val readBooks = section == "书架" || section == "搜索"
    val readSources = section == "关注来源" || section == "搜索"
    val readDiaries = readBooks || section == "日记"
    val needsRead = (readBooks || readSources || readDiaries) && (!searching || filter.isNotBlank())
    val offsets = mapOf("queue" to queueOffset, "history" to historyOffset, "retained" to retainedOffset, "sources" to sourceOffset)
    val request = listOf(role, section, revision, reload, offsets, filter)
    var shelf by remember(role, section, filter) { mutableStateOf<StudyShelfPage?>(null) }
    var loading by remember(request) { mutableStateOf(needsRead) }
    var loadError by remember(request) { mutableStateOf<String?>(null) }
    LaunchedEffect(request) {
        if (!needsRead) return@LaunchedEffect
        try {
            if (searching) delay(250)
            shelf = withContext(Dispatchers.IO) {
                val archive = reading.usesArchive
                val pages = buildMap {
                    if (readBooks) {
                        put("queue", reading.entryPage("queue", offsets.getValue("queue"), filter))
                        put("history", reading.entryPage("history", offsets.getValue("history"), filter))
                        if (archive) put("retained", reading.entryPage("retained", offsets.getValue("retained"), filter))
                    }
                    if (readSources) put("sources", reading.sourcePage(offsets.getValue("sources"), filter))
                }
                fun rows(key: String) = jsonRows(pages[key]?.optJSONArray("items"))
                val diaryFields = listOf("title", "url", "date", "preview", "summary", "body", "note", "user_note")
                val diaries = if (readDiaries) room.diaries().filter { diary ->
                    filter.isBlank() || diaryFields.any { diary.optString(it).contains(filter, true) }
                } else emptyList()
                StudyShelfPage(archive, diaries, rows("queue"), rows("history"), rows("retained"), rows("sources"), pages, offsets)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            loadError = failure.message?.takeIf(String::isNotBlank) ?: "暂时读不到这部分书房资料"
        } finally { loading = false }
    }
    LaunchedEffect(role, revision) {
        try {
            val currentEntry = selected
            val currentSource = selectedSource
            val currentDiary = diary
            val sourceEdit = sourceId
            val entry = currentEntry?.let { withContext(Dispatchers.IO) { reading.entryOrNull(it.getString("id")) } }
            if (currentEntry != null && currentEntry === selected) {
                selected = entry
                if (entry == null) removalNotice = "这条阅读资料已删除。"
            }
            if (currentSource != null) {
                val available = withContext(Dispatchers.IO) { reading.yearRecord("source", currentSource.getString("id")) }
                if (currentSource === selectedSource) {
                    selectedSource = available?.let(RoomRecordPolicy::publicRow)
                    if (available == null) removalNotice = "这处来源已删除。"
                }
            }
            if (sourceEdit != null && withContext(Dispatchers.IO) { reading.yearRecord("source", sourceEdit) } == null &&
                sourceId == sourceEdit) {
                sourceId = null
                title = ""
                address = ""
            }
            if (currentDiary != null) {
                val available = withContext(Dispatchers.IO) { room.diaries().any { it.getString("id") == currentDiary.getString("id") } }
                if (!available && currentDiary === diary) diaryRemoved()
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            removalNotice = "暂时无法确认当前记录，请刷新后重试。"
        }
    }
    LaunchedEffect(role, section, filter, recordKey, recordRetry, revision) {
        val key = recordKey ?: return@LaunchedEffect
        try {
            val record = withContext(Dispatchers.IO) {
                when (key.kind) {
                    StudyRecordKind.Diary -> room.diary(key.id)
                    StudyRecordKind.Entry -> reading.entry(key.id)
                    StudyRecordKind.Source -> reading.source(key.id)
                }
            }
            when (key.kind) {
                StudyRecordKind.Diary -> diary = record
                StudyRecordKind.Entry -> selected = record
                StudyRecordKind.Source -> selectedSource = record
            }
            recordKey = null
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            recordError = failure.message?.takeIf(String::isNotBlank) ?: "暂时读不到这条记录"
        }
    }
    ReadingTheme {
      Column(Modifier.fillMaxWidth().background(BookPaper), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 18.dp, top = 10.dp)) {
            Text(name.takeIf(String::isNotBlank)?.let { "${it}的书房" } ?: "书房", Modifier.weight(1f).padding(top = 8.dp), fontFamily = FontFamily.Serif, fontSize = 27.sp, color = BookInk)
            IconButton(onClick = { changeQuery(if (searching) null else "") }) {
                Icon(if (searching) Icons.Default.Close else Icons.Default.Search, if (searching) "结束搜索" else "搜索书架、日记、资料与来源")
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "书架操作") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("放入阅读线索") }, onClick = { menu = false; changeQuery(null); changeSection("书架"); add = true })
                    DropdownMenuItem(text = { Text("写日记") }, onClick = { menu = false; diary = null; editingDiary = true })
                }
            }
        }
        if (!searching) Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("书架", "日记", "共读", "写作", "资料", "关注来源").forEach { label -> FilterChip(tab == label, { changeSection(label) }, label = { Text(label) }) }
        }
        if (removalNotice.isNotBlank()) Text(removalNotice, Modifier.padding(horizontal = 18.dp))
        if (loading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("正在读取…", modifier = Modifier.padding(horizontal = 18.dp))
        }
        loadError?.let { message ->
            Text("读取失败 · $message", color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 18.dp))
            TextButton(onClick = { reload++ }) { Text("重新载入") }
        }
        if (recordKey != null) Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            val failure = recordError
            if (failure == null) Text("正在打开记录…", Modifier.weight(1f))
            else {
                Text("打开记录失败 · $failure", Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { recordRetry++ }) { Text("重试") }
            }
            TextButton(onClick = { recordKey = null }) { Text("取消") }
        }
        if (query != null) {
            OutlinedTextField(query, { changeQuery(it) }, label = { Text("搜索书架、日记、资料与来源") },
                leadingIcon = { Icon(Icons.Default.Search, null) }, singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
            if (filter.isBlank()) Text("输入标题或关键词。共读作品和写作各自在对应标签中查看。", Modifier.padding(horizontal = 18.dp))
        }
        val result = shelf
        val detailOpen = recordKey != null || selected != null || diary != null || editingDiary
        when (section) {
          "共读" -> StudyPanel(role, name, "reading", revision)
          "写作" -> StudyPanel(role, name, "writing", revision)
          "资料" -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { LibraryPanel(role, revision = revision) }
          "关注来源" -> if (result != null) Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
              ReadingSources(reading, chat, result.sources, sourceId, { sourceId = it }, title, { title = it }, address, { address = it }, kind, { kind = it }, hours, { hours = it }, work) {
                  removalNotice = "已删除关注来源，书架中的资料仍然保留。"
                  sourceOffset = 0
              }
              ReadingPager(result, "sources", loading) { sourceOffset = it }
          }
          else -> {
            if (add) {
                var itemTitle by remember { mutableStateOf("") }; var url by remember { mutableStateOf("") }; var summary by remember { mutableStateOf("") }
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(itemTitle, { itemTitle = it }, label = { Text("标题") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(url, { url = it }, label = { Text("原文链接") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(summary, { summary = it }, label = { Text("来源摘要，可留空") }, modifier = Modifier.fillMaxWidth())
                    Button(onClick = { work { reading.add(itemTitle, url, summary); withContext(Dispatchers.Main) { add = false } } }) { Text("放入待读") }
                    TextButton(onClick = { add = false }) { Text("取消添加") }
                }
            }
            if (result != null && (section != "书架" || result.diaries.isNotEmpty())) {
                BookshelfLayer("日记", result.diaries, if (filter.isBlank()) "还没有写下日记。" else "没有找到相符的日记",
                    diary = true, detailOpen = detailOpen) { item ->
                    recordKey = StudyRecordKey(item.getString("id"), StudyRecordKind.Diary)
                }
            }
            if (section == "日记" && result != null) TextButton(onClick = { diary = null; editingDiary = true }, modifier = Modifier.padding(horizontal = 16.dp)) { Text("写日记") }
            if (readBooks && result != null) {
                BookshelfLayer("待读", result.queued, if (filter.isBlank()) "还没有待读线索。可以添加链接。" else "没有找到相符的待读",
                    detailOpen = detailOpen) { item ->
                    recordKey = StudyRecordKey(item.getString("id"), StudyRecordKind.Entry)
                }
                ReadingPager(result, "queue", loading) { queueOffset = it }
                BookshelfLayer("已读", result.history, if (filter.isBlank()) "还没有已读记录。" else "没有找到相符的已读",
                    detailOpen = detailOpen) { item ->
                    recordKey = StudyRecordKey(item.getString("id"), StudyRecordKind.Entry)
                }
                ReadingPager(result, "history", loading) { historyOffset = it }
                if ((result.pages["retained"]?.optLong("total") ?: 0L) > 0L) {
                    BookshelfLayer("已移出待读的线索", result.retained, "这一页没有记录。", detailOpen = detailOpen) { item ->
                        recordKey = StudyRecordKey(item.getString("id"), StudyRecordKind.Entry)
                    }
                    ReadingPager(result, "retained", loading) { retainedOffset = it }
                }
            }
            if (searching && result != null) Column(Modifier.padding(horizontal = 16.dp)) {
                Text("关注来源", style = MaterialTheme.typography.titleMedium)
                if (result.sources.isEmpty()) Text("没有找到相符的关注来源。")
                result.sources.forEach { item ->
                    key(item.getString("id")) {
                        TextButton(onClick = { recordKey = StudyRecordKey(item.getString("id"), StudyRecordKind.Source) }) { Text(item.getString("title")) }
                    }
                }
                ReadingPager(result, "sources", loading) { sourceOffset = it }
            }
            if (searching && filter.isNotBlank()) Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                LibraryPanel(role, query = filter, revision = revision)
            }
          }
        }
      }
    }
    selected?.let { item -> key(role, item.getString("id")) {
        val level = if (item.has("body")) "可取得的部分正文" else "来源摘要"
        val seen = when (item.optString("delivered")) { "summary" -> "助手读过摘要"; "partial" -> "助手读过部分正文"; else -> "尚未标记助手已读" }
        ReadingBookDialog(item.getString("title"), "$level · $seen\n${item.getString("url")}", { selected = null },
            backLabel = if (searching) "返回搜索" else "返回书架") { size ->
            ReadingArticle(item, name, size,
                fetch = { work { reading.fetch(item.getString("id"), false, chat); val record = reading.entry(item.getString("id")); withContext(Dispatchers.Main) { selected = record } } },
                source = { work { withContext(Dispatchers.Main) { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.getString("url"))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } } },
                saveNote = { note -> work {
                    val record = reading.note(item.getString("id"), note, false)
                    withContext(Dispatchers.Main) {
                        if (selected?.getString("id") == record.getString("id")) selected = record
                    }
                } },
                skip = { work { reading.skip(item.getString("id")); withContext(Dispatchers.Main) { selected = null } } })
            if (item.optBoolean("source_unavailable")) Text("原关注来源已删除，这条资料仍然保留。")
            if (shelf?.archive == true) ReadingVersions(reading, item, "entry")
            if (item.optString("user_note").isNotBlank()) ReadingDeleteButton(reading, item, "user_note", work) {
                selected = null
                removalNotice = "已删除我的批注，资料及助手随记仍然保留。"
            }
            ReadingDeleteButton(reading, item, "entry", work) {
                selected = null
                queueOffset = 0
                historyOffset = 0
                retainedOffset = 0
                removalNotice = "已从书架删除这条资料。外部原文未变。"
            }
        }
    } }
    selectedSource?.let { item ->
        ReadingBookDialog(item.getString("title"), "关注来源", { selectedSource = null }, backLabel = "返回搜索") { size ->
            BookParagraph(item.getString("address"), size)
            Text(if (item.optBoolean("enabled")) "正在关注 · 每 ${item.getInt("hours")} 小时检查" else "已暂停关注")
            item.optString("progress").takeIf(String::isNotBlank)?.let { BookParagraph(it, size) }
            ReadingVersions(reading, item, "source")
            ReadingDeleteButton(reading, item, "source", work) {
                selectedSource = null
                sourceOffset = 0
                removalNotice = "已删除关注来源。"
            }
        }
    }
    if (editingDiary) DiaryEditor(room, chat, diary, work, { editingDiary = false },
        { saved -> diary = saved; editingDiary = false }, ::diaryRemoved)
    else diary?.let { item -> key(role, item.getString("id")) {
        val backLabel = if (searching) "返回搜索" else if (tab == "日记") "返回日记" else "返回书架"
        ReadingBookDialog(item.getString("title"), "${item.getString("date")} · ${if (item.getString("author") == "user") "你写下的记录" else name + "的日记"}", { diary = null }, backLabel = backLabel) { size ->
            BookParagraph(item.getString("text"), size)
            Text(if (item.getString("author") == "user") "你" else name, fontFamily = ReadingHandwriting, fontSize = 26.sp)
            HorizontalDivider()
            Text("第${item.getLong("version")}版 · ${bookDate(item.getLong("updated"))}", style = MaterialTheme.typography.labelSmall)
            TextButton(onClick = { editingDiary = true }) { Text("编辑日记 / 查看旧稿") }
            DeleteDiaryButton(room, item, work, ::diaryRemoved)
        }
    } }
}

@Composable
private fun ReadingDeleteButton(reading: ReadingRoom, item: JSONObject, part: String,
                                work: (suspend () -> Unit) -> Unit, done: () -> Unit) {
    val id = item.getString("id")
    val title = item.getString("title")
    val (label, explanation) = when (part) {
        "source" -> "删除来源" to "停止关注《$title》。已保存的资料和原网址不受影响。"
        "user_note" -> "删除我的批注" to "移除《$title》上你的批注及其旧版查看入口。助手随记和资料仍会保留。"
        else -> "删除阅读资料" to "从书架移除《$title》及关联随记和批注的查看入口。不会删除外部网页或文件。"
    }
    val identity = "$part:$id:" + item.optLong("_research_revision") + ":" + item.optLong("updated") +
        ":" + item.optLong("noted_at") + ":" + item.optLong("fetched")
    RoomDeleteButton(identity, label, explanation) {
        work {
            reading.delete(part, id, RoomRecordPolicy.proof(part, item), false)
            withContext(Dispatchers.Main) { done() }
        }
    }
}

@Composable
private fun ReadingSources(reading: ReadingRoom, chat: String, sources: List<JSONObject>, sourceId: String?, setId: (String?) -> Unit,
    title: String, setTitle: (String) -> Unit, address: String, setAddress: (String) -> Unit,
    kind: String, setKind: (String) -> Unit, hours: String, setHours: (String) -> Unit, work: (suspend () -> Unit) -> Unit,
    removed: () -> Unit) {
        Text("RSS 与话题按设定间隔标为待检查，在已开启的探索轮次里查阅；不会每来一条消息就唤醒或通知你。也可以手动刷新 RSS。")
        if (sources.isEmpty()) Text("本页没有关注来源。")
        sources.forEach { item -> OutlinedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) {
            Text(item.getString("title"), style = MaterialTheme.typography.titleMedium)
            Text("${if (item.getString("kind") == "rss") "RSS" else "公开话题"} · 每${item.getInt("hours")}小时")
            Text(item.getString("address"), maxLines = 3)
            item.optString("parent").takeIf { it.isNotBlank() }?.let { p -> sources.firstOrNull { it.getString("id") == p }?.let { Text("延伸自：${it.getString("title")}", style = MaterialTheme.typography.bodySmall) } }
            item.optString("progress").takeIf { it.isNotBlank() }?.let { Text("进度：$it", style = MaterialTheme.typography.bodySmall, maxLines = 6) }
            ReadingVersions(reading, item, "source")
            if (item.optBoolean("parent_unavailable")) Text("原关注来源已删除。")
            ReadingDeleteButton(reading, item, "source", work) {
                if (sourceId == item.getString("id")) { setId(null); setTitle(""); setAddress("") }
                removed()
            }
            val following = item.optBoolean("enabled")
            RoomSwitch(if (following) "正在关注" else "已暂停关注", following) { enabled ->
                work { reading.setSourceEnabled(item.getString("id"), enabled) }
            }
            Row {
                if (item.getString("kind") == "rss") TextButton(enabled = item.optBoolean("enabled"), onClick = { work { reading.refresh(item.getString("id"), false, chat) } }) { Text("现在刷新") }
                TextButton(onClick = { setId(item.getString("id")); setTitle(item.getString("title")); setAddress(item.getString("address")); setKind(item.getString("kind")); setHours(item.getInt("hours").toString()) }) { Text("编辑") }
            }
        } } }
        HorizontalDivider()
        Text(if (sourceId == null) "添加一处来源" else "修改来源")
        Row { FilterChip(kind == "rss", { setKind("rss") }, label = { Text("RSS / Atom") }); FilterChip(kind == "topic", { setKind("topic") }, label = { Text("持续关注的话题") }) }
        OutlinedTextField(title, setTitle, label = { Text("名称") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(address, setAddress, label = { Text(if (kind == "rss") "订阅地址" else "公开搜索词，不填写私聊原文") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(hours, setHours, label = { Text("检查间隔，1–168小时") })
        if (sourceId != null) Text("启停由来源卡片上的开关控制。", style = MaterialTheme.typography.bodySmall)
        Row {
            Button(onClick = { work {
                val interval = hours.toIntOrNull()?.takeIf { it in 1..168 }
                    ?: throw IllegalArgumentException("检查间隔请填 1–168 小时")
                if (sourceId == null) reading.saveSource(null, title, kind, address, interval, true)
                else reading.editSource(sourceId, title, kind, address, interval)
                withContext(Dispatchers.Main) { setId(null); setTitle(""); setAddress("") }
            } }) { Text(if (sourceId == null) "添加并关注" else "保存来源资料") }
            if (sourceId != null) TextButton(onClick = { setId(null); setTitle(""); setAddress("") }) { Text("取消编辑") }
        }

}

@Composable
private fun ReadingPager(shelf: StudyShelfPage, section: String, loading: Boolean, change: (Int) -> Unit) {
    val page = shelf.pages[section] ?: return
    val offset = shelf.offsets.getValue(section)
    if (offset == 0 && page.isNull("next_offset")) return
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Text("共 ${page.getLong("total")} 条 · 第 ${offset / 20 + 1} 页", Modifier.weight(1f))
        TextButton(enabled = !loading && offset > 0, onClick = { change(maxOf(0, offset - 20)) }) { Text("上一页") }
        TextButton(enabled = !loading && !page.isNull("next_offset"), onClick = { change(page.getInt("next_offset")) }) { Text("下一页") }
    }
}

@Composable
private fun ReadingVersions(reading: ReadingRoom, record: JSONObject, kind: String) {
    val id = record.getString("id")
    ReadingVersionPages(id, kind, record.optLong("_research_revision")) { offset -> reading.versions(id, kind, offset) }
}

private data class OpenedReadingVersionPage(val offset: Int, val recordRevision: Long, val data: JSONObject)

@Composable
internal fun ReadingVersionPages(id: String, kind: String, recordRevision: Long = 0L, readPage: (Int) -> JSONObject) {
    var expanded by remember(id, kind) { mutableStateOf(false) }
    // An append moves the archive's newest-first offsets. Read from the first page for the new revision.
    var requestedOffset by remember(id, kind, recordRevision) { mutableStateOf<Int?>(0) }
    var opened by remember(id, kind) { mutableStateOf<OpenedReadingVersionPage?>(null) }
    var retry by remember(id, kind) { mutableIntStateOf(0) }
    var error by remember(id, kind, recordRevision, requestedOffset, retry) { mutableStateOf<String?>(null) }
    val reader by rememberUpdatedState(readPage)
    fun collapse() {
        requestedOffset = if (opened?.recordRevision == recordRevision) null else 0
        expanded = false
    }
    LaunchedEffect(id, kind, recordRevision, expanded, requestedOffset, retry) {
        val offset = requestedOffset ?: return@LaunchedEffect
        if (expanded) try {
            error = null
            val load = reader
            val page = withContext(Dispatchers.IO) { load(offset) }
            opened = OpenedReadingVersionPage(offset, recordRevision, page)
            requestedOffset = null
        }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message?.takeIf(String::isNotBlank) ?: "暂时读不到旧版本" }
    }
    TextButton(onClick = {
        if (expanded) collapse()
        else {
            if (opened?.recordRevision != recordRevision) requestedOffset = 0
            expanded = true
        }
    }) { Text(if (expanded) "收起变化记录" else "查看进度与随记的旧版本") }
    if (expanded) {
        val loading = requestedOffset != null && error == null
        if (loading) Text("正在读取旧版本…")
        error?.let {
            Text("读取失败 · $it", color = MaterialTheme.colorScheme.error)
            TextButton(onClick = { retry++ }) { Text("重新读取旧版本") }
            if (opened != null) TextButton(onClick = { requestedOffset = null }) { Text("返回已打开的版本页") }
        }
        opened?.let { (offset, openedRevision, data) ->
            val current = openedRevision == recordRevision
            if (!current || requestedOffset != null) Text("下方仍显示上次打开的版本页。", style = MaterialTheme.typography.bodySmall)
            if (!current && requestedOffset == null) TextButton(onClick = { requestedOffset = 0 }) { Text("读取最新变化记录") }
            data.optString("notice").takeIf { it.isNotBlank() }?.let { Text(it) }
            val rows = data.getJSONArray("history")
            if (rows.length() == 0) Text("没有留存更早的版本。")
            for (i in 0 until rows.length()) {
                val version = rows.getJSONObject(i)
                key(id, kind, version.getLong("revision")) { ReadingVersionRecord(version) }
            }
            Row {
                TextButton(enabled = current && requestedOffset == null && offset > 0, onClick = { requestedOffset = maxOf(0, offset - 5) }) { Text("较新版本") }
                TextButton(enabled = current && requestedOffset == null && !data.isNull("next_history_offset"), onClick = { requestedOffset = data.getInt("next_history_offset") }) { Text("更早版本") }
            }
            if (rows.length() > 0) TextButton(onClick = ::collapse) { Text("收起上方变化记录") }
        }
    }
}

@Composable
internal fun ReadingVersionRecord(version: JSONObject) {
    val revision = version.getLong("revision")
    val record = version.getJSONObject("record")
    val fields = listOf("progress" to "学习进度", "note" to "助手随记", "user_note" to "你的批注")
        .filter { (field, _) -> record.has(field) }
    val body = fields.joinToString("\n") { (field, _) -> record.optString(field) }
    val long = body.length >= 1_000 || readingTextNeedsFold(body)
    var expanded by remember(revision, long) { mutableStateOf(!long) }
    Text("第 $revision 版 · ${bookDate(version.getLong("recorded_at"))}" + if (version.optBoolean("legacy_import")) " · 旧内容承接，非历史形成时间" else "")
    if (expanded) {
        fields.forEach { (field, label) -> Text("$label：${record.optString(field)}") }
        if (long) TextButton(onClick = { expanded = false }) { Text("收起第 $revision 版内容") }
    } else {
        TextButton(onClick = { expanded = true }) { Text("展开第 $revision 版内容") }
    }
}
