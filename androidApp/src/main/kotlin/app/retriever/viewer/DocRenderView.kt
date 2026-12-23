package app.retriever.viewer

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.retriever.R
import app.retriever.core.CsvTable
import app.retriever.core.DocKind
import app.retriever.core.MdBlock
import app.retriever.core.MdSpan
import app.retriever.core.TokenKind
import app.retriever.core.Words
import app.retriever.core.codeLines
import app.retriever.core.columnChars
import app.retriever.core.highlightTerms
import app.retriever.core.htmlHasScripts
import app.retriever.core.maxLineNumber
import app.retriever.core.parseCsv
import app.retriever.core.parseMarkdown
import app.retriever.core.plainText
import app.retriever.core.prettyJson
import app.retriever.core.tokenizeCodeLine
import app.retriever.core.wrapHtmlForOfflinePreview
import app.retriever.ui.components.contentPaddingFor
import app.retriever.ui.components.readingWidth
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream

// The reader's formatted views of a text file: Markdown, HTML, CSV, JSON, code and plain text, each with Find.

/** The words Find marks: the query's highlightable words, or the typed text itself when it has none; matched ignoring case. */
internal data class DocFinder(val query: String) {
    val terms: List<String> = highlightTerms(query).map { it.lowercase() }.filter { it.isNotEmpty() }.distinct()
        .ifEmpty { listOfNotNull(query.trim().lowercase().takeIf { it.isNotEmpty() }) }

    fun hits(text: String): Boolean = terms.any { text.contains(it, ignoreCase = true) }

    /** Where the terms occur in [text], in order and not overlapping. */
    fun ranges(text: String): List<IntRange> {
        if (terms.isEmpty()) return emptyList()
        val found = ArrayList<IntRange>()
        for (term in terms) {
            var at = text.indexOf(term, ignoreCase = true)
            while (at >= 0) {
                found += at until at + term.length
                at = text.indexOf(term, at + term.length, ignoreCase = true)
            }
        }
        found.sortBy { it.first }
        val merged = ArrayList<IntRange>(found.size)
        for (r in found) {
            val last = merged.lastOrNull()
            if (last != null && r.first <= last.last + 1) merged[merged.size - 1] = last.first..maxOf(last.last, r.last) else merged += r
        }
        return merged
    }

    /** [text] with the terms in [style]. */
    fun marked(text: String, style: SpanStyle): AnnotatedString = buildAnnotatedString {
        append(text)
        ranges(text).forEach { addStyle(style, it.first, it.last + 1) }
    }
}

private const val COLUMN_SAMPLE_ROWS = 200

private const val PARAGRAPH_PIECE = 4_000

/** Plain text as paragraphs split at blank lines; a long run without one is cut at line ends into readable pieces. */
internal fun plainParagraphs(text: String): List<String> {
    val out = ArrayList<String>()
    text.replace("\r\n", "\n").replace('\r', '\n').split(Regex("\n[ \t]*\n")).forEach { para ->
        val trimmed = para.trim('\n')
        if (trimmed.isBlank()) return@forEach
        if (trimmed.length <= PARAGRAPH_PIECE) {
            out += trimmed
            return@forEach
        }
        val piece = StringBuilder()
        trimmed.split('\n').forEach { line ->
            if (piece.isNotEmpty() && piece.length + line.length > PARAGRAPH_PIECE) {
                out += piece.toString()
                piece.clear()
            }
            if (piece.isNotEmpty()) piece.append('\n')
            piece.append(line)
            while (piece.length > PARAGRAPH_PIECE) {
                out += piece.substring(0, PARAGRAPH_PIECE)
                piece.delete(0, PARAGRAPH_PIECE)
            }
        }
        if (piece.isNotEmpty()) out += piece.toString()
    }
    return out
}

/**
 * A rich document's formatted view, or its source when [rawMode]; [find] is the Find bar's text, else the search the
 * file was opened from is marked. [padding] is the scaffold's, its top already taken by the caller. [wrap] folds code
 * lines to the width; [scripts] runs an HTML page's own scripts, asked for with [onRunScripts].
 */
