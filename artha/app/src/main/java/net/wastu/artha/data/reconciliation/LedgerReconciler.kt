package net.wastu.artha.data.reconciliation

import java.math.BigDecimal
import java.math.BigInteger
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Locale
import net.wastu.artha.core.model.Direction
import net.wastu.artha.core.model.Provider
import net.wastu.artha.core.model.TransactionClassifier
import net.wastu.artha.core.model.UnifiedTransaction
import net.wastu.artha.data.ingestion.optText
import org.json.JSONArray
import org.json.JSONObject

object LedgerReconciler {

    private data class Evidence(val tx: UnifiedTransaction, val payload: JSONObject) {
        val code = payload.optText("code").ifBlank { payload.optJSONObject("fields")?.optText("f1").orEmpty() }
        val reference = payload.optText("originalChargeId").ifBlank { payload.optText("paymentReference") }
        val order = payload.optText("orderNumber").ifBlank { payload.optText("orderId") }.ifBlank { payload.optText("order_id") }
        val origin = payload.optText("origin")
        val merchant = payload.optText("counterpart").ifBlank { tx.description }.trim().lowercase(Locale.ROOT)
        val internal = code !in TransactionClassifier.INTEREST_CODES &&
            (code in TransactionClassifier.INTERNAL_TRANSFER_CODES ||
                payload.optJSONObject("fields")?.optString("f22") == "INTERNAL")
        val refund = tx.isReversal || payload.optBoolean("verifiedRefund") || payload.optString("serviceTier").endsWith("REFUND") || code.endsWith("-R", true) || code == "GPC02" ||
            tx.description.contains("refund", true) || tx.description.contains("reversal", true)
        private val legacyGrabCharge = payload.optJSONObject("item")?.let { item ->
            item.optString("status") == "COMPLETED" && item.optString("currency") == "IDR" &&
                ((item.optString("txType") == "BOOKING_CHARGE" && item.optString("coreTxType") == "BookingCharge") ||
                    (item.optString("txType") == "TIPPING_CHARGE" && item.optString("coreTxType") == "TippingCharge")) &&
                runCatching { Math.multiplyExact(item.getLong("amount"), 100L) == tx.money.amountMinor && Instant.ofEpochSecond(item.getLong("timestamp")) == tx.occurredAt }.getOrDefault(false)
        } == true
        // Older Grab imports guessed DEBIT. Keep those rows, but require source direction
        // evidence before treating an old wallet row as a confirmed payment.
        private val settled = payload.optString("paymentStatus") == "COMPLETED" &&
            payload.optString("paymentDirection") == tx.direction.name && payload.optString("paymentCurrency") == tx.money.currencyCode &&
            payload.optLong("paymentAmountMinor", -1L) == tx.money.amountMinor &&
            runCatching { Instant.parse(payload.getString("paymentTimestamp")) == tx.occurredAt }.getOrDefault(false)
        private val legacyGoPay = payload.optJSONObject("item")?.let { item ->
            item.optString("status") == "COMPLETED" && item.optString("payment_type") == tx.direction.name &&
                item.optJSONObject("amount")?.optString("currency") == tx.money.currencyCode &&
                runCatching { item.getJSONObject("amount").get("value").toString().toBigDecimal().movePointRight(2).longValueExact() == tx.money.amountMinor && OffsetDateTime.parse(item.getString("order_timestamp")).toInstant() == tx.occurredAt }.getOrDefault(false)
        } == true
        private val savedShopeePayment = tx.provider == Provider.SHOPEE && tx.direction == Direction.DEBIT &&
            origin in setOf("shopee-order-api", "shopeefood-order-api", "shopee-digital-api") &&
            payload.optBoolean("paymentDetailVerified") && tx.money.currencyCode == "IDR" && runCatching {
                fun number(key: String) = payload.get(key).toString().toBigDecimal().longValueExact()
                val paid = payload.get("sourceAmountPaid").toString().toBigDecimal().divide(BigDecimal(1000)).longValueExact()
                paid == tx.money.amountMinor && tx.occurredAt == when (origin) {
                    "shopee-digital-api" -> Instant.ofEpochSecond(number("sourcePaidTime"))
                    "shopeefood-order-api" -> Instant.ofEpochMilli(number("sourcePaymentTime"))
                    else -> Instant.ofEpochSecond(number("sourcePaymentTime"))
                }
            }.getOrDefault(false)
        val confirmed = tx.provider == Provider.JAGO || savedShopeePayment ||
            tx.provider == Provider.SHOPEE && tx.direction == Direction.CREDIT && origin == "shopee-refund-api" && settled &&
                payload.optString("paymentEvidence") == "settled-provider-refund" && payload.optLong("sourceRefundStatus") == 5L &&
                payload.optBoolean("verifiedRefund") || tx.provider == Provider.GOJEK && origin == "gopay-order-history" &&
            (settled && payload.optString("paymentEvidence") in setOf("settled-wallet-history", "gopay-screen") || legacyGoPay) ||
            tx.provider == Provider.GRAB && origin == "grab-wallet-api" &&
            (settled && payload.optString("paymentEvidence") == "settled-charge-history" || legacyGrabCharge && tx.direction == Direction.DEBIT)
        val funding = payload.optBoolean("isWalletFunding") || payload.optBoolean("isPocketTransfer") || internal ||
            (tx.provider == Provider.JAGO && (
                code in TransactionClassifier.WALLET_FUNDING_CODES ||
                payload.optJSONObject("fields")?.optString("f16")?.contains("C058") == true ||
                payload.optJSONObject("fields")?.optJSONObject("f16")?.optString("code") == "C058" ||
                ((code in setOf("OTD10", "TFD70") || code.startsWith("WTD")) &&
                    listOf("gopay", "ovo", "shopeepay", "dana", "linkaja", "dnid", "top up", "topup").any {
                        it in merchant || it in tx.description.lowercase(Locale.ROOT)
                    })
            )) ||
            origin == "grab-wallet-api" && listOf("top up", "topup").any { it in tx.description.lowercase(Locale.ROOT) }
    }
    private fun payloadOf(t: UnifiedTransaction) = runCatching { JSONObject(t.rawPayload) }.getOrDefault(JSONObject())
    private fun evidence(t: UnifiedTransaction) = Evidence(t, payloadOf(t))
    private fun close(a: UnifiedTransaction, b: UnifiedTransaction, seconds: Long) = Duration.between(a.occurredAt, b.occurredAt).abs() <= Duration.ofSeconds(seconds)
    private fun compatibleAccount(a: UnifiedTransaction, b: UnifiedTransaction): Boolean =
        (a.pocket == null || b.pocket == null || a.pocket?.providerPocketId == b.pocket?.providerPocketId) &&
        (a.cardLast4 == null || b.cardLast4 == null || a.cardLast4 == b.cardLast4)

