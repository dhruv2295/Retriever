// Adapted from TikTokCompose app/src/main/java/com/example/tiktokcompose/ui/composables/TikTokScreen.kt (Apache-2.0). Modified for Retriever: PlayerView attached to the route ViewModel's ExoPlayer (the Media3 Compose sample's ownership), and a top bar with back and the title.

package app.retriever.viewer

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import app.retriever.MainActivity
import app.retriever.R
import app.retriever.core.Locator
import app.retriever.core.Retriever
import app.retriever.core.Words
import app.retriever.core.motion.MascotMood
import app.retriever.nav.PlayerRoute
import app.retriever.nav.Route
import app.retriever.starred.StarFailureEffect
import app.retriever.starred.StarHolder
import app.retriever.ui.RetrieverTheme
import app.retriever.ui.components.EmptyState
import app.retriever.ui.components.PhotoMorph
import app.retriever.ui.components.Thumbnails
import app.retriever.ui.components.photoMorph
import app.retriever.ui.components.rememberPhotoKey
import app.retriever.ui.tabular
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf
import org.koin.mp.KoinPlatform

/** How often the moment chips look where the player is. */
private const val POSITION_POLL_MS = 500L

/** The one of [moments] (ms, ascending) nearest the player's [positionMs]; null when there are none. */
internal fun nearestMoment(moments: List<Long>, positionMs: Long): Long? = moments.minByOrNull { kotlin.math.abs(it - positionMs) }

@OptIn(ExperimentalMaterial3Api::class)
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    route: PlayerRoute,
    onBack: () -> Unit,
    replace: (Route) -> Unit,
    modifier: Modifier = Modifier,
    morph: PhotoMorph? = null,
    queue: ViewerQueue = koinInject(),
    query: String = "",
) {
    val context = LocalContext.current
    val stars = koinViewModel<StarHolder>().stars
    val snackbar = remember { SnackbarHostState() }
    StarFailureEffect(stars, snackbar)
    val vm = koinViewModel<PlayerViewModel> { parametersOf(route) }
    val ui by vm.ui.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_START) { vm.onStart() }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { vm.onStop() }
    // A recording has no picture: its controls stay up, or the screen is black until it is touched.
    val audio = vm.audio
    // As a photo: the tile's poster from memory on the first frame grows into place (and shrinks back on Back), and the
    // video takes over once it is in place and its first frame is drawn.
    val poster = remember(route.uri) { queue.file(route.uri)?.let { Thumbnails.largestCached(context, it) } }
    val moving = morph?.shared?.isTransitionActive == true
    var drawn by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(vm.player.isPlaying) }
    var videoSize by remember { mutableStateOf(vm.player.videoSize) }
    DisposableEffect(vm.player) {
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                drawn = true
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = isPlaying
            }

            override fun onVideoSizeChanged(size: VideoSize) {
                videoSize = size
            }
        }
        vm.player.addListener(listener)
        onDispose { vm.player.removeListener(listener) }
    }
    // Every moment of the video the search matched, beyond the one it opened at; Koin may be absent in a bare UI test.
    val retriever = remember { KoinPlatform.getKoinOrNull()?.getOrNull<Retriever>() }
    val moments by produceState(emptyList<Long>(), route.uri, query) {
        value = if (query.isBlank() || retriever == null) {
            emptyList()
        } else {
            try {
                retriever.videoMatchMoments(route.uri, query).distinct()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
    // A playing video goes on in a small window when the person leaves; never while another app is picking a file.
    val picking = (LocalActivity.current as? MainActivity)?.picking != null
    var bounds by remember { mutableStateOf<Rect?>(null) }
    val ratio = videoSize.takeIf { it.width > 0 && it.height > 0 }?.let { it.width * it.pixelWidthHeightRatio / it.height }
    AutoEnterPip(!audio && playing && !picking && ui !is PlayerUi.Failed, ratio, bounds)
    // In the small window only the picture shows.
    val inPip = rememberIsInPipMode()
    var position by remember { mutableLongStateOf(route.startMs) }
    if (moments.size > 1) {
        LaunchedEffect(vm.player) {
            while (true) {
                position = vm.player.currentPosition
                delay(POSITION_POLL_MS)
            }
        }
    }

    RetrieverTheme(dark = true) {
        Scaffold(
            modifier = modifier,
            containerColor = Color.Black,
            snackbarHost = { SnackbarHost(snackbar) },
            topBar = {
                if (!inPip) {
                    ViewerTopBar(
                        route.title,
                        route.uri,
                        stars,
                        onBack,
                        subtitle = if (route.startMs > 0) Words.strings.matchAt(Locator.time((route.startMs / 1000).toInt())) else null,
                    )
                }
            },
            bottomBar = {
                if (!inPip) {
                    Column {
                        if (moments.size > 1 && ui !is PlayerUi.Failed) {
                            MomentChips(moments, nearestMoment(moments, position)) { ms ->
                                position = ms
                                vm.player.seekTo(ms)
                                vm.player.play()
                            }
                        }
                        ViewerStepBar(route.uri, replace)
                    }
                }
            },
        ) { padding ->
            if (ui is PlayerUi.Failed) {
                Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                    EmptyState(
                        Words.strings.couldntPlay(audio),
                        Words.strings.maybeMovedOrCantPlay,
                        R.drawable.ic_warning_amber,
                        action = Words.strings.openInAnotherApp to { Opener.view(context, route.uri, route.mime) },
                        mood = MascotMood.TROUBLE,
                    )
                }
            } else {
                Box(
                    Modifier.fillMaxSize().padding(padding).background(Color.Black).onGloballyPositioned { bounds = it.boundsInWindow() },
                    contentAlignment = Alignment.Center,
                ) {
                    // The player's surface can't fade or move with the transition, so it waits until the poster has landed.
                    if (!moving) {
                        AndroidView(
                            factory = { c ->
                                PlayerView(c).apply {
                                    useController = true
                                    if (audio) {
                                        controllerShowTimeoutMs = 0
                                        controllerHideOnTouch = false
                                    }
                                    player = vm.player
                                    if (audio) showController()
                                }
                            },
                            update = { it.useController = !inPip },
                            onRelease = {
                                it.player = null
                                drawn = false
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    if (poster != null && (moving || !drawn)) {
                        Image(
                            poster,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.aspectRatio(
                                poster.width.toFloat() / poster.height,
                            ).photoMorph(rememberPhotoKey(morph, route.origin, route.uri), inViewer = true),
                        )
                    }
                }
            }
        }
    }
}

/** "Matching moments": a chip for each, the one playing now picked; a tap plays from there. */
@Composable
internal fun MomentChips(moments: List<Long>, active: Long?, modifier: Modifier = Modifier, onSeek: (Long) -> Unit) {
    val list = rememberLazyListState()
    LaunchedEffect(active) { moments.indexOf(active).takeIf { it >= 0 }?.let { list.animateScrollToItem(it) } }
    Column(modifier.fillMaxWidth()) {
        Text(
            Words.strings.momentsInVideo,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, top = 8.dp),
        )
        LazyRow(state = list, contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(moments, key = { it }) { ms ->
                FilterChip(
                    selected = ms == active,
                    onClick = { onSeek(ms) },
                    label = { Text(Locator.time((ms / 1000).toInt()), style = MaterialTheme.typography.labelLarge.tabular()) },
                )
            }
        }
    }
}
