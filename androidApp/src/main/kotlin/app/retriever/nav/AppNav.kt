package app.retriever.nav

import androidx.activity.compose.LocalActivity
import androidx.activity.compose.ReportDrawn
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.AnimatedContentTransitionScope.SlideDirection
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope.ResizeMode
import androidx.compose.animation.core.animateDp
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDragHandle
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfoV2
import androidx.compose.material3.adaptive.layout.PaneScaffoldDirective
import androidx.compose.material3.adaptive.layout.calculatePaneScaffoldDirective
import androidx.compose.material3.adaptive.navigation.BackNavigationBehavior
import androidx.compose.material3.adaptive.navigation3.ListDetailSceneStrategy
import androidx.compose.material3.adaptive.navigation3.rememberListDetailSceneStrategy
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuite
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteItem
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffoldDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSerializable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.runtime.serialization.NavBackStackSerializer
import androidx.navigation3.scene.Scene
import androidx.navigation3.scene.SceneStrategy
import androidx.navigation3.scene.SceneStrategyScope
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import androidx.navigation3.ui.NavDisplay
import androidx.navigationevent.NavigationEvent
import app.retriever.R
import app.retriever.browse.BrowseScreen
import app.retriever.core.BrowseKind
import app.retriever.core.HomeFacts
import app.retriever.core.Kind
import app.retriever.core.Person
import app.retriever.core.Retriever
import app.retriever.core.Words
import app.retriever.duplicates.DuplicatesScreen
import app.retriever.folders.FoldersScreen
import app.retriever.search.HomeHost
import app.retriever.search.SearchScreen
import app.retriever.settings.SettingsScreen
import app.retriever.setup.SetupFlow
import app.retriever.setup.SetupScreen
import app.retriever.status.StatusScreen
import app.retriever.ui.components.PhotoMorph
import app.retriever.ui.components.kindIcon
import app.retriever.viewer.DocScreen
import app.retriever.viewer.PaneExpand
import app.retriever.viewer.PdfPageScreen
import app.retriever.viewer.PhotoScreen
import app.retriever.viewer.PlayerScreen
import kotlinx.serialization.Serializable
import org.koin.compose.getKoin
import org.koin.compose.koinInject

/** Every screen the app navigates to; [Opener.open] and screens hand these to the nav display. */
@Serializable sealed interface Route : NavKey

@Serializable data object SetupRoute : Route

@Serializable data object HomeRoute : Route

@Serializable data class BrowseRoute(
    val kind: String? = null,
    val folder: String? = null,
    val sort: String = "NEWEST",
    val title: String,
    val starredOnly: Boolean = false,
    /** The photos and videos taken from [takenFrom] to [takenTo] (ms): a year card of On this day. */
    val takenFrom: Long? = null,
    val takenTo: Long? = null,
    /** One person's photos (core's Person.id); the title follows their name, which can change there. */
    val person: Long? = null,
) : Route

/**
 * Search, opened from Home's pill or the demo's: [query] in the field, and [run] it at once (a chip, a shortcut); or
 * [photo]'s matches (the picker's address, a shared image). [scoped] keeps it to the first run's files; [folder], to one
 * folder's (Browse's Search this folder).
 */
@Serializable
data class SearchRoute(val query: String = "", val run: Boolean = false, val photo: String? = null, val scoped: Boolean = false, val folder: String? = null) :
    Route

@Serializable data object SettingsRoute : Route

@Serializable data object FoldersRoute : Route

@Serializable data object DuplicatesRoute : Route

@Serializable data object StatusRoute : Route

/** [query]: the search it was opened from, whose other matching moments the player lists; empty from a list. */
@Serializable
data class PlayerRoute(val uri: String, val mime: String, val startMs: Long, val title: String, val origin: String = "", val query: String = "") : Route

/** [matched]: a search matched on [page]; false when the PDF opens at its start (from a list, or found by name). */
@Serializable data class PdfRoute(val uri: String, val page: Int, val title: String, val matched: Boolean = false, val query: String = "") : Route

