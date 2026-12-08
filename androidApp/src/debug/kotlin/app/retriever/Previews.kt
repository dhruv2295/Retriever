package app.retriever

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.PreviewLightDark
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.retriever.browse.BrowseContent
import app.retriever.browse.BrowseUi
import app.retriever.browse.browseTitle
import app.retriever.core.DocKind
import app.retriever.core.FileState
import app.retriever.core.FolderNode
import app.retriever.core.FolderSort
import app.retriever.core.Kind
import app.retriever.core.Person
import app.retriever.core.ReadingProgress
import app.retriever.core.SearchEngine
import app.retriever.core.SearchPhase
import app.retriever.core.SimilarGroup
import app.retriever.core.SourceFile
import app.retriever.core.Store
import app.retriever.core.Words
import app.retriever.duplicates.CleanupMode
import app.retriever.duplicates.DuplicatesContent
import app.retriever.duplicates.DuplicatesState
import app.retriever.files.FilePeople
import app.retriever.files.Selection
import app.retriever.files.SelectionBar
import app.retriever.files.folderRoute
import app.retriever.folders.FolderRow
import app.retriever.folders.FolderSortChips
import app.retriever.home.HomeUi
import app.retriever.home.SavedSearchesSection
import app.retriever.search.DatePreset
import app.retriever.search.SearchActions
import app.retriever.search.SearchContent
import app.retriever.search.SearchUi
import app.retriever.ui.RetrieverTheme
import app.retriever.ui.components.readingWidth
import app.retriever.viewer.DocActions
import app.retriever.viewer.DocContent
import app.retriever.viewer.DocReader
import app.retriever.viewer.DocUi
import app.retriever.viewer.FindField
import app.retriever.viewer.GoToPageDialog
import app.retriever.viewer.MatchPill
import app.retriever.viewer.MomentChips
import app.retriever.viewer.PdfPageFrame
import app.retriever.viewer.PhotoTextContent

// Android Studio previews of the redesigned screens, over realistic sample files. Debug only: they never ship, and the
// sample words here are not UI copy.

private const val NOW = 1_796_000_000_000L
private const val MINUTE = 60_000L
private const val HOUR = 60 * MINUTE
private const val DAY = 24 * HOUR

@Composable
private fun PreviewTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    RetrieverTheme(dark = dark, dynamic = false) {
        Surface(color = MaterialTheme.colorScheme.background, content = content)
    }
}

private fun sample(id: Int, name: String, folder: String, kind: Kind, mime: String, size: Long, hoursAgo: Double): SourceFile {
    val at = NOW - (hoursAgo * HOUR).toLong()
    val taken = kind == Kind.PHOTO || kind == Kind.VIDEO
    return SourceFile("content://media/external/file/$id", name, folder, mime, kind, size, at, if (taken) at else null)
}

private fun photo(id: Int, name: String, folder: String, size: Long, hoursAgo: Double) = sample(id, name, folder, Kind.PHOTO, "image/jpeg", size, hoursAgo)

private fun pdf(id: Int, name: String, folder: String, size: Long, hoursAgo: Double) = sample(id, name, folder, Kind.PDF, "application/pdf", size, hoursAgo)

private fun stored(f: SourceFile) =
    Store.StoredFile(id = f.uri.substringAfterLast('/').toLong(), file = f, attempts = 0, state = FileState.INDEXED, contentRead = true)

private fun cameraRoll(folder: String, count: Int, firstId: Int = 100): List<SourceFile> = List(count) { i ->
    val hours = 5.0 + i * 19.0
    if (i % 6 == 4) {
        sample(firstId + i, "VID_20261${100 + i}_1842${10 + i}.mp4", folder, Kind.VIDEO, "video/mp4", 48_000_000L + i * 1_900_000L, hours)
    } else {
        photo(firstId + i, "IMG_20261${100 + i}_0931${10 + i}.jpg", folder, 2_800_000L + i * 377_000L, hours)
    }
}

@Composable
private fun BackButton() {
    IconButton(onClick = {}) { Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = Words.strings.back) }
}

// --- Folders ---------------------------------------------------------------------------------------------------------

