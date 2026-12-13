package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val gameDate = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
private fun recordTime(row: JSONObject): String =
    Instant.ofEpochMilli(row.getLong("at")).atZone(ZoneId.systemDefault()).format(gameDate)

@Composable
internal fun GameRecordDialog(session: GameSession, opponent: String, initialGame: String?, close: () -> Unit) {
    var game by remember { mutableStateOf(initialGame) }
    var archiveOffset by remember { mutableIntStateOf(0) }
    var eventOffset by remember(game) { mutableIntStateOf(0) }
    var search by remember(game) { mutableStateOf("") }
    var query by remember(game) { mutableStateOf("") }
    var index by remember(game) { mutableIntStateOf(-1) }
    val id = game
    val offset = if (id == null) archiveOffset else eventOffset
    var page by remember(game, offset, query) { mutableStateOf<JSONObject?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var failure by remember(game, offset, query) { mutableStateOf("") }
    val rows = page?.getJSONArray("rows")
    val current = rows?.optJSONObject(index)
    fun back() {
        when {
            index >= 0 -> index = -1
            game != null && initialGame == null -> game = null
            else -> close()
        }
    }
    LaunchedEffect(session, id, offset, query, attempt) {
        try {
            failure = ""
            page = if (id == null) session.house.archives(session.role, offset)
                else session.house.history(session.role, id, offset, query)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            failure = e.message ?: "读取记录失败"
        }
    }
    Dialog(onDismissRequest = ::back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SpaceHeader(when { current != null -> "对局回放"; id != null -> "本局记录"; else -> "对局档案" }, ::back, close)
                if (id != null && current != null && rows != null) {
                    GameReplay(session, id, current, opponent, Modifier.weight(1f))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        OutlinedButton(onClick = { index++ }, enabled = index + 1 < rows.length()) { Text("更早一步") }
                        TextButton(onClick = { index = -1 }) { Text("记录列表") }
                        OutlinedButton(onClick = { index-- }, enabled = index > 0) { Text("更晚一步") }
                    }
                } else {
                    if (id != null) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(search, { search = it.take(120) }, modifier = Modifier.weight(1f),
                            label = { Text("原话、动作或步数，如 #32") }, singleLine = true)
                        TextButton(onClick = { query = search.trim(); eventOffset = 0; attempt++ }) { Text("查找") }
                    }
                    if (failure.isNotEmpty()) {
                        Text(failure, color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { attempt++ }) { Text("重新读取") }
                    } else if (rows == null) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else {
                        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(if (id == null) "按最近活动时间排列" else "点任意一条，查看当时的局面",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (rows.length() == 0) Text(if (query.isBlank()) "还没有记录。" else "没有找到匹配的记录。")
                            for (i in 0 until rows.length()) {
                                val row = rows.getJSONObject(i)
                                val summary = if (id == null) row.getString("title") + " · " + when (row.getString("status")) {
                                    "ended" -> row.getString("result")
                                    "paused" -> "已暂停"
                                    "invited" -> "邀请中"
                                    else -> "进行中"
                                } else eventLabel(row, opponent)
                                OutlinedCard(onClick = {
                                    if (id == null) game = row.getString("id") else index = i
                                }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                            Text(recordTime(row), style = MaterialTheme.typography.labelSmall)
                                            Text(summary, style = MaterialTheme.typography.titleSmall)
                                            if (id != null) Text(row.getString("text"), style = MaterialTheme.typography.bodyMedium)
                                        }
                                        Icon(Icons.Default.ChevronRight, null)
                                    }
                                }
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            TextButton(onClick = {
                                if (id == null) archiveOffset = (offset - 20).coerceAtLeast(0)
                                else eventOffset = (offset - 20).coerceAtLeast(0)
                            }, enabled = offset > 0) { Text("上一页") }
                            TextButton(onClick = { attempt++ }) { Text("刷新") }
                            TextButton(onClick = {
                                if (id == null) archiveOffset += rows.length() else eventOffset += rows.length()
                            }, enabled = page?.optBoolean("more") == true) { Text("下一页") }
                        }
                    }
                }
            }
        }
    }
}

private fun eventLabel(row: JSONObject, opponent: String): String {
    val who = when (row.getInt("actor")) { 0 -> "你"; 1 -> opponent; else -> "对局" }
    return if (row.getInt("step") > 0) "第 ${row.getInt("step")} 步 · $who" else "开局 · $who"
}

@Composable
private fun GameReplay(session: GameSession, id: String, event: JSONObject, opponent: String, modifier: Modifier) {
    val seq = event.getInt("seq")
    var replay by remember(id, seq) { mutableStateOf<JSONObject?>(null) }
    var failure by remember(id, seq) { mutableStateOf("") }
    LaunchedEffect(session, id, seq) {
        try {
            replay = session.house.replay(session.role, id, seq)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            failure = e.message ?: "读取本步局面失败"
        }
    }
    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(recordTime(event), style = MaterialTheme.typography.labelMedium)
        Text(eventLabel(event, opponent), style = MaterialTheme.typography.titleMedium)
        Text(event.getString("text"))
        if (failure.isNotBlank()) Text(failure, color = MaterialTheme.colorScheme.error)
        else if (replay == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        replay?.let { view ->
            Text("${view.getString("title")} · 当时的局面", style = MaterialTheme.typography.titleMedium)
            GameScene(view.getString("kind"), view.getJSONObject("scene"))
        }
    }
}
