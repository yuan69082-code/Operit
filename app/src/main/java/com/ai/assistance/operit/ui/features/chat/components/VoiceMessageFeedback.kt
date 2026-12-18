package com.ai.assistance.operit.ui.features.chat.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.ui.features.chat.viewmodel.ChatViewModel
import com.ai.assistance.operit.ui.features.chat.voice.VoiceMessageOutbox.Route

@Composable
fun VoiceMessageOutboxRows(viewModel: ChatViewModel, chatId: String?) {
    val all by viewModel.voiceMessages.collectAsState()
    val pending = all.filter { it.chatId == chatId }
    if (pending.isEmpty()) return
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 200.dp).padding(horizontal = 12.dp),
        horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items(pending, key = { it.id }) { item ->
            val choosing = item.route == Route.CHOOSE || item.interrupted
            var detailsExpanded by remember(item.id, item.status) { mutableStateOf(false) }
            Surface(shape = RoundedCornerShape(16.dp),
                color = if (item.failed && !choosing) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.fillMaxWidth(.88f).clickable(enabled = item.failed && !choosing && (!item.analysisFailed || item.sendWithoutAnalysis)) { viewModel.retryVoiceMessage(item.id) }) {
                Column(Modifier.padding(12.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("语音条 · ${durationLabel(item.durationMillis)}",
                            modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        if (item.failed && !choosing) IconButton(onClick = { viewModel.dismissFailedVoiceMessage(item.id) }) {
                            Icon(Icons.Default.Close, contentDescription = "取消发送并移除语音条")
                        }
                    }
                    if (choosing) {
                        if (item.interrupted) Text("录音中断，已保留录到的部分")
                        Text("原声直传会额外调用一次原声模型转写，供聊天显示和压缩使用。", style = MaterialTheme.typography.bodySmall)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            TextButton(onClick = { viewModel.discardInterruptedVoiceMessage(item.id) }) { Text("取消") }
                            TextButton(onClick = { viewModel.chooseVoiceRoute(item.id, Route.ANALYZE) }) { Text("转写＋分析") }
                            TextButton(onClick = { viewModel.chooseVoiceRoute(item.id, Route.ORIGINAL) }) { Text("原声直传") }
                        }
                        return@Column
                    }
                    Text(item.status,
                        color = if (item.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSecondaryContainer,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = if (detailsExpanded) Int.MAX_VALUE else 3,
                        overflow = TextOverflow.Ellipsis)
                    if (item.failed) TextButton(onClick = { detailsExpanded = !detailsExpanded }) {
                        Text(if (detailsExpanded) "收起错误详情" else "展开错误详情")
                    }
                    if (item.failed && !item.interrupted &&
                        (item.text.isBlank() || (item.analysisFailed && !item.sendWithoutAnalysis))) {
                        TextButton(onClick = { viewModel.saveVoiceOriginal(item.id) }) { Text("仅保存录音到聊天") }
                    }
                    if (item.failed && item.analysisFailed && !item.sendWithoutAnalysis && item.text.isNotBlank()) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { viewModel.retryVoiceMessage(item.id, reanalyze = true) }) { Text("重新分析") }
                            TextButton(onClick = { viewModel.sendVoiceMessageWithoutAnalysis(item.id) }) { Text("仅发转写和已有分析") }
                        }
                    }
                    if (item.failed && item.route == Route.ORIGINAL) {
                        TextButton(onClick = { viewModel.chooseVoiceRoute(item.id, Route.ANALYZE) }) { Text("改用转写＋分析") }
                    } else if (item.failed && (item.text.isBlank() || item.analysisFailed)) {
                        TextButton(onClick = { viewModel.chooseVoiceRoute(item.id, Route.ORIGINAL) }) { Text("改发原声") }
                    }
                    if (!item.failed) {
                        Spacer(Modifier.height(6.dp))
                        if (item.total > 1) LinearProgressIndicator(
                            progress = { item.completed.toFloat() / item.total }, modifier = Modifier.fillMaxWidth())
                        else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

private fun durationLabel(ms: Long) = if (ms < 1000) "$ms 毫秒" else "${ms / 1000}.${ms / 100 % 10} 秒"

/** Only tap mode takes pointer input. The hold gesture owns its original pointer. */
@Composable
fun VoiceRecordingFeedback(viewModel: ChatViewModel, modifier: Modifier = Modifier) {
    val recording by viewModel.voiceRecording.collectAsState()
    if (!recording.active) return
    val color = MaterialTheme.colorScheme.primary
    Surface(modifier = modifier, shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceVariant) {
        Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (recording.tap) {
                TextButton(onClick = { viewModel.finishTapRecording(cancel = true) }) { Text("取消") }
            }
            Canvas(Modifier.weight(1f).height(40.dp)) {
                val levels = List(48 - recording.levels.size) { 0f } + recording.levels
                val step = size.width / levels.size
                levels.forEachIndexed { i, level ->
                    val amplitude = (level * 8).coerceIn(.06f, 1f) * size.height / 2
                    val x = (i + .5f) * step
                    drawLine(color, Offset(x, size.height / 2 - amplitude), Offset(x, size.height / 2 + amplitude),
                        strokeWidth = (step * .5f).coerceAtLeast(1f), cap = StrokeCap.Round)
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(horizontalAlignment = Alignment.End) {
                Text(durationLabel(recording.millis), style = MaterialTheme.typography.titleMedium)
                Text(
                    if (recording.tap) "正在录音" else if (recording.cancelArmed) "松开取消" else "松开选择发法 · 上滑取消",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (recording.cancelArmed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (recording.tap) {
                TextButton(onClick = { viewModel.finishTapRecording(cancel = false) }) { Text("完成") }
            }
        }
    }
}
