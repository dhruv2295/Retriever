package app.retriever.browse

import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.retriever.core.FolderBreadcrumb
import app.retriever.core.FolderNode
import app.retriever.core.FolderSort
import app.retriever.core.Kind
import app.retriever.core.Person
import app.retriever.core.Retriever
import app.retriever.core.Store
import app.retriever.core.Words
import app.retriever.files.Selection
import app.retriever.indexing.IndexService
import app.retriever.nav.BrowseRoute
import app.retriever.starred.Starring
import app.retriever.ui.launchCatching
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.koin.mp.KoinPlatform

private const val PAGE = 200

/** Everything Browse draws. [loading] is the first page only; [error] is the last page that failed, kept until a retry. */
data class BrowseUi(
    val files: List<Store.StoredFile> = emptyList(),
    val sort: String = "NEWEST",
    val loading: Boolean = true,
    val error: String? = null,
    val exhausted: Boolean = false,
    /** Retriever.readInside at the last reload; a kind outside it reads as Name only. */
    val inside: Set<Kind> = Kind.entries.toSet() - Kind.OTHER,
    /** In a folder, the kind its chips narrow it to; null for all of its files. */
    val kindFilter: Kind? = null,
)

/** How a folder's files are laid out: picked with the bar's toggle, else by what the folder holds ([autoGrid]). */
enum class ViewMode { GRID, LIST }

internal val GRID_KINDS = setOf(Kind.PHOTO, Kind.SCREENSHOT, Kind.VIDEO)

/**
 * A folder shows as a grid of thumbnails when most of what it holds is pictures: at least 70% of its loaded [files] are
 * photos, screenshots or videos, or, before any load, every kind it holds ([kinds]) is one of those.
 */
internal fun autoGrid(files: List<Store.StoredFile>, kinds: Set<Kind>): Boolean {
    if (files.isNotEmpty()) return files.count { it.file.kind in GRID_KINDS } * 10 >= files.size * 7
    return kinds.isNotEmpty() && GRID_KINDS.containsAll(kinds)
}

/** The sort is kept in [saved], so it survives rotation and process death; the first page loads at once. */
class BrowseViewModel(private val retriever: Retriever, private val saved: SavedStateHandle, val route: BrowseRoute) : ViewModel() {
    val stars = Starring(retriever, viewModelScope)
    val selection = Selection(saved)

    /** Wakes the reader after [prioritize]: the app's [IndexService]; nothing without Koin, and a test's own. */
    internal var indexNow: () -> Unit = { KoinPlatform.getKoinOrNull()?.getOrNull<IndexService>()?.indexNow() }

