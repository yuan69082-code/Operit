package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.companion.CalendarAppointmentChanges
import com.ai.assistance.operit.core.companion.CalendarComments
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.*
import java.time.ZoneId

@Composable
internal fun ClockDragActions(
    role: String, draft: ClockPreview, zone: ZoneId,
    onClose: () -> Unit, onSaved: () -> Unit,
) {
    val context = LocalContext.current
    val item = draft.arc.item
    val date = item.getString("_calendar_date")
    val quote = item.getString("goal")
    val suggestion = draft.access == ClockAccess.SUGGEST
    var message by remember(draft) { mutableStateOf(if (suggestion) draft.suggestion(zone) else "") }
    var scope by remember(draft) { mutableStateOf(if (draft.needsScope()) "" else "occurrence") }
    var saving by remember(draft) { mutableStateOf(!suggestion && !draft.needsScope()) }
    var error by remember(draft) { mutableStateOf("") }
    if (saving) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        LaunchedEffect(draft) {
            try {
                withContext(Dispatchers.IO) {
                    if (suggestion) {
                        CalendarComments(context).add(role, date, item.getString("id"), item.getInt("_calendar_version"),
                            0, quote.length, quote, message)
                    } else {
                        CalendarAppointmentChanges(context).edit(role, draft.editRequest(scope))
                    }
                }
                onSaved()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                AppLogger.w("ClockDrag", "时钟调整未保存", failure)
                error = failure.message ?: "未能保存，请返回查看最新安排"
                saving = false
            }
        }
    }
    if (suggestion || draft.needsScope() || error.isNotEmpty()) {
        AlertDialog(onDismissRequest = { if (!saving) onClose() },
            title = { Text(when {
                suggestion -> "给他的安排留言"
                draft.needsScope() -> "修改哪些重复安排？"
                else -> "时间未保存"
            }) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(quote, maxLines = 3)
                    if (suggestion) {
                        Text("原安排保持不变，由他决定是否调整。", style = MaterialTheme.typography.bodySmall)
                        OutlinedTextField(message, { message = it }, enabled = !saving, label = { Text("你的建议") })
                    } else if (draft.needsScope()) {
                        Text("$date · ${draft.range(zone)} · ${zone.id}")
                        AppointmentScopeOptions(scope, !saving) { scope = it }
                    }
                    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                if (suggestion || draft.needsScope()) TextButton(
                    enabled = !saving && scope.isNotBlank() && (!suggestion || (message.isNotBlank() && message.length <= 2000)),
                    onClick = { error = ""; saving = true }
                ) { Text(if (suggestion) "保存留言" else "保存时间") }
            },
            dismissButton = { TextButton(enabled = !saving, onClick = onClose) { Text("返回") } })
    }
}
