package app.retriever

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.Looper
import android.os.StrictMode
import android.provider.DocumentsContract
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import androidx.startup.InitializationProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import app.retriever.core.Kind
import app.retriever.core.Retriever
import app.retriever.core.SourceFile
import app.retriever.core.Words
import app.retriever.di.AppScope
import app.retriever.di.DemoMode
import app.retriever.indexing.IndexService
import app.retriever.indexing.Notifications
import app.retriever.indexing.ReadingService
import app.retriever.nav.PhotoRoute
import app.retriever.nav.SearchRoute
import app.retriever.search.RecentShortcuts
import app.retriever.widget.SearchWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.stopKoin
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowEnvironment

/** No graph overrides: a broken production definition must fail before the first screen can draw. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = RetrieverApp::class, shadows = [NoFileAccess::class], qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppLaunchTest {
    @get:Rule val rule = createEmptyComposeRule()

    @After fun tearDown() {
        GlobalContext.getOrNull()?.let { koin ->
            val job = koin.get<CoroutineScope>(AppScope).coroutineContext.job
            job.cancel()
            runBlocking {
                withTimeout(10_000) {
                    while (!job.isCompleted) {
                        shadowOf(Looper.getMainLooper()).idle()
                        delay(1)
                    }
                }
                job.join()
            }
        }
        stopKoin()
        StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.LAX)
        StrictMode.setVmPolicy(StrictMode.VmPolicy.LAX)
    }

    @Test fun realApplicationLaunchesHello() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        assertTrue(app is RetrieverApp)
        // Robolectric runs no content providers: start the process lifecycle the app's onStart (uiVisible) follows, as on a phone.
        Robolectric.setupContentProvider(InitializationProvider::class.java)
        val koin = GlobalContext.get()
        assertNull(koin.get<DemoMode>().parts)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            rule.waitUntil(10_000) { koin.get<Retriever>().setUp.value != null }
            rule.onNodeWithText(Words.helloTitle(koin.get<Retriever>().textOnly)).assertIsDisplayed()
            // A first run starts at setup, which reports fully drawn at once: Home's report would come only once setup ends.
            lateinit var activity: MainActivity
            scenario.onActivity { activity = it }
            rule.waitUntil(5_000) {
                // Robolectric draws no frames on a surface, so the draw that delivers the report is dispatched by hand.
                activity.window.decorView.viewTreeObserver.dispatchOnDraw()
                activity.fullyDrawnReporter.isFullyDrawnReported
            }
            scenario.onActivity { assertEquals(Lifecycle.State.RESUMED, it.lifecycle.currentState) }
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
            rule.waitForIdle()
        }
        // Q1 11: a recreation (rotation, restore) of a notification-opened activity must not open Status again. In this test,
        // not its own: Koin's Compose context outlives stopKoin between tests in one class.
        val status = Intent(app, MainActivity::class.java).setAction(Notifications.OPEN_STATUS)
        ActivityScenario.launch<MainActivity>(status).use { scenario ->
            scenario.onActivity { assertEquals(1, it.statusRequest) }
            scenario.recreate()
            scenario.onActivity { assertEquals(0, it.statusRequest) }
        }
        // A shortcut's words, trimmed, reach the nav host as a request, and a recreation does not run them again.
        val search = Intent(app, MainActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra(RecentShortcuts.EXTRA, " bill ")
        ActivityScenario.launch<MainActivity>(search).use { scenario ->
            scenario.onActivity {
                assertEquals(1 to "bill", it.searchRequest)
                // VIEW with no file is a shortcut's, not another app's.
                assertNull(it.start)
            }
            scenario.recreate()
            scenario.onActivity { assertNull(it.searchRequest) }
        }
        // Blank words are no request.
        for (blank in listOf("", "   ")) {
            val empty = Intent(app, MainActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra(RecentShortcuts.EXTRA, blank)
            ActivityScenario.launch<MainActivity>(empty).use { scenario -> scenario.onActivity { assertNull(it.searchRequest) } }
        }
        // An image shared to Retriever starts on Search with its address, once: not on a recreation, nor relaunched from Recents.
        val photo = "content://media/external/images/media/7"
        val shared = Intent(app, MainActivity::class.java).setAction(Intent.ACTION_SEND).setType("image/jpeg")
            .putExtra(Intent.EXTRA_STREAM, Uri.parse(photo))
        ActivityScenario.launch<MainActivity>(shared).use { scenario ->
            scenario.onActivity { assertEquals(SearchRoute(photo = photo), it.start) }
            scenario.recreate()
            scenario.onActivity { assertNull(it.start) }
        }
        ActivityScenario.launch<MainActivity>(Intent(shared).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)).use { scenario ->
            scenario.onActivity { assertNull(it.start) }
        }
        // A photo opened with Retriever starts on its viewer; words selected in another app start on their search.
        val opened = Intent(app, MainActivity::class.java).setAction(Intent.ACTION_VIEW).setDataAndType(Uri.parse(photo), "image/jpeg")
        ActivityScenario.launch<MainActivity>(opened).use { scenario ->
            lateinit var activity: MainActivity
            scenario.onActivity { activity = it }
            // Its name is read off the main thread.
            rule.waitUntil(5_000) { activity.start != null }
            assertEquals(PhotoRoute(photo, "7", "image/jpeg"), activity.start)
        }
        val selected = Intent(app, MainActivity::class.java).setAction(Intent.ACTION_PROCESS_TEXT).setType("text/plain")
            .putExtra(Intent.EXTRA_PROCESS_TEXT, " bill ")
        ActivityScenario.launch<MainActivity>(selected).use { scenario ->
            scenario.onActivity { assertEquals(SearchRoute("bill", run = true), it.start) }
        }
        // Picking for another app: only the types it asked for go back, as picker addresses it is granted to read.
        val asking = Intent(app, MainActivity::class.java).setAction(Intent.ACTION_GET_CONTENT).setType("image/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        val jpg = SourceFile("content://media/external_primary/file/7", "a.jpg", "", "image/jpeg", Kind.PHOTO, 1, 1)
        val pdf = SourceFile("content://media/external_primary/file/8", "a.pdf", "", "application/pdf", Kind.PDF, 1, 1)
        ActivityScenario.launchActivityForResult<MainActivity>(asking).use { scenario ->
            scenario.onActivity {
                assertTrue(it.picking?.multiple == true)
                assertFalse(it.pick(listOf(pdf)))
                assertTrue(it.pick(listOf(jpg, pdf)))
            }
            val sent = scenario.result
            assertEquals(Activity.RESULT_OK, sent.resultCode)
            assertEquals(DocumentsContract.buildDocumentUri("${app.packageName}.documents", jpg.uri), sent.resultData.data)
            assertEquals(1, sent.resultData.clipData?.itemCount)
            assertTrue(sent.resultData.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        }
        // The widget's pill opens an empty Search (the keyboard up) and its star opens Starred, once each.
        val widgetSearch = Intent(app, MainActivity::class.java).setAction(SearchWidgetProvider.ACTION_OPEN_SEARCH)
        ActivityScenario.launch<MainActivity>(widgetSearch).use { scenario ->
            scenario.onActivity {
                assertEquals(1 to "", it.searchRequest)
                assertEquals(0, it.openStarredRequest)
            }
            scenario.recreate()
            scenario.onActivity { assertNull(it.searchRequest) }
        }
        val widgetStarred = Intent(app, MainActivity::class.java).setAction(SearchWidgetProvider.ACTION_OPEN_STARRED)
        ActivityScenario.launch<MainActivity>(widgetStarred).use { scenario ->
            scenario.onActivity {
                assertEquals(1, it.openStarredRequest)
                assertNull(it.searchRequest)
            }
            scenario.recreate()
            scenario.onActivity { assertEquals(0, it.openStarredRequest) }
        }
        // A notification Resume starts once while the activity is visible. Recreating its retained intent must not
        // undo a subsequent user Pause, even though it still carries the Resume action.
        val resume = Intent(app, MainActivity::class.java).setAction(Notifications.RESUME_PROCESSING)
        ActivityScenario.launch<MainActivity>(resume).use { scenario ->
            scenario.onActivity { assertEquals(1, it.statusRequest) }
            rule.waitUntil(10_000) { shadowOf(app).peekNextStartedService()?.component?.className == ReadingService::class.java.name }
            val paused = koin.get<CoroutineScope>(AppScope).launch { koin.get<IndexService>().pause() }
            rule.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                paused.isCompleted
            }
            scenario.recreate()
            rule.waitForIdle()
            scenario.onActivity { assertEquals(0, it.statusRequest) }
            assertTrue(koin.get<Retriever>().prefs.value.paused)
        }
        // Recents can create a new activity with no saved Bundle while retaining the old notification action.
        val history = Intent(resume).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        ActivityScenario.launch<MainActivity>(history).use { scenario ->
            scenario.onActivity {
                assertTrue(it.intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0)
                assertEquals(0, it.statusRequest)
            }
            rule.waitForIdle()
            assertTrue(koin.get<Retriever>().prefs.value.paused)
        }
    }
}

/** Robolectric has no primary storage volume; model the first launch before all-files access is granted. */
@Implements(Environment::class)
class NoFileAccess : ShadowEnvironment() {
    companion object {
        @Implementation
        @JvmStatic
        fun isExternalStorageManager() = false
    }
}
