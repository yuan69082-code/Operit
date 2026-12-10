package com.ai.assistance.operit.ui.features.ledger

import android.app.DatePickerDialog
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.data.ledger.LedgerAccount
import com.ai.assistance.operit.data.ledger.LedgerDebt
import com.ai.assistance.operit.data.ledger.LedgerEntry
import com.ai.assistance.operit.data.ledger.LedgerEntryKind
import com.ai.assistance.operit.data.ledger.LedgerLoadState
import com.ai.assistance.operit.data.ledger.LedgerMoney
import com.ai.assistance.operit.data.ledger.LedgerStore
import com.ai.assistance.operit.data.ledger.LedgerWish
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

@Composable
internal fun LedgerAccountsPage(ready: LedgerLoadState.Ready, actions: LedgerActions,
                                onEdit: (LedgerAccount?) -> Unit, onClose: () -> Unit) {
    val text = ledgerTexts()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { LedgerPageHeader(text.t("我的账户", "My accounts"), !actions.busy, onClose) {
            TextButton(enabled = !actions.busy, onClick = { onEdit(null) }) { Text(text.t("添加", "Add")) }
        } }
        item { Text(text.t("账户表示钱实际放在哪里，例如工资卡、微信零钱、支付宝余额、现金。支付方式在记账时单独填写。",
            "Accounts are where money is actually held: bank cards, wallet balances or cash. Payment methods are recorded separately."),
            color = MaterialTheme.colorScheme.onSurfaceVariant) }
        if (ready.document.accounts.isEmpty()) item {
            Button(onClick = { onEdit(null) }, enabled = !actions.busy) { Text(text.t("添加第一个账户", "Add your first account")) }
        }
        items(ready.document.accounts, key = { it.id }) { account ->
            val balance = ready.projection.accountBalances.getValue(account.id)
            val reserved = ready.projection.reservations.values.sumOf { it[account.id] ?: 0L }
            Card(onClick = { onEdit(account) }, enabled = !actions.busy, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp)) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(account.name, style = MaterialTheme.typography.titleMedium)
                    Text(ledgerAmount(balance), style = MaterialTheme.typography.headlineSmall)
                    Text(text.t("愿望已预留 ${ledgerAmount(reserved)} · 未预留 ${ledgerAmount(balance - reserved)}",
                        "Reserved ${ledgerAmount(reserved)} · Unreserved ${ledgerAmount(balance - reserved)}"), style = MaterialTheme.typography.bodyMedium)
                    Text(text.t("期初余额 ${ledgerAmount(account.openingCents)} · 点此修改", "Opening balance ${ledgerAmount(account.openingCents)} · Tap to edit"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
internal fun LedgerDebtsPage(ready: LedgerLoadState.Ready, actions: LedgerActions,
                             onEdit: (LedgerDebt?) -> Unit,
                             onEntry: (LedgerEntryKind, String?, String?) -> Unit,
                             onEditEntry: (LedgerEntry) -> Unit, onClose: () -> Unit) {
    val text = ledgerTexts()
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    val selected = ready.document.debts.firstOrNull { it.id == selectedId }
    LaunchedEffect(ready.document.revision, selectedId) {
        if (selectedId != null && selected == null) selectedId = null
    }
    BackHandler(enabled = selected != null && !actions.busy) { selectedId = null }
    val rows = ready.document.entries.filter { it.debtId == selected?.id && selected != null }.sortedByDescending { it.at }
    val monthStart = LocalDate.now().withDayOfMonth(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
    val monthly = ready.document.entries.filter { it.at >= monthStart && it.debtId != null }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { LedgerPageHeader(selected?.name ?: text.t("债务", "Debts"), !actions.busy,
            onClose = { if (selected != null) selectedId = null else onClose() }) {
            TextButton(enabled = !actions.busy, onClick = { onEdit(selected) }) { Text(if (selected == null) text.t("添加", "Add") else text.t("编辑", "Edit")) }
        } }
        if (selected == null) {
            item { Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp)) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(text.t("当前总待还", "Total currently owed"), style = MaterialTheme.typography.titleMedium)
                    Text(ledgerAmount(ready.projection.totalDebt), style = MaterialTheme.typography.headlineLarge)
                    Text(text.t("本月借入 ${ledgerAmount(monthly.filter { it.kind == LedgerEntryKind.BORROW }.sumOf { it.amountCents })}",
                        "Borrowed this month ${ledgerAmount(monthly.filter { it.kind == LedgerEntryKind.BORROW }.sumOf { it.amountCents })}"))
                    Text(text.t("本月已还本金 ${ledgerAmount(monthly.filter { it.kind == LedgerEntryKind.REPAY }.sumOf { it.amountCents })}",
                        "Principal repaid this month ${ledgerAmount(monthly.filter { it.kind == LedgerEntryKind.REPAY }.sumOf { it.amountCents })}"))
                }
            } }
            item { Text(text.t("已有欠款填期初欠款；新借到的钱请记“借款”，余额和债务会一起增加。", "Enter existing debt as an opening amount. Record new borrowing as a loan entry so cash and debt increase together."),
                color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (ready.document.debts.isEmpty()) item { Button(onClick = { onEdit(null) }, enabled = !actions.busy) { Text(text.t("登记第一笔债务", "Add your first debt")) } }
            items(ready.document.debts, key = { it.id }) { debt ->
                Card(onClick = { selectedId = debt.id }, enabled = !actions.busy, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(debt.name, style = MaterialTheme.typography.titleMedium)
                        Text(text.t("待还 ", "Owed ") + ledgerAmount(ready.projection.debtBalances.getValue(debt.id)), style = MaterialTheme.typography.titleLarge)
                        debt.dueAt?.let { Text(text.t("还款日期：", "Due: ") + ledgerDate(it, "yyyy-MM-dd"), style = MaterialTheme.typography.bodySmall) }
                        Text(text.t("查看借款、消费与还款明细", "View borrowing, purchases and repayments"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        } else {
            item {
                Text(text.t("当前待还 ", "Currently owed ") + ledgerAmount(ready.projection.debtBalances.getValue(selected.id)), style = MaterialTheme.typography.headlineMedium)
                Text(text.t("期初欠款 ", "Opening debt ") + ledgerAmount(selected.openingCents), style = MaterialTheme.typography.bodyMedium)
                selected.dueAt?.let { Text(text.t("还款日期：", "Due: ") + ledgerDate(it, "yyyy-MM-dd")) }
                if (selected.note.isNotBlank()) Text(selected.note)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !actions.busy, onClick = { onEntry(LedgerEntryKind.REPAY, selected.id, null) }) { Text(text.t("还一笔", "Repay")) }
                    TextButton(enabled = !actions.busy, onClick = { onEntry(LedgerEntryKind.BORROW, selected.id, null) }) { Text(text.t("借一笔", "Borrow")) }
                    TextButton(enabled = !actions.busy, onClick = { onEntry(LedgerEntryKind.CREDIT_EXPENSE, selected.id, null) }) { Text(text.t("记消费", "Purchase")) }
                }
            }
            item { Text(text.t("全部明细", "All entries"), style = MaterialTheme.typography.titleMedium)
                if (rows.isEmpty()) Text(text.t("暂无借还记录。", "No debt entries yet."), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            items(rows, key = { it.id }) { entry -> LedgerEntryCard(entry, ready, !actions.busy) { onEditEntry(entry) } }
        }
    }
}

@Composable
internal fun LedgerWishesPage(ready: LedgerLoadState.Ready, actions: LedgerActions,
                              onEdit: (LedgerWish?) -> Unit,
                              onEntry: (LedgerEntryKind, String?, String?) -> Unit,
                              onEditEntry: (LedgerEntry) -> Unit, onClose: () -> Unit) {
    val text = ledgerTexts()
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    val selected = ready.document.wishes.firstOrNull { it.id == selectedId }
    LaunchedEffect(ready.document.revision, selectedId) {
        if (selectedId != null && selected == null) selectedId = null
    }
    BackHandler(enabled = selected != null && !actions.busy) { selectedId = null }
    val rows = ready.document.entries.filter { it.wishId == selected?.id && selected != null }.sortedByDescending { it.at }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { LedgerPageHeader(selected?.name ?: text.t("愿望清单", "Wishlist"), !actions.busy,
            onClose = { if (selected != null) selectedId = null else onClose() }) {
            TextButton(enabled = !actions.busy, onClick = { onEdit(selected) }) { Text(if (selected == null) text.t("添加", "Add") else text.t("编辑", "Edit")) }
        } }
        if (selected == null) {
            item { Text(text.t("给想要的东西慢慢留钱。预留仍属于你的余额；购买时先取出相应预留，再记实际支出。",
                "Set money aside for what you want. Reservations remain part of your balance. Release a reservation before recording the actual purchase."),
                color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (ready.document.wishes.isEmpty()) item { Button(onClick = { onEdit(null) }, enabled = !actions.busy) { Text(text.t("写下第一个愿望", "Add your first wish")) } }
            items(ready.document.wishes, key = { it.id }) { wish ->
                Card(onClick = { selectedId = wish.id }, enabled = !actions.busy, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp)) {
                    LedgerWishSummary(wish, ready, Modifier.padding(18.dp))
                }
            }
        } else {
            item { LedgerWishSummary(selected, ready, Modifier.padding(vertical = 8.dp)) }
            item {
                if (selected.note.isNotBlank()) Text(selected.note)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !actions.busy, onClick = { onEntry(LedgerEntryKind.RESERVE, null, selected.id) }) { Text(text.t("存一笔预留", "Reserve money")) }
                    TextButton(enabled = !actions.busy, onClick = { onEntry(LedgerEntryKind.RELEASE, null, selected.id) }) { Text(text.t("取出预留", "Release money")) }
                }
                Text(text.t("每次存取只改变这笔钱的用途，不会从总余额重复扣除。", "Reserving and releasing only change the purpose of funds, not your cash balance."),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            item { Text(text.t("存取记录", "Reservation history"), style = MaterialTheme.typography.titleMedium)
                if (rows.isEmpty()) Text(text.t("还没有预留，选好账户后就能存第一笔。", "No money reserved yet. Choose an account to get started."), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            items(rows, key = { it.id }) { entry -> LedgerEntryCard(entry, ready, !actions.busy) { onEditEntry(entry) } }
        }
    }
}

@Composable
private fun LedgerWishSummary(wish: LedgerWish, ready: LedgerLoadState.Ready, modifier: Modifier) {
    val text = ledgerTexts()
    val saved = ready.projection.wishBalances.getValue(wish.id)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Text(wish.name, style = MaterialTheme.typography.titleLarge)
        Text(text.t("已预留 ${ledgerAmount(saved)} / 目标 ${ledgerAmount(wish.targetCents)}",
            "Reserved ${ledgerAmount(saved)} / Goal ${ledgerAmount(wish.targetCents)}"), style = MaterialTheme.typography.bodyLarge)
        // Floating point is used only for painting the progress bar, never for accounting.
        LinearProgressIndicator(progress = { (saved.toDouble() / wish.targetCents.toDouble()).coerceIn(0.0, 1.0).toFloat() }, modifier = Modifier.fillMaxWidth())
        Text(if (saved >= wish.targetCents) text.t("已经存够了", "Goal funded")
            else text.t("还差 ${ledgerAmount(wish.targetCents - saved)}", "Still needed ${ledgerAmount(wish.targetCents - saved)}"),
            color = MaterialTheme.colorScheme.primary)
        val locations = ready.projection.reservations.getValue(wish.id)
        if (locations.isEmpty()) Text(text.t("尚未指定存放账户", "No funds reserved in an account yet"), style = MaterialTheme.typography.bodySmall)
        locations.forEach { (accountId, amount) ->
            val account = ready.document.accounts.first { it.id == accountId }
            Text("${account.name} · ${ledgerAmount(amount)}", style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
internal fun LedgerAccountEditor(snapshot: LedgerLoadState.Ready, store: LedgerStore, actions: LedgerActions,
                                  original: LedgerAccount?, onClose: () -> Unit) {
    val text = ledgerTexts()
    val id = remember { original?.id ?: UUID.randomUUID().toString() }
    var name by remember { mutableStateOf(original?.name.orEmpty()) }
    var opening by remember { mutableStateOf(LedgerMoney.format(original?.openingCents ?: 0)) }
    var deleting by remember { mutableStateOf(false) }
    LedgerForm(if (original == null) text.t("添加账户", "Add account") else text.t("修改账户", "Edit account"), actions, onClose,
        onSave = { actions.run({ store.saveAccount(LedgerAccount(id, name.trim(), LedgerMoney.parse(opening)), snapshot.document.revision) }, onClose) }) {
        LedgerField(name, { name = it }, text.t("账户名称，如工资卡、微信零钱", "Account name, e.g. bank or wallet"), !actions.busy)
        LedgerField(opening, { opening = it }, text.t("开始记账前已有余额（元）", "Opening balance (CNY)"), !actions.busy, money = true)
        Text(text.t("填开始记账时账户里已有的钱，不填信用额度。后来的收入、支出请通过“记一笔”记录。",
            "Enter money already held before your entries, not a credit limit. Record later income and spending as entries."), style = MaterialTheme.typography.bodySmall)
        if (original != null) {
            Text(text.t("修改期初余额会重新计算当前余额。", "Changing the opening balance recalculates the current balance."), style = MaterialTheme.typography.bodySmall)
            TextButton(enabled = !actions.busy, onClick = { actions.clear(); deleting = true }) { Text(text.t("删除账户", "Delete account"), color = MaterialTheme.colorScheme.error) }
        }
    }
    if (deleting && original != null) LedgerDeleteDialog(text.t("删除账户？", "Delete account?"),
        text.t("仅能删除没有关联账单的账户；已有记录不会被一起删除。", "Only accounts without entries can be deleted. Existing entries are never deleted with an account."), actions,
        onClose = { deleting = false }, onDelete = { actions.run({ store.deleteAccount(original.id, snapshot.document.revision) }, onClose) })
}

@Composable
internal fun LedgerDebtEditor(snapshot: LedgerLoadState.Ready, store: LedgerStore, actions: LedgerActions,
                               original: LedgerDebt?, onClose: () -> Unit) {
    val text = ledgerTexts()
    val context = LocalContext.current
    val id = remember { original?.id ?: UUID.randomUUID().toString() }
    var name by remember { mutableStateOf(original?.name.orEmpty()) }
    var opening by remember { mutableStateOf(LedgerMoney.format(original?.openingCents ?: 0)) }
    var dueAt by remember { mutableStateOf(original?.dueAt) }
    var note by remember { mutableStateOf(original?.note.orEmpty()) }
    var deleting by remember { mutableStateOf(false) }
    LedgerForm(if (original == null) text.t("登记债务", "Add debt") else text.t("修改债务", "Edit debt"), actions, onClose,
        onSave = { actions.run({ store.saveDebt(LedgerDebt(id, name.trim(), LedgerMoney.parse(opening), dueAt, note.trim()), snapshot.document.revision) }, onClose) }) {
        LedgerField(name, { name = it }, text.t("欠谁 / 平台 / 信用卡名称", "Creditor / platform / credit card"), !actions.busy)
        LedgerField(opening, { opening = it }, text.t("开始记账前已有欠款（元）", "Opening amount owed (CNY)"), !actions.busy, money = true)
        Text(text.t("已有欠款填这里；新借款填 0，保存后点“借一笔”，把到账和欠款一起记入。",
            "Use this for existing debt. For a new loan, enter 0, then record borrowing to add both cash and debt."), style = MaterialTheme.typography.bodySmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(text.t("设置还款日期", "Set a due date"), Modifier.weight(1f))
            Switch(checked = dueAt != null, enabled = !actions.busy, onCheckedChange = { enabled ->
                dueAt = if (enabled) LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli() else null
            })
        }
        dueAt?.let { value ->
            TextButton(enabled = !actions.busy, onClick = {
                val date = Instant.ofEpochMilli(value).atZone(ZoneId.systemDefault()).toLocalDate()
                DatePickerDialog(context, { _, year, month, day ->
                    dueAt = LocalDate.of(year, month + 1, day).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
                }, date.year, date.monthValue - 1, date.dayOfMonth).show()
            }) { Text(ledgerDate(value, "yyyy-MM-dd")) }
        }
        LedgerField(note, { note = it }, text.t("用途 / 备注", "Purpose / note"), !actions.busy, singleLine = false)
        if (original != null) TextButton(enabled = !actions.busy, onClick = { actions.clear(); deleting = true }) { Text(text.t("删除债务", "Delete debt"), color = MaterialTheme.colorScheme.error) }
    }
    if (deleting && original != null) LedgerDeleteDialog(text.t("删除债务？", "Delete debt?"),
        text.t("有借款、消费或还款记录的债务不能直接删除，请先处理关联记录。", "Debt with borrowing, purchase or repayment entries cannot be deleted until its entries are handled."), actions,
        onClose = { deleting = false }, onDelete = { actions.run({ store.deleteDebt(original.id, snapshot.document.revision) }, onClose) })
}

@Composable
internal fun LedgerWishEditor(snapshot: LedgerLoadState.Ready, store: LedgerStore, actions: LedgerActions,
                               original: LedgerWish?, onClose: () -> Unit) {
    val text = ledgerTexts()
    val id = remember { original?.id ?: UUID.randomUUID().toString() }
    var name by remember { mutableStateOf(original?.name.orEmpty()) }
    var target by remember { mutableStateOf(original?.let { LedgerMoney.format(it.targetCents) }.orEmpty()) }
    var note by remember { mutableStateOf(original?.note.orEmpty()) }
    var deleting by remember { mutableStateOf(false) }
    LedgerForm(if (original == null) text.t("添加愿望", "Add wish") else text.t("修改愿望", "Edit wish"), actions, onClose,
        onSave = { actions.run({ store.saveWish(LedgerWish(id, name.trim(), LedgerMoney.parse(target), note.trim()), snapshot.document.revision) }, onClose) }) {
        LedgerField(name, { name = it }, text.t("想要什么", "What are you saving for?"), !actions.busy)
        LedgerField(target, { target = it }, text.t("大约需要多少钱（元）", "Target amount (CNY)"), !actions.busy, money = true)
        LedgerField(note, { note = it }, text.t("备注（可不填）", "Note (optional)"), !actions.busy, singleLine = false)
        Text(text.t("保存后点“存一笔预留”，选择实际账户和金额，就能记录钱存在哪里。", "After saving, reserve money from an actual account to record where the funds are held."), style = MaterialTheme.typography.bodySmall)
        if (original != null) TextButton(enabled = !actions.busy, onClick = { actions.clear(); deleting = true }) { Text(text.t("删除愿望", "Delete wish"), color = MaterialTheme.colorScheme.error) }
    }
    if (deleting && original != null) LedgerDeleteDialog(text.t("删除愿望？", "Delete wish?"),
        text.t("已有存取记录的愿望不能直接删除，请先处理关联记录。不会把预留的钱当成支出。", "Wishes with reservation history cannot be deleted until their entries are handled. Reserved funds are never treated as spending."), actions,
        onClose = { deleting = false }, onDelete = { actions.run({ store.deleteWish(original.id, snapshot.document.revision) }, onClose) })
}
