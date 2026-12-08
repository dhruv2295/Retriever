package app.retriever

import android.app.ActivityManager
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Looper
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.retriever.access.AccessService
import app.retriever.browse.BrowseContent
import app.retriever.browse.BrowseUi
import app.retriever.browse.browseTitle
import app.retriever.core.ContentHasher
import app.retriever.core.DIMS
import app.retriever.core.DocKind
import app.retriever.core.FileState
import app.retriever.core.FileTotals
import app.retriever.core.FolderNode
import app.retriever.core.FolderSort
import app.retriever.core.HomeFacts
import app.retriever.core.Kind
import app.retriever.core.Person
import app.retriever.core.ReadingProgress
import app.retriever.core.Retriever
import app.retriever.core.SearchEngine
import app.retriever.core.Signature
import app.retriever.core.SourceFile
import app.retriever.core.Store
import app.retriever.core.Vector
import app.retriever.core.Words
import app.retriever.duplicates.CleanupMode
import app.retriever.duplicates.DuplicatesScreen
import app.retriever.duplicates.DuplicatesViewModel
import app.retriever.duplicates.KeepStrategy
import app.retriever.duplicates.MediaDeleter
import app.retriever.duplicates.retrieverOver
import app.retriever.files.FileActions
import app.retriever.files.Selection
import app.retriever.files.SelectionBar
import app.retriever.files.folderRoute
import app.retriever.folders.FolderRow
import app.retriever.folders.FolderSortChips
import app.retriever.home.HomeBody
import app.retriever.home.HomeUi
import app.retriever.indexing.IndexService
import app.retriever.search.DatePreset
import app.retriever.search.HomeShell
import app.retriever.search.SearchActions
import app.retriever.search.SearchContent
import app.retriever.search.SearchUi
import app.retriever.search.answered
import app.retriever.starred.Starring
import app.retriever.ui.Format
import app.retriever.ui.RetrieverTheme
import app.retriever.ui.components.Thumbnails
import app.retriever.ui.components.contentPaddingFor
import app.retriever.ui.components.readingWidth
import app.retriever.viewer.DocActions
import app.retriever.viewer.DocContent
import app.retriever.viewer.DocUi
import app.retriever.viewer.FindField
import app.retriever.viewer.MatchPill
import app.retriever.viewer.PdfPageFrame
import app.retriever.viewer.PhotoTextContent
import app.retriever.viewer.ViewerTopBar
import app.retriever.viewer.pdfSubtitle
import app.retriever.viewer.positionLabel
import app.retriever.viewer.rememberDocReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Locale
import kotlin.random.Random
import kotlin.time.Duration.Companion.minutes

/**
 * Renders the quality-of-life work (folders, selection, search filters, saved searches, similar shots, the rich reader,
 * Find in PDF and a photo's text) to androidApp/build/shots/qol_*.png, over phone-like files and pictures.
 */
