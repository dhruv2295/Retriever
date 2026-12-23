package app.retriever.viewer

import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import app.retriever.ShotTheme
import app.retriever.core.Kind
import app.retriever.core.SourceFile
import app.retriever.core.android.PictureWord
import app.retriever.nav.PhotoRoute
import app.retriever.ui.components.Thumbnails
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PhotoScreenTest {
    @get:Rule val rule = createComposeRule()

    private val files = (1..5).map { SourceFile("file:///missing/$it.jpg", "p$it.jpg", "DCIM", "image/jpeg", Kind.PHOTO, 1, 1) }
    private val trouble = rule.onAllNodesWithText("Couldn't show this photo")

    private fun show(start: Int, onDismiss: (() -> Unit)? = null, onTap: () -> Unit = {}): PagerState {
        lateinit var pager: PagerState
        rule.setContent {
            ShotTheme(false) {
                val items = files.map { PhotoItem(it.uri, it.name, it.mime) }
                pager = rememberPagerState(start) { items.size }
                PhotoPager(items, pager, onTap = onTap, onDismiss = onDismiss) {}
            }
        }
        return pager
    }

    @Test fun openingTheThirdOfFiveShowsPageThreeAndASwipeShowsPageFour() {
        val queue = ViewerQueue().apply { set(files) }
        val third = files[2]
        val route = PhotoRoute(third.uri, third.name, third.mime)
        val start = queue.itemsFor(route).indexOfFirst { it.uri == route.uri }
        val pager = show(start)
        rule.waitForIdle()
        assertEquals(2, pager.currentPage)
        rule.onRoot().performTouchInput { swipeLeft() }
        rule.waitForIdle()
        assertEquals(3, pager.currentPage)
    }

    @Test fun aMissingPhotoShowsTheTroubleState() {
        show(0)
        rule.waitUntil(5_000) { trouble.fetchSemanticsNodes().isNotEmpty() }
    }

    /** A page with no photo to zoom still takes the tap, so a hidden bar can come back there. */
    @Test fun aTapOnAPageThatFailedTogglesTheBar() {
        var taps = 0
        show(0) { taps++ }
        rule.waitUntil(5_000) { trouble.fetchSemanticsNodes().isNotEmpty() }
        rule.onRoot().performTouchInput { click(topCenter + Offset(0f, 10f)) }
        rule.waitForIdle()
        assertEquals(1, taps)
    }

    /** A photo whose thumbnail is in memory shows it while its tiles load; one opened without its list has none. */
    @Test fun aPictureInMemoryIsShownWhileThePhotoLoads() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val photo = SourceFile("content://photos.test/1.jpg", "1.jpg", "DCIM", "image/jpeg", Kind.PHOTO, 10, 1)
        shadowOf(app.contentResolver).registerInputStreamSupplier(photo.uri.toUri()) { ByteArrayInputStream(ByteArray(1)) }
        Thumbnails.load(app, photo, 384, "", Dispatchers.IO) { createBitmap(384, 288) }
        val queued = ViewerQueue().apply { set(listOf(photo)) }.itemsFor(PhotoRoute(photo.uri, photo.name, photo.mime)).single()
        assertEquals(384, photoSource(app, queued)?.preview?.width)
        assertNull(photoSource(app, PhotoItem(photo.uri, photo.name, photo.mime))?.preview)
    }

    @Test fun aLongPullDownClosesThePhotoAndAShortOneDoesNot() {
        var dismissed = 0
        show(0, onDismiss = { dismissed++ })
        rule.onRoot().performTouchInput { swipeDown(startY = centerY, endY = centerY + 30f) }
        rule.waitForIdle()
        assertEquals(0, dismissed)
        rule.onRoot().performTouchInput { swipeDown() }
        rule.waitForIdle()
        assertEquals(1, dismissed)
    }

    @Test fun aSidewaysSwipeTurnsThePageWithoutClosing() {
        var dismissed = 0
        val pager = show(0, onDismiss = { dismissed++ })
        rule.onRoot().performTouchInput { swipeLeft() }
        rule.waitForIdle()
        assertEquals(1, pager.currentPage)
        assertEquals(0, dismissed)
    }

    @Test fun aTapFindsItsWordAndCopiedWordsKeepTheirLines() {
        val words = wordsOf(
            listOf(
                listOf(PictureWord("Total", 0f, 0f, 0.4f, 0.1f), PictureWord("12.50", 0.5f, 0f, 0.9f, 0.1f)),
                listOf(PictureWord("Thanks", 0f, 0.2f, 0.5f, 0.3f)),
            ),
        )
        assertEquals("Total 12.50\nThanks", textOf(words, words.indices))
        val boxes = words.map { it.word.on(Rect(0f, 0f, 1000f, 1000f)) }
        assertEquals(1 to 0f, nearest(boxes, Offset(700f, 50f)))
        assertEquals(2, nearest(boxes, Offset(100f, 320f))?.first)
    }

    @Test fun noIndexMeansNoTextButton() = runBlocking {
        assertNull(photoText(null, files[0].uri))
    }

    @Test fun aRestoredScreenWithoutTheListShowsTheOpenedPhotoAlone() {
        val queue = ViewerQueue()
        val route = PhotoRoute("file:///missing/9.jpg", "x.jpg", "image/jpeg")
        assertEquals(listOf(PhotoItem(route.uri, route.name, route.mime)), queue.itemsFor(route))
    }

    /** Android restores the page swiped to, but the list lives in memory only: the photo alone has no page 3. */
    @Test fun thePageSwipedToIsKeptWithItsListAndForgottenWithoutIt() {
        val route = PhotoRoute(files[1].uri, files[1].name, files[1].mime)
        val queue = ViewerQueue().apply { set(files) }
        lateinit var pager: PagerState
        lateinit var current: PhotoItem
        val restore = StateRestorationTester(rule)
        restore.setContent {
            ShotTheme(false) {
                val items = remember { queue.itemsFor(route) }
                pager = rememberPhotoPager(items, route.uri)
                current = items[pager.currentPage]
                PhotoPager(items, pager, onTap = {}, onDismiss = null) {}
            }
        }
        rule.onRoot().performTouchInput { swipeLeft() }
        rule.waitForIdle()
        restore.emulateSavedInstanceStateRestore()
        assertEquals(files[2].uri, current.uri)
        queue.set(emptyList())
        restore.emulateSavedInstanceStateRestore()
        assertEquals(route.uri, current.uri)
        assertEquals(1, pager.pageCount)
    }
}
