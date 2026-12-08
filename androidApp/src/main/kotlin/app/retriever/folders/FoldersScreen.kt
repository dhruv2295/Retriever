package app.retriever.folders

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.retriever.R
import app.retriever.core.FolderNode
import app.retriever.core.FolderSort
import app.retriever.core.Words
import app.retriever.core.motion.MascotMood
import app.retriever.files.folderRoute
import app.retriever.nav.Route
import app.retriever.ui.Format
import app.retriever.ui.components.ConfirmDialog
import app.retriever.ui.components.EmptyState
import app.retriever.ui.components.contentPaddingFor
import app.retriever.ui.components.onRightClick
import app.retriever.ui.components.readingWidth
import org.koin.androidx.compose.koinViewModel

/** [onBack] null: a top-level place (the navigation rail's), with no Back arrow. [onSearch] null hides the bar's Search, when the navigation rail has it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FoldersScreen(
    onNavigate: (Route) -> Unit,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    onSearch: (() -> Unit)? = null,
    vm: FoldersViewModel = koinViewModel(),
) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val (folders, loading, loadFailed, error) = ui
    val snackbar = remember { SnackbarHostState() }
    // Shown first, cleared after: clearing first would change the key and dismiss the snackbar at once.
    LaunchedEffect(error) {
        error?.let {
            snackbar.showSnackbar(it)
            vm.errorShown()
        }
    }
    LaunchedEffect(ui.notice) {
        ui.notice?.let {
            snackbar.showSnackbar(it)
            vm.noticeShown()
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(Words.strings.folders) },
                navigationIcon = {
                    if (onBack != null) {
                        IconButton(onClick = onBack) {
                            Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = Words.strings.back)
                        }
                    }
                },
                actions = {
                    // Search is reachable from every place: here in the bar, or the rail's Search on a wide window.
                    onSearch?.let { IconButton(onClick = it) { Icon(painterResource(R.drawable.ic_search), contentDescription = Words.strings.searchAction) } }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(top = padding.calculateTopPadding())) {
            if (folders.isNotEmpty()) FolderSortChips(ui.sort, vm::setSort, Modifier.readingWidth())
            if (folders.isEmpty() && loading) {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
            } else if (folders.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    EmptyState(
                        title = if (loadFailed) Words.strings.foldersDidntLoad else Words.strings.noFoldersYet,
                        description = if (loadFailed) Words.strings.tryAgainInAMoment else Words.strings.foldersAppearPhone,
                        icon = R.drawable.ic_folder_open,
                        mood = if (loadFailed) MascotMood.TROUBLE else MascotMood.NO_MATCH,
                    )
                }
            } else {
                LazyColumn(contentPadding = contentPaddingFor(padding, includeTop = false), modifier = Modifier.fillMaxSize()) {
                    items(folders, key = { it.path }) { node ->
                        FolderRow(
                            node,
                            onOpen = { onNavigate(folderRoute(node.path)) },
                            onExclude = { vm.exclude(node.path) },
                            onPrioritize = { vm.prioritize(node.path) },
                        )
                    }
                }
            }
        }
    }
}

/** How the folders are ordered, one chip each, in a row that scrolls on a narrow window. */
@Composable
internal fun FolderSortChips(sort: FolderSort, onSort: (FolderSort) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SORT_ORDER.forEach { option ->
            FilterChip(selected = sort == option, onClick = { onSort(option) }, label = { Text(option.label()) })
        }
    }
}

private val SORT_ORDER = listOf(FolderSort.SMART, FolderSort.RECENT, FolderSort.LARGEST, FolderSort.MOST_FILES, FolderSort.NAME)

private fun FolderSort.label(): String = when (this) {
    FolderSort.SMART -> Words.strings.sortSmart
    FolderSort.RECENT -> Words.strings.sortRecent
    FolderSort.LARGEST -> Words.strings.sortLargest
    FolderSort.MOST_FILES -> Words.strings.sortMostFiles
    FolderSort.NAME -> Words.strings.sortName
}

/**
 * A folder's name as a row shows it: a joined chain reads "media/com.whatsapp"; an app's media, the app's own name, as
 * core sets it; files at the root, "Top level".
 */
internal val FolderNode.label: String get() = name.ifEmpty { Words.strings.topLevel }

/** "3 folders · 120 files · 1.2 GB · 12 Oct 2026": what is under it, and when it last changed. */
internal fun folderSupporting(node: FolderNode): String {
    val summary = Words.strings.folderSummary(node.subfolderCount, node.files, if (node.bytes > 0) Format.bytes(node.bytes) else "")
    return if (node.latestModified > 0) summary + SEPARATOR + Format.date(node.latestModified) else summary
}

private const val SEPARATOR = " · "

/**
 * A folder in the tree: Folders' rows, and a folder's subfolders in Browse. Its menu offers "Process this folder first"
 * ([onPrioritize]) and stops searching it, after asking ([onExclude]); with neither, there is no menu.
 */
@Composable
internal fun FolderRow(
    node: FolderNode,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    onExclude: (() -> Unit)? = null,
    onPrioritize: (() -> Unit)? = null,
) {
    var showMenu by remember { mutableStateOf(false) }
    var confirming by rememberSaveable { mutableStateOf(false) }
    val name = node.label
    if (confirming && onExclude != null) {
        ConfirmDialog(
            title = Words.strings.stopSearchingAsk(name),
            message = Words.strings.stopSearchingMessage(node.files, name),
            confirmLabel = Words.strings.stopSearching,
            onConfirm = {
                confirming = false
                onExclude()
            },
            onDismiss = { confirming = false },
        )
    }

    val menu = if (onExclude != null || onPrioritize != null) ({ showMenu = true }) else null

    ListItem(
        headlineContent = { Text(name, maxLines = 1, overflow = TextOverflow.MiddleEllipsis) },
        supportingContent = {
            Column {
                Text(folderSupporting(node), maxLines = 1, overflow = TextOverflow.Ellipsis)
                node.subtitlePath?.let {
                    Text(
                        it,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                    )
                }
            }
        },
        leadingContent = {
            Icon(
                painterResource(R.drawable.ic_folder),
                contentDescription = null,
                tint = if (node.isMediaHeavy) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        trailingContent = menu?.let {
            {
                Box {
                    IconButton(onClick = it) {
                        Icon(painterResource(R.drawable.ic_more_vert), contentDescription = Words.strings.moreOptionsFor(name))
                    }
                    DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                        onPrioritize?.let { prioritize ->
                            DropdownMenuItem(
                                text = { Text(Words.strings.processFolderFirst) },
                                onClick = {
                                    showMenu = false
                                    prioritize()
                                },
                            )
                        }
                        if (onExclude != null) {
                            DropdownMenuItem(
                                text = { Text(EXCLUDE_LABEL) },
                                onClick = {
                                    showMenu = false
                                    confirming = true
                                },
                            )
                        }
                    }
                }
            }
        },
        modifier = modifier
            .readingWidth()
            .heightIn(min = 56.dp)
            .onRightClick { menu?.invoke() }
            .combinedClickable(onLongClickLabel = menu?.let { Words.strings.moreOptions }, onLongClick = menu, onClick = onOpen),
    )
}

private val EXCLUDE_LABEL: String get() = Words.strings.stopSearchingThisFolder
