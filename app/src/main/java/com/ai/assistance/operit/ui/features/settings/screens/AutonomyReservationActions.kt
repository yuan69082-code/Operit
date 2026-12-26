package com.ai.assistance.operit.ui.features.settings.screens

import android.widget.Toast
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
import com.ai.assistance.operit.core.companion.CalendarAppointmentChanges
import com.ai.assistance.operit.core.companion.CalendarEventEdits
import com.ai.assistance.operit.core.companion.CalendarRecovery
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
internal fun AppointmentScopeOptions(scope: String, enabled: Boolean, select: (String) -> Unit) {
    listOf("occurrence" to "仅这一次", "following" to "这次及后续重复安排").forEach { (value, label) ->
        FilterChip(selected = scope == value, onClick = { select(value) }, enabled = enabled, label = { Text(label) })
    }
}

@Composable
internal fun AutonomyReservationActions(role: String, item: JSONObject, zone: ZoneId, onChanged: () -> Unit) {
    if (!PrivateTimePolicy.userMayEdit(item)) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var target by remember(role, item.getString("id")) { mutableStateOf<JSONObject?>(null) }
    var deleting by remember(role) { mutableStateOf(false) }
    var startText by remember(role) { mutableStateOf("") }
    var endText by remember(role) { mutableStateOf("") }
    var dateText by remember(role) { mutableStateOf("") }
    var changeScope by remember(role) { mutableStateOf("") }
    var busy by remember(role) { mutableStateOf(false) }
    var error by remember(role) { mutableStateOf("") }
    val format = DateTimeFormatter.ofPattern("HH:mm")
    val access = clockAccess(item, System.currentTimeMillis())
    var endOnly by remember(role) { mutableStateOf(false) }

    fun open(delete: Boolean) {
        // Bind the version the user actually reviewed, not a later background refresh.
        target = JSONObject(item.toString())
        deleting = delete
        dateText = item.getString("_calendar_date")
        endOnly = access == ClockAccess.END_ONLY
        changeScope = if (endOnly) "occurrence" else ""
        startText = Instant.ofEpochMilli(item.getLong("start")).atZone(zone).format(format)
        endText = Instant.ofEpochMilli(item.getLong("end")).atZone(zone).format(format)
        error = ""
    }
    if (access == ClockAccess.EDIT || access == ClockAccess.END_ONLY) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val running = access == ClockAccess.END_ONLY
        TextButton(onClick = { open(false) }) { Text(if (running) "修改结束时间" else "修改时间") }
        TextButton(onClick = { open(true) }) { Text(if (running) "停止漫游" else "取消安排", color = MaterialTheme.colorScheme.error) }
    } else if (item.optString("status") !in PrivateTimePolicy.terminal) {
        Text("已到开始时间或已启动，保留原安排与进度；这里只修改尚未开始的预约。", style = MaterialTheme.typography.bodySmall)
    }

    target?.let { original ->
        val date = original.getString("_calendar_date")
        AlertDialog(onDismissRequest = { if (!busy) target = null },
            title = { Text(when {
                deleting && endOnly -> "现在停止漫游？"
                deleting -> "取消这条安排？"
                endOnly -> "修改本次漫游结束时间"
                else -> "修改日期与时间"
            }) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(original.getString("goal"))
                    Text("$date · ${zone.id}", style = MaterialTheme.typography.bodySmall)
                    if (deleting) {
                        Text(when {
                            original.optBoolean("surprise") -> "取消会删除惊喜内容。只保留已取消的时间记录，不会叫醒他。"
                            endOnly -> "停止本次漫游，保留已经发生的记录。"
                            else -> "取消后不再按这条预约唤醒。原留言保留在已取消安排里，其他安排不受影响。"
                        })
                    } else {
                        if (!endOnly) {
                            OutlinedTextField(dateText, { dateText = it }, label = { Text("日期 YYYY-MM-DD") },
                                modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true)
                            OutlinedTextField(startText, { startText = it }, label = { Text("开始时间 HH:mm") },
                                modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true)
                        }
                        OutlinedTextField(endText, { endText = it }, label = { Text("结束时间 HH:mm") },
                            modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true)
                        Text(if (endOnly) "开始时间和进度保留，结束时间需晚于现在。" else "留言和活动内容保留，可直接改到另一天。",
                            style = MaterialTheme.typography.bodySmall)
                        if (!endOnly && original.optString("reservation_source").startsWith("repeat:")) {
                            Text("这是重复安排，要同步修改后续那些吗？")
                            AppointmentScopeOptions(changeScope, !busy) { changeScope = it }
                        }
                        if (original.getJSONArray("checks").length() > 0) Text("中途查看提醒随开始时间移动；超出新结束时间的提醒会移除。",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                TextButton(enabled = !busy && (deleting || !original.optString("reservation_source").startsWith("repeat:") || changeScope.isNotBlank()), onClick = {
                    if (!busy) {
                        busy = true
                        scope.launch {
                            try {
                                val start = when {
                                    deleting -> null
                                    endOnly -> original.getLong("start")
                                    else -> parseAppointmentTime(dateText, startText, zone)
                                }
                                val end = if (deleting) null else parseAppointmentTime(dateText, endText, zone)
                                withContext(Dispatchers.IO) {
                                    val time = PrivateTime(context)
                                    if (deleting) time.deleteAppointment(role, date, original.getString("id"), original.getInt("_calendar_version"))
                                    else CalendarAppointmentChanges(context).edit(role, appointmentChange(original,
                                        requireNotNull(start), requireNotNull(end), changeScope))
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
                }) { Text(if (!deleting) "保存时间" else if (endOnly) "停止漫游" else "取消安排") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { target = null }) { Text("返回") } })
    }
}

@Composable
internal fun AutonomyEventActions(role: String, item: JSONObject, onChanged: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val slot = item.getString("id")
    val date = item.getString("_calendar_date")
    var editing by remember(role, date, slot) { mutableStateOf<JSONObject?>(null) }
    var goal by remember(role, date, slot) { mutableStateOf("") }
    var message by remember(role, date, slot) { mutableStateOf("") }
    var busy by remember(role, date, slot) { mutableStateOf(false) }
    var error by remember(role, date, slot) { mutableStateOf("") }
    fun perform(resumeRequest: Boolean = false, action: () -> Unit) {
        if (busy) return
        busy = true; error = ""
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
                if (resumeRequest) Toast.makeText(context, "续做请求已保存，实际进展见活动记录。", Toast.LENGTH_SHORT).show()
                editing = null; onChanged()
                try { com.ai.assistance.operit.api.chat.AIForegroundService.refreshBackgroundKeepAlive(context) }
                catch (failure: Exception) { AppLogger.w("AutonomyEvent", "事件操作已保存，后台服务刷新失败", failure) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                AppLogger.e("AutonomyEvent", "事件操作未保存", failure)
                error = if (resumeRequest) "续做请求未确认保存，请刷新日程核对。" else failure.message.orEmpty()
            }
            finally { busy = false }
        }
    }
    val now = System.currentTimeMillis()
    val wander = item.getString("activity") == "wander"
    val open = item.optString("status") !in PrivateTimePolicy.terminal
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (open && PrivateTimePolicy.userMayEdit(item) && (!(wander || item.optBoolean("surprise")) || PrivateTimePolicy.editableAppointment(item, now))) TextButton(enabled = !busy, onClick = {
            editing = JSONObject(item.toString()); goal = item.getString("goal"); message = item.optString("message"); error = ""
        }) { Text("编辑内容") }
        if (open && !wander && item.getString("activity") != "sleep" &&
            (item.optString("status") in setOf("paused", "failed") || item.getLong("end") <= System.currentTimeMillis())) {
            TextButton(enabled = !busy, onClick = { perform(resumeRequest = true) {
                CalendarRecovery(context).request(role, date, slot)
            } }) { Text("提醒续做") }
        }
    }
    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
    editing?.let { original ->
        val user = original.optString("author") == "user" && !original.optBoolean("surprise")
        AlertDialog(onDismissRequest = { if (!busy) editing = null }, title = { Text("编辑本次安排内容") },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(goal, { goal = it }, label = { Text("安排内容") }, enabled = !busy)
                if (user) OutlinedTextField(message, { message = it }, label = { Text("你的安排留言") }, enabled = !busy)
                Text("保留已做进度与执行记录。日期和时间通过“修改时间”调整；重复安排这里只改本次内容。", style = MaterialTheme.typography.bodySmall)
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            } },
            confirmButton = { TextButton(enabled = !busy && goal.isNotBlank() && (!user || message.isNotBlank()), onClick = { perform {
                CalendarEventEdits(context).edit(role, JSONObject().put("date", date).put("slot_id", slot)
                    .put("expected_version", original.getInt("_calendar_version")).put("goal", goal)
                    .apply { if (user) put("message", message) })
            } }) { Text("保存") } },
            dismissButton = { TextButton(enabled = !busy, onClick = { editing = null }) { Text("返回") } })
    }
}

internal fun parseAppointmentTime(date: String, text: String, zone: ZoneId): Long {
    val time = try { LocalTime.parse(text.trim(), DateTimeFormatter.ofPattern("HH:mm").withResolverStyle(ResolverStyle.STRICT)) }
    catch (_: java.time.format.DateTimeParseException) { throw IllegalArgumentException("时间请填写为 HH:mm，例如 09:30") }
    val local = LocalDate.parse(date).atTime(time)
    require(zone.rules.getValidOffsets(local).size == 1) { "该时间在所选时区不存在或有重复，请另选时间" }
    return local.atZone(zone).toInstant().toEpochMilli()
}
