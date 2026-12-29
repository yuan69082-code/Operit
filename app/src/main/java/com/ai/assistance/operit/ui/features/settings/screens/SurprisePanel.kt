package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.ai.assistance.operit.core.companion.SurpriseMedia
import com.ai.assistance.operit.core.companion.SurpriseSide
import com.ai.assistance.operit.core.companion.SurpriseStore
import kotlinx.coroutines.*
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private const val PAGE_SIZE = 10
private val folders = linkedMapOf("all" to "全部", "pending" to "待拆或参与", "inbox" to "收到", "sent" to "寄出", "collected" to "典藏", "draft" to "草稿")
internal val surpriseKinds = linkedMapOf("letter" to "信件", "capsule" to "时间胶囊", "question" to "双人盲答", "egg" to "彩蛋", "draft" to "草稿")
internal val surprisePaper = linkedMapOf(
    "cream" to ("暖白" to Color(0xFFFFF6E5)),
    "mint" to ("薄荷" to Color(0xFFE2F3EC)),
    "rose" to ("浅玫瑰" to Color(0xFFFFEBEF)),
)
private val stamp = DateTimeFormatter.ofPattern("yyyy年M月d日 HH:mm")
private fun date(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(stamp)

private fun JSONObject.kindName() = surpriseKinds.getValue(getString("kind"))
private fun JSONObject.direction() = when {
    getString("kind") == "draft" -> "仅自己可见"
    getBoolean("self") -> "给未来的自己"
    getBoolean("own") -> "我寄出的"
    else -> "对方寄来的"
}

private fun JSONObject.progressLabel(): String {
    val sent = getBoolean("own") && !getBoolean("self")
    return when (getString("state")) {
        "draft" -> "继续写或转成惊喜"
        "sent" -> "已寄出"
        "waiting" -> if (getBoolean("can_contribute")) "等你回答" else "等对方回答"
        "ready" -> "可以拆开了"
        "opened" -> if (sent && getString("kind") in listOf("letter", "egg")) "对方已拆开" else "已拆开"
        "locked" -> when {
            getString("kind") == "egg" -> "等约定发生"
            optBoolean("secret") -> "秘密投递中"
            getBoolean("can_contribute") -> "封存中 · 可以再放一份"
            else -> "封存中"
        }
        else -> error("未知的投递状态")
    }
}

private fun JSONObject.timing(): String {
    if (optLong("at") > 0L) return "约定时间  ${date(getLong("at"))}"
    return when (optString("trigger")) {
        "wake" -> "触发条件 · 助手醒来"
        "chapter" -> "读到《${getString("key")}》"
        "milestone" -> "达成「${getString("key")}」"
        else -> "写于  ${date(getLong("created_at"))}"
    }
}

private fun failureText(failure: Exception): String = when (failure) {
    is IllegalArgumentException, is IllegalStateException -> "操作未完成。 ${failure.message.orEmpty()}"
    else -> "暂时无法读写信箱，请检查手机存储空间后重试。"
}

@Composable
internal fun SurprisePanel(role: String) {
    // A character change must dispose every detail, picker, edited field and outstanding read.
    key(role) {
        if (role.isBlank()) Text("请先选择一位助手。")
        else Mailbox(role)
    }
}

@Composable
private fun Mailbox(role: String) {
    val context = LocalContext.current.applicationContext
    val vault = remember { lazy { SurpriseStore(context) } }
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var folder by remember { mutableStateOf("all") }
    var offset by remember { mutableIntStateOf(0) }
    var page by remember { mutableStateOf<JSONObject?>(null) }
    var itemId by remember { mutableStateOf<String?>(null) }
    var item by remember { mutableStateOf<JSONObject?>(null) }
    var editor by remember { mutableStateOf<SurpriseEdit?>(null) }
    var milestone by remember { mutableStateOf(false) }
    var help by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var readError by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    var revision by remember { mutableIntStateOf(0) }

    fun select(id: String?) {
        itemId = id
        item = null
        error = ""
        readError = ""
        notice = ""
    }
    fun browse(box: String, start: Int = 0) {
        select(null)
        folder = box
        offset = start
        page = null
        revision++
    }
    fun edit(mode: SurpriseEdit?) {
        error = ""
        notice = ""
        editor = mode
    }
    fun discardTemporary(id: String) {
        if (busy) return
        scope.launch {
            try {
                withContext(Dispatchers.IO) { SurpriseMedia(context, role).discard(id) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "未能清理临时附件。"
            }
        }
    }
    fun perform(action: String, params: JSONObject, done: (JSONObject) -> Unit) {
        if (busy) return
        busy = true
        error = ""
        notice = ""
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    if (action == "milestone") {
                        vault.value.signal(role, SurpriseSide.USER, "milestone", params.getString("key"))
                        JSONObject()
                    } else vault.value.execute(role, SurpriseSide.USER, action, params)
                }
                done(result)
                revision++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failureText(failure)
            } finally {
                busy = false
            }
        }
    }

    // Only explicit open can reveal an item. While visible, poll the current page OR detail.
    val paused = busy || editor != null || milestone || help
    LaunchedEffect(lifecycle, folder, offset, itemId, revision, paused) {
        if (paused) return@LaunchedEffect
        val id = itemId
        val query = if (id == null) JSONObject().put("folder", folder).put("limit", PAGE_SIZE).put("offset", offset)
            else JSONObject().put("id", id)
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                val start = System.currentTimeMillis()
                var wait = 10_000L
                fun due(at: Long) {
                    if (at > start) wait = minOf(wait, (at - System.currentTimeMillis()).coerceAtLeast(100L))
                }
                try {
                    val data = withContext(Dispatchers.IO) {
                        vault.value.execute(role, SurpriseSide.USER, if (id == null) "list" else "get", query)
                    }
                    if (id == null) {
                        val rows = data.getJSONArray("items")
                        page = data
                        for (i in 0 until rows.length()) due(rows.getJSONObject(i).optLong("at"))
                    } else {
                        item = data
                        due(data.optLong("at"))
                    }
                    readError = ""
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    readError = failureText(failure)
                    if (id != null) item = null
                }
                delay(wait)
            }
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { edit(SurpriseEdit.New) }) {
                Icon(Icons.Default.Edit, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("准备惊喜")
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { milestone = true; error = "" }) { Text("达成约定") }
            IconButton(onClick = { help = true }) { Icon(Icons.Default.HelpOutline, "玩法与隐私") }
        }
        SurpriseChoices(folders, folder) { browse(it) }
        if (itemId == null && editor == null && !milestone) {
            SurpriseFeedback(false, error, notice)
            if (readError.isNotBlank()) {
                SurpriseFeedback(false, readError)
                TextButton(onClick = { revision++ }) { Text("重新读取") }
            } else if (page == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        page?.let { data ->
            val rows = data.getJSONArray("items")
            if (rows.length() == 0) {
                SpaceSectionTitle(
                    when (folder) {
                        "pending" -> "暂时没有等你拆开或参与的惊喜"
                        "inbox" -> "还没有收到惊喜"
                        "sent" -> "还没有寄出的惊喜"
                        "draft" -> "还没有草稿"
                        else -> "给以后留一点惊喜"
                    },
                    when (folder) {
                        "draft" -> "点「准备惊喜」，选择「草稿」。写到一半的信也能先存起来。"
                        "pending" -> "还没到时间的信，可以在「收到」里看信封。"
                        else -> "写一封信，埋一颗时间胶囊，或和对方各自写下同一道题的答案。"
                    }
                )
                TextButton(onClick = { help = true }) { Text("看看怎么玩") }
            }
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val title = row.optString("title")
                SpaceLinkCard(
                    title = if (title.isBlank()) row.kindName() else title.take(60),
                    description = if (title.isBlank()) row.direction() + " · " + row.timing()
                        else listOf(row.direction(), row.kindName(), row.timing()).joinToString(" · "),
                    icon = when (row.getString("kind")) {
                        "draft" -> Icons.Default.EditNote
                        "capsule" -> Icons.Default.HourglassEmpty
                        "question" -> Icons.Default.QuestionAnswer
                        "egg" -> Icons.Default.CardGiftcard
                        else -> Icons.Default.MailOutline
                    },
                    status = row.progressLabel(),
                    onClick = { select(row.getString("id")) },
                )
            }
            val next = data.optInt("next_offset", -1)
            if (offset > 0 || next > offset) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                TextButton(enabled = offset > 0, onClick = { browse(folder, offset - PAGE_SIZE) }) { Text("上一页") }
                Text("第 ${offset / PAGE_SIZE + 1} 页")
                TextButton(enabled = next > offset, onClick = { browse(folder, next) }) { Text("下一页") }
            }
        }
    }
    if (help) MailGuide { help = false }
    if (milestone) MilestoneDialog(busy, error, onDismiss = { milestone = false; error = "" }) { key ->
        perform("milestone", JSONObject().put("key", key)) {
            milestone = false
            browse("pending")
            notice = "已标记达成。如果对方为这个约定藏了彩蛋，现在就能拆开了。"
        }
    }
    val mode = editor
    val id = itemId
    if (mode != null) {
        val source = remember(mode) { item }
        SurpriseEditor(role, mode, source, busy, error, ::discardTemporary, onDismiss = { edit(null) }) { action, params ->
            perform(action, params) {
                edit(null)
                if (action == "contribute") {
                    item = null
                    notice = if (source?.optString("kind") == "question") "答案已提交。两份答案都封好了。"
                        else "已放入胶囊，等到约定的时间再拆开。"
                } else {
                    val draft = params.optString("kind") == "draft" || action == "edit"
                    browse(when { draft -> "draft"; params.optBoolean("self") -> "inbox"; else -> "sent" })
                    notice = when {
                        draft -> "已存入草稿，只有你能看到。"
                        params.optBoolean("self") -> "已封好，到约定时间再来拆开。"
                        params.optString("kind") == "egg" -> "彩蛋藏好了。"
                        params.optBoolean("secret") -> "已安排秘密投递，到点对方才会看到信封。"
                        else -> "已寄出。"
                    }
                }
            }
        }
    } else if (id != null) key(id) {
        SurpriseDialog(item?.kindName().orEmpty(), busy, { select(null) }) {
            SurpriseFeedback(busy, error, notice)
            if (readError.isNotBlank()) {
                SurpriseFeedback(false, readError)
                TextButton(onClick = { revision++ }) { Text("重新读取") }
            } else if (item == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            item?.let { current ->
                val params = JSONObject().put("id", id)
                LetterDetail(role, current, busy, ::edit, ::select,
                    onDisposition = { action, version ->
                        perform(action, params.put("expected_version", version)) { receipt ->
                            if (receipt.optBoolean("deleted") || receipt.optBoolean("discarded")) {
                                browse(folder)
                                notice = if (receipt.optBoolean("deleted")) "已删除这封寄信。" else "已丢弃这封来信。"
                            } else {
                                item = null
                                notice = if (receipt.optBoolean("collected")) "已典藏。" else "已取消典藏。"
                            }
                        }
                    },
                    onOpen = { perform("open", params) { item = it } },
                    onCancel = { perform("cancel", params) {
                        browse(folder)
                        notice = if (current.getString("kind") == "draft") "草稿已丢弃。" else "已撤回。"
                    } })
            }
        }
    }
}

