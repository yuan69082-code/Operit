package com.ai.assistance.operit.data.ledger

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID

/** Personal money belongs to the user, independently of the selected assistant. */
data class LedgerDocument(
    val schemaVersion: Int = 1,
    val revision: Long = 0,
    val accounts: List<LedgerAccount> = emptyList(),
    val debts: List<LedgerDebt> = emptyList(),
    val wishes: List<LedgerWish> = emptyList(),
    val entries: List<LedgerEntry> = emptyList()
)

data class LedgerAccount(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val openingCents: Long = 0
)

data class LedgerDebt(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val openingCents: Long = 0,
    val dueAt: Long? = null,
    val note: String = ""
)

data class LedgerWish(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val targetCents: Long,
    val note: String = ""
)

enum class LedgerEntryKind {
    INCOME, EXPENSE, BORROW, REPAY, TRANSFER, RESERVE, RELEASE, CREDIT_EXPENSE
}

data class LedgerEntry(
    val id: String = UUID.randomUUID().toString(),
    val kind: LedgerEntryKind,
    val amountCents: Long,
    val at: Long = System.currentTimeMillis(),
    val accountId: String? = null,
    val toAccountId: String? = null,
    val debtId: String? = null,
    val wishId: String? = null,
    val category: String = "",
    val title: String = "",
    val counterparty: String = "",
    val method: String = "",
    val note: String = "",
    val feeCents: Long = 0
) {
    val incomeCents: Long get() = if (kind == LedgerEntryKind.INCOME) amountCents else 0
    val expenseCents: Long get() = when (kind) {
        LedgerEntryKind.EXPENSE, LedgerEntryKind.CREDIT_EXPENSE -> amountCents
        LedgerEntryKind.REPAY -> feeCents
        else -> 0
    }
}

data class LedgerProjection(
    val accountBalances: Map<String, Long>,
    val debtBalances: Map<String, Long>,
    val wishBalances: Map<String, Long>,
    /** The outer key is a wish ID; the inner key is an actual account ID. */
    val reservations: Map<String, Map<String, Long>>,
    val totalBalance: Long,
    val totalDebt: Long,
    val totalReserved: Long
) {
    val availableBalance: Long get() = totalBalance - totalReserved
}

sealed interface LedgerLoadState {
    data object Loading : LedgerLoadState
    data class Ready(
        val document: LedgerDocument,
        val projection: LedgerProjection,
        val participation: LedgerParticipation = LedgerParticipation()
    ) : LedgerLoadState
    data class Failed(val message: String) : LedgerLoadState
}

object LedgerMoney {
    // Exact decimal cents: user input never goes through Double or rounding.
    const val MAX_CENTS: Long = 999_999_999_999L
    private val decimal = Regex("[0-9]+(?:\\.[0-9]{1,2})?")

    fun parse(text: String): Long {
        val value = text.trim()
        require(value.length <= 64 && value.matches(decimal)) { "金额请填写非负数字，最多两位小数" }
        val cents = try {
            BigDecimal(value).setScale(2, RoundingMode.UNNECESSARY).movePointRight(2).longValueExact()
        } catch (error: ArithmeticException) {
            throw IllegalArgumentException("金额超出可记录范围", error)
        }
        require(cents in 0..MAX_CENTS) { "金额超出可记录范围" }
        return cents
    }

    fun format(cents: Long): String = BigDecimal.valueOf(cents, 2).toPlainString()
}

/** Every mutation is projected as a whole before any bytes are committed. */
object LedgerRules {
    private val identity = Regex("[A-Za-z0-9._:-]{1,100}")
    private const val MAX_TIME_MILLIS = 253_402_300_799_999L

