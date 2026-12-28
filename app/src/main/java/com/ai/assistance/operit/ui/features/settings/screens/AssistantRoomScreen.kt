package com.ai.assistance.operit.ui.features.settings.screens

import com.ai.assistance.operit.ui.theme.inspectRender

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.ai.assistance.operit.core.companion.*
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.core.tasks.TaskBoard
import com.ai.assistance.operit.ui.components.VioBottomActions
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.temporal.ChronoUnit

internal val roomTabs = listOf("房间", "情侣游戏屋", "储物柜", "通知中心", "布置")

// Published shortcuts and the room widgets still open the corresponding study section.
internal fun initialRoomTab(initialTab: String) = when (initialTab) {
    "阅读角", "资料库", "书房", "日记" -> "书房"
    "外观" -> "房间"
    "设置" -> "布置"
    else -> initialTab
}

internal fun returnToRoom(startTab: String, tab: String) =
    (startTab == "房间" && tab != "房间") || (tab == "书房" && startTab != "书房")

internal fun initialStudySection(shortcut: String): String = when (shortcut) {
    "日记" -> "日记"
    "资料库" -> "资料"
    else -> "书架"
}

@Composable
fun AssistantRoomDialog(role: String, chat: String, initialTab: String = "房间", onDismiss: () -> Unit) {
    val context = LocalContext.current
    val room = remember(role) { AssistantRoom(context, role) }
    val scope = rememberCoroutineScope()
    val revision by AssistantRoom.revision.collectAsState()
    var data by remember(role) { mutableStateOf<JSONObject?>(null) }
    var name by remember(role) { mutableStateOf("") }
    val startTab = initialRoomTab(initialTab)
    var tab by rememberSaveable(role, initialTab) { mutableStateOf(startTab) }
    var bookSection by rememberSaveable(role, initialTab) { mutableStateOf(initialStudySection(initialTab)) }
    var bookSearch by rememberSaveable(role, initialTab) { mutableStateOf<String?>(null) }
    val roomScroll = key(role) { rememberScrollState() }
    val bookshelfScroll = key(role, bookSection) { rememberScrollState() }
    val searchScroll = key(role, bookSearch != null) { rememberScrollState() }
    var busy by remember(role) { mutableStateOf(false) }
    var error by remember(role) { mutableStateOf("") }
    var loadError by remember(role) { mutableStateOf<String?>(null) }
    var retry by remember(role) { mutableIntStateOf(0) }
    var advanced by remember(role) { mutableStateOf(initialTab == "外观") }
    LaunchedEffect(role, revision, retry) {
        loadError = null
        try {
            name = CharacterCardManager.getInstance(context).getCharacterCard(role).name
            data = withContext(Dispatchers.IO) { room.read() }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { loadError = failure.message?.takeIf(String::isNotBlank) ?: "房间资料暂时读不到" }
    }
    fun work(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch { try { error = ""; data = withContext(Dispatchers.IO) { action(); room.read() } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message?.takeIf(String::isNotBlank) ?: "这次操作未能完成" }
            finally { busy = false } }
    }
    fun back() {
        if (busy) return
        when {
            tab == "书房" && bookSearch != null -> bookSearch = null
            returnToRoom(startTab, tab) -> tab = "房间"
            else -> onDismiss()
        }
    }
    Dialog(onDismissRequest = { back() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding().padding(horizontal = if (tab == "书房") 0.dp else 16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val title = when {
                        tab == "书房" || name.isBlank() -> tab
                        else -> "$name · $tab"
                    }
                    SpaceHeader(title, { back() }, onDismiss, enabled = !busy)
                }
                if (tab != "书房") Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    roomTabs.forEach { label ->
                        FilterChip(modifier = Modifier.inspectRender("room_tabs", if (label == tab) com.ai.assistance.operit.ui.theme.StudioComponents.color("room_tabs", MaterialTheme.colorScheme.secondaryContainer) else androidx.compose.ui.graphics.Color.Transparent, details = label), shape = com.ai.assistance.operit.ui.theme.StudioComponents.shape("room_tabs", RoundedCornerShape(8.dp)), colors = FilterChipDefaults.filterChipColors(selectedContainerColor = com.ai.assistance.operit.ui.theme.StudioComponents.color("room_tabs", MaterialTheme.colorScheme.secondaryContainer)), selected = label == tab, onClick = { tab = label; error = "" }, label = { Text(label) }, leadingIcon = { Icon(when (label) { "房间" -> Icons.Default.Home; "情侣游戏屋" -> Icons.Default.SportsEsports; else -> Icons.Default.Tune }, null, Modifier.size(18.dp)) })
                    }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                HorizontalDivider()
                key(role, tab) {
                    val scroll = when (tab) {
                        "房间" -> roomScroll
                        "书房" -> if (bookSearch == null) bookshelfScroll else searchScroll
                        else -> rememberScrollState()
                    }
                    Column(Modifier.weight(1f).verticalScroll(scroll).padding(vertical = if (tab == "书房") 0.dp else 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        val roomData = data
                        if (tab in setOf("房间", "布置")) {
                            loadError?.let { failure ->
                                Text("房间资料读取失败 · $failure", color = MaterialTheme.colorScheme.error)
                                TextButton(onClick = { retry++ }) { Text("重新读取房间") }
                            }
                            if (roomData == null && loadError == null) Text("正在读取房间…")
                        }
                        when (tab) {
                            "房间" -> if (roomData != null) RoomHome(room, roomData, revision, {
                                when (it) {
                                    "外观" -> advanced = true
                                    "阅读角", "日记", "资料库" -> { bookSection = initialStudySection(it); tab = "书房" }
                                    else -> tab = it
                                }
                            }, { work(it) })
                            "书房" -> ReadingPanel(role, chat, name, revision, bookSection, { bookSection = it },
                                bookSearch, { bookSearch = it }, { work(it) })
                            "情侣游戏屋" -> key(chat) { GameHousePanel(role, chat, name) }
                            "储物柜", "通知中心" -> CompanionPlayPanel(role, tab)
                            "布置" -> {
                                RoleRulesEntry(role)
                                PersonaWizardEntry()
                                CollectionEntry(role, onDismiss)
                                ExperienceDataEntry()
                                if (roomData != null) RoomOptions(room, roomData, { work(it) })
                            }
                        }
                    }
                    if (tab == "房间" || tab == "书房" || tab == "布置") RoomPageBackToTop(scroll)
                }
            }
        }
    }
    if (advanced) AssistantThemeDialog(role) { advanced = false }
    if (error.isNotBlank()) AlertDialog(onDismissRequest = { error = "" },
        title = { Text("未能完成") }, text = { Text(error) },
        confirmButton = { TextButton(onClick = { error = "" }) { Text("知道了") } })
}

@Composable
internal fun RoomPageBackToTop(scroll: ScrollState, inlineLabel: String? = null) {
    val scope = rememberCoroutineScope()
    val threshold = with(LocalDensity.current) { 160.dp.roundToPx() }
    val showAction by remember(scroll, threshold) { derivedStateOf { scroll.value >= threshold } }
    val goUp: () -> Unit = { scope.launch { scroll.scrollTo(0) } }
    if (inlineLabel == null) VioBottomActions(visible = showAction, onGoUp = goUp)
    else if (showAction) TextButton(onClick = goUp) { Text(inlineLabel) }
}

@Composable
private fun RoomHome(room: AssistantRoom, data: JSONObject, revision: Long, navigate: (String) -> Unit, work: (suspend () -> Unit) -> Unit) {
    val context = LocalContext.current
    var arranging by remember { mutableStateOf(false) }
    var showTasks by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var entries by remember(room.role, retry) { mutableStateOf<Result<List<JSONObject>>?>(null) }
    var tasks by remember(room.role, retry) { mutableStateOf<Result<List<JSONObject>>?>(null) }
    var diaries by remember(room.role, retry) { mutableStateOf<Result<List<JSONObject>>?>(null) }
    var reading by remember(room.role, retry) { mutableStateOf<Result<JSONObject>?>(null) }
    LaunchedEffect(room.role, revision, retry) {
        entries = readRoomPreview { CompanionStore(context).entries("role:${room.role}") }
        tasks = readRoomPreview { TaskBoard(context, "role:${room.role}", false).openPreview() }
        diaries = readRoomPreview { room.diaries() }
        reading = readRoomPreview { ReadingRoom(context, room.role).entryPage("queue") }
    }
    Card(shape = RoundedCornerShape(24.dp)) {
        Box(Modifier.fillMaxWidth().height(200.dp).background(MaterialTheme.colorScheme.primaryContainer)) {
            if (data.optString("cover").isNotBlank()) AsyncImage(data.optString("cover"), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().background(MaterialTheme.colorScheme.surface.copy(alpha = .86f)).padding(18.dp)) {
                Text(data.optString("title", "留在这里的一角"), style = MaterialTheme.typography.headlineSmall)
                Text(data.optString("subtitle", "日记、阅读和想继续的事，都有自己的位置。"))
            }
        }
    }
    FilledTonalButton(onClick = { arranging = !arranging }) { Icon(if (arranging) Icons.Default.Check else Icons.Default.DashboardCustomize, null); Spacer(Modifier.width(6.dp)); Text(if (arranging) "完成布置" else "布置组件") }
    SpaceLinkCard("主题与外观", "调整这位助手的聊天背景、气泡和字体", Icons.Default.Palette, onClick = { navigate("外观") })
    val widgets = RoomPolicy.layout(data)
    for (index in 0 until widgets.length()) {
        val item = widgets.getJSONObject(index)
        val id = item.getString("id")
        fun adjust(change: (JSONArray) -> Unit) {
            val layout = JSONArray(widgets.toString()); change(layout)
            work { room.change(JSONObject().put("widgets", layout), false) }
        }
        if (arranging) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(item.getBoolean("visible"), { selected -> adjust { it.getJSONObject(index).put("visible", selected) } })
                Text(RoomPolicy.widgets.getValue(id), Modifier.weight(1f))
                IconButton(enabled = index > 0, onClick = { adjust { val previous = it.get(index - 1); it.put(index - 1, it.get(index)); it.put(index, previous) } }) { Icon(Icons.Default.KeyboardArrowUp, "上移组件") }
                IconButton(enabled = index < widgets.length() - 1, onClick = { adjust { val next = it.get(index + 1); it.put(index + 1, it.get(index)); it.put(index, next) } }) { Icon(Icons.Default.KeyboardArrowDown, "下移组件") }
                TextButton(onClick = { adjust { it.getJSONObject(index).put("size", item.getInt("size") % 3 + 1) } }) { Text(listOf("小", "中", "大")[item.getInt("size") - 1]) }
            }
        }
        if (item.getBoolean("visible")) key(id) { OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(RoomPolicy.widgets.getValue(id), style = MaterialTheme.typography.titleMedium)
                val count = item.getInt("size") * 2
                val previewScroll = rememberScrollState()
                Column(Modifier.fillMaxWidth().heightIn(max = (70 * item.getInt("size")).dp).verticalScroll(previewScroll),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    when (id) {
                        "diary" -> RoomPreview(diaries, { retry++ }) { rows ->
                            if (rows.isEmpty()) Text("还没有日记。想写的时候再留下。")
                            rows.take(count).forEach { Text("${it.optString("date")} · ${it.optString("title")}", maxLines = 2) }
                        }
                        "todo" -> RoomPreview(tasks, { retry++ }) { rows ->
                            if (rows.isEmpty()) Text("暂时没有未完成的打算")
                            rows.take(count).forEach { Text(it.optString("title"), maxLines = 2) }
                        }
                        "reading" -> RoomPreview(reading, { retry++ }) { page ->
                            Text("${page.getLong("total")} 条待读")
                            jsonRows(page.getJSONArray("items")).take(count).forEach { Text(it.optString("title"), maxLines = 2) }
                        }
                        "collection" -> RoomPreview(entries, { retry++ }) { rows ->
                            if (rows.isEmpty()) Text("收藏的资料会在这里出现")
                            rows.sortedByDescending { it.optLong("updated") }.take(count).forEach { Text(it.optString("title"), maxLines = 2) }
                        }
                        "dates" -> {
                            val dates = jsonRows(data.optJSONArray("dates"))
                            if (dates.isEmpty()) Text("可以在「布置」里留下值得记住的日期")
                            dates.forEach { date ->
                                val days = ChronoUnit.DAYS.between(LocalDate.parse(date.getString("date")), LocalDate.now())
                                Text("${date.getString("title")} · ${date.getString("date")} · ${if (days >= 0) "已经${days}天" else "还有${-days}天"}")
                            }
                        }
                    }
                }
                when (id) {
                    "diary" -> FilledTonalButton(onClick = { navigate("日记") }) { Text("在书房打开日记") }
                    "todo" -> FilledTonalButton(onClick = { showTasks = true }) { Text("打开私人打算") }
                    "reading" -> FilledTonalButton(onClick = { navigate("阅读角") }) { Text("打开书架") }
                    "collection" -> FilledTonalButton(onClick = { navigate("资料库") }) { Text("在书房查看资料") }
                    "dates" -> RoomPageBackToTop(previewScroll, inlineLabel = "回到纪念日顶部")
                }
            }
        } }
    }
    if (showTasks) Dialog(onDismissRequest = { showTasks = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding().padding(horizontal = 16.dp)) {
                val tasksScroll = rememberScrollState()
                SpaceHeader("私人打算", { showTasks = false })
                Column(Modifier.weight(1f).verticalScroll(tasksScroll), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    CompanionTodoPanel(CompanionStore(context), "role:${room.role}")
                }
                RoomPageBackToTop(tasksScroll)
            }
        }
    }
}

