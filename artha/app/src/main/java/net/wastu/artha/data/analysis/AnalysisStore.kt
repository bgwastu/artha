package net.wastu.artha.data.analysis

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import net.wastu.artha.core.model.TransactionType
import net.wastu.artha.core.model.UnifiedTransaction
import net.wastu.artha.data.export.ImportedLabels
import net.wastu.artha.ui.widget.AnalysisWidgetProvider
import org.json.JSONArray
import org.json.JSONObject

data class AiConfig(
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
)

data class AnalysisSnapshot(
    val userNotes: Map<String, String> = emptyMap(),
    val categories: Map<String, String> = emptyMap(),
    val reasons: Map<String, String> = emptyMap(),
    val knowledge: String = "",
    val aiConfig: AiConfig = AiConfig(),
    /** Expense categories. */
    val customCategories: List<String> = INITIAL_DEFAULT_CATEGORIES,
    val incomeCategories: List<String> = INITIAL_INCOME_CATEGORIES,
    /** Transaction key to [TransactionType] name, for payments the user reclassified. */
    val typeOverrides: Map<String, String> = emptyMap(),
    val categoryIcons: Map<String, String> = emptyMap(),
    val updatedAt: Map<String, Long> = emptyMap(),
    val deletedCategories: Map<String, Long> = emptyMap(),
    val manualCategories: Set<String> = emptySet(),
    val autoCategorize: Boolean = true,
    /** What the AI knows about each payment. Local cache, not backup content. */
    val aiRecords: Map<String, AiRecord> = emptyMap(),
) {
    fun categoriesFor(type: TransactionType): List<String> =
        if (type == TransactionType.INCOME) incomeCategories else customCategories

    val categoryFailures: Map<String, String> by lazy { aiRecords.mapNotNull { (k, r) -> r.failure?.let { k to it } }.toMap() }
    val aiMerchantConsistent: Set<String> by lazy { aiRecords.filterValues { it.merchantConsistent }.keys }
}

/** One payment's AI state: the evidence hash it was labeled from, how sure the model was, or why it gave up. */
data class AiRecord(
    val fingerprint: String? = null,
    /** 0 to 100. */
    val confidence: Int? = null,
    val failure: String? = null,
    /** The model said this merchant always means this category, so later payments can copy it. */
    val merchantConsistent: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        fingerprint?.let { put("f", it) }
        confidence?.let { put("c", it) }
        failure?.let { put("e", it) }
        if (merchantConsistent) put("m", true)
    }
    val isEmpty: Boolean get() = this == AiRecord()

    companion object {
        fun fromJson(json: JSONObject) = AiRecord(
            fingerprint = json.optString("f").ifBlank { null },
            confidence = if (json.has("c")) json.optInt("c").coerceIn(0, 100) else null,
            failure = json.optString("e").ifBlank { null },
            merchantConsistent = json.optBoolean("m", false),
        )
    }
}

val INITIAL_DEFAULT_CATEGORIES = listOf(
    "Groceries",
    "Dining Out",
    "Tech & Subscriptions",
    "Utilities & Bills",
    "Transport",
    "Medical & Health",
    "Shopping & Gear",
    "Personal Care",
    "Travel & Lodging",
    "Taxes & Admin",
)

const val INTEREST_INCOME_CATEGORY = "Interest & Returns"

val INITIAL_INCOME_CATEGORIES = listOf(
    "Salary",
    "Business",
    INTEREST_INCOME_CATEGORY,
    "Gifts",
    "Reimbursements",
    "Other Income",
)

class AnalysisStore(context: Context) {
    companion object {
        private const val AI_RECORDS = "ai_records"

        /** A payment's first automatic label is the weakest claim, so a pick made on another device outranks it. */
        const val FIRST_AUTOMATIC_STAMP = 1L

        /** Stamps only move forward per key: an edit made after seeing another device's value supersedes it even if this clock lags. */
        private fun stamp(previous: Long?, now: Long = System.currentTimeMillis()) = maxOf(now, (previous ?: 0L) + 1)

        private fun automaticStamp(previous: Long?) = if (previous == null) FIRST_AUTOMATIC_STAMP else stamp(previous)
    }
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = context.getSharedPreferences("artha_analysis_store", Context.MODE_PRIVATE)

