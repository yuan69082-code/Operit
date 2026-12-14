package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.companion.DreamSettings
import com.ai.assistance.operit.core.companion.DreamTrigger
import kotlinx.coroutines.*

@Composable
internal fun DreamSettingsPanel(role: String, onOpenModelSettings: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var trigger by remember(role) { mutableStateOf(DreamTrigger.HALF) }
    var ready by remember(role) { mutableStateOf(false) }
    var saving by remember(role) { mutableStateOf(false) }
    var error by remember(role) { mutableStateOf("") }
    LaunchedEffect(role) {
        try {
            val settings = DreamSettings(context)
            trigger = withContext(Dispatchers.IO) { settings.trigger(role) }
            ready = true
        }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message.orEmpty() }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.dream_settings_title), style = MaterialTheme.typography.titleMedium)
            Text("下次入睡的做梦方式")
            val modes = DreamTrigger.entries
            modes.forEach { mode ->
                Row {
                    RadioButton(selected = trigger == mode, enabled = ready && !saving, onClick = {
                        scope.launch {
                            saving = true
                            try {
                                withContext(Dispatchers.IO) { DreamSettings(context).saveTrigger(role, mode) }
                                trigger = mode
                                error = ""
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) { error = failure.message ?: "保存做梦方式失败" }
                            finally { saving = false }
                        }
                    })
                    Column(Modifier.padding(top = 4.dp)) {
                        Text(mode.label)
                        Text(mode.instruction, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Text(stringResource(R.string.dream_lottery_description))
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            TextButton(onClick = onOpenModelSettings) { Text(stringResource(R.string.functional_dream_model_moved)) }
        }
    }
    Text("每场梦结束 10 分钟后，若离起床还有 10 分钟以上，他可以接着梦、重新抽签或安静睡觉。未回答会隔 10 分钟再问，明确拒绝后这次睡眠不再问。",
        style = MaterialTheme.typography.bodySmall)
    DreamNightPresetPanel(role)
}
