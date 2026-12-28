package com.ai.assistance.operit.ui.features.tokenstats

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.collects.PricingCurrency
import com.ai.assistance.operit.data.model.BillingMode
import com.ai.assistance.operit.data.stats.TokenStatsPriceDraft
import com.ai.assistance.operit.data.stats.TokenStatsPriceScope
import com.ai.assistance.operit.data.stats.TokenStatsPriceSetting
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 信息架构重构后弹窗全部回到 M3 默认配色（随主题明暗自动成立），
 * 主色不再作为容器色出现。
 */

internal fun datePickerMillisToLocalDate(utcMidnightMs: Long): java.time.LocalDate =
    Instant.ofEpochMilli(utcMidnightMs).atZone(java.time.ZoneOffset.UTC).toLocalDate()

internal fun customRangeInclusiveEnd(
    startDate: java.time.LocalDate,
    endDate: java.time.LocalDate,
    zone: ZoneId,
): com.ai.assistance.operit.data.stats.TokenStatsTimeRange {
    require(!endDate.isBefore(startDate)) { "end date must not be before start date" }
    val startMs = startDate.atStartOfDay(zone).toInstant().toEpochMilli()
    val endMs = endDate.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    return com.ai.assistance.operit.data.stats.TokenStatsTimeRanges.customRange(startMs, endMs)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TokenStatsDateRangeDialog(
    zone: ZoneId,
    maxRangeDays: Long,
    initialRange: com.ai.assistance.operit.data.stats.TokenStatsTimeRange?,
    onConfirm: (startMs: Long, endMs: Long) -> Boolean,
    onDismiss: () -> Unit,
) {
    var inlineError by remember { mutableStateOf<String?>(null) }
    val initialStartDateMillis = initialRange
        ?.startMs
        ?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
        ?.atStartOfDay(java.time.ZoneOffset.UTC)
        ?.toInstant()
        ?.toEpochMilli()
    val initialEndDateMillis = initialRange
        ?.endMs
        ?.minus(1L)
        ?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
        ?.atStartOfDay(java.time.ZoneOffset.UTC)
        ?.toInstant()
        ?.toEpochMilli()
    val pickerState = rememberDateRangePickerState(
        initialSelectedStartDateMillis = initialStartDateMillis,
        initialSelectedEndDateMillis = initialEndDateMillis,
    )
    LaunchedEffect(
        pickerState.selectedStartDateMillis,
        pickerState.selectedEndDateMillis,
    ) {
        inlineError = null
    }

    val invalidRangeText = stringResource(R.string.token_stats_custom_range_invalid)
    val rangeTooLongText = stringResource(R.string.token_stats_custom_range_too_long)

    DatePickerDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.widthIn(max = 360.dp),
        confirmButton = {
            TextButton(
                enabled =
                    pickerState.selectedStartDateMillis != null &&
                        pickerState.selectedEndDateMillis != null,
                onClick = {
                    val start = pickerState.selectedStartDateMillis ?: return@TextButton
                    val end = pickerState.selectedEndDateMillis ?: return@TextButton
                    val range = customRangeInclusiveEnd(
                        datePickerMillisToLocalDate(start),
                        datePickerMillisToLocalDate(end),
                        zone,
                    )
                    val isUnchangedInitialRange = range == initialRange
                    inlineError =
                        when (validateCustomRange(range.startMs, range.endMs, zone, maxRangeDays)) {
                            CustomRangeValidation.INVALID_BOUNDS -> invalidRangeText
                            CustomRangeValidation.TOO_LONG ->
                                if (isUnchangedInitialRange) null else rangeTooLongText
                            CustomRangeValidation.VALID -> null
                        }
                    if (inlineError == null && onConfirm(range.startMs, range.endMs)) onDismiss()
                },
            ) {
                Text(stringResource(R.string.token_stats_custom_range_confirm))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
            ) {
                Text(stringResource(R.string.settings_cancel))
            }
        },
    ) {
        Column {
            DateRangePicker(
                state = pickerState,
                title = {
                    Text(
                        text = stringResource(R.string.token_stats_date_range),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(start = 24.dp, top = 16.dp),
                    )
                },
                headline = {
                    Text(
                        text = formatDatePickerSelection(
                            pickerState.selectedStartDateMillis,
                            pickerState.selectedEndDateMillis,
                        ),
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(start = 24.dp, end = 24.dp, bottom = 12.dp),
                    )
                },
                showModeToggle = false,
            )
            inlineError?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(start = 24.dp, bottom = 12.dp),
                )
            }
        }
    }
}

private fun formatDatePickerSelection(startMillis: Long?, endMillis: Long?): String {
    if (startMillis == null) return ""
    val start = datePickerMillisToLocalDate(startMillis).format(datePickerSelectionFormatter)
    if (endMillis == null) return start
    val end = datePickerMillisToLocalDate(endMillis).format(datePickerSelectionFormatter)
    return "$start - $end"
}