    private val secret = StoredSecret(prefs, "artha_ai_config_key", "ai_api_key")
    private val _snapshot = MutableStateFlow(loadSnapshot())
    val snapshot: StateFlow<AnalysisSnapshot> = _snapshot.asStateFlow()

    private fun loadSnapshot(): AnalysisSnapshot {
        val notesJson = prefs.getString("user_notes", "{}") ?: "{}"
        val categoriesJson = prefs.getString("categories", "{}") ?: "{}"
        val reasonsJson = prefs.getString("reasons", "{}") ?: "{}"
        val knowledge = prefs.getString("knowledge", "") ?: ""
        val baseUrl = prefs.getString("ai_base_url", "") ?: ""
        val apiKey = secret.read()
        val model = prefs.getString("ai_model", "") ?: ""
        val customCategoriesJson = prefs.getString("custom_categories", null)
        val customCategories = if (customCategoriesJson == null) {
            val seeded = JSONArray(INITIAL_DEFAULT_CATEGORIES).toString()
            prefs.edit { putString("custom_categories", seeded) }
            INITIAL_DEFAULT_CATEGORIES
        } else {
            parseList(customCategoriesJson).ifEmpty { INITIAL_DEFAULT_CATEGORIES }
        }
        val incomeCategories = prefs.getString("income_categories", null)?.let(::parseList) ?: INITIAL_INCOME_CATEGORIES
        val categoryIconsJson = prefs.getString("custom_category_icons", "{}") ?: "{}"
        val updatedAtJson = prefs.getString("updated_at_map", "{}") ?: "{}"
        val deletedCatsJson = prefs.getString("deleted_categories_map", "{}") ?: "{}"
        val autoCategorize = prefs.getBoolean("auto_categorize", true)

        return AnalysisSnapshot(
            userNotes = parseMap(notesJson),
            categories = parseMap(categoriesJson),
            reasons = parseMap(reasonsJson),
            knowledge = knowledge,
            aiConfig = AiConfig(baseUrl, apiKey, model),
            customCategories = customCategories,
            incomeCategories = incomeCategories,
            typeOverrides = parseMap(prefs.getString("type_overrides", "{}") ?: "{}"),
            categoryIcons = parseMap(categoryIconsJson),
            updatedAt = parseLongMap(updatedAtJson),
            deletedCategories = parseLongMap(deletedCatsJson),
            manualCategories = parseList(prefs.getString("manual_categories", "[]") ?: "[]").toSet(),
            autoCategorize = autoCategorize,
            aiRecords = loadAiRecords(),
        )
    }

    /** Reads ai_records, folding the four maps older builds kept into it once. */
    private fun loadAiRecords(): Map<String, AiRecord> {
        prefs.getString(AI_RECORDS, null)?.let { json ->
            val obj = runCatching { JSONObject(json) }.getOrNull() ?: return emptyMap()
            return obj.keys().asSequence().mapNotNull { key -> obj.optJSONObject(key)?.let { key to AiRecord.fromJson(it) } }.toMap()
        }
        return emptyMap()
    }

    private fun aiRecordsJson(records: Map<String, AiRecord>): String =
        JSONObject().apply { for ((key, record) in records) if (!record.isEmpty) put(key, record.toJson()) }.toString()

    /** Persists [records] with any other prefs [extra] writes, all or nothing. */
    private fun saveAiRecords(records: Map<String, AiRecord>, message: String, keys: List<String> = emptyList(), extra: SharedPreferences.Editor.() -> Unit = {}) {
        val clean = records.filterValues { !it.isEmpty }
        checkedPreferenceEdit(prefs, keys + AI_RECORDS, message) {
            extra()
            putString(AI_RECORDS, aiRecordsJson(clean))
        }
    }

    @Synchronized
    fun setUserNote(transactionId: String, note: String) {
        val key = transactionId
        val currentNotes = _snapshot.value.userNotes.toMutableMap()
        val currentUpdated = _snapshot.value.updatedAt.toMutableMap()
        if (note.isBlank()) {
            currentNotes.remove(key)
        } else {
            currentNotes[key] = note.trim()
        }
        currentUpdated["note:$key"] = stamp(currentUpdated["note:$key"])
        checkedPreferenceEdit(prefs, listOf("user_notes", "updated_at_map"), "Note could not be saved") {
            putString("user_notes", JSONObject(currentNotes as Map<*, *>).toString())
            putString("updated_at_map", JSONObject(currentUpdated as Map<*, *>).toString())
        }
        _snapshot.value = _snapshot.value.copy(userNotes = currentNotes, updatedAt = currentUpdated)
    }

