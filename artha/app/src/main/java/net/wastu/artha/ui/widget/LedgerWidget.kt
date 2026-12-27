package net.wastu.artha.ui.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import net.wastu.artha.ArthaApplication
import net.wastu.artha.core.log.ArthaLog

/** The lifecycle both ledger widgets share: redraw on update and on [updateAction], and refresh stale sources. */
abstract class LedgerWidgetProvider(private val updateAction: String) : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == updateAction) refresh(context, AppWidgetManager.getInstance(context), intArrayOf())
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) =
        refresh(context, appWidgetManager, appWidgetIds)

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        WidgetUpdatedAt.remove(context, appWidgetIds)
    }

    /** Redraws [appWidgetIds], or every placed widget of this kind when the list is empty. */
    private fun refresh(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        val ids = appWidgetIds.takeIf { it.isNotEmpty() } ?: manager.getAppWidgetIds(ComponentName(context, javaClass))
        if (ids.isEmpty()) return
        updateWidgets(context, manager, ids)
        (context.applicationContext as? ArthaApplication)?.syncInBackgroundIfStale()
    }

    protected abstract fun updateWidgets(context: Context, manager: AppWidgetManager, ids: IntArray)

    /** "Updating" or "Update failed" over the last good contents. */
    protected fun showStatus(
        context: Context, manager: AppWidgetManager, ids: IntArray,
        layout: Int, statusView: Int, clickView: Int, click: PendingIntent, failed: Boolean,
    ) {
        for (id in ids) {
            val views = RemoteViews(context.packageName, layout)
            views.setTextViewText(statusView, widgetFreshness(WidgetUpdatedAt.read(context, id), updating = !failed, failed = failed))
            views.setOnClickPendingIntent(clickView, click)
            manager.partiallyUpdateAppWidget(id, views)
        }
    }
}

/** A row template that list items can fill in. */
internal fun widgetTemplate(context: Context, requestCode: Int, intent: Intent): PendingIntent = PendingIntent.getActivity(
    context, requestCode, intent,
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
    else PendingIntent.FLAG_UPDATE_CURRENT,
)

/** Android 12+ ships the rows inline; older versions read them through [service]. */
internal fun <T> RemoteViews.setWidgetList(
    context: Context, listView: Int, widgetId: Int, service: Class<out RemoteViewsService>,
    rows: List<T>, viewTypes: Int, rowId: (Int, T) -> Long, rowView: (T) -> RemoteViews,
) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val builder = RemoteViews.RemoteCollectionItems.Builder().setViewTypeCount(viewTypes).setHasStableIds(true)
        rows.forEachIndexed { index, row -> builder.addItem(rowId(index, row), rowView(row)) }
        setRemoteAdapter(listView, builder.build())
    } else {
        val intent = Intent(context, service).apply {
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            data = toUri(Intent.URI_INTENT_SCHEME).toUri()
        }
        @Suppress("DEPRECATION")
        setRemoteAdapter(listView, intent)
    }
}

/** Pushes the widget; before Android 12 the list's service must then read its rows again. */
internal fun AppWidgetManager.updateWithList(id: Int, views: RemoteViews, listView: Int) {
    updateAppWidget(id, views)
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
        @Suppress("DEPRECATION")
        notifyAppWidgetViewDataChanged(id, listView)
    }
}

/** The pre-Android 12 row source: [load] runs off the main thread whenever the widget asks for fresh rows. */
internal class WidgetListFactory<T>(
    private val load: suspend () -> List<T>,
    private val viewTypes: Int,
    private val rowId: (Int, T) -> Long,
    private val rowView: (T) -> RemoteViews,
) : RemoteViewsService.RemoteViewsFactory {
    private var rows: List<T> = emptyList()

    override fun onCreate() {}
    override fun onDataSetChanged() {
        runBlocking(Dispatchers.IO) {
            try { rows = load() }
            catch (e: Exception) { ArthaLog.w("ArthaWidget", "Keeping the last widget rows", e) }
        }
    }
    override fun onDestroy() { rows = emptyList() }
    override fun getCount(): Int = rows.size
    override fun getViewAt(position: Int): RemoteViews? = rows.getOrNull(position)?.let(rowView)
    override fun getLoadingView(): RemoteViews? = null
    override fun getViewTypeCount(): Int = viewTypes
    override fun getItemId(position: Int): Long = rows.getOrNull(position)?.let { rowId(position, it) } ?: position.toLong()
    override fun hasStableIds(): Boolean = true
}
