// Pinch, double-tap zoom, fling and 50 MP tiling come from saket/telephoto (Apache-2.0): Modifier.zoomable and SubSamplingImage, fed by SubSamplingImageSource.contentUriOrNull. Paging is foundation's HorizontalPager.

package app.retriever.viewer

import android.content.Context
import android.util.Size
import android.view.WindowInsetsController
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.SnapSpec
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDp
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import app.retriever.R
import app.retriever.core.Extractor
import app.retriever.core.Retriever
import app.retriever.core.Words
import app.retriever.core.android.AndroidExtractor
import app.retriever.core.android.PictureWord
import app.retriever.core.motion.MascotMood
import app.retriever.nav.PhotoRoute
import app.retriever.starred.StarFailureEffect
import app.retriever.starred.StarHolder
import app.retriever.ui.RetrieverTheme
import app.retriever.ui.components.EmptyState
import app.retriever.ui.components.PhotoMorph
import app.retriever.ui.components.Thumbnails
import app.retriever.ui.components.photoMorph
import app.retriever.ui.components.rememberPhotoKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.saket.telephoto.ExperimentalTelephotoApi
import me.saket.telephoto.subsamplingimage.SubSamplingImage
import me.saket.telephoto.subsamplingimage.SubSamplingImageErrorReporter
import me.saket.telephoto.subsamplingimage.SubSamplingImageSource
import me.saket.telephoto.subsamplingimage.rememberSubSamplingImageState
import me.saket.telephoto.zoomable.Viewport
import me.saket.telephoto.zoomable.ZoomSpec
import me.saket.telephoto.zoomable.ZoomableState
import me.saket.telephoto.zoomable.rememberZoomableState
import me.saket.telephoto.zoomable.spatial.CoordinateSpace
import me.saket.telephoto.zoomable.zoomable
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.mp.KoinPlatform
import java.io.IOException
import kotlin.math.hypot

/** How far a photo at its fit is pulled down before letting go closes the viewer. */
private val DISMISS_PULL = 120.dp

/** A photo zoomed past this is panned by a drag, not pulled away. */
private const val ZOOMED_IN = 1.02f