    @Synchronized
    fun setClassification(transactionId: String, category: String, reason: String, manual: Boolean = true) {
        val key = transactionId
        val currentCategories = _snapshot.value.categories.toMutableMap()
        val currentReasons = _snapshot.value.reasons.toMutableMap()
        val currentUpdated = _snapshot.value.updatedAt.toMutableMap()
        if (!manual && key in _snapshot.value.manualCategories) return
        val records = _snapshot.value.aiRecords.toMutableMap()
        // A user pick replaces whatever the AI knew; an AI or merchant label keeps its record but clears the failure.
        if (manual) records.remove(key) else records[key]?.let { records[key] = it.copy(failure = null) }
        val manualKeys = if (manual) _snapshot.value.manualCategories + key else _snapshot.value.manualCategories
        currentCategories[key] = category
        currentReasons[key] = reason
        currentUpdated["cat:$key"] = if (manual) stamp(currentUpdated["cat:$key"]) else automaticStamp(currentUpdated["cat:$key"])
        saveAiRecords(records, "Category could not be saved", listOf("manual_categories", "categories", "reasons", "updated_at_map")) {
            putString("manual_categories", JSONArray(manualKeys.toList()).toString())
            putString("categories", JSONObject(currentCategories as Map<*, *>).toString())
            putString("reasons", JSONObject(currentReasons as Map<*, *>).toString())
            putString("updated_at_map", JSONObject(currentUpdated as Map<*, *>).toString())
        }
        _snapshot.value = _snapshot.value.copy(
            manualCategories = manualKeys,
            categories = currentCategories,
            reasons = currentReasons,
            updatedAt = currentUpdated,
            aiRecords = records,
        )
        runCatching { AnalysisWidgetProvider.triggerUpdate(appContext) }
    }

    /** Lets the AI replace a user's pick after they confirmed "Replace your pick?". */
    @Synchronized
    fun removeManualCategory(key: String) {
        val manual = _snapshot.value.manualCategories - key
        if (manual == _snapshot.value.manualCategories) return
        val updated = _snapshot.value.updatedAt + ("cat:$key" to stamp(_snapshot.value.updatedAt["cat:$key"]))
        checkedPreferenceEdit(prefs, listOf("manual_categories", "updated_at_map"), "Category could not be saved") {
            putString("manual_categories", JSONArray(manual.toList()).toString())
            putString("updated_at_map", JSONObject(updated as Map<*, *>).toString())
        }
        _snapshot.value = _snapshot.value.copy(manualCategories = manual, updatedAt = updated)
    }

    /** Saves the suggestions whose input is unchanged since [input]; returns the keys actually saved. */
    @Synchronized
    fun commitCategorySuggestionKeys(candidates: List<CategoryCandidate>, suggestions: Map<String, CategorySuggestion>, input: AnalysisSnapshot): Set<String> {
        val current = _snapshot.value
        if (!sameRequestSettings(current, input)) return emptySet()
        val valid = candidates.filter { candidate ->
            val key = candidate.transaction.key
            (candidate.transaction.isExpense || candidate.transaction.isIncome) &&
                AiCategorization.fingerprint(candidate.transaction, current) == candidate.fingerprint &&
                !candidate.transaction.classificationIsManual && untouchedSince(current, input, key) &&
                AiCategorization.isValidFor(current, candidate.transaction, suggestions[key]?.category)
        }
        if (valid.isEmpty()) return emptySet()
        saveLabels(current, valid.associate { it.transaction.key to it.fingerprint }, suggestions, fromModel = true, "AI categories could not be saved")
        return valid.mapTo(mutableSetOf()) { it.transaction.key }
    }

