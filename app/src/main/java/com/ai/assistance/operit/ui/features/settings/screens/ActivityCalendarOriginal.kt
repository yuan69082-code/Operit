package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.companion.CalendarActivityReceipt
import com.ai.assistance.operit.core.companion.PrivateStateView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun ActivityCalendarOriginal(role: String, part: JSONObject) {
    val receipt = part.optJSONObject("content") ?: return
    if (!receipt.optBoolean("calendar") || CalendarActivityReceipt.summary(receipt).state != CalendarActivityReceipt.State.SCHEDULED) return
    val partId = part.getString("id")
    val context = LocalContext.current
    var open by remember(role, partId, part.optInt("version")) { mutableStateOf(false) }
    var retry by remember(role, partId) { mutableIntStateOf(0) }
    TextButton(onClick = { open = !open }) { Text(if (open) "收起预约原件" else "查看预约原件") }
    if (!open) return
    val read = readVisibleActivity(listOf(context, role, partId, part.optInt("version"), retry)) {
        withContext(Dispatchers.IO) {
            CalendarActivityReceipt.resolve(context, role, partId)?.let(PrivateStateView::project) ?: JSONObject()
        }
    }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            when {
                read.loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                read.failed -> Text("预约原件暂时未能读取。", color = MaterialTheme.colorScheme.error)
                else -> {
                    val value = checkNotNull(read.value)
                    val original = value.optJSONObject("original")
                    if (original == null) Text("暂时无法核对这条预约的原件。")
                    else {
                        CalendarOriginalItem("当时保存的预约", original)
                        when (value.optString("state")) {
                            "matched", "plan_changed" -> Text("当前时间表里的这条预约内容一致。", style = MaterialTheme.typography.bodySmall)
                            "slot_changed" -> value.optJSONObject("current")?.let { CalendarOriginalItem("当前时间表", it) }
                            else -> Text("目前无法核对时间表里的同一条预约。", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            if (!read.loading) TextButton(onClick = { retry++ }) { Text("重新核对") }
            TextButton(onClick = { open = false }) { Text("收起") }
        }
    }
}

@Composable
private fun CalendarOriginalItem(title: String, slot: JSONObject) {
    Text(title, style = MaterialTheme.typography.titleSmall)
    val zone = runCatching { ZoneId.of(slot.getString("zone")) }.getOrNull()
    if (zone != null) {
        val time = DateTimeFormatter.ofPattern("M月d日 HH:mm").withZone(zone)
        Text(time.format(Instant.ofEpochMilli(slot.getLong("start"))) + " — " +
            time.format(Instant.ofEpochMilli(slot.getLong("end"))), style = MaterialTheme.typography.bodySmall)
    }
    SelectionContainer { Text(slot.getString("goal")) }
    if (slot.optString("status") == "cancelled") Text("这条预约已取消。", style = MaterialTheme.typography.bodySmall)
}
