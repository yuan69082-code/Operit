package com.ai.assistance.operit.ui.features.chat.components

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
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
        TextButton(onClick = call::sendRecordingNow, enabled = call.recordingMillis > 0,
            contentPadding = PaddingValues(horizontal = 4.dp)) {
            Text(if (call.cameraEnabled) "发送录音" else "发送这段录音 · ${call.recordingMillis / 1000} 秒")
        }
    }
}

@Composable
private fun CallLiveCaption(call: VoiceCallController) {
    val warning = call.captionWarning
    val caption = call.interimCaption
    if (warning.isBlank() && caption.isBlank()) return
    Surface(color = MaterialTheme.colorScheme.surface.copy(alpha = .86f), shape = MaterialTheme.shapes.small) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp)) {
            // Keep the newest words visible when the draft grows beyond the small overlay.
            val style = MaterialTheme.typography.bodySmall
            val limit = with(LocalDensity.current) {
                ((maxWidth.toPx() / style.fontSize.toPx()).toInt() * 2 - 9).coerceAtLeast(6)
            }
            val text = when {
                warning.isNotBlank() -> warning
                caption.length > limit -> "识别中 · …" + caption.takeLast(limit).dropWhile { Character.isLowSurrogate(it) }
                else -> "识别中 · $caption"
            }
            Text(text, maxLines = 2, overflow = TextOverflow.Ellipsis, style = style,
                color = if (warning.isNotBlank()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        }
    }
}

@Composable
private fun CallAsideSwitch(checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.heightIn(min = 48.dp).toggleable(checked, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically) {
        Text("允许插话", style = MaterialTheme.typography.labelSmall)
        Box(Modifier.width(44.dp), contentAlignment = Alignment.Center) {
            Switch(checked = checked, onCheckedChange = null, modifier = Modifier.requiredWidth(52.dp).scale(.75f))
        }
    }
}

/** Inline confirmation also works in a service overlay without an Activity window token. */
@Composable
private fun CallAsideConfirmation(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surface, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)) {
            Text("允许对方在你说话时回应吗？你还没说完的临时识别文字会发给当前主模型，每 30 秒最多额外请求一次，可能产生模型和朗读费用。仅本次通话有效，可随时关闭。",
                modifier = Modifier.heightIn(max = 88.dp).verticalScroll(rememberScrollState()),
                style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text("取消") }
                TextButton(onClick = onConfirm) { Text("本次允许") }
            }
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
    val showAsides = enabled && call.supportsAsides
    var confirming by remember(call, showAsides, call.asidesEnabled) { mutableStateOf(false) }
    DisposableEffect(call) {
        onDispose {
            if (expanded) call.setEditingText(false)
            onEditingChanged(false)
        }
    }
    Column(Modifier.fillMaxWidth()) {
        if (enabled && !confirming) CallLiveCaption(call)
        if (confirming) {
            CallAsideConfirmation(
                onConfirm = {
                    confirming = false
                    if (showAsides) call.enableAsides(true)
                },
                onDismiss = { confirming = false },
            )
        } else if (!expanded) {
            // In video mode both windows keep the phone controls outside the scrolling preview.
            if (call.cameraEnabled) Box(Modifier.align(Alignment.CenterHorizontally)) { VoiceCallInputModes(call) }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = if (call.cameraEnabled) Arrangement.SpaceEvenly else Arrangement.Start) {
                if (call.cameraEnabled) VoiceCallRecordingAction(call)
                TextButton(onClick = { expanded = true; call.setEditingText(true); onEditingChanged(true) }, enabled = enabled,
                    contentPadding = PaddingValues(horizontal = 4.dp)) {
                    Text("打字说话")
                }
                if (showAsides) CallAsideSwitch(call.asidesEnabled) { checked ->
                    if (checked) confirming = true else call.enableAsides(false)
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
