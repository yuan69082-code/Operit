package com.ai.assistance.operit.data.ledger

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class LedgerAnalyticsTest {
    private fun entry(kind: LedgerEntryKind, amount: Long, category: String, fee: Long = 0) =
        LedgerEntry(kind = kind, amountCents = amount, at = 1_000, category = category, feeCents = fee)

    @Test fun totalsCountConsumptionAndFeesWithoutCountingPrincipalOrMovingMoneyTwice() {
        val entries = listOf(
            entry(LedgerEntryKind.EXPENSE, 12_500, "餐饮"),
            entry(LedgerEntryKind.CREDIT_EXPENSE, 25_000, "数码"),
            entry(LedgerEntryKind.REPAY, 10_000, "利息手续费", fee = 125),
            entry(LedgerEntryKind.REPAY, 5_000, "仅还本金"),
            entry(LedgerEntryKind.BORROW, 50_000, "借款"),
            entry(LedgerEntryKind.TRANSFER, 30_000, "自己账户转账"),
            entry(LedgerEntryKind.RESERVE, 20_000, "愿望预留"),
            entry(LedgerEntryKind.RELEASE, 10_000, "释放预留"),
            entry(LedgerEntryKind.INCOME, 100_000, "工资")
        )
        assertEquals(listOf(
            LedgerCategoryTotal("数码", 25_000),
            LedgerCategoryTotal("餐饮", 12_500),
            LedgerCategoryTotal("利息手续费", 125)
        ), LedgerAnalytics.categoryTotals(entries))
        assertEquals(listOf(LedgerCategoryTotal("工资", 100_000)), LedgerAnalytics.categoryTotals(entries, income = true))
    }

    @Test fun trimmedCategoriesShareTotalsButAnEmptyKeyDoesNotAliasTheLiteralUnclassifiedLabel() {
        val blank = entry(LedgerEntryKind.EXPENSE, 300, "")
        val whitespace = entry(LedgerEntryKind.EXPENSE, 200, " \t ")
        val literal = entry(LedgerEntryKind.EXPENSE, 400, "未分类")
        val padded = entry(LedgerEntryKind.EXPENSE, 100, " 餐饮 ")
        val plain = entry(LedgerEntryKind.EXPENSE, 200, "餐饮")
        assertEquals("", LedgerAnalytics.categoryKey(whitespace))
        assertEquals("未分类", LedgerAnalytics.categoryKey(literal))
        assertEquals("餐饮", LedgerAnalytics.categoryKey(padded))
        assertEquals(listOf(
            LedgerCategoryTotal("", 500),
            LedgerCategoryTotal("未分类", 400),
            LedgerCategoryTotal("餐饮", 300)
        ), LedgerAnalytics.categoryTotals(listOf(blank, whitespace, literal, padded, plain)))
    }

    @Test fun equalAmountsHaveTheSameCategoryOrderRegardlessOfInputOrder() {
        val entries = listOf(
            entry(LedgerEntryKind.EXPENSE, 200, "b"),
            entry(LedgerEntryKind.EXPENSE, 300, "z"),
            entry(LedgerEntryKind.EXPENSE, 200, "a")
        )
        val expected = listOf(LedgerCategoryTotal("z", 300), LedgerCategoryTotal("a", 200), LedgerCategoryTotal("b", 200))
        assertEquals(expected, LedgerAnalytics.categoryTotals(entries))
        assertEquals(expected, LedgerAnalytics.categoryTotals(entries.reversed()))
        assertEquals(emptyList<LedgerCategoryTotal>(), LedgerAnalytics.categoryTotals(emptyList()))
    }

    @Test fun centsUseLongAndAnOverflowCannotBecomeAWrongChartAmount() {
        assertEquals(listOf(LedgerCategoryTotal("大额", 7_000_000_000)), LedgerAnalytics.categoryTotals(listOf(
            entry(LedgerEntryKind.INCOME, 3_000_000_000, "大额"),
            entry(LedgerEntryKind.INCOME, 4_000_000_000, "大额")
        ), income = true))
        try {
            LedgerAnalytics.categoryTotals(listOf(
                entry(LedgerEntryKind.EXPENSE, Long.MAX_VALUE, "超限"),
                entry(LedgerEntryKind.EXPENSE, 1, "超限")
            ))
            fail("Overflow must not wrap a monetary total")
        } catch (_: ArithmeticException) { }
    }
}
