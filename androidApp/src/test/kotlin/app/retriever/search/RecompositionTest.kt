package app.retriever.search

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import app.retriever.ShotTheme
import app.retriever.core.HomeFacts
import app.retriever.core.Kind
import app.retriever.core.ReadingProgress
import app.retriever.core.SearchEngine
import app.retriever.core.SourceFile
import app.retriever.home.HomeBody
import app.retriever.home.HomeUi
import app.retriever.missing
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Counts how often the result tiles run their bodies, through the compiler's own trace markers (the hook Layout Inspector
 * uses), so the tiles need no test code. A skipped tile runs nothing and counts nothing.
 */
@OptIn(InternalComposeTracingApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecompositionTest {
    @get:Rule val rule = createComposeRule()

    private val runs = mutableMapOf<String, Int>()

    private val tracer = object : CompositionTracer {
        override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) {
            val name = info.substringBefore(" (").substringAfterLast('.')
            if (name in setOf("ThumbCell", "FileRow", "HitMenu", "KindChip", "StarredSection")) runs.merge(name, 1, Int::plus)
        }

        override fun traceEventEnd() = Unit

        override fun isTraceInProgress() = true
    }

    @After fun untrace() = Composer.setTracer(null)

    private fun file(name: String, kind: Kind) =
        missing(SourceFile("demo:$name", name, "Documents", "application/octet-stream", kind, 1_200_000, 1_760_000_000_000))

    private fun hit(id: Long, file: SourceFile) = SearchEngine.Hit(file, id, 0, "", null, 1.0 / id)

    private val hits = listOf(
        hit(1, file("Bill.pdf", Kind.PDF)),
        hit(2, file("IMG_1.jpg", Kind.PHOTO)),
        hit(3, file("IMG_2.jpg", Kind.PHOTO)),
        hit(4, file("Notes.docx", Kind.DOC)),
    )

    private val ui = SearchUi(setUp = true).answered("bill", hits)
    private val home = HomeUi(libraryChosen = true, counts = mapOf(Kind.PDF to 1L, Kind.PHOTO to 2L, Kind.DOC to 1L), progress = ReadingProgress(read = 4))

    private fun show(): Pair<MutableState<SearchUi>, MutableState<HomeUi>> {
        val u = mutableStateOf(ui)
        val h = mutableStateOf(home)
        val actions = SearchActions()
        rule.setContent { ShotTheme(false, 1f) { SearchPane(u.value, h.value, actions) } }
        rule.waitForIdle()
        return u to h
    }

    private fun tileRuns() = runs.filterKeys { it != "HitMenu" && it != "KindChip" }.values.sum()

    @Test fun equalFilesInANewAnswerDoNotRecomposeTiles() {
        Composer.setTracer(tracer)
        val (u, _) = show()
        assertTrue("tiles never composed: $runs", tileRuns() >= hits.size)
        runs.clear()
        // A changed parent state must recompose, while each copied file and hit still compares equal.
        u.value = ui.answered("bill", hits.map { it.copy(file = it.file.copy()) }).copy(answer = ui.answer + 1)
        rule.waitForIdle()
        assertEquals("equal files recomposed: $runs", 0, tileRuns())
    }

    @Test fun countsAndHomeChangesLeaveTheTilesAlone() {
        Composer.setTracer(tracer)
        val (_, h) = show()
        assertTrue("tiles never composed: $runs", tileRuns() >= hits.size)
        runs.clear()
        h.value = home.copy(counts = mapOf(Kind.PDF to 2L, Kind.PHOTO to 3L, Kind.DOC to 1L), progress = ReadingProgress(read = 6, scheduled = 9))
        rule.waitForIdle()
        assertEquals("tiles recomposed on a count change: $runs", emptyMap<String, Int>(), runs)
    }

    /** Each keystroke brings several answers; the chips change only with the filters. */
    @Test fun typingLeavesTheKindChipsAlone() {
        Composer.setTracer(tracer)
        val (u, _) = show()
        assertTrue("chips never composed: $runs", (runs["KindChip"] ?: 0) >= 4)
        runs.clear()
        u.value = u.value.copy(query = "bills", searching = true)
        rule.waitForIdle()
        assertEquals("chips recomposed on a keystroke: $runs", null, runs["KindChip"])
    }

    /** Home's counts move with every file read; its starred tiles show none of them. */
    @Test fun countsLeaveHomesStarredTilesAlone() {
        Composer.setTracer(tracer)
        val facts = HomeFacts(
            newMedia = emptyList(),
            newShots = emptyList(),
            newDocs = emptyList(),
            starred = hits.map { it.file },
            starredCount = hits.size.toLong(),
            folders = 0,
            largeCount = 0,
            largeBytes = 0,
        )
        val h = mutableStateOf(home.copy(home = facts, showOnThisDay = false))
        val actions = SearchActions()
        rule.setContent {
            ShotTheme(false, 1f) { HomeBody(h.value, false, actions, rememberLazyStaggeredGridState(), PaddingValues()) }
        }
        rule.waitForIdle()
        assertEquals("starred never composed: $runs", 1, runs["StarredSection"])
        runs.clear()
        h.value = h.value.copy(counts = mapOf(Kind.PDF to 2L, Kind.PHOTO to 3L, Kind.DOC to 1L), progress = ReadingProgress(read = 6, scheduled = 9))
        rule.waitForIdle()
        assertEquals("starred recomposed on a count change: $runs", null, runs["StarredSection"])
    }

    @Test fun starringOneFileRecomposesOnlyThatFile() {
        Composer.setTracer(tracer)
        val (u, _) = show()
        rule.onNodeWithText("Notes.docx", substring = true).performTouchInput { longClick() }
        rule.onNodeWithText("Add to Starred").assertExists()
        runs.clear()
        u.value = u.value.copy(starredUris = setOf("demo:Notes.docx"))
        rule.waitForIdle()
        // The open menu follows the star, and so do that file's screen reader actions; no other file's tile runs again.
        rule.onNodeWithText("Remove from Starred").assertExists()
        assertEquals("tiles recomposed on a star: $runs", mapOf("HitMenu" to 1, "FileRow" to 1), runs)
    }
}
