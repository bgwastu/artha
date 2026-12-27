package net.wastu.artha.data.cloud

import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import kotlin.random.Random
import net.wastu.artha.core.model.AccountingTime
import net.wastu.artha.core.model.Money
import net.wastu.artha.core.model.TransactionType
import net.wastu.artha.core.model.UnifiedTransaction
import net.wastu.artha.core.model.formatMoney
import net.wastu.artha.data.analysis.AiRecord
import net.wastu.artha.data.analysis.AnalysisSnapshot
import net.wastu.artha.data.analysis.AnalysisStore
import net.wastu.artha.data.analysis.SpendingProjector
import net.wastu.artha.data.analysis.TestPrefs
import net.wastu.artha.data.demo.DemoLedger
import net.wastu.artha.data.ledger.TransactionEntity
import net.wastu.artha.ui.formatTime
import net.wastu.artha.ui.paymentRowAmount
import net.wastu.artha.ui.screens.buildMonthGroups
import net.wastu.artha.ui.screens.buildReviewQueue
import net.wastu.artha.ui.screens.mostUsedCategories
import net.wastu.artha.ui.screens.txMerchantKey
import net.wastu.artha.ui.transactionHumanLine
import net.wastu.artha.ui.transactionTags
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Writes what this app shows for a ledger and its edits, read the way a device receiving them through sync
 * reads them, so the Rust core in `core/` can be checked against it. Runs only when asked:
 * `ARTHA_GOLDEN_DIR` receives the synthetic fixture; `ARTHA_PROD_DIR` holds a private copy of a real ledger
 * (`ledger.jsonl`, `prefs.json`) and receives `golden.json` next to it, never in the repository.
 */
class CoreGoldenExport {
    @Test fun demoLedger() {
        val dir = System.getenv("ARTHA_GOLDEN_DIR")
        assumeTrue(dir != null)
        val now = Instant.parse("2026-11-30T05:00:00Z")
        val demo = DemoLedger.generate(now, ZoneId.of("Asia/Jakarta"))
        val rows = demo.transactions.filter { it.occurredAt.isAfter(now - Duration.ofDays(75)) }
        val keys = rows.map { it.key }.toSet()
        val store = AnalysisStore(TestPrefs().context)
        store.mergeImportedAnalysis(null, demo.labels.filter { it.key in keys })
        edit(store, rows)
        File(dir!!).mkdirs()
        File(dir, "demo.json").writeText(fixture(rows, store.snapshot.value).put("records", sealed()).toString())
    }

    @Test fun productionCopy() {
        val dir = System.getenv("ARTHA_PROD_DIR")
        assumeTrue(dir != null)
        val rows = File(dir, "ledger.jsonl").readLines().filter { it.isNotBlank() }.map { line ->
            val row = JSONObject(line)
            fun text(name: String) = if (row.isNull(name)) null else row.getString(name)
            TransactionEntity(row.getString("provider"), row.getString("providerTransactionId"), row.getString("direction"),
                row.getLong("amountMinor"), row.getString("currencyCode"), row.getLong("occurredAtEpochMillis"),
                row.getString("description"), row.getString("rawPayload"), text("pocketId"), text("pocketName"), 0).toDomain()
        }
        val prefs = JSONObject(File(dir, "prefs.json").readText())
        val store = AnalysisStore(TestPrefs(prefs.keys().asSequence().associateWith { prefs.getString(it) }).context)
        File(dir, "golden.json").writeText(fixture(rows, store.snapshot.value).toString())
    }