    @Synchronized
    fun commitMerchantSuggestions(candidates: List<CategoryCandidate>, suggestions: Map<String, CategorySuggestion>, input: AnalysisSnapshot): Int {
        val current = _snapshot.value
        if (!sameRequestSettings(current, input)) return 0
        val valid = candidates.filter { candidate ->
            val key = candidate.transaction.key
            (candidate.transaction.isExpense || candidate.transaction.isIncome) &&
                !candidate.transaction.classificationIsManual && untouchedSince(current, input, key) &&
                AiCategorization.isValidFor(current, candidate.transaction, suggestions[key]?.category)
        }
        if (valid.isEmpty()) return 0
        saveLabels(current, valid.associate { it.transaction.key to it.fingerprint }, suggestions, fromModel = false, "Merchant categories could not be saved")
        return valid.size
    }

    @Synchronized
    fun commitMerchantSuggestions(
        suggestions: Map<String, CategorySuggestion>,
        input: AnalysisSnapshot,
        rows: List<UnifiedTransaction> = emptyList(),
    ): Int {
        val current = _snapshot.value
        if (!sameRequestSettings(current, input)) return 0
        val rowsByKey = rows.associateBy { it.key }
        val validKeys = suggestions.keys.filter { key ->
            val tx = rowsByKey[key]
            untouchedSince(current, input, key) && tx != null && AiCategorization.isValidFor(current, tx, suggestions[key]?.category)
        }
        if (validKeys.isEmpty()) return 0
        val fingerprints = validKeys.associateWith { key -> rowsByKey[key]?.let { AiCategorization.fingerprint(it, current) } }
        saveLabels(current, fingerprints, suggestions, fromModel = false, "Merchant categories could not be saved")
        return validKeys.size
    }

    private fun sameRequestSettings(current: AnalysisSnapshot, input: AnalysisSnapshot): Boolean =
        current.aiConfig == input.aiConfig && current.knowledge == input.knowledge && current.customCategories == input.customCategories && current.incomeCategories == input.incomeCategories

    /** The user did not pick a category or edit the note while the request ran. */
    private fun untouchedSince(current: AnalysisSnapshot, input: AnalysisSnapshot, key: String): Boolean =
        key !in current.manualCategories && current.userNotes[key] == input.userNotes[key] &&
            current.updatedAt["cat:$key"] == input.updatedAt["cat:$key"]

    /** Writes AI or merchant labels for [fingerprints]' keys; a null fingerprint keeps the saved one. */
    private fun saveLabels(
        current: AnalysisSnapshot,
        fingerprints: Map<String, String?>,
        suggestions: Map<String, CategorySuggestion>,
        fromModel: Boolean,
        message: String,
    ) {
        val keys = fingerprints.keys
        val categories = current.categories + keys.associateWith { suggestions.getValue(it).category }
        val reasons = current.reasons + keys.associateWith { suggestions.getValue(it).reason }
        val times = current.updatedAt + keys.associate { "cat:$it" to automaticStamp(current.updatedAt["cat:$it"]) }
        val records = current.aiRecords + keys.associateWith { key ->
            val old = current.aiRecords[key] ?: AiRecord()
            val suggestion = suggestions.getValue(key)
            AiRecord(
                fingerprint = fingerprints[key] ?: old.fingerprint,
                confidence = suggestion.percent,
                merchantConsistent = if (fromModel) suggestion.merchantConsistent else old.merchantConsistent,
            )
        }
        saveAiRecords(records, message, listOf("categories", "reasons", "updated_at_map")) {
            putString("categories", JSONObject(categories as Map<*, *>).toString())
            putString("reasons", JSONObject(reasons as Map<*, *>).toString())
            putString("updated_at_map", JSONObject(times as Map<*, *>).toString())
        }
        _snapshot.value = current.copy(categories = categories, reasons = reasons, updatedAt = times, aiRecords = records)
        runCatching { AnalysisWidgetProvider.triggerUpdate(appContext) }
    }

    @Synchronized
    fun recordCategoryFailures(keys: Collection<String>, message: String) {
        if (keys.isEmpty()) return
        val records = _snapshot.value.aiRecords.toMutableMap()
        for (k in keys) records[k] = (records[k] ?: AiRecord()).copy(failure = message)
        saveAiRecords(records, "Failures could not be saved")
        _snapshot.value = _snapshot.value.copy(aiRecords = records)
    }

    @Synchronized
    fun clearCategoryFailures(keys: Collection<String>) {
        val current = _snapshot.value.aiRecords
        val cleared = keys.filter { current[it]?.failure != null }
        if (cleared.isEmpty()) return
        val records = current.toMutableMap()
        for (k in cleared) records[k] = records.getValue(k).copy(failure = null)
        saveAiRecords(records, "Failures could not be cleared")
        _snapshot.value = _snapshot.value.copy(aiRecords = records)
    }