@OptIn(ExperimentalMaterial3Api::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class QolShowcaseShotsTest {
    @get:Rule val rule = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val now = System.currentTimeMillis()
    private var ids = 0

    private fun file(name: String, folder: String, kind: Kind, mime: String, size: Long, hoursAgo: Double, taken: Boolean = false): SourceFile {
        val at = now - (hoursAgo * HOUR).toLong()
        return SourceFile("content://media/external/file/${++ids}", name, folder, mime, kind, size, at, if (taken) at else null)
    }

    private fun photo(name: String, folder: String, size: Long, hoursAgo: Double) = file(name, folder, Kind.PHOTO, "image/jpeg", size, hoursAgo, taken = true)

    private fun video(name: String, folder: String, size: Long, hoursAgo: Double) = file(name, folder, Kind.VIDEO, "video/mp4", size, hoursAgo, taken = true)

    private fun pdf(name: String, folder: String, size: Long, hoursAgo: Double) = file(name, folder, Kind.PDF, "application/pdf", size, hoursAgo)

    private fun stored(f: SourceFile) =
        Store.StoredFile(id = f.uri.substringAfterLast('/').toLong(), file = f, attempts = 0, state = FileState.INDEXED, contentRead = true)

    /** Puts [picture] in the thumbnail cache at every request size, so each cell draws it on its first frame. */
    private fun warm(f: SourceFile, picture: Bitmap, locator: String = "") = runBlocking {
        listOf(160, 256, 384, 512, 768).forEach { Thumbnails.load(app, f, it, locator, Dispatchers.Unconfined) { picture } }
    }

    private val viewed = listOf(
        file("Project_Notes.md", "Documents/Work", Kind.DOC, "text/markdown", 6_400, 3.0),
        file("Q4_Expenses.csv", "Download", Kind.DOC, "text/csv", 2_900, 26.0),
        file("config.json", "Documents/Dev", Kind.DOC, "application/json", 1_100, 50.0),
        file("Board_Meeting_Minutes.docx", "Documents/Work", Kind.DOC, "application/vnd.openxmlformats-officedocument.wordprocessingml.document", 182_000, 1.0),
        pdf("Lease_Agreement_2026.pdf", "Download", 2_140_000, 72.0),
        photo("IMG_20261128_cafe_receipt.jpg", "DCIM/Camera", 3_420_000, 30.0),
    )

    @Before fun setUp() {
        // Room in the thumbnail cache for every picture on screen at every request size.
        shadowOf(app.getSystemService(ActivityManager::class.java)).setMemoryClass(1024)
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        val retriever = testRetriever(files = viewed)
        runBlocking { retriever.indexBatch(1.minutes) }
        startKoin {
            modules(
                module {
                    single<Retriever> { retriever }
                    single { FileActions() }
                },
            )
        }
    }

    @After fun tearDown() = stopKoin()

    // --- 1. Folders ---

    private val topFolders = listOf(
        FolderNode("DCIM", "DCIM", 8_412, 41_300_000_000, now - 3 * HOUR, subfolderCount = 3, isMediaHeavy = true),
        FolderNode("Download", "Download", 1_284, 6_870_000_000, now - 2 * HOUR, subfolderCount = 6),
        FolderNode("Pictures", "Pictures", 2_960, 5_420_000_000, now - 26 * HOUR, subfolderCount = 5, isMediaHeavy = true),
        FolderNode("Documents", "Documents", 412, 1_260_000_000, now - 4 * DAY, subfolderCount = 4),
        FolderNode("Movies", "Movies", 86, 23_400_000_000, now - 12 * DAY, subfolderCount = 1, isMediaHeavy = true),
        FolderNode("Music", "Music", 1_048, 6_100_000_000, now - 31 * DAY, subfolderCount = 7),
        FolderNode("Recordings", "Recordings", 133, 412_000_000, now - 9 * DAY, subfolderCount = 2),
        FolderNode(
            "Android/media/com.whatsapp/WhatsApp/Media",
            "WhatsApp",
            files = 5_118,
            bytes = 9_870_000_000,
            latestModified = now - 40 * MINUTE,
            subfolderCount = 8,
            isMediaHeavy = true,
            subtitlePath = "Android/media/com.whatsapp",
        ),
        FolderNode(
            "Android/media/org.telegram.messenger/Telegram",
            "Telegram",
            902,
            3_180_000_000,
            now - 5 * DAY,
            subfolderCount = 4,
            isMediaHeavy = true,
            subtitlePath = "Android/media/org.telegram.messenger",
        ),
    )

    @Composable
    private fun FoldersPage() {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(Words.strings.folders) },
                    navigationIcon = { BackButton() },
                    actions = { IconButton(onClick = {}) { Icon(painterResource(R.drawable.ic_search), contentDescription = Words.strings.searchAction) } },
                )
            },
        ) { padding ->
            Column(Modifier.padding(top = padding.calculateTopPadding())) {
                FolderSortChips(FolderSort.SMART, {}, Modifier.readingWidth())
                LazyColumn(Modifier.fillMaxSize()) {
                    items(topFolders, key = { it.path }) { FolderRow(it, onOpen = {}, onExclude = {}, onPrioritize = {}) }
                }
            }
        }
    }

    @Test fun foldersLight() {
        rule.setContent { ShotTheme(false) { FoldersPage() } }
        rule.onNodeWithText(Words.strings.sortSmart).assertExists()
        rule.shot("qol_folders_light")
    }

    @Test fun foldersDark() {
        rule.setContent { ShotTheme(true) { FoldersPage() } }
        rule.shot("qol_folders_dark")
    }

    // --- 2 and 3. A folder of pictures, and picking from it ---

    private fun cameraRoll(folder: String, count: Int): List<SourceFile> = List(count) { i ->
        val hours = 5.0 + i * 19.0 + (i * 37 % 11) / 3.0
        val stamp = stamp(hours)
        when (i % 6) {
            4 -> video("VID_$stamp.mp4", folder, 48_000_000L + i * 1_900_000, hours)
            else -> photo("IMG_$stamp.jpg", folder, 2_800_000L + i * 377_000L % 2_400_000, hours)
        }
    }.onEach { warm(it, Pictures.scene(seedOf(it))) }

    /** A camera's file name stamp for a picture taken [hoursAgo]. */
    private fun stamp(hoursAgo: Double): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(now - (hoursAgo * HOUR).toLong()))

    private fun seedOf(f: SourceFile) = f.uri.substringAfterLast('/').toInt()

    @Composable
    private fun FolderBar(folder: String, grid: Boolean) {
        TopAppBar(
            title = { Text(browseTitle(folderRoute(folder), "NEWEST", allFiles = true)) },
            navigationIcon = { BackButton() },
            actions = {
                IconButton(onClick = {}) { Icon(painterResource(R.drawable.ic_search), contentDescription = Words.strings.searchInFolder) }
                IconButton(onClick = {}) {
                    if (grid) {
                        Icon(painterResource(R.drawable.ic_view_list), contentDescription = Words.strings.listView)
                    } else {
                        Icon(painterResource(R.drawable.ic_grid_view), contentDescription = Words.strings.gridView)
                    }
                }
                IconButton(onClick = {}) { Icon(painterResource(R.drawable.ic_check_circle_outlined), contentDescription = Words.strings.select) }
            },
        )
    }

    @Test fun folderGridLight() {
        val files = cameraRoll("Pictures", 18)
        val subfolders = listOf(
            FolderNode("Pictures/Screenshots", "Screenshots", 1_204, 980_000_000, now - 50 * MINUTE, isMediaHeavy = true),
            FolderNode("Pictures/Instagram", "Instagram", 318, 412_000_000, now - 6 * DAY, isMediaHeavy = true),
        )
        rule.setContent {
            ShotTheme(false) {
                Scaffold(topBar = { FolderBar("Pictures", grid = true) }) { padding ->
                    BrowseContent(
                        ui = BrowseUi(files = files.map(::stored), loading = false),
                        kind = null,
                        padding = padding,
                        onSort = {},
                        onLoadMore = {},
                        onOpen = {},
                        filtered = true,
                        dateOf = { it.file.modifiedAt },
                        folder = "Pictures",
                        subfolders = subfolders,
                        onExcludeFolder = {},
                        onPrioritizeFolder = {},
                        grid = true,
                        folderKinds = setOf(Kind.PHOTO, Kind.VIDEO),
                        onKindFilter = {},
                    )
                }
            }
        }
        rule.onNodeWithText(Words.strings.allFolders).assertExists()
        rule.onNodeWithContentDescription(Words.strings.listView).assertExists()
        rule.shot("qol_folder_grid_light")
    }

    @Test fun folderSelectionLight() {
        val sizes = listOf(4_800_000L, 5_100_000L, 4_300_000L)
        val files = cameraRoll("DCIM/Camera", 18).mapIndexed { i, f -> if (i in 1..3) f.copy(size = sizes[i - 1]) else f }
        files.forEach { warm(it, Pictures.scene(seedOf(it))) }
        val selection = Selection().apply {
            start(files[1].uri)
            toggle(files[2].uri)
            toggle(files[3].uri)
        }
        rule.setContent {
            ShotTheme(false) {
                val picked = selection.picked.collectAsState().value.orEmpty()
                Scaffold(topBar = { SelectionBar(selection, picked, files, emptySet(), onStar = { _, _ -> }) }) { padding ->
                    BrowseContent(
                        ui = BrowseUi(files = files.map(::stored), loading = false),
                        kind = null,
                        padding = padding,
                        onSort = {},
                        onLoadMore = {},
                        onOpen = {},
                        filtered = true,
                        dateOf = { it.file.modifiedAt },
                        folder = "DCIM/Camera",
                        picked = picked,
                        selection = selection,
                        grid = true,
                        folderKinds = setOf(Kind.PHOTO, Kind.VIDEO),
                        onKindFilter = {},
                    )
                }
            }
        }
        rule.onNodeWithText(Words.strings.selectedCountWithSize(3, Format.bytes(14_200_000))).assertExists()
        rule.onNodeWithContentDescription(Words.strings.selectAll).assertExists()
        rule.shot("qol_folder_selection_light")
    }

    // --- 4. Search with its filters ---

    private val counts = mapOf(
        Kind.PHOTO to 8_120L,
        Kind.SCREENSHOT to 1_204L,
        Kind.VIDEO to 386L,
        Kind.PDF to 612L,
        Kind.DOC to 274L,
        Kind.AUDIO to 133L,
    )

    @Test fun searchFiltersLight() {
        val receipt = photo("IMG_20261118_receipt.jpg", "Download", 3_100_000, 290.0)
        val swiggy = file("Screenshot_20261121_Swiggy.png", "Download", Kind.SCREENSHOT, "image/png", 640_000, 220.0)
        val hits = listOf(
            hit(1, pdf("Amazon_Order_Receipt_Nov.pdf", "Download", 182_000, 30.0), "p. 1", "Order \u0002receipt\u0003 · Total ₹3,249.00 paid by UPI"),
            hit(2, receipt),
            hit(3, swiggy),
            hit(4, pdf("Uber_trip_receipt_Nov12.pdf", "Download", 96_000, 430.0), "p. 1", "Thanks for riding · \u0002Receipt\u0003 ₹486.20 · Koramangala"),
            hit(5, pdf("Flipkart_Invoice_OD4471.pdf", "Download", 210_000, 610.0), "p. 2", "Tax invoice and \u0002receipt\u0003 for order OD4471"),
            hit(6, file("Expense_report_Nov.xlsx", "Download", Kind.DOC, EXCEL, 48_000, 70.0), "Sheet 1", "Meals \u0002receipts\u0003 attached"),
        )
        warm(receipt, Pictures.receipt(RECEIPT))
        warm(swiggy, Pictures.screenshot(7))
        hits.filter { it.file.kind == Kind.PDF }.forEach {
            val page = Pictures.pdfPage(it.file.name.substringBefore('_'), LEASE, "receipt").bitmap
            warm(it.file, page)
            warm(it.file, page, it.locator)
        }
        val people = listOf(Person(1, "Aarav", 412, null), Person(2, "Meera", 268, null))
        val ui = SearchUi(
            setUp = true,
            folder = "Download",
            datePreset = DatePreset.LAST_30_DAYS,
            namedPeople = people,
            savedSearches = listOf("receipts"),
        ).answered("receipts", hits)
        val home = HomeUi(libraryChosen = true, counts = counts, progress = ReadingProgress(read = 10_400))
        rule.setContent { ShotTheme(false) { SearchContent(ui, home, SearchActions(), onBack = {}, query = "receipts", typing = false) } }
        rule.onNodeWithText(Words.strings.last30Days).assertExists()
        rule.onNodeWithContentDescription(Words.strings.removeSavedSearch).assertExists()
        rule.waitForIdle()
        rule.shot("qol_search_filters_light")
    }

    /** A hit on [f]; with a [snippet] its words matched inside, on a chunk of their own. */
    private fun hit(id: Long, f: SourceFile, locator: String = "", snippet: String? = null): SearchEngine.Hit {
        val chunk = if (snippet == null) 0 else id * 10
        return SearchEngine.Hit(f, id, chunk, locator, snippet, 1.0 / id)
    }

    // --- 5. Home's saved searches ---

    @Test fun homeSavedLight() {
        val starred = listOf(
            photo("Passport_scan.jpg", "Pictures", 2_000_000, 72.0),
            pdf("Lease_Agreement_2026.pdf", "Download", 2_140_000, 10.0),
            photo("Wedding_invite.jpg", "WhatsApp Images", 410_000, 400.0),
            pdf("Aadhaar_card.pdf", "Documents", 380_000, 900.0),
        )
        val media = cameraRoll("DCIM/Camera", 8)
        starred.forEachIndexed { i, f ->
            val picture = if (f.kind == Kind.PDF) Pictures.pdfPage(f.name.substringBefore('_'), LEASE, "").bitmap else Pictures.scene(i + 2)
            warm(f, picture)
        }
        val facts = HomeFacts(
            newMedia = media,
            newShots = emptyList(),
            newDocs = emptyList(),
            starred = starred,
            starredCount = starred.size.toLong(),
            folders = 148,
            largeCount = 212,
            largeBytes = 41_000_000_000,
            possibleCopies = 38,
            kindTotals = counts.mapValues { (_, n) -> FileTotals(n, n * 1_000_000, 0) },
        )
        val home = HomeUi(
            libraryChosen = true,
            counts = counts,
            progress = ReadingProgress(read = 10_729),
            home = facts,
            starred = starred.size,
            memoriesDay = LocalDate.now(),
            savedSearches = listOf("receipts this year", "whiteboard", "passport"),
        )
        rule.setContent {
            ShotTheme(false) {
                HomeShell(SearchUi(setUp = true), SearchActions(), open = {}) { padding, state -> HomeBody(home, false, SearchActions(), state, padding) }
            }
        }
        rule.onNodeWithText(Words.strings.savedSearches).assertExists()
        rule.onNodeWithText("whiteboard").assertExists()
        rule.shot("qol_home_saved_light")
    }

    // --- 6. Similar shots ---

    @Test fun duplicatesSimilarLight() {
        Class.forName("org.sqlite.JDBC")
        val bursts = listOf(
            Burst(seed = 0, shots = 4, hoursAgo = 20.0, axis = 0),
            Burst(seed = 2, shots = 3, hoursAgo = 75.0, axis = 2),
            Burst(seed = 3, shots = 3, hoursAgo = 160.0, axis = 4),
        )
        val shots = bursts.flatMap { b ->
            List(b.shots) { k ->
                val hours = b.hoursAgo - k * 0.0006
                val f = photo("IMG_${stamp(b.hoursAgo)}_BURST00${k + 1}.jpg", "DCIM/Camera", 3_200_000L + k * 640_000L + b.seed * 210_000L, hours)
                warm(f, Pictures.scene(b.seed, shift = k * 6f))
                Triple(f, b, k)
            }
        }
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val distinct = object : ContentHasher {
            override suspend fun quickHash(uri: String, size: Long): String = uri
            override suspend fun fullHash(uri: String): String = uri
        }
        val retriever = retrieverOver(driver, shots.map { it.first }, distinct)
        runBlocking { retriever.indexBatch(1.minutes) }
        val store = Store(driver)
        val sig = Signature("FAKE/vt70/d256")
        store.resetForModel(sig)
        shots.forEach { (f, b, k) ->
            val raw = FloatArray(DIMS)
            raw[b.axis] = 1f
            raw[b.axis + 1] = 0.04f * k
            store.replaceChunks(store.fileByUri(f.uri)!!.id, listOf(Store.NewChunk(1, "", null, Vector.of(raw, sig), visual = true)))
        }
        val vm = DuplicatesViewModel(retriever, IndexService(app, retriever), AccessService(app, demo = true), MediaDeleter(app))
        rule.setContent { ShotTheme(false) { DuplicatesScreen(onNavigate = {}, onBack = {}, vm = vm) } }
        idleUntil { !vm.state.value.scanning }
        vm.setMode(CleanupMode.SIMILAR)
        idleUntil { vm.state.value.similarScanned }
        vm.smartSelect(KeepStrategy.LARGEST)
        rule.waitForIdle()
        rule.onNodeWithText(Words.strings.smartSelect).assertExists()
        rule.onNodeWithText(Words.strings.similarShots).assertExists()
        rule.shot("qol_duplicates_similar_light")
    }

    /** The view model resumes on the main looper, which only runs here while the test idles it. */
    private fun idleUntil(done: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!done()) {
            check(System.currentTimeMillis() < end) { "timed out" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        rule.waitForIdle()
    }

    private class Burst(val seed: Int, val shots: Int, val hoursAgo: Double, val axis: Int)

    // --- 7 to 10. The rich reader ---

    @Composable
    private fun DocPage(f: SourceFile, ui: DocUi, onProcessNow: (() -> Unit)? = null) {
        val scope = rememberCoroutineScope()
        val stars = remember { Starring(MutableStateFlow(emptySet()), { _, _ -> }, scope) }
        val reader = rememberDocReader(f.uri)
        Scaffold(
            topBar = {
                Column {
                    ViewerTopBar(f.name, f.uri, stars, onBack = {}, extraActions = { DocActions(ui, reader) {} })
                    if (reader.finding) {
                        FindField(reader.draft, onChange = { reader.draft = it }, placeholder = Words.strings.searchInDoc, onClose = reader::toggleFind)
                    }
                }
            },
        ) { padding -> DocContent(ui, padding, openWith = {}, onProcessNow = onProcessNow, rawMode = reader.rawMode, find = reader.find) }
    }

    private fun showDoc(name: String, ui: DocUi, dark: Boolean = false, onProcessNow: (() -> Unit)? = null) =
        rule.setContent { ShotTheme(dark) { DocPage(viewed.first { it.name == name }, ui, onProcessNow) } }

    @Test fun markdownRenderedThenRaw() {
        showDoc("Project_Notes.md", DocUi.Rich(DocKind.MARKDOWN, MARKDOWN, truncated = false, query = ""))
        rule.onNodeWithContentDescription(Words.strings.rawView).assertExists()
        rule.shot("qol_doc_markdown_rendered_light")
        rule.onNodeWithContentDescription(Words.strings.rawView).performClick()
        rule.onNodeWithContentDescription(Words.strings.renderedView).assertExists()
        rule.waitForIdle()
        rule.shot("qol_doc_markdown_raw_light")
    }

    @Test fun csvTableWithFind() {
        showDoc("Q4_Expenses.csv", DocUi.Rich(DocKind.CSV, CSV, truncated = false, query = ""))
        rule.onNodeWithContentDescription(Words.strings.searchInDoc).performClick()
        rule.onNode(hasSetTextAction()).performTextInput("Travel")
        rule.waitForIdle()
        rule.shot("qol_doc_csv_light")
    }

    @Test fun jsonDark() {
        showDoc("config.json", DocUi.Rich(DocKind.JSON, JSON, truncated = false, query = ""), dark = true)
        rule.shot("qol_doc_json_dark")
    }

    @Test fun processNow() {
        showDoc("Board_Meeting_Minutes.docx", DocUi.NotReadYet, onProcessNow = {})
        rule.onNodeWithText(Words.strings.processNow).assertExists()
        rule.onNodeWithText(Words.strings.openInAnotherApp).assertExists()
        rule.shot("qol_doc_process_now_light")
    }

    // --- 11. Find in PDF ---

    @Test fun pdfStepper() {
        val lease = viewed.first { it.kind == Kind.PDF }
        val pages = List(PDF_PAGES) { Pictures.pdfPage(if (it == 0) "Residential Lease Agreement" else "Clause ${it + 1}", LEASE.drop(it % 3), "deposit") }
        rule.setContent {
            ShotTheme(false) {
                val scope = rememberCoroutineScope()
                val stars = remember { Starring(MutableStateFlow(setOf(lease.uri)), { _, _ -> }, scope) }
                val list = rememberLazyListState(initialFirstVisibleItemIndex = 2)
                Scaffold(
                    topBar = {
                        Column {
                            ViewerTopBar(
                                lease.name,
                                lease.uri,
                                stars,
                                onBack = {},
                                subtitle = pdfSubtitle(3, PDF_PAGES, 3),
                                extraActions = {
                                    IconButton(onClick = {}) { Icon(painterResource(R.drawable.ic_search), contentDescription = Words.strings.searchInPdf) }
                                },
                            )
                            FindField("deposit", onChange = {}, placeholder = Words.strings.searchInPdf, onClose = {})
                        }
                    },
                ) { padding ->
                    Box(Modifier.fillMaxSize()) {
                        LazyColumn(state = list, contentPadding = contentPaddingFor(padding, 88.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(PDF_PAGES, key = { it }) { i ->
                                val page = pages[i]
                                PdfPageFrame(
                                    page.bitmap.asImageBitmap(),
                                    IntSize(page.bitmap.width, page.bitmap.height),
                                    Words.strings.pageOf(i + 1, PDF_PAGES),
                                    matched = i == 2,
                                    marks = page.marks,
                                )
                            }
                        }
                        MatchPill(
                            Words.strings.matchOf(2, 5),
                            canStep = true,
                            step = {},
                            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = padding.calculateBottomPadding()),
                        )
                    }
                }
            }
        }
        rule.onNodeWithText(Words.strings.matchOf(2, 5)).assertExists()
        rule.waitForIdle()
        rule.shot("qol_pdf_stepper_light")
    }

    // --- 12. A photo's text ---

    @Test fun photoOcr() {
        val shot = viewed.first { it.kind == Kind.PHOTO }
        val picture = Pictures.receipt(RECEIPT, width = 1080, height = 1920).asImageBitmap()
        rule.setContent {
            ShotTheme(false) {
                // The viewer is always dark, as PhotoScreen draws it.
                RetrieverTheme(dark = true, dynamic = false) {
                    val scope = rememberCoroutineScope()
                    val stars = remember { Starring(MutableStateFlow(emptySet()), { _, _ -> }, scope) }
                    Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black)) {
                        Image(picture, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                        ViewerTopBar(
                            shot.name,
                            shot.uri,
                            stars,
                            onBack = {},
                            subtitle = positionLabel(11, 248),
                            colors = TopAppBarDefaults.topAppBarColors(containerColor = androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.5f)),
                            extraActions = {
                                IconButton(onClick = {}) { Icon(painterResource(R.drawable.ic_text_fields), contentDescription = Words.strings.textInPhoto) }
                            },
                        )
                        // The sheet is a dialog window Robolectric can't capture, so it is drawn in place, over its scrim.
                        Box(Modifier.fillMaxSize().background(BottomSheetDefaults.ScrimColor))
                        Surface(
                            shape = BottomSheetDefaults.ExpandedShape,
                            color = BottomSheetDefaults.ContainerColor,
                            tonalElevation = BottomSheetDefaults.Elevation,
                            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                BottomSheetDefaults.DragHandle()
                                PhotoTextContent(RECEIPT.joinToString("\n"), onCopy = {})
                            }
                        }
                    }
                }
            }
        }
        rule.onNodeWithText(Words.strings.copyAllText).assertExists()
        rule.shot("qol_photo_ocr_light")
    }

    @Composable
    private fun BackButton() {
        IconButton(onClick = {}) { Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = Words.strings.back) }
    }

    /** Pictures drawn for the shots: landscapes for photos, a receipt, an app screenshot and PDF pages with their text. */
    private object Pictures {
        private val palettes = listOf(
            longArrayOf(0xFF8EC5E8, 0xFFFBE3C4, 0xFF56708A, 0xFF2F4858, 0xFFFFF1C9),
            longArrayOf(0xFFFF9A76, 0xFFFFD3A5, 0xFF6A4C93, 0xFF2D1E4F, 0xFFFFF3B0),
            longArrayOf(0xFF74C0FC, 0xFFE7F5FF, 0xFF2B8A9E, 0xFFF4D9A6, 0xFFFFFFFF),
            longArrayOf(0xFFB5E48C, 0xFFF1FAEE, 0xFF52796F, 0xFF354F52, 0xFFFFE066),
            longArrayOf(0xFF4A4E69, 0xFFC9ADA7, 0xFF22223B, 0xFF9A8C98, 0xFFF2E9E4),
            longArrayOf(0xFFFFC8DD, 0xFFFFF0E5, 0xFFB56576, 0xFF6D597A, 0xFFFFFFFF),
        )

        /** A landscape picked by [seed]; [shift] moves it a little, as the next frame of a burst. */
        fun scene(seed: Int, shift: Float = 0f, size: Int = 512): Bitmap {
            val type = seed % palettes.size
            val p = palettes[type].map { it.toInt() }
            val w = size.toFloat()
            val h = size.toFloat()
            val bitmap = createBitmap(size, size)
            val canvas = Canvas(bitmap)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            paint.shader = LinearGradient(0f, 0f, 0f, h * 0.7f, p[0], p[1], Shader.TileMode.CLAMP)
            canvas.drawRect(0f, 0f, w, h, paint)
            paint.shader = null
            val rnd = Random(seed)
            paint.color = p[4]
            canvas.drawCircle(w * (0.25f + rnd.nextFloat() * 0.5f) + shift, h * (0.2f + rnd.nextFloat() * 0.15f), w * 0.08f, paint)
            when (type) {
                2 -> {
                    paint.color = p[2]
                    canvas.drawRect(0f, h * 0.55f, w, h * 0.75f, paint)
                    paint.color = p[3]
                    canvas.drawRect(0f, h * 0.75f, w, h, paint)
                    paint.color = Color.WHITE
                    paint.alpha = 150
                    repeat(5) { i -> canvas.drawRect(shift + i * 18f, h * (0.6f + i * 0.03f), w * 0.45f + i * 22f + shift, h * (0.607f + i * 0.03f), paint) }
                    paint.alpha = 255
                    paint.color = 0xFFE76F51.toInt()
                    canvas.drawCircle(w * 0.7f + shift, h * 0.84f, w * 0.05f, paint)
                }

                4 -> {
                    val bw = w / 9
                    repeat(9) { i ->
                        val top = h - h * (0.25f + rnd.nextFloat() * 0.45f)
                        paint.color = p[if (i % 2 == 0) 2 else 3]
                        canvas.drawRect(i * bw + shift, top, (i + 1) * bw - 3 + shift, h, paint)
                        paint.color = p[4]
                        paint.alpha = 190
                        var y = top + 10
                        while (y < h - 12) {
                            if (rnd.nextFloat() > 0.45f) canvas.drawRect(i * bw + 8 + shift, y, i * bw + 15 + shift, y + 8, paint)
                            if (rnd.nextFloat() > 0.45f) canvas.drawRect(i * bw + 22 + shift, y, i * bw + 29 + shift, y + 8, paint)
                            y += 16
                        }
                        paint.alpha = 255
                    }
                }

                else -> {
                    ridge(canvas, paint, p[2], h * 0.48f, rnd, w, h, shift * 0.5f)
                    ridge(canvas, paint, p[3], h * 0.66f, rnd, w, h, shift)
                    if (type == 3 || type == 5) {
                        paint.color = p[4]
                        repeat(36) { canvas.drawCircle(rnd.nextFloat() * w + shift, h * 0.74f + rnd.nextFloat() * h * 0.25f, 3f + rnd.nextFloat() * 4f, paint) }
                    }
                }
            }
            return bitmap
        }

        private fun ridge(canvas: Canvas, paint: Paint, color: Int, base: Float, rnd: Random, w: Float, h: Float, shift: Float) {
            val path = Path().apply {
                moveTo(0f, h)
                lineTo(0f, base)
                var x = 0f
                while (x < w) {
                    x += w * (0.12f + rnd.nextFloat() * 0.12f)
                    lineTo(x + shift, base - h * (0.04f + rnd.nextFloat() * 0.18f))
                }
                lineTo(w, h)
                close()
            }
            paint.color = color
            canvas.drawPath(path, paint)
        }

        /** A till receipt photographed on a dark wooden table. */
        fun receipt(lines: List<String>, width: Int = 384, height: Int = 384): Bitmap {
            val bitmap = createBitmap(width, height)
            val canvas = Canvas(bitmap)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            paint.shader = LinearGradient(0f, 0f, width.toFloat(), height.toFloat(), 0xFF5A3E2B.toInt(), 0xFF22170F.toInt(), Shader.TileMode.CLAMP)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
            paint.shader = null
            val scale = width / 1080f
            canvas.save()
            canvas.rotate(-3f, width / 2f, height / 2f)
            val left = width * 0.14f
            val right = width * 0.86f
            val top = height * 0.12f
            val bottom = height * 0.9f
            paint.color = 0x55000000
            canvas.drawRect(left + 14 * scale, top + 18 * scale, right + 14 * scale, bottom + 18 * scale, paint)
            paint.color = 0xFFFBF8F1.toInt()
            canvas.drawRect(left, top, right, bottom, paint)
            paint.color = 0xFF2B2B2B.toInt()
            paint.typeface = Typeface.MONOSPACE
            paint.textSize = 36f * scale
            var y = top + 90 * scale
            lines.forEach { line ->
                if (line.isNotEmpty()) canvas.drawText(line, left + 48 * scale, y, paint)
                y += 58 * scale
            }
            canvas.restore()
            return bitmap
        }

        /** An app's screen: an orange bar, a card and rows. */
        fun screenshot(seed: Int): Bitmap {
            val bitmap = createBitmap(216, 384)
            val canvas = Canvas(bitmap)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            canvas.drawColor(0xFFF7F7F7.toInt())
            paint.color = 0xFFFC8019.toInt()
            canvas.drawRect(0f, 0f, 216f, 52f, paint)
            paint.color = Color.WHITE
            canvas.drawRoundRect(12f, 64f, 204f, 150f, 12f, 12f, paint)
            paint.color = 0xFF60B246.toInt()
            canvas.drawCircle(40f, 107f, 16f, paint)
            val rnd = Random(seed)
            repeat(6) { i ->
                paint.color = 0xFFDDDDDD.toInt()
                canvas.drawRoundRect(16f, 170f + i * 34, 140f + rnd.nextFloat() * 50, 184f + i * 34, 6f, 6f, paint)
                paint.color = 0xFFBBBBBB.toInt()
                canvas.drawRoundRect(160f, 170f + i * 34, 200f, 184f + i * 34, 6f, 6f, paint)
            }
            return bitmap
        }

        class Page(val bitmap: Bitmap, val marks: List<Rect>)

        /** A page of [heading] and [paragraphs], with every [find] on it marked as a fraction of the page. */
        fun pdfPage(heading: String, paragraphs: List<String>, find: String): Page {
            val width = 850
            val height = 1100
            val bitmap = createBitmap(width, height)
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            paint.color = 0xFF1F2937.toInt()
            paint.typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
            paint.textSize = 34f
            canvas.drawText(heading, 72f, 120f, paint)
            paint.typeface = Typeface.SERIF
            paint.textSize = 21f
            val marks = mutableListOf<Rect>()
            var y = 180f
            paragraphs.forEach { paragraph ->
                wrap(paragraph, paint, width - 144f).forEach { line ->
                    if (y < height - 80) {
                        canvas.drawText(line, 72f, y, paint)
                        var at = if (find.isEmpty()) -1 else line.indexOf(find, ignoreCase = true)
                        while (at >= 0) {
                            val x = 72f + paint.measureText(line, 0, at)
                            val end = x + paint.measureText(line, at, at + find.length)
                            marks += Rect(x / width, (y - 19) / height, end / width, (y + 6) / height)
                            at = line.indexOf(find, at + find.length, ignoreCase = true)
                        }
                    }
                    y += 32f
                }
                y += 18f
            }
            return Page(bitmap, marks)
        }

        private fun wrap(text: String, paint: Paint, width: Float): List<String> {
            val lines = mutableListOf<String>()
            var line = ""
            text.split(' ').forEach { word ->
                val next = if (line.isEmpty()) word else "$line $word"
                if (paint.measureText(next) > width && line.isNotEmpty()) {
                    lines += line
                    line = word
                } else {
                    line = next
                }
            }
            if (line.isNotEmpty()) lines += line
            return lines
        }
    }

    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        const val DAY = 24 * HOUR
        const val PDF_PAGES = 12
        const val EXCEL = "application/vnd.ms-excel"

        val RECEIPT = listOf(
            "   BLUE TOKAI COFFEE ROASTERS",
            "  12th Main, Indiranagar, BLR",
            "  GSTIN 29AAHCB1234F1Z5",
            "",
            "Bill #4471      28/11/2026 09:42",
            "--------------------------------",
            "2 x Cappuccino           460.00",
            "1 x Almond croissant     280.00",
            "1 x Cold brew tonic      320.00",
            "--------------------------------",
            "Subtotal               1,060.00",
            "CGST 2.5%                 26.50",
            "SGST 2.5%                 26.50",
            "TOTAL (INR)            1,113.00",
            "Paid by UPI  ref 6331 2047 8812",
            "",
            "Wi-Fi: BlueTokai_Guest",
            "Password: brewlove2026",
            "",
            "   Thank you! Visit again :)",
        )

        val LEASE = listOf(
            "This Residential Lease Agreement is made on 1 January 2026 between Priya Sharma (the Landlord) and Dhruv Gupta " +
                "(the Tenant) for the flat at 14B, Palm Grove Apartments, HSR Layout, Bengaluru 560102.",
            "Term. The lease runs for eleven months from 1 January 2026 and may be renewed by mutual written agreement at " +
                "least thirty days before it ends.",
            "Rent. The Tenant shall pay a monthly rent of Rs 38,000 on or before the fifth day of each month by bank transfer " +
                "to the account the Landlord names in writing.",
            "Security deposit. The Tenant has paid a refundable security deposit of Rs 1,90,000. The deposit shall be " +
                "returned within fifteen days of the Tenant handing back the keys, less any cost of repairing damage beyond " +
                "normal wear and tear.",
            "No interest is payable on the deposit. The Landlord shall give the Tenant an itemised list of any deduction " +
                "from the deposit together with receipts for the work done.",
            "Maintenance. The Tenant shall keep the flat clean and in good repair and shall report any leak, electrical " +
                "fault or damage to the Landlord within forty-eight hours.",
            "Notice. Either party may end this agreement by giving two months' notice in writing. The deposit may not be " +
                "adjusted against the rent for the notice period.",
        )

        val MARKDOWN = """
            |# Retriever — Q4 launch notes
            |
            |Owner: **Dhruv** · Updated *30 Nov 2026* · Status: `on track`
            |
            |## Goals
            |
            |- Ship the **offline reader** for Markdown, CSV, JSON and HTML
            |- Keep every byte *on the phone*: no network calls
            |- [x] Folder sort chips and selection size
            |- [x] Saved searches on Home
            |- [ ] Similar shots in all 7 languages
            |
            |> Privacy first: files never leave the phone, and HTML renders with JavaScript off.
            |
            |## Search call
            |
            |```kotlin
            |fun search(query: String): List<Hit> =
            |    engine.find(query, limit = 50)
            |        .filter { it.score > 0.35 }
            |```
            |
            |## Timeline
            |
            || Milestone | Date | Owner |
            || --- | --- | --- |
            || Beta | 12 Dec | Dhruv |
            || Store review | 19 Dec | Meera |
            || Launch | 6 Jan | Team |
        """.trimMargin()

        val CSV = """
            |Date,Category,Merchant,Amount (INR),Paid by
            |2026-10-02,Travel,IndiGo 6E-512 BLR-DEL,8420.00,Corporate card
            |2026-10-02,Meals,Blue Tokai Coffee,1113.00,UPI
            |2026-10-03,Travel,Uber,486.20,UPI
            |2026-10-05,Software,JetBrains All Products,2490.00,Corporate card
            |2026-10-09,Meals,Truffles Koramangala,1860.00,Corporate card
            |2026-10-14,Office,Amazon (monitor arm),3249.00,Corporate card
            |2026-10-18,Travel,Taj Vivanta Delhi,14600.00,Corporate card
            |2026-10-21,Internet,ACT Fibernet,1179.00,Auto-debit
            |2026-10-27,Meals,Swiggy team lunch,4380.00,UPI
            |2026-11-03,Travel,Namma Metro card top-up,500.00,UPI
            |2026-11-07,Software,Figma Professional,1250.00,Corporate card
            |2026-11-12,Travel,Uber,512.40,UPI
            |2026-11-15,Office,Flipkart (keyboard),5999.00,Corporate card
            |2026-11-19,Meals,Third Wave Coffee,640.00,UPI
            |2026-11-22,Travel,Vistara UK-818 DEL-BLR,7980.00,Corporate card
            |2026-11-26,Internet,Jio postpaid,699.00,Auto-debit
            |2026-12-01,Training,Kotlin Conf ticket,21500.00,Corporate card
            |2026-12-04,Meals,Toit Brewpub team dinner,6230.00,Corporate card
            |2026-12-08,Travel,Rapido,184.00,UPI
            |2026-12-12,Office,Stationery,820.00,Cash
        """.trimMargin()

        val JSON =
            """{"app":"Retriever","version":"2.4.0","build":2406,"offline":true,"search":{"model":"vt70","dims":256,""" +
                """"minScore":0.35,"maxResults":50,"languages":["en","hi","de","es","fr","ja","pt-BR"]},"reading":""" +
                """{"onlyWhileCharging":true,"batteryFloor":30,"wifiOnlyDownloads":true},"viewer":{"html":{"javascript":false,""" +
                """"network":false,"fileAccess":false},"maxPreviewBytes":2097152},"features":{"savedSearches":true,""" +
                """"similarShots":true,"widget":true,"spotlight":null}}"""
    }
}