/**
 * The route carries the opened photo, so a screen restored after process death still shows it. [origin] names the tile
 * list it was opened from, so it grows from that tile when the same photo is in two lists on one screen.
 */
@Serializable data class PhotoRoute(val uri: String, val name: String, val mime: String, val origin: String = "") : Route

/** [fileId] 0 when the opener only has the address; the reader then looks the file up. */
@Serializable
data class DocRoute(val fileId: Long, val uri: String, val name: String, val mime: String, val locator: String = "", val query: String = "") : Route

/**
 * The back stack's moves, made from one entry and only while it is settled (resumed): a double tap during a transition
 * would push twice or pop Home off the stack. A route already on the stack is gone back to, not pushed again (Status
 * and Settings link to each other), so no key is ever on the stack twice.
 */
private class Moves(private val stack: NavBackStack<Route>, private val lifecycle: Lifecycle, private val leave: () -> Unit) {
    private val settled get() = lifecycle.currentState == Lifecycle.State.RESUMED

    val go: (Route) -> Unit = { if (settled) stack.goTo(it) }

    /** The path bar's steps: up to a folder above this one, or to Folders ([goUpTo]). */
    val up: (Route) -> Unit = { if (settled) stack.goUpTo(it) }

    /** From the only screen, one another app opened Retriever on, back to that app. */
    val back: () -> Unit = {
        if (settled) {
            if (stack.size > 1) stack.removeAt(stack.lastIndex) else leave()
        }
    }

    /** Previous and Next file: the new viewer takes this one's place, so Back still returns to the list and playback stops. */
    val replace: (Route) -> Unit = { if (settled) stack[stack.lastIndex] = it }
}

private val Route.isViewer get() = this is PhotoRoute || this is PdfRoute || this is DocRoute || this is PlayerRoute

/** A file opened while another is open takes its place: beside a list, the detail pane shows the new file. */
private fun NavBackStack<Route>.goTo(route: Route) {
    val at = indexOf(route)
    when {
        at >= 0 -> while (lastIndex > at) removeAt(lastIndex)
        route.isViewer && lastOrNull()?.isViewer == true -> set(lastIndex, route)
        else -> add(route)
    }
}

/**
 * Up to [target], a folder above the current one or Folders itself: back to it when it is on the stack; otherwise it
 * takes the place of the folders under it on top (a folder opened by Show in folder from Search or Home), so Back from
 * it does not return to the child it was reached from.
 */
internal fun MutableList<Route>.goUpTo(target: Route) {
    val at = indexOf(target)
    if (at >= 0) {
        while (lastIndex > at) removeAt(lastIndex)
        return
    }
    while (size > 1 && (last() as? BrowseRoute)?.folder?.let { target.holds(it) } == true) removeAt(lastIndex)
    add(target)
}

/** Whether [folder] is under this route: every folder is under Folders; a folder's own subfolders, under it. */
private fun Route.holds(folder: String): Boolean = when (this) {
    FoldersRoute -> true
    is BrowseRoute -> this.folder != null && (this.folder.isEmpty() || folder.startsWith(this.folder + "/"))
    else -> false
}

// Entry tags the transitions read, since a scene holds entries, not routes.
private const val TAG = "app.retriever.tag"
private val pill = mapOf(TAG to "pill")
private val search = mapOf(TAG to "search")

// Photos and videos take the whole window, over the navigation rail.
private val fullWindow = mapOf(FULL_WINDOW to true)

// Search and Browse are lists; a document or PDF opened from one shows beside it when the window has room for two panes.
// Photos and videos take the whole window wherever they open from, as in Google Photos and Apple Photos: the tile was the
// preview, so opening one means seeing it properly.
// The panes change size in one frame; the file's pane still slides in and out. Animated, the list was laid out again at
// every frame's width: its rows re-cut their names and its grid changed column counts while the divider crept across.
@OptIn(ExperimentalMaterial3AdaptiveApi::class)
private val inOneStep = ListDetailSceneStrategy.paneAnimation(boundsAnimationSpec = snap())

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
private val list = ListDetailSceneStrategy.listPane() + inOneStep
private const val VIEWER = "app.retriever.viewer"

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
private val viewer = ListDetailSceneStrategy.detailPane() + inOneStep + (VIEWER to true)

