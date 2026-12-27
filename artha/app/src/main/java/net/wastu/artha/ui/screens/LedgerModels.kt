package net.wastu.artha.ui.screens

import androidx.compose.runtime.saveable.listSaver
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import net.wastu.artha.core.model.AccountingTime
import net.wastu.artha.core.model.Money
import net.wastu.artha.core.model.Provider
import net.wastu.artha.core.model.TransactionClassifier
import net.wastu.artha.core.model.UnifiedTransaction
import net.wastu.artha.core.model.formatMoney
import net.wastu.artha.data.ingestion.optText
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

enum class PaymentMethod(val label: String) {
    QRIS("QRIS"),
    TRANSFER("Transfer"),
    CARD("Card");

    fun matches(transaction: UnifiedTransaction): Boolean {
        // Parsed only when the row's own fields don't already answer.
        val payload by lazy { runCatching { JSONObject(transaction.rawPayload) }.getOrNull() }
        return when (this) {
            QRIS -> transaction.isQris || transaction.description.startsWith("QRIS", ignoreCase = true) || payload?.let { p ->
                p.optBoolean("isQris") ||
                    p.optString("paymentMethod").equals("QRIS", ignoreCase = true) ||
                    p.optString("code").equals("QRD01", ignoreCase = true) ||
                    p.optJSONObject("fields")?.optString("f1").equals("QRD01", ignoreCase = true)
            } == true

            TRANSFER -> TRANSFER_PREFIXES.any { transaction.description.startsWith(it, ignoreCase = true) } || payload?.let { p ->
                TRANSFER_FLAGS.any(p::optBoolean) ||
                    p.optString("paymentMethod") in TRANSFER_METHODS ||
                    p.optString("code") in TRANSFER_CODES
            } == true

            CARD -> transaction.cardLast4 != null || payload?.let { p ->
                p.optText("cardLast4").isNotBlank() ||
                    p.optText("cardMask").isNotBlank() ||
                    p.optString("paymentMethod") in CARD_METHODS ||
                    p.optString("code") in CARD_CODES
            } == true
        }
    }

    private companion object {
        val TRANSFER_PREFIXES = listOf("Pocket Transfer:", "Transfer ", "Top up", "Topup")
        val TRANSFER_FLAGS = listOf("isPocketTransfer", "isWalletFunding", "isOwnTransfer")
        val TRANSFER_METHODS = setOf("Transfer", "Top Up", "Pocket", "Savings")
        val TRANSFER_CODES = TransactionClassifier.INTERNAL_TRANSFER_CODES + TransactionClassifier.WALLET_FUNDING_CODES +
            setOf("OTD10", "TFD70", "TFC51", "WTD01", "WTC01")
        val CARD_METHODS = setOf("Visa Debit", "Credit Card", "Card")
        val CARD_CODES = setOf("PSD02", "PSD02-R")
    }
}

data class TransactionFilters(
    val provider: Provider? = null,
    val type: PaymentMethod? = null,
) {
    fun matches(transaction: UnifiedTransaction): Boolean =
        transaction.isConfirmed &&
        (provider == null || transaction.provider == provider) &&
        (type == null || type.matches(transaction))
}

internal fun transactionSearchScope(
    allSaved: List<UnifiedTransaction>,
    filters: TransactionFilters = TransactionFilters(),
    range: Pair<Long?, Long?>? = null,
): List<UnifiedTransaction> {
    val start = range?.first
    val endExclusive = range?.second?.let(AccountingTime::dayAfter)
    return allSaved.filter {
        val millis = it.occurredAt.toEpochMilli()
        filters.matches(it) && (start == null || millis >= start) && (endExclusive == null || millis < endExclusive)
    }
}

val TransactionFiltersSaver = listSaver<TransactionFilters, String>(
    save = { listOf(it.provider?.name.orEmpty(), it.type?.name.orEmpty()) },
    restore = { list ->
        TransactionFilters(
            provider = Provider.entries.firstOrNull { it.name == list.getOrNull(0) },
            type = PaymentMethod.entries.firstOrNull { it.name == list.getOrNull(1) },
        )
    },
)

enum class TransactionPeriod(val label: String) {
    ALL("All time"), THIS_MONTH("This month"), LAST_MONTH("Last month"), LAST_30_DAYS("Last 30 days"), CUSTOM("Custom dates");