    private fun within(sorted: List<Evidence>, time: Instant, seconds: Long): List<Evidence> {
        fun lowerBound(bound: Instant): Int {
            var low = 0; var high = sorted.size
            while (low < high) {
                val middle = (low + high) ushr 1
                if (sorted[middle].tx.occurredAt < bound) low = middle + 1 else high = middle
            }
            return low
        }
        return sorted.subList(lowerBound(time.minusSeconds(seconds)), lowerBound(time.plusSeconds(seconds).plusNanos(1)))
    }

    /** GoPay moves into its own savings pocket (GoPay Tabungan); always the user's own money. */
    private const val GOPAY_SAVINGS_SWEEP = "AUTO_SWEEP_WITHDRAWAL"
    /** GoPay withdrawals to a bank account; own money only when that bank shows the matching deposit. */
    private val GOPAY_BANK_TRANSFERS = setOf("DIRECT_DEBIT_BANK_TRANSFER", "PP_DIRECT_DEBIT_BANK_TRANSFER")
    private const val OWN_TRANSFER_WINDOW_SECONDS = 15 * 60L

    /** The e-wallet a Jago top-up funds: the provider Artha reads it through, or null when Artha can't read it. */
    private fun toppedUpWallet(e: Evidence): Pair<Boolean, Provider?> {
        val text = (e.merchant + " " + e.tx.description).lowercase(Locale.ROOT)
        return when {
            "shopeepay" in text -> true to Provider.SHOPEE
            "gopay" in text -> true to Provider.GOJEK
            "ovo" in text -> true to Provider.GRAB
            listOf("dana", "dnid", "linkaja").any { it in text } -> true to null
            else -> false to null
        }
    }

