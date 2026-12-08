package app.retriever.viewer

import android.app.Application
import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.db.SqlDriver
import app.retriever.core.CoreDispatchers
import app.retriever.core.DocKind
import app.retriever.core.Kind
import app.retriever.core.SourceFile
import app.retriever.core.Store
import app.retriever.core.Words
import app.retriever.nav.DocRoute
import app.retriever.testRetriever
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DocViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun processNowAsksForTheFileWakesTheReaderAndSaysSo() = runTest(dispatcher) {
        var driver: SqlDriver? = null
        val retriever = testRetriever(dispatchers = CoreDispatchers(dispatcher), wrapDriver = { it.also { d -> driver = d } })
        val vm = DocViewModel(DocRoute(0, "content://test/notes.txt", "notes.txt", "text/plain"), retriever, Store(driver!!))
        var woke = 0
        vm.indexNow = { woke++ }
        vm.processNow()
        assertEquals(Words.strings.filePrioritized, vm.messages.first())
        assertEquals(1, woke)
        vm.viewModelScope.cancel()
    }

    private fun pendingNotes(): DocViewModel {
        var driver: SqlDriver? = null
        val retriever = testRetriever(dispatchers = CoreDispatchers(dispatcher), wrapDriver = { it.also { d -> driver = d } })
        val store = Store(driver!!)
        val uri = "content://test/notes.md"
        store.upsertFiles(listOf(SourceFile(uri, "notes.md", "Docs", "text/markdown", Kind.DOC, 20, 1)))
        return DocViewModel(DocRoute(0, uri, "notes.md", "text/markdown", query = "rent"), retriever, store)
    }

    @Test fun aTextFileIsReadStraightFromItsBytesBeforeTheIndexReachesIt() = runTest(dispatcher) {
        val vm = pendingNotes()
        vm.readRaw = { "# Rent\n\nDue monthly" to false }
        val ui = vm.ui.first { it != DocUi.Loading }
        assertEquals(DocUi.Rich(DocKind.MARKDOWN, "# Rent\n\nDue monthly", truncated = false, query = "rent"), ui)
        vm.viewModelScope.cancel()
    }

    @Test fun aFileThatCantBeReadDirectlyFallsBackToTheIndex() = runTest(dispatcher) {
        val vm = pendingNotes()
        vm.readRaw = { error("no grant") }
        assertEquals(DocUi.NotReadYet, vm.ui.first { it != DocUi.Loading })
        vm.viewModelScope.cancel()
    }

    @Test fun anOfficeFileIsNeverReadAsText() = runTest(dispatcher) {
        var driver: SqlDriver? = null
        val retriever = testRetriever(dispatchers = CoreDispatchers(dispatcher), wrapDriver = { it.also { d -> driver = d } })
        val vm = DocViewModel(DocRoute(0, "content://test/deck.pptx", "deck.pptx", "application/octet-stream"), retriever, Store(driver!!))
        var asked = false
        vm.readRaw = {
            asked = true
            "PK" to false
        }
        assertTrue(vm.ui.first { it != DocUi.Loading } !is DocUi.Rich)
        assertEquals(false, asked)
        vm.viewModelScope.cancel()
    }
}
