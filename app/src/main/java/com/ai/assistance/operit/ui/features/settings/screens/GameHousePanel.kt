package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.ai.assistance.operit.core.companion.games.GameHouse
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject

/** A live shortcut, never an ordinary chat message. Opening a chat does not
 * start a game observer or create extra model turns. */
@Composable
internal fun GameHouseStrip(role: String, chat: String, open: () -> Unit) {
    val context = LocalContext.current
    val house = remember(context) { GameHouse(context) }
    val revision by GameHouse.revision.collectAsState()
    var label by remember(role, chat) { mutableStateOf("") }
    LaunchedEffect(role, chat, revision) {
        try {
            val view = house.view(role, chat)
            label = if (view.optString("status") in setOf("invited", "playing", "paused"))
                "${view.optString("title")} · ${gameStatus(view)}" else ""
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            label = ""
            AppLogger.w("GameHouseStrip", "Game summary unavailable", e)
        }
    }
    if (label.isNotEmpty()) Surface(onClick = open, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(18.dp)) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Default.SportsEsports, null, Modifier.size(20.dp))
            Text(label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelLarge)
            Text("进入", style = MaterialTheme.typography.labelLarge)
        }
    }
}

internal fun gameStatus(view: JSONObject): String = when (view.optString("status")) {
    "invited" -> if (view.optInt("creator") == 0) "等待对方接受邀请" else "收到对局邀请"
    "playing" -> when {
        view.optInt("undoBy", -1) >= 0 -> "悔棋申请中"
        view.optInt("drawBy", -1) >= 0 -> "求和中"
        view.optBoolean("busy") -> "对方正在思考"
        view.optBoolean("canAct") -> "轮到你了"
        else -> "轮到对方"
    }
    "paused" -> "已暂停"
    "ended" -> view.optString("result").ifBlank { "本局已结束" }
    else -> "等待开局"
}

internal class GameSession(
    val house: GameHouse,
    val role: String,
    val chat: String,
    private val scope: CoroutineScope
) {
    var view by mutableStateOf<JSONObject?>(null)
        private set
    var writing by mutableStateOf(false)
        private set
    var error by mutableStateOf("")
    var reload by mutableIntStateOf(0)
    var connectionError by mutableStateOf("")
    var observation by mutableIntStateOf(0)
    private var changes = 0

    suspend fun read() {
        val started = changes
        try {
            val current = house.view(role, chat)
            if (started == changes) view = current
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            if (started == changes) error = e.message ?: "未能读取对局。"
        }
    }

    // Always send the revision displayed when the button was composed. A late
    // click must not spend a turn on a different hand or a new invitation.
    fun send(shown: JSONObject, action: String, value: String = "", success: () -> Unit = {}) {
        if (writing) return
        writing = true
        error = ""
        changes++
        scope.launch {
            try {
                val result = house.act(role, chat, action, value, shown.getLong("revision"))
                changes++
                view = result
                success()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                error = e.message ?: "这一步未完成，请核对对局记录。"
            } finally {
                writing = false
                reload++
            }
        }
    }
}

