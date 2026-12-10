package app.retriever

import android.app.DownloadManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.KeyboardShortcutInfo
import android.view.Menu
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.IntentCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import app.retriever.access.AccessService
import app.retriever.core.FileRules
import app.retriever.core.Retriever
import app.retriever.core.SourceFile
import app.retriever.core.Words
import app.retriever.di.AppScope
import app.retriever.files.Picking
import app.retriever.files.folderRoute
import app.retriever.indexing.IndexService
import app.retriever.indexing.Notifications
import app.retriever.nav.AppNav
import app.retriever.nav.FoldersRoute
import app.retriever.nav.Route
import app.retriever.nav.SearchRoute
import app.retriever.search.RecentShortcuts
import app.retriever.ui.RetrieverTheme
import app.retriever.viewer.Opener
import app.retriever.widget.SearchWidgetProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject

class MainActivity : ComponentActivity() {
    internal var statusRequest by mutableIntStateOf(0)
        private set

    /** A search handed in from outside (a shortcut, `am start --es query`), or Ctrl+F's empty one; the counter lets the same words run again. */
    internal var searchRequest by mutableStateOf<Pair<Int, String>?>(null)
        private set

    /** What another app opened Retriever for ([asked]); null on a recreation, whose screens are restored. */
    internal var start: Route? = null
        private set

    /** While [start] is still being looked up: the screens wait for it under the splash. */
    private var starting by mutableStateOf(false)

    /** Another app asked for a file ([Picking]): Retriever is its picker until one is sent back or Back cancels. */
    internal var picking: Picking? = null
        private set

    /** What another app asked for while Retriever was open ([asked]). Counted as [searchRequest] is. */
    internal var outsideRequest by mutableStateOf<Pair<Int, Route>?>(null)
        private set

