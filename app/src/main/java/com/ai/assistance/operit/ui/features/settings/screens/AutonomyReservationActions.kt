package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.companion.PrivateTime
import com.ai.assistance.operit.core.companion.PrivateTimePolicy
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.*
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

@Composable
internal fun AutonomyReservationActions(role: String, item: JSONObject, zone: ZoneId, onChanged: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var target by remember(role, item.getString("id")) { mutableStateOf<JSONObject?>(null) }
    var deleting by remember(role) { mutableStateOf(false) }
    var startText by remember(role) { mutableStateOf("") }
    var endText by remember(role) { mutableStateOf("") }
    var busy by remember(role) { mutableStateOf(false) }
    var error by remember(role) { mutableStateOf("") }
    val format = DateTimeFormatter.ofPattern("HH:mm")
    val editable = PrivateTimePolicy.editableAppointment(item, System.currentTimeMillis())

    fun open(delete: Boolean) {
        // Bind the version the user actually reviewed, not a later background refresh.
        target = JSONObject(item.toString())
        deleting = delete
        startText = Instant.ofEpochMilli(item.getLong("start")).atZone(zone).format(format)
        endText = Instant.ofEpochMilli(item.getLong("end")).atZone(zone).format(format)
        error = ""
    }
    if (editable) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { open(false) }) { Text("修改时间") }
        TextButton(onClick = { open(true) }) { Text("删除安排", color = MaterialTheme.colorScheme.error) }
    } else if (item.optString("status") !in PrivateTimePolicy.terminal) {
        Text("已到开始时间或已启动，保留原安排与进度；这里只修改尚未开始的预约。", style = MaterialTheme.typography.bodySmall)
    }

    target?.let { original ->
        val date = original.getString("_calendar_date")
        AlertDialog(onDismissRequest = { if (!busy) target = null },
            title = { Text(if (deleting) "删除这条安排？" else "修改当天时间") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(original.getString("goal"))
                    Text("$date · ${zone.id}", style = MaterialTheme.typography.bodySmall)
                    if (deleting) {
                        Text("删除后不再按这条预约唤醒。原留言保留在已取消安排里，其他安排不受影响。")
                    } else {
                        OutlinedTextField(startText, { startText = it }, label = { Text("开始时间 HH:mm") },
                            modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true)
                        OutlinedTextField(endText, { endText = it }, label = { Text("结束时间 HH:mm") },
                            modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true)
                        Text("修改当天的起止时间，留言和活动内容保留。如需换日期，可删除后在新日期重新安排。",
                            style = MaterialTheme.typography.bodySmall)
                        if (original.getJSONArray("checks").length() > 0) Text("中途查看提醒随开始时间移动；超出新结束时间的提醒会移除。",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    if (!busy) {
                        busy = true
                        scope.launch {
                            try {
                                val start = if (deleting) null else parseAppointmentTime(date, startText, zone)
                                val end = if (deleting) null else parseAppointmentTime(date, endText, zone)
                                withContext(Dispatchers.IO) {
                                    val time = PrivateTime(context)
                                    if (deleting) time.deleteAppointment(role, date, original.getString("id"), original.getInt("_calendar_version"))
                                    else time.editAppointment(role, date, original.getString("id"), original.getInt("_calendar_version"),
                                        requireNotNull(start), requireNotNull(end))
                                }
                                target = null
                                onChanged()
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) {
                                AppLogger.w("AutonomyReservation", "预约修改未完成", failure)
                                error = failure.message ?: "修改未保存，请重新打开便签后再试"
                            } finally { busy = false }
                        }
                    }
                }) { Text(if (deleting) "删除安排" else "保存时间") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { target = null }) { Text("返回") } })
    }
}

internal fun parseAppointmentTime(date: String, text: String, zone: ZoneId): Long {
    val time = try { LocalTime.parse(text.trim(), DateTimeFormatter.ofPattern("HH:mm").withResolverStyle(ResolverStyle.STRICT)) }
    catch (_: java.time.format.DateTimeParseException) { throw IllegalArgumentException("时间请填写为 HH:mm，例如 09:30") }
    val local = LocalDate.parse(date).atTime(time)
    require(zone.rules.getValidOffsets(local).size == 1) { "该时间在所选时区不存在或有重复，请另选时间" }
    return local.atZone(zone).toInstant().toEpochMilli()
}