/**
 * The window's directive with [partitions] panes across, not moving focus into the pane that becomes current: closing a
 * file would focus the list's first field, Search's, and bring up the keyboard. Each screen sets its own focus.
 */
@OptIn(ExperimentalMaterial3AdaptiveApi::class)
private fun PaneScaffoldDirective.panes(partitions: Int) = PaneScaffoldDirective(
    maxHorizontalPartitions = partitions,
    horizontalPartitionSpacerSize = horizontalPartitionSpacerSize,
    maxVerticalPartitions = maxVerticalPartitions,
    verticalPartitionSpacerSize = verticalPartitionSpacerSize,
    defaultPanePreferredWidth = defaultPanePreferredWidth,
    defaultPanePreferredHeight = defaultPanePreferredHeight,
    excludedBounds = excludedBounds,
    shouldAutoFocusCurrentDestination = false,
)

/** A kind Home's Browse lists, as the list it opens. Documents holds PDFs too and opens the PDFs when there are any. */
fun BrowseKind.route() = BrowseRoute(kind = (kinds.firstOrNull { it == Kind.PDF } ?: kinds.first()).name, title = title)

/** The rail's places: Home, Search, Folders, the first kinds Browse lists, and Settings; seven at most, Material's limit for a rail. */
// Search is a place of its own, as in Google Photos, so it is one tap away from every other place; Folders too, as in Files.
private fun railPlaces(facts: HomeFacts?): List<Route> =
    listOf(HomeRoute, SearchRoute(), FoldersRoute) + facts?.browse.orEmpty().take(3).map { it.route() } + SettingsRoute

@Composable
private fun RailItem(place: Route, selected: Boolean, type: NavigationSuiteType, open: (Route) -> Unit) {
    val (icon, label) = when (place) {
        is BrowseRoute -> kindIcon(Kind.entries.firstOrNull { it.name == place.kind } ?: Kind.OTHER) to place.title
        SettingsRoute -> R.drawable.ic_settings to Words.strings.appSettings
        is SearchRoute -> R.drawable.ic_search to Words.strings.searchAction
        FoldersRoute -> R.drawable.ic_folder to Words.strings.folders
        else -> R.drawable.ic_home to Words.strings.home
    }
    NavigationSuiteItem(
        selected = selected,
        onClick = { open(place) },
        icon = { Icon(painterResource(icon), contentDescription = null) },
        label = { Text(label) },
        navigationSuiteType = type,
    )
}

private fun Scene<Route>.tagged(tag: Map<String, String>) = entries.lastOrNull()?.metadata?.get(TAG) == tag[TAG]

private fun AnimatedContentTransitionScope<Scene<Route>>.matchesSearchPill(): Boolean =
    (initialState.tagged(search) && targetState.tagged(pill)) || (initialState.tagged(pill) && targetState.tagged(search))

/** Short, so quick taps through folders and Back settle before the next one. */
private const val PAGE_MS = 180

/** Search's pill growing into the search page and back. */
private const val SEARCH_MS = 220

private fun AnimatedContentTransitionScope<Scene<Route>>.pageEnter(direction: SlideDirection): EnterTransition {
    val fade = fadeIn(tween(PAGE_MS))
    return if (matchesSearchPill()) fade else slideIntoContainer(direction, tween(PAGE_MS)) { it / 8 } + fade
}

private fun AnimatedContentTransitionScope<Scene<Route>>.pageExit(direction: SlideDirection): ExitTransition {
    val fade = fadeOut(tween(PAGE_MS))
    return if (matchesSearchPill()) fade else slideOutOfContainer(direction, tween(PAGE_MS)) { it / 8 } + fade
}

private fun predictiveDirection(edge: Int): SlideDirection = when (edge) {
    NavigationEvent.EDGE_LEFT -> SlideDirection.Right
    NavigationEvent.EDGE_RIGHT -> SlideDirection.Left
    else -> SlideDirection.End
}

