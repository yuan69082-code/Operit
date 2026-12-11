package com.ai.assistance.operit.ui.features.ledger

import android.app.DatePickerDialog
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.data.ledger.LedgerAccount
import com.ai.assistance.operit.data.ledger.LedgerAnalytics
import com.ai.assistance.operit.data.ledger.LedgerCodec
import com.ai.assistance.operit.data.ledger.LedgerDebt
import com.ai.assistance.operit.data.ledger.LedgerDocument
import com.ai.assistance.operit.data.ledger.LedgerEntry
import com.ai.assistance.operit.data.ledger.LedgerEntryKind
import com.ai.assistance.operit.data.ledger.LedgerLoadState
import com.ai.assistance.operit.data.ledger.LedgerNotifications
import com.ai.assistance.operit.data.ledger.LedgerStore
import com.ai.assistance.operit.data.ledger.LedgerWish
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.UUID

private sealed interface LedgerEditor {
    data class Account(val snapshot: LedgerLoadState.Ready, val value: LedgerAccount?) : LedgerEditor
    data class Debt(val snapshot: LedgerLoadState.Ready, val value: LedgerDebt?) : LedgerEditor
    data class Wish(val snapshot: LedgerLoadState.Ready, val value: LedgerWish?) : LedgerEditor
    data class Participation(val snapshot: LedgerLoadState.Ready) : LedgerEditor
    data class Entry(val snapshot: LedgerLoadState.Ready, val value: LedgerEntry?, val kind: LedgerEntryKind,
                     val debtId: String? = null, val wishId: String? = null) : LedgerEditor
}

private data class LedgerImport(val json: String, val expectedRevision: Long, val document: LedgerDocument)

