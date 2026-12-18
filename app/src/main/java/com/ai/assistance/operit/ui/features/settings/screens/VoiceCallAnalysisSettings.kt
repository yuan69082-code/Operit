package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.data.preferences.VoiceCallAnalysisPreferences

@Composable
fun VoiceCallAnalysisSettingsButton() {
    val context = LocalContext.current
    val prefs = remember { VoiceCallAnalysisPreferences(context) }
    var tap by remember { mutableStateOf(prefs.tapToRecord) }
    var green by remember { mutableStateOf(prefs.greenBubbles) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("语音发送方式", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = !tap, onClick = { prefs.tapToRecord = false; tap = false },
                label = { Text("长按录音，松开发送") })
            FilterChip(selected = tap, onClick = { prefs.tapToRecord = true; tap = true },
                label = { Text("点按录音，再点发送") })
        }
        Text("语音条气泡", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = green, onClick = { prefs.greenBubbles = true; green = true },
                label = { Text("绿白气泡") })
            FilterChip(selected = !green, onClick = { prefs.greenBubbles = false; green = false },
                label = { Text("跟随聊天配色") })
        }
        Text("语音条和电话都能选原声直传。使用「API 优先顺序 → 原声直传」里的音频模型，在同一次回复中带回原话。仅手动补转已有录音时单独请求。",
            style = MaterialTheme.typography.bodySmall)
        AnalysisButton()
    }
}

@Composable
private fun AnalysisButton() {
    var show by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { show = true }) { Text("电话与语音条音频分析设置") }
    if (show) VoiceCallAnalysisSettingsDialog { show = false }
}

@Composable
fun VoiceCallAnalysisSettingsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { VoiceCallAnalysisPreferences(context) }
    var endpoint by remember { mutableStateOf(prefs.savedEndpoint) }
    var model by remember { mutableStateOf(prefs.model) }
    var key by remember { mutableStateOf(prefs.apiKey) }
    var prompt by remember { mutableStateOf(prefs.extraPrompt) }
    var error by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("电话与语音条音频分析") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("电话和选择「转写＋分析」的语音条共用此配置。原声直传会跳过这里的处理。录音由独立音频模型转写并描述声音，当前聊天模型收到文字。设置在本机保存。")
                OutlinedTextField(endpoint, { endpoint = it }, label = { Text("HTTPS 接口地址") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Text("可填以 /v1 结尾的基础地址，保存时会补齐 /chat/completions。域名和 Key 必须对应你的服务商与地域。")
                OutlinedTextField(model, { model = it }, label = { Text("音频模型") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(key, { key = it }, label = { Text("API Key") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                OutlinedTextField(prompt, { prompt = it }, label = { Text("补充背景（可选）") }, minLines = 2, modifier = Modifier.fillMaxWidth())
                Text("可补充称呼或背景；听不清的候选词仍会保留。不会固定说话者身份，也不会强行纠正同音字。")
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(onClick = {
            try { prefs.save(endpoint, model, key, prompt); onDismiss() }
            catch (failure: IllegalArgumentException) { error = failure.message.orEmpty() }
        }) { Text("保存") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
