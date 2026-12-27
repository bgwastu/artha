package net.wastu.artha.data.analysis

import java.time.YearMonth
import net.wastu.artha.core.model.AccountingTime
import net.wastu.artha.core.model.TransactionType
import net.wastu.artha.core.model.UnifiedTransaction

object BudgetAnalyzer {
    /** Confirmed rupiah payments of [type] in [month], totalled per category and compared with the month before. */
    fun analyzeMonth(
        month: YearMonth,
        allTransactions: List<UnifiedTransaction>,
        type: TransactionType = TransactionType.EXPENSE,
    ): MonthSpendingAnalysis {
        require(type != TransactionType.TRANSFER) { "Transfers are not analysed" }
        fun counted(month: YearMonth) = allTransactions.filter {
            it.isConfirmed && it.type == type && it.money.currencyCode == "IDR" &&
                YearMonth.from(it.occurredAt.atZone(AccountingTime.zone)) == month
        }
        val categories = counted(month).groupBy { it.category }
            .map { (category, rows) -> CategorySpending(category, rows.sumOf { it.money.amountMinor }) }
            .sortedByDescending { it.amountMinor }
        val total = categories.sumOf { it.amountMinor }
        val previousTotal = counted(month.minusMonths(1)).sumOf { it.money.amountMinor }
        val delta = if (previousTotal > 0L) ((total - previousTotal).toFloat() / previousTotal.toFloat()) * 100f else null
        return MonthSpendingAnalysis(month, type, total, previousTotal, delta, categories)
    }
}