    @Synchronized
    fun setAutoCategorize(enabled: Boolean) {
        prefs.edit { putBoolean("auto_categorize", enabled) }
        _snapshot.value = _snapshot.value.copy(autoCategorize = enabled)
    }

    @Synchronized
    fun setKnowledge(knowledgeText: String) {
        val clean = knowledgeText.trim()
        val currentUpdated = _snapshot.value.updatedAt.toMutableMap()
        currentUpdated["knowledge"] = stamp(currentUpdated["knowledge"])
        prefs.edit {
            putString("knowledge", clean)
            putString("updated_at_map", JSONObject(currentUpdated as Map<*, *>).toString())
        }
        _snapshot.value = _snapshot.value.copy(knowledge = clean, updatedAt = currentUpdated)
    }

    @Synchronized
    fun setAiConfig(config: AiConfig) {
        if (config.baseUrl.isNotBlank()) AiClient.endpoint(config.baseUrl)
        val normalized = config.copy(baseUrl = config.baseUrl.trim(), model = config.model.trim(), apiKey = config.apiKey.trim())
        val now = System.currentTimeMillis()
        val currentUpdated = _snapshot.value.updatedAt.toMutableMap()
        currentUpdated["aiConfig"] = now
        checkedPreferenceEdit(prefs, secret.storageKeys + listOf("ai_base_url", "ai_model", "updated_at_map"), "AI settings could not be saved") {
            secret.stage(normalized.apiKey, this)
            putString("ai_base_url", normalized.baseUrl)
            putString("ai_model", normalized.model)
            putString("updated_at_map", JSONObject(currentUpdated as Map<*, *>).toString())
        }
        _snapshot.value = _snapshot.value.copy(aiConfig = normalized, updatedAt = currentUpdated)
    }

    private fun categoryPrefs(type: TransactionType) =
        if (type == TransactionType.INCOME) Triple("income_categories", "incomeCat:", "income:") else Triple("custom_categories", "customCat:", "")

    @Synchronized
    fun addCustomCategory(category: String, type: TransactionType = TransactionType.EXPENSE) {
        val trimmed = category.trim()
        require(trimmed.isNotBlank()) { "Enter a category name" }
        val current = _snapshot.value
        require(current.categoriesFor(type).none { it.equals(trimmed, ignoreCase = true) }) { "Category already exists" }
        val (prefKey, timePrefix, deletedPrefix) = categoryPrefs(type)
        val added = "$timePrefix$trimmed"
        val updated = current.updatedAt + (added to stamp(maxOf(current.updatedAt[added] ?: 0L, current.deletedCategories["$deletedPrefix$trimmed"] ?: 0L)))
        val deleted = current.deletedCategories - "$deletedPrefix$trimmed"
        val list = current.categoriesFor(type) + trimmed
        checkedPreferenceEdit(prefs, listOf(prefKey, "updated_at_map", "deleted_categories_map"), "Category could not be added") {
            putString(prefKey, JSONArray(list).toString())
            putString("updated_at_map", JSONObject(updated as Map<*, *>).toString())
            putString("deleted_categories_map", JSONObject(deleted as Map<*, *>).toString())
        }
        _snapshot.value = if (type == TransactionType.INCOME) current.copy(incomeCategories = list, updatedAt = updated, deletedCategories = deleted)
        else current.copy(customCategories = list, updatedAt = updated, deletedCategories = deleted)
    }

    @Synchronized
    fun removeCustomCategory(category: String, type: TransactionType = TransactionType.EXPENSE) {
        val current = _snapshot.value
        val (prefKey, timePrefix, deletedPrefix) = categoryPrefs(type)
        val icons = current.categoryIcons - category
        val deleted = current.deletedCategories + ("$deletedPrefix$category" to stamp(current.updatedAt["$timePrefix$category"]))
        val updated = if (category in current.categoryIcons) current.updatedAt + ("icon:$category" to stamp(current.updatedAt["icon:$category"])) else current.updatedAt
        val list = current.categoriesFor(type).filter { it != category }
        prefs.edit {
            putString("custom_category_icons", JSONObject(icons as Map<*, *>).toString())
            putString(prefKey, JSONArray(list).toString())
            putString("deleted_categories_map", JSONObject(deleted as Map<*, *>).toString())
            putString("updated_at_map", JSONObject(updated as Map<*, *>).toString())
        }
        _snapshot.value = if (type == TransactionType.INCOME) current.copy(incomeCategories = list, categoryIcons = icons, deletedCategories = deleted, updatedAt = updated)
        else current.copy(customCategories = list, categoryIcons = icons, deletedCategories = deleted, updatedAt = updated)
    }

