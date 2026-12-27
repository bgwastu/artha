package net.wastu.artha.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import java.time.LocalDate
import net.wastu.artha.core.model.AccountingTime
import net.wastu.artha.core.model.Provider
import net.wastu.artha.core.model.UnifiedTransaction
import net.wastu.artha.data.analysis.CategoryProgress
import net.wastu.artha.ui.ArthaViewModel
import net.wastu.artha.ui.LedgerState
import net.wastu.artha.ui.components.collectOrDefault

@Composable
fun LedgerScreen(
    state: LedgerState,
    enabledProviders: Set<Provider> = Provider.entries.toSet(),
    onTransaction: (UnifiedTransaction) -> Unit,
    onRetry: () -> Unit,
    syncing: Boolean = false,
    showFilter: Boolean = false,
    onDismissFilter: () -> Unit = {},
    viewModel: ArthaViewModel? = null,
    filters: TransactionFilters = TransactionFilters(),
    onFiltersChanged: (TransactionFilters) -> Unit = {},
) {
    val dateRange by viewModel?.dateRangeFilter.collectOrDefault(null)
    val category by viewModel?.categoryFilter.collectOrDefault(null)
    val categoryProgress by viewModel?.categoryProgress.collectOrDefault(CategoryProgress())
    val typeFilter by viewModel?.typeFilter.collectOrDefault(null)
    // Category drill-down is all-source confirmed spending; prior browsing choices stay intact for Back.
    val effectiveFilters = if (category == null) filters else TransactionFilters()
    val shownType = typeFilter.takeIf { category == null }
    val visibleProviders = Provider.entries.filter { it in enabledProviders }
    LaunchedEffect(enabledProviders, filters.provider) {
        if (filters.provider != null && filters.provider !in enabledProviders) onFiltersChanged(filters.copy(provider = null))
    }
    fun clearAll() {
        onFiltersChanged(TransactionFilters())
        viewModel?.setTypeFilter(null)
        viewModel?.clearDateRangeFilter()
        viewModel?.clearCategoryFilter()
    }
    val today = LocalDate.now(AccountingTime.clock)
    val active = listOfNotNull(category?.let { ActiveTransactionFilter(it) { viewModel?.clearCategoryFilter() } }) +
        filterChips(effectiveFilters, dateRange, today, onFiltersChanged) { viewModel?.clearDateRangeFilter() }
    val loaded = remember(state) { (state as? LedgerState.Ready)?.transactions.orEmpty() }
    val shown = remember(loaded, effectiveFilters, shownType) {
        loaded.filter { effectiveFilters.matches(it) && (shownType == null || it.type == shownType) }
    }
    val periodSummary = if (active.isNotEmpty()) {
        remember(shown, dateRange, today, category, active.map { it.label }) {
            periodSummary(shown, dateRange, today, category ?: active.joinToString(", ") { it.label })
        }
    } else null

    when (state) {
        LedgerState.Loading -> LedgerFeedback(loading = true)
        LedgerState.Failed -> LedgerFeedback(title = "Couldn't load transactions", onRetry = onRetry)
        is LedgerState.Ready -> Column {
            if (category == null && viewModel != null) TypeChips(typeFilter, viewModel::setTypeFilter)
            val filtering = active.isNotEmpty() || shownType != null
            TransactionList(
                transactions = shown,
                onTransaction = onTransaction, resetKey = listOf(effectiveFilters, dateRange, category, shownType),
                activeFilters = active, onClearFilters = ::clearAll, clearable = filtering,
                emptyTitle = if (filtering) "No matching transactions" else "No saved payments",
                isPopulating = syncing && loaded.isEmpty() && !filtering,
                categoryProgress = categoryProgress,
                periodSummary = periodSummary,
                onFilterDates = viewModel?.let { vm -> { start, end -> vm.setDateRangeFilter(start, end) } },
                activeRange = dateRange,
            )
        }
    }
    if (showFilter) {
        val saved by viewModel?.allTransactions.collectOrDefault(loaded)
        TransactionFilterSheet(
            transactions = saved,
            filters = effectiveFilters, range = dateRange, category = category,
            providers = visibleProviders,
            onDismiss = onDismissFilter,
            onApply = { updated, dates, clearCategory ->
                if (category == null || clearCategory) onFiltersChanged(updated)
                if (clearCategory) viewModel?.clearCategoryFilter()
                if (dates == null) viewModel?.clearDateRangeFilter() else viewModel?.setDateRangeFilter(dates.first, dates.second)
                onDismissFilter()
            },
            viewModel = viewModel,
        )
    }
}