    /**
     * Both sides of GoPay moves that stayed the user's own money: savings sweeps, and bank withdrawals paired
     * one-to-one with the nearest Jago deposit of the same amount.
     */
    private fun ownTransferKeys(rows: List<Evidence>): Set<String> {
        val deposits = rows.filter { it.tx.provider == Provider.JAGO && it.tx.direction == Direction.CREDIT && !it.refund && !it.internal }
            .groupBy { it.tx.money }
        val own = mutableSetOf<String>()
        for (row in rows.sortedBy { it.tx.occurredAt }) {
            val t = row.tx
            if (t.provider != Provider.GOJEK || t.direction != Direction.DEBIT) continue
            val tier = row.payload.optString("serviceTier")
            if (tier == GOPAY_SAVINGS_SWEEP) own += t.key
            if (tier !in GOPAY_BANK_TRANSFERS) continue
            deposits[t.money].orEmpty()
                .filter { it.tx.key !in own && close(it.tx, t, OWN_TRANSFER_WINDOW_SECONDS) }
                .minByOrNull { Duration.between(t.occurredAt, it.tx.occurredAt).abs() }
                ?.let { own += t.key; own += it.tx.key }
        }
        return own
    }

    fun reconcileLedger(transactions: List<UnifiedTransaction>): List<UnifiedTransaction> {
        val rows = transactions.distinctBy { it.key }.map(::evidence)
        // Structural evidence only; never the account holder's name. Sources with saved data count as connected.
        val connected = rows.mapTo(mutableSetOf()) { it.tx.provider }
        val own = ownTransferKeys(rows)
        val initial = rows.map { e ->
            val t = e.tx
            // Pocket and own-account moves already read as transfers; funding is money leaving for a wallet.
            val walletFunding = e.funding && !e.internal && !e.payload.optBoolean("isPocketTransfer")
            val (isTopUp, wallet) = if (walletFunding && t.provider == Provider.JAGO) toppedUpWallet(e) else false to null
            // A top-up into a wallet Artha can't read is where the spending ends for Artha, so it counts.
            val untrackedTopUp = isTopUp && (wallet == null || wallet !in connected)
            val payload = when {
                t.key in own -> e.payload.put("isOwnTransfer", true).toString()
                untrackedTopUp -> e.payload.put("untrackedWalletTopUp", true).toString()
                walletFunding -> e.payload.put("isWalletFunding", true).toString()
                else -> t.rawPayload
            }
            t.copy(isConfirmed = e.confirmed, rawPayload = payload)
        }
        val deduped = reconcileWalletReceipts(reconcileOrderPayments(reconcilePocketTransfers(initial)))
        val bank = deduped.filter { it.provider == Provider.JAGO }
        val bankIdentities = bank.map { it.providerTransactionId.substringAfter(":") to it.money }.toSet()
        val orders = deduped.filter { it.provider != Provider.JAGO }.filterNot { o ->
            payloadOf(o).optText("origin") == "jago-linked-local-hive" && (o.providerTransactionId.substringAfter(":") to o.money) in bankIdentities
        }
        val bankIndex = bank.map(::evidence).groupBy { it.tx.money }
        val referenced = mutableSetOf<String>() // Orders whose candidates share a payment reference.
        val choices = orders.associate { o ->
            val orderEv = evidence(o)
            val orderId = orderEv.order.ifBlank { o.providerTransactionId.removePrefix("gopay:") }
            val candidates = bankIndex[o.money].orEmpty().filter { e ->
                val b = e.tx
                o.direction == b.direction && close(o, b, 7 * 86400L) && isMatchingProvider(b, paymentProvider(o)) &&
                    compatibleAccount(o, b) && !e.funding
            }
            val exactRefMatch = if (orderId.isNotBlank()) {
                candidates.filter { e ->
                    val jagoF6 = e.payload.optJSONObject("fields")?.optText("f6").orEmpty()
                    val jagoF18 = e.payload.optJSONObject("fields")?.optText("f18").orEmpty()
                    val refs = listOf(e.reference, jagoF6, jagoF18).map { it.removeSuffix("-1").trim() }.filter { it.isNotBlank() }
                    orderId in refs || o.providerTransactionId in refs
                }
            } else emptyList()
            if (exactRefMatch.isNotEmpty()) referenced += o.key
            o.key to exactRefMatch.ifEmpty { candidates }.map { it.tx }
        }
        val assigned = mutableMapOf<String, UnifiedTransaction>()
        val taken = mutableSetOf<String>()
        // A shared reference is proof, so those pairs settle before same-amount guesses compete for the row.
        for (pass in listOf(choices.filterKeys { it in referenced }, choices)) {
            val open = pass.filterKeys { it !in assigned }.mapValues { (_, rows) -> rows.filter { it.key !in taken } }
            val claims = open.values.flatten().groupingBy { it.key }.eachCount()
            for ((order, options) in open) {
                options.singleOrNull()?.takeIf { claims[it.key] == 1 }?.let { assigned[order] = it; taken += it.key }
            }
        }
        // Contested candidates (repeated amounts) resolve one-to-one by nearest time, within a day.
        val orderByKey = orders.associateBy { it.key }
        val contested = choices.filter { (k, v) -> k !in assigned && v.isNotEmpty() }
            .flatMap { (k, v) -> v.filter { it.key !in taken }.map { b -> Triple(orderByKey.getValue(k), b, Duration.between(orderByKey.getValue(k).occurredAt, b.occurredAt).abs()) } }
            .filter { it.third <= Duration.ofDays(1) }
            .sortedWith(compareBy<Triple<UnifiedTransaction, UnifiedTransaction, Duration>> { it.third }.thenBy { it.first.key }.thenBy { it.second.key })
        for ((o, b, _) in contested) {
            if (o.key in assigned || b.key in taken) continue
            assigned[o.key] = b; taken += b.key
        }
        val matched = mutableSetOf<String>()
        val enriched = orders.map { o ->
            val b = assigned[o.key]
            if (b == null) {
                // A partner nobody claimed could be this same payment, so counting both would double it.
                if (o.isConfirmed && choices[o.key].orEmpty().any { it.key !in taken }) o.copy(isConfirmed = false) else o
            } else {
                matched += b.key
                mergeGroupedTransaction(o, b)
            }
        }
        val result = reconcileReversals(reconcilePartialRefunds(enriched + bank.filter { it.key !in matched }))
        return result.sortedWith(compareByDescending<UnifiedTransaction> { it.occurredAt }.thenBy { it.key })
    }

