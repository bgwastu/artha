package net.wastu.artha.data.analysis

/** Saved spending payments the AI has labeled, out of those it is allowed to label (manual picks excluded). */
data class CategoryProgress(
    val state: CategoryAutomationState = CategoryAutomationState.NOT_CONFIGURED,
    val labeled: Int = 0,
    val total: Int = 0,
    val error: String? = null,
    /** Payment keys in a request right now, for per-payment spinners. */
    val activeKeys: Set<String> = emptySet(),
    /** Payment keys waiting their turn in a run. */
    val queuedKeys: Set<String> = emptySet(),
    /** Payments finished and queued in the current manual run; both 0 when no run is active. */
    val runDone: Int = 0,
    val runTotal: Int = 0,
    /** Why payments are waiting to be retried (rate limit, outage); null when nothing is waiting. */
    val issue: String? = null,
)

/** Emitted once when a manual run drains its queue without being stopped. */
data class CategoryRunResult(val total: Int, val review: Int, val failed: Int)

fun categoryRunMessage(result: CategoryRunResult): String = buildList {
    add("${result.total} categorized")
    if (result.review > 0) add("${result.review} to review")
    if (result.failed > 0) add("${result.failed} failed")
}.joinToString(", ")

/** Per-payment lock while AI categorization owns it: editing that payment is disabled. */
enum class PaymentCategoryState { IDLE, QUEUED, CATEGORIZING }

fun paymentCategoryState(key: String, progress: CategoryProgress): PaymentCategoryState = when (key) {
    in progress.activeKeys -> PaymentCategoryState.CATEGORIZING
    in progress.queuedKeys -> PaymentCategoryState.QUEUED
    else -> PaymentCategoryState.IDLE
}

fun paymentCategoryStateLabel(state: PaymentCategoryState): String? = when (state) {
    PaymentCategoryState.IDLE -> null
    PaymentCategoryState.QUEUED -> "Queued"
    PaymentCategoryState.CATEGORIZING -> "Categorizing"
}

/** Where a payment's category came from, for the transaction detail. */
enum class CategorySource { MANUAL, AI, MERCHANT, REVIEW, FAILED, PENDING, NONE }

/** The running-queue line on the analysis page. */
fun categoryProgressLabel(progress: CategoryProgress): String =
    if (progress.runTotal > 0) "Categorizing ${progress.runDone} of ${progress.runTotal}"
    else "Categorizing ${progress.labeled} of ${progress.total}"
