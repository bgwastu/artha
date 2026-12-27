package net.wastu.artha.data.cloud

import java.security.MessageDigest
import java.time.Instant
import net.wastu.artha.core.model.Direction
import net.wastu.artha.core.model.Money
import net.wastu.artha.core.model.Pocket
import net.wastu.artha.core.model.Provider
import net.wastu.artha.core.model.TransactionType
import net.wastu.artha.core.model.UnifiedTransaction
import net.wastu.artha.data.analysis.AI_REASON_PREFIX
import net.wastu.artha.data.analysis.AiRecord
import net.wastu.artha.data.analysis.AnalysisSnapshot
import net.wastu.artha.data.analysis.AnalysisStore
import net.wastu.artha.core.model.toLowerHex
import net.wastu.artha.data.analysis.CategoryContext
import net.wastu.artha.data.analysis.MERCHANT_REASON_PREFIX
import net.wastu.artha.data.ledger.ProviderObservations
import org.json.JSONObject

/** One syncable fact. [id] names it on every device; the newer [ts] wins. */
internal data class SyncItem(val id: String, val ts: Long, val body: JSONObject) {
    val hash: String
        get() = MessageDigest.getInstance("SHA-256").digest(CategoryContext.canonical(body).toByteArray(Charsets.UTF_8)).toLowerHex()
}

/** Raw ledger rows. They never change, so they have no age: whichever copy arrives first stays. */
internal object LedgerItems {
    private const val PREFIX = "tx:"

    fun isLedger(id: String) = id.startsWith(PREFIX)

    fun id(tx: UnifiedTransaction) = "$PREFIX${tx.provider.name}:${tx.providerTransactionId}"

    fun item(tx: UnifiedTransaction) = SyncItem(
        id(tx), 0,
        JSONObject().put("provider", tx.provider.name).put("providerTransactionId", tx.providerTransactionId)
            .put("direction", tx.direction.name).put("amountMinor", tx.money.amountMinor)
            .put("currencyCode", tx.money.currencyCode).put("occurredAt", tx.occurredAt.toEpochMilli())
            .put("description", tx.description).put("rawPayload", tx.rawPayload)
            .put("pocketId", tx.pocket?.providerPocketId ?: JSONObject.NULL)
            .put("pocketName", tx.pocket?.name ?: JSONObject.NULL),
    )

    fun transaction(item: SyncItem): UnifiedTransaction {
        val body = item.body
        val transaction = UnifiedTransaction(
            provider = Provider.valueOf(body.getString("provider")),
            providerTransactionId = body.getString("providerTransactionId"),
            direction = Direction.valueOf(body.getString("direction")),
            money = Money(body.getLong("amountMinor"), body.getString("currencyCode")),
            occurredAt = Instant.ofEpochMilli(body.getLong("occurredAt")),
            description = body.getString("description"),
            rawPayload = body.getString("rawPayload").also { JSONObject(it) },
            pocket = body.text("pocketId")?.let { Pocket(it, body.getString("pocketName")) },
        )
        require(id(transaction) == item.id)
        // An invalid revision row would break every later read of the ledger.
        if (ProviderObservations.isObservation(transaction)) ProviderObservations.requireReadable(transaction)
        return transaction
    }
}

/** The user's own edits, one item per payment field or category. Removals keep their stamp so they travel too. */
internal object AnalysisItems {
    private const val NOTE = "note"
    private const val LABEL = "cat"
    private const val TYPE = "type"
    private const val ICON = "icon"
    private const val KNOWLEDGE = "knowledge"
    private const val EXPENSE = "expense"
    private const val INCOME = "income"
    private const val INCOME_TOMBSTONE = "income:"

    fun all(snapshot: AnalysisSnapshot): List<SyncItem> = ids(snapshot).mapNotNull { find(snapshot, it) }

    private fun ids(s: AnalysisSnapshot): Set<String> {
        fun stamped(prefix: String) = s.updatedAt.keys.filter { it.startsWith("$prefix:") }.map { it.substringAfter(':') }
        fun ids(kind: String, keys: Iterable<String>) = keys.map { "$kind:$it" }
        val (incomeGone, expenseGone) = s.deletedCategories.keys.partition { it.startsWith(INCOME_TOMBSTONE) }
        return buildSet {
            addAll(ids(NOTE, s.userNotes.keys + stamped(NOTE)))
            addAll(ids(LABEL, s.categories.keys + s.reasons.keys + s.manualCategories + stamped(LABEL)))
            addAll(ids(TYPE, s.typeOverrides.keys + stamped(TYPE)))
            addAll(ids(ICON, s.categoryIcons.keys + stamped(ICON)))
            addAll(ids(EXPENSE, s.customCategories + expenseGone))
            addAll(ids(INCOME, s.incomeCategories + incomeGone.map { it.removePrefix(INCOME_TOMBSTONE) }))
            add(KNOWLEDGE)
        }
    }

    fun find(s: AnalysisSnapshot, id: String): SyncItem? {
        val key = id.substringAfter(':', "")
        return when (id.substringBefore(':')) {
            NOTE -> value(id, s.userNotes[key], s.updatedAt[id])
            TYPE -> value(id, s.typeOverrides[key], s.updatedAt[id])
            ICON -> value(id, s.categoryIcons[key], s.updatedAt[id])
            KNOWLEDGE -> value(id, s.knowledge.ifEmpty { null }, s.updatedAt[id])
            LABEL -> label(s, id, key)
            EXPENSE -> listed(s, id, key, TransactionType.EXPENSE)
            INCOME -> listed(s, id, key, TransactionType.INCOME)
            else -> null
        }
    }