    private fun reconcileOrderPayments(transactions: List<UnifiedTransaction>): List<UnifiedTransaction> {
        val facts = transactions.map(::evidence)
        val byOrder = facts.filter { it.order.isNotBlank() }.groupBy { Triple(it.tx.provider,
            it.payload.optString("bookingNumber").ifBlank { it.order }, it.tx.money.currencyCode) }
        val consumed = mutableSetOf<String>()
        val combined = mutableListOf<UnifiedTransaction>()
        for (group in byOrder.values) {
            val payment = group.filter { it.confirmed }.singleOrNull() ?: continue
            val order = group.filter { !it.confirmed && it.tx.direction == payment.tx.direction }.singleOrNull() ?: continue
            if (!close(payment.tx, order.tx, 7 * 86400L)) continue
            consumed += payment.tx.key; consumed += order.tx.key
            combined += mergeGroupedTransaction(order.tx, payment.tx)
        }
        return combined + transactions.filter { it.key !in consumed }
    }

    /** A provider-paid receipt and a wallet statement can describe the same charge. */
    private fun reconcileWalletReceipts(transactions: List<UnifiedTransaction>): List<UnifiedTransaction> {
        val facts = transactions.map(::evidence)
        val wallets = facts.filter { it.confirmed && it.origin in setOf("gopay-order-history", "grab-wallet-api") }
        val receipts = facts.filter { it.tx.provider == Provider.SHOPEE && it.tx.direction == Direction.DEBIT && it.confirmed }
        val index = wallets.groupBy { Triple(it.tx.money.currencyCode, it.tx.money.amountMinor, it.tx.direction) }
            .mapValues { (_, rows) -> rows.sortedBy { it.tx.occurredAt } }
        val choices = receipts.associate { receipt ->
            val candidates = within(index[Triple(receipt.tx.money.currencyCode, receipt.tx.money.amountMinor, receipt.tx.direction)].orEmpty(), receipt.tx.occurredAt, 86400)
                .filter { wallet -> compatibleAccount(receipt.tx, wallet.tx) &&
                    (receipt.tx.cardLast4 == null || wallet.tx.cardLast4 != null) && (
                    isMatchingProvider(wallet.tx, receipt.tx.provider) ||
                    listOf(wallet.tx.provider.displayName, if (wallet.tx.provider == Provider.GOJEK) "GoPay" else "OVO")
                        .any { receipt.payload.optString("sourcePaymentMethod").contains(it, true) } &&
                        receipt.merchant.isNotBlank() && receipt.merchant == wallet.merchant)
                }.map { it.tx }
            receipt.tx.key to candidates
        }
        val reverse = choices.values.flatten().groupingBy { it.key }.eachCount()
        val consumed = mutableSetOf<String>()
        val updated = receipts.map { receipt ->
            val wallet = choices[receipt.tx.key]?.singleOrNull()?.takeIf { reverse[it.key] == 1 }
            when {
                wallet != null -> { consumed += wallet.key; mergeGroupedTransaction(receipt.tx, wallet) }
                choices[receipt.tx.key].orEmpty().isNotEmpty() -> receipt.tx.copy(isConfirmed = false)
                else -> receipt.tx
            }
        }
        val replaced = receipts.mapTo(mutableSetOf()) { it.tx.key }
        return updated + transactions.filter { it.key !in consumed && it.key !in replaced }
    }

