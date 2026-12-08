package app.retriever.files

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.retriever.ShotTheme
import app.retriever.core.Person
import app.retriever.core.Words
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class FilePeopleTest {
    @get:Rule val rule = createComposeRule()

    @Test fun thePeopleInAFileAreNamedAndOpenTheirPhotos() {
        val opened = mutableListOf<Long>()
        val people = listOf(Person(1, "Ana", 3, null), Person(2, null, 1, null))
        rule.setContent { ShotTheme(false) { FilePeople(people, onOpen = { opened += it.id }) } }
        rule.onNodeWithText("People in this photo").assertExists()
        rule.onNodeWithText(Words.ADD_A_NAME).assertExists()
        rule.onNodeWithText("Ana").performClick()
        assertEquals(listOf(1L), opened)
    }
}