    private fun value(id: String, value: String?, ts: Long?) =
        if (value == null && ts == null) null else SyncItem(id, ts ?: 0, JSONObject().put("value", value ?: JSONObject.NULL))

    /** A payment's category, reason, pick and what the AI knew, so another device does not ask the model again. */
    private fun label(s: AnalysisSnapshot, id: String, key: String): SyncItem? {
        val category = s.categories[key]
        val reason = s.reasons[key]
        val manual = key in s.manualCategories
        val ts = s.updatedAt["$LABEL:$key"]
        if (category == null && reason == null && !manual && ts == null) return null
        // A failed request is this device's own business.
        val ai = s.aiRecords[key]?.copy(failure = null)?.takeUnless { it.isEmpty }
        return SyncItem(
            id, ts ?: 0,
            JSONObject().put("category", category ?: JSONObject.NULL).put("reason", reason ?: JSONObject.NULL)
                .put("manual", manual).put("ai", ai?.toJson() ?: JSONObject.NULL),
        )
    }

    private fun stampKey(type: TransactionType, name: String) =
        if (type == TransactionType.INCOME) "incomeCat:$name" else "customCat:$name"

    private fun tombstoneKey(type: TransactionType, name: String) =
        if (type == TransactionType.INCOME) "$INCOME_TOMBSTONE$name" else name

    private fun listed(s: AnalysisSnapshot, id: String, name: String, type: TransactionType): SyncItem? {
        val present = name in s.categoriesFor(type)
        val removedAt = s.deletedCategories[tombstoneKey(type, name)]
        if (!present && removedAt == null) return null
        val ts = if (present) s.updatedAt[stampKey(type, name)] ?: 0 else removedAt!!
        return SyncItem(id, ts, JSONObject().put("present", present))
    }

    /** Takes [item] unless this device's own copy is newer. */
    fun apply(s: AnalysisSnapshot, item: SyncItem): AnalysisSnapshot {
        val local = find(s, item.id)
        if (local != null && (item.ts < local.ts || item.ts == local.ts && item.hash == local.hash)) return s
        val key = item.id.substringAfter(':', "")
        val value = item.body.text("value")
        fun stamps(name: String = item.id) = s.updatedAt.with(name, item.ts.takeIf { it > 0 })
        return when (item.id.substringBefore(':')) {
            NOTE -> s.copy(userNotes = s.userNotes.with(key, value), updatedAt = stamps())
            TYPE -> s.copy(typeOverrides = s.typeOverrides.with(key, value), updatedAt = stamps())
            ICON -> s.copy(categoryIcons = s.categoryIcons.with(key, value), updatedAt = stamps())
            KNOWLEDGE -> s.copy(knowledge = value.orEmpty(), updatedAt = stamps())
            LABEL -> {
                // Only the age differs: keep this device's AI state, including a failure it recorded.
                if (local?.hash == item.hash) return s.copy(updatedAt = stamps())
                val ai = item.body.optJSONObject("ai")?.let(AiRecord::fromJson)
                s.copy(
                    categories = s.categories.with(key, item.body.text("category")),
                    reasons = s.reasons.with(key, item.body.text("reason")),
                    manualCategories = if (item.body.getBoolean("manual")) s.manualCategories + key else s.manualCategories - key,
                    aiRecords = s.aiRecords.with(key, ai),
                    updatedAt = stamps(),
                )
            }
            EXPENSE -> list(s, key, TransactionType.EXPENSE, item)
            INCOME -> list(s, key, TransactionType.INCOME, item)
            else -> throw IllegalArgumentException("Unknown synced item")
        }
    }

    /**
     * Run when a device joins: labels it made on its own become the weakest claim, so connecting a phone that
     * categorized the same payments by itself cannot overwrite picks made on the others. Every other label
     * outranks those, including picks saved before edits carried a stamp.
     */
    fun weakenAutomaticLabels(s: AnalysisSnapshot): AnalysisSnapshot {
        val ranked = (s.categories.keys + s.manualCategories).associate { key ->
            val reason = s.reasons[key].orEmpty()
            val automatic = key !in s.manualCategories &&
                (reason.startsWith(AI_REASON_PREFIX) || reason.startsWith(MERCHANT_REASON_PREFIX))
            val id = "$LABEL:$key"
            id to if (automatic) AnalysisStore.FIRST_AUTOMATIC_STAMP
            else maxOf(s.updatedAt[id] ?: 0, AnalysisStore.FIRST_AUTOMATIC_STAMP + 1)
        }
        return s.copy(updatedAt = s.updatedAt + ranked)
    }

    private fun list(s: AnalysisSnapshot, name: String, type: TransactionType, item: SyncItem): AnalysisSnapshot {
        val present = item.body.getBoolean("present")
        val current = s.categoriesFor(type)
        val names = if (!present) current - name else if (name in current) current else current + name
        val tombstone = tombstoneKey(type, name)
        val next = s.copy(
            deletedCategories = s.deletedCategories.with(tombstone, item.ts.takeIf { !present }),
            updatedAt = if (present) s.updatedAt.with(stampKey(type, name), item.ts.takeIf { it > 0 }) else s.updatedAt,
        )
        return if (type == TransactionType.INCOME) next.copy(incomeCategories = names) else next.copy(customCategories = names)
    }

    private fun <V : Any> Map<String, V>.with(key: String, value: V?) = if (value == null) this - key else this + (key to value)
}

internal fun JSONObject.text(name: String): String? = if (isNull(name)) null else getString(name)
