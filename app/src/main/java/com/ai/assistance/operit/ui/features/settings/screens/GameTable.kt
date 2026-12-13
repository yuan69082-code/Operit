package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.json.JSONObject

@Composable
internal fun GameTable(session: GameSession, view: JSONObject, opponent: String, close: () -> Unit) {
    val id = view.getString("id")
    val status = view.getString("status")
    val step = view.getInt("step")
    var archive by remember { mutableStateOf(false) }
    var timer by remember { mutableStateOf<JSONObject?>(null) }
    var resign by remember { mutableStateOf<JSONObject?>(null) }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 14.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = close) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "保留进度并返回游戏屋") }
                    Column(Modifier.weight(1f)) {
                        Text(view.getString("title"), style = MaterialTheme.typography.titleMedium)
                        Text(gameStatus(view) + if (step > 0) " · 第 $step 步" else "",
                            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                    }
                    TextButton(onClick = { timer = view }) {
                        Icon(Icons.Default.Schedule, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("${view.getInt("minutes")} 分")
                    }
                    IconButton(onClick = { archive = true }) { Icon(Icons.Default.History, "查看本局记录和回放") }
                }
                GameConnectionNotice(session)
                if (session.writing || view.optBoolean("busy")) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (session.error.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(session.error, Modifier.weight(1f), color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = { session.error = ""; session.reload++ }) { Text("刷新") }
                }
                if (view.optString("error").isNotBlank()) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(view.getString("error"), Modifier.weight(1f), color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = { session.send(view, "retry") }, enabled = !session.writing) { Text("重试") }
                }
                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    TableControls(session, view, opponent, resign = { resign = view }, close = close)
                    if (view.getJSONObject("scene").optString("text").isNotEmpty()) {
                        // A message or timer change must not reset a half-written
                        // move. A changed hand or a retracted turn must reset it.
                        key(id, step) {
                            GameScene(view.getString("kind"), view.getJSONObject("scene"),
                                if (view.getBoolean("canAct")) ({ move: String -> session.send(view, "move", move) }) else null)
                        }
                    }
                    if (status == "paused") {
                        Text("可以继续聊天。对方会在恢复游戏后看到这期间的消息。",
                            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = { archive = true }) { Text("查看完整对局与聊天记录") }
                }
                TableChat(session, view, opponent, readOnly = status !in setOf("playing", "paused")) { archive = true }
            }
        }
        if (archive) GameRecordDialog(session, opponent, initialGame = id) { archive = false }
        timer?.let { GameTimerDialog(session, it) { timer = null } }
        resign?.let { shown ->
            AlertDialog(onDismissRequest = { resign = null }, title = { Text("确认投降？") },
                text = { Text("本局会立即结束并保存记录。想暂时离开，可以暂停后再回来。") },
                confirmButton = { TextButton(onClick = { resign = null; session.send(shown, "resign") },
                    enabled = !session.writing) { Text("确认投降") } },
                dismissButton = { TextButton(onClick = { resign = null }) { Text("继续保留") } })
        }
    }
}

@Composable
private fun TableControls(session: GameSession, view: JSONObject, opponent: String, resign: () -> Unit, close: () -> Unit) {
    val status = view.getString("status")
    val ready = !session.writing
    val undo = view.getInt("undoBy")
    val draw = view.getInt("drawBy")
    if (status == "invited") {
        val sent = view.getInt("creator") == 0
        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (sent) "已向${opponent}发出邀请" else "${opponent}邀你玩一局", style = MaterialTheme.typography.titleLarge)
                Text(if (view.getInt("first") == 0) "这局你先来" else "这局对方先来")
                if (sent) OutlinedButton(onClick = { session.send(view, "cancel") }, enabled = ready) { Text("撤回邀请") }
                else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { session.send(view, "accept") }, enabled = ready) { Text("接受邀请") }
                    TextButton(onClick = { session.send(view, "decline") }, enabled = ready) { Text("拒绝") }
                }
            }
        }
        return
    }
    if (status == "ended") {
        Text(view.getString("result"), style = MaterialTheme.typography.titleLarge)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (view.getJSONObject("scene").optString("text").isNotEmpty()) {
                Button(onClick = { session.send(view, "again") }, enabled = ready) { Text("交换先手，再来一局") }
            }
            OutlinedButton(onClick = { session.send(view, "dismiss", success = close) }, enabled = ready) { Text("返回选游戏") }
        }
        return
    }
    if (status == "playing" && (undo == 1 || draw == 1)) {
        Text(if (undo == 1) "${opponent}想撤回最近一步" else "${opponent}提议和局")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { session.send(view, if (undo == 1) "approve" else "agreeDraw") }, enabled = ready) { Text("同意") }
            OutlinedButton(onClick = { session.send(view, if (undo == 1) "reject" else "denyDraw") }, enabled = ready) { Text("拒绝") }
        }
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (status == "paused") Button(onClick = { session.send(view, "resume") }, enabled = ready) { Text("继续对局") }
        else {
            FilledTonalButton(onClick = { session.send(view, "pause") }, enabled = ready) { Text("暂停") }
            if (view.optBoolean("canUndo")) {
                TextButton(onClick = { session.send(view, "undo") }, enabled = ready) { Text("申请悔棋") }
            }
            if (undo < 0 && draw < 0) {
                TextButton(onClick = { session.send(view, "draw") }, enabled = ready) { Text("求和") }
            }
        }
        TextButton(onClick = resign, enabled = ready) { Text("投降", color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
private fun TableChat(session: GameSession, view: JSONObject, opponent: String, readOnly: Boolean, records: () -> Unit) {
    val events = view.getJSONArray("events")
    var speech by remember { mutableStateOf("") }
    var expanded by remember { mutableStateOf(false) }
    val scroll = rememberScrollState()
    Column(Modifier.fillMaxWidth().heightIn(max = if (expanded) 230.dp else 84.dp)
        .verticalScroll(scroll, reverseScrolling = true), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (index in maxOf(0, events.length() - if (expanded) 24 else 2) until events.length()) {
            val event = events.getJSONObject(index)
            val who = when (event.getInt("actor")) { 0 -> "你"; 1 -> opponent; else -> "对局" }
            Surface(onClick = records, color = if (event.getInt("actor") == 1) MaterialTheme.colorScheme.secondaryContainer
                else MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(12.dp)) {
                Text("$who · ${event.getString("text")}", Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.bodySmall, maxLines = if (expanded) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis)
            }
        }
    }
    if (!readOnly) Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { expanded = !expanded }) {
            Icon(if (expanded) Icons.Default.ExpandMore else Icons.Default.ExpandLess,
                if (expanded) "收起聊天" else "展开聊天")
        }
        OutlinedTextField(value = speech, onValueChange = { speech = it.take(1200) },
            modifier = Modifier.weight(1f), shape = RoundedCornerShape(22.dp),
            placeholder = { Text("和${opponent}说句话", maxLines = 1, overflow = TextOverflow.Ellipsis) }, maxLines = 3)
        TextButton(enabled = speech.isNotBlank() && !session.writing, onClick = {
            val message = speech
            session.send(view, "say", message) { if (message == speech) speech = "" }
        }) { Text("发送") }
    }
}
