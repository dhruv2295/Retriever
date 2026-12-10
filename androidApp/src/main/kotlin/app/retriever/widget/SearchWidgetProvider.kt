package app.retriever.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import app.retriever.MainActivity
import app.retriever.R
import app.retriever.core.Words

/** The home screen's search pill: a tap opens Search with the keyboard up; the star opens Starred. */
class SearchWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        manager.updateAppWidget(ids, views(context))
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == Intent.ACTION_LOCALE_CHANGED) refresh(context)
    }

    companion object {
        const val ACTION_OPEN_SEARCH = "app.retriever.widget.OPEN_SEARCH"
        const val ACTION_OPEN_STARRED = "app.retriever.widget.OPEN_STARRED"

        /** The widget's words come from core's Strings, so it follows Retriever's language rather than only the layout's. */
        fun views(context: Context): RemoteViews = RemoteViews(context.packageName, R.layout.widget_search).apply {
            setTextViewText(R.id.widget_hint, Words.strings.widgetSearchHint)
            setContentDescription(R.id.widget_search, Words.strings.searchAction)
            setContentDescription(R.id.widget_starred, Words.strings.starredSection)
            setOnClickPendingIntent(R.id.widget_search, open(context, ACTION_OPEN_SEARCH, 0))
            setOnClickPendingIntent(R.id.widget_starred, open(context, ACTION_OPEN_STARRED, 1))
        }

        /** Redraws every placed widget: the system's or the app's own language changed. */
        fun refresh(context: Context) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(context, SearchWidgetProvider::class.java))
            if (ids.isNotEmpty()) manager.updateAppWidget(ids, views(context))
        }

        // Reuse the open activity (closing a viewer above it) so onNewIntent runs instead of the task just coming forward.
        internal fun openIntent(context: Context, action: String): Intent = Intent(context, MainActivity::class.java).setAction(action)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        private fun open(context: Context, action: String, code: Int) =
            PendingIntent.getActivity(context, code, openIntent(context, action), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }
}
