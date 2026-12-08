package app.retriever.viewer

import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.retriever.ShotTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class MomentChipsTest {
    @get:Rule val rule = createComposeRule()

    private val moments = listOf(12_000L, 42_000L, 95_000L)

    @Test fun theMomentPlayingNowIsTheNearestOne() {
        assertEquals(12_000L, nearestMoment(moments, 0))
        assertEquals(42_000L, nearestMoment(moments, 50_000))
        assertEquals(95_000L, nearestMoment(moments, 600_000))
        assertNull(nearestMoment(emptyList(), 1_000))
    }

    @Test fun aTapOnAMomentPlaysFromThere() {
        var sought: Long? = null
        rule.setContent { ShotTheme(true) { MomentChips(moments, active = 12_000L) { sought = it } } }
        rule.onNodeWithText("Matching moments").assertExists()
        rule.onNodeWithText("0:12").assertIsSelected()
        rule.onNodeWithText("1:35").performClick()
        assertEquals(95_000L, sought)
    }
}