/** A user-owned destination; assistant access requires a separate, explicit binding. */
@Composable
fun PersonalLedgerScreen(onBack: () -> Unit, initialDate: String? = null, initialZoneId: String? = null) {
    val context = LocalContext.current
    val text = ledgerTexts()
    val store = remember(context.applicationContext) { LedgerStore.get(context) }
    val load by store.state.collectAsState()
    val notificationError by LedgerNotifications.error.collectAsState()
    val scope = rememberCoroutineScope()
    val actions = remember(scope, text) { LedgerActions(scope, text) }
    var page by rememberSaveable { mutableStateOf("home") }
    var editor by remember { mutableStateOf<LedgerEditor?>(null) }
    var more by remember { mutableStateOf(false) }
    var importRevision by remember { mutableStateOf<Long?>(null) }
    var pendingImport by remember { mutableStateOf<LedgerImport?>(null) }
    val editingToken = remember { UUID.randomUUID().toString() }
    val editing = editor != null || pendingImport != null

    DisposableEffect(context.applicationContext, editingToken, editing) {
        LedgerNotifications.setEditing(context.applicationContext, editingToken, editing)
        onDispose { LedgerNotifications.setEditing(context.applicationContext, editingToken, false) }
    }

    LaunchedEffect(store) { store.reload() }
    BackHandler(enabled = page != "home" && editor == null && !actions.busy) { page = "home" }

    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) actions.run(action = {
            val json = store.exportJson()
            val stream = requireNotNull(context.contentResolver.openOutputStream(uri, "wt")) { "无法打开备份文件" }
            stream.bufferedWriter(Charsets.UTF_8).use { it.write(json) }
        }, completed = { actions.inform(text.t("钱包数据已导出。", "Wallet data exported.")) })
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            val expectedRevision = importRevision
            var prepared: LedgerImport? = null
            actions.run(action = {
                requireNotNull(expectedRevision) { "导入选择已过期，请重新选择文件" }
                val stream = requireNotNull(context.contentResolver.openInputStream(uri)) { "无法读取所选文件" }
                val bytes = stream.use { input ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        require(output.size() + count <= LedgerCodec.MAX_IMPORT_BYTES) { "钱包备份文件不能超过 8 MiB" }
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                }
                val json = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
                prepared = LedgerImport(json, expectedRevision, LedgerCodec.decode(json))
            }, completed = { pendingImport = requireNotNull(prepared) })
        }
    }

    fun open(value: LedgerEditor) { actions.clear(); editor = value }
    Column(Modifier.fillMaxSize().background(Brush.verticalGradient(ledgerWalletColors().background))) {
        if (actions.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        actions.error?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.error) }
        actions.notice?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.primary) }
        if (load is LedgerLoadState.Ready && notificationError != null) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text.t("变动提醒暂未完成。", "Change reminders are still pending."),
                Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            TextButton(enabled = !actions.busy, onClick = { LedgerNotifications.schedule(context.applicationContext) }) {
                Text(text.t("重试提醒", "Retry reminder"))
            }
        }
        when (val ready = load) {
            LedgerLoadState.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            is LedgerLoadState.Failed -> Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(text.t("钱包暂时无法打开", "Unable to open the wallet"), style = MaterialTheme.typography.titleLarge)
                Text(ready.message.take(500), color = MaterialTheme.colorScheme.error)
                Text(text.t("原钱包数据仍保留，请重新载入。", "Your original wallet data has been kept. Please reload."))
                Button(enabled = !actions.busy, onClick = { actions.run({ store.reload() }) }) { Text(text.t("重新载入", "Reload")) }
                TextButton(onClick = onBack) { Text(text.t("返回", "Back")) }
            }
            is LedgerLoadState.Ready -> {
                val addEntry: (LedgerEntryKind, String?, String?) -> Unit = { kind, debt, wish ->
                    open(LedgerEditor.Entry(ready, null, kind, debt, wish))
                }
                val editEntry: (LedgerEntry) -> Unit = { open(LedgerEditor.Entry(ready, it, it.kind)) }
                when (page) {
                    "accounts" -> LedgerAccountsPage(ready, actions,
                        onEdit = { open(LedgerEditor.Account(ready, it)) }, onClose = { page = "home" })
                    "debts" -> LedgerDebtsPage(ready, actions,
                        onEdit = { open(LedgerEditor.Debt(ready, it)) }, onEntry = addEntry,
                        onEditEntry = editEntry, onClose = { page = "home" })
                    "wishes" -> LedgerWishesPage(ready, actions,
                        onEdit = { open(LedgerEditor.Wish(ready, it)) }, onEntry = addEntry,
                        onEditEntry = editEntry, onClose = { page = "home" })
                    else -> {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(enabled = !actions.busy, onClick = { page = "accounts" }) { Text(text.t("账户", "Accounts")) }
                            Spacer(Modifier.weight(1f))
                            TextButton(enabled = !actions.busy, onClick = { page = "wishes" }) {
                                Icon(Icons.Default.StarBorder, null)
                                Spacer(Modifier.width(4.dp))
                                Text(text.t("愿望清单", "Wishes"))
                            }
                            Box {
                                IconButton(enabled = !actions.busy, onClick = { more = true }) { Icon(Icons.Default.MoreVert, text.t("钱包备份", "Wallet backup")) }
                                DropdownMenu(expanded = more, onDismissRequest = { more = false }) {
                                    DropdownMenuItem(text = { Text(text.t("导出钱包", "Export wallet")) }, onClick = {
                                        more = false; export.launch("operit-ledger-${LocalDate.now()}.json")
                                    })
                                    DropdownMenuItem(text = { Text(text.t("导入钱包", "Import wallet")) }, onClick = {
                                        more = false; importRevision = ready.document.revision; importer.launch("application/json")
                                    })
                                }
                            }
                        }
                        LedgerHome(ready, actions, initialDate, initialZoneId,
                            onAdd = { if (ready.document.accounts.isEmpty()) page = "accounts" else addEntry(LedgerEntryKind.EXPENSE, null, null) },
                            onParticipation = { open(LedgerEditor.Participation(ready)) },
                            onDebt = { page = "debts" }, onAccount = { page = "accounts" }, onEdit = editEntry)
                    }
                }
            }
        }
    }
    editor?.let { draft -> key(draft) {
        when (draft) {
            is LedgerEditor.Account -> LedgerAccountEditor(draft.snapshot, store, actions, draft.value) { editor = null }
            is LedgerEditor.Debt -> LedgerDebtEditor(draft.snapshot, store, actions, draft.value) { editor = null }
            is LedgerEditor.Wish -> LedgerWishEditor(draft.snapshot, store, actions, draft.value) { editor = null }
            is LedgerEditor.Participation -> LedgerParticipationEditor(draft.snapshot, store, actions) { editor = null }
            is LedgerEditor.Entry -> LedgerEntryEditor(draft.snapshot, store, actions, draft.value,
                draft.kind, draft.debtId, draft.wishId) { editor = null }
        }
    } }
    pendingImport?.let { candidate ->
        AlertDialog(onDismissRequest = { if (!actions.busy) pendingImport = null },
            title = { Text(text.t("替换当前钱包数据？", "Replace this wallet's data?")) },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text.t("所选文件：${candidate.document.accounts.size} 个账户、${candidate.document.entries.size} 笔记录。",
                    "Selected file: ${candidate.document.accounts.size} accounts and ${candidate.document.entries.size} entries."))
                Text(text.t("这会用所选文件替换当前钱包数据，不会合并记录。导入前会保留原钱包备份；文件不完整或校验失败时不替换。",
                    "This replaces the current wallet data; entries are not merged. A copy of the current wallet is kept before importing. Invalid files are not imported."))
                actions.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            } },
            dismissButton = { TextButton(enabled = !actions.busy, onClick = { pendingImport = null }) { Text(text.t("取消", "Cancel")) } },
            confirmButton = { Button(enabled = !actions.busy, onClick = { actions.run(
                action = { store.importJson(candidate.json, candidate.expectedRevision) },
                completed = { pendingImport = null; editor = null; page = "home"; actions.inform(text.t("钱包数据已导入。", "Wallet data imported.")) })
            }) { Text(text.t("确认替换", "Replace")) } })
    }
}

