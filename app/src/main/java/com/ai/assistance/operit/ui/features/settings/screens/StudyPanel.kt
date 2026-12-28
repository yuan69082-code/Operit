package com.ai.assistance.operit.ui.features.settings.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.ai.assistance.operit.core.companion.StudyImport
import com.ai.assistance.operit.core.companion.StudyStore
import com.ai.assistance.operit.core.companion.StudyRemoval
import com.ai.assistance.operit.core.companion.StudyAnnotations
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

@Composable
internal fun StudyPanel(role: String, name: String, section: String, revision: Long) {
    val context = LocalContext.current
    val store = remember(role) { StudyStore(context, role) }
    val savedRevision by com.ai.assistance.operit.core.companion.AssistantRoom.revision.collectAsState()
    val scope = rememberCoroutineScope()
    var category by rememberSaveable(role, section) { mutableStateOf("daily") }
    var books by remember(role) { mutableStateOf(emptyList<JSONObject>()) }
    var selectedId by rememberSaveable(role, section) { mutableStateOf<String?>(null) }
    var create by remember { mutableStateOf(false) }
    var starterShelf by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var receipt by remember(role, section) { mutableStateOf("") }
    var booksLoaded by remember(role) { mutableStateOf(false) }
    var shelfError by remember(role) { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    val run: (suspend () -> Unit) -> Unit = { action ->
        if (!busy) {
            busy = true; error = ""
            scope.launch { try { withContext(Dispatchers.IO) { action() }
                    com.ai.assistance.operit.api.chat.AIForegroundService.refreshBackgroundKeepAlive(context)
                    reload++ }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { AppLogger.e("StudyPanel", "书房操作失败", failure); error = failure.message.orEmpty() }
                finally { busy = false } }
        }
    }
    LaunchedEffect(role, revision, savedRevision, reload) {
        shelfError = null
        try {
            books = withContext(Dispatchers.IO) { store.books() }
            if (selectedId != null && books.none { it.getString("id") == selectedId }) {
                selectedId = null
                receipt = "该书已从书架删除"
            }
            booksLoaded = true
        }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            AppLogger.e("StudyPanel", "书架读取失败", failure)
            shelfError = failure.message?.takeIf(String::isNotBlank) ?: "暂时读不到这处书架"
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        StudyReplyControls(store, books, busy, run)
        if (receipt.isNotBlank()) Text(receipt, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.primary)
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(category == "daily", { category = "daily" }, label = { Text("日常") })
            FilterChip(category == "sex", { category = "sex" }, label = { Text("Sex") })
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { create = true }, enabled = !busy) { Text(if (section == "reading") "导入共读" else "新建作品") }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (section == "reading") TextButton(onClick = { starterShelf = true }, enabled = !busy, modifier = Modifier.padding(horizontal = 16.dp)) { Text("选本准备好的书 · 离线导入") }
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp))
        val items = books.filter { it.getString("section") == section && it.getString("category") == category }
        val unreadByBook = items.map { it to studyUnread(it) }
        val unread = unreadByBook.sumOf { (_, updates) -> updates.chapterVersions.size + updates.noteIds.size }
        if (unread > 0) Text("有 $unread 条新的作品更新或留言", Modifier.padding(horizontal = 16.dp))
        if (booksLoaded) {
            BookshelfLayer(if (section == "reading") "一起读" else "一起写", items,
                if (section == "reading") "还没有共读作品，可以导入文件或链接。" else "还没有写作作品，可以新建一篇。",
                detailOpen = selectedId != null) {
                selectedId = it.getString("id")
            }
        } else if (shelfError == null) {
            Text("正在读取书架…", Modifier.padding(horizontal = 16.dp))
        }
        shelfError?.let { message ->
            Text("书架读取失败 · $message", Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error)
            TextButton(onClick = { reload++ }) { Text("重新读取书架") }
        }
        unreadByBook.forEach { (item, updates) ->
            if (updates.chapterVersions.isNotEmpty() || updates.noteIds.isNotEmpty()) {
                val labels = listOfNotNull(
                    "${updates.chapterVersions.size} 章未看".takeIf { updates.chapterVersions.isNotEmpty() },
                    "${updates.noteIds.size} 条未读留言".takeIf { updates.noteIds.isNotEmpty() },
                )
                TextButton(onClick = { selectedId = item.getString("id") }) {
                    Text(item.getString("title") + " · " + labels.joinToString(" · "))
                }
            }
        }
    }
    if (create) StudyCreateDialog(store, role, section, category, busy, error, run, { create = false }) { id -> create = false; selectedId = id }
    if (starterShelf) AlertDialog(onDismissRequest = { if (!busy) starterShelf = false }, title = { Text("准备好的共读书包") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("已随应用下载，无需寻找文件。点击加入当前角色的日常书架；重复点击会打开已有书籍。中文为古文原版，神话英文书保留原文。")
            StudyImport.starters.forEach { starter ->
                OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = { run {
                    val added = StudyImport.starter(context, role, starter)
                    withContext(Dispatchers.Main) { category = "daily"; selectedId = added.getString("id"); starterShelf = false }
                } }) { Column { Text(starter.title); Text(starter.description, style = MaterialTheme.typography.bodySmall) } }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
        } }, confirmButton = { TextButton(enabled = !busy, onClick = { starterShelf = false }) { Text("关闭") } })
    val selected = books.firstOrNull { it.getString("id") == selectedId }
    if (selected != null) key(role, selected.getString("id")) {
        StudyBook(store, selected, name, busy, error, run, { receipt = "已删除本书及书内留言，外部原件不受影响" }) { selectedId = null }
    }
}