/** The text read from the photo at [uri]; null when none was, or the index can't say. */
internal suspend fun photoText(retriever: Retriever?, uri: String): String? = try {
    retriever?.fileTextByUri(uri)?.takeIf { it.isNotBlank() }
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

/**
 * The pager over [items], opened at [uri]. The page swiped to is saved but the list is not, so the list is part of the
 * saved page's key: a restore without that list opens at [uri] instead of at a page of another list.
 */
@Composable
internal fun rememberPhotoPager(items: List<PhotoItem>, uri: String): PagerState {
    val list = remember(items) { items.map { it.uri } }
    return key(list) { rememberPagerState(list.indexOf(uri).coerceAtLeast(0)) { list.size } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhotoScreen(
    route: PhotoRoute,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    morph: PhotoMorph? = null,
    queue: ViewerQueue = koinInject(),
    onFindSimilar: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val stars = koinViewModel<StarHolder>().stars
    val snackbar = remember { SnackbarHostState() }
    StarFailureEffect(stars, snackbar)
    val items = remember(route.uri) { queue.itemsFor(route) }
    val pager = rememberPhotoPager(items, route.uri)
    val current = items[pager.currentPage]
    val settledId = "photo:${route.origin}:${items[pager.settledPage].uri}"
    LaunchedEffect(settledId) { morph?.page(route.toString(), settledId) }
    // The key moves only when a swipe settles, long after its first frame, so the morph is already off by then.
    LaunchedEffect(pager) {
        snapshotFlow { pager.isScrollInProgress }.first { it }
        morph?.swiping()
    }
    DisposableEffect(morph) { onDispose { morph?.closed(route.toString()) } }
    // A tap hides the bar and the system bars, so the photo has the whole screen.
    var chrome by rememberSaveable { mutableStateOf(true) }
    ImmersiveBars(chrome)
    // Koin may be absent in a bare UI test: no text then.
    val retriever = remember { KoinPlatform.getKoinOrNull()?.getOrNull<Retriever>() }
    val reader = remember { KoinPlatform.getKoinOrNull()?.getOrNull<Extractor>() as? AndroidExtractor }
    val ocrText by produceState<String?>(null, current.uri) { value = photoText(retriever, current.uri) }
    var textShown by rememberSaveable(current.uri) { mutableStateOf(false) }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    // Where the words sit, read again from the photo while they are shown: the index keeps only the words.
    val shownText by produceState<ShownText?>(null, current.uri, textShown) {
        value = null
        if (textShown) {
            val uri = current.uri
            value = ShownText(uri, photoLines(reader, uri)) { scope.launch { copyText(clipboard, Words.strings.textInPhoto, it, snackbar) } }
        }
    }
    RetrieverTheme(dark = true) {
        Scaffold(
            modifier = modifier,
            // The content runs edge to edge; a snackbar still sits above the navigation bar.
            snackbarHost = { SnackbarHost(snackbar, Modifier.navigationBarsPadding()) },
            contentWindowInsets = WindowInsets(0),
        ) { padding ->
            Box(Modifier.padding(padding)) {
                PhotoPager(
                    items,
                    pager,
                    morph = morph,
                    origin = route.origin,
                    onTap = { chrome = !chrome },
                    onDismiss = onBack,
                    text = shownText,
                ) { Opener.view(context, it.uri, it.mime) }
                AnimatedVisibility(chrome, enter = fadeIn(), exit = fadeOut()) {
                    // Light content on a dark scrim, so the bar reads over any photo in either theme.
                    ViewerTopBar(
                        current.name,
                        current.uri,
                        stars,
                        onBack,
                        subtitle = positionLabel(pager.currentPage, items.size),
                        colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Black.copy(alpha = 0.5f)),
                        similar = onFindSimilar?.let { find -> { find(current.uri) } },
                        extraActions = {
                            if (!ocrText.isNullOrBlank()) {
                                IconToggleButton(checked = textShown, onCheckedChange = { textShown = it }) {
                                    Icon(painterResource(R.drawable.ic_text_fields), contentDescription = Words.strings.textInPhoto)
                                }
                            }
                        },
                    )
                }
            }
        }
    }
}

/** The words in the photo at [uri], line by line, and where they sit; none without a reader or when they can't be read. */
private suspend fun photoLines(reader: AndroidExtractor?, uri: String): List<List<PictureWord>> = try {
    withContext(Dispatchers.IO) { reader?.textLines(uri) }.orEmpty()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    emptyList()
}

/** The words over the photo at [uri], line by line, and what copying some of them does. */
internal class ShownText(val uri: String, val lines: List<List<PictureWord>>, val onCopy: (String) -> Unit)

/** A word shown over a photo, and which line it is on. */
internal class LineWord(val word: PictureWord, val line: Int)

/** [lines]' words in reading order. */
internal fun wordsOf(lines: List<List<PictureWord>>) = lines.flatMapIndexed { i, line -> line.map { LineWord(it, i) } }

/** The words in [range] as they read: a space between words on a line, a line break between lines. */
internal fun textOf(words: List<LineWord>, range: IntRange) = buildString {
    for (i in range) {
        if (i > range.first) append(if (words[i].line == words[i - 1].line) ' ' else '\n')
        append(words[i].word.text)
    }
}

/** The box nearest [point], and how far [point] is from it (0 inside it); null with no boxes. */
internal fun nearest(boxes: List<Rect>, point: Offset): Pair<Int, Float>? = boxes.indices.map { i ->
    val r = boxes[i]
    i to hypot(maxOf(r.left - point.x, 0f, point.x - r.right), maxOf(r.top - point.y, 0f, point.y - r.bottom))
}.minByOrNull { it.second }

/** This word's box on screen, the photo being shown in [bounds]. */
internal fun PictureWord.on(bounds: Rect) =
    Rect(bounds.left + left * bounds.width, bounds.top + top * bounds.height, bounds.left + right * bounds.width, bounds.top + bottom * bounds.height)

/** The smallest box holding [boxes] from [range]. */
private fun span(boxes: List<Rect>, range: IntRange) = range.map { boxes[it] }.reduce { a, b ->
    Rect(minOf(a.left, b.left), minOf(a.top, b.top), maxOf(a.right, b.right), maxOf(a.bottom, b.bottom))
}

/**
 * The photo dimmed with each line of its words lit, so the person sees what can be selected. A tap or a long-press on a
 * word selects it, the handles stretch the selection word by word, and the system's own menu copies it.
 */
@OptIn(ExperimentalTelephotoApi::class)
@Composable
private fun PhotoTextLayer(text: ShownText, zoom: ZoomableState) {
    val words = remember(text) { wordsOf(text.lines) }
    val lines = remember(words) { words.indices.groupBy { words[it].line }.values.map { it.first()..it.last() } }
    // Read while drawing or touched, so a pinch or a pan moves the words without recomposing them.
    val boxes = {
        val photo = with(zoom.coordinateSystem) { contentBounds(clipToViewport = false).rectIn(CoordinateSpace.Viewport) }
        words.map { it.word.on(photo) }
    }
    var selection by remember(text) { mutableStateOf<IntRange?>(null) }
    var dragging by remember { mutableStateOf(false) }
    val shown = remember { Animatable(0f) }
    LaunchedEffect(Unit) { shown.animateTo(1f) }
    val colors = LocalTextSelectionColors.current
    val haptics = LocalHapticFeedback.current
    val toolbar = LocalTextToolbar.current
    val (edge, knob, reach) = with(LocalDensity.current) { Triple(1.5.dp.toPx(), 10.dp.toPx(), 24.dp.toPx()) }
    // The handles hang below the selection's first and last words.
    fun handles(b: List<Rect>, sel: IntRange) = Offset(b[sel.first].left, b[sel.first].bottom + knob) to Offset(b[sel.last].right, b[sel.last].bottom + knob)
    var place by remember { mutableStateOf<LayoutCoordinates?>(null) }
    LaunchedEffect(selection, dragging) {
        val sel = selection
        val at = place
        if (sel == null || dragging || at == null || !at.isAttached) {
            toolbar.hide()
        } else {
            toolbar.showMenu(
                span(boxes(), sel).translate(at.localToRoot(Offset.Zero)),
                onCopyRequested = {
                    text.onCopy(textOf(words, sel))
                    selection = null
                },
                onSelectAllRequested = { selection = words.indices },
            )
        }
    }
    DisposableEffect(toolbar) { onDispose { toolbar.hide() } }
    Canvas(
        Modifier
            .fillMaxSize()
            .onGloballyPositioned { place = it }
            .semantics { contentDescription = textOf(words, words.indices) }
            .pointerInput(words) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val b = boxes()
                    val sel = selection
                    // Grabbing a handle: the selection's other end stays put.
                    val fixed = sel?.let {
                        val (start, end) = handles(b, it)
                        when {
                            (down.position - end).getDistance() <= reach -> it.first
                            (down.position - start).getDistance() <= reach -> it.last
                            else -> null
                        }
                    }
                    if (fixed != null) {
                        down.consume()
                        dragging = true
                        drag(down.id) { change ->
                            change.consume()
                            val i = nearest(boxes(), change.position)?.first ?: return@drag
                            val next = minOf(fixed, i)..maxOf(fixed, i)
                            if (next != selection) {
                                selection = next
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        }
                        dragging = false
                        return@awaitEachGesture
                    }
                    var released = false
                    val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) { waitForUpOrCancellation().also { released = true } }
                    // A pinch, a pan or a swipe took it.
                    if (released && up == null) return@awaitEachGesture
                    val hit = nearest(b, down.position)?.takeIf { it.second <= reach }?.first
                    when {
                        hit != null -> selection = hit..hit

                        sel != null && released -> selection = null

                        // A tap off the words with nothing selected is the photo's: it shows or hides the bars.
                        else -> return@awaitEachGesture
                    }
                    if (released) {
                        up?.consume()
                    } else {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        do {
                            val event = awaitPointerEvent()
                            event.changes.forEach { it.consume() }
                        } while (event.changes.any { it.pressed })
                    }
                }
            }
            .graphicsLayer {
                alpha = shown.value
                compositingStrategy = CompositingStrategy.Offscreen
            },
    ) {
        drawRect(Color.Black.copy(alpha = 0.55f))
        val b = boxes()
        lines.forEach { line ->
            val box = span(b, line).let { it.inflate(it.height * 0.15f) }
            val corner = CornerRadius(box.height * 0.25f)
            drawRoundRect(Color.Black, box.topLeft, box.size, corner, blendMode = BlendMode.Clear)
            drawRoundRect(Color.White.copy(alpha = 0.8f), box.topLeft, box.size, corner, style = Stroke(edge))
        }
        val sel = selection ?: return@Canvas
        lines.forEach { line ->
            val from = maxOf(line.first, sel.first)
            val to = minOf(line.last, sel.last)
            if (from <= to) span(b, from..to).let { drawRect(colors.backgroundColor, it.topLeft, it.size) }
        }
        val (start, end) = handles(b, sel)
        drawCircle(colors.handleColor, knob, start)
        drawCircle(colors.handleColor, knob, end)
    }
}