    /** Only unambiguous reciprocal debit and credit are fused; source rows remain immutable. */
    private fun reconcilePocketTransfers(transactions: List<UnifiedTransaction>): List<UnifiedTransaction> {
        val moves = transactions.map(::evidence).filter { it.tx.provider == Provider.JAGO && it.internal && it.tx.pocket != null }
        val credits = moves.filter { it.tx.direction == Direction.CREDIT }.groupBy { it.tx.money }
        val choices = moves.filter { it.tx.direction == Direction.DEBIT }.associateWith { d ->
            credits[d.tx.money].orEmpty().filter { c ->
                close(d.tx, c.tx, 60) && d.tx.pocket?.providerPocketId != c.tx.pocket?.providerPocketId &&
                    (d.code.startsWith("SAD") && c.code.startsWith("SAC") || d.reference.isNotBlank() && d.reference == c.reference)
            }
        }
        val claims = choices.values.flatten().groupingBy { it.tx.key }.eachCount()
        val merged = mutableMapOf<String, UnifiedTransaction>()
        val used = mutableSetOf<String>()
        for ((d, options) in choices) {
            val c = options.singleOrNull()?.takeIf { claims[it.tx.key] == 1 } ?: continue
            val from = d.tx.pocket?.name.orEmpty()
            val to = c.tx.pocket?.name.orEmpty()
            val payload = d.payload.put("isPocketTransfer", true)
                .put("groupedTransactions", JSONArray().put(buildGroupEntry(d.tx, "From $from")).put(buildGroupEntry(c.tx, "To $to")))
            merged[d.tx.key] = d.tx.copy(description = "Pocket Transfer: $from to $to", category = null, rawPayload = payload.toString())
            used += c.tx.key
        }
        return transactions.filter { it.key !in used }.map { merged[it.key] ?: it }
    }

