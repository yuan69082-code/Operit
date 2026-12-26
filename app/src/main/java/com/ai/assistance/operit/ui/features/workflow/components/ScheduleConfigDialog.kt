package com.ai.assistance.operit.ui.features.workflow.components

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.workflow.WorkflowScheduler
import java.util.*

private val intervalUnitMillis = mapOf(
    "ms" to 1L, "minutes" to 60_000L, "hours" to 3_600_000L, "days" to 86_400_000L
)

/**
 * Schedule Configuration Dialog
 * 
 * Provides a user-friendly interface for configuring workflow schedules
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScheduleConfigDialog(
    initialScheduleType: String = "interval",
    initialConfig: Map<String, String> = emptyMap(),
    onDismiss: () -> Unit,
    onConfirm: (scheduleType: String, config: Map<String, String>) -> Unit
) {
    val context = LocalContext.current
    var scheduleType by remember { mutableStateOf(initialScheduleType) }
    var scheduleTypeExpanded by remember { mutableStateOf(false) }
    
    // Interval configuration
    val savedInterval = initialConfig["interval_ms"]
    val savedMillis = savedInterval?.toLongOrNull()
    val useMillis = savedInterval != null && (savedMillis == null || savedMillis % 60_000L != 0L)
    var intervalValue by remember {
        mutableStateOf(when {
            useMillis -> savedInterval.orEmpty()
            savedMillis != null -> (savedMillis / 60_000L).toString()
            initialScheduleType == "interval" && initialConfig.isNotEmpty() -> ""
            else -> "15"
        })
    }
    var intervalUnit by remember { mutableStateOf(if (useMillis) "ms" else "minutes") }
    var intervalUnitExpanded by remember { mutableStateOf(false) }
    val factor = intervalUnitMillis.getValue(intervalUnit)
    val maxInterval = Long.MAX_VALUE / factor
    val intervalMs = intervalValue.toLongOrNull()?.takeIf { it in 1..maxInterval }?.times(factor)
    
    val savedTime = initialConfig["specific_time"]
    val zone = remember { TimeZone.getDefault() }
    val savedTimestamp = remember(savedTime, zone) { savedTime?.let { WorkflowScheduler.parseDateTime(it, zone) } }
    // A new schedule starts at today's date and time. A malformed saved value needs an explicit selection.
    val calendar = remember(savedTimestamp, zone) {
        Calendar.getInstance(zone).apply { if (savedTimestamp != null) timeInMillis = savedTimestamp }
    }
    var selectedYear by remember { mutableIntStateOf(calendar.get(Calendar.YEAR)) }
    var selectedMonth by remember { mutableIntStateOf(calendar.get(Calendar.MONTH)) }
    var selectedDay by remember { mutableIntStateOf(calendar.get(Calendar.DAY_OF_MONTH)) }
    var selectedHour by remember { mutableIntStateOf(calendar.get(Calendar.HOUR_OF_DAY)) }
    var selectedMinute by remember { mutableIntStateOf(calendar.get(Calendar.MINUTE)) }
    val sameMinute = selectedHour == calendar.get(Calendar.HOUR_OF_DAY) && selectedMinute == calendar.get(Calendar.MINUTE)
    val selectedSecond = if (savedTimestamp != null && sameMinute) calendar.get(Calendar.SECOND) else 0
    var pickedDate by remember { mutableStateOf(false) }
    var pickedTime by remember { mutableStateOf(false) }
    val hasPickerDefaults = savedTime == null || savedTimestamp != null
    val datePart = if (pickedDate || hasPickerDefaults) {
        String.format(Locale.ROOT, "%04d-%02d-%02d", selectedYear, selectedMonth + 1, selectedDay)
    } else null
    val timePart = if (pickedTime || hasPickerDefaults) {
        String.format(Locale.ROOT, "%02d:%02d:%02d", selectedHour, selectedMinute, selectedSecond)
    } else null
    val specificTime = when {
        savedTime != null && !pickedDate && !pickedTime -> savedTime
        datePart != null && timePart != null -> "$datePart $timePart"
        else -> null
    }
    val validTime = remember(specificTime, savedTime, savedTimestamp, zone) {
        if (specificTime == savedTime) savedTimestamp != null
        else specificTime?.let { WorkflowScheduler.parseDateTime(it, zone) } != null
    }
    
    // Cron configuration
    var cronExpression by remember { mutableStateOf(initialConfig["cron_expression"] ?: "0 0 * * *") }
    var cronPresetExpanded by remember { mutableStateOf(false) }
    
    // Common settings
    var repeatValue by remember { mutableStateOf(initialConfig["repeat"] ?: "true") }
    var enabledValue by remember { mutableStateOf(initialConfig["enabled"] ?: "true") }
    val repeat = repeatValue.lowercase(Locale.ROOT).toBooleanStrictOrNull()
    val enabled = enabledValue.lowercase(Locale.ROOT).toBooleanStrictOrNull()
    val fieldsValid = when (scheduleType) {
        "interval" -> intervalMs != null && repeat != null
        "specific_time" -> validTime
        "cron" -> repeat != null
        else -> true
    }
    
    val scheduleTypes = mapOf(
        "interval" to stringResource(R.string.workflow_schedule_type_interval),
        "specific_time" to stringResource(R.string.workflow_schedule_type_specific_time),
        "cron" to stringResource(R.string.workflow_schedule_type_cron)
    )
    
    val intervalUnits = mapOf(
        "minutes" to stringResource(R.string.workflow_interval_unit_minutes),
        "hours" to stringResource(R.string.workflow_interval_unit_hours),
        "days" to stringResource(R.string.workflow_interval_unit_days)
    ) + (if (useMillis) mapOf("ms" to "ms") else emptyMap())
    
    val cronPresets = mapOf(
        "0 0 * * *" to stringResource(R.string.workflow_cron_preset_daily_midnight),
        "0 9 * * *" to stringResource(R.string.workflow_cron_preset_daily_9am),
        "0 12 * * *" to stringResource(R.string.workflow_cron_preset_daily_noon),
        "0 18 * * *" to stringResource(R.string.workflow_cron_preset_daily_6pm),
        "0 */2 * * *" to stringResource(R.string.workflow_cron_preset_every_2_hours),
        "0 */6 * * *" to stringResource(R.string.workflow_cron_preset_every_6_hours),
        "*/15 * * * *" to stringResource(R.string.workflow_cron_preset_every_15_minutes),
        "*/30 * * * *" to stringResource(R.string.workflow_cron_preset_every_30_minutes),
        "0 0 * * 1" to stringResource(R.string.workflow_cron_preset_every_monday_midnight),
        "0 9 * * 1-5" to stringResource(R.string.workflow_cron_preset_workday_9am)
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.workflow_schedule_dialog_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Schedule type selector
                ExposedDropdownMenuBox(
                    expanded = scheduleTypeExpanded,
                    onExpandedChange = { scheduleTypeExpanded = !scheduleTypeExpanded }
                ) {
                    OutlinedTextField(
                        value = scheduleTypes[scheduleType] ?: "",
                        onValueChange = {},
                        readOnly = true,
                        label = { Text(stringResource(R.string.workflow_schedule_type_label)) },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = scheduleTypeExpanded) },
                        modifier = Modifier.fillMaxWidth().menuAnchor()
                    )
                    ExposedDropdownMenu(
                        expanded = scheduleTypeExpanded,
                        onDismissRequest = { scheduleTypeExpanded = false }
                    ) {
                        scheduleTypes.forEach { (key, value) ->
                            DropdownMenuItem(
                                text = { Text(value) },
                                onClick = {
                                    scheduleType = key
                                    scheduleTypeExpanded = false
                                }
                            )
                        }
                    }
                }

                HorizontalDivider()

                // Configuration based on schedule type
                when (scheduleType) {
                    "interval" -> {
                        Text(
                            text = stringResource(R.string.workflow_interval_config_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = intervalValue,
                                onValueChange = { intervalValue = it },
                                label = { Text(stringResource(R.string.workflow_interval_value_label)) },
                                isError = intervalMs == null,
                                modifier = Modifier.weight(1f),
                                singleLine = true
                            )
                            
                            ExposedDropdownMenuBox(
                                expanded = intervalUnitExpanded,
                                onExpandedChange = { intervalUnitExpanded = !intervalUnitExpanded },
                                modifier = Modifier.weight(1f)
                            ) {
                                OutlinedTextField(
                                    value = intervalUnits[intervalUnit] ?: "",
                                    onValueChange = {},
                                    readOnly = true,
                                    label = { Text(stringResource(R.string.workflow_interval_unit_label)) },
                                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = intervalUnitExpanded) },
                                    modifier = Modifier.fillMaxWidth().menuAnchor()
                                )
                                ExposedDropdownMenu(
                                    expanded = intervalUnitExpanded,
                                    onDismissRequest = { intervalUnitExpanded = false }
                                ) {
                                    intervalUnits.forEach { (key, value) ->
                                        DropdownMenuItem(
                                            text = { Text(value) },
                                            onClick = {
                                                intervalUnit = key
                                                intervalUnitExpanded = false
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        if (intervalMs == null) {
                            val label = stringResource(R.string.workflow_interval_value_label)
                            Text(
                                stringResource(R.string.context_validation_error_positive_integer, label) + " (1–$maxInterval)",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        
                        Text(
                            text = stringResource(R.string.workflow_schedule_min_interval_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    
                    "specific_time" -> {
                        Text(
                            text = stringResource(R.string.workflow_specific_time_config_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        
                        // 日期选择器
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    DatePickerDialog(
                                        context,
                                        { _, year, month, dayOfMonth ->
                                            selectedYear = year
                                            selectedMonth = month
                                            selectedDay = dayOfMonth
                                            pickedDate = true
                                        },
                                        selectedYear,
                                        selectedMonth,
                                        selectedDay
                                    ).show()
                                }
                        ) {
                            OutlinedTextField(
                                value = datePart ?: stringResource(R.string.workflow_select_date),
                                onValueChange = {},
                                readOnly = true,
                                label = { Text(stringResource(R.string.workflow_date_label)) },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.DateRange,
                                        contentDescription = stringResource(R.string.workflow_select_date)
                                    )
                                },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                enabled = false,
                                colors = OutlinedTextFieldDefaults.colors(
                                    disabledTextColor = MaterialTheme.colorScheme.onSurface,
                                    disabledBorderColor = MaterialTheme.colorScheme.outline,
                                    disabledLeadingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    disabledLabelColor = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            )
                        }
                        
                        Spacer(modifier = Modifier.height(8.dp))
                        
                        // 时间选择器
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    TimePickerDialog(
                                        context,
                                        { _, hourOfDay, minute ->
                                            selectedHour = hourOfDay
                                            selectedMinute = minute
                                            pickedTime = true
                                        },
                                        selectedHour,
                                        selectedMinute,
                                        true // 24小时制
                                    ).show()
                                }
                        ) {
                            OutlinedTextField(
                                value = timePart ?: stringResource(R.string.workflow_select_time),
                                onValueChange = {},
                                readOnly = true,
                                label = { Text(stringResource(R.string.workflow_time_label)) },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.Schedule,
                                        contentDescription = stringResource(R.string.workflow_select_time)
                                    )
                                },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                enabled = false,
                                colors = OutlinedTextFieldDefaults.colors(
                                    disabledTextColor = MaterialTheme.colorScheme.onSurface,
                                    disabledBorderColor = MaterialTheme.colorScheme.outline,
                                    disabledLeadingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    disabledLabelColor = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            )
                        }
                        
                        Spacer(modifier = Modifier.height(8.dp))
                        
                        (specificTime ?: savedTime)?.let {
                            val label = stringResource(R.string.workflow_schedule_execute_time_format, it)
                            Text(
                                text = if (validTime) label else "$label (" + stringResource(R.string.mcp_config_invalid_tag) + ")",
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (validTime) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                            )
                        }
                    }
                    
                    "cron" -> {
                        Text(
                            text = stringResource(R.string.workflow_cron_config_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        
                        ExposedDropdownMenuBox(
                            expanded = cronPresetExpanded,
                            onExpandedChange = { cronPresetExpanded = !cronPresetExpanded }
                        ) {
                            OutlinedTextField(
                                value = stringResource(R.string.workflow_select_preset_template),
                                onValueChange = {},
                                readOnly = true,
                                label = { Text(stringResource(R.string.workflow_preset_template_label)) },
                                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = cronPresetExpanded) },
                                modifier = Modifier.fillMaxWidth().menuAnchor()
                            )
                            ExposedDropdownMenu(
                                expanded = cronPresetExpanded,
                                onDismissRequest = { cronPresetExpanded = false }
                            ) {
                                cronPresets.forEach { (expression, description) ->
                                    DropdownMenuItem(
                                        text = { 
                                            Column {
                                                Text(description)
                                                Text(
                                                    text = expression,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        },
                                        onClick = {
                                            cronExpression = expression
                                            cronPresetExpanded = false
                                        }
                                    )
                                }
                            }
                        }
                        
                        Spacer(modifier = Modifier.height(8.dp))
                        
                        OutlinedTextField(
                            value = cronExpression,
                            onValueChange = { cronExpression = it },
                            label = { Text(stringResource(R.string.workflow_cron_expression_label)) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            placeholder = { Text(stringResource(R.string.workflow_cron_expression_placeholder)) }
                        )
                        
                        Text(
                            text = stringResource(R.string.workflow_cron_format_help),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                HorizontalDivider()

                // Common settings
                Text(
                    text = stringResource(R.string.workflow_common_settings_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    val label = stringResource(R.string.workflow_repeat_label)
                    Text(if (repeat == null) "$label ($repeatValue)" else label)
                    Switch(
                        checked = repeat != false,
                        onCheckedChange = { repeatValue = it.toString() }
                    )
                }
                
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    val label = stringResource(R.string.workflow_schedule_enabled_label)
                    Text(if (enabled == null) "$label ($enabledValue)" else label)
                    Switch(
                        checked = enabled != false,
                        onCheckedChange = { enabledValue = it.toString() }
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = enabled == false || (enabled == true && fieldsValid),
                onClick = {
                    val config = mutableMapOf<String, String>()
                    config["schedule_type"] = scheduleType
                    config["enabled"] = enabledValue
                    config["repeat"] = repeatValue
                    
                    when (scheduleType) {
                        "interval" -> {
                            val interval = if (intervalMs == savedMillis || intervalMs == null) savedInterval else intervalMs.toString()
                            interval?.let { config["interval_ms"] = it }
                        }
                        "specific_time" -> {
                            (if (validTime) specificTime else savedTime)?.let { config["specific_time"] = it }
                        }
                        "cron" -> {
                            if (cronExpression.isNotBlank()) {
                                config["cron_expression"] = cronExpression
                            }
                        }
                    }
                    
                    onConfirm(scheduleType, config)
                }
            ) {
                Text(stringResource(R.string.confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel_action))
            }
        }
    )
}