@Composable
private fun StudyReplyControls(store: StudyStore, books: List<JSONObject>, busy: Boolean,
                               run: (suspend () -> Unit) -> Unit, bookId: String? = null) {
    val auto = store.autoAnnotationReplies()
    val waiting = books.sumOf { StudyAnnotations.reminders(it).size }
    Column(Modifier.padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("批注自动回复", Modifier.weight(1f))
            Switch(checked = auto, enabled = !busy, onCheckedChange = { enabled -> run { store.setAutoAnnotationReplies(enabled) } })
        }
        Text(if (auto) "当前助手的书房逐条提醒、逐条回复。" else "批注先保存；点提醒或重新开启，才交给他处理。", style = MaterialTheme.typography.bodySmall)
        TextButton(enabled = !busy && waiting > 0, onClick = { run { store.remindAnnotations(bookId) } }) {
            Text("一键提醒${if (bookId == null) "书房" else "本书"}批注 · $waiting 条待处理")
        }
    }
}

@Composable
private fun StudyCreateDialog(store: StudyStore, role: String, section: String, category: String, busy: Boolean, error: String,
                              run: (suspend () -> Unit) -> Unit, dismiss: () -> Unit, created: (String) -> Unit) {
    val context = LocalContext.current
    var title by rememberSaveable { mutableStateOf("") }
    var url by rememberSaveable { mutableStateOf("") }
    var format by rememberSaveable { mutableStateOf("txt") }
    var encoding by rememberSaveable { mutableStateOf("UTF-8") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) run {
        val book = StudyImport.file(context, role, title, category, uri, format == "epub", encoding)
        store.userEvent(book.getString("id"), "用户导入资料并邀请共读")
        withContext(Dispatchers.Main) { created(book.getString("id")) }
    } }
    AlertDialog(onDismissRequest = { if (!busy) dismiss() }, title = { Text(if (section == "reading") "放入共读书架" else "新建作品") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(title, { title = it }, label = { Text("书名／文章标题") }, enabled = !busy)
            Text(if (category == "sex") "分类：Sex" else "分类：日常")
            if (section == "reading") {
                Row { FilterChip(format == "txt", { format = "txt" }, label = { Text("TXT") }); FilterChip(format == "epub", { format = "epub" }, label = { Text("EPUB") }) }
                if (format == "txt") Row {
                    listOf("UTF-8", "GB18030").forEach { value -> FilterChip(encoding == value, { encoding = value }, label = { Text(value) }) }
                }
                Text("TXT 可选择编码，也支持带编码标记的 UTF-16；EPUB 按目录导入文字。", style = MaterialTheme.typography.bodySmall)
                OutlinedButton(enabled = title.isNotBlank() && !busy, onClick = { picker.launch(arrayOf("*/*")) }) { Text("选择已下载的文件") }
                OutlinedTextField(url, { url = it }, label = { Text("或粘贴公开文章链接") }, enabled = !busy)
                Text("网页只导入当前页面；多章小说请导入完整文件。", style = MaterialTheme.typography.bodySmall)
            }
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        } },
        dismissButton = { TextButton(onClick = dismiss, enabled = !busy) { Text("取消") } },
        confirmButton = { Button(enabled = title.isNotBlank() && !busy && (section == "writing" || url.isNotBlank()), onClick = { run {
            val book = if (section == "reading") StudyImport.url(context, role, title, category, url)
                else store.create(title, section, category, "user")
            if (section == "reading") store.userEvent(book.getString("id"), "用户导入资料并邀请共读")
            withContext(Dispatchers.Main) { created(book.getString("id")) }
        } }) { Text(if (section == "reading") "导入链接并共读" else "创建") } })
}

