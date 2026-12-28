package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.ai.assistance.operit.core.companion.*
import com.ai.assistance.operit.api.chat.ChatRuntimeHolder
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import kotlinx.coroutines.*
import org.json.JSONObject

@Composable
internal fun SubjectLifePanel(role: String, compact: Boolean = false) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember(role) { mutableStateOf<String?>(null) }
    var rest by remember(role) { mutableStateOf<JSONObject?>(null) }
    var statusError by remember(role) { mutableStateOf("") }
    var lastFailure by remember(role) { mutableStateOf<JSONObject?>(null) }
    var failureReadError by remember(role) { mutableStateOf("") }
    var acknowledgeError by remember(role) { mutableStateOf("") }
    var acknowledging by remember(role) { mutableStateOf(false) }
    var acknowledgedVersion by remember(role) { mutableStateOf<Int?>(null) }
    var wakeError by remember(role) { mutableStateOf("") }
    var wakeSaved by remember(role) { mutableStateOf(false) }
    var requestingWake by remember(role) { mutableStateOf(false) }
    var detail by remember(role) { mutableStateOf(false) }
    var statusOpen by remember(role) { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(role, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { while (isActive) {
            try {
                val projection = withContext(Dispatchers.IO) {
                    val r = SubjectLife(context).rest(role)?.getJSONObject("content")?.let { full ->
                        JSONObject().also { view -> listOf("state", "mode", "until", "meaning", "interruption").forEach {
                            if (full.has(it)) view.put(it, full.get(it))
                        } }
                    }
                    val streaming = ChatRuntimeHolder.activeChatsIfCreated()
                    val chatBusy = streaming.any { ChatHistoryManager.getInstance(context).getChatMetadata(it)?.characterCardId == role }
                    r to SubjectRestPolicy.label(r, SubjectLife.busy(role) ?: if (chatBusy) "正在交流" else null, System.currentTimeMillis())
                }
                // JSONObject uses reference equality: replacing an unchanged record every
                // two seconds needlessly recomposed the entire expanded card.
                if (rest?.toString() != projection.first?.toString()) rest = projection.first
                status = projection.second
                statusError = ""
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { statusError = "暂时无法读取当前状态。" }
            try {
                val failure = withContext(Dispatchers.IO) { SubjectLife.failureRecord(context, role) }
                if (lastFailure?.toString() != failure?.toString()) lastFailure = failure
                failureReadError = ""
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { failureReadError = "暂时无法读取上次活动记录。" }
            delay(2_000)
        } }
    }
    val currentStatus = if (statusError.isNotBlank()) statusError else status ?: "正在读取当前状态"
    val visibleFailure = lastFailure?.takeUnless {
        failureReadError.isNotBlank() || it.getInt("version") == acknowledgedVersion
    }
    val renderDetails: @Composable () -> Unit = {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(currentStatus, style = MaterialTheme.typography.titleMedium,
                    color = if (statusError.isBlank()) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error)
                if (failureReadError.isNotBlank()) Text(failureReadError, color = MaterialTheme.colorScheme.error)
                visibleFailure?.let { failure ->
                    val at = java.time.Instant.ofEpochMilli(failure.getLong("at")).atZone(java.time.ZoneId.systemDefault())
                        .format(java.time.format.DateTimeFormatter.ofPattern("M月d日 HH:mm"))
                    Text("上次活动记录 · $at", style = MaterialTheme.typography.labelLarge)
                    Text(failure.optString("summary"), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (failure.optString("error").isNotBlank()) Text("原因：${failure.getString("error").take(400)}")
                    Text("这是上次活动的失败记录，当前状态显示在上方；原安排和进度仍保留。", style = MaterialTheme.typography.bodySmall)
                    TextButton(enabled = !acknowledging, onClick = {
                        val version = failure.getInt("version")
                        acknowledgeError = ""
                        acknowledging = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) { SubjectLife.clearFailure(context, role, version) }
                                acknowledgedVersion = version
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (problem: Exception) {
                                acknowledgeError = problem.message?.takeIf { it.isNotBlank() } ?: "暂未能收起这条记录。"
                            } finally { acknowledging = false }
                        }
                    }) { Text(if (acknowledging) "正在收起…" else "已了解，收起此记录") }
                }
                if (acknowledgeError.isNotBlank()) Text(acknowledgeError, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { detail = !detail }) { Text(if (detail) "收起" else "查看安排与待发送消息") }
                if (detail) {
                    rest?.takeIf { statusError.isBlank() }?.let { row ->
                        Text(row.optString("meaning"))
                        if (row.optLong("until") > 0) Text("预计结束：" + java.time.Instant.ofEpochMilli(row.getLong("until")).atZone(java.time.ZoneId.systemDefault()).toLocalDateTime())
                        Text("打扰安排：" + when (row.optString("interruption")) { "judge" -> "指定来源到达后由他判断"; "wake" -> "按已选来源续接"; else -> "先暂存，醒后取用" })
                        if (row.optString("state") == "resting") {
                            TextButton(enabled = !requestingWake, onClick = {
                                wakeError = ""
                                wakeSaved = false
                                requestingWake = true
                                scope.launch {
                                    try {
                                        withContext(Dispatchers.IO) {
                                            SubjectLife(context).requestWake(role, requireNotNull(AssistantWindowRouter.chat(context, role)) { "请先为这位助手打开私聊。" })
                                        }
                                        wakeSaved = true
                                    } catch (cancelled: CancellationException) { throw cancelled }
                                    catch (failure: Exception) {
                                        val reason = failure.message?.takeIf { it.isNotBlank() }
                                        wakeError = if (reason == null) "唤醒请求未确认保存。" else "唤醒请求未确认保存。$reason"
                                    } finally { requestingWake = false }
                                }
                            }) { Text(if (requestingWake) "正在保存请求…" else "请求醒来或续接") }
                        }
                    }
                    if (wakeSaved) Text("唤醒请求已保存，等待处理。是否醒来仍由他决定。")
                    if (wakeError.isNotBlank()) Text(wakeError, color = MaterialTheme.colorScheme.error)
                }
                SubjectInboxPanel(role, detail)
            }
        }
    }
    if (compact) {
        OutlinedCard(onClick = { statusOpen = true }, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(currentStatus, style = MaterialTheme.typography.titleMedium,
                    color = if (statusError.isBlank()) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error)
                visibleFailure?.let { failure ->
                    Text("上次活动未完成 · ${failure.optString("summary")}", maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("查看状态、安排与待发送消息", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary)
            }
        }
        if (statusOpen) AutonomySheet("当前状态", onClose = { statusOpen = false }) { renderDetails() }
    } else renderDetails()

}