    /** Edits a person makes, aimed at every name a merged payment answers to. */
    private fun edit(store: AnalysisStore, rows: List<UnifiedTransaction>) {
        val random = Random(11)
        val shown = SpendingProjector().project(rows, store.snapshot.value).transactions
        store.addCustomCategory("Pets")
        store.addCustomCategory("Side Gigs", TransactionType.INCOME)
        store.removeCustomCategory("Personal Care")
        store.setCategoryIcon("Pets", "pets")
        for (tx in shown) {
            val names = listOf(tx.key, "${tx.provider.name}:${tx.providerTransactionId}") + groupKeys(tx)
            val key = names[random.nextInt(names.size)]
            when (random.nextInt(12)) {
                0 -> store.setUserNote(key, "Note ${random.nextInt(100)} for café & \"friends\"")
                1 -> store.setClassification(key, "Pets", "Picked by hand")
                2 -> store.setClassification(key, "Groceries", "AI suggestion: looks like food", manual = false)
                3 -> store.setTypeOverride(key, TransactionType.entries[random.nextInt(TransactionType.entries.size)])
                4 -> store.clearClassification(key)
                5 -> { store.setUserNote(key, "Temporary"); store.setUserNote(key, "") }
                6 -> store.recordCategoryFailures(listOf(key), "Model unavailable")
            }
        }
        store.removeCustomCategory("Pets")
        // Labels the AI was unsure about, for the review queue.
        shown.filter { it.type == TransactionType.EXPENSE }.filterIndexed { i, _ -> i % 4 == 0 }.forEachIndexed { i, tx ->
            val category = listOf("Dining Out", "Groceries", "Transport")[i % 3]
            store.mergeSynced { s ->
                s.copy(
                    categories = s.categories + (tx.key to category), reasons = s.reasons + (tx.key to "AI suggestion: hard to tell"),
                    manualCategories = s.manualCategories - tx.key, aiRecords = s.aiRecords + (tx.key to AiRecord(confidence = 40 + i % 60)),
                )
            }
        }
    }

    private fun groupKeys(tx: UnifiedTransaction): List<String> {
        val groups = runCatching { JSONObject(tx.rawPayload).optJSONArray("groupedTransactions") }.getOrNull() ?: return emptyList()
        return (0 until groups.length()).mapNotNull { groups.optJSONObject(it) }
            .map { "${it.optString("provider")}:${it.optString("providerTransactionId")}" }
    }

    /** What a device that only knows the synced items shows: ledger rows as Room returns them, edits folded in order. */
    private fun fixture(rows: List<UnifiedTransaction>, source: AnalysisSnapshot): JSONObject {
        val items = AnalysisItems.all(source) + rows.map(LedgerItems::item)
        val ledger = items.filter { LedgerItems.isLedger(it.id) }
            .map { TransactionEntity.fromDomain(LedgerItems.transaction(it), Instant.EPOCH).toDomain() }
            .sortedWith(compareByDescending<UnifiedTransaction> { it.occurredAt }.thenBy { it.provider.name }.thenBy { it.providerTransactionId })
        val snapshot = items.filterNot { LedgerItems.isLedger(it.id) }.fold(AnalysisSnapshot()) { s, item -> AnalysisItems.apply(s, item) }
        val projection = SpendingProjector().project(ledger, snapshot)
        return JSONObject()
            .put("items", JSONArray(items.map { JSONObject().put("id", it.id).put("ts", it.ts).put("body", it.body) }))
            .put("transactions", JSONArray(projection.transactions.map(::transaction)))
            .put("providerCounts", JSONObject(projection.providerCounts.mapKeys { it.key.name }))
            .put("snapshot", snapshot(snapshot))
            .also { review(it, projection.transactions, snapshot) }
    }

