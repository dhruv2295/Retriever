package app.retriever.folders

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.retriever.BuildConfig
import app.retriever.core.FolderNode
import app.retriever.core.FolderSort
import app.retriever.core.Retriever
import app.retriever.core.Words
import app.retriever.diagnostics.LogSink
import app.retriever.indexing.IndexService
import app.retriever.ui.launchCatching
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * [loadFailed]: the list never loaded, so the empty state says that instead of "no folders".
 * [error]: one line for the snackbar, cleared by [FoldersViewModel.errorShown]; [notice], the same for news that is not
 * a failure ("Processing this folder next"), cleared by [FoldersViewModel.noticeShown].
 */
data class FoldersUi(
    /** The top of the folder tree; each opens on its own subfolders and files. */
    val folders: List<FolderNode> = emptyList(),
    val loading: Boolean = true,
    val loadFailed: Boolean = false,
    val error: String? = null,
    val sort: FolderSort = FolderSort.SMART,
    val notice: String? = null,
)

/**
 * The top of the folder tree, read again whenever files change (a delete or an exclusion in a folder's own list
 * included), so coming Back shows it as it is. The sort is kept in [saved], so it survives rotation and process death.
 */
class FoldersViewModel(private val retriever: Retriever, private val indexer: IndexService, private val saved: SavedStateHandle) : ViewModel() {
    private val sort = saved.getStateFlow(SORT, FolderSort.SMART.name)
    private val _ui = MutableStateFlow(FoldersUi(sort = sortOf(sort.value)))
    val ui: StateFlow<FoldersUi> = _ui.asStateFlow()

    init {
        viewModelScope.launch {
            combine(retriever.fileRevision, sort) { _, s -> sortOf(s) }.collectLatest { load(it) }
        }
    }

    fun setSort(value: FolderSort) {
        if (value == _ui.value.sort) return
        _ui.update { it.copy(sort = value) }
        saved[SORT] = value.name
    }

    private suspend fun load(order: FolderSort) {
        try {
            val folders = retriever.folderTree(parent = null, sort = order)
            _ui.update { it.copy(folders = folders, sort = order, loading = false, loadFailed = false) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(e, Words.strings.couldntLoadYourFolders, loadFailed = _ui.value.folders.isEmpty())
        }
    }

    private fun fail(e: Exception, message: String, loadFailed: Boolean = false) {
        LogSink.write(BuildConfig.DEBUG, "FoldersViewModel", e)
        _ui.update { it.copy(loading = false, loadFailed = loadFailed, error = message) }
    }

    fun errorShown() = _ui.update { it.copy(error = null) }

    fun noticeShown() = _ui.update { it.copy(notice = null) }

    /** The changed exclude list makes the next sync a full scan, which forgets the folder's files. */
    fun exclude(folder: String) {
        launchCatching(onError = { fail(it, Words.strings.couldntStopSearchingFolder) }) {
            retriever.updatePrefs { it.copy(excludedFolders = it.excludedFolders + folder) }
            indexer.indexNow()
            load(_ui.value.sort)
        }
    }

    /** "Process this folder first": its files go to the front of the reading queue, and reading starts now. */
    fun prioritize(folder: String) {
        launchCatching(onError = { fail(it, Words.strings.somethingWentWrongTryAgain) }) {
            retriever.prioritizeFolder(folder)
            indexer.indexNow()
            _ui.update { it.copy(notice = Words.strings.folderPrioritized) }
        }
    }

    private companion object {
        const val SORT = "folders.sort"

        fun sortOf(name: String) = FolderSort.entries.firstOrNull { it.name == name } ?: FolderSort.SMART
    }
}
