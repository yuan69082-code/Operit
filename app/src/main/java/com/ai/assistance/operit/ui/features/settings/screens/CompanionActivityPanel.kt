package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.companion.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

private const val WAKE_ONCE = "一分钟后唤醒一次"

@Composable
internal fun CompanionActivityPanel(store: CompanionStore, role: String) {
    val scope = rememberCoroutineScope()
    var chatId by remember(role) { mutableStateOf<String?>(null) }
    var logs by remember(role) { mutableStateOf(emptyList<JSONObject>()) }
    var scheduleError by remember(role) { mutableStateOf("") }
    var scheduling by remember(role) { mutableStateOf(false) }
    var technical by remember(role) { mutableStateOf(false) }
    LaunchedEffect(role) {
        while (true) {
            chatId = AssistantWindowRouter.chat(store.context, role)
            delay(3000)
        }
    }
    LaunchedEffect(role, technical) {
        if (technical) logs = withContext(Dispatchers.IO) { chatId?.let { store.logs(it) } ?: emptyList() }
    }
    Text("联系、阅读与探索共用首页钟表里的时间安排，到点按现有工具权限执行。")
    FilledTonalButton(enabled = !scheduling, onClick = {
        scheduling = true
        scope.launch {
            try {
                scheduleError = ""
                withContext(Dispatchers.IO) {
                    check(PrivateTime(store.context).unified(role)) { "请先启用时间表" }
                    PrivateTime(store.context).reserve(role, System.currentTimeMillis() + 60_000,
                        "用户希望一分钟后醒来看看；可联系，也可保持安静。", "other", source = "contact", userMessage = WAKE_ONCE)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { scheduleError = failure.message.orEmpty() }
            finally { scheduling = false }
        }
    }) { Icon(Icons.Default.Schedule, null); Spacer(Modifier.width(8.dp)); Text(WAKE_ONCE) }
    if (scheduleError.isNotBlank()) Text(scheduleError, color = MaterialTheme.colorScheme.error)
    ActivityNotesPanel(role)
    TextButton(onClick = { technical = !technical }) { Text(if (technical) "收起技术记录" else "技术记录与旧活动日志") }
    if (technical) Text("旧日志没有可见随记时，保留当时记录，不补写心理过程。最近300条技术记录如下。", style = MaterialTheme.typography.bodySmall)
    if (technical) logs.forEach { row ->
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(10.dp)) {
                Text(DateFormat.getDateTimeInstance().format(Date(row.getLong("at"))) + " · " + row.getString("kind"))
                Text(row.getString("detail"), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
internal fun CompanionTodoPanel(store: CompanionStore, identity: String) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val actor = identity.removePrefix("role:")
    val board = remember(identity) { com.ai.assistance.operit.core.tasks.TaskBoard(context, identity, false) }
    val card by com.ai.assistance.operit.data.preferences.CharacterCardManager.getInstance(context)
        .getCharacterCardFlow(actor).collectAsState(initial = null)
    com.ai.assistance.operit.ui.features.chat.components.TaskBoardPanel(board, mapOf(actor to (card?.name ?: actor)), actor,
        onFinish = { id, action, learning -> store.finishTodo(identity, id, action, learning) })
}
