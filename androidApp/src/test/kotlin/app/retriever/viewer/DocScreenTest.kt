package app.retriever.viewer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import app.retriever.ShotTheme
import app.retriever.core.ChunkText
import app.retriever.core.DocKind
import app.retriever.core.FileState
import app.retriever.core.Words
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class DocScreenTest {
    @get:Rule val rule = createComposeRule()

    private fun show(ui: DocUi) = rule.setContent { ShotTheme(false) { DocContent(ui, PaddingValues(), openWith = {}) } }

    private val chunks = (0..40).map { ChunkText(it, "p. ${it / 10 + 1}", "Paragraph number $it of the lease") } +
        ChunkText(41, "p. 5", "The deposit is refundable")
    private val read = FileState.INDEXED to chunks

    @Test fun loadsTheParagraphsAndOpensOnTheOneWithTheQuery() = runTest {
        val ui = loadDoc("deposit", "") { read } as DocUi.Text
        assertEquals(42, ui.paragraphs.size)
        assertEquals(41, ui.matchIndex)
    }

    @Test fun theMatchesAreFoundOffTheMainThread() = runTest {
        val main = Thread.currentThread()
        var readOn: Thread? = null
        val ui = docUi("deposit", "") {
            readOn = Thread.currentThread()
            read
        }.first()
        assertEquals(41, (ui as DocUi.Text).matchIndex)
        assertNotSame(main, readOn)
    }

    @Test fun theHitsLocatorNarrowsTheSearch() = runTest {
        assertEquals(20, (loadDoc("paragraph", "p. 3") { read } as DocUi.Text).matchIndex)
        assertEquals(0, (loadDoc("zzz", "") { read } as DocUi.Text).matchIndex)
    }

    @Test fun textScrollsToTheMatchedParagraphAndHighlightsIt() = runTest {
        show(loadDoc("deposit", "") { read })
        rule.onNodeWithText("The deposit is refundable").assertIsDisplayed()
        assertTrue(rule.onAllNodesWithTextCount("Paragraph number 0 of the lease") == 0)
    }

    @Test fun aFileWithNoChunksIsEmpty() = runTest {
        assertEquals(DocUi.Empty, loadDoc("a", "") { FileState.INDEXED to emptyList() })
        show(DocUi.Empty)
        rule.onNodeWithText("Retriever couldn't find text in this file").assertIsDisplayed()
        rule.onNodeWithText("Open in another app").assertIsDisplayed()
    }

    @Test fun aFileStillWaitingToBeReadSaysSoNotThatItCouldntBeRead() = runTest {
        assertEquals(DocUi.NotReadYet, loadDoc("a", "") { FileState.PENDING to emptyList() })
        show(DocUi.NotReadYet)
        rule.onNodeWithText("Retriever hasn't processed this yet").assertIsDisplayed()
        rule.onNodeWithText("Open in another app").assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithTextCount("Retriever couldn't find text in this file"))
    }

    @Test fun aFileStillWaitingOffersProcessNowFirst() {
        var asked = 0
        var opened = 0
        rule.setContent { ShotTheme(false) { DocContent(DocUi.NotReadYet, PaddingValues(), openWith = { opened++ }, onProcessNow = { asked++ }) } }
        rule.onNodeWithText("Process now").performClick()
        rule.onNodeWithText("Open in another app").performClick()
        assertEquals(1, asked)
        assertEquals(1, opened)
    }

    @Test fun aSkippedFileWithNoTextIsEmptyAndAMissingOneFailed() = runTest {
        assertEquals(DocUi.Empty, loadDoc("a", "") { FileState.SKIPPED to emptyList() })
        assertEquals(DocUi.Failed, loadDoc("a", "") { null })
    }

    @Test fun aFailingReadShowsTheTroubleState() = runTest {
        assertEquals(DocUi.Failed, loadDoc("a", "") { error("gone") })
        show(DocUi.Failed)
        rule.onNodeWithText("Couldn't open this file").assertIsDisplayed()
        rule.onNodeWithText("Open in another app").assertIsDisplayed()
    }

    @Test fun loadingShowsNoText() {
        show(DocUi.Loading)
        assertEquals(0, rule.onAllNodesWithTextCount("Couldn't open this file"))
    }

    @Test fun everyParagraphWithTheWordsIsAMatchAndStepsWrapRound() = runTest {
        val ui = loadDoc("paragraph", "") { read } as DocUi.Text
        assertEquals((0..40).toList(), ui.matches)
        assertEquals(1, stepMatch(ui.matches, 0, 1))
        assertEquals(0, stepMatch(ui.matches, 40, 1))
        assertEquals(40, stepMatch(ui.matches, 0, -1))
        assertEquals(emptyList<Int>(), (loadDoc("zzz", "") { read } as DocUi.Text).matches)
        assertEquals(null, stepMatch(emptyList(), 0, 1))
    }

    @Test fun theMatchBarStepsToTheNextMatch() = runTest {
        show(loadDoc("lease", "") { read })
        rule.onNodeWithText("Match 1 of 41").assertIsDisplayed()
        rule.onNodeWithContentDescription("Next match").performClick()
        rule.onNodeWithText("Match 2 of 41").assertIsDisplayed()
    }

    /** The reader as DocScreen lays it out, without the app's bar: its own actions, Find, and the document. */
    private fun showReader(ui: DocUi, copied: (String) -> Unit = {}) = rule.setContent {
        ShotTheme(false) {
            val reader = rememberDocReader("content://test/doc")
            Column {
                Row { DocActions(ui, reader, copied) }
                if (reader.finding) {
                    FindField(reader.draft, onChange = { reader.draft = it }, placeholder = Words.strings.searchInDoc, onClose = reader::toggleFind)
                }
                Box(Modifier.weight(1f)) { DocContent(ui, PaddingValues(), openWith = {}, rawMode = reader.rawMode, find = reader.find) }
            }
        }
    }

    private val markdown = """
        |# Lease notes
        |
        |The **deposit** is due in `June`.
        |
        |```kotlin
        |val rent = 1200
        |```
        |
        || Item | Cost |
        || --- | --- |
        || Rent | 1200 |
    """.trimMargin()

    @Test fun markdownShowsFormattedAndTheCodeButtonShowsItsSource() {
        showReader(DocUi.Rich(DocKind.MARKDOWN, markdown, truncated = false, query = ""))
        rule.onNodeWithText("Lease notes").assertIsDisplayed()
        rule.onNodeWithText("KOTLIN").assertIsDisplayed()
        rule.onNodeWithText("val rent = 1200").assertIsDisplayed()
        rule.onNodeWithText("Cost").assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithTextCount("# Lease notes"))

        rule.onNodeWithContentDescription("Raw source").performClick()
        rule.onNodeWithText("# Lease notes").assertIsDisplayed()
        rule.onNodeWithText("| Item | Cost |").assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithTextCount("KOTLIN"))

        rule.onNodeWithContentDescription("Formatted view").performClick()
        rule.onNodeWithText("Lease notes").assertIsDisplayed()
    }

    @Test fun aCsvFileIsATableAndFindStepsThroughItsRows() {
        val csv = "Fruit,Price\napple,1\npear,2\napple pie,5\n"
        showReader(DocUi.Rich(DocKind.CSV, csv, truncated = false, query = ""))
        rule.onNodeWithText("Fruit").assertIsDisplayed()
        rule.onNodeWithText("pear").assertIsDisplayed()
        rule.onNodeWithText("apple pie").assertIsDisplayed()

        rule.onNodeWithContentDescription("Find in document").performClick()
        rule.onNode(hasSetTextAction()).performTextInput("apple")
        rule.onNodeWithText("Match 1 of 2").assertIsDisplayed()
        rule.onNodeWithContentDescription("Next match").performClick()
        rule.onNodeWithText("Match 2 of 2").assertIsDisplayed()
        rule.onNodeWithContentDescription("Next match").performClick()
        rule.onNodeWithText("Match 1 of 2").assertIsDisplayed()
    }

    @Test fun jsonIsPrettyPrintedWithLineNumbers() {
        showReader(DocUi.Rich(DocKind.JSON, """{"name":"lease","rent":1200}""", truncated = false, query = ""))
        rule.onNodeWithText("  \"name\": \"lease\",").assertIsDisplayed()
        rule.onNodeWithText("  \"rent\": 1200").assertIsDisplayed()
        rule.onNodeWithText("3").assertIsDisplayed()

        rule.onNodeWithContentDescription("Raw source").performClick()
        rule.onNodeWithText("""{"name":"lease","rent":1200}""").assertIsDisplayed()
    }

    @Test fun aCutPreviewSaysSoAndCopyHandsOverTheText() {
        var copied: String? = null
        showReader(DocUi.Rich(DocKind.PLAIN, "Just some notes", truncated = true, query = "")) { copied = it }
        rule.onNodeWithText("Showing the start of a large file").assertIsDisplayed()
        rule.onNodeWithText("Just some notes").assertIsDisplayed()
        assertEquals(0, rule.onAllNodes(hasContentDescription("Raw source")).fetchSemanticsNodes().size)
        rule.onNodeWithContentDescription("Copy text").performClick()
        assertEquals("Just some notes", copied)
    }

    @Test fun findWorksInIndexedTextToo() {
        showReader(DocUi.Text(listOf("Rent is due", "The deposit", "Deposit returned"), 0, ""))
        rule.onNodeWithContentDescription("Find in document").performClick()
        rule.onNode(hasSetTextAction()).performTextInput("deposit")
        rule.onNodeWithText("Match 1 of 2").assertIsDisplayed()
        rule.onNodeWithContentDescription("Clear search").performClick()
        assertEquals(0, rule.onAllNodesWithTextCount("Match 1 of 2"))
    }

    @Test fun anOfficeFilesLocatorsBecomeSectionHeadings() = runTest {
        val slides = FileState.INDEXED to listOf(ChunkText(0, "slide 1", "Welcome"), ChunkText(1, "slide 1", "Agenda"), ChunkText(2, "slide 2", "Budget"))
        val ui = loadDoc("", "", DocKind.OFFICE) { slides } as DocUi.Text
        assertEquals(listOf("slide 1", "slide 1", "slide 2"), ui.sections)
        show(ui)
        rule.onNodeWithText("Slide 1").assertIsDisplayed()
        rule.onNodeWithText("Slide 2").assertIsDisplayed()
        rule.onNodeWithText("Agenda").assertIsDisplayed()
    }

    @Test fun markdownTheFileCouldntBeReadForIsFormattedFromItsIndexedText() = runTest {
        val ui = loadDoc("", "", DocKind.MARKDOWN) { FileState.INDEXED to listOf(ChunkText(0, "", "# Notes"), ChunkText(1, "", "Body")) }
        assertEquals(DocUi.Rich(DocKind.MARKDOWN, "# Notes\n\nBody", truncated = false, query = ""), ui)
        assertEquals(DocUi.NotReadYet, loadDoc("", "", DocKind.MARKDOWN) { FileState.PENDING to emptyList() })
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTextCount(text: String) =
        onAllNodesWithText(text).fetchSemanticsNodes().size
}
