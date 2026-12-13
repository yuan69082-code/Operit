package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.companion.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

@Composable
internal fun ReplyPredictionPanel(store: CompanionStore, role: String) {
    val scope = rememberCoroutineScope()
    var state by remember(role) { mutableStateOf(JSONObject()) }
    var windows by remember(role) { mutableStateOf("") }
    var error by remember(role) { mutableStateOf("") }
    var busy by remember(role) { mutableStateOf(false) }
    var loaded by remember(role) { mutableStateOf(false) }
    val prediction = remember(role) { ReplyPrediction(store.context) }
    LaunchedEffect(role) {
        state = withContext(Dispatchers.IO) { prediction.status(role) }
        windows = state.optString("windows")
        loaded = true
        while (true) {
            delay(3000)
            state = withContext(Dispatchers.IO) { prediction.status(role) }
        }
    }
    fun save(enabled: Boolean, saveWindows: Boolean = true) {
        busy = true
        scope.launch {
            try {
                error = ""
                state = withContext(Dispatchers.IO) {
                    check(!enabled || InternalStateStore(store.context).enabled(role)) { "请先开启这位助手的连续性内部状态" }
                    check(!enabled || !com.ai.assistance.operit.core.engine.EngineWindow.associated(store.context, role)) { "外部引擎绑定的窗口由引擎调度，不能重复开启本地预测" }
                    prediction.configure(role, enabled, if (saveWindows) windows else state.optString("windows"))
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message.orEmpty() }
            finally { busy = false }
        }
    }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("每轮预测回复时间", Modifier.weight(1f))
                Switch(checked = state.optBoolean("enabled"), enabled = loaded && !busy, onCheckedChange = { save(it, saveWindows = it) })
            }
            Text("开启：每轮对话预测你何时回复，到点可醒来查看，产生额外模型费用。关闭：不再要求预测，也不按旧预测唤醒；其他已安排的事件照常进行。")
            if (state.optBoolean("enabled")) {
            OutlinedTextField(value = windows, onValueChange = { windows = it }, label = { Text("允许时段（手机本地时间）") },
                placeholder = { Text("09:00-20:00,22:00-23:00") }, modifier = Modifier.fillMaxWidth())
            Text("留空为全天；支持跨午夜。时段外延后检查，关闭开关会取消旧预测。", style = MaterialTheme.typography.bodySmall)
            TextButton(enabled = loaded && !busy, onClick = { save(true) }) { Text("保存允许时段") }
            }
            Text(when {
                !loaded -> "正在读取设置"
                !state.optBoolean("enabled") -> "已关闭 · 不预测，不按预测唤醒"
                state.optLong("at") > 0 -> "下次预测检查：" + DateFormat.getDateTimeInstance().format(Date(state.getLong("at")))
                state.optString("status") == "missing_prediction" -> "本次模型未保存预测，请在下一轮补填；没有自动重复调用。"
                state.optString("status") == "prediction_interrupted" -> "本轮未收到完整报告，未安排新的预测检查。"
                else -> "等待本轮模型填写预测"
            })
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
        }
    }
}
