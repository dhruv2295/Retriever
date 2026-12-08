package app.retriever.duplicates

import android.content.IntentSender
import androidx.lifecycle.ViewModel
import app.retriever.BuildConfig
import app.retriever.access.AccessService
import app.retriever.core.DuplicateGroup
import app.retriever.core.Retriever
import app.retriever.core.SimilarGroup
import app.retriever.core.SourceFile
import app.retriever.core.Words
import app.retriever.core.android.SafSource
import app.retriever.diagnostics.LogSink
import app.retriever.indexing.IndexService
import app.retriever.ui.launchCatching
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update

private const val MIN_SIZE = 64L * 1024

/**
 * A group's files with each file once. A picked folder and MediaStore can list the same file: at one path, or on a
 * memory card under two volume names, where it shows as a folder's row and a MediaStore row with the same name and
 * time (the group already shares size and content). Deleting either would lose the only copy, so the folder's row goes.
 */
internal fun oneEntryPerFile(files: List<SourceFile>): List<SourceFile> {
    // MediaStore keeps whole seconds.
    fun SourceFile.identity() = name to modifiedAt / 1000
    val media = files.filterNot { it.uri.startsWith(SafSource.PREFIX) }.mapTo(HashSet()) { it.identity() }
    return files
        .filter { !it.uri.startsWith(SafSource.PREFIX) || it.identity() !in media }
        .distinctBy { it.folder to it.name }
}

/** Which kind of leftovers the screen shows: files with the same bytes, or photos that only look alike. */
enum class CleanupMode { EXACT, SIMILAR }

/** Which file of each group [DuplicatesViewModel.smartSelect] keeps; every other one is selected. */
enum class KeepStrategy { OLDEST, NEWEST, LARGEST }

private fun SourceFile.capturedAt() = takenAt ?: modifiedAt

/** The file of [files] that [strategy] keeps. */
internal fun keeper(files: List<SourceFile>, strategy: KeepStrategy): SourceFile = when (strategy) {
    KeepStrategy.OLDEST -> files.minBy { it.capturedAt() }
    KeepStrategy.NEWEST -> files.maxBy { it.capturedAt() }
    KeepStrategy.LARGEST -> files.maxWith(compareBy<SourceFile> { it.size }.thenBy { it.capturedAt() })
}

data class DuplicatesState(
    val scanning: Boolean = true,
    val scannedFiles: Long = 0,
    val groups: List<DuplicateGroup> = emptyList(),
    /** The shown mode's selection. */
    val selected: Set<String> = emptySet(),
    val deleting: Boolean = false,
    val failed: Int = 0,
    val error: String? = null,
    val keepOne: Boolean = false,
    val mode: CleanupMode = CleanupMode.EXACT,
    val similarGroups: List<SimilarGroup> = emptyList(),
    val scanningSimilar: Boolean = false,
    val similarScanned: Boolean = false,
    val similarError: String? = null,
    /** The other mode's selection, kept while this one shows, so neither deletes what the screen doesn't show. */
    val parkedSelected: Set<String> = emptySet(),
) {
    /** The shown mode's groups, each a list of files. */
    val activeGroups: List<List<SourceFile>>
        get() = when (mode) {
            CleanupMode.EXACT -> groups.map { it.files }
            CleanupMode.SIMILAR -> similarGroups.map { it.files }
        }
}

