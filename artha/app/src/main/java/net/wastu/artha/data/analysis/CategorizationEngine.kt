package net.wastu.artha.data.analysis

import java.time.Clock
import java.time.Instant
import java.time.YearMonth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.wastu.artha.core.log.ArthaLog
import net.wastu.artha.core.model.AccountingTime
import net.wastu.artha.core.model.UnifiedTransaction

private const val MAX_LANES = 4
private const val TAG = "Categorize"

/** The same snapshot as if the user had not picked a category for [key]: the evidence a replacement is judged on. */
private fun AnalysisSnapshot.unpicked(key: String) = copy(manualCategories = manualCategories - key)

/**
 * The AI categorization queue. New payments this month go automatically; everything else runs when
 * the user asks ([recategorize]). Up to four batches run at once, manual work first, with back-off on
 * transient errors and rate limits and a hard stop on bad credentials. Within a run each merchant is
 * asked once: its other payments wait for that answer and copy it when the merchant always means one
 * category. All state lives on [scope]'s (main) thread.
 */
class CategorizationEngine(
    private val scope: CoroutineScope,
    private val store: AnalysisStore?,
    private val rows: StateFlow<List<UnifiedTransaction>>,
    private val snapshot: StateFlow<AnalysisSnapshot>,
    private val clock: Clock,
    private val computationDispatcher: CoroutineDispatcher,
    private val ioDispatcher: CoroutineDispatcher,
    /** Test seam; null sends batches to the configured model with the saved rows as userExamples. */
    private val categorize: (suspend (AiConfig, AnalysisSnapshot, List<CategoryCandidate>) -> Map<String, CategorySuggestion>)? = null,
    private val fromMemory: (List<UnifiedTransaction>, AnalysisSnapshot) -> Map<String, CategorySuggestion> = AiCategorization::fromMemory,
    private val scopeKeys: (RecategorizeScope, List<UnifiedTransaction>, AnalysisSnapshot) -> Set<String> = AiCategorization::scopeKeys,
) {
    private val _progress = MutableStateFlow(CategoryProgress())
    val progress: StateFlow<CategoryProgress> = _progress.asStateFlow()
    private val _runResults = MutableSharedFlow<CategoryRunResult>(extraBufferCapacity = 1)
    val runResults: SharedFlow<CategoryRunResult> = _runResults.asSharedFlow()

    private data class ManualEntry(val key: String, val replaceManual: Boolean)

    private val pump = MutableStateFlow(0L)
    private var job: Job? = null
    private val batches = mutableMapOf<Job, Set<String>>()
    private val inFlight = mutableSetOf<String>()
    private val manualQueue = mutableListOf<ManualEntry>()
    /** New current-month payments waiting for the automatic queue. */
    private val automatic = mutableSetOf<String>()
    /** Manual-run keys that may take a merchant-memory label instead of a request. */
    private val memoryAllowed = mutableSetOf<String>()
    private val replaceManual = mutableSetOf<String>()
    private val attempts = mutableMapOf<String, Int>()
    private val sendAlone = mutableSetOf<String>()
    private val requeuedForInputChange = mutableSetOf<String>()
    private val backedOff = mutableSetOf<String>()
    /** Retry timer per backed-off payment; payments that failed together share one. */
    private val backoffJobs = mutableMapOf<String, Job>()
    private var stopped = false
    private var fatalError: String? = null
    private val backoff = listOf(30_000L, 120_000L, 600_000L)
    /** Batches allowed in flight; halved on HTTP 429 and restored when the queue drains. */
    private var lanes = MAX_LANES
    /** The reason payments are backed off right now, for the analysis page. */
    private var lastIssue: String? = null

    /** Counts and provider reasons only: the log file is plain text, so never payments, merchants or keys. */
    private fun logFields(fields: Array<out Pair<String, Any?>>) =
        fields.mapNotNull { (name, value) -> value?.let { name to it.toString() } }.toMap()

    private fun note(message: String, vararg fields: Pair<String, Any?>) = ArthaLog.i(TAG, message, logFields(fields))
    private fun warn(message: String, vararg fields: Pair<String, Any?>) = ArthaLog.w(TAG, message, null, logFields(fields))

    /** Merchant key to the payment asked on its behalf; same-merchant payments wait for its answer. */
    private val probing = mutableMapOf<String, String>()
    /** This run's confident answers for merchants that always mean one category. */
    private val merchantAnswers = mutableMapOf<String, CategorySuggestion>()
    /** Merchants whose answer cannot be copied (marketplaces, wallets, unsure); their payments go one by one. */
    private val perPayment = mutableSetOf<String>()

    /** The current manual run, so in-flight automatic work is not counted as part of it. */
    private val run = mutableSetOf<String>()
    private var runTotal = 0
    private val runCommitted = mutableSetOf<String>()
    private val runReview = mutableSetOf<String>()
    private val runFailed = mutableSetOf<String>()

    private fun configured(s: AnalysisSnapshot) =
        s.aiConfig.baseUrl.isNotBlank() && s.aiConfig.apiKey.isNotBlank() && s.aiConfig.model.isNotBlank()

    private fun currentMonth(): YearMonth = YearMonth.from(clock.instant().atZone(AccountingTime.zone))
    private fun monthOf(tx: UnifiedTransaction): YearMonth = YearMonth.from(tx.occurredAt.atZone(AccountingTime.zone))
    private fun triggerPump() = pump.update { it + 1L }
    private val automaticOn get() = snapshot.value.autoCategorize && !stopped && fatalError == null

    fun start() {
        if (store == null || job?.isActive == true) return
        job = scope.launch {
            var previousConfig: AiConfig? = null
            var previousRows: List<Pair<String, Instant>>? = null
            combine(rows, snapshot, pump) { r, s, _ -> r to s }.collect { (rows, snapshot) ->
                val config = snapshot.aiConfig
                if (config != previousConfig) {
                    note("AI settings changed, queue reset")
                    cancelBatches()
                    clearBackoff()
                    attempts.clear(); sendAlone.clear(); fatalError = null; lanes = MAX_LANES
                    clearMerchants()
                    previousConfig = config
                }
                val signature = rows.map { it.key to it.occurredAt }
                if (signature != previousRows) {
                    noteRowsChanged(rows, snapshot)
                    previousRows = signature
                }
                if (!configured(snapshot)) {
                    publishNotConfigured()
                    return@collect
                }
                if (fatalError != null && manualQueue.isEmpty() && batches.isEmpty()) {
                    publish(snapshot)
                    return@collect
                }
                // Keys that stopped being new (labeled elsewhere, failed, gone) would otherwise stay "queued" forever.
                val byKey = rows.associateBy { it.key }
                automatic.retainAll { key -> byKey[key]?.let { AiCategorization.isNew(it, snapshot) } == true }
                if (commitMemory(rows, snapshot)) return@collect
                if (commitMerchantAnswers(rows, snapshot)) return@collect
                if (batches.isEmpty() && manualQueue.isEmpty() && automatic.isEmpty()) {
                    clearMerchants(); lanes = MAX_LANES
                }
                while (batches.size < lanes) {
                    val batch = nextBatch(rows, snapshot)
                    if (batch.isEmpty()) break
                    launchBatch(batch, config, snapshot)
                }
                publish(snapshot)
            }
        }
    }

    private fun noteRowsChanged(rows: List<UnifiedTransaction>, snapshot: AnalysisSnapshot) {
        val month = currentMonth()
        val fresh = rows.filter { monthOf(it) == month && AiCategorization.isNew(it, snapshot) }
        if (fresh.isNotEmpty()) {
            stopped = false
            val added = fresh.count { automatic.add(it.key) }
            if (added > 0) note("Queued new payments", "payments" to added, "autoOn" to snapshot.autoCategorize)
        }
        if (rows.isEmpty()) return
        val present = rows.mapTo(mutableSetOf()) { it.key }
        automatic.retainAll(present)
        memoryAllowed.retainAll(present)
        manualQueue.removeAll { it.key !in present }
        run.retainAll(present); runCommitted.retainAll(present); runReview.retainAll(present); runFailed.retainAll(present)
        sendAlone.retainAll(present); requeuedForInputChange.retainAll(present)
        attempts.keys.retainAll(present)
    }

    /** Labels new and pending payments from merchant memory without a request; true when something was saved. */
    private suspend fun commitMemory(rows: List<UnifiedTransaction>, snapshot: AnalysisSnapshot): Boolean {
        val store = store ?: return false
        val wanted = (if (automaticOn) automatic else emptySet()) + memoryAllowed.filter { key -> manualQueue.any { it.key == key } }
        if (wanted.isEmpty()) return false
        val memory = withContext(computationDispatcher) { fromMemory(rows, snapshot) }.filter { (key, suggestion) ->
            // Only answers that change something; rewriting identical labels would re-emit forever.
            key in wanted && key !in inFlight &&
                (snapshot.categories[key] != suggestion.category || snapshot.reasons[key] != suggestion.reason)
        }
        if (memory.isEmpty()) return false
        val saved = withContext(ioDispatcher) { store.commitMerchantSuggestions(memory, snapshot, rows) }
        manualQueue.removeAll { it.key in saved }
        for (key in saved) {
            if (key in run) runCommitted.add(key)
            settle(key)
        }
        return saved.isNotEmpty()
    }

    private fun nextBatch(rows: List<UnifiedTransaction>, snapshot: AnalysisSnapshot): List<CategoryCandidate> {
        val candidates = mutableListOf<CategoryCandidate>()
        val byKey = rows.associateBy { it.key }
        val asking = mutableSetOf<String>()
        /** Another payment of this merchant is being asked, or its answer is about to be copied. */
        fun waitsForMerchant(tx: UnifiedTransaction, replace: Boolean): Boolean {
            if (replace) return false
            val merchant = MerchantMemory.merchantKey(tx) ?: return false
            if (merchant in perPayment) return false
            if (merchant in merchantAnswers) return true
            if (probing[merchant].let { it != null && it != tx.key }) return true
            return !asking.add(merchant)
        }
        fun add(tx: UnifiedTransaction, evidence: AnalysisSnapshot = snapshot): Boolean {
            // A payment that broke a batch with a 400 is retried on its own.
            if (tx.key in sendAlone) {
                if (candidates.isEmpty()) candidates += CategoryCandidate(tx, AiCategorization.fingerprint(tx, evidence))
                return false
            }
            candidates += CategoryCandidate(tx, AiCategorization.fingerprint(tx, evidence))
            return candidates.size < AiCategorization.MAX_BATCH
        }
        for (entry in manualQueue) {
            if (entry.key in inFlight || entry.key in backedOff) continue
            val tx = byKey[entry.key] ?: continue
            if (waitsForMerchant(tx, entry.replaceManual)) continue
            val room = if (entry.replaceManual) add(tx.copy(classificationIsManual = false), snapshot.unpicked(entry.key)) else add(tx)
            if (!room) break
        }
        if (automaticOn && candidates.size < AiCategorization.MAX_BATCH && candidates.none { it.transaction.key in sendAlone }) {
            val fresh = this.snapshot.value
            val waiting = automatic.mapNotNull { byKey[it] }.filter { tx ->
                tx.key !in inFlight && tx.key !in backedOff && candidates.none { it.transaction.key == tx.key } &&
                    fresh.updatedAt["cat:${tx.key}"] == snapshot.updatedAt["cat:${tx.key}"] &&
                    AiCategorization.isNew(tx, fresh)
            }.sortedByDescending { it.occurredAt }
            for (tx in waiting) {
                if (waitsForMerchant(tx, replace = false)) continue
                if (!add(tx)) break
            }
        }
        return if (candidates.isEmpty()) emptyList() else AiCategorization.batchOf(candidates, snapshot)
    }

    private fun launchBatch(batch: List<CategoryCandidate>, config: AiConfig, input: AnalysisSnapshot) {
        val keys = batch.mapTo(mutableSetOf()) { it.transaction.key }
        val manualInBatch = manualQueue.filter { it.key in keys }
        inFlight.addAll(keys)
        manualQueue.removeAll { it.key in keys }
        val probes = batch.filter { candidate -> manualInBatch.none { it.key == candidate.transaction.key && it.replaceManual } }
            .mapNotNull { candidate -> MerchantMemory.merchantKey(candidate.transaction)?.let { it to candidate.transaction.key } }
            .filter { (merchant, _) -> merchant !in perPayment && merchant !in probing }
        probing.putAll(probes)
        val batchJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                note("Batch sent", "payments" to batch.size, "lanes" to lanes, "running" to batches.size)
                publish(snapshot.value)
                val suggestions = withContext(computationDispatcher) {
                    categorize?.invoke(config, input, batch) ?: AiCategorization.classify(config, input, batch, rows.value)
                }
                ensureActive()
                commitAnswers(batch, suggestions, input)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                handleBatchFailure(e, keys, manualInBatch, batch.size, coroutineContext[Job])
            } finally {
                // A batch dropped by a queue reset leaves its keys alone: a newer batch may hold them now.
                if (batches.remove(coroutineContext[Job]) != null) {
                    inFlight.removeAll(keys)
                    // An unanswered probe hands its merchant to the next waiting payment.
                    for ((merchant, key) in probes) if (probing[merchant] == key) probing.remove(merchant)
                }
                if (job?.isActive == true) triggerPump()
            }
        }
        // Registered before it starts, so a batch that finishes at once still finds itself.
        batches[batchJob] = keys
        batchJob.start()
    }

    /** Stores what the model answered: replacements of the user's picks first, then the rest of the batch. */
    private suspend fun commitAnswers(
        batch: List<CategoryCandidate>,
        suggestions: Map<String, CategorySuggestion>,
        input: AnalysisSnapshot,
    ) {
        val latest = snapshot.value
        val byKey = batch.associate { it.transaction.key to it.transaction }
        val answered = { key: String -> byKey[key]?.let { AiCategorization.isValidFor(latest, it, suggestions[key]?.category) } == true }

        val (replacements, others) = batch.partition { it.transaction.key in replaceManual }
        commitReplacements(replacements, suggestions, answered, input)

        // Payments the user picked while the model was thinking are already decided.
        val (good, missing) = others.filter { it.transaction.key !in snapshot.value.manualCategories }
            .partition { answered(it.transaction.key) }
        note("Batch answered", "usable" to good.size, "missing" to missing.size)
        if (missing.isNotEmpty()) {
            markFailed(missing.mapTo(mutableSetOf()) { it.transaction.key }, "AI did not return a valid category")
        }
        if (good.isNotEmpty()) commitGood(good, suggestions, input)
    }

    /** Payments the user asked to re-categorize over their own pick: a valid answer replaces it, otherwise the pick stays. */
    private suspend fun commitReplacements(
        replacements: List<CategoryCandidate>,
        suggestions: Map<String, CategorySuggestion>,
        answered: (String) -> Boolean,
        input: AnalysisSnapshot,
    ) {
        val retry = mutableListOf<ManualEntry>()
        for (candidate in replacements) {
            val key = candidate.transaction.key
            val row = rows.value.firstOrNull { it.key == key }
            val sameEvidence = row != null && row.type == candidate.transaction.type &&
                AiCategorization.fingerprint(row.copy(classificationIsManual = false), snapshot.value.unpicked(key)) == candidate.fingerprint
            if (!sameEvidence && key in run && requeuedForInputChange.add(key)) {
                retry += ManualEntry(key, replaceManual = true)
                continue
            }
            val replacement = suggestions[key]?.takeIf { sameEvidence && answered(key) }?.takeIf { answer ->
                withContext(ioDispatcher) { store?.replaceManualCategory(key, candidate.fingerprint, answer, input) == true }
            }
            if (replacement != null) noteCommitted(key, replacement) else if (key in run) runFailed.add(key)
            settle(key)
        }
        requeueManual(retry)
    }

    private suspend fun commitGood(good: List<CategoryCandidate>, suggestions: Map<String, CategorySuggestion>, input: AnalysisSnapshot) {
        val current = rows.value.associateBy { it.key }
        val now = snapshot.value
        val unchanged = good.filter { candidate ->
            current[candidate.transaction.key]?.let {
                it.type == candidate.transaction.type && AiCategorization.fingerprint(it, now) == candidate.fingerprint
            } == true
        }
        val committed = withContext(ioDispatcher) { store?.commitCategorySuggestionKeys(unchanged, suggestions, input).orEmpty() }
        val retry = mutableListOf<ManualEntry>()
        for (candidate in good) {
            val key = candidate.transaction.key
            if (key in committed) {
                noteCommitted(key, suggestions.getValue(key))
                noteMerchantAnswer(candidate.transaction, suggestions.getValue(key))
                settle(key)
            } else if (key in run && key !in snapshot.value.manualCategories) {
                // The payment changed while the model was thinking: ask once more with the new evidence.
                if (requeuedForInputChange.add(key)) retry += ManualEntry(key, key in replaceManual)
                else requeuedForInputChange.remove(key)
            }
        }
        requeueManual(retry)
    }

    /**
     * Bad credentials stop the whole run. A rejected multi-payment request is split into single ones, a rate
     * limit halves the parallel lanes, and everything else backs off and tries again later.
     */
    private suspend fun handleBatchFailure(e: Exception, keys: Set<String>, manualInBatch: List<ManualEntry>, batchSize: Int, self: Job?) {
        val http = (e as? AiHttpException) ?: (e.cause as? AiHttpException)
        val why = arrayOf("payments" to batchSize, "status" to http?.status, "reason" to http?.detail, "error" to e::class.simpleName.takeIf { http == null })
        when {
            http != null && http.status in setOf(401, 403, 404) -> {
                fatalError = aiConnectionFailure(e)
                ArthaLog.e(TAG, "Stopped: $fatalError", null, logFields(why))
                // Every request would fail the same way, so drop what is running and what is still waiting.
                for (other in batches.keys.toList()) if (other !== self) {
                    inFlight.removeAll(batches.remove(other).orEmpty())
                    other.cancel()
                }
                manualQueue.clear(); replaceManual.clear(); memoryAllowed.clear()
                clearBackoff()
                clearMerchants()
            }
            http != null && http.status == 400 && batchSize > 1 -> {
                warn("Batch rejected, sending payments one by one", *why)
                sendAlone.addAll(keys)
                requeueManual(manualInBatch)
            }
            http != null && http.status == 400 -> {
                warn("A payment was rejected by the model", *why)
                markFailed(keys, aiConnectionFailure(e))
            }
            http != null && http.status == 429 -> {
                lanes = (lanes / 2).coerceAtLeast(1)
                warn("Rate limited", "lanes" to lanes, *why)
                scheduleRetry(keys, manualInBatch, aiConnectionFailure(e))
            }
            else -> {
                warn("Request failed", *why)
                scheduleRetry(keys, manualInBatch, aiConnectionFailure(e))
            }
        }
    }

    /** Puts [entries] back at the front of the manual queue, replacing any copies already there. */
    private fun requeueManual(entries: List<ManualEntry>) {
        if (entries.isEmpty()) return
        val requeued = entries.mapTo(mutableSetOf()) { it.key }
        manualQueue.removeAll { it.key in requeued }
        manualQueue.addAll(0, entries)
    }

    private fun noteCommitted(key: String, suggestion: CategorySuggestion) {
        if (key !in run) return
        runCommitted.add(key)
        if (suggestion.percent <= TRUSTED_ABOVE_PERCENT) runReview.add(key)
    }

    private fun noteMerchantAnswer(tx: UnifiedTransaction, suggestion: CategorySuggestion) {
        val merchant = MerchantMemory.merchantKey(tx) ?: return
        if (probing[merchant] != tx.key) return
        probing.remove(merchant)
        val copyable = suggestion.merchantConsistent && suggestion.percent > TRUSTED_ABOVE_PERCENT
        if (copyable) merchantAnswers[merchant] = suggestion else perPayment.add(merchant)
    }

    /** Gives queued payments of a merchant answered this run that merchant's category; true when something was saved. */
    private suspend fun commitMerchantAnswers(rows: List<UnifiedTransaction>, snapshot: AnalysisSnapshot): Boolean {
        val store = store ?: return false
        if (merchantAnswers.isEmpty()) return false
        val replacing = manualQueue.filter { it.replaceManual }.mapTo(mutableSetOf()) { it.key }
        val wanted = (manualQueue.map { it.key } + (if (automaticOn) automatic else emptySet())).toSet() - replacing - inFlight
        if (wanted.isEmpty()) return false
        val byKey = rows.associateBy { it.key }
        val copies = withContext(computationDispatcher) {
            wanted.mapNotNull { key ->
                val tx = byKey[key]?.takeIf { AiCategorization.isEligible(it, snapshot) } ?: return@mapNotNull null
                val merchant = MerchantMemory.merchantKey(tx)?.takeIf { it !in perPayment } ?: return@mapNotNull null
                val answer = merchantAnswers[merchant] ?: return@mapNotNull null
                val display = MerchantMemory.displayMerchant(tx) ?: return@mapNotNull null
                key to answer.copy(reason = MERCHANT_REASON_PREFIX + "Same as other $display payments")
            }.toMap()
        }
        if (copies.isEmpty()) return false
        val saved = withContext(ioDispatcher) { store.commitMerchantSuggestions(copies, snapshot, rows) }
        // Payments the store refused (picked or edited meanwhile) are asked on their own.
        for (key in copies.keys) {
            if (key in saved) {
                manualQueue.removeAll { it.key == key }
                if (key in run) runCommitted.add(key)
                settle(key)
            } else {
                MerchantMemory.merchantKey(byKey.getValue(key))?.let(perPayment::add)
            }
        }
        return saved.isNotEmpty()
    }

    private fun clearMerchants() {
        probing.clear(); merchantAnswers.clear(); perPayment.clear()
    }

    private suspend fun markFailed(keys: Set<String>, message: String) {
        warn("Marked payments as failed", "payments" to keys.size, "reason" to message)
        withContext(ioDispatcher) { store?.recordCategoryFailures(keys, message) }
        for (key in keys) {
            if (key in run) runFailed.add(key)
            settle(key)
        }
    }

    private suspend fun scheduleRetry(keys: Set<String>, manualInBatch: List<ManualEntry>, message: String) {
        val byDelay = mutableMapOf<Long, MutableSet<String>>()
        val exhausted = mutableSetOf<String>()
        for (key in keys) {
            val attempt = (attempts[key] ?: 0) + 1
            attempts[key] = attempt
            backoff.getOrNull(attempt - 1)?.let { byDelay.getOrPut(it) { mutableSetOf() }.add(key) } ?: exhausted.add(key)
        }
        for ((wait, waiting) in byDelay) {
            note("Retry scheduled", "payments" to waiting.size, "inSeconds" to wait / 1000, "reason" to message)
            lastIssue = message
            backedOff.addAll(waiting)
            requeueManual(manualInBatch.filter { it.key in waiting })
            val timer = scope.launch {
                delay(wait)
                // Only the payments this timer still holds; one settled or backed off again since has moved on.
                val self = coroutineContext[Job]
                for (key in waiting) if (backoffJobs[key] === self) {
                    backoffJobs.remove(key)
                    backedOff.remove(key)
                }
                if (job?.isActive == true) triggerPump()
            }
            for (key in waiting) { dropTimer(key); backoffJobs[key] = timer }
        }
        if (exhausted.isNotEmpty()) markFailed(exhausted, message)
    }

    /** Forgets [key]'s retry timer, cancelling it only once no other payment waits on it. */
    private fun dropTimer(key: String) {
        val timer = backoffJobs.remove(key) ?: return
        if (timer !in backoffJobs.values) timer.cancel()
    }

    /** Drops all retry bookkeeping for [key]: it is labeled, failed for good, or the user decided. */
    private fun settle(key: String) {
        attempts.remove(key); sendAlone.remove(key); backedOff.remove(key); dropTimer(key)
        automatic.remove(key); memoryAllowed.remove(key); requeuedForInputChange.remove(key); replaceManual.remove(key)
    }

    private fun publishNotConfigured() {
        _progress.value = CategoryProgress(state = CategoryAutomationState.NOT_CONFIGURED)
    }

    private fun publish(snapshot: AnalysisSnapshot) {
        if (!configured(snapshot)) return publishNotConfigured()
        val month = currentMonth()
        val thisMonth = rows.value.filter { AiCategorization.isEligible(it, snapshot) && monthOf(it) == month }.distinctBy { it.key }
        // Count what the user sees: grouped rows resolve their category from member records, not their own key.
        val labeled = thisMonth.count { tx ->
            (snapshot.categories[tx.key] ?: tx.category).let { !it.isNullOrBlank() }
        }

        val active = inFlight.toSet()
        val manual = manualQueue.mapTo(mutableSetOf()) { it.key }
        val queued = (manual + (if (automaticOn) automatic else emptySet())) - active

        val remaining = (manual + active).count { it in run }
        val finished = runTotal > 0 && remaining == 0
        val runDone = (runTotal - remaining).coerceAtLeast(0)
        if (finished) {
            val result = CategoryRunResult(runCommitted.size, runReview.size, runFailed.size)
            note("Run finished", "labeled" to result.total, "review" to result.review, "failed" to result.failed, "stopped" to stopped)
            clearRun()
            if (!stopped && fatalError == null) _runResults.tryEmit(result)
        }
        val state = when {
            fatalError != null && active.isEmpty() && manual.isEmpty() -> CategoryAutomationState.ERROR
            stopped -> CategoryAutomationState.READY
            active.isNotEmpty() || queued.isNotEmpty() -> CategoryAutomationState.WORKING
            else -> CategoryAutomationState.READY
        }
        _progress.value = CategoryProgress(
            state = state,
            labeled = labeled,
            total = thisMonth.size,
            error = if (state == CategoryAutomationState.ERROR || !stopped) fatalError else null,
            activeKeys = active,
            queuedKeys = queued,
            runDone = if (finished) 0 else runDone,
            runTotal = if (finished) 0 else runTotal,
            issue = if (backedOff.isNotEmpty() && fatalError == null) lastIssue?.let { "$it. Trying again soon" } else null,
        )
    }

    private fun clearRun() {
        run.clear(); runTotal = 0
        runCommitted.clear(); runReview.clear(); runFailed.clear()
        requeuedForInputChange.clear()
    }

    private fun cancelBatches() {
        for (batch in batches.keys.toList()) batch.cancel()
        batches.clear()
        inFlight.clear()
    }

    private fun clearBackoff() {
        for (timer in backoffJobs.values) timer.cancel()
        backoffJobs.clear()
        backedOff.clear()
    }

    /** Drops everything queued, running or waiting to retry. */
    private fun resetQueue() {
        cancelBatches()
        clearBackoff()
        manualQueue.clear(); replaceManual.clear(); automatic.clear(); memoryAllowed.clear()
        sendAlone.clear(); attempts.clear()
        clearRun()
        clearMerchants()
    }

    /** Counts [keys] toward the current run's progress; keys already counted are not added twice. */
    private fun queue(keys: Collection<String>, replace: Boolean = false, memory: Boolean = false) {
        val entries = keys.filter { it !in inFlight }.map { ManualEntry(it, replace) }
        val entryKeys = entries.mapTo(mutableSetOf()) { it.key }
        manualQueue.removeAll { it.key in entryKeys }
        manualQueue.addAll(0, entries)
        if (memory) memoryAllowed.addAll(entryKeys)
        runTotal += keys.count { run.add(it) }
    }

    /** Runs AI categorization for [scope] now, ahead of the automatic queue and regardless of failure back-off. */
    fun recategorize(scope: RecategorizeScope) {
        val keys = scopeKeys(scope, rows.value, snapshot.value)
        if (keys.isEmpty()) return
        stopped = false
        this.scope.launch(ioDispatcher) { store?.clearCategoryFailures(keys) }
        for (key in keys) settle(key)
        runCommitted.removeAll(keys); runReview.removeAll(keys); runFailed.removeAll(keys)
        val replace = (scope as? RecategorizeScope.Payment)?.replaceManual == true
        if (replace) replaceManual.addAll(keys)
        // "Categorize" fills gaps and may copy a merchant's earlier label; "Re-categorize" always asks the model.
        queue(keys, replace, memory = scope is RecategorizeScope.MonthPending)
        start()
        triggerPump()
    }

    /** Payments a [recategorize] run for [scope] would touch, for confirmation dialogs. */
    fun count(scope: RecategorizeScope): Int = scopeKeys(scope, rows.value, snapshot.value).size

    /** Cancels in-flight and queued categorization; those payments return to their previous state. */
    fun stop() {
        note("Stopped by the user", "running" to batches.size, "queued" to manualQueue.size)
        resetQueue()
        stopped = true
        publish(snapshot.value)
    }

    /** The user decided these payments themselves; forget queued work and pending retries for them. */
    fun userDecided(keys: Collection<String>) {
        val decided = keys.toSet()
        manualQueue.removeAll { it.key in decided }
        for (key in decided) settle(key)
        triggerPump()
    }

    /** Stops everything when the app locks; [start] resumes. */
    fun shutdown() {
        job?.cancel()
        resetQueue()
        stopped = false
    }
}