private data class StudyAnchor(val version: String?, val start: Int = 0, val end: Int = 0, val quote: String = "", val replyTo: String? = null)
private data class OpenedStudyChapter(val id: String, val version: String, val page: Int)

internal data class UnseenStudyChapter(val id: String, val version: String)

internal data class StudyUnread(val chapterVersions: List<UnseenStudyChapter>, val noteIds: Set<String>)

internal fun studyUnread(book: JSONObject): StudyUnread {
    val chapterVersions = StudyAnnotations.rows(book.optJSONArray("chapters")).mapNotNull { chapter ->
        val id = chapter.optString("id")
        val version = chapter.optString("version")
        val author = chapter.optString("author")
        if (id.isNotBlank() && version.isNotBlank() && author.isNotBlank() && author != "user" && author != "source" &&
            chapter.optBoolean("published") && !StudyAnnotations.viewed(book, version)
        ) UnseenStudyChapter(id, version) else null
    }
    val noteIds = StudyAnnotations.rows(book.optJSONArray("notes"))
        .filter { StudyAnnotations.unread(book, it) }.mapTo(mutableSetOf()) { it.getString("id") }
    return StudyUnread(chapterVersions, noteIds)
}

internal fun readStudyChapterVersion(version: String, read: (String) -> JSONObject): JSONObject =
    read(version).also { chapter ->
        check(chapter.optString("version") == version) { "读取的原稿与指定版本不一致" }
        check(chapter.opt("text") is String) { "章节正文不存在" }
    }

internal fun studyBookBackTarget(screen: String, chapterParent: String): String? = when (screen) {
    "chapter" -> chapterParent
    "notes" -> "contents"
    else -> null
}

private class StudyChange(val book: JSONObject, val kind: String, val target: String, val title: String, val explanation: String, val version: String? = null)