class DuplicatesViewModel(
    private val retriever: Retriever,
    private val indexer: IndexService,
    private val accessService: AccessService,
    private val deleter: MediaDeleter,
) : ViewModel() {
    private val _state = MutableStateFlow(DuplicatesState())
    val state: StateFlow<DuplicatesState> = _state.asStateFlow()
    private val confirmations = Channel<IntentSender>(Channel.BUFFERED)
    val confirm = confirmations.receiveAsFlow()
    private var scanJob: Job? = null
    private var similarJob: Job? = null

    init {
        scan()
    }

    /** Looks again from the index; the shown mode stays, and similar shots are found again only when they show. */
    fun scan() {
        scanJob?.cancel()
        similarJob?.cancel()
        val mode = _state.value.mode
        _state.value = DuplicatesState(mode = mode)
        scanJob = launchCatching(onError = {
            LogSink.write(BuildConfig.DEBUG, "duplicate scan failed", it)
            _state.update { s -> s.copy(scanning = false, error = Words.strings.somethingWentWrongTryAgain) }
        }) {
            val groups = retriever.duplicates(MIN_SIZE)
                .map { g -> g.copy(files = oneEntryPerFile(g.files)) }
                .filter { it.files.size >= 2 }
            // Keep the oldest copy of each group (files arrive oldest first).
            val selected = groups.flatMap { g -> g.files.drop(1).map { it.uri } }.toSet()
            val scanned = retriever.fileCount()
            _state.update {
                val base = it.copy(scanning = false, groups = groups, scannedFiles = scanned)
                if (it.mode == CleanupMode.EXACT) base.copy(selected = selected) else base.copy(parkedSelected = selected)
            }
        }
        if (mode == CleanupMode.SIMILAR) scanSimilar()
    }

    /** Finds similar shots again; nothing in them is selected until the person picks. */
    fun scanSimilar() {
        similarJob?.cancel()
        _state.update { it.copy(scanningSimilar = true, similarError = null) }
        similarJob = launchCatching(onError = {
            LogSink.write(BuildConfig.DEBUG, "duplicate scan failed", it)
            _state.update { s -> s.copy(scanningSimilar = false, similarError = Words.strings.somethingWentWrongTryAgain) }
        }) {
            val groups = retriever.findSimilarPhotos()
                .map { g -> g.copy(files = oneEntryPerFile(g.files)) }
                .filter { it.files.size >= 2 }
            _state.update { it.copy(scanningSimilar = false, similarScanned = true, similarGroups = groups) }
        }
    }

    /** Shows [mode] with its own selection; similar shots are looked for the first time they show, then kept. */
    fun setMode(mode: CleanupMode) {
        val before = _state.value
        if (before.mode == mode || before.deleting) return
        _state.update {
            it.copy(mode = mode, selected = it.parkedSelected, parkedSelected = it.selected, keepOne = false, failed = 0)
        }
        if (mode == CleanupMode.SIMILAR && !before.similarScanned && !before.scanningSimilar) scanSimilar()
    }

    /** Never selects the last unselected copy in a group: deleting every copy would lose the file. */
    fun toggle(uri: String) = _state.update { s ->
        if (uri in s.selected) return@update s.copy(selected = s.selected - uri, keepOne = false)
        val group = s.activeGroups.firstOrNull { files -> files.any { it.uri == uri } }
        val lastCopy = group != null && group.all { it.uri == uri || it.uri in s.selected }
        if (lastCopy) s.copy(keepOne = true) else s.copy(selected = s.selected + uri, keepOne = false)
    }

    /** In each of the shown mode's groups, keeps the one file [strategy] picks and selects every other. */
    fun smartSelect(strategy: KeepStrategy) = _state.update { s ->
        val selected = s.activeGroups.flatMap { files ->
            val keep = keeper(files, strategy)
            files.filter { it.uri != keep.uri }.map { it.uri }
        }.toSet()
        s.copy(selected = selected, keepOne = false)
    }

    fun clearSelection() = _state.update { it.copy(selected = emptySet(), keepOne = false) }

    fun selectedBytes(s: DuplicatesState): Long = when (s.mode) {
        CleanupMode.EXACT -> s.groups.sumOf { g -> g.size * g.files.count { it.uri in s.selected } }
        CleanupMode.SIMILAR -> s.similarGroups.sumOf { g -> g.files.filter { it.uri in s.selected }.sumOf { it.size.coerceAtLeast(0L) } }
    }

    fun deleteSelected() {
        val now = _state.value
        val uris = now.selected.toList()
        if (uris.isEmpty() || now.deleting) return
        _state.update { it.copy(deleting = true, failed = 0) }
        launchCatching(onError = {
            LogSink.write(BuildConfig.DEBUG, "delete failed", it)
            _state.update { s -> s.copy(deleting = false, error = null, failed = uris.size) }
        }) {
            val copies = when (now.mode) {
                // Only copies that still match the kept file go; the rest count as not deleted.
                CleanupMode.EXACT -> retriever.verifiedCopies(now.groups, now.selected)

                // Alike, not the same: each group keeps at least one shot, whatever was selected.
                CleanupMode.SIMILAR -> now.similarGroups.flatMap { g ->
                    if (g.files.all { it.uri in now.selected }) emptyList() else g.files.map { it.uri }.filter { it in now.selected }
                }
            }
            accessService.refresh()
            val result = deleter.deleteOrAsk(copies, accessService.state.value.allFiles, trash = now.mode == CleanupMode.SIMILAR)
            val consent = result.consent
            if (consent == null) finishDelete(uris, result.deleted) else confirmations.send(consent)
        }
    }

    /**
     * Android's confirmation came back. Whatever the person chose, the index is the truth: sync and look again, so
     * no state has to survive the prompt (the process may have died behind it). Cancel is no failure.
     */
    fun onConfirmed() {
        indexer.indexNow()
        scan()
    }

    private fun finishDelete(uris: List<String>, deleted: List<String>) {
        // The next sync drops the deleted files from the index.
        indexer.indexNow()
        val gone = deleted.toSet()
        _state.update { s ->
            val groups = s.groups
                .map { g -> g.copy(files = g.files.filter { it.uri !in gone }) }
                .filter { it.files.size >= 2 }
            val similar = s.similarGroups
                .map { g -> g.copy(files = g.files.filter { it.uri !in gone }) }
                .filter { it.files.size >= 2 }
            val exactUris = groups.flatMapTo(HashSet()) { g -> g.files.map { it.uri } }
            val similarUris = similar.flatMapTo(HashSet()) { g -> g.files.map { it.uri } }
            // A selection keeps only files still shown in its mode: one that left the other mode's groups can't go unseen.
            val (shown, parked) = if (s.mode == CleanupMode.EXACT) exactUris to similarUris else similarUris to exactUris
            s.copy(
                groups = groups,
                similarGroups = similar,
                selected = s.selected.filterTo(HashSet()) { it in shown },
                parkedSelected = s.parkedSelected.filterTo(HashSet()) { it in parked },
                deleting = false,
                failed = uris.size - deleted.size,
            )
        }
    }
}