@Composable
private fun LedgerHome(ready: LedgerLoadState.Ready, actions: LedgerActions, initialDate: String?, initialZoneId: String?, onAdd: () -> Unit,
                       onParticipation: () -> Unit, onDebt: () -> Unit, onAccount: () -> Unit, onEdit: (LedgerEntry) -> Unit) {
    val context = LocalContext.current
    val text = ledgerTexts()
    val colors = ledgerWalletColors()
    val zone = remember(initialZoneId) { if (initialZoneId == null) ZoneId.systemDefault() else ZoneId.of(initialZoneId) }
    val today = LocalDate.now(zone)
    var mode by rememberSaveable(initialDate, initialZoneId) { mutableStateOf(if (initialDate == null) "month" else "day") }
    var selectedDay by rememberSaveable(initialDate, initialZoneId) { mutableStateOf(initialDate ?: today.toString()) }
    var filter by rememberSaveable { mutableStateOf("all") }
    val date = LocalDate.parse(selectedDay)
    val start = (if (mode == "day") date else date.withDayOfMonth(1)).atStartOfDay(zone).toInstant().toEpochMilli()
    val end = (if (mode == "day") date.plusDays(1) else date.withDayOfMonth(1).plusMonths(1)).atStartOfDay(zone).toInstant().toEpochMilli()
    val period = remember(ready.document.revision, start, end) { ready.document.entries.filter { it.at >= start && it.at < end }.sortedByDescending { it.at } }
    val income = period.sumOf { it.incomeCents }
    val expenses = period.sumOf { it.expenseCents }
    val incomeChart = filter == "income"
    val categoryRows = remember(period, incomeChart) { LedgerAnalytics.categoryTotals(period, incomeChart) }
    var selectedCategory by rememberSaveable(start, end, incomeChart) { mutableStateOf<String?>(null) }
    val activeCategory = selectedCategory?.takeIf { key -> categoryRows.any { it.category == key } }
    LaunchedEffect(categoryRows, selectedCategory) {
        if (selectedCategory != null && activeCategory == null) selectedCategory = null
    }
    val entries = period.filter { entry ->
        val matchesType = when (filter) { "income" -> entry.incomeCents > 0; "expense" -> entry.expenseCents > 0; else -> true }
        matchesType && (activeCategory == null || LedgerAnalytics.categoryKey(entry) == activeCategory)
    }
    fun selectType(type: String) { selectedCategory = null; filter = type }
    fun selectPeriod(nextMode: String, nextDay: LocalDate) {
        selectedCategory = null; mode = nextMode; selectedDay = nextDay.toString()
    }
    fun pick(asMonth: Boolean) {
        DatePickerDialog(context, { _, year, month, day ->
            selectPeriod(if (asMonth) "month" else "day", LocalDate.of(year, month + 1, day))
        }, date.year, date.monthValue - 1, date.dayOfMonth).apply {
            setTitle(text.t(if (asMonth) "选择要查看的月份（点该月任一天）" else "选择日期",
                if (asMonth) "Choose any day in the month" else "Choose date"))
        }.show()
    }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                LedgerBalanceCard(ready, !actions.busy, onAccount)
            }
            item {
                LedgerSummaryCards(expenses, income, ready.projection.totalDebt, filter, !actions.busy,
                    onExpense = { selectType("expense") }, onIncome = { selectType("income") }, onDebt = onDebt)
            }
            item { LedgerParticipationStrip(ready.participation, !actions.busy, onParticipation) }
            item {
                Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp), border = BorderStroke(1.dp, colors.border),
                    colors = CardDefaults.cardColors(containerColor = colors.card)) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(mode == "day" && date == today, { selectPeriod("day", today) }, enabled = !actions.busy, label = { Text(text.t("今天", "Today")) })
                            FilterChip(mode == "month" && YearMonth.from(date) == YearMonth.from(today), { selectPeriod("month", today) }, enabled = !actions.busy, label = { Text(text.t("本月", "This month")) })
                            FilterChip(false, { pick(false) }, enabled = !actions.busy, label = { Text(text.t("选日", "Day")) })
                            FilterChip(false, { pick(true) }, enabled = !actions.busy, label = { Text(text.t("选月", "Month")) })
                        }
                        Text(if (mode == "day") selectedDay else YearMonth.from(date).toString(), style = MaterialTheme.typography.titleMedium)
                        if (zone != ZoneId.systemDefault()) Text(text.t("查看时区：${zone.id}", "Viewing time zone: ${zone.id}"),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(text.t("收支与圆环按所选时间；余额和债务显示当前金额。", "Income, expenses and the chart use this period. Balance and debt show current amounts."),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (ready.document.accounts.isEmpty()) item {
                Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(text.t("先告诉钱包，钱放在哪里", "Start with your accounts"), style = MaterialTheme.typography.titleMedium)
                    Text(text.t("添加银行卡、微信零钱或现金，并填入开始记账时的余额。期初余额不算本月收入。", "Add a bank, wallet or cash account and its opening balance. Opening money is not this month's income."))
                    Button(onClick = onAccount) { Text(text.t("添加账户", "Add account")) }
                } }
            }
            item {
                LedgerCategoryChart(categoryRows, incomeChart, activeCategory, !actions.busy) { category ->
                    if (category != null) filter = if (incomeChart) "income" else "expense"
                    selectedCategory = category
                }
            }
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(text.t("明细", "Entries"), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton(enabled = !actions.busy, onClick = { selectType("all") }) { Text(text.t("全部明细", "All entries")) }
                }
                if (activeCategory != null) Text(text.t("只看：", "Showing: ") + ledgerCategoryLabel(activeCategory, text),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                if (entries.isEmpty()) Text(text.t("这段时间还没有对应记录。", "No matching entries in this period."), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(entries, key = { it.id }) { entry ->
                LedgerEntryCard(entry, ready, !actions.busy, expenseOnly = filter == "expense", zone = zone) { onEdit(entry) }
            }
            item { Text(text.t("钱包数据保存在这台手机，可从右上角导出备份。", "Wallet data is stored on this phone. Export a backup from the top-right menu."),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
            Button(onClick = onAdd, enabled = !actions.busy, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                shape = RoundedCornerShape(28.dp), contentPadding = PaddingValues(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = colors.action, contentColor = MaterialTheme.colorScheme.onSurface)) {
                Icon(Icons.Default.Add, null)
                Spacer(Modifier.width(8.dp))
                Text(text.t("记一笔", "Add entry"), style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

@Composable
internal fun LedgerEntryCard(entry: LedgerEntry, ready: LedgerLoadState.Ready, enabled: Boolean,
                             expenseOnly: Boolean = false, zone: ZoneId = ZoneId.systemDefault(), onClick: () -> Unit) {
    val text = ledgerTexts()
    val amount = when {
        expenseOnly -> entry.expenseCents
        entry.kind == LedgerEntryKind.REPAY -> entry.amountCents + entry.feeCents
        else -> entry.amountCents
    }
    val prefix = when {
        expenseOnly -> "−"
        entry.kind in setOf(LedgerEntryKind.INCOME, LedgerEntryKind.BORROW) -> "+"
        entry.kind in setOf(LedgerEntryKind.EXPENSE, LedgerEntryKind.CREDIT_EXPENSE, LedgerEntryKind.REPAY) -> "−"
        else -> ""
    }
    val account = ready.document.accounts.firstOrNull { it.id == entry.accountId }?.name
    val destination = ready.document.accounts.firstOrNull { it.id == entry.toAccountId }?.name
    val debt = ready.document.debts.firstOrNull { it.id == entry.debtId }?.name
    val wish = ready.document.wishes.firstOrNull { it.id == entry.wishId }?.name
    Card(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(entry.title.ifBlank { text.kind(entry.kind) }, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.width(10.dp))
                Text(prefix + ledgerAmount(amount), style = MaterialTheme.typography.titleSmall,
                    color = if (entry.kind == LedgerEntryKind.INCOME) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
            }
            Text(ledgerDate(entry.at, zone = zone) + " · " + text.kind(entry.kind), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (entry.category.isNotBlank()) Text(entry.category, style = MaterialTheme.typography.bodyMedium)
            val location = listOfNotNull(account, destination?.let { text.t("转入 $it", "To $it") }, debt, wish).joinToString(" · ")
            if (location.isNotBlank()) Text(location, style = MaterialTheme.typography.bodySmall)
            if (entry.counterparty.isNotBlank() || entry.method.isNotBlank()) Text(listOf(entry.counterparty, entry.method).filter { it.isNotBlank() }.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
            if (entry.kind == LedgerEntryKind.REPAY && entry.feeCents > 0) Text(
                if (expenseOnly) text.t("本行仅计费用；还款本金 ${ledgerAmount(entry.amountCents)}", "Fees shown here; principal ${ledgerAmount(entry.amountCents)}")
                else text.t("其中本金 ${ledgerAmount(entry.amountCents)} · 利息 / 手续费 ${ledgerAmount(entry.feeCents)}", "Principal ${ledgerAmount(entry.amountCents)} · Interest / fees ${ledgerAmount(entry.feeCents)}"),
                style = MaterialTheme.typography.bodySmall)
            if (entry.note.isNotBlank()) Text(entry.note, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun LedgerPageHeader(title: String, enabled: Boolean, onClose: () -> Unit, action: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onClose, enabled = enabled) { Icon(Icons.AutoMirrored.Filled.ArrowBack, ledgerTexts().t("返回钱包", "Back to wallet")) }
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
        action()
    }
}