    /** Reclassifies a payment as transfer, expense or income; null returns it to the source-derived type. */
    @Synchronized
    fun setTypeOverride(key: String, type: TransactionType?) {
        val current = _snapshot.value
        val overrides = if (type == null) current.typeOverrides - key else current.typeOverrides + (key to type.name)
        val updated = current.updatedAt + ("type:$key" to stamp(current.updatedAt["type:$key"]))
        checkedPreferenceEdit(prefs, listOf("type_overrides", "updated_at_map"), "Type could not be saved") {
            putString("type_overrides", JSONObject(overrides as Map<*, *>).toString())
            putString("updated_at_map", JSONObject(updated as Map<*, *>).toString())
        }
        _snapshot.value = current.copy(typeOverrides = overrides, updatedAt = updated)
    }

    /** Removes a payment's category and its manual flag; the tombstone lets sync propagate the removal. */
    @Synchronized
    fun clearClassification(key: String) {
        val current = _snapshot.value
        if (key !in current.categories && key !in current.manualCategories) return
        val categories = current.categories - key
        val reasons = current.reasons - key
        val manual = current.manualCategories - key
        val updated = current.updatedAt + ("cat:$key" to stamp(current.updatedAt["cat:$key"]))
        checkedPreferenceEdit(prefs, listOf("categories", "reasons", "manual_categories", "updated_at_map"), "Category could not be saved") {
            putString("categories", JSONObject(categories as Map<*, *>).toString())
            putString("reasons", JSONObject(reasons as Map<*, *>).toString())
            putString("manual_categories", JSONArray(manual.toList()).toString())
            putString("updated_at_map", JSONObject(updated as Map<*, *>).toString())
        }
        _snapshot.value = current.copy(categories = categories, reasons = reasons, manualCategories = manual, updatedAt = updated)
        runCatching { AnalysisWidgetProvider.triggerUpdate(appContext) }
    }

    @Synchronized
    fun setCategoryIcon(category: String, iconKey: String?) {
        val current = _snapshot.value.categoryIcons.toMutableMap()
        val currentUpdated = _snapshot.value.updatedAt.toMutableMap()
        if (iconKey == null || iconKey == "default") {
            current.remove(category)
        } else {
            current[category] = iconKey
        }
        currentUpdated["icon:$category"] = stamp(currentUpdated["icon:$category"])
        prefs.edit {
            putString("custom_category_icons", JSONObject(current as Map<*, *>).toString())
            putString("updated_at_map", JSONObject(currentUpdated as Map<*, *>).toString())
        }
        _snapshot.value = _snapshot.value.copy(categoryIcons = current, updatedAt = currentUpdated)
    }

    @Synchronized
    fun resetCategoriesToDefault() {
        val current = _snapshot.value
        val updated = current.updatedAt.toMutableMap()
        val deleted = mutableMapOf<String, Long>()
        // The reset is an edit like any other: dropped categories leave tombstones and restored ones get newer stamps.
        for ((type, defaults) in listOf(TransactionType.EXPENSE to INITIAL_DEFAULT_CATEGORIES, TransactionType.INCOME to INITIAL_INCOME_CATEGORIES)) {
            val (_, timePrefix, deletedPrefix) = categoryPrefs(type)
            for (name in current.categoriesFor(type) - defaults.toSet()) deleted["$deletedPrefix$name"] = stamp(updated["$timePrefix$name"])
            for (name in defaults) {
                val removedAt = current.deletedCategories["$deletedPrefix$name"]
                updated["$timePrefix$name"] = stamp(maxOf(updated["$timePrefix$name"] ?: 0L, removedAt ?: 0L))
            }
            for ((tombstone, removedAt) in current.deletedCategories) {
                val name = tombstone.removePrefix(deletedPrefix)
                if (tombstone.startsWith("income:") == (type == TransactionType.INCOME) && name !in defaults) deleted[tombstone] = removedAt
            }
        }
        for (name in current.categoryIcons.keys) updated["icon:$name"] = stamp(updated["icon:$name"])
        prefs.edit {
            putString("custom_category_icons", "{}")
            putString("deleted_categories_map", JSONObject(deleted as Map<*, *>).toString())
            putString("custom_categories", JSONArray(INITIAL_DEFAULT_CATEGORIES).toString())
            putString("income_categories", JSONArray(INITIAL_INCOME_CATEGORIES).toString())
            putString("updated_at_map", JSONObject(updated as Map<*, *>).toString())
        }
        _snapshot.value = current.copy(
            categoryIcons = emptyMap(),
            deletedCategories = deleted,
            updatedAt = updated,
            customCategories = INITIAL_DEFAULT_CATEGORIES,
            incomeCategories = INITIAL_INCOME_CATEGORIES,
        )
    }