@Composable
private fun StudyBook(store: StudyStore, book: JSONObject, name: String, busy: Boolean, error: String,
                      run: (suspend () -> Unit) -> Unit, removed: () -> Unit, dismiss: () -> Unit) {
    val id = book.getString("id")
    val chapters = studyObjects(book.getJSONArray("chapters"))
    val notes = studyObjects(book.getJSONArray("notes"))
    val unread = studyUnread(book)
    val unseenChapterIds = unread.chapterVersions.mapTo(mutableSetOf()) { it.id }
    var screen by rememberSaveable(id) { mutableStateOf("contents") }
    var chapterParent by rememberSaveable(id) { mutableStateOf("contents") }
    val contentsScroll = rememberScrollState()
    val notesScroll = rememberScrollState()
    var chapterId by rememberSaveable(id) { mutableStateOf<String?>(null) }
    var pinnedVersion by rememberSaveable(id) { mutableStateOf<String?>(null) }
    var paged by rememberSaveable(id) { mutableStateOf(false) }
    var page by rememberSaveable(id) { mutableIntStateOf(0) }
    var target by remember { mutableStateOf<StudyAnchor?>(null) }
    var jumpSequence by remember { mutableIntStateOf(0) }
    val brief = chapters.firstOrNull { it.getString("id") == chapterId }
    val currentVersion = brief?.getString("version")
    val version = (pinnedVersion ?: currentVersion)?.takeUnless { StudyRemoval.versionRemoved(book, it) }
    var chapterRetry by remember(id) { mutableIntStateOf(0) }
    var chapter by remember(id, version, chapterRetry) { mutableStateOf<JSONObject?>(null) }
    var loadingError by remember { mutableStateOf("") }
    var chapterError by remember(id, version, chapterRetry) { mutableStateOf<String?>(null) }
    var previousChapter by remember(id) { mutableStateOf<OpenedStudyChapter?>(null) }
    var editing by remember { mutableStateOf(false) }
    var newChapter by remember { mutableStateOf(false) }
    var annotation by remember { mutableStateOf<StudyAnchor?>(null) }
    var pendingChange by remember(id) { mutableStateOf<StudyChange?>(null) }
    var changeResult by remember(id) { mutableStateOf("") }
    val removeNote: (JSONObject) -> Unit = { note ->
        if (!busy) pendingChange = StudyChange(book, "note", note.getString("id"), "删除这条留言？",
            "仅删除这条留言及其提醒，已有回复会保留。")
    }
    val readScope = rememberCoroutineScope()
    val seen: (String) -> Unit = { noteId -> readScope.launch {
        try { withContext(Dispatchers.IO) { store.acknowledgeNotes(id, setOf(noteId)) } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { AppLogger.e("StudyBook", "批注已读状态保存失败", failure); loadingError = "已读状态未保存，请重新查看" }
    } }
    val body = chapter?.getString("text").orEmpty()
    val pages = remember(body) { com.ai.assistance.operit.core.companion.StudyReaderPolicy.pages(body) }
    val safePage = page.coerceIn(0, pages.lastIndex)
    val span = pages[safePage]
    fun rememberOpenChapter() {
        val chapterKey = chapterId ?: return
        val opened = chapter ?: return
        previousChapter = OpenedStudyChapter(chapterKey, opened.getString("version"), safePage)
    }
    fun openChapter(chapterKey: String, exactVersion: String? = null) {
        if (screen == "chapter") rememberOpenChapter()
        else { chapterParent = screen; previousChapter = null }
        chapterId = chapterKey; pinnedVersion = exactVersion
        target = null; page = 0; screen = "chapter"; jumpSequence++
    }
    fun pickVersion(exactVersion: String?) {
        rememberOpenChapter()
        pinnedVersion = exactVersion; page = 0; target = null
    }
    fun returnToChapter(opened: OpenedStudyChapter) {
        previousChapter = null
        chapterId = opened.id; pinnedVersion = opened.version; page = opened.page
        target = null; jumpSequence++
    }
    fun reply(note: JSONObject) {
        annotation = StudyAnchor(if (note.isNull("version")) null else note.getString("version"),
            note.getInt("start"), note.getInt("end"), note.getString("quote"), note.getString("id"))
    }
    fun locate(note: JSONObject) {
        if (note.isNull("version")) return
        val noteVersion = note.getString("version")
        val owner = chapters.firstOrNull { item -> item.getString("version") == noteVersion ||
            (0 until item.getJSONArray("history").length()).any { item.getJSONArray("history").getString(it) == noteVersion } }
        if (owner == null) { loadingError = "找不到这条批注对应的原稿"; return }
        chapterId = owner.getString("id")
        chapterParent = "notes"
        previousChapter = null
        pinnedVersion = noteVersion
        target = StudyAnchor(noteVersion, note.getInt("start"), note.getInt("end"), note.getString("quote"))
        page = 0; screen = "chapter"; jumpSequence++
    }
    LaunchedEffect(id, chapterId, version, chapterRetry) {
        chapter = null; loadingError = ""; chapterError = null
        if (version == null && chapterId != null) chapterError = "章节已变化，请返回目录核对"
        else if (version != null) try {
            chapter = withContext(Dispatchers.IO) { readStudyChapterVersion(version) { store.chapter(id, it) } }
        }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            AppLogger.e("StudyBook", "章节读取失败", failure)
            chapterError = failure.message?.takeIf(String::isNotBlank) ?: "暂时读不到这一版原稿"
        }
    }
    LaunchedEffect(chapter, target, paged, jumpSequence) {
        if (paged && target != null && chapter != null) page = com.ai.assistance.operit.core.companion.StudyReaderPolicy.pageAt(pages, target!!.start)
    }
    LaunchedEffect(screen, chapter?.optString("version")) {
        val opened = chapter
        if (screen == "chapter" && opened != null) try {
            withContext(Dispatchers.IO) { store.viewedChapter(id, opened.getString("version")) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { AppLogger.e("StudyBook", "章节阅读标记保存失败", failure); loadingError = "阅读标记未保存" }
    }
    val index = chapters.indexOfFirst { it.getString("id") == chapterId }
    val parent = studyBookBackTarget(screen, chapterParent)
    val readableBeforeFailure = previousChapter?.takeIf { screen == "chapter" && chapterError != null && it.version != version }
    fun back() {
        when {
            readableBeforeFailure != null -> returnToChapter(readableBeforeFailure)
            parent == null -> dismiss()
            else -> { screen = parent; target = null }
        }
    }
    ReadingBookDialog(book.getString("title"), "${if (book.getString("section") == "reading") "共读" else "写作"} · ${if (book.getString("category") == "sex") "Sex" else "日常"}", ::back,
        navigationKey = "$screen:$version:$paged:$safePage:$jumpSequence",
        backLabel = when {
            readableBeforeFailure != null -> "返回刚才的原稿"
            parent == "notes" -> "返回批注与回复"
            parent == "contents" -> "返回目录"
            else -> "返回书架"
        },
        scrollState = when (screen) {
            "contents" -> contentsScroll
            "notes" -> notesScroll
            else -> null
        },
        footer = {
            Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                HorizontalDivider()
                if (screen == "chapter" && paged && chapter != null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(enabled = safePage > 0, onClick = { target = null; page = safePage - 1 }) { Text("上一页") }
                    Text("${safePage + 1} / ${pages.size} 页", Modifier.padding(top = 12.dp))
                    TextButton(enabled = safePage < pages.lastIndex, onClick = { target = null; page = safePage + 1 }) { Text("下一页") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    if (screen == "chapter") TextButton(enabled = index > 0, onClick = { openChapter(chapters[index - 1].getString("id")) }) { Text("上一章") }
                    TextButton(onClick = { screen = "contents"; target = null }) { Text("目录") }
                    TextButton(onClick = { screen = "notes"; target = null }) {
                        if (unread.noteIds.isNotEmpty()) Text("● ", color = MaterialTheme.colorScheme.error)
                        Text("批注与回复")
                    }
                    if (screen == "chapter") TextButton(enabled = index >= 0 && index < chapters.lastIndex, onClick = { openChapter(chapters[index + 1].getString("id")) }) { Text("下一章") }
                }
            }
        }) { size ->
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
        if (loadingError.isNotBlank()) Text(loadingError, color = MaterialTheme.colorScheme.error)
        if (changeResult.isNotBlank()) Text(changeResult, color = MaterialTheme.colorScheme.primary)
        if (screen == "chapter") chapterError?.let { message ->
            Text("原稿读取失败 · $message", color = MaterialTheme.colorScheme.error)
            TextButton(onClick = { chapterRetry++ }) { Text("重新读取这版") }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        when (screen) {
            "contents" -> {
                Text("目录 · ${chapters.size} 章", style = MaterialTheme.typography.titleLarge)
                unread.chapterVersions.firstOrNull()?.let { next ->
                    TextButton(onClick = { openChapter(next.id, next.version) }) { Text("阅读未看章节 · ${unread.chapterVersions.size} 章") }
                }
                if (unread.noteIds.isNotEmpty()) {
                    TextButton(onClick = { screen = "notes" }) { Text("查看未读留言 · ${unread.noteIds.size} 条") }
                }
                chapters.forEachIndexed { i, item ->
                    val chapterKey = item.getString("id")
                    val viewed = StudyAnnotations.viewed(book, item.getString("version"))
                    val versions = (0 until item.getJSONArray("history").length()).map { item.getJSONArray("history").getString(it) } + item.getString("version")
                    val newNotes = notes.any { it.optString("version") in versions && it.getString("id") in unread.noteIds }
                    OutlinedButton(onClick = { openChapter(chapterKey) }, modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = if (viewed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
                            containerColor = if (viewed) MaterialTheme.colorScheme.surfaceVariant else androidx.compose.ui.graphics.Color.Transparent)) {
                        if (newNotes) Text("● ", color = MaterialTheme.colorScheme.error)
                        val status = when {
                            !item.optBoolean("published") -> " · 草稿"
                            chapterKey in unseenChapterIds -> " · 未看"
                            viewed -> " · 已看"
                            else -> ""
                        }
                        Text("${i + 1}. ${item.getString("title")}$status")
                    }
                }
                if (chapters.isEmpty()) Text("还没有章节，可以开始写第一篇。")
                TextButton(enabled = !busy, onClick = {
                    pendingChange = StudyChange(book, "book", id, "删除整本《${book.getString("title")}》？",
                        "将从当前书房删除 ${chapters.size} 章及各章旧稿、${notes.size} 条留言，并停止关联提醒。外部原件不受影响。")
                }) { Text("删除整本", color = MaterialTheme.colorScheme.error) }
                if (book.getString("section") == "writing") Button(enabled = !busy, onClick = { newChapter = true; editing = true }) { Text("写新章节／短篇") }
                TextButton(enabled = !busy, onClick = { annotation = StudyAnchor(null) }) { Text("写读后感") }
                TextButton(enabled = !busy, onClick = { run { store.userEvent(id, "用户邀请你继续共读或写作") } }) { Text("请 $name 来读／写") }
                val answered = StudyAnnotations.answered(book)
                val failures = studyObjects(book.getJSONArray("events")).filter {
                    StudyAnnotations.needsRecovery(it) && it.optString("note") !in answered
                }
                if (failures.isNotEmpty()) {
                    Text("助手尚未处理完：${failures.last().optString("error")}", color = MaterialTheme.colorScheme.error)
                    TextButton(enabled = !busy, onClick = { run { store.retry(id) } }) { Text("重新提醒助手") }
                }
                val pending = studyObjects(book.getJSONArray("events")).count { it.optString("state") == "pending" }
                if (pending > 0) Text("$pending 条消息等待助手处理")
            }
            "notes" -> {
                StudyReplyControls(store, listOf(book), busy, run, id)
                Text("批注、回复与读后感 · ${notes.size} 条", style = MaterialTheme.typography.titleMedium)
                if (unread.noteIds.isNotEmpty()) {
                    TextButton(enabled = !busy, onClick = {
                        val displayedNoteIds = unread.noteIds
                        run { store.acknowledgeNotes(id, displayedNoteIds) }
                    }) { Text("将这 ${unread.noteIds.size} 条留言标为已读") }
                }
                if (notes.isEmpty()) Text("还没有留言，读到有意思的地方可以划线。")
                StudyAnnotations.threads(notes).groupBy { listOf(it.root.optString("version"), it.root.getInt("start"), it.root.getInt("end"), it.root.getString("quote")) }
                    .forEach { (anchor, threads) -> key(anchor) {
                    val note = threads.first().root
                    Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) {
                        if (note.optString("quote").isNotBlank()) Text("原文：${note.getString("quote")}", style = MaterialTheme.typography.bodySmall)
                        threads.forEach { thread -> StudyThread(thread, name, ::reply, { StudyAnnotations.unread(book, it) }, seen, removeNote) }
                        if (note.isNull("version")) Text("全书读后感", style = MaterialTheme.typography.labelSmall)
                        else if (!note.optBoolean("anchor_deleted"))
                            TextButton(onClick = { locate(note) }) { Text("回到原文这一段") }
                    } }
                } }
            }
            "chapter" -> {
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    FilterChip(!paged, { paged = false; page = 0 }, label = { Text("上下滚动") })
                    FilterChip(paged, { paged = true; page = 0 }, label = { Text("分页阅读") })
                }
                if (brief != null && brief.getJSONArray("history").length() > 0) Row(Modifier.horizontalScroll(rememberScrollState())) {
                    FilterChip(version == currentVersion, { pickVersion(null) }, label = { Text("当前稿") })
                    val history = brief.getJSONArray("history")
                    for (i in 0 until history.length()) FilterChip(version == history.getString(i), { pickVersion(history.getString(i)) }, label = { Text("旧稿 ${i + 1}") })
                }
                chapter?.let { record ->
                    Text(record.getString("title"), style = MaterialTheme.typography.titleLarge)
                    Text(when (record.getString("author")) { "source" -> "导入原文"; "user" -> "你写的"; else -> "$name 写的" }, style = MaterialTheme.typography.labelSmall)
                    Text("长按选中文字可划线留言", style = MaterialTheme.typography.labelSmall)
                    key(version, safePage, paged, jumpSequence) {
                        StudyAnnotatedText(if (paged) body.substring(span.start, span.end) else body, record.getString("version"), notes, size, name,
                            baseOffset = if (paged) span.start else 0, focusStart = target?.start, focusEnd = target?.end, reply = ::reply,
                            unread = { StudyAnnotations.unread(book, it) }, seen = seen, remove = removeNote) { start, end, quote ->
                            annotation = StudyAnchor(record.getString("version"), start, end, quote)
                        }
                    }
                    if (!paged || safePage == pages.lastIndex) StudyPhotos(record.getJSONArray("photos"))
                    if (version == currentVersion) {
                        TextButton(enabled = !busy, onClick = {
                            pendingChange = StudyChange(book, "chapter", record.getString("id"), "删除《${record.getString("title")}》这一章？",
                                "本章各版本将从书中移除，留言保留并标明原章节已删除。外部原件不受影响。")
                        }) { Text("删除本章", color = MaterialTheme.colorScheme.error) }
                    } else if (book.getString("section") == "writing") {
                        TextButton(enabled = !busy, onClick = {
                            pendingChange = StudyChange(book, "restore", record.getString("id"), "恢复这版旧稿？",
                                "将此版复制为当前草稿，保留原版本与批注，不自动发布。", record.getString("version"))
                        }) { Text("恢复为当前草稿") }
                    }
                    Row {
                        TextButton(enabled = !busy, onClick = { run { store.userEvent(id, "用户读完本章", record.getString("version")) } }) { Text("读完，告诉他") }
                        if (book.getString("section") == "writing" && version == currentVersion) TextButton(enabled = !busy, onClick = { newChapter = false; editing = true }) { Text("编辑本章") }
                    }
                }
                if (chapter == null && chapterError == null && loadingError.isEmpty()) CircularProgressIndicator()
            }
        }
    }
    pendingChange?.let { change ->
        AlertDialog(onDismissRequest = { pendingChange = null }, title = { Text(change.title) },
            text = { Text(change.explanation + " 已配对时更改会同步到另一台设备。") },
            dismissButton = { TextButton(onClick = { pendingChange = null }) { Text("取消") } },
            confirmButton = { Button(enabled = !busy, onClick = {
                pendingChange = null
                changeResult = ""
                run {
                    store.changeContent(id, "user", StudyRemoval.revision(change.book), change.kind, change.target, change.version)
                    withContext(Dispatchers.Main) {
                        when (change.kind) {
                            "book" -> { removed(); dismiss() }
                            "chapter" -> {
                                screen = "contents"; chapterId = null; pinnedVersion = null; previousChapter = null
                                target = null; changeResult = "已删除本章"
                            }
                            "restore" -> { pinnedVersion = null; target = null; page = 0; changeResult = "已恢复为当前草稿" }
                            "note" -> changeResult = "已删除这条留言"
                        }
                    }
                }
            }) { Text(if (change.kind == "restore") "确认恢复" else "确认删除") } })
    }
    if (editing) StudyChapterEditor(store, id, if (newChapter) null else chapter, busy, error, run) { editing = false; pinnedVersion = null }
    annotation?.let { anchor -> key(anchor) {
        StudyNoteEditor(store, id, anchor.version, anchor.start, anchor.end, anchor.quote, busy, error, run, replyTo = anchor.replyTo) { annotation = null }
    } }
}