    fun range(today: LocalDate): Pair<Long?, Long?>? {
        val days = when (this) {
            ALL, CUSTOM -> return null
            THIS_MONTH -> today.withDayOfMonth(1) to today
            LAST_MONTH -> today.minusMonths(1).let { it.withDayOfMonth(1) to it.withDayOfMonth(it.lengthOfMonth()) }
            LAST_30_DAYS -> today.minusDays(29) to today
        }
        return days.first.atStartOfDay(AccountingTime.zone).toInstant().toEpochMilli() to
            days.second.atStartOfDay(AccountingTime.zone).toInstant().toEpochMilli()
    }

    companion object {
        /** The preset a saved date range matches, [ALL] without one, else [CUSTOM]. */
        fun of(range: Pair<Long?, Long?>?, today: LocalDate): TransactionPeriod =
            if (range == null) ALL else entries.firstOrNull { it.range(today) == range } ?: CUSTOM
    }
}

// Money rejects zero, but an empty period or day legitimately totals nothing.
internal fun formatSpendingTotal(totalMinor: Long): String = if (totalMinor <= 0L) "Rp0" else formatMoney(Money(totalMinor))

internal fun rangeLabel(range: Pair<Long?, Long?>): String {
    val formatter = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US)
    fun date(value: Long?) = value?.let { Instant.ofEpochMilli(it).atZone(AccountingTime.zone).toLocalDate().format(formatter) }
    val start = date(range.first)
    val end = date(range.second)
    return if (start != null && end != null && start != end) "$start to $end" else start ?: end ?: "Dates"
}

internal data class PeriodSummary(
    val totalMinor: Long,
    val count: Int,
    val label: String,
    val incomeMinor: Long = 0L,
    val incomeCount: Int = 0,
) {
    val rows: Int get() = count + incomeCount
}

/** "+Rp1.000", "-Rp1.000" or "Rp0"; Money rejects zero so the sign and amount are formatted separately. */
internal fun formatNetTotal(netMinor: Long): String = when {
    netMinor > 0L -> "+" + formatMoney(Money(netMinor))
    netMinor < 0L -> "-" + formatMoney(Money(-netMinor))
    else -> "Rp0"
}

/** Totals for [rows], labelled with the date range when there is one, else [fallbackLabel]. */
internal fun periodSummary(
    rows: List<UnifiedTransaction>,
    range: Pair<Long?, Long?>?,
    today: LocalDate,
    fallbackLabel: String = "",
): PeriodSummary {
    val spending = rows.filter(UnifiedTransaction::isExpense)
    val income = rows.filter(UnifiedTransaction::isIncome)
    return PeriodSummary(
        totalMinor = spending.sumOf { it.money.amountMinor },
        count = spending.size,
        label = range?.let { periodLabel(it, today) } ?: fallbackLabel,
        incomeMinor = income.sumOf { it.money.amountMinor },
        incomeCount = income.size,
    )
}

/** Preset name when the range matches one ("This month"), otherwise the dates. Used by the summary and the chip. */
internal fun periodLabel(range: Pair<Long?, Long?>, today: LocalDate): String {
    val period = TransactionPeriod.of(range, today)
    return if (period == TransactionPeriod.CUSTOM) rangeLabel(range) else period.label
}

internal data class DayGroup(val date: LocalDate, val transactions: List<UnifiedTransaction>)

internal fun dayLabel(date: LocalDate): String {
    val today = LocalDate.now(AccountingTime.clock)
    return when (date) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> date.format(DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy", Locale.US))
    }
}

/** Parser bookkeeping that would match every row from a source, or put internal codes on screen. */
private val INTERNAL_PAYLOAD_KEYS = setOf(
    "origin", "provider", "code", "pocketId", "role", "direction", "currencyCode", "paymentEvidence", "paymentStatus",
    "paymentDirection", "timestampKind", "timePrecision", "refundState", "orderMatchEvidence", "sourceTxType",
    "sourceCoreTxType", "sourceListType", "sourceChargeSource", "f1", "f22",
)

// Traverse JSON values so nested notes, counterpart names and item names are searchable.
internal fun payloadTextValues(rawPayload: String): List<String> = runCatching {
    buildList {
        fun collect(value: Any?) {
            when (value) {
                is JSONObject -> value.keys().forEach { key ->
                    val child = value.opt(key)
                    when {
                        key in INTERNAL_PAYLOAD_KEYS -> Unit
                        // Grouped records keep each source's payload as a JSON string.
                        key == "rawPayload" && child is String -> runCatching { collect(JSONTokener(child).nextValue()) }
                        else -> collect(child)
                    }
                }
                is JSONArray -> for (i in 0 until value.length()) collect(value.opt(i))
                is String -> if (value.isNotBlank()) add(value)
            }
        }
        collect(JSONTokener(rawPayload).nextValue())
    }
}.getOrElse { listOf(rawPayload) }