@Composable
internal fun SurpriseFeedback(busy: Boolean, error: String, notice: String = "") {
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
    if (notice.isNotBlank()) Text(notice, color = MaterialTheme.colorScheme.primary)
}

@Composable
internal fun SurpriseDialog(
    title: String, busy: Boolean, onDismiss: () -> Unit,
    footer: @Composable ColumnScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(onDismissRequest = { if (!busy) onDismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding().padding(horizontal = 16.dp)) {
                SpaceHeader(title, onDismiss, enabled = !busy)
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
                footer()
            }
        }
    }
}

@Composable
private fun LetterDetail(
    role: String, entry: JSONObject, busy: Boolean, edit: (SurpriseEdit) -> Unit, select: (String) -> Unit,
    onOpen: () -> Unit, onCancel: () -> Unit, onDisposition: (String, String) -> Unit,
) {
    var cancel by remember { mutableStateOf(false) }
    val kind = entry.getString("kind")
    val draft = kind == "draft"
    val own = entry.getBoolean("own")
    val title = entry.optString("title")
    Text(entry.direction() + " · " + entry.progressLabel(), color = MaterialTheme.colorScheme.primary)
    Text(entry.timing(), style = MaterialTheme.typography.bodySmall)
    if (title.isNotBlank()) Text(title, style = MaterialTheme.typography.headlineSmall)
    if (entry.getBoolean("can_open")) {
        Button(onClick = onOpen, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text(if (kind == "question") "拆开两份答案" else "拆开")
        }
    } else if (entry.getString("state") == "locked" && !own) {
        Text("等约定的时间到了，再来这里拆开。", style = MaterialTheme.typography.bodyMedium)
    }
    if (entry.getBoolean("can_contribute")) {
        val answering = kind == "question"
        Text(when {
            answering -> "先写下自己的答案。提交后不能修改，双方都答完才能拆开。"
            entry.getBoolean("self") -> "到点前还可以再放。已经封好的内容要等到约定时间才能看。"
            else -> "到点前可以多放几份。拆开前，只能看到自己放的内容。"
        })
        FilledTonalButton(enabled = !busy, onClick = { edit(SurpriseEdit.Add) }) {
            Text(if (answering) "写下我的答案" else "放一份进胶囊")
        }
    }
    if (draft) {
        Button(enabled = !busy, onClick = { edit(SurpriseEdit.Draft) }) { Text("继续写或转成惊喜") }
    }
    if (entry.has("body") || entry.has("media")) {
        Paper(role, entry, if (own) "我写的" else "对方写的")
    }
    entry.optJSONArray("parts")?.let { parts ->
        for (i in 0 until parts.length()) {
            val part = parts.getJSONObject(i)
            Paper(role, part, if (part.getBoolean("mine")) "我写的" else "对方写的")
        }
    }
    if (!own && entry.getString("state") == "opened") {
        Button(enabled = !busy, onClick = { edit(SurpriseEdit.Reply) }) { Text("写回信") }
    }
    val parent = entry.optString("reply_to")
    if (parent.isNotBlank()) TextButton(enabled = !busy, onClick = { select(parent) }) { Text("查看原件") }
    if (entry.optBoolean("reply_unavailable")) Text("原信已删除或不可用。")
    if (kind == "letter") LetterActions(entry, busy, onDisposition)
    if (entry.getBoolean("can_cancel")) {
        val action = if (draft) "丢弃草稿" else "撤回"
        TextButton(enabled = !busy, onClick = { cancel = true }) { Text(action, color = MaterialTheme.colorScheme.error) }
        if (cancel) AlertDialog(
            onDismissRequest = { cancel = false },
            title = { Text("确定要${action}吗？") },
            text = { Text(if (draft) "丢弃后无法找回这份草稿。" else "撤回后，这份惊喜会从信箱中移除。") },
            confirmButton = { TextButton(onClick = { cancel = false; onCancel() }) { Text(action) } },
            dismissButton = { TextButton(onClick = { cancel = false }) { Text("保留") } },
        )
    }
}