    fun reconcileReversals(transactions: List<UnifiedTransaction>): List<UnifiedTransaction> {
        val facts = transactions.map(::evidence)
        val refunds = facts.filter { it.tx.direction == Direction.CREDIT && it.refund }
        val debits = facts.filter { it.tx.direction == Direction.DEBIT && !it.internal }
        // A receipt enriched with a bank charge keeps the original bank evidence.
        // Match reversals against that evidence rather than the receipt's merchant/code.
        val debitEvidence = debits.associate { d -> d.tx.key to bankPaymentEvidence(d.tx) }
        val index = debits.groupBy { it.tx.money.currencyCode to it.tx.money.amountMinor }
        val choices = refunds.associate { c -> c.tx.key to index[c.tx.money.currencyCode to c.tx.money.amountMinor].orEmpty().filter { d ->
            val payment = debitEvidence[d.tx.key] ?: d
            val age = Duration.between(payment.tx.occurredAt, c.tx.occurredAt)
            c.tx.isConfirmed && c.reference.isBlank() && !d.tx.isReversal && c.tx.provider == payment.tx.provider &&
                age >= Duration.ZERO && age <= Duration.ofDays(14) && compatibleAccount(c.tx, payment.tx) &&
                c.code.endsWith("-R", true) && c.code.dropLast(2).equals(payment.code, true) && reversalIdentityMatches(c, payment)
        } }
        val reverseCount = choices.values.flatten().groupingBy { it.tx.key }.eachCount()
        val used = mutableSetOf<String>()
        val replacements = refunds.mapNotNull { c ->
            val d = choices[c.tx.key]?.singleOrNull()?.takeIf { reverseCount[it.tx.key] == 1 } ?: return@mapNotNull null
            used += c.tx.key
            val payload = JSONObject(d.payload.toString()).put("isReversal", true).put("originalChargeId", d.tx.providerTransactionId)
            val groups = payload.optJSONArray("groupedTransactions") ?: JSONArray().put(buildGroupEntry(d.tx, "Original Charge"))
            groups.put(buildGroupEntry(c.tx, "Refund"))
            payload.put("groupedTransactions", groups)
            d.tx.key to d.tx.copy(description = "${d.tx.description} (Reversed)", isReversal = true, rawPayload = payload.toString())
        }.toMap()
        return transactions.filter { it.key !in used }.map { replacements[it.key] ?: it }
    }

    private fun reversalIdentityMatches(credit: Evidence, debit: Evidence): Boolean {
        if (credit.tx.provider == Provider.JAGO && debit.tx.provider == Provider.JAGO &&
            credit.origin == "jago-local-hive" && debit.origin == "jago-local-hive" &&
            (debit.code == "PSD02" || debit.code.startsWith("VISA-ECOM-EDC-"))) {
            // Native card reversals share f6 with their charge; counterpart text can
            // instead contain a card mask on one side and merchant text on the other.
            fun reference(row: Evidence) = (row.payload.optJSONObject("fields")?.opt("f6") as? String)
                ?.trim()?.takeIf { it.isNotBlank() && !it.all { char -> char == '0' } }
            val creditReference = reference(credit)
            val debitReference = reference(debit)
            if (creditReference != null || debitReference != null) return creditReference != null && creditReference == debitReference
        }
        return credit.merchant == debit.merchant
    }

    private fun paymentProvider(tx: UnifiedTransaction): Provider = tx.canonicalKey?.substringBefore(':')
        ?.let { runCatching { Provider.valueOf(it) }.getOrNull() } ?: tx.provider

