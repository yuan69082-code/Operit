package com.ai.assistance.operit.ui.features.chat.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.ui.features.chat.voice.VoiceCallController
import com.ai.assistance.operit.ui.features.chat.voice.VoiceCallController.Phase

@Composable
internal fun VoiceCallInputModes(call: VoiceCallController) {
    val enabled = !call.manualRecording && (call.phase == Phase.LISTENING || call.phase == Phase.MUTED)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = !call.manualMode, onClick = { call.setManualInput(false) },
            label = { Text("实时收音") }, enabled = enabled)
        FilterChip(selected = call.manualMode, onClick = { call.setManualInput(true) },
            label = { Text("分段发送") }, enabled = enabled)
    }
}

@Composable
internal fun VoiceCallRecordingAction(call: VoiceCallController) {
    val muted by call.isMuted.collectAsState()
    val listening = (call.continuousListening || call.phase == Phase.LISTENING) && !muted
    if (call.manualMode && !call.manualRecording && call.phase == Phase.LISTENING && !muted) {
        Button(onClick = call::startManualRecording) { Text("开始录音") }
    }
    if ((call.nativeAudio || call.audioAnalysis || call.manualMode) && listening && (!call.manualMode || call.manualRecording)) {
        TextButton(onClick = call::sendRecordingNow, enabled = call.recordingMillis > 0) {
            Text(if (call.cameraEnabled) "发送录音" else "发送这段录音 · ${call.recordingMillis / 1000} 秒")
        }
    }
}

/** Same draft and delivery queue in the full call screen and the service overlay. */
@Composable
fun VoiceCallTextInput(
    call: VoiceCallController,
    onEditingChanged: (Boolean) -> Unit = {},
) {
    var expanded by remember(call) { mutableStateOf(false) }
    val inputFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val enabled = call.isConnected && call.isRunning &&
        call.phase != VoiceCallController.Phase.ERROR && call.phase != VoiceCallController.Phase.ENDED
    DisposableEffect(call) {
        onDispose {
            if (expanded) call.setEditingText(false)
            onEditingChanged(false)
        }
    }
    Column(Modifier.fillMaxWidth()) {
        if (!expanded) {
            // In video mode both windows keep the phone controls outside the scrolling preview.
            if (call.cameraEnabled) Box(Modifier.align(Alignment.CenterHorizontally)) { VoiceCallInputModes(call) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = if (call.cameraEnabled) Arrangement.SpaceEvenly else Arrangement.Start) {
                if (call.cameraEnabled) VoiceCallRecordingAction(call)
                TextButton(onClick = { expanded = true; call.setEditingText(true); onEditingChanged(true) }, enabled = enabled) {
                    Text("打字说话")
                }
            }
        } else {
            LaunchedEffect(Unit) {
                if (call.cameraEnabled) {
                    inputFocus.requestFocus()
                    keyboard?.show()
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = call.typedDraft,
                    onValueChange = call::updateTypedDraft,
                    modifier = Modifier.weight(1f).focusRequester(inputFocus),
                    label = { Text("打字给对方") },
                    placeholder = { Text("他仍会用语音回复") },
                    enabled = enabled,
                    maxLines = 2,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { call.sendTypedDraft() }),
                )
                IconButton(onClick = { call.sendTypedDraft() }, enabled = enabled && call.typedDraft.isNotBlank()) {
                    Icon(Icons.Default.Send, contentDescription = "发送通话文字")
                }
                IconButton(onClick = {
                    keyboard?.hide()
                    focus.clearFocus()
                    expanded = false
                    call.setEditingText(false)
                    onEditingChanged(false)
                }, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "收起打字，通话继续")
                }
            }
        }
        if (call.pendingTypedCount > 0) {
            Text("已排队，等待本轮结束 · ${call.pendingTypedCount} 条",
                style = MaterialTheme.typography.labelSmall)
        }
    }
}