    /** Folds another device's edits into the latest snapshot and saves every field they can touch, all or nothing. */
    @Synchronized
    fun mergeSynced(merge: (AnalysisSnapshot) -> AnalysisSnapshot) {
        val current = _snapshot.value
        val next = merge(current)
        if (next == current) return
        val keys = listOf("knowledge", "user_notes", "categories", "reasons", "manual_categories", "type_overrides",
            "custom_categories", "income_categories", "custom_category_icons", "deleted_categories_map", "updated_at_map")
        saveAiRecords(next.aiRecords, "Synced changes could not be saved", keys) {
            putString("knowledge", next.knowledge)
            putString("user_notes", JSONObject(next.userNotes as Map<*, *>).toString())
            putString("categories", JSONObject(next.categories as Map<*, *>).toString())
            putString("reasons", JSONObject(next.reasons as Map<*, *>).toString())
            putString("manual_categories", JSONArray(next.manualCategories.toList()).toString())
            putString("type_overrides", JSONObject(next.typeOverrides as Map<*, *>).toString())
            putString("custom_categories", JSONArray(next.customCategories).toString())
            putString("income_categories", JSONArray(next.incomeCategories).toString())
            putString("custom_category_icons", JSONObject(next.categoryIcons as Map<*, *>).toString())
            putString("deleted_categories_map", JSONObject(next.deletedCategories as Map<*, *>).toString())
            putString("updated_at_map", JSONObject(next.updatedAt as Map<*, *>).toString())
        }
        _snapshot.value = next
        runCatching { AnalysisWidgetProvider.triggerUpdate(appContext) }
    }