@Composable
internal fun RichDoc(ui: DocUi.Rich, padding: PaddingValues, rawMode: Boolean, find: String, wrap: Boolean, scripts: Boolean, onRunScripts: () -> Unit) {
    val finder = remember(find, ui.query) { DocFinder(find.ifBlank { ui.query }) }
    val searching = find.isNotBlank()
    val raw = rawMode && ui.kind.supportsRawToggle
    val table = remember(ui.rawText, ui.kind) { if (ui.kind == DocKind.CSV) parseCsv(ui.rawText) else null }
    val scripted = remember(ui.rawText, ui.kind) { ui.kind == DocKind.HTML && htmlHasScripts(ui.rawText) }
    Column(Modifier.fillMaxSize()) {
        if (ui.truncated || (!raw && table?.truncated == true)) TruncatedBanner()
        if (scripted && !raw && !scripts) NoticeBanner(Words.strings.scriptsOff, Words.strings.runScripts to onRunScripts)
        Box(Modifier.weight(1f)) {
            when {
                raw -> CodeView(ui.rawText, ui.kind == DocKind.JSON, finder, searching, padding, "raw", wrap)
                ui.kind == DocKind.MARKDOWN -> MarkdownView(ui.rawText, finder, searching, padding)
                ui.kind == DocKind.HTML -> HtmlPreview(ui.rawText, find, padding, scripts)
                ui.kind == DocKind.CSV && table != null -> CsvView(table, finder, searching, padding)
                ui.kind == DocKind.JSON -> CodeView(remember(ui.rawText) { prettyJson(ui.rawText) }, true, finder, searching, padding, "json", wrap)
                ui.kind == DocKind.CODE -> CodeView(ui.rawText, false, finder, searching, padding, "code", wrap)
                else -> PlainView(ui.rawText, finder, searching, padding)
            }
        }
    }
}

/** "Showing the start of a large file", above a preview that was cut. */
@Composable
internal fun TruncatedBanner() = NoticeBanner(Words.strings.previewTruncated)

/** A line of notice above a preview, with an optional [action] button at its end. */
@Composable
private fun NoticeBanner(text: String, action: Pair<String, () -> Unit>? = null) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = if (action == null) 8.dp else 0.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_info), contentDescription = null, modifier = Modifier.size(18.dp))
            Text(
                text,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.weight(1f).padding(start = 8.dp),
            )
            if (action != null) TextButton(onClick = action.second) { Text(action.first) }
        }
    }
}

/**
 * The readers' scrolling list with Find: [count] items, [matches] the ones holding the search, opened on [initial]. The
 * match pill steps through them; a new search jumps to its first match from where the reader is. [wide] content scrolls
 * sideways as one, under an optional [header] that stays put (a table's). [key] tells views apart, so each keeps its place.
 * The caller already sits below the top bar, so only [padding]'s sides and bottom pad the list.
 */
@Composable
internal fun FindableList(
    count: Int,
    matches: List<Int>,
    initial: Int,
    padding: PaddingValues,
    searching: Boolean,
    key: String,
    wide: Boolean = false,
    spacing: Dp = 0.dp,
    header: (@Composable () -> Unit)? = null,
    item: @Composable (index: Int, current: Boolean) -> Unit,
) {
    var at by rememberSaveable(key) { mutableIntStateOf(initial) }
    val list = rememberSaveable(key, saver = LazyListState.Saver) { LazyListState(initial.coerceIn(0, maxOf(0, count - 1))) }
    val scope = rememberCoroutineScope()
    var lastMatches by remember(key) { mutableStateOf(matches) }
    LaunchedEffect(matches) {
        if (matches == lastMatches) return@LaunchedEffect
        lastMatches = matches
        val top = list.firstVisibleItemIndex
        val next = matches.firstOrNull { it >= top } ?: matches.firstOrNull() ?: return@LaunchedEffect
        at = next
        list.scrollToItem(next)
    }
    val bar = matches.isNotEmpty() || searching
    val contentPadding = contentPaddingFor(padding, if (bar) 88.dp else 16.dp, includeTop = false)
    Box(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val viewport = maxWidth
            val sideways = rememberScrollState()
            Column(Modifier.fillMaxSize().then(if (wide) Modifier.horizontalScroll(sideways) else Modifier)) {
                header?.invoke()
                SelectionContainer(Modifier.weight(1f)) {
                    LazyColumn(state = list, contentPadding = contentPadding, verticalArrangement = Arrangement.spacedBy(spacing)) {
                        items(count) { i ->
                            Box(if (wide) Modifier.widthIn(min = viewport) else Modifier.fillMaxWidth()) {
                                item(i, i == at && matches.isNotEmpty())
                            }
                        }
                    }
                }
            }
        }
        if (bar) {
            val step = { by: Int ->
                // From the reader's place after a hand scroll; while the current match is on screen, from it, since the
                // end of the list can't scroll a match to the top.
                val from = if (list.layoutInfo.visibleItemsInfo.any { it.index == at }) at else list.firstVisibleItemIndex
                stepMatch(matches, from, by)?.let {
                    at = it
                    scope.launch { list.animateScrollToItem(it) }
                }
            }
            val position = matches.indexOf(at) + 1
            MatchPill(
                if (position > 0) Words.strings.matchOf(position, matches.size) else Words.strings.matchCount(matches.size.toLong()),
                canStep = matches.size > 1,
                step = { step(it) },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = padding.calculateBottomPadding()),
            )
        }
    }
}

