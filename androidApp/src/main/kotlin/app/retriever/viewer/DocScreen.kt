package app.retriever.viewer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.retriever.R
import app.retriever.core.DocKind
import app.retriever.core.Words
import app.retriever.core.motion.MascotMood
import app.retriever.nav.DocRoute
import app.retriever.nav.Route
import app.retriever.starred.StarFailureEffect
import app.retriever.starred.StarHolder
import app.retriever.ui.components.EmptyState
import app.retriever.ui.components.nameHighlighted
import app.retriever.ui.components.readingWidth
import app.retriever.ui.tabular
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf

/**
 * The in-app reader: a text file in its own format (Markdown, HTML, CSV, JSON, code) read straight from the file, or the
 * text the index holds for an office document, opened on the paragraph that matched. Find, formatted/raw and Copy sit
 * in the bar.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DocScreen(route: DocRoute, onBack: () -> Unit, replace: (Route) -> Unit, modifier: Modifier = Modifier, pane: PaneExpand? = null) {
    val context = LocalContext.current
    val vm = koinViewModel<DocViewModel> { parametersOf(route) }
    val ui by vm.ui.collectAsStateWithLifecycle()
    val stars = koinViewModel<StarHolder>().stars
    val snackbar = remember { SnackbarHostState() }
    StarFailureEffect(stars, snackbar)
    LaunchedEffect(vm) { vm.messages.collect { snackbar.showSnackbar(it) } }
    val openWith = { Opener.view(context, route.uri, route.mime) }
    val reader = rememberDocReader(route.uri)
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val copy = { text: String ->
        scope.launch { copyText(clipboard, route.name, text, snackbar) }
        Unit
    }
    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            Column {
                ViewerTopBar(route.name, route.uri, stars, onBack, pane = pane, switch = reader.wrapSwitch(ui), extraActions = { DocActions(ui, reader, copy) })
                if (reader.finding && docText(ui) != null) {
                    FindField(reader.draft, onChange = { reader.draft = it }, placeholder = Words.strings.searchInDoc, onClose = reader::toggleFind)
                }
            }
        },
        bottomBar = { ViewerStepBar(route.uri, replace) },
    ) { padding ->
        DocContent(ui, padding, openWith, vm::processNow, reader.rawMode, reader.find, reader.wrap, reader.scripts, onRunScripts = { reader.scripts = true })
    }
}

// ponytail: Wrap lines holds from file to file until the app restarts; a Prefs field if it should outlast that.
private val wrapLines = mutableStateOf(false)

/**
 * The reader's own controls, kept across rotation: formatted or raw, Find with what is typed in it, and whether an HTML
 * page's scripts run (asked for each time it is opened). Code lines wrap or not for every file alike.
 */
@Stable
internal class DocReader(
    raw: MutableState<Boolean>,
    finding: MutableState<Boolean>,
    draft: MutableState<String>,
    scripts: MutableState<Boolean> = mutableStateOf(false),
) {
    var rawMode by raw
    var finding by finding
    var draft by draft
    var scripts by scripts
    var wrap by wrapLines

    /** What Find searches for; empty while Find is closed. */
    val find: String get() = if (finding) draft.trim() else ""

    fun toggleFind() {
        finding = !finding
        if (!finding) draft = ""
    }

    /** Wrap lines, for the bar, while [ui] shows as code; null otherwise. */
    fun wrapSwitch(ui: DocUi): BarSwitch? {
        val kind = (ui as? DocUi.Rich)?.kind ?: return null
        if (kind != DocKind.JSON && kind != DocKind.CODE && !(rawMode && kind.supportsRawToggle)) return null
        return BarSwitch(Words.strings.wrapLines, R.drawable.ic_wrap_text, wrap) { wrap = !wrap }
    }
}

@Composable
internal fun rememberDocReader(uri: String): DocReader {
    // The reader opens formatted, with Find closed.
    val raw = rememberSaveable(uri) { mutableStateOf(false) }
    val finding = rememberSaveable(uri) { mutableStateOf(false) }
    val draft = rememberSaveable(uri) { mutableStateOf("") }
    val scripts = rememberSaveable(uri) { mutableStateOf(false) }
    return remember(raw, finding, draft, scripts) { DocReader(raw, finding, draft, scripts) }
}

/** The document's whole text, for Copy; null until there is some. */
internal fun docText(ui: DocUi): String? = when (ui) {
    is DocUi.Rich -> ui.rawText
    is DocUi.Text -> ui.paragraphs.joinToString("\n\n")
    else -> null
}

/** Find in document, formatted/raw (a code icon while formatted, an eye while raw) and Copy text, once there is text. */
@Composable
internal fun RowScope.DocActions(ui: DocUi, reader: DocReader, onCopy: (String) -> Unit) {
    val text = docText(ui) ?: return
    IconButton(onClick = reader::toggleFind) { Icon(painterResource(R.drawable.ic_search), contentDescription = Words.strings.searchInDoc) }
    if (ui is DocUi.Rich && ui.kind.supportsRawToggle) {
        IconButton(onClick = { reader.rawMode = !reader.rawMode }) {
            if (reader.rawMode) {
                Icon(painterResource(R.drawable.ic_visibility), contentDescription = Words.strings.renderedView)
            } else {
                Icon(painterResource(R.drawable.ic_code), contentDescription = Words.strings.rawView)
            }
        }
    }
    IconButton(onClick = { onCopy(text) }) { Icon(painterResource(R.drawable.ic_content_copy), contentDescription = Words.strings.copyDocument) }
}