/** Shows or hides the status and navigation bars, light icons over the black pager, as they were again on leaving. */
@Composable
private fun ImmersiveBars(shown: Boolean) {
    val controller = LocalView.current.windowInsetsController ?: return
    val bars = android.view.WindowInsets.Type.systemBars()
    LaunchedEffect(shown) {
        controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (shown) controller.show(bars) else controller.hide(bars)
    }
    DisposableEffect(controller) {
        val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        val before = controller.systemBarsAppearance and light
        controller.setSystemBarsAppearance(0, light)
        onDispose {
            controller.setSystemBarsAppearance(before, light)
            controller.show(bars)
        }
    }
}

@Composable
internal fun PhotoPager(
    items: List<PhotoItem>,
    pager: PagerState,
    modifier: Modifier = Modifier,
    morph: PhotoMorph? = null,
    origin: String = "",
    onTap: () -> Unit = {},
    onDismiss: (() -> Unit)? = null,
    text: ShownText? = null,
    openWith: (PhotoItem) -> Unit,
) {
    // A photo at its fit follows a downward drag, fading, and closes past DISMISS_PULL; a zoomed one pans instead. The
    // pager's own horizontal drags and the zoomable's pans reach their touch slop first and keep it.
    var zoomedIn by remember { mutableStateOf(false) }
    LaunchedEffect(pager.settledPage) { zoomedIn = false }
    val threshold = with(LocalDensity.current) { DISMISS_PULL.toPx() }
    var pull by remember { mutableFloatStateOf(0f) }
    val drag = rememberDraggableState { pull = (pull + it).coerceAtLeast(0f) }
    Box(modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(
            pager,
            Modifier
                .fillMaxSize()
                .draggable(
                    drag,
                    Orientation.Vertical,
                    enabled = onDismiss != null && !zoomedIn,
                    onDragStopped = {
                        if (pull > threshold) onDismiss?.invoke() else animate(pull, 0f) { value, _ -> pull = value }
                    },
                )
                .graphicsLayer {
                    translationY = pull
                    alpha = 1f - (pull / (threshold * 4)).coerceIn(0f, 0.4f)
                },
            key = { items[it].uri },
            beyondViewportPageCount = 0,
        ) { page ->
            val current = page == pager.settledPage
            val shown = text?.takeIf { it.uri == items[page].uri }
            PhotoPage(items[page], current = current, morph, origin, onTap, onZoomed = { if (current) zoomedIn = it }, text = shown, openWith = openWith)
        }
    }
}