    private fun bankPaymentEvidence(tx: UnifiedTransaction): Evidence? {
        if (tx.provider == Provider.JAGO) return evidence(tx)
        if (paymentProvider(tx) != Provider.JAGO) return null
        val groups = payloadOf(tx).optJSONArray("groupedTransactions") ?: return null
        val group = (0 until groups.length()).mapNotNull(groups::optJSONObject).singleOrNull {
            it.optString("provider") == Provider.JAGO.name && "JAGO:${it.optString("providerTransactionId")}" == tx.key
        } ?: return null
        return runCatching { evidence(tx.copy(provider = Provider.JAGO, providerTransactionId = group.getString("providerTransactionId"),
            description = group.getString("description"), rawPayload = group.getString("rawPayload"),
            occurredAt = Instant.ofEpochMilli(group.getLong("occurredAtEpochMillis")))) }.getOrNull()
    }

    private fun reconcilePartialRefunds(transactions: List<UnifiedTransaction>): List<UnifiedTransaction> {
        val facts = transactions.map(::evidence)
        val debits = facts.filter { it.tx.direction == Direction.DEBIT && !it.tx.isReversal }.associateBy { it.tx.key }
        val refunds = facts.filter { it.tx.direction == Direction.CREDIT && it.refund && it.reference.isNotBlank() }
        // Group aliases retain original provider identities after bank/order enrichment.
        val references = mutableMapOf<Triple<Provider, String, String>, MutableList<Evidence>>()
        fun register(provider: Provider, id: String, debit: Evidence) {
            for (alias in setOf(id, id.substringAfter(":"))) {
                references.getOrPut(Triple(provider, alias, debit.tx.money.currencyCode)) { mutableListOf() }.add(debit)
            }
        }
        for (debit in debits.values) {
            register(debit.tx.provider, debit.tx.providerTransactionId, debit)
            val groups = debit.payload.optJSONArray("groupedTransactions")
            for (i in 0 until (groups?.length() ?: 0)) {
                val group = groups?.optJSONObject(i) ?: continue
                val provider = runCatching { Provider.valueOf(group.getString("provider")) }.getOrNull() ?: continue
                group.optString("providerTransactionId").takeIf(String::isNotBlank)?.let { register(provider, it, debit) }
            }
        }
        val grouped = refunds.mapNotNull { credit ->
            if (!credit.tx.isConfirmed && !credit.payload.optBoolean("verifiedRefund")) return@mapNotNull null
            val debit = references[Triple(credit.tx.provider, credit.reference, credit.tx.money.currencyCode)]
                .orEmpty().distinctBy { it.tx.key }.singleOrNull { d -> compatibleAccount(d.tx, credit.tx) && credit.tx.occurredAt >= d.tx.occurredAt }
                ?: return@mapNotNull null
            debit.tx.key to credit.tx
        }.groupBy({ it.first }, { it.second })
        val used = mutableSetOf<String>()
        val adjusted = transactions.map { debit ->
            val credits = grouped[debit.key].orEmpty()
            val refunded = credits.fold(BigInteger.ZERO) { sum, credit -> sum + BigInteger.valueOf(credit.money.amountMinor) }
            if (credits.isEmpty() || refunded > BigInteger.valueOf(debit.money.amountMinor)) debit else {
                used += credits.map { it.key }
                val payload = payloadOf(debit).put("grossPaidAmountMinor", debit.money.amountMinor).put("refundedAmountMinor", refunded.toLong())
                val groups = payload.optJSONArray("groupedTransactions") ?: JSONArray().put(buildGroupEntry(debit, "Original Charge"))
                credits.forEach { groups.put(buildGroupEntry(it, "Partial Refund")) }
                payload.put("groupedTransactions", groups)
                val remaining = debit.money.amountMinor - refunded.toLong()
                debit.copy(money = if (remaining > 0) debit.money.copy(amountMinor = remaining) else debit.money,
                    isReversal = remaining == 0L, description = if (remaining == 0L) "${debit.description} (Reversed)" else debit.description,
                    rawPayload = payload.toString())
            }
        }
        return adjusted.filter { it.key !in used }
    }

