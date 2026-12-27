package net.wastu.artha.data.export

import java.time.Instant
import net.wastu.artha.core.model.Provider
import net.wastu.artha.core.model.TransactionType
import net.wastu.artha.core.model.UnifiedTransaction
import net.wastu.artha.data.analysis.AnalysisSnapshot
import org.json.JSONArray
import org.json.JSONObject

/**
 * Manual export for backup and offline analysis; one JSON object per line (JSONL). Rows are the raw ledger
 * facts, so importing a file restores exactly what was saved; reconciliation runs again on the phone.
 */
object LedgerJsonlExport {
    const val VERSION = 2

    fun build(rawLedger: List<UnifiedTransaction>, snapshot: AnalysisSnapshot, exportedAt: Instant): String {
        val counts = Provider.entries.associateWith { provider -> rawLedger.count { it.provider == provider } }
        val lines = buildList {
            add(metaLine(rawLedger.size, counts, snapshot, exportedAt))
            rawLedger.forEach { add(transactionLine(it, snapshot)) }
        }
        return lines.joinToString("\n") + "\n"
    }

    private fun metaLine(
        transactionCount: Int,
        counts: Map<Provider, Int>,
        snapshot: AnalysisSnapshot,
        exportedAt: Instant,
    ): String = JSONObject()
        .put("record", "meta")
        .put("version", VERSION)
        .put("exportedAt", exportedAt.toString())
        .put("transactionCount", transactionCount)
        .put("providers", JSONObject(counts.mapKeys { (provider, _) -> provider.name }))
        .put(
            "analysis",
            JSONObject()
                .put("knowledge", snapshot.knowledge)
                .put("customCategories", JSONArray(snapshot.customCategories))
                .put("incomeCategories", JSONArray(snapshot.incomeCategories))
                .put("typeOverrides", JSONObject(snapshot.typeOverrides as Map<*, *>))
                .put("categoryIcons", JSONObject(snapshot.categoryIcons as Map<*, *>))
                .put("userNotes", JSONObject(snapshot.userNotes as Map<*, *>))
                .put("categories", JSONObject(snapshot.categories as Map<*, *>))
                .put("reasons", JSONObject(snapshot.reasons as Map<*, *>))
                .put("manualCategories", JSONArray(snapshot.manualCategories.toList()))
                .put("updatedAt", JSONObject(snapshot.updatedAt.mapValues { it.value.toString() } as Map<*, *>)),
        )
        .toString()

    private fun transactionLine(tx: UnifiedTransaction, snapshot: AnalysisSnapshot): String {
        val key = tx.key
        val reason = snapshot.reasons[key].orEmpty().ifBlank { tx.aiReasoning.orEmpty() }
        val override = snapshot.typeOverrides[key]?.let { name -> TransactionType.entries.firstOrNull { it.name == name } }
        // A note the user removed stays removed.
        val note = snapshot.userNotes[key] ?: tx.userNote.takeUnless { "note:$key" in snapshot.updatedAt }
        return JSONObject()
            .put("record", "transaction")
            .put("key", tx.key)
            .put("provider", tx.provider.name)
            .put("providerTransactionId", tx.providerTransactionId)
            .put("direction", tx.direction.name)
            .put("amountMinor", tx.money.amountMinor)
            .put("currencyCode", tx.money.currencyCode)
            .put("occurredAt", tx.occurredAt.toString())
            .put("description", tx.description)
            .put("pocketId", tx.pocket?.providerPocketId)
            .put("pocketName", tx.pocket?.name)
            .put("isQris", tx.isQris)
            .put("cardLast4", tx.cardLast4)
            .put("isReversal", tx.isReversal)
            .put("isConfirmed", tx.isConfirmed)
            .put("canonicalKey", tx.canonicalKey)
            .put("type", (override ?: tx.type).name)
            .put("category", snapshot.categories[key] ?: tx.category)
            .put("userNote", note)
            .put("classificationIsManual", tx.classificationIsManual || key in snapshot.manualCategories)
            .put("aiReasoning", reason)
            .put("rawPayload", tx.rawPayload)
            .toString()
    }
}