/** The search's words marked in [this]: the match tint over whatever else styles them. */
private fun AnnotatedString.Builder.markFound(text: String, finder: DocFinder, mark: SpanStyle) {
    finder.ranges(text).forEach { addStyle(mark, it.first, it.last + 1) }
}

@Composable
private fun findMark(): SpanStyle {
    val colors = MaterialTheme.colorScheme
    return remember(colors.primaryContainer, colors.onPrimaryContainer) {
        SpanStyle(background = colors.primaryContainer, color = colors.onPrimaryContainer, fontWeight = FontWeight.Bold)
    }
}

/** A tint per token kind from the theme, so code reads the same in light and dark; plain text keeps the line's own color. */
@Composable
private fun tokenStyles(isJson: Boolean): Map<TokenKind, SpanStyle> {
    val c = MaterialTheme.colorScheme
    return remember(c, isJson) {
        mapOf(
            TokenKind.KEYWORD to if (isJson) SpanStyle(color = c.secondary) else SpanStyle(color = c.primary, fontWeight = FontWeight.SemiBold),
            TokenKind.STRING to SpanStyle(color = c.tertiary),
            TokenKind.NUMBER to SpanStyle(color = c.secondary),
            TokenKind.COMMENT to SpanStyle(color = c.onSurfaceVariant, fontStyle = FontStyle.Italic),
            TokenKind.KEY to SpanStyle(color = c.primary),
        )
    }
}

private fun tintedLine(line: String, isJson: Boolean, styles: Map<TokenKind, SpanStyle>, finder: DocFinder, mark: SpanStyle) = buildAnnotatedString {
    tokenizeCodeLine(line, isJson).forEach { token ->
        val style = styles[token.kind]
        if (style == null) append(token.text) else withStyle(style) { append(token.text) }
    }
    markFound(line, finder, mark)
}

// No line height: one-line rows never showed it (it is trimmed from a text's first and last line), so a wrapped row's
// inner lines would sit further apart than the rows do.
private val CODE_TEXT = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp)

/**
 * Code, JSON or a file's source: numbered, tinted lines, each line a match of Find. They scroll sideways, or fold to the
 * width when [wrap].
 */
@Composable
private fun CodeView(text: String, isJson: Boolean, finder: DocFinder, searching: Boolean, padding: PaddingValues, key: String, wrap: Boolean) {
    val lines = remember(text) { codeLines(text) }
    val matches = remember(lines, finder) { lines.indices.filter { finder.hits(lines[it].text) } }
    val digits = remember(lines) { maxLineNumber(lines).toString().length }
    val styles = tokenStyles(isJson)
    val mark = findMark()
    val colors = MaterialTheme.colorScheme
    FindableList(lines.size, matches, matches.firstOrNull() ?: 0, padding, searching, key, wide = !wrap) { i, current ->
        val line = lines[i]
        val shown = remember(line, finder, styles, mark) {
            if (line.split) finder.marked(line.text, mark) else tintedLine(line.text, isJson, styles, finder, mark)
        }
        Row(
            Modifier.height(IntrinsicSize.Min).then(if (current) Modifier.background(colors.secondaryContainer.copy(alpha = 0.45f)) else Modifier),
        ) {
            Text(
                line.number?.toString() ?: "",
                style = CODE_TEXT,
                color = colors.onSurfaceVariant.copy(alpha = 0.7f),
                textAlign = TextAlign.End,
                maxLines = 1,
                modifier = Modifier.fillMaxHeight().background(colors.surfaceContainerLow)
                    .padding(horizontal = 8.dp).width((digits * 8 + 4).dp),
            )
            Text(
                shown,
                style = CODE_TEXT,
                color = colors.onSurface,
                softWrap = wrap,
                maxLines = if (wrap) Int.MAX_VALUE else 1,
                modifier = Modifier.padding(start = 12.dp, end = 16.dp),
            )
        }
    }
}