    /** The widget's star: Starred opens. */
    internal var openStarredRequest by mutableIntStateOf(0)
        private set
    private val retriever: Retriever by inject()
    private val indexer: IndexService by inject()
    private val access: AccessService by inject()
    private val appScope: CoroutineScope by inject(AppScope)
    private var resumeProcessing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        // AppNav draws nothing until setUp settles; the splash covers that wait.
        splash.setKeepOnScreenCondition { retriever.setUp.value == null || starting }
        enableEdgeToEdge()
        window.isNavigationBarContrastEnforced = false
        // Only a fresh launch: a recreated activity (rotation, restore) still holds the intent it was opened with.
        if (savedInstanceState == null && intent.action == Notifications.OPEN_STATUS) statusRequest++
        Notifications.cancelSample(this)
        // Every creation: a recreated picker still answers the app that asked.
        picking = Picking.of(intent, contentResolver)
        if (savedInstanceState == null && take(intent)) {
            starting = true
            lifecycleScope.launch {
                start = asked(intent)
                starting = false
            }
        }
        setContent {
            RetrieverTheme {
                if (!starting) {
                    AppNav(
                        start = start,
                        statusRequest = statusRequest,
                        searchRequest = searchRequest,
                        outsideRequest = outsideRequest,
                        openStarredRequest = openStarredRequest,
                    )
                }
            }
        }
        // A language picked for the app alone recreates the activity but sends placed widgets nothing.
        appScope.launch(Dispatchers.Default) { SearchWidgetProvider.refresh(applicationContext) }
    }

    override fun onStart() {
        super.onStart()
        Notifications.cancelSample(this)
    }

    // Coming to the front counts as use, so an old touch can't make a just-opened app idle (Retriever.onScreen).
    override fun onResume() {
        super.onResume()
        retriever.inputSeen()
        val explicitResume = resumeProcessing
        // Consume before launching: a later Pause cannot replay this notification through recreation.
        resumeProcessing = false
        appScope.launch(Dispatchers.Default) {
            try {
                retriever.setup.first { it != null }
                if (!retriever.uiVisible) return@launch
                if (explicitResume) {
                    indexer.start()
                } else if (access.access().ready) {
                    indexer.recoverRequested()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Retriever", "Unable to resume requested processing", e)
            }
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        retriever.inputSeen()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == Notifications.OPEN_STATUS) statusRequest++
        Notifications.cancelSample(this)
        if (take(intent)) lifecycleScope.launch { asked(intent)?.let { outsideRequest = (outsideRequest?.first ?: 0) + 1 to it } }
    }

    // Ctrl+F opens search from any screen, as on a desktop or with a keyboard case; Meta+/ lists it with the system's own.
    override fun onKeyShortcut(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode != KeyEvent.KEYCODE_F || !event.isCtrlPressed) return super.onKeyShortcut(keyCode, event)
        searchRequest = (searchRequest?.first ?: 0) + 1 to ""
        return true
    }

    // Esc goes back, as in a desktop window, when nothing on screen took it (an open menu closes itself first). Only
    // within the app: on Home it does nothing, rather than closing the app as Back would.
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode != KeyEvent.KEYCODE_ESCAPE || !onBackPressedDispatcher.hasEnabledCallbacks()) return super.onKeyUp(keyCode, event)
        onBackPressedDispatcher.onBackPressed()
        return true
    }

    override fun onProvideKeyboardShortcuts(data: MutableList<KeyboardShortcutGroup>, menu: Menu?, deviceId: Int) {
        data += KeyboardShortcutGroup(
            "Retriever",
            listOf(
                KeyboardShortcutInfo(Words.strings.searchAction, KeyEvent.KEYCODE_F, KeyEvent.META_CTRL_ON),
                KeyboardShortcutInfo(Words.strings.back, KeyEvent.KEYCODE_ESCAPE, 0),
            ),
        )
    }

    /** While [picking]: sends the [files] it takes back to the app that asked; false when it takes none of them. */
    internal fun pick(files: List<SourceFile>): Boolean = picking?.send(this, files) == true

    /** Takes [intent]'s own requests; false when it is an old one replayed from Recents, so nothing in it is [asked] again. */
    private fun take(intent: Intent): Boolean {
        // History can retain a consumed notification action even when no saved instance state survives.
        if (intent.action == Notifications.RESUME_PROCESSING && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) {
            statusRequest++
            resumeProcessing = true
        }
        intent.getStringExtra(RecentShortcuts.EXTRA)?.trim()?.takeIf { it.isNotEmpty() }?.let { searchRequest = (searchRequest?.first ?: 0) + 1 to it }
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return false
        when (intent.action) {
            SearchWidgetProvider.ACTION_OPEN_SEARCH -> searchRequest = (searchRequest?.first ?: 0) + 1 to ""
            SearchWidgetProvider.ACTION_OPEN_STARRED -> openStarredRequest++
        }
        return true
    }

    /**
     * What another app asked for: a photo shared to Retriever (Search opens with what looks like it), words selected in
     * it (Search runs them), or a file opened with Retriever (its viewer, once its name is read off the main thread).
     */
    private suspend fun asked(intent: Intent): Route? = when (intent.action) {
        Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            ?.takeIf { intent.type?.startsWith("image/") == true }
            ?.let { SearchRoute(photo = it.toString()) }

        Intent.ACTION_PROCESS_TEXT -> intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { SearchRoute(it, run = true) }

        // The launcher shortcut and recent searches send VIEW too, with no file. A camera's review shows what it took.
        Intent.ACTION_VIEW, MediaStore.ACTION_REVIEW, CAMERA_REVIEW -> intent.data?.let {
            folder(it, intent.type) ?: withContext(Dispatchers.IO) { opened(it, intent.type) }
        }

        DownloadManager.ACTION_VIEW_DOWNLOADS -> folderRoute(Environment.DIRECTORY_DOWNLOADS)

        else -> null
    }

    /** Retriever's place for a folder or storage root another app opened (as in the Files app); null for a file. */
    private fun folder(uri: Uri, type: String?): Route? {
        if (type != DocumentsContract.Document.MIME_TYPE_DIR && type != "vnd.android.document/root") return null
        // The document's id: /document/<id>, /tree/<id>[/document/<id>] or /root/<id>.
        val id = uri.pathSegments.lastOrNull().orEmpty()
        return when (uri.authority) {
            "com.android.providers.downloads.documents" -> folderRoute(Environment.DIRECTORY_DOWNLOADS)
            "com.android.externalstorage.documents" -> id.removePrefix("primary:").takeIf { id.startsWith("primary:") && it.isNotEmpty() }?.let(::folderRoute)
            else -> null
        } ?: FoldersRoute
    }

    /** The viewer for a file another app opened with Retriever; null when no viewer shows its type. */
    private suspend fun opened(uri: Uri, type: String?): Route? {
        val mime = type ?: contentResolver.getType(uri) ?: return null
        val name = column(uri, OpenableColumns.DISPLAY_NAME) ?: uri.lastPathSegment.orEmpty()
        // A camera's review or a gallery names a photo by its media address; the library holds it as a file of its
        // volume, so it opens as one of Retriever's own (starred, with its menu). One the library doesn't hold or can't
        // read now (just taken, access since narrowed) keeps the address the other app granted.
        val address = uri.takeIf { it.authority == MediaStore.AUTHORITY }?.let { media ->
            val id = media.lastPathSegment?.toLongOrNull() ?: return@let null
            column(media, MediaStore.MediaColumns.VOLUME_NAME)?.let { MediaStore.Files.getContentUri(it, id) }
        }?.takeIf { retriever.storedFile(it.toString()) != null && column(it, MediaStore.MediaColumns._ID) != null } ?: uri
        return Opener.routeFor(SourceFile(address.toString(), name, "", mime, FileRules.classify(mime, "", name), 0, 0))
    }

    private fun column(uri: Uri, column: String): String? = try {
        contentResolver.query(uri, arrayOf(column), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (_: Exception) {
        null
    }

    private companion object {
        /** Older cameras' review action, which Google Photos still takes. */
        const val CAMERA_REVIEW = "com.android.camera.action.REVIEW"
    }
}
