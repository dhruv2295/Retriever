package app.retriever.duplicates

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.retriever.R
import app.retriever.core.SourceFile
import app.retriever.core.Words
import app.retriever.core.motion.MascotMood
import app.retriever.motion.Mascot
import app.retriever.nav.Route
import app.retriever.ui.Format
import app.retriever.ui.components.ConfirmDialog
import app.retriever.ui.components.EmptyState
import app.retriever.ui.components.FileRow
import app.retriever.ui.components.ThumbCell
import app.retriever.ui.components.contentPaddingFor
import app.retriever.ui.components.readingWidth
import app.retriever.viewer.Opener
import org.koin.androidx.compose.koinViewModel

@Composable
fun DuplicatesScreen(onNavigate: (Route) -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier, vm: DuplicatesViewModel = koinViewModel()) {
    val s by vm.state.collectAsStateWithLifecycle()
    var confirming by rememberSaveable { mutableStateOf(false) }
    val confirmLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        vm.onConfirmed()
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(vm, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            vm.confirm.collect { confirmLauncher.launch(IntentSenderRequest.Builder(it).build()) }
        }
    }
    val context = LocalContext.current
    DuplicatesContent(
        s,
        selectedBytes = vm.selectedBytes(s),
        onBack = onBack,
        onSetMode = vm::setMode,
        onToggle = vm::toggle,
        onSmartSelect = vm::smartSelect,
        onClearSelection = vm::clearSelection,
        onRetry = { if (s.mode == CleanupMode.SIMILAR) vm.scanSimilar() else vm.scan() },
        onOpen = { Opener.open(context, it, "", onNavigate) },
        onDelete = { confirming = true },
        modifier = modifier,
    )

    if (confirming) {
        ConfirmDialog(
            title = Words.strings.deleteFilesTitle,
            message = Words.strings.deleteFilesMessage(s.selected.size.toLong()),
            confirmLabel = Words.strings.delete,
            onConfirm = {
                confirming = false
                vm.deleteSelected()
            },
            onDismiss = { confirming = false },
        )
    }
}

/**
 * The cleanup screen for state [s]: exact copies or similar shots, each group's files to tick, and Delete for the
 * ticked ones ([selectedBytes] in all). [onOpen] looks at a file before it goes; [onRetry] looks again after a failure.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DuplicatesContent(
    s: DuplicatesState,
    selectedBytes: Long,
    onBack: () -> Unit,
    onSetMode: (CleanupMode) -> Unit,
    onToggle: (String) -> Unit,
    onSmartSelect: (KeepStrategy) -> Unit,
    onClearSelection: () -> Unit,
    onRetry: () -> Unit,
    onOpen: (SourceFile) -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val similar = s.mode == CleanupMode.SIMILAR
    val loading = if (similar) s.scanningSimilar || (!s.similarScanned && s.similarError == null) else s.scanning
    val failedToLook = if (similar) s.similarError else s.error
    val hasGroups = if (similar) s.similarGroups.isNotEmpty() else s.groups.isNotEmpty()
    val ready = !loading && failedToLook == null && hasGroups
    val reclaimable = if (similar) s.similarGroups.sumOf { it.wastedBytes } else s.groups.sumOf { it.wastedBytes }
    val selectedCount = s.selected.size

    Scaffold(
        modifier = modifier,
        topBar = {
            Column {
                TopAppBar(
                    title = { Text(Words.strings.duplicates) },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = Words.strings.back)
                        }
                    },
                    actions = {
                        if (ready) {
                            SmartSelectMenu(
                                enabled = !s.deleting,
                                canClear = s.selected.isNotEmpty(),
                                onKeep = onSmartSelect,
                                onClear = onClearSelection,
                            )
                        }
                    },
                )
                SingleChoiceSegmentedButtonRow(Modifier.readingWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    val modes = CleanupMode.entries
                    modes.forEachIndexed { i, mode ->
                        SegmentedButton(
                            selected = s.mode == mode,
                            onClick = { onSetMode(mode) },
                            shape = SegmentedButtonDefaults.itemShape(i, modes.size),
                            enabled = !s.deleting,
                        ) {
                            Text(if (mode == CleanupMode.EXACT) Words.strings.exactCopies else Words.strings.similarShots)
                        }
                    }
                }
            }
        },
        bottomBar = {
            if (ready) {
                Surface(tonalElevation = 3.dp) {
                    Column(
                        Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (s.keepOne) {
                            Text(Words.strings.keepOneCopy, style = MaterialTheme.typography.bodyMedium)
                        }
                        if (s.failed > 0) {
                            Text(
                                Words.strings.filesCouldntBeDeleted(s.failed.toLong()),
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        Button(
                            onClick = onDelete,
                            enabled = selectedCount > 0 && !s.deleting,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(Words.strings.deleteSelected(selectedCount.toLong(), Format.bytes(selectedBytes)))
                        }
                    }
                }
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) {
            val listPadding = contentPaddingFor(PaddingValues(bottom = padding.calculateBottomPadding()))
            when {
                loading -> Column(
                    Modifier.readingWidth().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Mascot(MascotMood.WALKING, Modifier.align(Alignment.CenterHorizontally).width(160.dp))
                    Text(
                        if (similar) Words.strings.lookingForSimilarShots else Words.strings.lookingForCopiesEllipsis,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }

                failedToLook != null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    EmptyState(
                        title = Words.strings.couldntLookForDuplicates,
                        description = failedToLook,
                        icon = R.drawable.ic_warning_amber,
                        action = Words.TRY_AGAIN to onRetry,
                        mood = MascotMood.TROUBLE,
                    )
                }

                !hasGroups -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (similar) {
                        EmptyState(
                            title = Words.strings.noSimilarShotsFound,
                            description = Words.strings.similarShotsHint,
                            icon = R.drawable.ic_image,
                            mood = MascotMood.NO_MATCH,
                        )
                    } else {
                        EmptyState(
                            title = Words.strings.noDuplicatesFound,
                            description = Words.strings.comparedFiles(s.scannedFiles),
                            icon = R.drawable.ic_content_copy,
                            mood = MascotMood.NO_MATCH,
                        )
                    }
                }

                similar -> LazyColumn(contentPadding = listPadding, modifier = Modifier.fillMaxSize()) {
                    item { ReclaimableHeader(reclaimable) }
                    s.similarGroups.forEach { g ->
                        item(key = "s" + g.files.first().uri) {
                            Column(Modifier.readingWidth()) {
                                GroupHeader(Words.strings.similarShotsCount(g.files.size.toLong()))
                                LazyRow(
                                    contentPadding = PaddingValues(horizontal = 16.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    items(g.files, key = { it.uri }) { file ->
                                        SimilarShot(
                                            file = file,
                                            checked = file.uri in s.selected,
                                            onToggle = { onToggle(file.uri) },
                                            onOpen = { onOpen(file) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                else -> LazyColumn(contentPadding = listPadding, modifier = Modifier.fillMaxSize()) {
                    item { ReclaimableHeader(reclaimable) }
                    s.groups.forEach { g ->
                        item(key = "h" + g.files.first().uri) {
                            GroupHeader(Words.strings.copiesEach(g.files.size.toLong(), Format.bytes(g.size)), Modifier.readingWidth())
                        }
                        items(g.files, key = { it.uri }) { file ->
                            val checked = file.uri in s.selected
                            // The row is the one toggle, so TalkBack reads the file name with the state.
                            FileRow(
                                file = file,
                                modifier = Modifier.readingWidth().semantics {
                                    role = Role.Checkbox
                                    toggleableState = ToggleableState(checked)
                                },
                                subtitle = file.folder + " · " + Format.date(file.modifiedAt),
                                leading = { Checkbox(checked = checked, onCheckedChange = null) },
                                // Look before deleting: copies often have identical thumbnails.
                                trailing = { OpenButton(file) { onOpen(file) } },
                                onClickLabel = if (checked) Words.strings.deselect else Words.strings.select,
                                onClick = { onToggle(file.uri) },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** "Smart select": keep one file of every group by a rule and select the rest, or clear the selection. */