/** Plain text in paragraphs at a comfortable measure. */
@Composable
private fun PlainView(text: String, finder: DocFinder, searching: Boolean, padding: PaddingValues) {
    val paragraphs = remember(text) { plainParagraphs(text) }
    val matches = remember(paragraphs, finder) { paragraphs.indices.filter { finder.hits(paragraphs[it]) } }
    val mark = findMark()
    FindableList(paragraphs.size, matches, matches.firstOrNull() ?: 0, padding, searching, "plain", spacing = 16.dp) { i, _ ->
        val shown = remember(paragraphs[i], finder, mark) { finder.marked(paragraphs[i], mark) }
        Text(shown, Modifier.readingWidth(680.dp).padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyLarge)
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Markdown

private val WEB_SCHEMES = listOf("http://", "https://", "mailto:")

/** [spans] styled, links tappable when they are web or mail addresses, and the search marked. */
@Composable
private fun mdText(spans: List<MdSpan>, finder: DocFinder): AnnotatedString {
    val c = MaterialTheme.colorScheme
    val mark = findMark()
    val uri = LocalUriHandler.current
    return remember(spans, finder, c, mark) {
        val linkStyle = TextLinkStyles(SpanStyle(color = c.primary, textDecoration = TextDecoration.Underline))
        val built = buildAnnotatedString {
            spans.forEach { span ->
                when (span) {
                    is MdSpan.Plain -> append(span.text)

                    is MdSpan.Bold -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(span.text) }

                    is MdSpan.Italic -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(span.text) }

                    is MdSpan.BoldItalic -> withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic)) { append(span.text) }

                    is MdSpan.Strike -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { append(span.text) }

                    is MdSpan.Code -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = c.surfaceContainerHighest, fontSize = 0.9.em)) {
                        append(span.text)
                    }

                    is MdSpan.Link -> if (WEB_SCHEMES.any { span.url.startsWith(it, ignoreCase = true) }) {
                        withLink(LinkAnnotation.Clickable(span.url, linkStyle) { runCatching { uri.openUri(span.url) } }) { append(span.label) }
                    } else {
                        withStyle(linkStyle.style ?: SpanStyle()) { append(span.label) }
                    }
                }
            }
        }
        buildAnnotatedString {
            append(built)
            markFound(built.text, finder, mark)
        }
    }
}

@Composable
private fun MarkdownView(text: String, finder: DocFinder, searching: Boolean, padding: PaddingValues) {
    val blocks = remember(text) { parseMarkdown(text) }
    val searchable = remember(blocks) { blocks.map { it.plainText() } }
    val matches = remember(searchable, finder) { searchable.indices.filter { finder.hits(searchable[it]) } }
    FindableList(blocks.size, matches, matches.firstOrNull() ?: 0, padding, searching, "markdown") { i, _ ->
        MdBlockView(blocks[i], finder, Modifier.readingWidth(680.dp).padding(horizontal = 16.dp))
    }
}