// Ordinary pages slide and fade symmetrically; Navigation 3 owns predictive back and system motion scale. A file opening
// beside its list, going full screen or closing is no page change: the list and the file are one list-detail scene
// throughout, whose panes move themselves. A photo or video is no page change either: it opens over the page
// (ViewerOverlay).
private fun AnimatedContentTransitionScope<Scene<Route>>.push(): ContentTransform = pageEnter(SlideDirection.Start) togetherWith pageExit(SlideDirection.Start)

private fun AnimatedContentTransitionScope<Scene<Route>>.pop(direction: SlideDirection): ContentTransform =
    pageEnter(direction) togetherWith pageExit(direction)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3AdaptiveApi::class)
@Composable
fun AppNav(
    modifier: Modifier = Modifier,
    retriever: Retriever = koinInject(),
    start: Route? = null,
    statusRequest: Int = 0,
    searchRequest: Pair<Int, String>? = null,
    outsideRequest: Pair<Int, Route>? = null,
    openStarredRequest: Int = 0,
) {
    val koin = getKoin()
    val setUp by retriever.setUp.collectAsStateWithLifecycle()
    if (setUp == null) return
    // Core's machine decides; SetupFlow is built here, after setUp settles, so it seeds from the stored setup. What
    // another app opened Retriever for is the stack's only screen, so Back returns to that app.
    val stack = rememberSerializable(serializer = NavBackStackSerializer(Route.serializer())) {
        NavBackStack(start ?: if (koin.get<SetupFlow>().showSetup) SetupRoute else HomeRoute)
    }
    // The panes split at a fold or a dual screen's seam rather than across it (HingePolicy.AvoidSeparating).
    val adaptive = currentWindowAdaptiveInfoV2()
    val directive = calculatePaneScaffoldDirective(adaptive)
    val twoPanes = directive.maxHorizontalPartitions > 1
    val top = stack.lastOrNull()
    // A document beside its list can take the whole window (the viewer bar's Full screen) and give the list its pane back.
    var expanded by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(top?.isViewer) { if (top?.isViewer != true) expanded = false }
    val fromList = { route: Route -> stack.getOrNull(stack.indexOf(route) - 1).let { it is SearchRoute || it is BrowseRoute } }
    // Two panes only while a file is open beside its list; otherwise the one pane has the window, not half of it beside
    // an empty one. Still the same list-detail scene, so opening, expanding and closing move the panes rather than
    // swapping pages.
    // Only a document or PDF goes beside its list: a photo or video opens over the page, which keeps its one pane.
    val beside = twoPanes && !expanded && (top is PdfRoute || top is DocRoute) && fromList(top)
    val listDetail = rememberListDetailSceneStrategy<Route>(
        shouldHandleSinglePaneLayout = twoPanes,
        directive = directive.panes(if (beside) directive.maxHorizontalPartitions else 1),
        // Back closes the open file and gives the list the window again; the default pops on until the panes change,
        // which a list alone (still two panes to the scaffold) never does, so it went past the list.
        backNavigationBehavior = BackNavigationBehavior.PopLatest,
        // From the Material 3 adaptive list-detail sample: the divider between the panes drags to resize them.
        paneExpansionDragHandle = { state ->
            val interactions = remember { MutableInteractionSource() }
            VerticalDragHandle(
                modifier = Modifier.paneExpansionDraggable(state, LocalMinimumInteractiveComponentSize.current, interactions),
                interactionSource = interactions,
            )
        },
    )
    // The main places in a rail on a wide window, as in Google Photos and the iPad's sidebar; a phone or a short window
    // (the default's bar) keeps Home's own links. Not during setup. It stays beside a photo or video: hiding it widened
    // the grid under the opening photo, which reflowed and moved the tile the photo grows from.
    val facts by remember(retriever) { retriever.home() }.collectAsStateWithLifecycle(null)
    val railType = NavigationSuiteScaffoldDefaults.navigationSuiteType(adaptive)
    val rail = railType == NavigationSuiteType.WideNavigationRailCollapsed && stack.firstOrNull() == HomeRoute
    val places = railPlaces(facts)
    // A search with words is still the Search place; any folder is the Folders place.
    val here = stack.asReversed().firstNotNullOfOrNull {
        when (it) {
            is SearchRoute -> SearchRoute()
            is BrowseRoute if it.folder != null -> FoldersRoute
            in places -> it
            else -> null
        }
    }
    val openPlace = { place: Route ->
        while (stack.size > 1) stack.removeAt(stack.lastIndex)
        if (place != HomeRoute) stack.add(place)
    }
    LaunchedEffect(statusRequest) { if (statusRequest > 0) stack.goTo(StatusRoute) }
    LaunchedEffect(searchRequest) { searchRequest?.let { stack.goTo(if (it.second.isEmpty()) SearchRoute() else SearchRoute(it.second, run = true)) } }
    LaunchedEffect(outsideRequest) { outsideRequest?.let { stack.goTo(it.second) } }
    LaunchedEffect(openStarredRequest) {
        if (openStarredRequest > 0) stack.goTo(BrowseRoute(title = Words.strings.starredSection, starredOnly = true))
    }
    val openPerson = { p: Person -> stack.goTo(BrowseRoute(person = p.id, title = Words.personTitle(p.name))) }
    app.retriever.files.FileActionsHost(retriever, onOpenPerson = openPerson) {
        SharedTransitionLayout {
            // The rail sits in each scene but a photo's or video's, which covers the window over it (RailDecorator).
            val railDecorator = rememberRailDecorator(this, shown = { rail }, fullWindow = { it.entries.lastOrNull()?.metadata?.get(FULL_WINDOW) == true }) {
                NavigationSuite(navigationSuiteType = railType) { places.forEach { RailItem(it, it == here, railType, openPlace) } }
            }
            val searchBounds = @Composable { scope: AnimatedVisibilityScope, expanded: Boolean ->
                val contentState = rememberSharedContentState("search")
                val corner by scope.transition.animateDp(transitionSpec = { tween(SEARCH_MS) }, label = "searchCorner") { state ->
                    val fullscreen = if (expanded) state == EnterExitState.Visible else state != EnterExitState.Visible
                    if (fullscreen) 0.dp else SearchBarDefaults.InputFieldHeight / 2
                }
                val radius = if (contentState.isMatchFound) {
                    corner
                } else if (expanded) {
                    0.dp
                } else {
                    SearchBarDefaults.InputFieldHeight / 2
                }
                val shape = RoundedCornerShape(radius)
                Modifier.sharedBounds(
                    contentState,
                    scope,
                    enter = fadeIn(tween(SEARCH_MS)),
                    exit = fadeOut(tween(SEARCH_MS)),
                    boundsTransform = { _, _ -> tween(SEARCH_MS) },
                    resizeMode = ResizeMode.RemeasureToBounds,
                    clipInOverlayDuringTransition = OverlayClip(shape),
                ).clip(shape)
            }
            // A photo's tile grows into the viewer over the page (ThumbnailImage and PhotoPage share it).
            val photoMorph = remember(this) {
                PhotoMorph(this) {
                    when (val top = stack.lastOrNull()) {
                        is PhotoRoute -> top.toString() to "photo:${top.origin}:${top.uri}"
                        is PlayerRoute -> top.toString() to "photo:${top.origin}:${top.uri}"
                        else -> null
                    }
                }
            }
            val viewerOverlay = remember(photoMorph) { ViewerOverlayStrategy(photoMorph) }
            val paneExpand = @Composable { route: Route ->
                val besideList = twoPanes && fromList(route)
                remember(besideList, expanded) { if (besideList) PaneExpand(expanded) { expanded = !expanded } else null }
            }
            // A place opened from the rail is top-level: no Back arrow, as in Material's navigation guidance.
            // The bar's Search, unless the rail shows it.
            val barSearch = if (rail) null else ({ stack.goTo(SearchRoute()) })
            val railPlace = { route: Route -> rail && stack.getOrNull(1) == route && route in places }
            val moves = @Composable {
                val lifecycle = LocalLifecycleOwner.current.lifecycle
                val activity = LocalActivity.current
                remember(lifecycle, activity) { Moves(stack, lifecycle) { activity?.finish() } }
            }
            NavDisplay(
                backStack = stack,
                modifier = modifier,
                onBack = { if (stack.size > 1) stack.removeAt(stack.lastIndex) },
                entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator(), rememberViewModelStoreNavEntryDecorator()),
                sceneStrategies = listOf(viewerOverlay, listDetail),
                sceneDecoratorStrategies = listOf(railDecorator),
                sharedTransitionScope = this,
                transitionSpec = { push() },
                popTransitionSpec = { pop(SlideDirection.End) },
                predictivePopTransitionSpec = { edge -> pop(predictiveDirection(edge)) },
                entryProvider = entryProvider {
                    entry<SetupRoute>(metadata = pill) {
                        // Setup draws its stage on the first frame: a first run's time to full display is that, not all of setup.
                        ReportDrawn()
                        val scope = LocalNavAnimatedContentScope.current
                        // Clear the whole stack: Setup can be opened from Home ("Retriever isn't ready yet").
                        SetupScreen(onNavigate = moves().go, pillModifier = searchBounds(scope, false), onDone = {
                            stack.clear()
                            stack.add(HomeRoute)
                        })
                    }
                    entry<HomeRoute>(metadata = pill) {
                        val scope = LocalNavAnimatedContentScope.current
                        HomeHost(moves().go, pillModifier = searchBounds(scope, false), morph = photoMorph, rail = if (rail) places else emptyList())
                    }
                    entry<SearchRoute>(metadata = search + list) { route ->
                        val scope = LocalNavAnimatedContentScope.current
                        val m = moves()
                        SearchScreen(route, m.go, m.back, searchBounds(scope, true), photoMorph, initialFolder = route.folder)
                    }
                    entry<BrowseRoute>(metadata = list) { route ->
                        val m = moves()
                        BrowseScreen(
                            route,
                            m.go,
                            m.back.takeUnless { railPlace(route) },
                            onNavigateUp = m.up,
                            morph = photoMorph,
                            onSearch = barSearch,
                            onSearchFolder = { folder -> m.go(SearchRoute(folder = folder)) },
                        )
                    }
                    entry<SettingsRoute> { route ->
                        val m = moves()
                        SettingsScreen(m.back.takeUnless { railPlace(route) }, onStatus = { m.go(StatusRoute) })
                    }
                    entry<FoldersRoute> { route ->
                        val m = moves()
                        FoldersScreen(m.go, m.back.takeUnless { railPlace(route) }, onSearch = barSearch)
                    }
                    entry<DuplicatesRoute> {
                        val m = moves()
                        DuplicatesScreen(m.go, m.back)
                    }
                    entry<StatusRoute> {
                        val m = moves()
                        StatusScreen(m.back, onNavigate = m.go, onOpenSettings = { m.go(SettingsRoute) })
                    }
                    // A video opens as a photo does: it grows from its tile over the page, which stays put.
                    entry<PlayerRoute>(clazzContentKey = { it.toString() }, metadata = fullWindow) { route ->
                        val m = moves()
                        PlayerScreen(route, m.back, m.replace, morph = photoMorph, query = route.query)
                    }
                    entry<PdfRoute>(metadata = viewer) { route ->
                        val m = moves()
                        PdfPageScreen(route, m.back, m.replace, pane = paneExpand(route))
                    }
                    // Only the backdrop and bar fade: the photo itself is the tile, growing.
                    entry<PhotoRoute>(clazzContentKey = { it.toString() }, metadata = fullWindow) { route ->
                        val m = moves()
                        PhotoScreen(route, m.back, morph = photoMorph, onFindSimilar = { uri -> m.go(SearchRoute(photo = uri)) })
                    }
                    entry<DocRoute>(metadata = viewer) { route ->
                        val m = moves()
                        DocScreen(route, m.back, m.replace, pane = paneExpand(route))
                    }
                },
            )
        }
    }
}
