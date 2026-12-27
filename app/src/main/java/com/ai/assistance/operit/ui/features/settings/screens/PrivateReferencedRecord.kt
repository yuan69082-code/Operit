package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.ai.assistance.operit.core.companion.AssistantWindowRouter
import com.ai.assistance.operit.core.companion.InternalStateStore
import com.ai.assistance.operit.core.companion.LifeRecordReader
import com.ai.assistance.operit.core.companion.PrivateStateView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal val privateReferenceNames = mapOf(
    "thought" to "念头", "episode" to "事件", "experience" to "经历", "direction" to "方向",
    "decision" to "决定", "feedback" to "结果后的理解", "activity_part" to "活动随记",
    "action" to "操作", "memory" to "记忆", "message" to "聊天记录", "event" to "聊天中的材料",
    "dream" to "梦境", "dream_process" to "梦境", "dream_understanding" to "梦醒理解",
    "inner" to "内部状态", "study_reply" to "书房回信", "study_note" to "书房留言",
)

@Composable
internal fun PrivateReferencedRecord(
    role: String,
    chat: String,
    reference: PrivateRecordReference,
    close: () -> Unit,
) {
    key(role, chat, reference) {
        val context = LocalContext.current
        var head by remember { mutableStateOf<JSONObject?>(null) }
        var original by remember { mutableStateOf<JSONObject?>(null) }
        var showCurrent by remember { mutableStateOf(false) }
        var offset by remember { mutableIntStateOf(0) }
        var nextOffset by remember { mutableStateOf<Int?>(null) }
        var retry by remember { mutableIntStateOf(0) }
        var busy by remember { mutableStateOf(true) }
        var error by remember { mutableStateOf(false) }
        LaunchedEffect(offset, retry) {
            busy = true
            error = false
            head = null
            original = null
            nextOffset = null
            try {
                withContext(Dispatchers.IO) {
                    reference.external?.let { route ->
                        val item = LifeRecordReader(context).original(role, chat, route)
                        return@withContext item?.takeIf { reference.visibleRecord(role, chat, it) } to null
                    }
                    check(AssistantWindowRouter.chat(context, role) == chat)
                    val store = InternalStateStore(context)
                    check(!store.requireRecipient(role, chat))
                    val current = PrivateStateView.project(store.inspectCategory(role, chat, reference.kind, reference.id, 0))
                        .optJSONObject("item")?.takeIf { reference.visibleRecord(role, chat, it) }
                    val page = if (current != null && current.optLong("version") > reference.version) {
                        PrivateStateView.project(store.inspectCategory(
                            role, chat, "category_versions", "${reference.kind}:${reference.id}", offset,
                        ))
                    } else null
                    check(AssistantWindowRouter.chat(context, role) == chat)
                    current to page
                }.let { (current, page) ->
                    head = current
                    original = if (current?.optLong("version") == reference.version) current
                        else page?.let { reference.originalIn(role, chat, it) }
                    nextOffset = page?.optInt("next_offset")?.takeIf { it > offset }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = true
            } finally {
                busy = false
            }
        }

        val record = if (showCurrent) head else original
        if (record != null) {
            val title = if (showCurrent) "当前这版" else "当时这版"
            AutonomySheet(title, onClose = close, scrollKey = record.optLong("version")) {
                Text(privateReferenceNames.getValue(reference.kind), style = MaterialTheme.typography.titleSmall)
                val at = record.optLong("at", record.optLong("updated"))
                if (at > 0) Text("记录时间：${privateTime(at)}")
                if (reference.external != null) {
                    // Exact quotations such as "like" and "true" must not go through the enum translator.
                    val content = record.getJSONObject("content")
                    Text(content.getString("notice"), style = MaterialTheme.typography.bodySmall)
                    SelectionContainer { Text(content.getString("text")) }
                    PrivateFold("技术详情") { Text("编号 ${reference.id} · ${reference.revisionLabel()}") }
                    return@AutonomySheet
                }
                PrivateContent(record.optJSONObject("content") ?: record)
                PrivateFold("技术详情") { Text("编号 ${reference.id} · 版本 ${record.optLong("version")}") }
                val currentVersion = head?.optLong("version")
                if (!showCurrent && currentVersion != null && currentVersion != reference.version) {
                    TextButton(onClick = { showCurrent = true }) { Text("另看当前记录") }
                }
                if (showCurrent && original != null) {
                    TextButton(onClick = { showCurrent = false }) { Text("回看当时记录") }
                }
            }
        } else {
            AutonomySheet("查找当时这版", onClose = close) {
                Text(privateReferenceNames.getValue(reference.kind))
                when {
                    busy -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("正在读取原件…")
                    }
                    error -> {
                        Text("暂时读不到原件。若已换了会话，请返回刷新回想或便签。", color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { retry++ }) { Text("重试") }
                    }
                    head == null -> Text("这里没有找到可查看的原件。原有引用仍保留。")
                    else -> {
                        if (nextOffset != null) Text("这一页没有找到当时这版。")
                        else Text("没有找到当时这版。当前版可以另行查看。")
                        nextOffset?.let { next ->
                            TextButton(onClick = { offset = next }) { Text("继续查更早的版本") }
                        }
                        TextButton(onClick = { showCurrent = true }) { Text("另看当前记录") }
                    }
                }
            }
        }
    }
}