    fun project(document: LedgerDocument): LedgerProjection {
        require(document.schemaVersion == 1) { "此账本版本暂不支持，请更新软件后再打开" }
        require(document.revision >= 0) { "账本版本号无效" }
        uniqueIds(document.accounts.map { it.id })
        uniqueIds(document.debts.map { it.id })
        uniqueIds(document.wishes.map { it.id })
        uniqueIds(document.entries.map { it.id })
        require(document.accounts.size <= 200 && document.debts.size <= 2_000 && document.wishes.size <= 2_000 && document.entries.size <= 50_000) {
            "账本记录数量超出支持范围"
        }

        val accounts = document.accounts.associate { account ->
            label(account.name, "账户名称")
            money(account.openingCents)
            account.id to account.openingCents
        }.toMutableMap()
        val debts = document.debts.associate { debt ->
            label(debt.name, "债务名称")
            money(debt.openingCents)
            require(debt.dueAt == null || debt.dueAt in 1..MAX_TIME_MILLIS) { "还款日期无效" }
            require(debt.note.length <= 2_000) { "备注最多 2000 字" }
            debt.id to debt.openingCents
        }.toMutableMap()
        val reservations = document.wishes.associate { wish ->
            label(wish.name, "愿望名称")
            money(wish.targetCents, positive = true)
            require(wish.note.length <= 2_000) { "备注最多 2000 字" }
            wish.id to mutableMapOf<String, Long>()
        }

        document.entries.forEach { entry ->
            money(entry.amountCents, positive = true)
            money(entry.feeCents)
            // Reading old data must not depend on today's device clock. A clock correction
            // cannot turn a previously valid entry into an unreadable entire ledger.
            require(entry.at in 1..MAX_TIME_MILLIS) { "记账日期无效" }
            require(entry.category.length <= 100 && entry.title.length <= 200 && entry.counterparty.length <= 200 && entry.method.length <= 100) {
                "分类、名目、来源或支付方式过长"
            }
            require(entry.note.length <= 2_000) { "备注最多 2000 字" }
            val credit = entry.kind == LedgerEntryKind.CREDIT_EXPENSE
            require(if (credit) entry.accountId == null else entry.accountId in accounts) { "请选择实际收付款账户" }
            val debtEntry = entry.kind in setOf(LedgerEntryKind.BORROW, LedgerEntryKind.REPAY, LedgerEntryKind.CREDIT_EXPENSE)
            require(if (debtEntry) entry.debtId in debts else entry.debtId == null) { "债务关联无效" }
            val reserveEntry = entry.kind in setOf(LedgerEntryKind.RESERVE, LedgerEntryKind.RELEASE)
            require(if (reserveEntry) entry.wishId in reservations else entry.wishId == null) { "愿望关联无效" }
            require(if (entry.kind == LedgerEntryKind.TRANSFER) entry.toAccountId in accounts && entry.toAccountId != entry.accountId else entry.toAccountId == null) {
                "转入账户必须存在，并且与转出账户不同"
            }
            require(entry.kind == LedgerEntryKind.REPAY || entry.feeCents == 0L) { "只有还款记录可填写利息或手续费" }

            fun account(delta: Long) = add(accounts, requireNotNull(entry.accountId), delta)
            fun debt(delta: Long) = add(debts, requireNotNull(entry.debtId), delta)
            when (entry.kind) {
                LedgerEntryKind.INCOME -> account(entry.amountCents)
                LedgerEntryKind.EXPENSE -> account(-entry.amountCents)
                LedgerEntryKind.BORROW -> { account(entry.amountCents); debt(entry.amountCents) }
                LedgerEntryKind.REPAY -> { account(-Math.addExact(entry.amountCents, entry.feeCents)); debt(-entry.amountCents) }
                LedgerEntryKind.TRANSFER -> { account(-entry.amountCents); add(accounts, requireNotNull(entry.toAccountId), entry.amountCents) }
                LedgerEntryKind.CREDIT_EXPENSE -> debt(entry.amountCents)
                LedgerEntryKind.RESERVE, LedgerEntryKind.RELEASE -> {
                    val rows = reservations.getValue(requireNotNull(entry.wishId))
                    val accountId = requireNotNull(entry.accountId)
                    val previous = rows[accountId] ?: 0L
                    rows[accountId] = Math.addExact(previous, if (entry.kind == LedgerEntryKind.RESERVE) entry.amountCents else -entry.amountCents)
                }
            }
        }

        // Check the final ledger, not every historic prefix: users may backfill entries
        // out of order. A failed edit/deletion must leave the whole prior ledger intact.
        accounts.forEach { (id, amount) ->
            require(amount >= 0) { "账户“${document.accounts.first { it.id == id }.name}”余额不足，请核对期初余额和账单" }
            money(amount)
        }
        debts.forEach { (_, amount) -> require(amount >= 0) { "还款本金超过待还债务，请核对借款和期初欠款" }; money(amount) }
        val reservedByAccount = accounts.keys.associateWith { 0L }.toMutableMap()
        val wishBalances = reservations.mapValues { (_, rows) ->
            rows.forEach { (accountId, amount) ->
                require(amount >= 0) { "取出的预留金额超过这个愿望在该账户已存的金额" }
                money(amount)
                add(reservedByAccount, accountId, amount)
            }
            sum(rows.values)
        }
        reservedByAccount.forEach { (id, amount) ->
            require(amount <= accounts.getValue(id)) { "账户“${document.accounts.first { it.id == id }.name}”的钱不足以覆盖愿望预留，请先释放相应预留" }
        }
        return LedgerProjection(
            accountBalances = accounts.toMap(),
            debtBalances = debts.toMap(),
            wishBalances = wishBalances,
            reservations = reservations.mapValues { (_, rows) -> rows.filterValues { it != 0L } },
            totalBalance = sum(accounts.values),
            totalDebt = sum(debts.values),
            totalReserved = sum(wishBalances.values)
        )
    }

    fun validateEntryTime(entry: LedgerEntry, now: Long = System.currentTimeMillis()) {
        require(entry.at in 1..MAX_TIME_MILLIS && entry.at <= now) { "记账时间不能晚于现在，未到账的钱请到账后再记" }
    }

    private fun uniqueIds(ids: List<String>) {
        require(ids.all { it.matches(identity) } && ids.distinct().size == ids.size) { "账本存在无效或重复的记录身份" }
    }

    private fun label(value: String, field: String) {
        require(value.isNotBlank() && value.length <= 100) { "$field 不能为空且最多 100 字" }
    }

    private fun money(value: Long, positive: Boolean = false) {
        require(value in (if (positive) 1L else 0L)..LedgerMoney.MAX_CENTS) { "金额超出可记录范围，账单金额必须大于零" }
    }

    private fun add(values: MutableMap<String, Long>, key: String, amount: Long) {
        values[key] = Math.addExact(values.getValue(key), amount)
    }

    private fun sum(values: Collection<Long>): Long = values.fold(0L) { total, value -> Math.addExact(total, value) }
}
