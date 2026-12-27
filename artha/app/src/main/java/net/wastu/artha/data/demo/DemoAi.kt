package net.wastu.artha.data.demo

import java.time.Instant
import kotlinx.coroutines.delay
import net.wastu.artha.core.model.AccountingTime
import net.wastu.artha.data.analysis.AiCategorization
import net.wastu.artha.data.analysis.AiConfig
import net.wastu.artha.data.analysis.AnalysisSnapshot
import net.wastu.artha.data.analysis.CategoryCandidate
import net.wastu.artha.data.analysis.CategorySuggestion

/** Stands in for the model in the demo build: waits like a request would, then answers from the generated ledger. */
object DemoAi {
    /** By merchant, not by row: a ledger generated on another day numbers its rows differently. */
    private val known: Map<String, String> by lazy {
        DemoLedger.generate(Instant.now(), AccountingTime.zone).transactions
            .mapNotNull { tx -> tx.category?.let { tx.description to it } }.toMap()
    }

    @Suppress("UNUSED_PARAMETER")
    suspend fun categorize(config: AiConfig, snapshot: AnalysisSnapshot, batch: List<CategoryCandidate>): Map<String, CategorySuggestion> {
        delay(900L + batch.size * 120L)
        return batch.mapNotNull { candidate ->
            val tx = candidate.transaction
            val options = AiCategorization.categories(snapshot, tx.type)
            val category = known[tx.description]?.takeIf { it in options } ?: options.firstOrNull() ?: return@mapNotNull null
            tx.key to CategorySuggestion(category, "Matched the merchant and amount to $category", 97, true)
        }.toMap()
    }
}