@Composable
private fun MdBlockView(block: MdBlock, finder: DocFinder, modifier: Modifier = Modifier) {
    val type = MaterialTheme.typography
    val c = MaterialTheme.colorScheme
    when (block) {
        is MdBlock.Heading -> Column(modifier.padding(top = if (block.level <= 2) 16.dp else 12.dp, bottom = 6.dp)) {
            val style = when (block.level) {
                1 -> type.headlineLarge
                2 -> type.headlineMedium
                3 -> type.titleLarge
                4 -> type.titleMedium
                else -> type.titleSmall
            }
            Text(mdText(block.spans, finder), style = style, fontWeight = FontWeight.SemiBold)
            if (block.level <= 2) HorizontalDivider(Modifier.padding(top = 6.dp), color = c.outlineVariant)
        }

        is MdBlock.Paragraph -> Text(mdText(block.spans, finder), modifier.padding(vertical = 6.dp), style = type.bodyLarge)

        is MdBlock.CodeBlock -> CodeBlockView(block, finder, modifier.padding(vertical = 8.dp))

        is MdBlock.Quote -> Row(modifier.padding(vertical = 6.dp).height(IntrinsicSize.Min)) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(c.primary))
            Text(
                mdText(block.spans, finder),
                style = type.bodyLarge,
                fontStyle = FontStyle.Italic,
                color = c.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().background(c.surfaceContainerLow).padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }

        is MdBlock.ListItem -> Row(modifier.padding(start = (block.indent * 20).dp, top = 2.dp, bottom = 2.dp)) {
            val checked = block.checked
            if (checked != null) {
                Icon(
                    painterResource(if (checked) R.drawable.ic_check_circle else R.drawable.ic_circle),
                    contentDescription = null,
                    tint = if (checked) c.primary else c.outline,
                    modifier = Modifier.padding(top = 3.dp, end = 8.dp).size(18.dp),
                )
            } else {
                Text(block.bullet, style = type.bodyLarge, color = c.primary, modifier = Modifier.widthIn(min = 24.dp).padding(end = 6.dp))
            }
            Text(mdText(block.spans, finder), style = type.bodyLarge, color = if (checked == true) c.onSurfaceVariant else Color.Unspecified)
        }

        is MdBlock.Table -> MdTableView(block, finder, modifier.padding(vertical = 8.dp))

        MdBlock.Rule -> HorizontalDivider(modifier.padding(vertical = 12.dp), color = c.outlineVariant)
    }
}

@Composable
private fun CodeBlockView(block: MdBlock.CodeBlock, finder: DocFinder, modifier: Modifier = Modifier) {
    val isJson = block.language.equals("json", ignoreCase = true)
    val styles = tokenStyles(isJson)
    val mark = findMark()
    val lines = remember(block.code) { block.code.trimEnd('\n').split('\n') }
    Surface(modifier, color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(vertical = 10.dp)) {
            if (block.language.isNotBlank()) {
                Text(
                    block.language.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 6.dp),
                )
            }
            Column(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp)) {
                lines.forEach { line ->
                    val shown = remember(line, styles, finder, mark) { tintedLine(line, isJson, styles, finder, mark) }
                    Text(shown, style = CODE_TEXT, softWrap = false)
                }
            }
        }
    }
}

/** A column [chars] wide at its widest cell (with room for the cell's padding and wide letters), kept between a narrow and a wide column. */
private fun columnWidth(chars: Int): Dp = (chars * 9 + 32).coerceIn(64, 280).dp

private fun List<MdSpan>.cellText(): String = joinToString("") { it.text }

