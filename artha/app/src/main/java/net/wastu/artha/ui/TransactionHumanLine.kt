package net.wastu.artha.ui

import net.wastu.artha.core.model.Provider
import net.wastu.artha.core.model.UnifiedTransaction
import net.wastu.artha.data.analysis.MerchantMemory
import net.wastu.artha.data.ingestion.optText
import org.json.JSONArray
import org.json.JSONObject

private const val HUMAN_LINE_SEP = " - "
private val acquirerBanks = setOf("bank bca", "bank mandiri", "bank bni", "bank bri", "bsi", "bank syariah", "bank syariah indonesia", "bank jago")
private val leadingLabel = Regex("(?i)^([^:]+):\\s+")
private val dashSeparator = Regex("\\s*-\\s*")

/** One-line title for lists and detail headers; ASCII separators only. */

internal fun transactionHumanLine(transaction: UnifiedTransaction): String {
    val payload = runCatching { JSONObject(transaction.rawPayload) }.getOrNull()
    val built = payload?.let { lineFromPayload(it) }
    // An import that stored a missing description as the word "null" is the same as having none.
    val description = transaction.description.trim().takeUnless { it.equals("null", ignoreCase = true) }.orEmpty()
    val normalized = normalizeHumanLine(built ?: description)
    return normalized.ifBlank { description }
        .let { if (it.isBlank() && transaction.provider == Provider.GOJEK) opaqueTitle(payload) else it }
        .let { if (isOpaqueFallback(it)) opaqueTitle(payload) else it }
}

/** Jago-only GoPay rows carry no merchant; "004 - Gopay - Generic Jago payment" is Jago's own note. */
internal fun isOpaqueFallback(title: String): Boolean =
    title.contains("Generic Jago payment", ignoreCase = true) ||
        title.equals("Gopay Tabungan Transaction", ignoreCase = true)

private fun opaqueTitle(payload: JSONObject?): String {
    val pocket = payload?.optText("pocketName")?.trim().orEmpty()
    return if (pocket.isBlank() || pocket.equals("GoPay Tabungan", ignoreCase = true)) "GoPay Payment"
    else "GoPay Payment$HUMAN_LINE_SEP$pocket"
}

private fun lineFromPayload(payload: JSONObject): String? {
    val merchant = usableMerchant(payload.optText("merchantName"))
        ?: qrisMerchantHint(payload)
        ?: usableMerchant(payload.optText("counterpart"))
    // The title shows the merchant; the details show the payment method.
    if (merchant != null) return merchant
    payload.optText("orderDisplayDescription").trim().takeIf { it.isNotBlank() }?.let { return it }
    val shop = payload.optText("shopName").ifBlank { payload.optText("restaurantName") }
    val items = payload.optJSONArray("items")
    if (shop.isNotBlank() || (items?.length() ?: 0) > 0) {
        val product = primaryItemLabel(items)
        val orderLine = listOf(shop, product).filter { it.isNotBlank() }.joinToString(HUMAN_LINE_SEP)
        if (orderLine.isNotBlank()) return orderLine
    }
    val pickup = payload.optText("pickupLocation").trim()
    val dropoff = payload.optText("dropoffLocation").trim()
    if (pickup.isNotBlank()) {
        val route = if (dropoff.isNotBlank()) "$pickup to $dropoff" else pickup
        val tier = payload.optText("serviceTier").trim()
        return if (tier.isNotBlank()) listOf(tier, route).joinToString(HUMAN_LINE_SEP) else route
    }
    return null
}

/**
 * QRIS card rows carry the acquirer bank name in `counterpart` (f2), not the seller. The
 * seller descriptor lives in `localized` (f14), e.g. "CIRCLE K - JAK0922 - QRIS"; strip the
 * rank/terminal tail and the "- QRIS" marker so the display reads the merchant instead.
 */
private fun qrisMerchantHint(payload: JSONObject): String? {
    if (!payload.optBoolean("isQris")) return null
    val localized = payload.optText("localized").trim()
    if (localized.isBlank()) return null
    val cleaned = localized
        .replace(MerchantMemory.qrisSuffix, "")
        .replace(MerchantMemory.terminalNumberSuffix, "")
        .trim()
    if (cleaned.isBlank() || usableMerchant(cleaned) == null) return null
    // Uppercase descriptors (e.g. "WEI QIANG", "CIRCLE K - JAK0922") read better title-cased;
    // mixed-case strings (e.g. "Dunia Kedol") keep their stored casing.
    val titled = if (cleaned == cleaned.uppercase()) {
        cleaned.lowercase().split(" ").joinToString(" ") { it.replaceFirstChar(Char::uppercaseChar) }
    } else cleaned
    // The acquirer's own name, if it is the only remaining term, is not a merchant either.
    if (titled.lowercase().trim(' ', '-') in acquirerBanks) return null
    return titled
}

/** Values promoters stored as merchant evidence but that describe nothing are not titles. */
private fun usableMerchant(raw: String): String? = raw.trim().takeUnless(MerchantMemory::isUnusableMerchant)

private fun primaryItemLabel(items: JSONArray?): String {
    if (items == null || items.length() == 0) return ""
    val first = items.optJSONObject(0)?.optText("name")?.trim().orEmpty()
    if (first.isBlank()) return ""
    val extra = items.length() - 1
    return if (extra > 0) "$first (+$extra more)" else first
}

private fun normalizeHumanLine(text: String): String {
    var line = text.trim()
    if (line.isBlank()) return ""
    line = line.replace(MerchantMemory.reversalMarker, "").trim()
    // Rows saved by older versions joined their parts with a dot; read them with the same dash as everything else.
    line = line.replace('·', '-').replace('•', '-')
    line = line.replace(leadingLabel, "$1$HUMAN_LINE_SEP")
    val parts = line.split(dashSeparator).map { it.trim() }.filter { it.isNotBlank() }
    val deduped = mutableListOf<String>()
    for (part in parts) {
        if (deduped.lastOrNull()?.equals(part, ignoreCase = true) != true) deduped += part
    }
    return deduped.joinToString(HUMAN_LINE_SEP)
}
