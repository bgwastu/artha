package net.wastu.artha.ui.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale
import net.wastu.artha.MainActivity
import net.wastu.artha.R
import net.wastu.artha.core.model.AccountingTime
import net.wastu.artha.core.model.Money
import net.wastu.artha.core.model.formatMoney
import net.wastu.artha.data.analysis.BudgetAnalyzer
import net.wastu.artha.data.analysis.CategorySpending
import net.wastu.artha.data.analysis.MonthSpendingAnalysis
import net.wastu.artha.data.analysis.label

class AnalysisWidgetProvider : LedgerWidgetProvider(ACTION_UPDATE_WIDGET) {

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        updateWidgets(context, manager, intArrayOf(id))
    }

    override fun updateWidgets(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val pendingResult = goAsync()
        val openAnalysis = PendingIntent.getActivity(
            context, 0, openAnalysisIntent(context), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        fun status(failed: Boolean = false) =
            showStatus(context, manager, ids, R.layout.widget_analysis, R.id.widget_status, R.id.widget_root, openAnalysis, failed)
        status()
        WidgetRefresh.schedule("analysis", pendingResult, onFailure = { status(failed = true) }) {
            val month = YearMonth.now(AccountingTime.clock)
            val analysis = BudgetAnalyzer.analyzeMonth(month, widgetSpending(context).transactions)
            val amounts = analysisWidgetAmounts(analysis)
            val updatedAt = System.currentTimeMillis()
            for (id in ids) {
                val views = analysisViews(context, manager.getAppWidgetOptions(id), month, analysis, amounts, updatedAt)
                setCategoryList(context, views, id, analysis.categories)
                views.setOnClickPendingIntent(R.id.widget_root, openAnalysis)
                manager.updateWithList(id, views, R.id.widget_categories_list)
                WidgetUpdatedAt.save(context, id, updatedAt)
            }
        }
    }

    companion object {
        const val ACTION_UPDATE_WIDGET = "net.wastu.artha.UPDATE_WIDGET"

        fun triggerUpdate(context: Context) {
            context.sendBroadcast(Intent(context, AnalysisWidgetProvider::class.java).setAction(ACTION_UPDATE_WIDGET))
        }
    }
}

private fun openAnalysisIntent(context: Context) = Intent(context, MainActivity::class.java).apply {
    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
    putExtra("extra_destination", "ANALYSIS")
}

/** The widget's size in dp, from the portrait or landscape bounds the launcher reports. */
private fun widgetSize(context: Context, options: Bundle): Pair<Int, Int> {
    val landscape = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val minHeight = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 110)
    val width = options.getInt(
        if (landscape) AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH else AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 180,
    )
    val height = if (landscape) minHeight else options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, minHeight)
    return width to height
}

/** Title, total, freshness and the details section; the category list is attached by [setCategoryList]. */
private fun analysisViews(
    context: Context,
    options: Bundle,
    month: YearMonth,
    analysis: MonthSpendingAnalysis,
    amounts: AnalysisWidgetAmounts,
    updatedAt: Long,
): RemoteViews {
    val fontScale = context.resources.configuration.fontScale
    val (width, height) = widgetSize(context, options)
    val detailed = showAnalysisDetails(width, height, fontScale)
    val noCategories = analysis.categories.isEmpty()
    return RemoteViews(context.packageName, R.layout.widget_analysis).apply {
        setTextViewText(R.id.widget_month_title, month.format(DateTimeFormatter.ofPattern(if (width < 240 * fontScale) "MMM yyyy" else "MMMM yyyy", Locale.US)))
        setTextViewText(R.id.widget_total_amount, amounts.total)
        setTextViewText(R.id.widget_status, widgetFreshness(updatedAt))
        setViewVisibility(R.id.widget_details, if (detailed) View.VISIBLE else View.GONE)
        // The current month is incomplete. Compare amounts with an explicitly full prior month.
        setViewVisibility(R.id.widget_delta_text, if (amounts.previous == null) View.GONE else View.VISIBLE)
        setTextViewText(R.id.widget_delta_text, amounts.previous?.let { "Last month $it" }.orEmpty())
        setViewVisibility(R.id.widget_categories_list, if (noCategories) View.GONE else View.VISIBLE)
        setViewVisibility(R.id.widget_empty_text, if (noCategories && detailed) View.VISIBLE else View.GONE)
        setTextViewText(R.id.widget_empty_text, "No spending this month")
    }
}

private fun setCategoryList(context: Context, views: RemoteViews, widgetId: Int, categories: List<CategorySpending>) {
    views.setPendingIntentTemplate(R.id.widget_categories_list, widgetTemplate(context, 102, openAnalysisIntent(context)))
    views.setWidgetList(context, R.id.widget_categories_list, widgetId, AnalysisWidgetService::class.java,
        categories, viewTypes = 1, rowId = { index, _ -> index.toLong() }) { buildCategoryRowView(context, it) }
}

internal fun buildCategoryRowView(context: Context, cat: CategorySpending): RemoteViews {
    val rowView = RemoteViews(context.packageName, R.layout.widget_category_item)
    rowView.setTextViewText(R.id.widget_category_name, cat.label)
    rowView.setTextViewText(R.id.widget_category_amount, formatMoney(Money(cat.amountMinor)))
    val fillInIntent = Intent().apply { putExtra("extra_destination", "ANALYSIS") }
    rowView.setOnClickFillInIntent(R.id.widget_category_item_root, fillInIntent)
    return rowView
}

class AnalysisWidgetService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory {
        val context = applicationContext
        return WidgetListFactory(
            load = { BudgetAnalyzer.analyzeMonth(YearMonth.now(AccountingTime.clock), widgetSpending(context).transactions).categories },
            viewTypes = 1,
            rowId = { index, _ -> index.toLong() },
            rowView = { buildCategoryRowView(context, it) },
        )
    }
}