    internal fun mergeGroupedTransaction(primary: UnifiedTransaction, secondary: UnifiedTransaction): UnifiedTransaction {
        val payload = payloadOf(primary)
        val existing = payload.optJSONArray("groupedTransactions")
        val grouped = JSONArray()
        if (existing != null && existing.length() > 0) {
            for (i in 0 until existing.length()) existing.optJSONObject(i)?.let { grouped.put(it) }
        } else {
            val primaryRole = when (primary.provider) {
                Provider.SHOPEE -> if (payload.optString("origin") == "shopee-digital-api") "Digital Purchase" else "Marketplace Order"
                Provider.GOJEK, Provider.GRAB -> "Trip / Ride"
                Provider.JAGO -> "Transaction"
            }
            grouped.put(buildGroupEntry(primary, primaryRole))
        }
        val present = (0 until grouped.length()).mapNotNull(grouped::optJSONObject).any {
            it.optString("provider") == secondary.provider.name &&
                it.optString("providerTransactionId") == secondary.providerTransactionId
        }
        if (!present) {
            val role = when {
                secondary.provider == Provider.JAGO -> if (secondary.cardLast4 != null) "Card Payment" else "Bank Payment"
                payloadOf(secondary).optText("origin") in setOf("gopay-order-history", "grab-wallet-api") -> "Wallet Payment"
                else -> "Linked Record"
            }
            grouped.put(buildGroupEntry(secondary, role))
        }
        payload.put("groupedTransactions", grouped)
        secondary.pocket?.let { if (payload.optText("pocketName").isBlank()) payload.put("pocketName", it.name) }
        secondary.cardLast4?.let { if (payload.optText("cardLast4").isBlank()) payload.put("cardLast4", it) }

        return primary.copy(
            money = secondary.money,
            occurredAt = secondary.occurredAt,
            canonicalKey = secondary.key,
            isReversal = secondary.isReversal,
            isConfirmed = secondary.isConfirmed,
            userNote = secondary.userNote ?: primary.userNote,
            classificationIsManual = secondary.classificationIsManual || primary.classificationIsManual,
            category = when {
                secondary.classificationIsManual -> secondary.category
                primary.classificationIsManual -> primary.category
                else -> secondary.category ?: primary.category
            },
            aiReasoning = secondary.aiReasoning ?: primary.aiReasoning,
            cardLast4 = primary.cardLast4 ?: secondary.cardLast4,
            pocket = primary.pocket ?: secondary.pocket,
            isQris = primary.isQris || secondary.isQris,
            rawPayload = payload.toString(),
        )
    }

    internal fun buildGroupEntry(tx: UnifiedTransaction, role: String): JSONObject {
        return JSONObject()
            .put("provider", tx.provider.name)
            .put("role", role)
            .put("providerTransactionId", tx.providerTransactionId)
            .put("description", tx.description)
            .put("direction", tx.direction.name)
            .put("amountMinor", tx.money.amountMinor)
            .put("currencyCode", tx.money.currencyCode)
            .put("occurredAtEpochMillis", tx.occurredAt.toEpochMilli())
            .put("pocketName", tx.pocket?.name)
            .put("cardLast4", tx.cardLast4)
            .put("isQris", tx.isQris)
            .put("rawPayload", tx.rawPayload)
    }

    private fun isMatchingProvider(jagoTx: UnifiedTransaction, targetProvider: Provider): Boolean {
        val text = "${jagoTx.description} ${jagoTx.rawPayload}".lowercase(Locale.ROOT)
        return when (targetProvider) {
            Provider.SHOPEE -> "shopee" in text
            Provider.GOJEK -> listOf("gojek", "goride", "gocar", "gofood", "gopay", "gobills").any { it in text }
            Provider.GRAB -> listOf("grab", "ovo").any { it in text }
            Provider.JAGO -> false
        }
    }
}