/**
 * [onProcessNow]: read the file next, offered first for a file still waiting; without it, opening elsewhere is.
 * [rawMode]: a rich document's source instead of its formatted view. [find]: Find's text, marked instead of the search
 * the file was opened from. [wrap]: code lines fold to the width. [scripts]: an HTML page's scripts run, once
 * [onRunScripts] asked.
 */
@Composable
internal fun DocContent(
    ui: DocUi,
    padding: PaddingValues,
    openWith: () -> Unit,
    onProcessNow: (() -> Unit)? = null,
    rawMode: Boolean = false,
    find: String = "",
    wrap: Boolean = false,
    scripts: Boolean = false,
    onRunScripts: () -> Unit = {},
) {
    when (ui) {
        DocUi.Loading -> Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }

        DocUi.NotReadYet -> Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
            if (onProcessNow == null) {
                EmptyState(
                    Words.strings.notProcessedThisYet,
                    Words.strings.waitingItsTurn,
                    R.drawable.ic_history,
                    action = Words.strings.openInAnotherApp to openWith,
                )
            } else {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EmptyState(
                        Words.strings.notProcessedThisYet,
                        Words.strings.waitingItsTurn,
                        R.drawable.ic_history,
                        action = Words.strings.processNow to onProcessNow,
                    )
                    OutlinedButton(onClick = openWith) { Text(Words.strings.openInAnotherApp) }
                }
            }
        }

        DocUi.Empty -> Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
            EmptyState(
                Words.strings.noTextFound,
                Words.strings.scanOrPictures,
                R.drawable.ic_warning_amber,
                action = Words.strings.openInAnotherApp to openWith,
            )
        }

        DocUi.Failed -> Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
            EmptyState(
                Words.strings.couldntOpenFile,
                Words.strings.maybeMovedOrDeleted,
                R.drawable.ic_warning_amber,
                action = Words.strings.openInAnotherApp to openWith,
                mood = MascotMood.TROUBLE,
            )
        }

        is DocUi.Rich -> Box(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) {
            RichDoc(ui, padding, rawMode, find, wrap, scripts, onRunScripts)
        }

        is DocUi.Text -> Box(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) { IndexedText(ui, padding, find) }
    }
}

/** The index's text in paragraphs at a readable measure, under its section headings (an office file's slides and sheets). */
@Composable
private fun IndexedText(ui: DocUi.Text, padding: PaddingValues, find: String) {
    val finder = remember(find) { DocFinder(find) }
    val matches = remember(ui, finder) { if (find.isBlank()) ui.matches else ui.paragraphs.indices.filter { finder.hits(ui.paragraphs[it]) } }
    val colors = MaterialTheme.colorScheme
    val mark = colors.primaryContainer
    val style = remember(mark) { SpanStyle(background = mark, fontWeight = FontWeight.Bold) }
    FindableList(ui.paragraphs.size, matches, ui.matchIndex, padding, find.isNotBlank(), "text", spacing = 16.dp) { i, _ ->
        val text = ui.paragraphs[i]
        val shown = remember(text, ui.query, finder, style) {
            if (find.isBlank()) nameHighlighted(text, ui.query, style) else finder.marked(text, style)
        }
        val section = ui.sections.getOrNull(i)?.takeIf { it.isNotBlank() && it != ui.sections.getOrNull(i - 1) }
        Column(Modifier.readingWidth(680.dp).padding(horizontal = 16.dp)) {
            if (section != null) {
                Text(
                    section.replaceFirstChar { it.titlecase() },
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.primary,
                    modifier = Modifier.padding(top = if (i == 0) 0.dp else 8.dp),
                )
                HorizontalDivider(Modifier.padding(top = 4.dp, bottom = 8.dp), color = colors.outlineVariant)
            }
            Text(shown, style = MaterialTheme.typography.bodyLarge)
        }
    }
}

/** The floating pill of the readers' match steppers: [label] between Previous ([step] -1) and Next (1). */
@Composable
internal fun MatchPill(label: String, canStep: Boolean, step: (Int) -> Unit, modifier: Modifier = Modifier) {
    Surface(modifier.padding(16.dp), shape = MaterialTheme.shapes.extraLarge, tonalElevation = 3.dp, shadowElevation = 3.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { step(-1) }, enabled = canStep) {
                Icon(painterResource(R.drawable.ic_expand_less), contentDescription = Words.strings.previousMatch)
            }
            Text(
                label,
                style = MaterialTheme.typography.labelLarge.tabular(),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            IconButton(onClick = { step(1) }, enabled = canStep) {
                Icon(painterResource(R.drawable.ic_expand_more), contentDescription = Words.strings.nextMatch)
            }
        }
    }
}