/**
 * [item]'s source for the tiles, with its sharpest picture already in memory as the preview they replace; null when the
 * photo can't be read. The decoder reports only IOExceptions; a revoked grant or a dead provider throws others, so the
 * open is tried first.
 */
internal suspend fun photoSource(context: Context, item: PhotoItem): SubSamplingImageSource? {
    val uri = item.uri.toUri()
    val readable = withContext(Dispatchers.IO) {
        try {
            context.contentResolver.openInputStream(uri)?.use { true } ?: false
        } catch (_: Exception) {
            false
        }
    }
    return if (readable) SubSamplingImageSource.contentUriOrNull(uri, preview = item.file?.let { Thumbnails.largestCached(context, it) }) else null
}

/**
 * One photo: its tile's picture from memory (a spinner without one) until the full image is sharp, then the zoomable
 * image, or a plain failure. The open page's picture is the tile's shared element: it grows from the tile into the
 * photo, cropped as the tile was and uncropped as it lands, and shrinks back into it on Back.
 */
@Composable
internal fun PhotoPage(
    item: PhotoItem,
    current: Boolean,
    morph: PhotoMorph?,
    origin: String,
    onTap: () -> Unit,
    onZoomed: (Boolean) -> Unit = {},
    text: ShownText? = null,
    openWith: (PhotoItem) -> Unit,
) {
    val context = LocalContext.current
    var failed by remember(item.uri) { mutableStateOf(false) }
    var sharp by remember(item.uri) { mutableStateOf(false) }
    val source by produceState<SubSamplingImageSource?>(null, item.uri) {
        val s = photoSource(context, item)
        if (s != null) value = s else failed = true
    }
    // The tile's picture on the first frame, so the shared element is there for the transition to match; then a
    // screen-sized one decoded while it flies, so the sharp tiles replace a picture as sharp as they are. Not cached:
    // it would push out the tile thumbnails the close lands on.
    val screenPx = LocalWindowInfo.current.containerSize.let { maxOf(it.width, it.height) }
    val preview by produceState(item.file?.let { Thumbnails.largestCached(context, it) }, item.uri) {
        withContext(Dispatchers.IO) {
            runCatching { context.contentResolver.loadThumbnail(item.uri.toUri(), Size(screenPx, screenPx), null) }.getOrNull()
        }?.let { value = it.asImageBitmap() }
    }
    val moving = morph?.shared?.isTransitionActive == true
    // The picture leaves the tile's rounded corners and squares off as it lands; on Back it rounds again into the tile.
    val corner = morph?.let { animateDpAsState(if (it.open != null) 0.dp else 12.dp, label = "photoCorner") }
    // A page with no zoomable photo yet takes the tap itself, so a hidden bar can always come back.
    val tapToToggle = Modifier.clickable(interactionSource = null, indication = null, onClick = onTap)
    if (failed) {
        Box(Modifier.fillMaxSize().then(tapToToggle), contentAlignment = Alignment.Center) {
            EmptyState(
                Words.strings.couldntShowPhoto,
                Words.strings.maybeMovedOrDeleted,
                R.drawable.ic_warning_amber,
                action = Words.strings.openInAnotherApp to { openWith(item) },
                mood = MascotMood.TROUBLE,
            )
        }
        return
    }
    Box(Modifier.fillMaxSize().then(if (source == null) tapToToggle else Modifier), contentAlignment = Alignment.Center) {
        // While a picture grows or shrinks, the tiles stay hidden under it.
        source?.let {
            PhotoTiles(
                it,
                item.name,
                current,
                onFailed = { failed = true },
                onSharp = { s -> sharp = s },
                onTap,
                onZoomed,
                text,
                Modifier.graphicsLayer {
                    alpha =
                        if (moving) 0f else 1f
                },
            )
        }
        val shown = preview
        if (shown != null) {
            // Sized as the photo fits the screen, so the crop that matched the tile is no crop at all once it lands.
            val cover by animateFloatAsState(if (moving || !sharp) 1f else 0f, tween(150), label = "previewFade")
            Image(
                shown,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .aspectRatio(shown.width.toFloat() / shown.height)
                    .photoMorph(rememberPhotoKey(morph.takeIf { current }, origin, item.uri), inViewer = true)
                    .graphicsLayer {
                        alpha = cover
                        corner?.let {
                            shape = RoundedCornerShape(it.value)
                            clip = true
                        }
                    },
            )
        } else if (!sharp) {
            CircularProgressIndicator()
        }
    }
}

