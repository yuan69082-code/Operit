package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun JournalDayPicker(day: String?, onChange: (String?) -> Unit) {
    var picking by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(onClick = { picking = true }) { Text(day ?: "选日期") }
        if (day != null) TextButton(onClick = { onChange(null) }) { Text("清除日期") }
    }
    if (picking) {
        // Compose's calendar encodes a civil day at midnight UTC, regardless of device zone.
        val state = rememberDatePickerState(initialSelectedDateMillis =
            day?.let { LocalDate.parse(it).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() })
        DatePickerDialog(onDismissRequest = { picking = false }, confirmButton = {
            TextButton(enabled = state.selectedDateMillis != null, onClick = {
                state.selectedDateMillis?.let {
                    onChange(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toString())
                }
                picking = false
            }) { Text("查看") }
        }, dismissButton = {
            TextButton(onClick = { picking = false }) { Text("取消") }
        }) { DatePicker(state) }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun JournalFilters(ledger: Boolean, query: String, day: String?, filter: String, order: String,
        search: (String) -> Unit, chooseDay: (String?) -> Unit, chooseFilter: (String) -> Unit, sort: (String) -> Unit) {
    val focus = LocalFocusManager.current
    var input by remember(query) { mutableStateOf(query) }
    fun submit() {
        focus.clearFocus()
        search(input.trim())
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (ledger) Text("这里只列正式记下的约定与账目。未结不代表到期，也不会自动执行。", style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(value = input, onValueChange = { input = it.take(200) }, label = { Text("标题、正文或主题词") },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { submit() }),
            trailingIcon = { TextButton(onClick = { submit() }) { Text("搜索") } })
        if (query.isNotEmpty()) TextButton(onClick = { input = ""; submit() }) { Text("清除搜索「$query」") }
        val options = if (ledger) listOf("all" to "全部", "active" to "未结", "resolved" to "已结",
            "uncertain" to "待核实", "commitment" to "约定", "account" to "账目")
        else listOf("all" to "全部", "event" to "经历", "legacy" to "历史迁入", "protected" to "受保护",
            "cold" to "已沉底", "undated" to "日期未留存")
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            JournalDayPicker(day, chooseDay)
            JournalMenu(filter, options, chooseFilter)
            JournalMenu(order, listOf("latest" to "最新登记", "source" to "发生时间", "importance" to "重要程度"), sort)
        }
    }
}

@Composable
private fun JournalMenu(current: String, options: List<Pair<String, String>>, select: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        FilterChip(selected = current != "all", onClick = { expanded = true },
            label = { Text(options.first { it.first == current }.second + " ▾") })
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (value, name) ->
                DropdownMenuItem(text = { Text(if (current == value) "✓ $name" else name) },
                    onClick = { expanded = false; select(value) })
            }
        }
    }
}