@Composable
private fun SmartSelectMenu(enabled: Boolean, canClear: Boolean, onKeep: (KeepStrategy) -> Unit, onClear: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }, enabled = enabled) { Text(Words.strings.smartSelect) }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            listOf(
                KeepStrategy.OLDEST to Words.strings.keepOldest,
                KeepStrategy.NEWEST to Words.strings.keepNewest,
                KeepStrategy.LARGEST to Words.strings.keepLargest,
            ).forEach { (strategy, label) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = {
                        expanded = false
                        onKeep(strategy)
                    },
                )
            }
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(Words.strings.clearSelection) },
                enabled = canClear,
                onClick = {
                    expanded = false
                    onClear()
                },
            )
        }
    }
}

@Composable
private fun ReclaimableHeader(bytes: Long) {
    Text(
        Words.strings.couldBeFreed(Format.bytes(bytes)),
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.readingWidth().padding(16.dp),
    )
}

@Composable
private fun GroupHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
    )
}

@Composable
private fun OpenButton(file: SourceFile, onOpen: () -> Unit) {
    IconButton(onClick = onOpen) {
        Icon(painterResource(R.drawable.ic_open_in_new), contentDescription = Words.strings.openNamed(file.name))
    }
}

/** One shot of a similar group: a large selectable picture, its size and capture date, and a button to look closer. */
@Composable
private fun SimilarShot(file: SourceFile, checked: Boolean, onToggle: () -> Unit, onOpen: () -> Unit) {
    Column(Modifier.width(SHOT_WIDTH)) {
        ThumbCell(
            file = file,
            onClick = onToggle,
            requestSize = SHOT_WIDTH,
            modifier = Modifier.fillMaxWidth(),
            selected = checked,
            onLongClick = onOpen,
            onLongClickLabel = Words.strings.openNamed(file.name),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(top = 4.dp)) {
                Text(Format.bytes(file.size), style = MaterialTheme.typography.labelLarge, maxLines = 1)
                Text(
                    Format.date(file.takenAt ?: file.modifiedAt),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            // Look before deleting: alike shots differ in the details a thumbnail hides.
            OpenButton(file, onOpen)
        }
    }
}

private val SHOT_WIDTH = 160.dp
