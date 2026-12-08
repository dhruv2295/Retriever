package app.retriever.folders

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.retriever.core.FolderNode
import app.retriever.core.FolderSort
import app.retriever.core.Kind
import app.retriever.core.Language
import app.retriever.core.SourceFile
import app.retriever.core.Words
import app.retriever.duplicates.retrieverOver
import app.retriever.indexing.IndexService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
@Config(sdk = [35], application = Application::class)
class FoldersViewModelTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private fun file(name: String, folder: String) = SourceFile("content://test/$folder/$name", name, folder, "image/jpeg", Kind.PHOTO, 100, 1)

    private val files = listOf(file("a.jpg", "Pictures"), file("b.jpg", "Pictures"), file("c.jpg", "Download"))

    @Before fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
    }

    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun listsFoldersAndExcludingOneHidesItAtOnce() = runTest {
        val retriever = retrieverOver(files = files)
        retriever.indexBatch(1.minutes)
        val vm = FoldersViewModel(retriever, IndexService(app, retriever), SavedStateHandle())
        val loaded = vm.ui.first { !it.loading }
        assertEquals(mapOf("Pictures" to 2L, "Download" to 1L), loaded.folders.associate { it.path to it.files })

        vm.exclude("Pictures")
        val left = vm.ui.first { it.folders.size == 1 }
        assertEquals("Download", left.folders.single().path)
        assertEquals(FoldersUi(left.folders, loading = false), left)
    }

    @Test fun anExcludeFailureWithFoldersOnScreenSurfacesTheError() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val retriever = retrieverOver(driver, files)
        retriever.indexBatch(1.minutes)
        val vm = FoldersViewModel(retriever, IndexService(app, retriever), SavedStateHandle())
        vm.ui.first { !it.loading }
        driver.close()

        vm.exclude("Pictures")

        val failed = vm.ui.first { it.error != null }
        assertEquals("Couldn't stop searching that folder. Try again in a moment.", failed.error)
        assertEquals(2, failed.folders.size)
        assertEquals(false, failed.loadFailed)
        vm.errorShown()
        assertEquals(null, vm.ui.value.error)
    }

    @Test fun loadFailureEndsLoadingWithAMessage() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val retriever = retrieverOver(driver)
        driver.close()
        val vm = FoldersViewModel(retriever, IndexService(app, retriever), SavedStateHandle())
        val ui = vm.ui.first { !it.loading }
        assertNotNull(ui.error)
        assertTrue(ui.loadFailed)
        assertTrue(ui.folders.isEmpty())
    }

    @Test fun theSortIsKeptAndReordersTheFolders() = runTest {
        val more = files + listOf(file("d.jpg", "Archive"), file("e.jpg", "Archive"), file("f.jpg", "Archive"))
        val retriever = retrieverOver(files = more)
        retriever.indexBatch(1.minutes)
        val saved = SavedStateHandle()
        val vm = FoldersViewModel(retriever, IndexService(app, retriever), saved)
        assertEquals(FolderSort.SMART, vm.ui.first { !it.loading }.sort)

        vm.setSort(FolderSort.MOST_FILES)
        val byCount = vm.ui.first { it.sort == FolderSort.MOST_FILES && it.folders.firstOrNull()?.path == "Archive" }
        assertEquals(listOf("Archive", "Pictures", "Download"), byCount.folders.map { it.path })

        // A rotation or process death builds a new ViewModel over the same handle.
        val again = FoldersViewModel(retriever, IndexService(app, retriever), saved)
        assertEquals(FolderSort.MOST_FILES, again.ui.value.sort)
        assertEquals(listOf("Archive", "Pictures", "Download"), again.ui.first { !it.loading }.folders.map { it.path })
    }

    @Test fun aDeleteElsewhereReloadsTheFolders() = runTest {
        val retriever = retrieverOver(files = files)
        retriever.indexBatch(1.minutes)
        val vm = FoldersViewModel(retriever, IndexService(app, retriever), SavedStateHandle())
        assertEquals(3L, vm.ui.first { !it.loading }.folders.sumOf { it.files })

        // As a delete in a folder's own list does, with Folders still under it on the back stack.
        retriever.deletedFiles(listOf("content://test/Download/c.jpg"))
        assertEquals(listOf("Pictures"), vm.ui.first { it.folders.size == 1 }.folders.map { it.path })
    }

    @Test fun prioritizingAFolderSaysSoOnce() = runTest {
        val retriever = retrieverOver(files = files)
        val vm = FoldersViewModel(retriever, IndexService(app, retriever), SavedStateHandle())
        vm.prioritize("Pictures")
        assertEquals("Processing this folder next", vm.ui.first { it.notice != null }.notice)
        vm.noticeShown()
        assertNull(vm.ui.value.notice)
    }

    @Test fun anAppsMediaIsCalledByTheNameCoreGaveItAndTheTopLevelInTheReadersLanguage() {
        val media = FolderNode("Android/media/com.whatsapp/WhatsApp/Media", "WhatsApp", 4, subtitlePath = "Android/media/com.whatsapp")
        val before = Words.language
        try {
            Words.language = Language.DE
            assertEquals("WhatsApp", media.label)
            assertEquals(Language.DE.strings.topLevel, FolderNode("", "", 1).label)
        } finally {
            Words.language = before
        }
    }

    @Test fun aRowSaysWhatIsUnderTheFolder() {
        assertEquals("2 folders · 5 files", folderSupporting(FolderNode("DCIM", "DCIM", 5, subfolderCount = 2)))
        assertTrue(folderSupporting(FolderNode("DCIM", "DCIM", 5, bytes = 2_000_000, latestModified = 1_760_000_000_000)).startsWith("5 files · 2"))
    }
}
