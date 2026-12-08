package app.retriever.browse

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.retriever.core.CoreDispatchers
import app.retriever.core.FACE_DIMS
import app.retriever.core.FaceBox
import app.retriever.core.FaceReader
import app.retriever.core.FileState
import app.retriever.core.FoundFace
import app.retriever.core.Kind
import app.retriever.core.Store
import app.retriever.duplicates.retrieverOver
import app.retriever.nav.BrowseRoute
import app.retriever.starred.Starring
import app.retriever.testFile
import app.retriever.testRetriever
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class BrowseViewModelTest {
    @Before fun setUp() = Dispatchers.setMain(StandardTestDispatcher())

    @After fun tearDown() = Dispatchers.resetMain()

    private fun args(kind: String? = "PDF", sort: String = "NEWEST", starredOnly: Boolean = false) =
        BrowseRoute(kind = kind, sort = sort, title = "PDFs", starredOnly = starredOnly)

    private val files = listOf(testFile("b.pdf", Kind.PDF), testFile("a.pdf", Kind.PDF), testFile("c.jpg", Kind.PHOTO))

    @Test fun scrollingPausesReadingUntilTheGestureEnds() = runTest {
        var reads = 0
        val r = testRetriever(files, ramGb = 3.0, extract = {
            reads++
            emptyList()
        }, dispatchers = CoreDispatchers(StandardTestDispatcher(testScheduler)))
        val vm = BrowseViewModel(r, SavedStateHandle(), args())
        vm.setScrolling(true)
        val batch = launch { r.indexBatch(1.minutes) }
        runCurrent()
        assertFalse(batch.isCompleted)
        assertEquals(0, reads)
        vm.setScrolling(false)
        advanceUntilIdle()
        assertTrue(batch.isCompleted)
        assertTrue(reads > 0)
    }

    @Test fun leavingBrowseReleasesItsScrollGate() = runTest {
        val r = testRetriever(files, ramGb = 3.0, dispatchers = CoreDispatchers(StandardTestDispatcher(testScheduler)))
        val vm = BrowseViewModel(r, SavedStateHandle(), args())
        val store = ViewModelStore().apply { put("browse", vm) }
        vm.setScrolling(true)
        val batch = launch { r.indexBatch(1.minutes) }
        runCurrent()
        assertFalse(batch.isCompleted)
        store.clear()
        advanceUntilIdle()
        assertTrue(batch.isCompleted)
    }

    @Test fun loadsTheRouteFromTheSavedStateOnCreation() = runTest {
        val retriever = testRetriever(files).also { it.indexBatch(1.minutes) }
        val vm = BrowseViewModel(retriever, SavedStateHandle(), args())
        assertTrue(vm.uiState.value.loading)
        val loaded = vm.uiState.first { it.files.isNotEmpty() }
        assertEquals(BrowseRoute(kind = "PDF", title = "PDFs"), vm.route)
        assertEquals(setOf("a.pdf", "b.pdf"), loaded.files.map { it.file.name }.toSet())
        assertFalse(loaded.loading)
        assertTrue(loaded.exhausted)
    }

    @Test fun sortSurvivesRecreationAndRestartsPaging() = runTest {
        val retriever = testRetriever(files).also { it.indexBatch(1.minutes) }
        val saved = SavedStateHandle()
        val first = BrowseViewModel(retriever, saved, args())
        first.uiState.first { it.files.isNotEmpty() }
        first.setSort("NAME")
        assertEquals(listOf("a.pdf", "b.pdf"), first.uiState.first { it.files.size == 2 && it.files[0].file.name == "a.pdf" }.files.map { it.file.name })

        // A rotation or process death builds a new ViewModel over the same handle.
        val second = BrowseViewModel(retriever, saved, args())
        assertEquals("NAME", second.uiState.value.sort)
        assertEquals(listOf("a.pdf", "b.pdf"), second.uiState.first { it.files.isNotEmpty() }.files.map { it.file.name })
    }

    @Test fun aDeleteRefreshesTheLoadedRowsInPlace() = runTest {
        val many = List(250) { testFile("p$it.pdf", Kind.PDF).copy(modifiedAt = 1_000L - it) }
        val retriever = testRetriever(many).also { it.indexBatch(1.minutes) }
        val vm = BrowseViewModel(retriever, SavedStateHandle(), args())
        vm.uiState.first { it.files.size == 200 }
        vm.loadMore()
        vm.uiState.first { it.files.size == 250 }

        val seen = mutableListOf<Int>()
        val watch = backgroundScope.launch { vm.uiState.collect { seen += it.files.size } }
        retriever.deletedFiles(listOf("content://test/p3.pdf"))
        val after = vm.uiState.first { it.files.size == 249 }
        watch.cancel()
        assertTrue("the list never empties: $seen", seen.none { it == 0 })
        assertFalse(after.files.any { it.file.name == "p3.pdf" })
        assertTrue(after.exhausted)
    }

    @Test fun monthRunsSplitADateOrderedGrid() {
        val day = 86_400_000L
        fun at(name: String, t: Long) = Store.StoredFile(1L + name.hashCode(), testFile(name, Kind.PHOTO).copy(modifiedAt = t), 0, FileState.INDEXED, true)
        val oct = java.time.ZonedDateTime.of(2026, 10, 15, 12, 0, 0, 0, java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val files = listOf(at("a", oct), at("b", oct - day), at("c", oct - 30 * day))
        assertEquals(listOf(null to files), monthRuns(files, null))
        assertEquals(listOf(listOf("a", "b"), listOf("c")), monthRuns(files) { it.file.modifiedAt }.map { (_, run) -> run.map { it.file.name } })
    }

    @Test fun failedPageShowsTheErrorAndRetryResumesPaging() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val retriever = retrieverOver(driver = driver, files = files).also { it.indexBatch(1.minutes) }
        driver.execute(null, "ALTER TABLE files RENAME TO files_away", 0)
        val vm = BrowseViewModel(retriever, SavedStateHandle(), args())

        val failed = vm.uiState.first { it.error != null }
        assertEquals("Couldn't load these files.", failed.error)
        assertTrue(failed.files.isEmpty())
        assertFalse(failed.loading)

        driver.execute(null, "ALTER TABLE files_away RENAME TO files", 0)
        vm.retry()
        val recovered = vm.uiState.first { it.files.isNotEmpty() }
        assertNull(recovered.error)
        assertEquals(setOf("a.pdf", "b.pdf"), recovered.files.map { it.file.name }.toSet())
    }

    @Test fun starredListFiltersInTheViewModel() = runTest {
        val retriever = testRetriever(files).also { it.indexBatch(1.minutes) }
        retriever.setStarred("content://test/a.pdf", true)
        retriever.setStarred("content://test/b.pdf", true)
        val vm = BrowseViewModel(retriever, SavedStateHandle(), args(kind = null, starredOnly = true))
        assertEquals(setOf("a.pdf", "b.pdf"), vm.uiState.first { it.files.size == 2 }.files.map { it.file.name }.toSet())

        vm.stars.set("content://test/a.pdf", false)
        assertEquals(listOf("b.pdf"), vm.uiState.first { it.files.size == 1 }.files.map { it.file.name })
    }

    @Test fun starToggleFailureLandsInState() = runTest {
        val stars = Starring(MutableStateFlow(emptySet()), { _, _ -> error("disk full") }, backgroundScope)
        stars.set("content://test/a.pdf", true)
        assertTrue(stars.failed.first { it })
        stars.failureShown()
        assertFalse(stars.failed.value)
    }

    @Test fun aYearCardListsOnlyThePhotosAndVideosOfItsDay() = runTest {
        val day = 86_400_000L
        val start = 1_000 * day
        fun at(name: String, kind: Kind, t: Long) = testFile(name, kind).copy(modifiedAt = t, takenAt = t)
        val retriever = testRetriever(
            listOf(
                at("late.jpg", Kind.PHOTO, start + day - 1),
                at("clip.mp4", Kind.VIDEO, start + 5),
                at("early.jpg", Kind.PHOTO, start),
                at("before.jpg", Kind.PHOTO, start - 1),
                at("after.jpg", Kind.PHOTO, start + day),
                at("shot.png", Kind.SCREENSHOT, start + 10),
                testFile("noDate.jpg", Kind.PHOTO).copy(modifiedAt = start + 20),
            ),
        ).also { it.indexBatch(1.minutes) }
        val route = BrowseRoute(title = "17 October 2023", takenFrom = start, takenTo = start + day - 1)
        val vm = BrowseViewModel(retriever, SavedStateHandle(), route)
        val loaded = vm.uiState.first { it.files.isNotEmpty() }
        assertEquals(listOf("early.jpg", "clip.mp4", "late.jpg"), loaded.files.map { it.file.name })
        assertTrue(loaded.exhausted)
        assertEquals("17 October 2023", browseTitle(vm.route, loaded.sort, allFiles = true))
    }

    @Test fun aPersonListsTheirPhotosAndLetsOneGo() = runTest {
        val photos = (1..3).map { testFile("p$it.jpg", Kind.PHOTO).copy(modifiedAt = it.toLong()) }
        val face = FloatArray(FACE_DIMS).also { it[0] = 12f }
        val reader = object : FaceReader {
            override suspend fun faces(uri: String) = listOf(FoundFace(FaceBox(0f, 0f, 0.5f, 0.5f), face))
        }
        val retriever = testRetriever(photos, faceReader = reader)
        retriever.updatePrefs { it.copy(recognizePeople = true) }
        retriever.uiVisible = true
        repeat(2) { retriever.indexBatch(1.minutes) }
        val asha = retriever.peopleNow().single()
        val vm = BrowseViewModel(retriever, SavedStateHandle(), BrowseRoute(title = "Add a name", person = asha.id))
        val loaded = vm.uiState.first { it.files.size == 3 }
        assertEquals(listOf("p3.jpg", "p2.jpg", "p1.jpg"), loaded.files.map { it.file.name })

        vm.notThisPerson(loaded.files.first())
        assertEquals(listOf("p2.jpg", "p1.jpg"), vm.uiState.first { it.files.size == 2 }.files.map { it.file.name })
        vm.rename("Asha")
        assertEquals("Asha", retriever.people().first { p -> p.any { it.name != null } }.single().name)
    }

    private fun inFolder(name: String, kind: Kind, folder: String = "Mixed") = testFile(name, kind).copy(uri = "content://test/$folder/$name", folder = folder)

    private fun folderRoute(folder: String = "Mixed") = BrowseRoute(title = folder, folder = folder)

    @Test fun aMixedFolderNarrowsToOneKindAndKeepsIt() = runTest {
        val retriever = testRetriever(
            listOf(inFolder("a.jpg", Kind.PHOTO), inFolder("b.pdf", Kind.PDF), inFolder("c.pdf", Kind.PDF), inFolder("d.jpg", Kind.PHOTO, "Mixed/Sub")),
        ).also { it.indexBatch(1.minutes) }
        val saved = SavedStateHandle()
        val vm = BrowseViewModel(retriever, saved, folderRoute())
        assertEquals(setOf(Kind.PHOTO, Kind.PDF), vm.folderKinds.first { it.isNotEmpty() })
        assertEquals(setOf("a.jpg", "b.pdf", "c.pdf"), vm.uiState.first { it.files.size == 3 }.files.map { it.file.name }.toSet())
        val sub = vm.subfolders.first { it != null }!!.single()
        assertEquals("Mixed/Sub" to 1L, sub.path to sub.files)

        vm.setKindFilter(Kind.PDF)
        val pdfs = vm.uiState.first { it.kindFilter == Kind.PDF && !it.loading && it.files.isNotEmpty() }
        assertEquals(setOf("b.pdf", "c.pdf"), pdfs.files.map { it.file.name }.toSet())

        val again = BrowseViewModel(retriever, saved, folderRoute())
        assertEquals(Kind.PDF, again.uiState.value.kindFilter)
        again.setKindFilter(null)
        assertEquals(3, again.uiState.first { it.kindFilter == null && it.files.size == 3 }.files.size)
    }

    @Test fun aFolderOfPicturesOpensAsAGridUntilListIsPicked() = runTest {
        val retriever = testRetriever(List(4) { inFolder("p$it.jpg", Kind.PHOTO, "Camera") } + inFolder("notes.pdf", Kind.PDF, "Camera"))
            .also { it.indexBatch(1.minutes) }
        val saved = SavedStateHandle()
        val vm = BrowseViewModel(retriever, saved, folderRoute("Camera"))
        vm.uiState.first { it.files.size == 5 }
        assertTrue(vm.showGrid.first { it })
        assertNull(vm.viewMode.value)

        vm.toggleViewMode()
        assertFalse(vm.showGrid.first { !it })
        assertEquals(ViewMode.LIST, vm.viewMode.value)
        assertEquals(ViewMode.LIST, BrowseViewModel(retriever, saved, folderRoute("Camera")).viewMode.value)
    }

    @Test fun autoGridNeedsMostlyPictures() {
        fun stored(kind: Kind, i: Int) = Store.StoredFile(i.toLong(), testFile("f$i", kind), 0, FileState.INDEXED, true)
        val sevenOfTen = List(7) { stored(Kind.PHOTO, it) } + List(3) { stored(Kind.PDF, 10 + it) }
        assertTrue(autoGrid(sevenOfTen, emptySet()))
        assertFalse(autoGrid(sevenOfTen.drop(1), emptySet()))
        assertTrue(autoGrid(emptyList(), setOf(Kind.PHOTO, Kind.VIDEO)))
        assertFalse(autoGrid(emptyList(), setOf(Kind.PHOTO, Kind.DOC)))
        assertFalse(autoGrid(emptyList(), emptySet()))
    }

    @Test fun aFolderOfDocumentsIsAList() = runTest {
        val retriever = testRetriever(listOf(inFolder("a.pdf", Kind.PDF), inFolder("b.jpg", Kind.PHOTO))).also { it.indexBatch(1.minutes) }
        val vm = BrowseViewModel(retriever, SavedStateHandle(), folderRoute())
        val seen = mutableListOf<Boolean>()
        val watch = backgroundScope.launch { vm.showGrid.collect { seen += it } }
        vm.uiState.first { it.files.size == 2 }
        advanceUntilIdle()
        watch.cancel()
        assertTrue("never a grid: $seen", seen.none { it })
    }

    @Test fun selectAllPicksEveryLoadedFile() = runTest {
        val retriever = testRetriever(files).also { it.indexBatch(1.minutes) }
        val vm = BrowseViewModel(retriever, SavedStateHandle(), args())
        val uris = vm.uiState.first { it.files.size == 2 }.files.map { it.file.uri }
        vm.selection.start(uris.first())
        vm.selection.selectAll(uris)
        assertEquals(uris.toSet(), vm.selection.picked.value)
        vm.selection.start()
        assertEquals(emptySet<String>(), vm.selection.picked.value)
    }

    @Test fun prioritizingAFolderSaysSo() = runTest {
        val retriever = testRetriever(listOf(inFolder("a.pdf", Kind.PDF)))
        val vm = BrowseViewModel(retriever, SavedStateHandle(), folderRoute())
        var woken = 0
        vm.indexNow = { woken++ }
        vm.prioritize("Mixed")
        assertEquals("Processing this folder next", vm.notice.first { it != null })
        assertEquals(1, woken)
        vm.noticeShown()
        assertNull(vm.notice.value)
        assertNull(vm.failure.value)
    }
}
