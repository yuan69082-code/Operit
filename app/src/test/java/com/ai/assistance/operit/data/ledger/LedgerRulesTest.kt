package com.ai.assistance.operit.data.ledger

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LedgerRulesTest {
    private val bank = LedgerAccount("bank", "工资卡", 100_000)
    private val cash = LedgerAccount("cash", "现金", 20_000)
    private val debt = LedgerDebt("debt", "信用卡", 0)
    private val wish = LedgerWish("wish", "电脑", 300_000)

    private fun entry(id: String, kind: LedgerEntryKind, amount: Long, account: String? = "bank", debtId: String? = null,
                      to: String? = null, wishId: String? = null, fee: Long = 0, at: Long = 1_000) =
        LedgerEntry(id, kind, amount, at, account, to, debtId, wishId, feeCents = fee)

    private fun rejected(action: () -> Unit) {
        try { action(); fail("Expected invalid ledger to be rejected") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun decimalInputRemainsExactAndNeverRoundsExtraDigits() {
        assertEquals(29L, LedgerMoney.parse("0.29"))
        assertEquals(101L, LedgerMoney.parse("1.01"))
        assertEquals("1.01", LedgerMoney.format(101))
        assertEquals("-0.01", LedgerMoney.format(-1))
        for (invalid in listOf("0.001", "1e2", "NaN", "-1", "", "1,000", "999999999999999999999")) {
            rejected { LedgerMoney.parse(invalid) }
        }
    }

    @Test fun borrowedMoneyIncreasesCashAndDebtWithoutBecomingIncome() {
        val borrowing = entry("borrow", LedgerEntryKind.BORROW, 50_000, debtId = "debt")
        val document = LedgerDocument(accounts = listOf(bank), debts = listOf(debt), entries = listOf(borrowing))
        val result = LedgerRules.project(document)
        assertEquals(150_000L, result.totalBalance)
        assertEquals(50_000L, result.totalDebt)
        assertEquals(0L, borrowing.incomeCents)
        assertEquals(0L, borrowing.expenseCents)
    }

    @Test fun creditPurchaseAndRepaymentCountTheConsumptionOnlyOnce() {
        val purchase = entry("purchase", LedgerEntryKind.CREDIT_EXPENSE, 30_000, account = null, debtId = "debt")
        val repayment = entry("repay", LedgerEntryKind.REPAY, 10_000, debtId = "debt", fee = 200)
        val document = LedgerDocument(accounts = listOf(bank), debts = listOf(debt), entries = listOf(purchase, repayment))
        val result = LedgerRules.project(document)
        assertEquals(89_800L, result.totalBalance)
        assertEquals(20_000L, result.totalDebt)
        assertEquals(30_200L, document.entries.sumOf { it.expenseCents })
        assertEquals(0L, document.entries.sumOf { it.incomeCents })
    }

    @Test fun transferAndWishReservationPreserveActualMoney() {
        val document = LedgerDocument(accounts = listOf(bank, cash), wishes = listOf(wish), entries = listOf(
            entry("transfer", LedgerEntryKind.TRANSFER, 10_000, to = "cash"),
            entry("reserve-bank", LedgerEntryKind.RESERVE, 30_000, wishId = "wish"),
            entry("reserve-cash", LedgerEntryKind.RESERVE, 5_000, account = "cash", wishId = "wish")
        ))
        val result = LedgerRules.project(document)
        assertEquals(120_000L, result.totalBalance)
        assertEquals(90_000L, result.accountBalances.getValue("bank"))
        assertEquals(30_000L, result.accountBalances.getValue("cash"))
        assertEquals(35_000L, result.wishBalances.getValue("wish"))
        assertEquals(85_000L, result.availableBalance)
        assertEquals(0L, document.entries.sumOf { it.incomeCents + it.expenseCents })
    }

    @Test fun twoWishesCannotBothClaimTheSameMoney() {
        val other = LedgerWish("other", "旅行", 300_000)
        val document = LedgerDocument(accounts = listOf(bank), wishes = listOf(wish, other), entries = listOf(
            entry("first", LedgerEntryKind.RESERVE, 80_000, wishId = "wish"),
            entry("second", LedgerEntryKind.RESERVE, 30_000, wishId = "other")
        ))
        rejected { LedgerRules.project(document) }
    }

    @Test fun spendingReservedFundsRequiresAnExplicitRelease() {
        val reservation = entry("reserve", LedgerEntryKind.RESERVE, 80_000, wishId = "wish")
        val expense = entry("spend", LedgerEntryKind.EXPENSE, 30_000)
        val document = LedgerDocument(accounts = listOf(bank), wishes = listOf(wish), entries = listOf(reservation, expense))
        rejected { LedgerRules.project(document) }
        val released = document.copy(entries = document.entries + entry("release", LedgerEntryKind.RELEASE, 30_000, wishId = "wish"))
        val result = LedgerRules.project(released)
        assertEquals(70_000L, result.totalBalance)
        assertEquals(50_000L, result.totalReserved)
    }

    @Test fun excessiveRepaymentOrReleaseCannotCreateNegativeBalances() {
        rejected { LedgerRules.project(LedgerDocument(accounts = listOf(bank), debts = listOf(debt),
            entries = listOf(entry("repay", LedgerEntryKind.REPAY, 1, debtId = "debt")))) }
        rejected { LedgerRules.project(LedgerDocument(accounts = listOf(bank), wishes = listOf(wish),
            entries = listOf(entry("release", LedgerEntryKind.RELEASE, 1, wishId = "wish")))) }
    }

    @Test fun backfilledEntriesAreValidatedAsAWholeNotInEntryOrder() {
        val document = LedgerDocument(accounts = listOf(bank.copy(openingCents = 0)), entries = listOf(
            entry("expense", LedgerEntryKind.EXPENSE, 8_000, at = 1_000),
            entry("income", LedgerEntryKind.INCOME, 10_000, at = 2_000)
        ))
        assertEquals(2_000L, LedgerRules.project(document).totalBalance)
        assertEquals(2_000L, LedgerRules.project(document.copy(entries = document.entries.reversed())).totalBalance)
        rejected { LedgerRules.project(document.copy(entries = document.entries.take(1))) }
    }

    @Test fun editingOrDeletingRecalculatesEveryAffectedTotal() {
        val original = entry("expense", LedgerEntryKind.EXPENSE, 8_000)
        val document = LedgerDocument(accounts = listOf(bank), entries = listOf(original))
        assertEquals(92_000L, LedgerRules.project(document).totalBalance)
        assertEquals(94_000L, LedgerRules.project(document.copy(entries = listOf(original.copy(amountCents = 6_000)))).totalBalance)
        assertEquals(100_000L, LedgerRules.project(document.copy(entries = emptyList())).totalBalance)
    }

    @Test fun clockCorrectionDoesNotInvalidatePersistedEntriesButFutureWritesAreRejected() {
        val recorded = entry("income", LedgerEntryKind.INCOME, 50_000, at = 2_000)
        val document = LedgerDocument(accounts = listOf(bank), entries = listOf(recorded))
        // The previously saved document is still readable after the clock moves backwards.
        assertEquals(150_000L, LedgerRules.project(document).totalBalance)
        rejected { LedgerRules.validateEntryTime(recorded, now = 1_000) }
        LedgerRules.validateEntryTime(recorded, now = 2_000)
    }

    @Test fun referencesAndOperationSpecificFieldsAreChecked() {
        rejected { LedgerRules.project(LedgerDocument(accounts = listOf(bank), entries = listOf(entry("transfer", LedgerEntryKind.TRANSFER, 10, to = "bank")))) }
        rejected { LedgerRules.project(LedgerDocument(accounts = listOf(bank), entries = listOf(entry("expense", LedgerEntryKind.EXPENSE, 10, account = "missing")))) }
        rejected { LedgerRules.project(LedgerDocument(accounts = listOf(bank), entries = listOf(entry("expense", LedgerEntryKind.EXPENSE, 10, fee = 1)))) }
        rejected { LedgerRules.project(LedgerDocument(accounts = listOf(bank, bank))) }
    }

    @Test fun exportRoundTripPreservesDetailsAndRejectsLossyMoneyFormats() {
        val document = LedgerDocument(revision = 8, accounts = listOf(bank), debts = listOf(debt), wishes = listOf(wish),
            entries = listOf(entry("income", LedgerEntryKind.INCOME, 123).copy(title = "工资", counterparty = "单位", method = "转账", note = "原样保留")))
        assertEquals(document, LedgerCodec.decode(LedgerCodec.encode(document)))
        val fractional = JSONObject(LedgerCodec.encode(document))
        fractional.getJSONArray("entries").getJSONObject(0).put("amountCents", 1.25)
        rejected { LedgerCodec.decode(fractional.toString()) }
        val unknown = JSONObject(LedgerCodec.encode(document)).put("schemaVersion", 2)
        rejected { LedgerCodec.decode(unknown.toString()) }
        assertTrue(LedgerCodec.encode(document).contains("原样保留"))
    }
}