private suspend fun <T> readRoomPreview(read: () -> T): Result<T> =
    try { Result.success(withContext(Dispatchers.IO) { read() }) }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (failure: Exception) { Result.failure(failure) }

@Composable
private fun <T> RoomPreview(result: Result<T>?, retry: () -> Unit, content: @Composable (T) -> Unit) {
    when {
        result == null -> Text("正在读取…")
        result.isFailure -> {
            val detail = result.exceptionOrNull()?.message?.takeIf(String::isNotBlank)
            Text(listOfNotNull("这里暂时读不到", detail).joinToString(" · "), color = MaterialTheme.colorScheme.error)
            TextButton(onClick = retry) { Text("重试读取") }
        }
        else -> content(result.getOrThrow())
    }
}

@Composable
private fun RoomOptions(room: AssistantRoom, data: JSONObject, work: (suspend () -> Unit) -> Unit) {
    val context = LocalContext.current
    var title by remember(data.toString()) { mutableStateOf(data.optString("title")) }
    var subtitle by remember(data.toString()) { mutableStateOf(data.optString("subtitle")) }
    var dateTitle by remember { mutableStateOf("") }; var date by remember { mutableStateOf(LocalDate.now().toString()) }
    var alias by remember { mutableStateOf("") }; var canonical by remember { mutableStateOf("") }
    var aliases by remember { mutableStateOf(JSONObject()) }
    LaunchedEffect(data.toString()) { aliases = room.aliases() }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) work {
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        room.change(JSONObject().put("cover", uri.toString()), false)
    } }
    OutlinedTextField(title, { title = it }, label = { Text("房间名字") }, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(subtitle, { subtitle = it }, label = { Text("房间寄语") }, modifier = Modifier.fillMaxWidth())
    Row { Button(onClick = { work { room.change(JSONObject().put("title", title).put("subtitle", subtitle), false) } }) { Text("保存") }
        TextButton(onClick = { picker.launch(arrayOf("image/*")) }) { Text("选择封面") }
        TextButton(onClick = { work { room.change(JSONObject().put("cover", ""), false) } }) { Text("清除封面") } }
    HorizontalDivider()
    fun locks() = RoomPolicy.fields.keys.filter { RoomPolicy.locked(data, it) }.toSet()
    RoomSwitch("允许助手自己布置", data.optBoolean("ai_decorate")) { enabled -> work { room.grants(enabled, data.optBoolean("ai_diary"), locks()) } }
    RoomSwitch("允许助手自主写日记", data.optBoolean("ai_diary")) { enabled -> work { room.grants(data.optBoolean("ai_decorate"), enabled, locks()) } }
    Text("两个开关默认关闭，分别属于当前助手。日记可在聊天或已有唤醒时写下，不为写日记额外启动定时轮询。")
    Text("锁定后，助手不能改这一项；你仍可自己调整。")
    RoomPolicy.fields.forEach { (field, label) -> RoomSwitch("锁定$label", RoomPolicy.locked(data, field)) { enabled ->
        work { room.grants(data.optBoolean("ai_decorate"), data.optBoolean("ai_diary"), if (enabled) locks() + field else locks() - field) }
    } }
    TextButton(onClick = { work { room.restore() } }) { Text("还原上一次房间与外观调整") }
    HorizontalDivider()
    Text("纪念日", style = MaterialTheme.typography.titleMedium)
    val dates = data.optJSONArray("dates") ?: JSONArray()
    for (i in 0 until dates.length()) { val item = dates.getJSONObject(i)
        Row { Text("${item.getString("date")} · ${item.getString("title")}", Modifier.weight(1f)); TextButton(onClick = { work { val updated = JSONArray(dates.toString()); updated.remove(i); room.change(JSONObject().put("dates", updated), false) } }) { Text("移除") } }
    }
    OutlinedTextField(dateTitle, { dateTitle = it }, label = { Text("纪念什么") })
    OutlinedTextField(date, { date = it }, label = { Text("日期 YYYY-MM-DD") })
    Button(onClick = { work { LocalDate.parse(date); room.change(JSONObject().put("dates", JSONArray(dates.toString()).put(JSONObject().put("title", dateTitle).put("date", date))), false) } }) { Text("添加纪念日") }
    HorizontalDivider()
    Text("称呼对应表", style = MaterialTheme.typography.titleMedium)
    Text("帮助记忆检索认出昵称，不改变原文。只记录你已确认的对应关系。")
    aliases.keys().forEach { key -> Row { Text("$key → ${aliases.getString(key)}", Modifier.weight(1f)); TextButton(onClick = { work { room.saveAlias(key, null); aliases = room.aliases() } }) { Text("移除") } } }
    OutlinedTextField(alias, { alias = it }, label = { Text("昵称 / 别名") })
    OutlinedTextField(canonical, { canonical = it }, label = { Text("完整称呼") })
    Button(onClick = { work { room.saveAlias(alias, canonical); aliases = room.aliases() } }) { Text("保存对应关系") }
}

@Composable
internal fun RoomSwitch(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { Text(label, Modifier.weight(1f)); Switch(checked, change) }
}
