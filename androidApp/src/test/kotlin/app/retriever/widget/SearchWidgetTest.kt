package app.retriever.widget

import android.app.Application
import android.content.Intent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import app.retriever.MainActivity
import app.retriever.R
import app.retriever.core.Words
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35], application = Application::class)
class SearchWidgetTest {
    @Test fun widgetShowsCoreWordsAndOpensSearchAndStarred() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val root = SearchWidgetProvider.views(app).apply(app, FrameLayout(app))
        assertEquals(Words.strings.widgetSearchHint, root.findViewById<TextView>(R.id.widget_hint).text.toString())
        val search = root.findViewById<View>(R.id.widget_search)
        val starred = root.findViewById<View>(R.id.widget_starred)
        assertEquals(Words.strings.searchAction, search.contentDescription)
        assertEquals(Words.strings.starredSection, starred.contentDescription)
        val reuse = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        for ((view, action) in listOf(search to SearchWidgetProvider.ACTION_OPEN_SEARCH, starred to SearchWidgetProvider.ACTION_OPEN_STARRED)) {
            view.performClick()
            val opened = shadowOf(app).nextStartedActivity
            assertEquals(MainActivity::class.java.name, opened.component?.className)
            assertEquals(action, opened.action)
            // An open app takes it in onNewIntent rather than only coming forward.
            assertEquals(reuse, opened.flags and reuse)
        }
    }
}
