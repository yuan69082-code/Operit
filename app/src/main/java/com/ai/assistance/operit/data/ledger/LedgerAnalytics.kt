package com.ai.assistance.operit.data.ledger

data class LedgerCategoryTotal(val category: String, val amountCents: Long)

/** Charts and filters share exact category keys and the ledger's existing income/expense rules. */
object LedgerAnalytics {
    fun categoryKey(entry: LedgerEntry): String = entry.category.trim()

    fun categoryTotals(entries: List<LedgerEntry>, income: Boolean = false): List<LedgerCategoryTotal> {
        val totals = mutableMapOf<String, Long>()
        entries.forEach { entry ->
            val amount = if (income) entry.incomeCents else entry.expenseCents
            if (amount != 0L) {
                val category = categoryKey(entry)
                totals[category] = Math.addExact(totals[category] ?: 0L, amount)
            }
        }
        return totals.map { (category, amount) -> LedgerCategoryTotal(category, amount) }
            .sortedWith(compareByDescending<LedgerCategoryTotal> { it.amountCents }.thenBy { it.category })
    }
}