@Composable
private fun LetterActions(entry: JSONObject, busy: Boolean, submit: (String, String) -> Unit) {
    val version = entry.getString("expected_version")
    var pending by remember(entry.getString("id"), version) { mutableStateOf<String?>(null) }
    val collected = entry.optBoolean("collected")
    if (collected && entry.getBoolean("own")) Text("收信人已典藏，不能删除。")
    if (entry.optBoolean("can_collect")) {
        FilledTonalButton(enabled = !busy, onClick = { submit("collect", version) }) { Text("典藏这封信") }
    }
    val actions = mapOf("uncollect" to "取消典藏", "discard" to "丢弃来信", "delete" to "删除寄信")
    for ((action, label) in actions) {
        if (entry.optBoolean("can_$action")) {
            TextButton(enabled = !busy, onClick = { pending = action }) { Text(label) }
        }
    }
    pending?.let { action ->
        val label = actions.getValue(action)
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("确定要${label}吗？") },
            text = {
                Text(when (action) {
                    "uncollect" -> "信件仍在收件箱中。取消典藏后，寄件人可以删除它。"
                    "discard" -> (if (collected) "同时取消典藏。" else "") + "只从你的收件箱移除，不影响寄件人的副本。"
                    else -> if (entry.getBoolean("self")) "将删除这封给自己的信。" else "双方都会失去这封信。收信人已典藏的信件会保留。"
                })
            },
            confirmButton = { TextButton(enabled = !busy, onClick = { pending = null; submit(action, version) }) { Text(label) } },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("返回") } }
        )
    }
}

