package com.ai.assistance.operit.ui.features.ledger

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.ai.assistance.operit.data.ledger.LedgerEntry
import com.ai.assistance.operit.data.ledger.LedgerEntryKind
import com.ai.assistance.operit.data.ledger.LedgerLoadState
import com.ai.assistance.operit.data.ledger.LedgerMoney
import com.ai.assistance.operit.data.ledger.LedgerStore
import java.util.UUID

@Composable
internal fun LedgerEntryEditor(
    snapshot: LedgerLoadState.Ready,
    store: LedgerStore,
    actions: LedgerActions,
    original: LedgerEntry?,
    initialKind: LedgerEntryKind,
    initialDebtId: String? = null,
    initialWishId: String? = null,
    onClose: () -> Unit,
) {
    val text = ledgerTexts()
    val document = snapshot.document
    val id = remember { original?.id ?: UUID.randomUUID().toString() }
    val reservation = initialKind in setOf(LedgerEntryKind.RESERVE, LedgerEntryKind.RELEASE)
    var kind by remember { mutableStateOf(if (initialKind == LedgerEntryKind.CREDIT_EXPENSE) LedgerEntryKind.EXPENSE else initialKind) }
    var credit by remember { mutableStateOf(initialKind == LedgerEntryKind.CREDIT_EXPENSE) }
    var amount by remember { mutableStateOf(original?.let { LedgerMoney.format(it.amountCents) }.orEmpty()) }
    var fee by remember { mutableStateOf(original?.takeIf { it.feeCents > 0 }?.let { LedgerMoney.format(it.feeCents) }.orEmpty()) }
    var at by remember { mutableStateOf(original?.at ?: System.currentTimeMillis()) }
    var accountId by remember { mutableStateOf(original?.accountId ?: document.accounts.firstOrNull()?.id) }
    var destinationId by remember { mutableStateOf(original?.toAccountId ?: document.accounts.getOrNull(1)?.id) }
    var debtId by remember { mutableStateOf(original?.debtId ?: initialDebtId ?: document.debts.firstOrNull()?.id) }
    var wishId by remember { mutableStateOf(original?.wishId ?: initialWishId ?: document.wishes.firstOrNull()?.id) }
    var category by remember { mutableStateOf(original?.category.orEmpty()) }
    var title by remember { mutableStateOf(original?.title.orEmpty()) }
    var counterparty by remember { mutableStateOf(original?.counterparty.orEmpty()) }
    var method by remember { mutableStateOf(original?.method.orEmpty()) }
    var note by remember { mutableStateOf(original?.note.orEmpty()) }
    var deleting by remember { mutableStateOf(false) }
    val actualKind = if (kind == LedgerEntryKind.EXPENSE && credit) LedgerEntryKind.CREDIT_EXPENSE else kind
    val needsDebt = actualKind in setOf(LedgerEntryKind.BORROW, LedgerEntryKind.REPAY, LedgerEntryKind.CREDIT_EXPENSE)
    val choices = if (reservation) listOf(LedgerEntryKind.RESERVE, LedgerEntryKind.RELEASE)
        else listOf(LedgerEntryKind.EXPENSE, LedgerEntryKind.INCOME, LedgerEntryKind.BORROW, LedgerEntryKind.REPAY, LedgerEntryKind.TRANSFER)

    LedgerForm(
        title = if (original == null) text.t("记一笔", "New entry") else text.t("账单详情与修改", "Entry details"),
        actions = actions, onClose = onClose,
        onSave = { actions.run(action = {
            val entry = LedgerEntry(
                id = id, kind = actualKind, amountCents = LedgerMoney.parse(amount), at = at,
                accountId = if (actualKind == LedgerEntryKind.CREDIT_EXPENSE) null else accountId,
                toAccountId = if (kind == LedgerEntryKind.TRANSFER) destinationId else null,
                debtId = if (needsDebt) debtId else null,
                wishId = if (reservation) wishId else null,
                category = category.trim(), title = title.trim(), counterparty = counterparty.trim(),
                method = method.trim(), note = note.trim(),
                feeCents = if (kind == LedgerEntryKind.REPAY && fee.isNotBlank()) LedgerMoney.parse(fee) else 0,
            )
            store.saveEntry(entry, document.revision)
        }, completed = onClose) },
    ) {
        LedgerChoices(text.t("类型", "Type"), choices.map { it.name to text.kind(it) }, kind.name, !actions.busy) {
            kind = LedgerEntryKind.valueOf(it)
        }
        LedgerField(amount, { amount = it }, if (kind == LedgerEntryKind.REPAY)
            text.t("还款本金（元）", "Principal repaid (CNY)") else text.t("金额（元）", "Amount (CNY)"), !actions.busy, money = true)

        if (kind == LedgerEntryKind.EXPENSE) {
            LedgerChoices(text.t("付款来源", "Payment source"), listOf(
                "cash" to text.t("实际账户", "Cash account"), "credit" to text.t("信用卡 / 欠款", "Credit / debt")),
                if (credit) "credit" else "cash", !actions.busy) { credit = it == "credit" }
        }
        if (actualKind != LedgerEntryKind.CREDIT_EXPENSE) {
            LedgerChoices(when (kind) {
                LedgerEntryKind.INCOME, LedgerEntryKind.BORROW -> text.t("实际到账账户", "Receiving account")
                LedgerEntryKind.TRANSFER -> text.t("转出账户", "From account")
                LedgerEntryKind.RESERVE, LedgerEntryKind.RELEASE -> text.t("钱存在哪里", "Where this money is held")
                else -> text.t("实际扣款账户", "Paying account")
            }, document.accounts.map { it.id to it.name }, accountId, !actions.busy) { accountId = it }
            if (document.accounts.isEmpty()) Text(text.t("请先在“账户”里添加银行卡、零钱或现金账户。", "Add a bank, wallet or cash account first."), color = MaterialTheme.colorScheme.error)
            accountId?.let { selected -> snapshot.projection.accountBalances[selected]?.let { balance ->
                Text(text.t("账户当前余额：", "Current account balance: ") + ledgerAmount(balance), style = MaterialTheme.typography.bodySmall)
            } }
        }
        if (kind == LedgerEntryKind.TRANSFER) {
            LedgerChoices(text.t("转入账户", "To account"), document.accounts.map { it.id to it.name }, destinationId, !actions.busy) { destinationId = it }
            Text(text.t("自己账户之间挪钱，不计收入或支出。已预留的钱如需转走，请先释放对应预留。", "Transfers do not count as income or spending. Release any affected wish reservation before moving its funds."),
                style = MaterialTheme.typography.bodySmall)
        }
        if (needsDebt) {
            LedgerChoices(text.t("关联债务", "Debt account"), document.debts.map { it.id to it.name }, debtId, !actions.busy) { debtId = it }
            if (document.debts.isEmpty()) Text(text.t("请先在“债务”里登记欠款对象；新借款的期初欠款可以填 0。", "Create the debt first; use an opening balance of 0 for a new loan."), color = MaterialTheme.colorScheme.error)
            debtId?.let { selected -> snapshot.projection.debtBalances[selected]?.let { balance ->
                Text(text.t("当前待还：", "Currently owed: ") + ledgerAmount(balance), style = MaterialTheme.typography.bodySmall)
            } }
        }
        if (kind == LedgerEntryKind.REPAY) {
            LedgerField(fee, { fee = it }, text.t("利息 / 手续费（可不填）", "Interest / fee (optional)"), !actions.busy, money = true)
            Text(text.t("本金同时减少余额和欠款，不重复算消费；利息和手续费计入本期支出。", "Principal reduces cash and debt without counting as spending again. Interest and fees count as expenses."),
                style = MaterialTheme.typography.bodySmall)
        }
        if (kind == LedgerEntryKind.BORROW) Text(text.t("借款同时增加账户余额和欠款，不计赚到的收入。", "Borrowing increases cash and debt; it is not earned income."), style = MaterialTheme.typography.bodySmall)
        if (actualKind == LedgerEntryKind.CREDIT_EXPENSE) Text(text.t("消费在这一笔记入支出并增加欠款，实际还款时不会重复记消费。", "This records spending and adds debt. Paying the principal later does not count as spending again."), style = MaterialTheme.typography.bodySmall)
        if (reservation) {
            LedgerChoices(text.t("愿望", "Wish"), document.wishes.map { it.id to it.name }, wishId, !actions.busy) { wishId = it }
            if (document.wishes.isEmpty()) Text(text.t("请先添加一个愿望。", "Create a wish first."), color = MaterialTheme.colorScheme.error)
            if (wishId != null && accountId != null) {
                val held = snapshot.projection.reservations[wishId]?.get(accountId) ?: 0L
                Text(text.t("这个愿望在该账户已预留：", "Reserved for this wish in this account: ") + ledgerAmount(held), style = MaterialTheme.typography.bodySmall)
            }
            Text(text.t("预留或取出只调整用途，总余额不变；不会转走银行卡里的钱。", "Reserving or releasing changes the purpose of money, not your cash balance. No money is moved."), style = MaterialTheme.typography.bodySmall)
        }

        LedgerField(title, { title = it }, text.t("名目 / 买了什么", "Title / what this was for"), !actions.busy)
        if (!reservation && kind != LedgerEntryKind.TRANSFER) {
            LedgerField(category, { category = it }, text.t("分类 / 子分类", "Category / subcategory"), !actions.busy)
            Text(text.t("例如：餐饮/正餐、购物/衣服、工资/固定工资；可直接自定义。", "Examples: Food/Meals, Shopping/Clothes, Salary/Regular. Enter your own categories."), style = MaterialTheme.typography.bodySmall)
            val suggestions = if (kind == LedgerEntryKind.INCOME) listOf(text.t("工资", "Salary"), text.t("奖金", "Bonus"), text.t("退款", "Refund"))
                else if (kind == LedgerEntryKind.REPAY) listOf(text.t("利息/手续费", "Interest/Fees"))
                else listOf(text.t("餐饮/正餐", "Food/Meals"), text.t("交通", "Transport"), text.t("购物", "Shopping"), text.t("生活缴费", "Bills"))
            LedgerChoices(text.t("常用分类", "Suggestions"), suggestions.map { it to it }, category, !actions.busy) { category = it }
            LedgerField(counterparty, { counterparty = it }, if (kind == LedgerEntryKind.INCOME)
                text.t("收入来源 / 谁转来的", "Income source / received from") else text.t("对方 / 商家", "Payee / merchant"), !actions.busy)
        }
        if (!reservation) LedgerField(method, { method = it }, if (kind == LedgerEntryKind.INCOME)
            text.t("收款方式，如银行转账", "Received via, e.g. bank transfer") else text.t("支付方式，如微信支付", "Paid via, e.g. WeChat"), !actions.busy)
        LedgerDateTime(at, !actions.busy) { at = it }
        LedgerField(note, { note = it }, text.t("备注（可不填）", "Note (optional)"), !actions.busy, singleLine = false)
        if (original != null) TextButton(onClick = { actions.clear(); deleting = true }, enabled = !actions.busy, modifier = Modifier.fillMaxWidth()) {
            Text(text.t("删除这笔记录", "Delete this entry"), color = MaterialTheme.colorScheme.error)
        }
    }
    if (deleting && original != null) LedgerDeleteDialog(text.t("删除账单？", "Delete entry?"),
        text.t("余额、欠款和愿望预留将一起重算。若其他记录仍依赖这笔钱，会提示你先处理相关记录。", "Balances, debts and reservations will be recalculated. Related entries may need adjustment first."),
        actions, onClose = { deleting = false }, onDelete = {
            actions.run(action = { store.deleteEntry(original.id, document.revision) }, completed = onClose)
        })
}