    /** A folder's own subfolders, A to Z, read again when files change; null until read, and empty off a folder. */
    val subfolders: StateFlow<List<FolderNode>?> = retriever.fileRevision
        .map { route.folder?.let { folder -> retriever.folderTree(folder, FolderSort.NAME) }.orEmpty() }
        .catch {
            Log.e("Retriever", "BrowseViewModel subfolders", it)
            emit(emptyList())
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** The path bar's steps to a folder, an app's media wrappers joined under its name; empty until read and off a folder. */
    val breadcrumbs: StateFlow<List<FolderBreadcrumb>> = retriever.fileRevision
        .map { route.folder?.let { folder -> retriever.folderBreadcrumbs(folder) }.orEmpty() }
        .catch {
            Log.e("Retriever", "BrowseViewModel breadcrumbs", it)
            emit(emptyList())
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** The kinds of a folder's own files, for its kind chips, read again when files change; empty off a folder. */
    val folderKinds: StateFlow<Set<Kind>> = retriever.fileRevision
        .map { route.folder?.let { folder -> retriever.folderKinds(folder) }.orEmpty() }
        .catch {
            Log.e("Retriever", "BrowseViewModel subfolders", it)
            emit(emptySet())
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    private fun savedFilter(): Kind? = route.folder?.let { saved.get<String>(KIND_FILTER) }?.let { k -> Kind.entries.firstOrNull { it.name == k } }

    private val paged = MutableStateFlow(BrowseUi(sort = saved[SORT] ?: route.sort, kindFilter = savedFilter()))

    /** A file unstarred here leaves the Starred list at once, without reloading its pages. */
    val uiState: StateFlow<BrowseUi> = combine(paged, stars.starred) { ui, starred ->
        if (route.starredOnly) ui.copy(files = ui.files.filter { it.file.uri in starred }) else ui
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), paged.value)

    private val kind = Kind.entries.firstOrNull { it.name == route.kind }

    private val pickedMode = saved.getStateFlow<String?>(VIEW_MODE, null)

    /** The layout picked with the toggle, null while the folder picks its own. */
    val viewMode: StateFlow<ViewMode?> = pickedMode.map { m -> ViewMode.entries.firstOrNull { it.name == m } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, ViewMode.entries.firstOrNull { it.name == pickedMode.value })

    /** A folder's layout: the picked [viewMode], else a grid when it holds mostly pictures ([autoGrid]). Off a folder, false. */
    val showGrid: StateFlow<Boolean> = combine(viewMode, uiState, folderKinds) { mode, ui, kinds ->
        route.folder != null && (mode?.let { it == ViewMode.GRID } ?: autoGrid(ui.files, ui.kindFilter?.let(::setOf) ?: kinds))
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /** Grid to list or list to grid, from whatever shows now; kept across rotation and process death. */
    fun toggleViewMode() {
        saved[VIEW_MODE] = (if (showGrid.value) ViewMode.LIST else ViewMode.GRID).name
    }

    /** A folder's kind chip: only its files of [value], or all of them for null. Starts again from the top. */
    fun setKindFilter(value: Kind?) {
        if (route.folder == null || value == paged.value.kindFilter) return
        saved[KIND_FILTER] = value?.name
        reload()
    }
    private var generation = 0
    private var busy = false

    /** The next fetch re-reads every loaded row from offset 0 and swaps them in, so a retry after a failed refresh redoes it. */
    private var replacing = false

    init {
        viewModelScope.launch { retriever.fileRevision.collect { if (it > 0) reload(keep = true) } }
        reload()
    }

    fun setSort(value: String) {
        if (value == paged.value.sort) return
        saved[SORT] = value
        reload()
    }

    /**
     * A sort change starts again from the top. A rename, delete or merge ([keep]) leaves the rows on screen until their
     * fresh copy lands, so the list keeps its scroll position and the viewer's morph its cell.
     */
    private fun reload(keep: Boolean = false) {
        generation++
        busy = false
        replacing = keep
        if (keep) {
            paged.update { it.copy(error = null, exhausted = false, inside = retriever.readInside()) }
        } else {
            paged.update { BrowseUi(sort = saved[SORT] ?: route.sort, inside = retriever.readInside(), kindFilter = savedFilter()) }
        }
        fetch()
    }

    /** The list scrolled near its end. A failed page waits for [retry] rather than failing again on every scroll. */
    fun loadMore() {
        if (paged.value.error == null) fetch()
    }

    fun retry() = fetch()

    /** Everyone grouped, for a person's title and "Same person as…"; empty off a person's screen. */
    val people: StateFlow<List<Person>> = (if (route.person == null) flowOf(emptyList()) else retriever.people())
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _failure = MutableStateFlow<String?>(null)

    /** A person's rename, merge or "Not this person", or a folder's exclusion, failed: the screen says so once, then calls [failureShown]. */
    val failure: StateFlow<String?> = _failure

    fun failureShown() {
        _failure.value = null
    }

    private val _notice = MutableStateFlow<String?>(null)

    /** News that is not a failure ("Processing this folder next"): the screen says it once, then calls [noticeShown]. */
    val notice: StateFlow<String?> = _notice

    fun noticeShown() {
        _notice.value = null
    }

    /** "Process this folder first": the files in [folder] and below go to the front of the reading queue. */
    fun prioritize(folder: String) {
        launchCatching({
            Log.e("Retriever", "BrowseViewModel", it)
            _failure.value = Words.strings.somethingWentWrongTryAgain
        }) {
            retriever.prioritizeFolder(folder)
            indexNow()
            _notice.value = Words.strings.folderPrioritized
        }
    }

    private fun personFailed(e: Exception) {
        Log.e("Retriever", "BrowseViewModel person", e)
        _failure.value = Words.strings.couldntChangePerson
    }

    /** Core drops the folder's files at once, and the lists reload with them gone. */
    fun exclude(folder: String) {
        launchCatching({
            Log.e("Retriever", "BrowseViewModel exclude", it)
            _failure.value = Words.strings.couldntStopSearchingFolder
        }) { retriever.updatePrefs { it.copy(excludedFolders = it.excludedFolders + folder) } }
    }

    fun rename(name: String) {
        val p = route.person ?: return
        launchCatching(::personFailed) { retriever.renamePerson(p, name) }
    }

    /** [other] is this person too: their photos join these, and their name when this person has none. */
    fun sameAs(other: Long) {
        val p = route.person ?: return
        launchCatching(::personFailed) {
            retriever.mergePeople(into = p, from = other)
            reload(keep = true)
        }
    }

    /** The photo leaves this person at once, without reloading the pages. */
    fun notThisPerson(file: Store.StoredFile) {
        val p = route.person ?: return
        launchCatching(::personFailed) {
            retriever.notThisPerson(p, file.id)
            paged.update { it.copy(files = it.files - file) }
        }
    }

    fun setScrolling(scrolling: Boolean) = retriever.setUiBusy(scrolling)

    override fun onCleared() = retriever.setUiBusy(false)

    private fun fetch() {
        val ui = paged.value
        if (busy || ui.exhausted) return
        busy = true
        val gen = generation
        val replace = replacing
        val offset = if (replace) 0 else ui.files.size
        val limit = if (replace) maxOf(PAGE, ui.files.size) else PAGE
        val order = Store.Sort.entries.firstOrNull { it.name == ui.sort } ?: Store.Sort.NEWEST
        paged.update { it.copy(error = null, loading = it.files.isEmpty()) }
        launchCatching(onError = {
            Log.e("Retriever", "BrowseViewModel", it)
            if (gen == generation) {
                busy = false
                paged.update { s -> s.copy(loading = false, error = Words.strings.couldntLoadTheseFiles) }
            }
        }) {
            val from = route.takenFrom
            val to = route.takenTo
            val person = route.person
            val page = when {
                person != null -> retriever.personPhotos(person, limit, offset)
                route.starredOnly -> retriever.starredFiles(limit, offset)
                from != null && to != null -> retriever.filesTakenBetween(from, to, limit, offset)
                else -> retriever.files(kind ?: ui.kindFilter, route.folder, order, limit, offset)
            }
            if (gen != generation) return@launchCatching
            // ponytail: OFFSET paging over a table the indexer changes; rows can shift between pages.
            // Dedupe so a shifted row never repeats a lazy-list key; keyset paging if skips matter.
            paged.update { it.copy(files = (if (replace) page else it.files + page).distinctBy { f -> f.id }, loading = false, exhausted = page.size < limit) }
            // The list was read again from its top: a picked file not among its rows is gone, or no longer loaded.
            if (offset == 0) selection.keepOnly(page.map { it.file.uri })
            replacing = false
            busy = false
        }
    }

    private companion object {
        const val SORT = "browse.sort" // not "sort": that key already holds the route's argument
        const val KIND_FILTER = "browse.kindFilter"
        const val VIEW_MODE = "browse.viewMode"
    }
}