private val topFolders = listOf(
    FolderNode("Download", "Download", 1_284, 6_870_000_000, NOW - 2 * HOUR, subfolderCount = 6),
    FolderNode("Documents", "Documents", 412, 1_260_000_000, NOW - 4 * DAY, subfolderCount = 4),
    FolderNode("DCIM", "DCIM", 8_412, 41_300_000_000, NOW - 3 * HOUR, subfolderCount = 3, isMediaHeavy = true),
    FolderNode("Pictures", "Pictures", 2_960, 5_420_000_000, NOW - 26 * HOUR, subfolderCount = 5, isMediaHeavy = true),
    FolderNode(
        "Android/media/com.whatsapp/WhatsApp/Media",
        "WhatsApp",
        files = 5_118,
        bytes = 9_870_000_000,
        latestModified = NOW - 40 * MINUTE,
        subfolderCount = 8,
        isMediaHeavy = true,
        subtitlePath = "Android/media/com.whatsapp",
    ),
)

@OptIn(ExperimentalMaterial3Api::class)
@PreviewLightDark
@Composable
private fun FoldersPreview() = PreviewTheme {
    Scaffold(topBar = { TopAppBar(title = { Text(Words.strings.folders) }, navigationIcon = { BackButton() }) }) { padding ->
        Column(Modifier.padding(top = padding.calculateTopPadding())) {
            FolderSortChips(FolderSort.SMART, {}, Modifier.readingWidth())
            LazyColumn(Modifier.fillMaxSize()) {
                items(topFolders, key = { it.path }) { FolderRow(it, onOpen = {}, onExclude = {}, onPrioritize = {}) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@PreviewLightDark
@Composable
private fun FolderGridPreview() = PreviewTheme {
    val files = remember { cameraRoll("Pictures", 12) }
    val subfolders = listOf(
        FolderNode("Pictures/Screenshots", "Screenshots", 1_204, 980_000_000, NOW - 50 * MINUTE, isMediaHeavy = true),
        FolderNode("Pictures/Instagram", "Instagram", 318, 412_000_000, NOW - 6 * DAY, isMediaHeavy = true),
    )
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(browseTitle(folderRoute("Pictures"), "NEWEST", allFiles = true)) },
                navigationIcon = { BackButton() },
                actions = { IconButton(onClick = {}) { Icon(painterResource(R.drawable.ic_view_list), contentDescription = Words.strings.listView) } },
            )
        },
    ) { padding ->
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

@PreviewLightDark
@Composable
private fun SelectionBarPreview() = PreviewTheme {
    val sizes = listOf(4_800_000L, 5_100_000L, 4_300_000L)
    val files = remember { cameraRoll("DCIM/Camera", 8).mapIndexed { i, f -> if (i in 1..3) f.copy(size = sizes[i - 1]) else f } }
    val selection = remember {
        Selection().apply {
            start(files[1].uri)
            toggle(files[2].uri)
            toggle(files[3].uri)
        }
    }
    val picked = selection.picked.collectAsState().value.orEmpty()
    SelectionBar(selection, picked, files, emptySet(), onStar = { _, _ -> })
}

// --- Search and Home -------------------------------------------------------------------------------------------------

private fun hit(id: Long, f: SourceFile, locator: String = "", snippet: String? = null) =
    SearchEngine.Hit(f, id, if (snippet == null) 0 else id * 10, locator, snippet, 1.0 / id)

private val kindCounts = mapOf(
    Kind.PHOTO to 8_120L,
    Kind.SCREENSHOT to 1_204L,
    Kind.VIDEO to 386L,
    Kind.PDF to 612L,
    Kind.DOC to 274L,
    Kind.AUDIO to 133L,
)

@PreviewLightDark
@Composable
private fun SearchFiltersPreview() = PreviewTheme {
    val hits = listOf(
        hit(1, pdf(1, "Amazon_Order_Receipt_Nov.pdf", "Download", 182_000, 30.0), "p. 1", "Order \u0002receipt\u0003 · Total ₹3,249.00 paid by UPI"),
        hit(2, photo(2, "IMG_20261118_receipt.jpg", "Download", 3_100_000, 290.0)),
        hit(3, sample(3, "Screenshot_20261121_Swiggy.png", "Download", Kind.SCREENSHOT, "image/png", 640_000, 220.0)),
        hit(4, pdf(4, "Uber_trip_receipt_Nov12.pdf", "Download", 96_000, 430.0), "p. 1", "Thanks for riding · \u0002Receipt\u0003 ₹486.20"),
        hit(5, pdf(5, "Flipkart_Invoice_OD4471.pdf", "Download", 210_000, 610.0), "p. 2", "Tax invoice and \u0002receipt\u0003 for order OD4471"),
    )
    val asked = SearchUi(
        setUp = true,
        folder = "Download",
        datePreset = DatePreset.LAST_30_DAYS,
        namedPeople = listOf(Person(1, "Aarav", 412, null), Person(2, "Meera", 268, null)),
        savedSearches = listOf("receipts"),
        query = "receipts",
    )
    val ui = asked.copy(phase = SearchPhase.Results(asked.question, SearchEngine.SearchResult(hits, asked.vectorLane), complete = true))
    val home = HomeUi(libraryChosen = true, counts = kindCounts, progress = ReadingProgress(read = 10_400))
    SearchContent(ui, home, SearchActions(), onBack = {}, query = "receipts", typing = false)
}

@PreviewLightDark
@Composable
private fun HomeSavedSearchesPreview() = PreviewTheme {
    Column(Modifier.padding(vertical = 16.dp)) {
        SavedSearchesSection(listOf("receipts this year", "whiteboard", "passport", "lease deposit"), go = {}, remove = {})
    }
}

// --- Similar shots ---------------------------------------------------------------------------------------------------

@PreviewLightDark
@Composable
private fun DuplicatesSimilarPreview() = PreviewTheme {
    val groups = listOf(4 to 20.0, 3 to 75.0, 3 to 160.0).mapIndexed { g, (shots, hoursAgo) ->
        SimilarGroup(
            List(shots) { k -> photo(200 + g * 10 + k, "IMG_2026112${g}_BURST00${k + 1}.jpg", "DCIM/Camera", 3_200_000L + k * 640_000L, hoursAgo - k * 0.001) },
            maxSimilarity = 0.97f,
        )
    }
    // Smart select, keeping the largest of each burst.
    val selected = groups.flatMap { g -> g.files.dropLast(1).map { it.uri } }.toSet()
    val bytes = groups.sumOf { g -> g.files.dropLast(1).sumOf { it.size } }
    DuplicatesContent(
        DuplicatesState(scanning = false, mode = CleanupMode.SIMILAR, similarGroups = groups, similarScanned = true, selected = selected),
        selectedBytes = bytes,
        onBack = {},
        onSetMode = {},
        onToggle = {},
        onSmartSelect = {},
        onClearSelection = {},
        onRetry = {},
        onOpen = {},
        onDelete = {},
    )
}

// --- The rich reader -------------------------------------------------------------------------------------------------

private val MARKDOWN = """
    |# Retriever — Q4 launch notes
    |
    |Owner: **Dhruv** · Updated *30 Nov 2026* · Status: `on track`
    |
    |## Goals
    |
    |- Ship the **offline reader** for Markdown, CSV, JSON and HTML
    |- Keep every byte *on the phone*: no network calls
    |- [x] Folder sort chips and selection size
    |- [ ] Similar shots in all 7 languages
    |
    |> Privacy first: files never leave the phone.
    |
    |```kotlin
    |fun search(query: String): List<Hit> =
    |    engine.find(query, limit = 50)
    |```
    |
    || Milestone | Date | Owner |
    || --- | --- | --- |
    || Beta | 12 Dec | Dhruv |
    || Launch | 6 Jan | Team |
""".trimMargin()

private val CSV = """
    |Date,Category,Merchant,Amount (INR),Paid by
    |2026-10-02,Travel,IndiGo 6E-512 BLR-DEL,8420.00,Corporate card
    |2026-10-02,Meals,Blue Tokai Coffee,1113.00,UPI
    |2026-10-03,Travel,Uber,486.20,UPI
    |2026-10-05,Software,JetBrains All Products,2490.00,Corporate card
    |2026-10-14,Office,Amazon (monitor arm),3249.00,Corporate card
    |2026-10-18,Travel,Taj Vivanta Delhi,14600.00,Corporate card
    |2026-10-27,Meals,Swiggy team lunch,4380.00,UPI
    |2026-11-12,Travel,Uber,512.40,UPI
""".trimMargin()

private const val JSON =
    """{"app":"Retriever","version":"2.4.0","offline":true,"search":{"model":"vt70","dims":256,"minScore":0.35,""" +
        """"languages":["en","hi","de"]},"viewer":{"html":{"javascript":false,"network":false},"maxPreviewBytes":2097152}}"""

/** The reader as DocScreen lays it out: its bar with Find, formatted/raw and Copy, an open Find field, the document. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReaderPreview(name: String, ui: DocUi, raw: Boolean = false, find: String? = null, onProcessNow: (() -> Unit)? = null) {
    val reader = remember { DocReader(mutableStateOf(raw), mutableStateOf(find != null), mutableStateOf(find.orEmpty())) }
    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = { BackButton() },
                    actions = { DocActions(ui, reader) {} },
                )
                if (reader.finding) {
                    FindField(reader.draft, onChange = { reader.draft = it }, placeholder = Words.strings.searchInDoc, onClose = reader::toggleFind)
                }
            }
        },
    ) { padding -> DocContent(ui, padding, openWith = {}, onProcessNow = onProcessNow, rawMode = reader.rawMode, find = reader.find) }
}

@PreviewLightDark
@Composable
private fun MarkdownRenderedPreview() = PreviewTheme {
    ReaderPreview("Project_Notes.md", DocUi.Rich(DocKind.MARKDOWN, MARKDOWN, truncated = false, query = ""))
}

@PreviewLightDark
@Composable
private fun MarkdownRawPreview() = PreviewTheme {
    ReaderPreview("Project_Notes.md", DocUi.Rich(DocKind.MARKDOWN, MARKDOWN, truncated = false, query = ""), raw = true)
}

@PreviewLightDark
@Composable
private fun CsvTablePreview() = PreviewTheme {
    ReaderPreview("Q4_Expenses.csv", DocUi.Rich(DocKind.CSV, CSV, truncated = false, query = ""), find = "Travel")
}

@PreviewLightDark
@Composable
private fun JsonCodePreview() = PreviewTheme {
    ReaderPreview("config.json", DocUi.Rich(DocKind.JSON, JSON, truncated = false, query = ""))
}

@PreviewLightDark
@Composable
private fun DocProcessNowPreview() = PreviewTheme {
    ReaderPreview("Board_Meeting_Minutes.docx", DocUi.NotReadYet, onProcessNow = {})
}

// --- PDF, photo, video and file info ---------------------------------------------------------------------------------

@PreviewLightDark
@Composable
private fun PdfSearchAndStepperPreview() = PreviewTheme {
    Column(Modifier.fillMaxSize()) {
        FindField("deposit", onChange = {}, placeholder = Words.strings.searchInPdf, onClose = {})
        Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(contentPadding = PaddingValues(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(3) { i -> PdfPageFrame(null, IntSize(612, 792), Words.strings.pageOf(i + 2, 12), matched = i == 0) }
            }
            MatchPill(Words.strings.matchOf(2, 5), canStep = true, step = {}, modifier = Modifier.align(Alignment.BottomCenter))
        }
    }
    GoToPageDialog(12, onDismiss = {}, onGo = {})
}

private val RECEIPT = """
    |BLUE TOKAI COFFEE ROASTERS
    |12th Main, Indiranagar, BLR
    |Bill #4471      28/11/2026 09:42
    |2 x Cappuccino           460.00
    |1 x Almond croissant     280.00
    |TOTAL (INR)            1,113.00
    |Paid by UPI  ref 6331 2047 8812
    |Thank you! Visit again :)
""".trimMargin()

@OptIn(ExperimentalMaterial3Api::class)
@PreviewLightDark
@Composable
private fun PhotoOcrSheetPreview() = PreviewTheme(dark = true) {
    // The photo viewer is always dark; the sheet is drawn in place.
    Surface(shape = BottomSheetDefaults.ExpandedShape, color = BottomSheetDefaults.ContainerColor, tonalElevation = BottomSheetDefaults.Elevation) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            BottomSheetDefaults.DragHandle()
            PhotoTextContent(RECEIPT, onCopy = {})
        }
    }
}

@PreviewLightDark
@Composable
private fun VideoMomentChipsPreview() = PreviewTheme {
    MomentChips(listOf(12_000L, 47_000L, 95_000L, 184_000L, 3_725_000L), active = 47_000L, onSeek = {})
}

@PreviewLightDark
@Composable
private fun FileInfoPeoplePreview() = PreviewTheme {
    FilePeople(listOf(Person(1, "Aarav", 412, null), Person(2, "Meera", 268, null), Person(3, "Priya", 57, null)), onOpen = {})
}