@Composable
private fun Paper(role: String, data: JSONObject, author: String) {
    val paper = surprisePaper.getValue(data.optString("stationery", "cream")).second
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = paper, contentColor = Color(0xFF423630)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(author, style = MaterialTheme.typography.labelLarge)
            HorizontalDivider(color = Color(0x33423630))
            if (data.optString("body").isNotBlank()) {
                SelectionContainer { Text(data.getString("body"), fontSize = 18.sp, lineHeight = 30.sp) }
            }
            if (data.optString("signature").isNotBlank()) {
                Text(data.getString("signature"), Modifier.fillMaxWidth(), fontFamily = ReadingHandwriting,
                    textAlign = TextAlign.End, fontSize = 25.sp)
            }
        }
    }
    if (data.optString("media").isNotBlank()) SurpriseAttachment(role, data.getString("media"), null)
}

@Composable
private fun MilestoneDialog(busy: Boolean, error: String, onDismiss: () -> Unit, submit: (String) -> Unit) {
    var key by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("达成约定") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("完成一件约好的事后，填入你们约定的名字。名字要完全一致，所有给你的同名彩蛋都会出现。")
                OutlinedTextField(key, { key = it }, enabled = !busy, label = { Text("约定名称") },
                    placeholder = { Text("例如，一起读完第一本书") }, singleLine = true, isError = key.length > 240)
                if (key.length > 240) Text("名称最多 240 字。")
                SurpriseFeedback(busy, error)
            }
        },
        confirmButton = { TextButton(enabled = !busy && key.isNotBlank() && key.length <= 240,
            onClick = { submit(key.trim()) }) { Text("我完成了") } },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun MailGuide(onDismiss: () -> Unit) {
    SurpriseDialog("玩法与隐私", false, onDismiss) {
        SpaceSectionTitle("先选好收信人", "从「生活」进入「藏着的心意」，选择一位助手。看顶部的本机工具总开关和信箱工具。两项都开后，从下一轮私聊起可使用信箱。两台手机各自授权，开通总开关也会启用这位助手已选的其他工具。换一位助手，就会切换到另一个信箱。")
        SpaceSectionTitle("找一找新惊喜", "点「待拆或参与」，找能拆的信和等你参与的盲答、胶囊。点卡片只看信封，点「拆开」后才显示对方写的内容。寄给自己的信和胶囊也在「收到」里。")
        SpaceSectionTitle("写信与回信", "点「准备惊喜」，写上想说的话。可以选择信纸、署名或加附件。立即寄出的信可以马上拆。定时信先让对方看到封好的信，秘密投递连信封也要到点才出现。拆开来信后，点「写回信」就能关联原件。")
        SpaceSectionTitle("时间胶囊", "选「一起放」，定好时间，放入第一份内容。对方可以在「收到」里打开胶囊详情，再放入自己的内容。到点前双方都能追加，到点后即使只有一份也能拆。选「给自己」则只留给将来的你。")
        SpaceSectionTitle("双人盲答", "发起人写下问题和自己的答案，对方只能先看问题。双方各答一次，交卷后不能改。两边都答完，也到了设定的时间，才可以各自拆开看两份答案。")
        SpaceSectionTitle("藏彩蛋", "选「醒来」等助手下次实际醒来。选「读到章节」就填书房里的完整章节标题。选「达成约定」就填你们商量好的名称。收礼的一方读到对应章节或标记达成时，彩蛋才出现。你完成约定后，点信箱顶部的「达成约定」，输入同名文字。")
        SpaceSectionTitle("图片、声音和手绘", "每份内容可附一张图、一段音频或一幅手绘。点「画一幅」在画板上拖动手指，画错了可撤销一笔。收到图片时点一下看大图，音频点一下播放。请在正文里也写下重要信息，助手能否看图、听音频取决于使用的模型。")
        SpaceSectionTitle("草稿与撤回", "草稿只有自己能看。点进草稿可修改、丢弃，或改选一种惊喜后寄出。存草稿只保留内容、信纸、署名和附件，再寄时重新安排时间或条件。详情里出现「撤回」时才可撤回。")
        SpaceSectionTitle("时间与提醒", "按手机时区计时。寄给助手的内容一旦可见，会随下一轮私聊提醒；允许后台运行时，也可在空闲时单独唤醒，可能消耗一次模型调用。定时信先提醒有信，到点再提醒可拆。秘密信和彩蛋只在条件满足后提醒。提醒不含正文，助手自行决定要不要拆开或回复。")
        SpaceSectionTitle("谁能看见", "信箱按角色分开。封存限制的是通过信箱读取内容。写在聊天里的文字不受此限制。助手读取已拆开的内容时，内容可能发送给所用的模型服务。请留意共用设备上的隐私。")
    }
}
