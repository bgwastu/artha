package net.wastu.artha.ui.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import androidx.core.content.ContextCompat
import net.wastu.artha.ArthaApplication
import net.wastu.artha.MainActivity
import net.wastu.artha.R
import net.wastu.artha.core.model.AccountingTime
import net.wastu.artha.core.model.UnifiedTransaction
import net.wastu.artha.core.model.iconRes
import net.wastu.artha.ui.GroupBadge
import net.wastu.artha.ui.TransactionTag
import net.wastu.artha.ui.TransactionTagKind
import net.wastu.artha.ui.formatTime
import net.wastu.artha.ui.groupBadgeInfo
import net.wastu.artha.ui.paymentRowAmount
import net.wastu.artha.ui.transactionHumanLine
import net.wastu.artha.ui.transactionTags

class TransactionsWidgetProvider : LedgerWidgetProvider(ACTION_UPDATE_WIDGET) {

    override fun updateWidgets(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val pendingResult = goAsync()
        val openApp = PendingIntent.getActivity(
            context, 100, openAppIntent(context, "TRANSACTIONS"), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val itemTemplate = widgetTemplate(context, 101, openAppIntent(context))
        fun status(failed: Boolean = false) = showStatus(
            context, manager, ids, R.layout.widget_transactions,
            R.id.widget_transactions_status, R.id.widget_transactions_header, openApp, failed,
        )
        status()
        WidgetRefresh.schedule("transactions", pendingResult, onFailure = { status(failed = true) }) {
            val rows = widgetPaymentRows(context)
            val updatedAt = System.currentTimeMillis()
            for (id in ids) {
                val views = RemoteViews(context.packageName, R.layout.widget_transactions).apply {
                    setTextViewText(R.id.widget_transactions_status, widgetFreshness(updatedAt))
                    setViewVisibility(R.id.widget_transactions_list, View.VISIBLE)
                    setTextViewText(R.id.widget_transactions_empty, "No saved payments")
                    setOnClickPendingIntent(R.id.widget_transactions_header, openApp)
                    setPendingIntentTemplate(R.id.widget_transactions_list, itemTemplate)
                    setEmptyView(R.id.widget_transactions_list, R.id.widget_transactions_empty)
                    setWidgetList(context, R.id.widget_transactions_list, id, TransactionsWidgetService::class.java,
                        rows, viewTypes = 2, rowId = { _, row -> widgetRowId(row) }) { buildWidgetRowView(context, it) }
                }
                manager.updateWithList(id, views, R.id.widget_transactions_list)
                WidgetUpdatedAt.save(context, id, updatedAt)
            }
        }
    }

    companion object {
        const val ACTION_UPDATE_WIDGET = "net.wastu.artha.UPDATE_TRANSACTIONS_WIDGET"

        fun triggerUpdate(context: Context) {
            context.sendBroadcast(Intent(context, TransactionsWidgetProvider::class.java).setAction(ACTION_UPDATE_WIDGET))
        }
    }
}

private suspend fun widgetPaymentRows(context: Context): List<WidgetPaymentRow> {
    val enabled = (context.applicationContext as ArthaApplication).providerPreferences.enabled.value
    return groupedWidgetPayments(widgetSpending(context).transactions, enabled)
}

private fun openAppIntent(context: Context, destination: String? = null) = Intent(context, MainActivity::class.java).apply {
    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
    if (destination != null) putExtra("extra_destination", destination)
}

internal fun buildWidgetRowView(context: Context, row: WidgetPaymentRow): RemoteViews = when (row) {
    is WidgetPaymentRow.Day -> RemoteViews(context.packageName, R.layout.widget_transaction_day).apply {
        setTextViewText(R.id.widget_day_heading, widgetDayLabel(row.date))
    }
    is WidgetPaymentRow.Payment -> buildTransactionItemView(context, row.transaction)
}

internal fun buildTransactionItemView(
    context: Context,
    tx: UnifiedTransaction,
): RemoteViews {
    val views = RemoteViews(context.packageName, R.layout.widget_transaction_item)

    views.setImageViewResource(R.id.widget_item_icon, tx.provider.iconRes)
    val title = transactionHumanLine(tx)
    views.setTextViewText(R.id.widget_item_description, title)
    val tags = transactionTags(tx)
    // As on the app's rows, a readable group shows its second source on the icon instead of a Grouped pill.
    val groupBadge = groupBadgeInfo(tx).takeIf { tags.any { it.kind == TransactionTagKind.GROUPED } }
    bindWidgetTags(views, tags, showGroupedPill = groupBadge == null)
    bindGroupBadge(views, groupBadge)

    val timeStr = formatTime(tx.occurredAt)
    val dateStr = "${widgetDayLabel(tx.occurredAt.atZone(AccountingTime.zone).toLocalDate())}, $timeStr"
    // The provider icon already names the source; time and pocket sit in separate views.
    views.setTextViewText(R.id.widget_item_subtitle, timeStr)
    val pocketName = tx.pocket?.name
    views.setTextViewText(R.id.widget_item_pocket, pocketName.orEmpty())
    views.setViewVisibility(R.id.widget_item_pocket, if (pocketName.isNullOrBlank()) View.GONE else View.VISIBLE)

    val amountText = paymentRowAmount(tx)
    // Widget rows are outgoing only (see recentWidgetPayments); a reversed charge nets to nothing.
    val amountColor = ContextCompat.getColor(context, if (tx.isReversedRecord) R.color.widget_amount_supporting else R.color.widget_amount_outgoing)
    views.setTextViewText(R.id.widget_item_amount, amountText)
    views.setTextColor(R.id.widget_item_amount, amountColor)

    val fillInIntent = Intent().apply {
        putExtra("extra_destination", "TRANSACTIONS")
    }
    val tagLabels = tags.map { it.description }
    views.setContentDescription(R.id.widget_item_root, "${tx.provider.displayName}, ${(tagLabels + title).joinToString(", ")}, Outgoing, $amountText, $dateStr. Open Expenses")
    views.setOnClickFillInIntent(R.id.widget_item_root, fillInIntent)

    return views
}

/** RemoteViews cannot draw inline pills, so a fixed set of tag views is shown or hidden. */
private fun bindWidgetTags(views: RemoteViews, tags: List<TransactionTag>, showGroupedPill: Boolean) {
    val status = tags.firstOrNull { it.kind != TransactionTagKind.CARD }
    val returned = status?.kind in setOf(TransactionTagKind.REVERSED, TransactionTagKind.REFUND, TransactionTagKind.PARTIAL_REFUND)
    fun bind(id: Int, text: String?) {
        views.setViewVisibility(id, if (text == null) View.GONE else View.VISIBLE)
        if (text != null) views.setTextViewText(id, text)
    }
    bind(R.id.widget_item_tag_status_secondary, status?.label?.takeIf { !returned && (status.kind != TransactionTagKind.GROUPED || showGroupedPill) })
    bind(R.id.widget_item_tag_status_tertiary, status?.label?.takeIf { returned })
    bind(R.id.widget_item_tag_card, tags.firstOrNull { it.kind == TransactionTagKind.CARD }?.label)
}

/** The second source's icon on a grouped row, or "+N" when more than two sources joined. */
private fun bindGroupBadge(views: RemoteViews, badge: GroupBadge?) {
    val extra = badge?.extraCount ?: 0
    views.setViewVisibility(R.id.widget_item_icon_badge, if (badge != null && extra == 0) View.VISIBLE else View.GONE)
    views.setViewVisibility(R.id.widget_item_icon_more, if (badge != null && extra > 0) View.VISIBLE else View.GONE)
    if (badge == null) return
    if (extra == 0) views.setImageViewResource(R.id.widget_item_icon_badge, badge.secondProvider.iconRes)
    else views.setTextViewText(R.id.widget_item_icon_more, "+$extra")
}

class TransactionsWidgetService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory {
        val context = applicationContext
        return WidgetListFactory(
            load = { widgetPaymentRows(context) },
            viewTypes = 2,
            rowId = { _, row -> widgetRowId(row) },
            rowView = { buildWidgetRowView(context, it) },
        )
    }
}