    /** The review queue and the whole-month merchant groups of every month, as the review screens build them. */
    private fun review(into: JSONObject, rows: List<UnifiedTransaction>, snapshot: AnalysisSnapshot) {
        val months = rows.map { YearMonth.from(it.occurredAt.atZone(AccountingTime.zone)) }.distinct()
        into.put("review", JSONObject(months.associate { month ->
            month.toString() to JSONArray(buildReviewQueue(rows, snapshot, emptySet(), LocalDate.of(2000, 1, 1), month).map { item ->
                JSONObject().put("key", item.tx.key).put("merchant", item.merchant).put("category", item.aiCategory)
                    .put("confidence", snapshot.aiRecords[item.tx.key]?.confidence ?: JSONObject.NULL)
                    .put("reason", item.reason ?: JSONObject.NULL).put("alternatives", JSONArray(item.alternatives))
                    .put("similar", JSONArray(item.siblingKeys))
            })
        }))
        into.put("groups", JSONObject(months.flatMap { month ->
            listOf(TransactionType.EXPENSE, TransactionType.INCOME).map { type ->
                val groups = buildMonthGroups(rows, snapshot, month, type).map { group ->
                    JSONObject().put("id", txMerchantKey(group.transactions.first())).put("merchant", group.merchant)
                        .put("keys", JSONArray(group.transactions.map { it.key })).put("total", formatMoney(Money(group.totalMinor)))
                        .put("totalMinor", group.totalMinor).put("category", group.category ?: JSONObject.NULL).put("mixed", group.mixed)
                }
                "$month:${type.name}" to JSONObject()
                    .put("chips", JSONArray(mostUsedCategories(rows, snapshot, type, snapshot.categoriesFor(type))))
                    .put("groups", JSONArray(groups))
            }
        }.toMap()))
    }

    private fun transaction(tx: UnifiedTransaction) = JSONObject()
        .put("key", tx.key).put("provider", tx.provider.name).put("providerTransactionId", tx.providerTransactionId)
        .put("direction", tx.direction.name).put("amountMinor", tx.money.amountMinor).put("currencyCode", tx.money.currencyCode)
        .put("occurredAt", tx.occurredAt.toEpochMilli()).put("description", tx.description).put("rawPayload", tx.rawPayload)
        .put("pocketId", tx.pocket?.providerPocketId ?: JSONObject.NULL).put("pocketName", tx.pocket?.name ?: JSONObject.NULL)
        .put("isQris", tx.isQris).put("cardLast4", tx.cardLast4 ?: JSONObject.NULL).put("userNote", tx.userNote ?: JSONObject.NULL)
        .put("category", tx.category ?: JSONObject.NULL).put("aiReasoning", tx.aiReasoning ?: JSONObject.NULL)
        .put("isReversal", tx.isReversal).put("isConfirmed", tx.isConfirmed).put("canonicalKey", tx.canonicalKey ?: JSONObject.NULL)
        .put("classificationIsManual", tx.classificationIsManual).put("typeOverride", tx.typeOverride?.name ?: JSONObject.NULL)
        .put("type", tx.type.name)
        .put("title", transactionHumanLine(tx)).put("amount", paymentRowAmount(tx)).put("time", formatTime(tx.occurredAt))
        .put("tags", JSONArray(transactionTags(tx).map { "${it.kind.name}:${it.label}" }))

    private fun snapshot(s: AnalysisSnapshot) = JSONObject()
        .put("userNotes", JSONObject(s.userNotes)).put("categories", JSONObject(s.categories)).put("reasons", JSONObject(s.reasons))
        .put("knowledge", s.knowledge).put("customCategories", JSONArray(s.customCategories)).put("incomeCategories", JSONArray(s.incomeCategories))
        .put("typeOverrides", JSONObject(s.typeOverrides)).put("categoryIcons", JSONObject(s.categoryIcons))
        .put("updatedAt", JSONObject(s.updatedAt)).put("deletedCategories", JSONObject(s.deletedCategories))
        .put("manualCategories", JSONArray(s.manualCategories.sorted()))
        .put("aiRecords", JSONObject(s.aiRecords.mapValues { it.value.toJson() }))

    /** Records sealed by this app, for the Rust core to open. The key is only for this test. */
    private fun sealed(): JSONObject {
        val key = SyncKey("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8")
        val samples = listOf("note:JAGO:1" to 5L, "tx:JAGO:1" to 0L, "label:GOJEK:é/ü" to 1_700_000_000_000L)
        return JSONObject().put("secret", key.secret).put("token", key.token).put("records", JSONArray(samples.map { (id, ts) ->
            val body = JSONObject().put("value", "Kopi ☕ / \"teh\"")
            val text = JSONObject().put("id", id).put("body", body).toString()
            val recordId = key.recordId(id)
            JSONObject().put("localId", id).put("id", recordId).put("ts", ts).put("data", key.seal(recordId, ts, text)).put("body", body)
        }))
    }
}
