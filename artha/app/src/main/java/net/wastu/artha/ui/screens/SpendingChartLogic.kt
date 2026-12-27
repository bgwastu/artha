package net.wastu.artha.ui.screens

import net.wastu.artha.data.analysis.MonthSpendingAnalysis
import net.wastu.artha.data.analysis.label

/** Month spending aggregated for the chart screen, testable independently of drawing. */
object SpendingChartLogic {
    data class Slice(
        val name: String,
        val amountMinor: Long,
        val percent: Int,
        val isOther: Boolean = false,
        val categories: Set<String> = setOf(name),
    )

    /** Top categories by spend, with remaining categories merged into "Others". */
    fun categorySlices(analysis: MonthSpendingAnalysis): List<Slice> {
        val sorted = analysis.categories.filter { it.amountMinor > 0 }.sortedByDescending { it.amountMinor }
        val named = sorted.take(7).map { Slice(it.label, it.amountMinor, percent = 0) }
        val rest = sorted.drop(7)
        val others = if (rest.isEmpty()) null else Slice(
            "Others", rest.sumOf { it.amountMinor }, percent = 0, isOther = true, categories = rest.map { it.label }.toSet(),
        )
        val slices = named + listOfNotNull(others)
        val percentages = calculatePercentages(slices.map { it.amountMinor })
        return slices.mapIndexed { index, slice -> slice.copy(percent = percentages[index]) }
    }

    /**
     * Largest Remainder Method (Hare-Niemeyer) guaranteeing integer percentages
     * sum to exactly 100 whenever total > 0.
     */
    fun calculatePercentages(amounts: List<Long>): List<Int> {
        val total = amounts.sumOf { it }
        if (total <= 0L || amounts.isEmpty()) return amounts.map { 0 }

        val exactShares = amounts.map { it.toDouble() * 100.0 / total.toDouble() }
        val floors = exactShares.map { it.toInt() }
        val sumFloors = floors.sum()
        val remainderToDistribute = (100 - sumFloors).coerceIn(0, amounts.size)

        val remainderIndices = exactShares.indices
            .map { i -> i to (exactShares[i] - floors[i]) }
            .sortedWith(
                compareByDescending<Pair<Int, Double>> { it.second }
                    .thenByDescending { amounts[it.first] }
            )
            .take(remainderToDistribute)
            .map { it.first }
            .toSet()

        return floors.mapIndexed { i, floor ->
            if (i in remainderIndices) floor + 1 else floor
        }
    }
}