@Composable
private fun MdTableView(block: MdBlock.Table, finder: DocFinder, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    // Measured on a sample of rows, as a CSV table is: a capped table still has hundreds.
    val widths = remember(block) {
        val sample = block.rows.take(COLUMN_SAMPLE_ROWS).map { row -> row.map { it.cellText() } }
        CsvTable(block.headers.map { it.cellText() }, sample, block.truncated).columnChars(COLUMN_SAMPLE_ROWS).map(::columnWidth)
    }
    Box(modifier.horizontalScroll(rememberScrollState())) {
        Column(Modifier.border(1.dp, c.outlineVariant, MaterialTheme.shapes.small)) {
            Row(Modifier.background(c.surfaceContainerHigh)) {
                block.headers.forEachIndexed { i, cell -> MdCell(cell, finder, widths[i], bold = true) }
            }
            block.rows.forEach { row ->
                Row { row.forEachIndexed { i, cell -> MdCell(cell, finder, widths.getOrElse(i) { 64.dp }, bold = false) } }
            }
            // The rows past the cap were left out, as a CSV file's are.
            if (block.truncated) {
                Text(
                    "…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.onSurfaceVariant,
                    modifier = Modifier.width(widths.fold(0.dp) { sum, w -> sum + w }).padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun MdCell(spans: List<MdSpan>, finder: DocFinder, width: Dp, bold: Boolean) {
    Text(
        mdText(spans, finder),
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = if (bold) FontWeight.Bold else null,
        modifier = Modifier.width(width).border(0.5.dp, MaterialTheme.colorScheme.outlineVariant).padding(horizontal = 10.dp, vertical = 8.dp),
    )
}

// ---------------------------------------------------------------------------------------------------------------------
// CSV

/** A CSV file as a table: a header row that stays put, striped rows, aligned columns; each row a match of Find. */
@Composable
private fun CsvView(table: CsvTable, finder: DocFinder, searching: Boolean, padding: PaddingValues) {
    val widths = remember(table) { table.columnChars(COLUMN_SAMPLE_ROWS).map(::columnWidth) }
    val matches = remember(table, finder) { table.rows.indices.filter { r -> table.rows[r].any { finder.hits(it) } } }
    val c = MaterialTheme.colorScheme
    val mark = findMark()
    FindableList(
        table.rows.size,
        matches,
        matches.firstOrNull() ?: 0,
        padding,
        searching,
        "csv",
        wide = true,
        header = {
            Row(Modifier.padding(start = padding.calculateStartPadding(LocalLayoutDirection.current)).background(c.surfaceContainerHigh)) {
                table.headers.forEachIndexed { i, cell -> CsvCell(cell, finder, mark, widths[i], bold = true) }
            }
        },
    ) { r, current ->
        val background = when {
            current -> c.secondaryContainer
            r % 2 == 1 -> c.surfaceContainerLow
            else -> Color.Transparent
        }
        Row(Modifier.background(background)) {
            table.rows[r].forEachIndexed { i, cell -> CsvCell(cell, finder, mark, widths.getOrElse(i) { 64.dp }, bold = false) }
        }
    }
}

@Composable
private fun CsvCell(text: String, finder: DocFinder, mark: SpanStyle, width: Dp, bold: Boolean) {
    Text(
        remember(text, finder, mark) { finder.marked(text, mark) },
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = if (bold) FontWeight.Bold else null,
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.width(width).border(0.5.dp, MaterialTheme.colorScheme.outlineVariant).padding(horizontal = 10.dp, vertical = 8.dp),
    )
}

// ---------------------------------------------------------------------------------------------------------------------
// HTML

private fun Color.hex(): String = "#%06X".format(toArgb() and 0xFFFFFF)

/** A request the page makes is answered with nothing: the preview never reaches outside its own text. */
private class OfflineClient : WebViewClient() {
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
        if (request.url.scheme == "data") null else WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
}

/**
 * An HTML file shown as a page, offline: it loads nothing from the network or a file, its links go nowhere, and it is in
 * the theme's colors. Its own inline scripts run only with [scripts]; what they load is blocked too, but not WebRTC.
 * [find] is searched in the page, stepped with the match pill.
 */
@Composable
private fun HtmlPreview(raw: String, find: String, padding: PaddingValues, scripts: Boolean) {
    val c = MaterialTheme.colorScheme
    val dark = c.background.luminance() < 0.5f
    val html = remember(raw, dark, c, scripts) {
        wrapHtmlForOfflinePreview(raw, dark, c.background.hex(), c.onBackground.hex(), c.primary.hex(), c.surfaceContainerHigh.hex(), scripts)
    }
    var web by remember { mutableStateOf<WebView?>(null) }
    var found by remember { mutableStateOf(0 to 0) }
    val background = c.background.toArgb()
    Box(Modifier.fillMaxSize()) {
        AndroidView(
            factory = { context ->
                WebView(context).apply {
                    settings.apply {
                        blockNetworkLoads = true
                        blockNetworkImage = true
                        allowFileAccess = false
                        allowContentAccess = false
                        loadsImagesAutomatically = true
                        domStorageEnabled = false
                        setSupportMultipleWindows(false)
                        setGeolocationEnabled(false)
                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        builtInZoomControls = true
                        displayZoomControls = false
                    }
                    webViewClient = OfflineClient()
                    setBackgroundColor(background)
                    setFindListener { active, count, done -> if (done) found = active to count }
                    web = this
                }
            },
            update = { view ->
                if (view.tag != html) {
                    view.tag = html
                    view.settings.javaScriptEnabled = scripts
                    view.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
                }
            },
            onRelease = { view ->
                view.stopLoading()
                view.setFindListener(null)
                view.destroy()
                web = null
            },
            modifier = Modifier.fillMaxSize().padding(bottom = padding.calculateBottomPadding()),
        )
        LaunchedEffect(web, find) {
            val view = web ?: return@LaunchedEffect
            if (find.isBlank()) {
                view.clearMatches()
                found = 0 to 0
            } else {
                view.findAllAsync(find)
            }
        }
        if (find.isNotBlank()) {
            val (active, count) = found
            MatchPill(
                if (count > 0) Words.strings.matchOf(active + 1, count) else Words.strings.matchCount(0),
                canStep = count > 1,
                step = { web?.findNext(it > 0) },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = padding.calculateBottomPadding()),
            )
        }
    }
}