private val datePickerSelectionFormatter = DateTimeFormatter.ofPattern("yyyy/MM/dd", Locale.getDefault())

@Composable
internal fun PriceSettingsDialog(
    existing: TokenStatsPriceSetting?,
    initialDraft: TokenStatsPriceDraft,
    configurationName: String?,
    onSave: (TokenStatsPriceDraft) -> Unit,
    onDelete: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val scope = initialDraft.scope
    val provider = initialDraft.provider
    val model = initialDraft.model
    val configId = initialDraft.configId.orEmpty()
    val initial = remember(existing, initialDraft) { TokenPriceEditor.open(initialDraft, existing) }
    var editor by remember(existing, initialDraft) { mutableStateOf(initial) }
    val draft = remember(editor, initialDraft) { editor.draft(initialDraft) }
    val rates = remember(draft, initialDraft) { draft.previewPricing(initialDraft) }
    val targetValid = scope != TokenStatsPriceScope.CONFIG || configId.isNotBlank()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.token_stats_pricing_edit)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "$provider · $model",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                if (scope == TokenStatsPriceScope.CONFIG) {
                    Text(
                        text = configurationName.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                HorizontalDivider()
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = editor.billingMode == BillingMode.TOKEN,
                        onClick = { editor = editor.copy(billingMode = BillingMode.TOKEN) },
                        label = { Text(stringResource(R.string.settings_billing_mode_token)) },
                        modifier = Modifier.weight(1f),
                    )
                    FilterChip(
                        selected = editor.billingMode == BillingMode.COUNT,
                        onClick = { editor = editor.copy(billingMode = BillingMode.COUNT) },
                        label = { Text(stringResource(R.string.settings_billing_mode_count)) },
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = editor.currency == PricingCurrency.CNY,
                        onClick = { editor = editor.copy(currency = PricingCurrency.CNY) },
                        label = { Text(stringResource(R.string.token_stats_currency_cny)) },
                        modifier = Modifier.weight(1f),
                    )
                    FilterChip(
                        selected = editor.currency == PricingCurrency.USD,
                        onClick = { editor = editor.copy(currency = PricingCurrency.USD) },
                        label = { Text(stringResource(R.string.token_stats_currency_usd)) },
                        modifier = Modifier.weight(1f),
                    )
                }
                HorizontalDivider()
                if (editor.billingMode == BillingMode.TOKEN) {
                    PriceField(
                        label = stringResource(R.string.token_stats_pricing_input),
                        value = editor.input,
                        currency = editor.currency,
                        hint = priceHint(rates.inputPricePerMillion, rates.inputCurrency, rates.inputRateMissing),
                        onChange = { editor = editor.copy(input = it) },
                    )
                    PriceField(
                        label = stringResource(R.string.token_stats_pricing_cached),
                        value = editor.read,
                        currency = editor.currency,
                        hint = priceHint(rates.cachedInputPricePerMillion, rates.readCurrency, rates.readRateMissing),
                        onChange = { editor = editor.copy(read = it) },
                    )
                    PriceField(
                        label = stringResource(R.string.token_stats_pricing_cache_write),
                        value = editor.write,
                        currency = editor.currency,
                        hint = rates.writeHint(provider, model),
                        onChange = { editor = editor.copy(write = it) },
                    )
                    PriceField(
                        label = stringResource(R.string.token_stats_pricing_output),
                        value = editor.output,
                        currency = editor.currency,
                        hint = priceHint(rates.outputPricePerMillion, rates.outputCurrency, rates.outputRateMissing),
                        onChange = { editor = editor.copy(output = it) },
                    )
                } else {
                    PriceField(
                        label = stringResource(R.string.token_stats_pricing_per_request),
                        value = editor.request,
                        currency = editor.currency,
                        hint = rates.requestHint(),
                        onChange = { editor = editor.copy(request = it) },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = targetValid && editor.valid,
                onClick = {
                    // Even a row with all rates null would pin the currency and billing mode.
                    if (draft != initial.draft(initialDraft)) onSave(draft)
                    onDismiss()
                },
            ) {
                Text(stringResource(R.string.settings_save))
            }
        },
        dismissButton = {
            Row {
                if (existing != null && onDelete != null) {
                    TextButton(
                        onClick = {
                            onDelete()
                            onDismiss()
                        }
                    ) {
                        Text(
                            stringResource(R.string.token_stats_pricing_delete),
                        )
                    }
                    Spacer(Modifier.weight(1f))
                }
                TextButton(
                    onClick = onDismiss,
                ) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        },
    )
}

@Composable
private fun PriceField(
    label: String,
    value: String,
    currency: PricingCurrency,
    hint: String?,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        supportingText = {
            when {
                value.isNotBlank() -> Text(currency.code)
                hint == null -> Text(stringResource(R.string.token_stats_unknown_pricing))
                else -> Text(stringResource(R.string.default_value_format, hint))
            }
        },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}
