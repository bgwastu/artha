package net.wastu.artha.data.analysis

import java.time.YearMonth
import net.wastu.artha.core.model.TransactionType

/** Reason prefixes stored in AnalysisSnapshot.reasons; they identify where a non-manual category came from. */
const val AI_REASON_PREFIX = "AI suggestion: "
const val MERCHANT_REASON_PREFIX = "Same merchant: "

/** What a manual "Re-categorize" run covers. Manual picks are never touched except by Payment(replaceManual = true). */
sealed interface RecategorizeScope {
    data class Payment(val key: String, val replaceManual: Boolean = false) : RecategorizeScope
    /** A drilled-in analysis slice: every category it stands for, for one type in one month. */
    data class CategoryInMonth(val categories: Set<String>, val month: YearMonth, val type: TransactionType) : RecategorizeScope
    data class Month(val month: YearMonth) : RecategorizeScope
    /** What a month still needs: unlabeled or stale payments. Failed and low-confidence ones stay in review. */
    data class MonthPending(val month: YearMonth) : RecategorizeScope
}