private const val SUBJECT_INBOX_PAGE_SIZE = 8

@Composable
private fun SubjectInboxPanel(role: String, expanded: Boolean) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var offset by remember(role) { mutableIntStateOf(0) }
    var revision by remember(role) { mutableIntStateOf(0) }
    var page by remember(role, offset, expanded) { mutableStateOf<List<JSONObject>?>(null) }
    var readError by remember(role, offset, expanded) { mutableStateOf("") }
    var retryingId by remember(role) { mutableStateOf<String?>(null) }
    var retryResult by remember(role) { mutableStateOf("") }
    var retryError by remember(role) { mutableStateOf("") }

    LaunchedEffect(role, offset, expanded, revision, lifecycle) {
        if (!expanded) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { while (isActive) {
            try {
                val rows = withContext(Dispatchers.IO) { SubjectMessageInbox(context).page(role, offset) }
                if (page?.map { it.toString() } != rows.map { it.toString() }) page = rows
                readError = ""
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { readError = "暂时无法读取待发送消息。" }
            delay(2_000)
        } }
    }
    if (!expanded) return

    HorizontalDivider()
    Text("待发送消息", style = MaterialTheme.typography.titleSmall)
    if (retryResult.isNotBlank()) Text(retryResult, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    if (retryError.isNotBlank()) Text(retryError, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.error)
    val rows = page
    subjectInboxPageMessage(rows, offset, readError)?.let { message ->
        Text(message, color = if (readError.isBlank()) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error)
    }
    if (readError.isNotBlank()) {
        if (!rows.isNullOrEmpty()) Text("以下是上次读取到的消息。", style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { revision++ }) { Text("重新读取") }
    }
    rows.orEmpty().take(SUBJECT_INBOX_PAGE_SIZE).forEach { row ->
        val id = row.getString("id")
        val status = row.getString("status")
        key(role, id) {
            var showOriginal by remember { mutableStateOf(false) }
            Text(subjectInboxStatus(status))
            Text(row.getString("text"), maxLines = if (showOriginal) Int.MAX_VALUE else 3,
                overflow = TextOverflow.Ellipsis)
            if (status == "failed" && row.optString("dispatch_error").isNotBlank())
                Text("未发送原因：${row.getString("dispatch_error")}。原文仍保留，请核对原会话。")
            TextButton(onClick = { showOriginal = !showOriginal }) { Text(if (showOriginal) "收起原文" else "查看原文") }
            if (status == "failed") {
                TextButton(enabled = retryingId == null, onClick = {
                    retryingId = id
                    retryResult = ""
                    retryError = ""
                    scope.launch {
                        try {
                            val current = withContext(Dispatchers.IO) {
                                val inbox = SubjectMessageInbox(context)
                                inbox.finish(role, id, "queued")
                                inbox.read(role, id).getString("status")
                            }
                            retryResult = "这条消息的当前状态 · ${subjectInboxStatus(current)}"
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) { retryError = "未能确认重交结果。请查看这条消息的当前状态。" }
                        finally {
                            retryingId = null
                            revision++
                        }
                    }
                }) { Text(if (retryingId == id) "正在提交…" else "重新提交这条消息") }
            }
            if (status == "unknown") Text("请先在聊天核对已保存回复和操作；不会自动重发。")
        }
    }
    val hasNextPage = (rows?.size ?: 0) > SUBJECT_INBOX_PAGE_SIZE
    if (offset > 0 || hasNextPage) {
        Row {
            TextButton(enabled = offset > 0, onClick = { offset = (offset - SUBJECT_INBOX_PAGE_SIZE).coerceAtLeast(0) }) { Text("上一页") }
            TextButton(enabled = hasNextPage && readError.isBlank(), onClick = { offset += SUBJECT_INBOX_PAGE_SIZE }) { Text("下一页") }
        }
    }
}

private fun subjectInboxPageMessage(rows: List<JSONObject>?, offset: Int, readError: String) = when {
    readError.isNotBlank() -> readError
    rows == null -> "正在读取待发送消息…"
    rows.isNotEmpty() -> null
    offset == 0 -> "没有待处理的消息。"
    else -> "这一页没有待处理的消息。"
}

private fun subjectInboxStatus(status: String) = when (status) {
    "queued" -> "消息已保存，等待处理"
    "sending", "saved" -> "发送中"
    "unknown" -> "上次处理结果尚未确认"
    "completed" -> "消息已处理"
    "failed" -> "发送失败，原输入保留"
    else -> "处理状态未确认"
}

@Composable
internal fun SummaryAddressPanel(role: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var value by remember(role) { mutableStateOf("") }
    var result by remember(role) { mutableStateOf("") }
    LaunchedEffect(role) { value = withContext(Dispatchers.IO) { AssistantRoom(context, role).read().optString("summary_user_address") } }
    OutlinedTextField(value, { value = it }, label = { Text("对话回顾里怎样称呼你") }, supportingText = { Text("由你自定义，保存一次后持续沿用。这位助手统一写“我”，你使用这里的称呼；原聊天不改写。") })
    TextButton(onClick = { scope.launch {
        try { withContext(Dispatchers.IO) { AssistantRoom(context, role).summaryAddress(value) }; result = "已保存，以后的压缩沿用。" }
        catch (failure: Exception) { result = "未保存：${failure.message}" }
    } }) { Text("保存称呼") }
    if (result.isNotBlank()) Text(result)
}