@Composable
internal fun GameHousePanel(role: String, chat: String, name: String) {
    var coupons by rememberSaveable(role, chat) { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(!coupons, { coupons = false }, { Text("双人游戏") },
            leadingIcon = { Icon(Icons.Default.SportsEsports, null, Modifier.size(18.dp)) })
        FilterChip(coupons, { coupons = true }, { Text("恋爱券铺") },
            leadingIcon = { Icon(Icons.Default.LocalActivity, null, Modifier.size(18.dp)) })
    }
    if (coupons) {
        CompanionPlayPanel(role, "情侣游戏屋")
        return
    }
    if (chat.isBlank()) {
        Text("请从这位助手的私聊打开「＋ → 游戏屋」，再一起开局。")
        return
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val session = remember(role, chat, context) { GameSession(GameHouse(context), role, chat, scope) }
    val revision by GameHouse.revision.collectAsState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(session, revision, session.reload) { session.read() }
    LaunchedEffect(session, lifecycle, session.observation) {
        try {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { session.house.observe(role, chat) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            session.connectionError = e.message ?: "未能连接对局。"
        }
    }
    val view = session.view
    GameConnectionNotice(session)
    if (session.error.isNotBlank()) {
        Text(session.error, color = MaterialTheme.colorScheme.error)
        TextButton(onClick = { session.error = ""; session.reload++ }) { Text("重新读取") }
    }
    if (view == null) {
        if (session.error.isBlank()) LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    val status = view.getString("status")
    val opponent = name.ifBlank { "对方" }
    var archive by rememberSaveable { mutableStateOf(false) }
    var timer by remember { mutableStateOf<JSONObject?>(null) }
    var pick by remember { mutableStateOf<String?>(null) }
    var atTable by rememberSaveable { mutableStateOf(status != "idle") }
    if (session.writing) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (status != "idle") {
        Card(onClick = { atTable = true }, modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
            shape = RoundedCornerShape(22.dp)) {
            Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(view.getString("title"), style = MaterialTheme.typography.titleLarge)
                    Text(gameStatus(view), style = MaterialTheme.typography.bodyMedium)
                }
                Text("回到桌边")
                Icon(Icons.Default.ChevronRight, null)
            }
        }
        if (atTable) key(view.getString("id")) {
            GameTable(session, view, opponent, close = { atTable = false })
        }
        if (status == "ended") TextButton(onClick = { session.send(view, "dismiss") }, enabled = !session.writing) {
            Text("保留存档，选其他游戏")
        }
    } else {
        val categories = remember { GameHouse.catalog.keys.groupBy { GameHouse.category(it) } }
        var section by rememberSaveable { mutableStateOf(categories.keys.first()) }
        Text("和${opponent}玩一局", style = MaterialTheme.typography.headlineSmall)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            categories.keys.forEach { category ->
                FilterChip(section == category, { section = category }, { Text(category) })
            }
        }
        categories.getValue(section).chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                pair.forEach { kind ->
                    Card(onClick = { pick = kind }, modifier = Modifier.weight(1f), enabled = !session.writing,
                        shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = .66f),
                            contentColor = MaterialTheme.colorScheme.onSurface)) {
                        Row(Modifier.fillMaxWidth().heightIn(min = 76.dp).padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(when (kind) {
                                "chess", "xiangqi", "jungle", "halma", "go", "gomoku", "reversi" -> Icons.Default.GridView
                                "mahjong", "landlord", "runfast", "climb", "bluff", "oldmaid" -> Icons.Default.Style
                                "soup", "case", "mystery", "escape", "questions", "who" -> Icons.Default.Search
                                "truth", "know", "sync" -> Icons.Default.FavoriteBorder
                                else -> Icons.Default.SportsEsports
                            }, null, tint = MaterialTheme.colorScheme.primary)
                            Text(GameHouse.catalog.getValue(kind), style = MaterialTheme.typography.titleSmall)
                        }
                    }
                }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
        pick?.let { kind ->
            val roleLabel = when (kind) {
                "draw" -> "作画"
                "soup", "who", "questions", "words" -> "出题"
                else -> "先手"
            }
            var first by remember(kind) { mutableIntStateOf(0) }
            AlertDialog(onDismissRequest = { pick = null },
                title = { Text("邀请一起玩 · ${GameHouse.catalog.getValue(kind)}") },
                text = {
                    Column {
                        Text("邀请${opponent}，对方接受后开局。")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(first == 0, { first = 0 }, { Text("我$roleLabel") })
                            FilterChip(first == 1, { first = 1 }, { Text("对方$roleLabel") })
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        pick = null
                        session.send(view, "invite", "$kind:$first") { atTable = true }
                    }, enabled = !session.writing) { Text("发出邀请") }
                },
                dismissButton = { TextButton(onClick = { pick = null }) { Text("取消") } })
        }
    }
    HorizontalDivider()
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { archive = true }) {
            Icon(Icons.Default.History, null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("对局档案")
        }
        OutlinedButton(onClick = { timer = view }) {
            Icon(Icons.Default.Schedule, null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("主动说话 · ${view.getInt("minutes")} 分钟")
        }
    }
    Text("对局中的话和动作会单独保存，可按步数和原话回看。退出游戏屋会停止主动唤醒，已下过的棋和出过的牌都保留。",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (archive) GameRecordDialog(session, opponent, initialGame = null) { archive = false }
    timer?.let { GameTimerDialog(session, it) { timer = null } }
}

@Composable
internal fun GameConnectionNotice(session: GameSession) {
    if (session.connectionError.isBlank()) return
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("对局连接暂停 · " + session.connectionError, Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
            maxLines = 3, overflow = TextOverflow.Ellipsis)
        TextButton(onClick = {
            session.connectionError = ""
            session.observation++
            session.reload++
        }) { Text("重新连接") }
    }
}

@Composable
internal fun GameTimerDialog(session: GameSession, shown: JSONObject, close: () -> Unit) {
    var value by remember { mutableStateOf(shown.getInt("minutes").toString()) }
    val valid = value.toIntOrNull()?.let { it in 1..180 } == true
    AlertDialog(onDismissRequest = close, title = { Text("主动说话的间隔") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("对局安静这么久后，对方可以决定要不要开口。你们都能调整，暂停时不会主动唤醒。")
                OutlinedTextField(value, { value = it.filter(Char::isDigit).take(3) },
                    label = { Text("1–180 分钟") }, isError = !valid, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                TextButton(onClick = { value = "3" }) { Text("恢复默认 3 分钟") }
            }
        },
        confirmButton = { TextButton(onClick = { close(); session.send(shown, "minutes", value) },
            enabled = valid && !session.writing) { Text("保存") } },
        dismissButton = { TextButton(onClick = close) { Text("返回") } })
}