    @Synchronized
    fun mergeImportedAnalysis(meta: org.json.JSONObject?, labels: List<ImportedLabels>) {
        var next = _snapshot.value
        meta?.optJSONObject("analysis")?.let { analysis ->
            val importedNotes = jsonObjectToMap(analysis.optJSONObject("userNotes"))
            val importedCategories = jsonObjectToMap(analysis.optJSONObject("categories"))
            val importedReasons = jsonObjectToMap(analysis.optJSONObject("reasons"))
            val importedIcons = jsonObjectToMap(analysis.optJSONObject("categoryIcons"))
            val importedManual = jsonArrayToList(analysis.optJSONArray("manualCategories")).toSet()
            val importedCustom = jsonArrayToList(analysis.optJSONArray("customCategories"))
            val importedIncome = jsonArrayToList(analysis.optJSONArray("incomeCategories"))
            val importedTypes = jsonObjectToMap(analysis.optJSONObject("typeOverrides"))
            val knowledge = analysis.optString("knowledge")
            next = next.copy(
                knowledge = knowledge.ifBlank { next.knowledge },
                customCategories = (importedCustom + next.customCategories).distinctBy { it.lowercase() },
                incomeCategories = (importedIncome + next.incomeCategories).distinctBy { it.lowercase() },
                typeOverrides = next.typeOverrides + importedTypes,
                categoryIcons = next.categoryIcons + importedIcons,
                userNotes = next.userNotes + importedNotes,
                categories = next.categories + importedCategories,
                reasons = next.reasons + importedReasons,
                manualCategories = next.manualCategories + importedManual,
            )
        }
        val userNotes = next.userNotes.toMutableMap()
        val categories = next.categories.toMutableMap()
        val reasons = next.reasons.toMutableMap()
        val manual = next.manualCategories.toMutableSet()
        val updatedAt = next.updatedAt.toMutableMap()
        val now = System.currentTimeMillis()
        for (label in labels) {
            label.userNote?.let {
                userNotes[label.key] = it
                updatedAt["note:${label.key}"] = stamp(updatedAt["note:${label.key}"], now)
            }
            label.category?.let { category ->
                categories[label.key] = category
                reasons[label.key] = label.reason.orEmpty()
                updatedAt["cat:${label.key}"] = stamp(updatedAt["cat:${label.key}"], now)
                if (label.classificationIsManual) manual += label.key
            }
        }
        next = next.copy(userNotes = userNotes, categories = categories, reasons = reasons, manualCategories = manual)
        // Whatever else the file changed counts as an edit made now, so it is not undone by an older synced copy.
        val before = _snapshot.value
        fun changed(prefix: String, old: Map<String, String>, new: Map<String, String>) =
            new.keys.filter { old[it] != new[it] }.map { "$prefix$it" }
        val edited = buildSet {
            addAll(changed("note:", before.userNotes, next.userNotes))
            addAll(changed("cat:", before.categories, next.categories))
            addAll(changed("cat:", before.reasons, next.reasons))
            addAll((next.manualCategories - before.manualCategories).map { "cat:$it" })
            addAll(changed("type:", before.typeOverrides, next.typeOverrides))
            addAll(changed("icon:", before.categoryIcons, next.categoryIcons))
            if (next.knowledge != before.knowledge) add("knowledge")
            addAll((next.customCategories - before.customCategories.toSet()).map { "customCat:$it" })
            addAll((next.incomeCategories - before.incomeCategories.toSet()).map { "incomeCat:$it" })
        }
        for (key in edited) if (updatedAt[key] == before.updatedAt[key]) {
            val removedAt = when {
                key.startsWith("customCat:") -> before.deletedCategories[key.removePrefix("customCat:")]
                key.startsWith("incomeCat:") -> before.deletedCategories["income:" + key.removePrefix("incomeCat:")]
                else -> null
            }
            updatedAt[key] = stamp(maxOf(updatedAt[key] ?: 0L, removedAt ?: 0L), now)
        }
        val restored = (next.customCategories - before.customCategories.toSet()) +
            (next.incomeCategories - before.incomeCategories.toSet()).map { "income:$it" }
        next = next.copy(updatedAt = updatedAt, deletedCategories = next.deletedCategories - restored.toSet())
        prefs.edit {
            putString("knowledge", next.knowledge)
            putString("custom_categories", JSONArray(next.customCategories).toString())
            putString("income_categories", JSONArray(next.incomeCategories).toString())
            putString("type_overrides", JSONObject(next.typeOverrides as Map<*, *>).toString())
            putString("custom_category_icons", JSONObject(next.categoryIcons as Map<*, *>).toString())
            putString("user_notes", JSONObject(next.userNotes as Map<*, *>).toString())
            putString("categories", JSONObject(next.categories as Map<*, *>).toString())
            putString("reasons", JSONObject(next.reasons as Map<*, *>).toString())
            putString("manual_categories", JSONArray(next.manualCategories.toList()).toString())
            putString("updated_at_map", JSONObject(next.updatedAt.mapValues { it.value.toString() } as Map<*, *>).toString())
            putString("deleted_categories_map", JSONObject(next.deletedCategories as Map<*, *>).toString())
        }
        _snapshot.value = next
        runCatching { AnalysisWidgetProvider.triggerUpdate(appContext) }
    }

    private fun jsonObjectToMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val map = mutableMapOf<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            map[key] = obj.optString(key)
        }
        return map
    }

    private fun jsonArrayToList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return List(array.length()) { index -> array.optString(index) }.filter { it.isNotBlank() }
    }

    private fun parseMap(json: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return emptyMap()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            map[k] = obj.optString(k)
        }
        return map
    }

    private fun parseLongMap(json: String): Map<String, Long> {
        val map = mutableMapOf<String, Long>()
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return emptyMap()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optLong(k, 0L)
            if (v > 0L) map[k] = v
        }
        return map
    }

    private fun parseList(json: String): List<String> {
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
    }
}
