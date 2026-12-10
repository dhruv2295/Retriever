package app.retriever.widget

import android.app.PendingIntent
import android.service.quicksettings.TileService
import androidx.core.service.quicksettings.PendingIntentActivityWrapper
import androidx.core.service.quicksettings.TileServiceCompat

/** The Quick Settings tile: Search, as the widget's pill opens it. Only once the phone is unlocked, since it shows the library. */
class SearchTileService : TileService() {
    override fun onClick() {
        if (isLocked) unlockAndRun(::open) else open()
    }

    private fun open() {
        val intent = SearchWidgetProvider.openIntent(this, SearchWidgetProvider.ACTION_OPEN_SEARCH)
        TileServiceCompat.startActivityAndCollapse(this, PendingIntentActivityWrapper(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT, false))
    }
}