@Composable
private fun StudyChapterEditor(store: StudyStore, book: String, previous: JSONObject?, busy: Boolean, error: String,
                                run: (suspend () -> Unit) -> Unit, dismiss: () -> Unit) {
    var title by rememberSaveable { mutableStateOf(previous?.getString("title").orEmpty()) }
    var text by rememberSaveable { mutableStateOf(previous?.getString("text").orEmpty()) }
    var fiction by rememberSaveable { mutableStateOf(previous?.optBoolean("fiction", true) == true) }
    var photos by remember { mutableStateOf(previous?.getJSONArray("photos")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri -> if (uri != null) run {
        val path = store.addPhoto(uri); withContext(Dispatchers.Main) { photos = photos + path }
    } }
    fun save(publish: Boolean) { run {
        store.write(book, previous?.getString("id"), previous?.getString("version"), title, text, JSONArray(photos), "user", publish, fiction)
        withContext(Dispatchers.Main) { dismiss() }
    } }
    Dialog(onDismissRequest = { if (!busy) dismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        ReadingTheme { Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (previous == null) "写新章节／短篇" else "编辑章节，旧稿与批注会保留", style = MaterialTheme.typography.titleLarge)
                OutlinedTextField(title, { title = it }, enabled = !busy, label = { Text("标题") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(text, { text = it }, enabled = !busy, label = { Text("故事正文") }, minLines = 10, modifier = Modifier.fillMaxWidth())
                Text("每章最多50000字，长篇可以继续加章。", style = MaterialTheme.typography.labelSmall)
                Row {
                    Checkbox(checked = fiction, onCheckedChange = { fiction = it }, enabled = !busy)
                    Text("虚构时间，保留故事纪年。现实日期请写清年份。", style = MaterialTheme.typography.bodySmall)
                }
                TextButton(enabled = !busy && photos.size < 12, onClick = { picker.launch("image/*") }) { Text("放照片") }
                StudyPhotos(JSONArray(photos))
                if (photos.isNotEmpty()) TextButton(onClick = { photos = photos.dropLast(1) }, enabled = !busy) { Text("移除最后一张照片") }
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                val valid = !busy && title.isNotBlank() && (text.isNotBlank() || photos.isNotEmpty()) && text.length <= 50000
                Row { TextButton(onClick = dismiss, enabled = !busy) { Text("取消") }
                    TextButton(onClick = { save(false) }, enabled = valid) { Text("保存草稿") }
                    Button(onClick = { save(true) }, enabled = valid) { Text("写完发布并提醒他") } }
            }
        } }
    }
}
