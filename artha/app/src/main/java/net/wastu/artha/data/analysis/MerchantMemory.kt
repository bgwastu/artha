package net.wastu.artha.data.analysis

import java.util.Locale
import net.wastu.artha.core.model.UnifiedTransaction
import net.wastu.artha.data.ingestion.optText
import org.json.JSONObject

object MerchantMemory {
    private val unusablePatterns = listOf(
        "••",
        "Generic Jago payment",
        "Gopay Tabungan Transaction",
    )
    internal val reversalMarker = Regex("(?i)\\s*\\(reversed\\)\\s*")
    internal val qrisSuffix = Regex("(?i)\\s*-\\s*qr?is\\s*$")
    /** A terminal or outlet code such as " JAK0922" at the end of a name. */
    internal val terminalNumberSuffix = Regex("(?i)\\s+[a-z]{0,3}\\d{3,6}\\s*$")
    private val qrisPrefix = Regex("(?i)^qris\\s*[-:]?\\s*")
    private val spacedDash = Regex("\\s+-\\s+")
    private val spaces = Regex("\\s+")
    private val deliveryPlatforms = listOf("gofood", "grabfood", "shopeefood")

    /** Values importers store as merchant evidence that describe nothing. */
    internal fun isUnusableMerchant(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return true
        if (unusablePatterns.any { trimmed.contains(it, ignoreCase = true) }) return true
        return trimmed.equals("GoPay", ignoreCase = true) || trimmed.equals("GOPAY_SAVINGS_TRANSACTION", ignoreCase = true)
    }

    fun rawMerchant(tx: UnifiedTransaction): String? {
        val payload = runCatching { JSONObject(tx.rawPayload) }.getOrNull()
        fun field(name: String) = payload?.optText(name)?.takeIf { it.isNotBlank() }
        val fromPayload = field("merchantName")
            ?: (if (tx.isQris || payload?.optBoolean("isQris") == true) field("localized") else null)
            ?: field("counterpart")
            ?: field("shopName")
            ?: field("restaurantName")
        val candidate = fromPayload ?: tx.description
        return candidate.trim().takeIf { it.isNotBlank() }
    }

    fun displayMerchant(tx: UnifiedTransaction): String? {
        val raw = rawMerchant(tx) ?: return null
        if (isUnusableMerchant(raw)) return null
        val cleaned = cleanMerchantName(raw)
        if (cleaned.none(Char::isLetterOrDigit)) return null
        return cleaned.ifBlank { null }
    }

    fun merchantKey(tx: UnifiedTransaction): String? = displayMerchant(tx)?.let(::keyOf)

    private fun keyOf(display: String): String? = display.lowercase(Locale.ROOT).trim().takeIf { it.isNotBlank() }

    private fun cleanMerchantName(raw: String): String {
        var text = raw.trim()
        text = text.replace(reversalMarker, "").trim()
        text = text.replace(qrisPrefix, "").trim()
        text = text.replace(qrisSuffix, "").trim()

        val parts = text.split(spacedDash).map { it.trim() }.filter { it.isNotBlank() }
        if (parts.size >= 2) {
            val prefix = parts[0]
            text = when {
                deliveryPlatforms.any { prefix.equals(it, ignoreCase = true) } -> parts[1]
                prefix.length >= 2 -> prefix
                else -> text
            }
        }

        text = text.replace(terminalNumberSuffix, "").trim()
        text = text.replace(spaces, " ").trim()

        if (text.length > 3 && text == text.uppercase(Locale.ROOT) && text.any(Char::isLetter)) {
            text = text.lowercase(Locale.ROOT).split(" ").joinToString(" ") { word ->
                word.replaceFirstChar { if (it.isLowerCase()) it.uppercaseChar() else it }
            }
        }

        return text
    }

    /** Spending payments by merchant key. Build once per pass: merchantKey parses each payload. */
    fun index(rows: List<UnifiedTransaction>): Map<String, List<UnifiedTransaction>> =
        rows.filter(UnifiedTransaction::isExpense).groupBy { merchantKey(it) ?: "" } - ""

    /** Withholding tax on interest is always a tax; no need to ask the model. */
    private fun builtIn(tx: UnifiedTransaction, snapshot: AnalysisSnapshot): CategorySuggestion? {
        val code = runCatching { JSONObject(tx.rawPayload).optString("code") }.getOrDefault("")
        if (code != "TXD99") return null
        val category = AiCategorization.categories(snapshot, tx.type).firstOrNull { it.startsWith("Taxes") } ?: return null
        return CategorySuggestion(category, MERCHANT_REASON_PREFIX + "Tax on interest", merchantConsistent = true)
    }

    fun remembered(
        tx: UnifiedTransaction,
        rows: List<UnifiedTransaction>,
        snapshot: AnalysisSnapshot,
        byMerchant: Map<String, List<UnifiedTransaction>> = index(rows),
    ): CategorySuggestion? {
        if (!tx.isExpense) return null
        builtIn(tx, snapshot)?.let { return it }
        val display = displayMerchant(tx) ?: return null
        val key = keyOf(display) ?: return null

        val peers = byMerchant[key].orEmpty().filter { it.key != tx.key }
        if (peers.isEmpty()) return null

        // 1. User manually picked a category for 1+ payments of that merchant (latest pick wins)
        val manualPeers = peers.filter { it.classificationIsManual || it.key in snapshot.manualCategories }
        if (manualPeers.isNotEmpty()) {
            val latest = manualPeers.maxByOrNull {
                snapshot.updatedAt["cat:${it.key}"] ?: it.occurredAt.toEpochMilli()
            }
            val category = latest?.let { snapshot.categories[it.key] ?: it.category }
                ?.takeIf { it.isNotBlank() && it in AiCategorization.categories(snapshot, tx.type) }
            if (category != null) {
                return CategorySuggestion(
                    category = category,
                    reason = MERCHANT_REASON_PREFIX + "Same as earlier $display payments",
                    merchantConsistent = true,
                )
            }
        }

        // 2. 2+ AI-labeled payments of that merchant agree and their stored merchantConsistent flag is true
        val aiPeers = peers.filter { peer ->
            !peer.classificationIsManual &&
                peer.key !in snapshot.manualCategories &&
                peer.key in snapshot.aiMerchantConsistent &&
                !needsReview(peer, snapshot) &&
                (snapshot.reasons[peer.key]?.startsWith(AI_REASON_PREFIX) == true || (snapshot.reasons[peer.key] == null && peer.aiReasoning?.startsWith(AI_REASON_PREFIX) == true))
        }

        val aiCategories = aiPeers.mapNotNull { peer ->
            (snapshot.categories[peer.key] ?: peer.category)?.takeIf {
                it.isNotBlank() && it in AiCategorization.categories(snapshot, tx.type)
            }
        }

        if (aiCategories.size >= 2) {
            val distinctCategories = aiCategories.distinct()
            if (distinctCategories.size == 1) {
                return CategorySuggestion(
                    category = distinctCategories.single(),
                    reason = MERCHANT_REASON_PREFIX + "Same as earlier $display payments",
                    merchantConsistent = true,
                )
            }
        }

        return null
    }
}
