package com.ai.assistance.operit.ui.features.ledger

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.data.ledger.LedgerEntryKind
import com.ai.assistance.operit.data.ledger.LedgerMoney
import com.ai.assistance.operit.util.AppLogger
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class LedgerTexts(val chinese: Boolean) {
    fun t(zh: String, en: String): String = if (chinese) zh else en

    fun kind(kind: LedgerEntryKind): String = when (kind) {
        LedgerEntryKind.INCOME -> t("收入", "Income")
        LedgerEntryKind.EXPENSE -> t("支出", "Expense")
        LedgerEntryKind.CREDIT_EXPENSE -> t("赊账消费", "Credit purchase")
        LedgerEntryKind.BORROW -> t("借款", "Borrow")
        LedgerEntryKind.REPAY -> t("还款", "Repay")
        LedgerEntryKind.TRANSFER -> t("账户转账", "Transfer")
        LedgerEntryKind.RESERVE -> t("存入预留", "Reserve")
        LedgerEntryKind.RELEASE -> t("取出预留", "Release")
    }
}

@Composable
internal fun ledgerTexts(): LedgerTexts {
    val chinese = LocalConfiguration.current.locales[0].language == "zh"
    return remember(chinese) { LedgerTexts(chinese) }
}

/** Keep drafts open until their original revision has been committed successfully. */
@Stable
internal class LedgerActions(private val scope: CoroutineScope, private val text: LedgerTexts) {
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var notice by mutableStateOf<String?>(null)
        private set

    fun clear() { error = null; notice = null }

    fun run(action: suspend () -> Unit, completed: () -> Unit = {}) {
        if (busy) return
        busy = true
        clear()
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
                completed()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AppLogger.e("PersonalLedger", "Ledger operation failed: ${failure.javaClass.simpleName}")
                val detail = failure.message?.take(500)
                error = text.t("操作未完成", "Operation did not complete") +
                    if (detail.isNullOrBlank()) " (${failure.javaClass.simpleName})" else ": $detail"
            } finally {
                busy = false
            }
        }
    }

    fun inform(value: String) { notice = value }
}

internal fun ledgerAmount(cents: Long): String = "¥${LedgerMoney.format(cents)}"

internal fun ledgerDate(at: Long, pattern: String = "yyyy-MM-dd HH:mm", zone: ZoneId = ZoneId.systemDefault()): String =
    Instant.ofEpochMilli(at).atZone(zone).format(DateTimeFormatter.ofPattern(pattern))

@Composable
internal fun LedgerForm(
    title: String,
    actions: LedgerActions,
    onClose: () -> Unit,
    onSave: () -> Unit,
    saveLabel: String? = null,
    saveEnabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val text = ledgerTexts()
    AlertDialog(
        onDismissRequest = { if (!actions.busy) onClose() },
        title = { Text(title) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                content()
                if (actions.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                actions.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        dismissButton = { TextButton(onClick = onClose, enabled = !actions.busy) { Text(text.t("取消", "Cancel")) } },
        confirmButton = { Button(onClick = onSave, enabled = !actions.busy && saveEnabled) { Text(saveLabel ?: text.t("保存", "Save")) } },
    )
}

@Composable
internal fun LedgerDeleteDialog(
    title: String,
    message: String,
    actions: LedgerActions,
    onClose: () -> Unit,
    onDelete: () -> Unit,
) {
    val text = ledgerTexts()
    AlertDialog(
        onDismissRequest = { if (!actions.busy) onClose() },
        title = { Text(title) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(message)
            actions.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        dismissButton = { TextButton(onClick = onClose, enabled = !actions.busy) { Text(text.t("取消", "Cancel")) } },
        confirmButton = { TextButton(onClick = onDelete, enabled = !actions.busy) { Text(text.t("删除", "Delete"), color = MaterialTheme.colorScheme.error) } },
    )
}

@Composable
internal fun LedgerField(value: String, onChange: (String) -> Unit, label: String,
                         enabled: Boolean, money: Boolean = false, singleLine: Boolean = true) {
    OutlinedTextField(value = value, onValueChange = onChange, label = { Text(label) },
        modifier = Modifier.fillMaxWidth(), enabled = enabled, singleLine = singleLine,
        keyboardOptions = KeyboardOptions(keyboardType = if (money) KeyboardType.Decimal else KeyboardType.Text))
}

@Composable
internal fun LedgerChoices(label: String, choices: List<Pair<String, String>>, selected: String?,
                           enabled: Boolean, onSelect: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            choices.forEach { (id, name) ->
                FilterChip(selected = selected == id, onClick = { onSelect(id) }, enabled = enabled,
                    label = { Text(name) })
            }
        }
    }
}

@Composable
internal fun LedgerDateTime(at: Long, enabled: Boolean, onChange: (Long) -> Unit) {
    val context = LocalContext.current
    val text = ledgerTexts()
    val current = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault())
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        TextButton(enabled = enabled, onClick = {
            DatePickerDialog(context, { _, year, month, day ->
                onChange(LocalDate.of(year, month + 1, day).atTime(current.toLocalTime())
                    .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
            }, current.year, current.monthValue - 1, current.dayOfMonth).show()
        }) { Text(ledgerDate(at, "yyyy-MM-dd")) }
        TextButton(enabled = enabled, onClick = {
            TimePickerDialog(context, { _, hour, minute ->
                onChange(current.withHour(hour).withMinute(minute).withSecond(0).withNano(0).toInstant().toEpochMilli())
            }, current.hour, current.minute, true).show()
        }) { Text(ledgerDate(at, "HH:mm")) }
    }
    Text(text.t("选择实际发生的时间，可以补记以前的账。", "Choose when this happened; past entries are supported."),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