/**
 * The zoomable photo, drawn in tiles, with its [text] over it while it is shown; [onSharp] says whether it is
 * in full quality, [onZoomed] whether the open one is zoomed in.
 */
@Composable
private fun PhotoTiles(
    shown: SubSamplingImageSource,
    name: String,
    current: Boolean,
    onFailed: () -> Unit,
    onSharp: (Boolean) -> Unit,
    onTap: () -> Unit,
    onZoomed: (Boolean) -> Unit,
    text: ShownText?,
    modifier: Modifier = Modifier,
) {
    val zoom = rememberZoomableState(ZoomSpec(maxZoomFactor = 4f))
    // A page swiped away is put back to fit, so it is not still zoomed when swiped to again.
    LaunchedEffect(current) { if (!current) zoom.resetZoom(SnapSpec()) }
    LaunchedEffect(zoom, current) {
        if (current) {
            snapshotFlow { (zoom.contentTransformation.takeIf { it.isSpecified }?.scaleMetadata?.userZoom ?: 1f) > ZOOMED_IN }
                .distinctUntilChanged()
                .collect(onZoomed)
        }
    }
    val image = rememberSubSamplingImageState(
        imageSource = shown,
        zoomableState = zoom,
        errorReporter = remember {
            object : SubSamplingImageErrorReporter {
                override fun onImageLoadingFailed(e: IOException, imageSource: SubSamplingImageSource) = onFailed()
            }
        },
    )
    LaunchedEffect(image) { snapshotFlow { image.isImageDisplayedInFullQuality }.collect(onSharp) }
    // The zoomable holds the words too, so a pinch or a pan over them still zooms.
    Box(modifier.fillMaxSize().zoomable(zoom, onClick = { onTap() })) {
        SubSamplingImage(image, contentDescription = name, modifier = Modifier.fillMaxSize())
        if (text != null && text.lines.isNotEmpty()) PhotoTextLayer(text, zoom)
    }
}
