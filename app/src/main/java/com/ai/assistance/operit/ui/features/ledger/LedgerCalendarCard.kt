package com.ai.assistance.operit.ui.features.ledger

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.ai.assistance.operit.data.ledger.LedgerDebt
import com.ai.assistance.operit.data.ledger.LedgerLoadState
import com.ai.assistance.operit.data.ledger.LedgerStore
import java.time.LocalDate
import java.time.ZoneId

/** A live projection of the user's wallet; calendar display never creates plans or repayments. */
@Composable
internal fun LedgerCalendarCard(date: LocalDate, zone: ZoneId) {
    val context = LocalContext.current
    val text = ledgerTexts()
    val store = remember(context.applicationContext) { LedgerStore.get(context) }
    val load by store.state.collectAsState()
    // Midnight refreshes may move the calendar, but must not close or move an open wallet draft.
    var openedDate by rememberSaveable { mutableStateOf<String?>(null) }
    var openedZone by rememberSaveable { mutableStateOf(zone.id) }
    LaunchedEffect(store) { store.reload() }

    Card(onClick = { openedZone = zone.id; openedDate = date.toString() }, modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(text.t("钱包 · 当天收支", "Wallet · This day's activity"),
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            when (val ready = load) {
                LedgerLoadState.Loading -> {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(text.t("正在读取钱包", "Loading wallet"), style = MaterialTheme.typography.bodySmall)
                }
                is LedgerLoadState.Failed -> Text(
                    text.t("钱包暂时未能读取，点开后可重新载入。", "Unable to read the wallet. Open it to reload."),
                    color = MaterialTheme.colorScheme.error)
                is LedgerLoadState.Ready -> {
                    val summary = remember(ready, date, zone) { calendarSummary(ready, date, zone) }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(text.t("收入 · ${summary.incomeCount} 笔", "Income · ${summary.incomeCount} entries"),
                                style = MaterialTheme.typography.bodySmall)
                            Text(ledgerAmount(summary.incomeCents), style = MaterialTheme.typography.titleMedium)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(text.t("支出 · ${summary.expenseCount} 笔", "Expense · ${summary.expenseCount} entries"),
                                style = MaterialTheme.typography.bodySmall)
                            Text(ledgerAmount(summary.expenseCents), style = MaterialTheme.typography.titleMedium)
                        }
                    }
                    Text(text.t("共 ${summary.entryCount} 笔记录 · ${zone.id}", "${summary.entryCount} records · ${zone.id}"),
                        style = MaterialTheme.typography.bodySmall)
                    if (summary.dueDebts.isEmpty()) {
                        Text(text.t("这一天没有到期未清的债务。", "No unpaid debts are due on this date."),
                            style = MaterialTheme.typography.bodyMedium)
                    } else {
                        Text(text.t("当天到期未清 ${summary.dueDebts.size} 笔 · 当前还欠 ${ledgerAmount(summary.dueDebts.sumOf { it.second })}",
                            "${summary.dueDebts.size} debts due · Still owed ${ledgerAmount(summary.dueDebts.sumOf { it.second })}"),
                            style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        summary.dueDebts.take(3).forEach { (debt, remaining) ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(debt.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall)
                                Text(ledgerAmount(remaining), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        if (summary.dueDebts.size > 3) Text(
                            text.t("另有 ${summary.dueDebts.size - 3} 笔，可在钱包的债务页查看。",
                                "${summary.dueDebts.size - 3} more. See Debts in the wallet."),
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Text(text.t("点开查看当天账单和当前债务", "Open this day's entries and current debts"),
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }

    openedDate?.let { walletDate ->
        Dialog(onDismissRequest = { openedDate = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                    LedgerPageHeader(text.t("钱包", "Wallet"), enabled = true, onClose = { openedDate = null })
                    // Keep the wallet's LazyColumn bounded inside the already-scrollable calendar sheet.
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        PersonalLedgerScreen(onBack = { openedDate = null }, initialDate = walletDate, initialZoneId = openedZone)
                    }
                }
            }
        }
    }
}

private data class LedgerCalendarSummary(
    val incomeCents: Long,
    val incomeCount: Int,
    val expenseCents: Long,
    val expenseCount: Int,
    val entryCount: Int,
    val dueDebts: List<Pair<LedgerDebt, Long>>
)

private fun calendarSummary(ready: LedgerLoadState.Ready, date: LocalDate, zone: ZoneId): LedgerCalendarSummary {
    val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
    val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    val entries = ready.document.entries.filter { it.at >= start && it.at < end }
    val dueDebts = ready.document.debts.filter { debt ->
        debt.dueAt?.let { it >= start && it < end } == true && ready.projection.debtBalances.getValue(debt.id) > 0
    }.sortedWith(compareBy<LedgerDebt> { it.dueAt }.thenBy { it.name })
        .map { debt -> debt to ready.projection.debtBalances.getValue(debt.id) }
    return LedgerCalendarSummary(
        incomeCents = entries.sumOf { it.incomeCents },
        incomeCount = entries.count { it.incomeCents > 0 },
        expenseCents = entries.sumOf { it.expenseCents },
        expenseCount = entries.count { it.expenseCents > 0 },
        entryCount = entries.size,
        dueDebts = dueDebts
    )
}
