package app.retriever.core

// The reader's text formats, shared by Android (DocScreen) and iOS (DocumentViewer): which format a file is, Markdown
// and CSV parsed into plain data, JSON pretty-printed, HTML made safe to show offline, and code lines tinted. No
// dependencies, no regular expressions: every scanner is a single forward pass, so a hostile or huge file costs time in
// proportion to its length and never throws.

/** How the reader shows a text file. */
enum class DocKind {
    MARKDOWN,
    HTML,
    CSV,
    JSON,
    CODE,
    PLAIN,

    /** A zipped or binary office or ebook file: only the text the indexer pulled out of it can be shown. */
    OFFICE,
    ;

    /** Shown formatted, with a toggle back to the raw text. */
    val supportsRawToggle: Boolean get() = this != PLAIN && this != OFFICE

    /** The file's own bytes are text the reader can show; an office file needs its extracted text instead. */
    val canReadDirectly: Boolean get() = this != OFFICE
}

private val CODE_EXTENSIONS = setOf(
    "kt", "kts", "java", "py", "js", "mjs", "cjs", "ts", "tsx", "jsx", "swift", "go", "rs", "c", "cpp", "cc", "cxx", "h", "hpp", "m",
    "mm", "xml", "yaml", "yml", "sh", "bash", "zsh", "fish", "sql", "css", "scss", "less", "toml", "gradle", "rb", "php", "cs",
    "dart", "ini", "conf", "cfg", "properties", "env", "lua", "pl", "r", "scala", "groovy", "vue", "svelte", "bat", "ps1", "proto",
    "graphql", "gql", "tf", "hcl", "jsonc", "jsonl", "ndjson", "plist", "svg",
)
private val CODE_NAMES = setOf("dockerfile", "makefile", "gemfile", "rakefile", "podfile", "cmakelists.txt")
private val OFFICE_EXTENSIONS = setOf("docx", "pptx", "xlsx", "odt", "ods", "odp", "epub", "rtf", "doc", "xls", "ppt", "pages", "numbers", "key")

/** The format of a file called [name] with MIME type [mime]; its extension decides first, then the type. */
fun docKind(name: String, mime: String): DocKind {
    val base = name.substringAfterLast('/').lowercase()
    if (base in CODE_NAMES) return DocKind.CODE
    val ext = if ('.' in base) base.substringAfterLast('.') else ""
    when (ext) {
        "md", "markdown", "mdown", "mkd" -> return DocKind.MARKDOWN
        "html", "htm", "xhtml" -> return DocKind.HTML
        "csv", "tsv" -> return DocKind.CSV
        "json", "geojson", "webmanifest" -> return DocKind.JSON
        in CODE_EXTENSIONS -> return DocKind.CODE
        in OFFICE_EXTENSIONS -> return DocKind.OFFICE
    }
    val type = mime.substringBefore(';').trim().lowercase()
    return when {
        type == "text/markdown" || type == "text/x-markdown" -> DocKind.MARKDOWN

        type == "text/html" || type == "application/xhtml+xml" -> DocKind.HTML

        type == "text/csv" || type == "text/comma-separated-values" || type == "text/tab-separated-values" -> DocKind.CSV

        type == "application/json" || type.endsWith("+json") -> DocKind.JSON

        "officedocument" in type || "opendocument" in type || "epub" in type || "rtf" in type || "msword" in type ||
            "ms-excel" in type || "ms-powerpoint" in type -> DocKind.OFFICE

        type == "text/xml" || type == "application/xml" || type.endsWith("+xml") || type == "application/x-yaml" ||
            type == "text/x-python" || type == "text/x-java" || type == "text/javascript" || type == "application/javascript" ||
            type == "text/css" || type == "application/x-sh" || type == "application/sql" -> DocKind.CODE

        else -> DocKind.PLAIN
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Markdown

/** A run of inline Markdown text. Nested markup inside bold, italic or a link label is flattened to its text. */
sealed interface MdSpan {
    val text: String

    data class Plain(override val text: String) : MdSpan
    data class Bold(override val text: String) : MdSpan
    data class Italic(override val text: String) : MdSpan
    data class BoldItalic(override val text: String) : MdSpan
    data class Strike(override val text: String) : MdSpan
    data class Code(override val text: String) : MdSpan

    /** A link, an autolink or a bare URL; an image shows as a link to it, labelled with its alt text. */
    data class Link(val label: String, val url: String) : MdSpan {
        override val text: String get() = label
    }
}

/** A block of a Markdown document, top to bottom. A hard line break inside a block's text is a '\n' in a [MdSpan.Plain]. */
sealed interface MdBlock {
    /** `#` to `######`, or a line underlined with `===` (1) or `---` (2). */
    data class Heading(val level: Int, val spans: List<MdSpan>) : MdBlock
    data class Paragraph(val spans: List<MdSpan>) : MdBlock

    /** A fenced (``` or ~~~) or indented block; [language] is the fence's info word, empty when none. Also YAML front matter. */
    data class CodeBlock(val language: String, val code: String) : MdBlock

    /** A `>` quote; its paragraphs are separated by '\n'. */
    data class Quote(val spans: List<MdSpan>) : MdBlock

    /**
     * One list item. [bullet] is what to draw: "•" for `-`, `*` and `+`, the number for an ordered item ("3."). [indent] is
     * its nesting depth from 0. [checked] is a task item's state (`- [x]`, `- [ ]`), null for an ordinary item.
     */
    data class ListItem(val bullet: String, val indent: Int, val checked: Boolean?, val spans: List<MdSpan>) : MdBlock

    /** A GFM pipe table; every row has as many cells as [headers]. [truncated] when rows past [MAX_TABLE_ROWS] were left out. */
    data class Table(val headers: List<List<MdSpan>>, val rows: List<List<List<MdSpan>>>, val truncated: Boolean = false) : MdBlock

    /** `---`, `***` or `___`. */
    data object Rule : MdBlock
}

/** The text Find searches in [this] block: its spans' text, a code block's code, a table's rows one per line. */
fun MdBlock.plainText(): String = when (this) {
    is MdBlock.Heading -> spans.text()
    is MdBlock.Paragraph -> spans.text()
    is MdBlock.Quote -> spans.text()
    is MdBlock.ListItem -> spans.text()
    is MdBlock.CodeBlock -> code
    is MdBlock.Table -> (listOf(headers) + rows).joinToString("\n") { row -> row.joinToString(" ") { it.text() } }
    MdBlock.Rule -> ""
}

private fun List<MdSpan>.text(): String = joinToString("") { it.text }

/** Past this many characters a document is cut, and ends with a "…" paragraph. */
private const val MD_MAX_CHARS = 300_000

/** A Markdown table keeps this many body rows, as [parseCsv] does by default; the rest are left out. */
const val MAX_TABLE_ROWS = 500
private const val MD_MAX_TABLE_COLS = 64
private const val MD_MAX_LIST_DEPTH = 8

/** [text] as blocks: CommonMark's common subset plus GFM tables, task items and strikethrough. Never throws. */
fun parseMarkdown(text: String): List<MdBlock> {
    var src = text.removePrefix("\uFEFF")
    val capped = src.length > MD_MAX_CHARS
    if (capped) src = src.substring(0, if (src[MD_MAX_CHARS - 1].isHighSurrogate()) MD_MAX_CHARS - 1 else MD_MAX_CHARS)
    val blocks = MarkdownBlocks(normalizeNewlines(src).split('\n')).parse()
    if (capped) blocks += MdBlock.Paragraph(listOf(MdSpan.Plain("…")))
    return blocks
}

/** [text]'s inline Markdown as spans: emphasis, code, strikethrough, links and URLs. */
fun parseMarkdownInline(text: String): List<MdSpan> = InlineParser(text).parse()

private fun normalizeNewlines(s: String): String = if ('\r' in s) s.replace("\r\n", "\n").replace('\r', '\n') else s

/** Columns of leading whitespace, a tab counting to the next multiple of 4. */
private fun leadingWidth(line: String): Int {
    var w = 0
    for (c in line) {
        w = when (c) {
            ' ' -> w + 1
            '\t' -> w + 4 - w % 4
            else -> return w
        }
    }
    return w
}

private class MarkdownBlocks(private val lines: List<String>) {
    private val out = mutableListOf<MdBlock>()
    private val paragraph = mutableListOf<String>()
    private var item: PendingItem? = null

    /** The leading widths of the list items open now, outermost first. */
    private val listIndents = mutableListOf<Int>()

    private class PendingItem(val bullet: String, val indent: Int, val checked: Boolean?) {
        val lines = mutableListOf<String>()
    }

    fun parse(): MutableList<MdBlock> {
        var i = frontMatter()
        while (i < lines.size) i = block(i)
        flush()
        return out
    }

    /** YAML between `---` lines at the very top, as a code block; the index of the first line after it. */
    private fun frontMatter(): Int {
        if (lines.isEmpty() || lines[0].trim() != "---") return 0
        for (k in 1 until minOf(lines.size, 200)) {
            val t = lines[k].trim()
            if (t == "---" || t == "...") {
                if (k == 1 || (1 until k).none { ':' in lines[it] }) return 0
                out += MdBlock.CodeBlock("yaml", lines.subList(1, k).joinToString("\n"))
                return k + 1
            }
        }
        return 0
    }

    /** Reads the block starting at line [i]; the index of the next unread line. */
    private fun block(i: Int): Int {
        val line = lines[i]
        if (line.isBlank()) {
            flush()
            return i + 1
        }
        val indent = leadingWidth(line)
        val body = line.trimStart()
        val inList = listIndents.isNotEmpty()

        if (indent < 4 || inList) fenceOf(body)?.let { return fenced(i, it) }
        if (indent >= 4 && paragraph.isEmpty() && item == null && !inList) return indentedCode(i)
        if (body.startsWith("<!--")) return htmlComment(i)
        if (indent < 4) {
            atxHeading(body)?.let {
                endBlock()
                out += it
                return i + 1
            }
            if (paragraph.isNotEmpty() && item == null) {
                val level = setextLevel(body)
                if (level > 0) {
                    out += MdBlock.Heading(level, parseMarkdownInline(joinLines(paragraph)))
                    paragraph.clear()
                    return i + 1
                }
            }
            if (isRule(body)) {
                endBlock()
                out += MdBlock.Rule
                return i + 1
            }
            if (body.startsWith('>')) return quote(i)
            if ('|' in body && i + 1 < lines.size) table(i)?.let { return it }
        }
        listItem(body, indent)?.let { started ->
            flush()
            item = started
            return i + 1
        }
        if (body.startsWith('<') && body.length > 1 && (body[1].isLetter() || body[1] == '/') && !isAutolink(body)) {
            val stripped = stripTags(body)
            if (stripped.isBlank()) return i + 1
            continueText(stripped, indent)
            return i + 1
        }
        continueText(line, indent)
        return i + 1
    }

    private fun isAutolink(body: String) = body.startsWith("<http://") || body.startsWith("<https://") || body.startsWith("<mailto:")

    /** A line of running text: more of the open list item, or of a paragraph. */
    private fun continueText(line: String, indent: Int) {
        val open = item
        if (open != null) {
            open.lines += line
            return
        }
        if (paragraph.isEmpty() && listIndents.isNotEmpty() && indent <= listIndents.first()) listIndents.clear()
        paragraph += line
    }

    /** Ends the paragraph or list item being read. */
    private fun flush() {
        if (paragraph.isNotEmpty()) {
            out += MdBlock.Paragraph(parseMarkdownInline(joinLines(paragraph)))
            paragraph.clear()
        }
        item?.let { out += MdBlock.ListItem(it.bullet, it.indent, it.checked, parseMarkdownInline(joinLines(it.lines))) }
        item = null
    }

    /** Before a block that is not a list item: the list it may follow is over. */
    private fun endBlock() {
        flush()
        listIndents.clear()
    }

    private fun fenceOf(body: String): String? {
        val c = body.firstOrNull() ?: return null
        if (c != '`' && c != '~') return null
        var n = 0
        while (n < body.length && body[n] == c) n++
        if (n < 3) return null
        // A backtick fence's info string has no backticks (it would be inline code otherwise).
        if (c == '`' && body.indexOf('`', n) >= 0) return null
        return body.substring(0, n)
    }

    private fun fenced(i: Int, fence: String): Int {
        endBlock()
        val language = lines[i].trimStart().substring(fence.length).trim().substringBefore(' ').substringBefore('{')
        val code = mutableListOf<String>()
        var k = i + 1
        while (k < lines.size) {
            val t = lines[k].trim()
            if (t.length >= fence.length && t.all { it == fence[0] }) {
                out += MdBlock.CodeBlock(language, code.joinToString("\n"))
                return k + 1
            }
            code += lines[k]
            k++
        }
        // Unclosed: the fence runs to the end of the document.
        out += MdBlock.CodeBlock(language, code.joinToString("\n"))
        return k
    }

    private fun indentedCode(i: Int): Int {
        endBlock()
        val code = mutableListOf<String>()
        var k = i
        while (k < lines.size && (lines[k].isBlank() || leadingWidth(lines[k]) >= 4)) {
            code += dropColumns(lines[k], 4)
            k++
        }
        while (code.isNotEmpty() && code.last().isBlank()) code.removeAt(code.lastIndex)
        out += MdBlock.CodeBlock("", code.joinToString("\n"))
        return k
    }

    private fun dropColumns(line: String, columns: Int): String {
        var w = 0
        var j = 0
        while (j < line.length && w < columns) {
            w += if (line[j] == '\t') {
                4 - w % 4
            } else if (line[j] == ' ') {
                1
            } else {
                break
            }
            j++
        }
        return line.substring(j)
    }

    private fun htmlComment(i: Int): Int {
        var k = i
        while (k < lines.size) {
            if (lines[k].indexOf("-->", if (k == i) lines[k].indexOf("<!--") + 4 else 0) >= 0) return k + 1
            k++
        }
        return k
    }

    private fun atxHeading(body: String): MdBlock.Heading? {
        var level = 0
        while (level < body.length && body[level] == '#') level++
        if (level !in 1..6 || (level < body.length && body[level] != ' ' && body[level] != '\t')) return null
        var content = body.substring(level).trim()
        // An optional closing run of #s, set off by a space.
        val closing = content.trimEnd('#')
        if (closing.isEmpty()) {
            content = ""
        } else if (closing.length < content.length && closing.last().let { it == ' ' || it == '\t' }) {
            content = closing.trimEnd()
        }
        return MdBlock.Heading(level, parseMarkdownInline(content))
    }

    private fun setextLevel(body: String): Int {
        val t = body.trimEnd()
        return when {
            t.isNotEmpty() && t.all { it == '=' } -> 1
            t.length >= 2 && t.all { it == '-' } -> 2
            else -> 0
        }
    }

    private fun isRule(body: String): Boolean {
        val c = body.first()
        if (c != '-' && c != '*' && c != '_') return false
        var count = 0
        for (ch in body) {
            when (ch) {
                c -> count++
                ' ', '\t' -> {}
                else -> return false
            }
        }
        return count >= 3
    }

    private fun quote(i: Int): Int {
        endBlock()
        val paragraphs = mutableListOf<MutableList<String>>(mutableListOf())
        var k = i
        while (k < lines.size) {
            val body = lines[k].trimStart()
            if (!body.startsWith('>')) break
            // One pass over the `>` markers: stripping them a substring at a time is quadratic on a line of thousands.
            var j = 0
            while (j < body.length && body[j] == '>') {
                j++
                while (j < body.length && body[j].isWhitespace()) j++
            }
            val inner = body.substring(j)
            if (inner.isBlank()) {
                if (paragraphs.last().isNotEmpty()) paragraphs += mutableListOf<String>()
            } else {
                paragraphs.last() += inner
            }
            k++
        }
        val text = paragraphs.filter { it.isNotEmpty() }.joinToString("\n") { joinLines(it) }
        out += MdBlock.Quote(parseMarkdownInline(text))
        return k
    }

    /** A pipe table whose header is line [i]; the index after its last row, or null when [i] does not start one. */
    private fun table(i: Int): Int? {
        val divider = lines[i + 1]
        if (!isDivider(divider)) return null
        val headers = splitRow(lines[i])
        if (headers.size != splitRow(divider).size) return null
        endBlock()
        val width = minOf(headers.size, MD_MAX_TABLE_COLS)
        val rows = mutableListOf<List<List<MdSpan>>>()
        var k = i + 2
        var truncated = false
        while (k < lines.size && lines[k].isNotBlank() && '|' in lines[k]) {
            if (rows.size < MAX_TABLE_ROWS) {
                val cells = splitRow(lines[k])
                rows += List(width) { c -> parseMarkdownInline(cells.getOrElse(c) { "" }) }
            } else {
                truncated = true
            }
            k++
        }
        out += MdBlock.Table(List(width) { parseMarkdownInline(headers[it]) }, rows, truncated)
        return k
    }

    private fun isDivider(line: String): Boolean {
        if ('-' !in line) return false
        val cells = splitRow(line)
        return cells.isNotEmpty() && cells.all { cell ->
            val core = cell.removePrefix(":").removeSuffix(":")
            core.isNotEmpty() && core.all { it == '-' }
        } && ('|' in line || cells.size == 1)
    }

    private fun splitRow(line: String): List<String> {
        var s = line.trim()
        if (s.startsWith('|')) s = s.substring(1)
        if (s.endsWith('|') && !s.endsWith("\\|")) s = s.substring(0, s.length - 1)
        val cells = mutableListOf<String>()
        val cell = StringBuilder()
        var j = 0
        while (j < s.length) {
            val c = s[j]
            when {
                c == '\\' && j + 1 < s.length && s[j + 1] == '|' -> {
                    cell.append('|')
                    j++
                }

                c == '|' -> {
                    cells += cell.toString().trim()
                    cell.clear()
                }

                else -> cell.append(c)
            }
            j++
        }
        cells += cell.toString().trim()
        return cells
    }

    private fun listItem(body: String, indent: Int): PendingItem? {
        val bullet: String
        var start: Int
        val first = body.first()
        if (first == '-' || first == '*' || first == '+') {
            if (body.length > 1 && body[1] != ' ' && body[1] != '\t') return null
            bullet = "•"
            start = 1
        } else {
            var d = 0
            while (d < body.length && d < 9 && body[d].isDigit()) d++
            if (d == 0 || d >= body.length || (body[d] != '.' && body[d] != ')')) return null
            if (d + 1 < body.length && body[d + 1] != ' ' && body[d + 1] != '\t') return null
            // An ordered list breaks into a paragraph only when it starts at 1.
            if (paragraph.isNotEmpty() && item == null && body.substring(0, d).toIntOrNull() != 1) return null
            bullet = body.substring(0, d).trimStart('0').ifEmpty { "0" } + "."
            start = d + 1
        }
        while (start < body.length && (body[start] == ' ' || body[start] == '\t')) start++
        var content = body.substring(start)
        var checked: Boolean? = null
        if (content.length >= 3 && content[0] == '[' && content[2] == ']' && (content.length == 3 || content[3] == ' ')) {
            when (content[1]) {
                ' ' -> checked = false
                'x', 'X' -> checked = true
            }
            if (checked != null) content = content.substring(3).trimStart()
        }
        return PendingItem(bullet, depth(indent), checked).also { it.lines += content }
    }

    private fun depth(indent: Int): Int {
        while (listIndents.isNotEmpty() && listIndents.last() > indent) listIndents.removeAt(listIndents.lastIndex)
        if (listIndents.isEmpty() || listIndents.last() < indent) listIndents += indent
        return (listIndents.size - 1).coerceAtMost(MD_MAX_LIST_DEPTH)
    }
}

/** Soft line breaks become spaces; a line ending in two spaces or a backslash breaks with '\n'. */
private fun joinLines(raw: List<String>): String = buildString {
    raw.forEachIndexed { k, line ->
        var s = line.trim()
        val last = k == raw.lastIndex
        val hard = !last && (line.endsWith("  ") || (s.endsWith('\\') && !s.endsWith("\\\\")))
        if (hard && s.endsWith('\\')) s = s.substring(0, s.length - 1).trimEnd()
        append(s)
        if (!last) append(if (hard) '\n' else ' ')
    }
}

/** [line] without its HTML tags. */
private fun stripTags(line: String): String = buildString {
    var inTag = false
    for (c in line) {
        when {
            c == '<' -> inTag = true
            c == '>' && inTag -> inTag = false
            !inTag -> append(c)
        }
    }
}

private fun isAsciiPunctuation(c: Char) = c in "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~"

private const val MAX_LINK_LABEL = 1_000
private const val MAX_LINK_URL = 2_048
private const val MAX_INLINE_DEPTH = 2

/**
 * One left-to-right pass over a block's text. A search for a closing delimiter that fails is remembered, so a later opener
 * of the same kind (whose search would start further on) fails at once: a line of a thousand stray `*`s stays linear.
 */
private class InlineParser(private val s: String, private val depth: Int = 0) {
    private val out = mutableListOf<MdSpan>()
    private val plain = StringBuilder()
    private val noCloser = HashSet<String>()
    private var bracketFrom = -1
    private var bracketAt = -1

    fun parse(): List<MdSpan> {
        var i = 0
        while (i < s.length) {
            i = when (s[i]) {
                '\\' -> escape(i)
                '`' -> code(i)
                '*', '_' -> emphasis(i)
                '~' -> strike(i)
                '!' -> if (i + 1 < s.length && s[i + 1] == '[') link(i + 1, image = true) ?: literal(i) else literal(i)
                '[' -> link(i, image = false) ?: literal(i)
                '<' -> angle(i) ?: literal(i)
                'h' -> bareUrl(i) ?: literal(i)
                else -> literal(i)
            }
        }
        flushPlain()
        return out
    }

    /** Markup inside bold, a link label…, parsed only a few levels deep so no input can nest it without bound. */
    private fun nested(text: String): List<MdSpan> = if (depth >= MAX_INLINE_DEPTH) listOf(MdSpan.Plain(text)) else InlineParser(text, depth + 1).parse()

    private fun literal(i: Int): Int {
        plain.append(s[i])
        return i + 1
    }

    private fun literalRun(i: Int, n: Int): Int {
        plain.append(s, i, i + n)
        return i + n
    }

    private fun flushPlain() {
        if (plain.isEmpty()) return
        out += MdSpan.Plain(plain.toString())
        plain.clear()
    }

    private fun emit(span: MdSpan) {
        flushPlain()
        out += span
    }

    private fun runLength(at: Int, c: Char): Int {
        var j = at
        while (j < s.length && s[j] == c) j++
        return j - at
    }

    private fun escape(i: Int): Int {
        if (i + 1 < s.length && isAsciiPunctuation(s[i + 1])) {
            plain.append(s[i + 1])
            return i + 2
        }
        return literal(i)
    }

    private fun code(i: Int): Int {
        val n = runLength(i, '`')
        val key = "`".repeat(n)
        if (key in noCloser) return literalRun(i, n)
        var from = i + n
        while (true) {
            val at = s.indexOf(key, from)
            if (at < 0) break
            val run = runLength(at, '`')
            if (run == n) {
                var content = s.substring(i + n, at).replace('\n', ' ')
                if (content.length >= 2 && content.first() == ' ' && content.last() == ' ' && content.isNotBlank()) {
                    content = content.substring(1, content.length - 1)
                }
                emit(MdSpan.Code(content))
                return at + n
            }
            from = at + run
        }
        noCloser += key
        return literalRun(i, n)
    }

    /** The closer for [delim] at or after [from]: not after whitespace, exactly [delim] long, and for `_` not inside a word. */
    private fun closer(delim: String, from: Int): Int {
        if (delim in noCloser) return -1
        val c = delim[0]
        var at = s.indexOf(delim, from)
        while (at >= 0) {
            val run = runLength(at, c)
            val after = at + run
            val ok = run == delim.length && !s[at - 1].isWhitespace() && (c != '_' || after >= s.length || !s[after].isLetterOrDigit())
            if (ok) return at
            at = s.indexOf(delim, after)
        }
        noCloser += delim
        return -1
    }

    private fun emphasis(i: Int): Int {
        val c = s[i]
        val n = runLength(i, c)
        if (n > 3 || i + n >= s.length || s[i + n].isWhitespace()) return literalRun(i, n)
        if (c == '_' && i > 0 && s[i - 1].isLetterOrDigit()) return literalRun(i, n)
        val delim = c.toString().repeat(n)
        val at = closer(delim, i + n + 1)
        if (at < 0) return literalRun(i, n)
        val spans = nested(s.substring(i + n, at))
        val text = spans.joinToString("") { it.text }
        emit(
            when (n) {
                3 -> MdSpan.BoldItalic(text)
                2 -> if (spans.size == 1 && spans[0] is MdSpan.Italic) MdSpan.BoldItalic(text) else MdSpan.Bold(text)
                else -> if (spans.size == 1 && spans[0] is MdSpan.Bold) MdSpan.BoldItalic(text) else MdSpan.Italic(text)
            },
        )
        return at + n
    }

    private fun strike(i: Int): Int {
        val n = runLength(i, '~')
        if (n != 2 || i + 2 >= s.length || s[i + 2].isWhitespace()) return literalRun(i, n)
        val at = closer("~~", i + 3)
        if (at < 0) return literalRun(i, n)
        emit(MdSpan.Strike(nested(s.substring(i + 2, at)).joinToString("") { it.text }))
        return at + 2
    }

    /** The first `]` at or after [from], remembered while the next call's [from] falls before it. */
    private fun closeBracket(from: Int): Int {
        if (bracketFrom in 0..from && (bracketAt < 0 || from <= bracketAt)) return bracketAt
        bracketFrom = from
        bracketAt = s.indexOf(']', from)
        return bracketAt
    }

    /** `[label](url)` or, with [image], `![alt](url)` with [i] at its `[`. */
    private fun link(i: Int, image: Boolean): Int? {
        val close = closeBracket(i + 1)
        if (close < 0 || close - i > MAX_LINK_LABEL || close + 1 >= s.length || s[close + 1] != '(') return null
        var j = close + 2
        while (j < s.length && s[j] == ' ') j++
        val urlStart = j
        var depth = 0
        if (j < s.length && s[j] == '<') {
            val gt = s.indexOf('>', j)
            if (gt < 0 || gt - j > MAX_LINK_URL) return null
            j = gt + 1
        } else {
            while (j < s.length && j - urlStart <= MAX_LINK_URL) {
                val c = s[j]
                if (c.isWhitespace() || (c == ')' && depth == 0)) break
                if (c == '(') depth++
                if (c == ')') depth--
                j++
            }
        }
        val urlEnd = j
        // An optional title: `(url "title")`.
        while (j < s.length && j - urlStart <= MAX_LINK_URL && s[j] != ')') j++
        if (j >= s.length || s[j] != ')') return null
        val end = j
        val url = s.substring(urlStart, urlEnd).trim().removePrefix("<").removeSuffix(">")
        val label = nested(s.substring(i + 1, close)).joinToString("") { it.text }.trim()
        val shown = label.ifEmpty { if (image) url.substringAfterLast('/') else url }
        emit(MdSpan.Link(shown, url))
        return end + 1
    }

    /** `<https://…>` and `<mailto:…>` autolinks, and `<br>` as a line break. */
    private fun angle(i: Int): Int? {
        for (br in BREAKS) {
            if (s.startsWith(br, i, ignoreCase = true)) {
                plain.append('\n')
                return i + br.length
            }
        }
        var gt = i + 1
        while (gt < s.length && gt - i <= MAX_LINK_URL && s[gt] != '>' && s[gt] != '<' && !s[gt].isWhitespace()) gt++
        if (gt >= s.length || s[gt] != '>') return null
        val target = s.substring(i + 1, gt)
        if (!target.startsWith("http://") && !target.startsWith("https://") && !target.startsWith("mailto:")) return null
        emit(MdSpan.Link(target.removePrefix("mailto:"), target))
        return gt + 1
    }

    private fun bareUrl(i: Int): Int? {
        if (!s.startsWith("https://", i) && !s.startsWith("http://", i)) return null
        if (i > 0 && (s[i - 1].isLetterOrDigit() || s[i - 1] == '/')) return null
        var j = i
        while (j < s.length && !s[j].isWhitespace() && s[j] != '<' && s[j] != '>' && s[j] != '"' && s[j] != '`') j++
        var url = s.substring(i, j)
        val opens = url.count { it == '(' }
        var closes = url.count { it == ')' }
        while (url.isNotEmpty()) {
            val last = url.last()
            val drop = last in ".,;:!?'*_~" || (last == ')' && closes > opens)
            if (!drop) break
            if (last == ')') closes--
            url = url.substring(0, url.length - 1)
        }
        if (url.length <= "https://".length) return null
        emit(MdSpan.Link(url, url))
        return i + url.length
    }

    private companion object {
        val BREAKS = listOf("<br>", "<br/>", "<br />")
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// CSV

/** A CSV file as a table: every row as wide as [headers]; [truncated] when rows, columns or a long cell were cut. */
data class CsvTable(val headers: List<String>, val rows: List<List<String>>, val truncated: Boolean)

/** Each column's widest cell in characters, over [CsvTable.headers] and the first [sampleRows] rows: how wide to draw it. */
fun CsvTable.columnChars(sampleRows: Int = 200): List<Int> {
    val sample = minOf(rows.size, sampleRows.coerceAtLeast(0))
    return headers.indices.map { c ->
        var widest = headers[c].length
        for (r in 0 until sample) widest = maxOf(widest, rows[r].getOrNull(c)?.length ?: 0)
        widest
    }
}

/** Longer cells are cut, ending in "…". */
private const val CSV_MAX_CELL = 4_000

/**
 * [text] as a table (RFC 4180): quoted fields with commas, newlines and `""` inside, CRLF or LF, short rows padded with "".
 * The first record is the header. The delimiter is a comma unless the header has more semicolons or tabs. Blank lines
 * are skipped. At most [maxRows] rows below the header and [maxCols] columns are kept.
 */
fun parseCsv(text: String, maxRows: Int = 500, maxCols: Int = 64): CsvTable {
    val s = text.removePrefix("\uFEFF")
    val rowLimit = maxRows.coerceAtLeast(0)
    val colLimit = maxCols.coerceAtLeast(1)
    val delimiter = sniffDelimiter(s)
    val records = mutableListOf<List<String>>()
    var record = mutableListOf<String>()
    val field = StringBuilder()
    var truncated = false
    var inQuotes = false
    var quotedField = false
    var i = 0

    fun endField() {
        if (record.size < colLimit) record += field.toString() else truncated = true
        field.clear()
        quotedField = false
    }
    fun endRecord() {
        endField()
        if (!(record.size == 1 && record[0].isEmpty())) records += record
        record = mutableListOf()
    }
    fun append(c: Char) {
        when {
            field.length < CSV_MAX_CELL -> field.append(c)

            field.length == CSV_MAX_CELL -> {
                field.append('…')
                truncated = true
            }
        }
    }

    while (i < s.length && records.size <= rowLimit) {
        val c = s[i]
        if (inQuotes) {
            if (c == '"') {
                if (i + 1 < s.length && s[i + 1] == '"') {
                    append('"')
                    i++
                } else {
                    inQuotes = false
                }
            } else {
                append(c)
            }
        } else {
            when {
                c == '"' && field.isEmpty() && !quotedField -> {
                    inQuotes = true
                    quotedField = true
                }

                c == delimiter -> endField()

                c == '\n' || c == '\r' -> {
                    endRecord()
                    if (c == '\r' && i + 1 < s.length && s[i + 1] == '\n') i++
                }

                else -> append(c)
            }
        }
        i++
    }
    if (records.size > rowLimit) {
        // The header and rowLimit rows are in; anything but whitespace after them was left out.
        if ((i until s.length).any { !s[it].isWhitespace() }) truncated = true
    } else if (inQuotes || field.isNotEmpty() || record.isNotEmpty() || quotedField) {
        endRecord()
    }
    if (records.isEmpty()) return CsvTable(emptyList(), emptyList(), truncated)
    val width = records.maxOf { it.size }
    fun pad(r: List<String>) = if (r.size == width) r else r + List(width - r.size) { "" }
    return CsvTable(pad(records[0]), records.drop(1).map(::pad), truncated)
}

/** `,` unless the first line has more `;` or tabs outside quotes. */
private fun sniffDelimiter(s: String): Char {
    var commas = 0
    var semicolons = 0
    var tabs = 0
    var quoted = false
    for (k in 0 until minOf(s.length, 10_000)) {
        when (s[k]) {
            '"' -> quoted = !quoted
            ',' -> if (!quoted) commas++
            ';' -> if (!quoted) semicolons++
            '\t' -> if (!quoted) tabs++
            '\n', '\r' -> if (!quoted) break
        }
    }
    return when {
        tabs > commas && tabs >= semicolons -> '\t'
        semicolons > commas -> ';'
        else -> ','
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// JSON

private enum class JsonExpect { VALUE, KEY, COLON, COMMA_OR_CLOSE, END }

/** Deeper nesting is left as written: every line's indent grows with depth, so output could grow with depth × length. */
private const val MAX_JSON_DEPTH = 64

private fun isJsonSpace(c: Char) = c == ' ' || c == '\n' || c == '\r' || c == '\t'

/**
 * [text] re-indented with two spaces, `{}` and `[]` kept compact. Text longer than [maxChars], nested deeper than
 * [MAX_JSON_DEPTH], whose indented form would pass four times its length, or that is not one well-formed JSON value,
 * comes back as it was.
 */
fun prettyJson(text: String, maxChars: Int = 200_000): String {
    if (text.length > maxChars) return text
    val src = text.removePrefix("\uFEFF")
    val maxOut = maxOf(src.length * 4, 65_536)
    val out = StringBuilder(src.length + src.length / 2)
    val stack = ArrayList<Char>()
    var expect = JsonExpect.VALUE
    var i = 0

    fun newline() {
        out.append('\n')
        repeat(stack.size) { out.append("  ") }
    }
    fun afterValue() {
        expect = if (stack.isEmpty()) JsonExpect.END else JsonExpect.COMMA_OR_CLOSE
    }

    while (i < src.length) {
        if (out.length > maxOut) return text
        val c = src[i]
        when {
            isJsonSpace(c) -> {}

            c == '"' -> {
                if (expect != JsonExpect.VALUE && expect != JsonExpect.KEY) return text
                val end = jsonStringEnd(src, i)
                if (end < 0) return text
                out.append(src, i, end + 1)
                i = end
                if (expect == JsonExpect.KEY) expect = JsonExpect.COLON else afterValue()
            }

            c == '{' || c == '[' -> {
                if (expect != JsonExpect.VALUE) return text
                val close = if (c == '{') '}' else ']'
                var next = i + 1
                while (next < src.length && isJsonSpace(src[next])) next++
                if (next < src.length && src[next] == close) {
                    out.append(c).append(close)
                    i = next
                    afterValue()
                } else {
                    if (stack.size >= MAX_JSON_DEPTH) return text
                    stack += close
                    out.append(c)
                    newline()
                    expect = if (c == '{') JsonExpect.KEY else JsonExpect.VALUE
                }
            }

            c == '}' || c == ']' -> {
                if (expect != JsonExpect.COMMA_OR_CLOSE || stack.last() != c) return text
                stack.removeAt(stack.lastIndex)
                newline()
                out.append(c)
                afterValue()
            }

            c == ',' -> {
                if (expect != JsonExpect.COMMA_OR_CLOSE) return text
                out.append(',')
                newline()
                expect = if (stack.last() == '}') JsonExpect.KEY else JsonExpect.VALUE
            }

            c == ':' -> {
                if (expect != JsonExpect.COLON) return text
                out.append(": ")
                expect = JsonExpect.VALUE
            }

            else -> {
                if (expect != JsonExpect.VALUE) return text
                var end = i
                while (end < src.length && (src[end].isLetterOrDigit() || src[end] == '-' || src[end] == '+' || src[end] == '.')) end++
                if (end == i || !isJsonLiteral(src, i, end)) return text
                out.append(src, i, end)
                i = end - 1
                afterValue()
            }
        }
        i++
    }
    return if (expect == JsonExpect.END && out.length <= maxOut) out.toString() else text
}

/** The index of the quote closing the string opened at [start], or -1 if it never closes or holds a raw line break. */
private fun jsonStringEnd(s: String, start: Int): Int {
    var j = start + 1
    while (j < s.length) {
        when (s[j]) {
            '\\' -> j++
            '"' -> return j
            '\n', '\r' -> return -1
        }
        j++
    }
    return -1
}

private fun isJsonLiteral(s: String, start: Int, end: Int): Boolean {
    val word = s.substring(start, end)
    if (word == "true" || word == "false" || word == "null") return true
    val first = word[0]
    if (first != '-' && !first.isDigit()) return false
    return word.all { it.isDigit() || it == '-' || it == '+' || it == '.' || it == 'e' || it == 'E' } && word.any { it.isDigit() }
}

// ---------------------------------------------------------------------------------------------------------------------
// HTML

/**
 * [rawHtml] made safe and readable in an offline web view: scripts and meta refreshes removed, a Content-Security-Policy
 * that loads nothing from outside the page (inline styles and data: images only), a phone viewport, and baseline CSS
 * in the given colors that the page's own styles still override. A document gets them first thing, after only its
 * `<!DOCTYPE>`: the parser hoists them into the implicit `<head>` before any comment, tag or content, so no `<head>`
 * hidden in a comment can make anything load before the policy. A fragment is wrapped in a full document. Colors are
 * `#rgb`/`#rrggbb` (alpha allowed); anything else falls back.
 *
 * With [scripts], the page keeps its own inline scripts and the policy lets them run, for a page that draws itself.
 * Nothing else opens: still nothing from outside the page, no script by address, no `eval`. The policy does not stop
 * WebRTC, so the web view itself must keep the page off the network.
 */
fun wrapHtmlForOfflinePreview(
    rawHtml: String,
    dark: Boolean,
    bgHex: String,
    fgHex: String,
    linkHex: String,
    surfaceHex: String,
    scripts: Boolean = false,
): String {
    val html = removeTags(if (scripts) rawHtml else removeScripts(rawHtml), "meta") {
        it.contains("http-equiv", ignoreCase = true) && it.contains("refresh", ignoreCase = true)
    }
    val head = offlineHead(dark, bgHex, fgHex, linkHex, surfaceHex, scripts)
    val start = prologEnd(html)
    if (start > 0 || findTag(html, "html", 0) >= 0 || findTag(html, "head", 0) >= 0 || findTag(html, "body", 0) >= 0) {
        return html.substring(0, start) + head + html.substring(start)
    }
    return "<!DOCTYPE html>\n<html><head><meta charset=\"utf-8\">$head</head><body>\n$html\n</body></html>"
}

/** Past [html]'s leading whitespace and `<!DOCTYPE …>`, or 0 when it has no doctype. */
private fun prologEnd(html: String): Int {
    var i = 0
    while (i < html.length && (html[i].isWhitespace() || html[i] == '\uFEFF')) i++
    if (!html.startsWith("<!doctype", i, ignoreCase = true)) return 0
    val end = html.indexOf('>', i)
    return if (end < 0) 0 else end + 1
}

private const val OFFLINE_CSP = "default-src 'none'; style-src 'unsafe-inline'; img-src data:; font-src data:;"

/** Whether [html] holds a `<script>`: a page that may show little until its scripts run. */
fun htmlHasScripts(html: String): Boolean = findTag(html, "script", 0) >= 0

private fun offlineHead(dark: Boolean, bgHex: String, fgHex: String, linkHex: String, surfaceHex: String, scripts: Boolean): String {
    val bg = cssColor(bgHex, if (dark) "#121212" else "#ffffff")
    val fg = cssColor(fgHex, if (dark) "#e6e6e6" else "#1a1a1a")
    val link = cssColor(linkHex, if (dark) "#8ab4f8" else "#1a5fb4")
    val surface = cssColor(surfaceHex, if (dark) "#2a2a2a" else "#f0f0f0")
    val scheme = if (dark) "dark" else "light"
    return "<meta http-equiv=\"Content-Security-Policy\" content=\"$OFFLINE_CSP${if (scripts) " script-src 'unsafe-inline';" else ""}\">" +
        "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
        "<style>" +
        ":root{color-scheme:$scheme;}" +
        "html{-webkit-text-size-adjust:100%;}" +
        "body{margin:16px;background:$bg;color:$fg;" +
        "font:16px/1.55 -apple-system,BlinkMacSystemFont,system-ui,\"Segoe UI\",Roboto,\"Helvetica Neue\",Arial,sans-serif;" +
        "overflow-wrap:break-word;}" +
        "a{color:$link;}" +
        "img,video,svg,canvas{max-width:100%;height:auto;}" +
        "pre{overflow-x:auto;background:$surface;padding:12px;border-radius:8px;}" +
        "code,pre,kbd,samp{font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,\"Roboto Mono\",monospace;font-size:0.92em;}" +
        "table{border-collapse:collapse;display:block;max-width:100%;overflow-x:auto;}" +
        "th,td{border:1px solid $surface;padding:6px 10px;}" +
        "blockquote{margin:0;padding-left:12px;border-left:3px solid $surface;}" +
        "hr{border:none;border-top:1px solid $surface;}" +
        "</style>"
}

private fun cssColor(value: String, fallback: String): String {
    val hex = value.trim().removePrefix("#")
    val valid = hex.length in setOf(3, 4, 6, 8) && hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    return if (valid) "#$hex" else fallback
}

/** Where the next `<name` tag (any case, not `<nameX`) starts at or after [from], or -1. */
private fun findTag(s: String, name: String, from: Int): Int {
    var at = s.indexOf("<$name", from, ignoreCase = true)
    while (at >= 0) {
        val after = at + name.length + 1
        if (after >= s.length || s[after].isWhitespace() || s[after] == '>' || s[after] == '/') return at
        at = s.indexOf("<$name", after, ignoreCase = true)
    }
    return -1
}

/** [html] without its `<script>…</script>` elements; an unclosed one runs to the end. */
private fun removeScripts(html: String): String {
    var start = findTag(html, "script", 0)
    if (start < 0) return html
    val out = StringBuilder(html.length)
    var i = 0
    while (start >= 0) {
        out.append(html, i, start)
        val close = html.indexOf("</script", start, ignoreCase = true)
        i = if (close < 0) html.length else html.indexOf('>', close).let { if (it < 0) html.length else it + 1 }
        start = findTag(html, "script", i)
    }
    out.append(html, i, html.length)
    return out.toString()
}

/** [html] without the `<name …>` tags [drop] picks. */
private fun removeTags(html: String, name: String, drop: (String) -> Boolean): String {
    var start = findTag(html, name, 0)
    if (start < 0) return html
    val out = StringBuilder(html.length)
    var i = 0
    while (start >= 0) {
        val end = html.indexOf('>', start).let { if (it < 0) html.length else it + 1 }
        out.append(html, i, start)
        if (!drop(html.substring(start, end))) out.append(html, start, end)
        i = end
        start = findTag(html, name, i)
    }
    out.append(html, i, html.length)
    return out.toString()
}

// ---------------------------------------------------------------------------------------------------------------------
// Code

/**
 * A row of a code view: a line's 1-based [number], or null on the continuation of a line too long for one row. Every row
 * of such a line is [split]. It is data or minified code, drawn untinted: a row of hundreds of numbers is hundreds of
 * color spans, and laying those out as it scrolls in takes several frames.
 */
data class CodeLine(val number: Int?, val text: String, val split: Boolean = false)

/**
 * [text]'s lines, numbered from 1; any line break ends one, and a trailing one adds no empty last line. A line longer
 * than [maxLineChars] goes on in unnumbered rows (never splitting a surrogate pair), so a minified file lays out fast.
 */
fun codeLines(text: String, maxLineChars: Int = 1_000): List<CodeLine> {
    val piece = maxLineChars.coerceAtLeast(2)
    val lines = normalizeNewlines(text).split('\n')
    val count = if (lines.size > 1 && lines.last().isEmpty()) lines.size - 1 else lines.size
    val out = ArrayList<CodeLine>(count)
    for (n in 0 until count) {
        val line = lines[n]
        var start = 0
        do {
            var end = minOf(start + piece, line.length)
            if (end < line.length && line[end - 1].isHighSurrogate()) end--
            out += CodeLine(if (start == 0) n + 1 else null, line.substring(start, end), split = line.length > piece)
            start = end
        } while (start < line.length)
    }
    return out
}

/** The highest line number among [lines] (the last numbered one), 1 when none: how wide a line-number gutter must be. */
fun maxLineNumber(lines: List<CodeLine>): Int = lines.lastOrNull { it.number != null }?.number ?: 1

enum class TokenKind { PLAIN, KEYWORD, STRING, NUMBER, COMMENT, KEY }

data class CodeToken(val text: String, val kind: TokenKind)

private val KEYWORDS = setOf(
    // C family, JVM, Swift, Go, Rust, JS/TS, Dart, C#
    "if", "else", "when", "while", "for", "do", "return", "break", "continue", "switch", "case", "default", "goto",
    "fun", "func", "fn", "def", "function", "val", "var", "let", "const", "class", "object", "interface", "enum", "struct",
    "trait", "impl", "protocol", "extension", "typealias", "type", "sealed", "data", "open", "abstract", "final", "override",
    "private", "public", "protected", "internal", "static", "import", "package", "from", "as", "is", "in", "of", "new",
    "this", "self", "super", "try", "catch", "finally", "throw", "throws", "async", "await", "yield", "suspend", "inline",
    "lateinit", "companion", "init", "constructor", "extends", "implements", "instanceof", "typeof", "void", "guard",
    "where", "pub", "mut", "match", "use", "mod", "crate", "unsafe", "dyn", "move", "ref", "go", "defer", "chan", "select",
    "range", "map", "namespace", "using", "virtual", "operator", "template", "typename", "export", "module", "require",
    "true", "false", "null", "nil", "None", "True", "False", "undefined", "Unit", "lazy", "weak", "mutating", "inout",
    "int", "long", "short", "byte", "char", "float", "double", "boolean", "bool", "string", "unsigned", "signed",
    // Python, Ruby, shell
    "lambda", "pass", "raise", "except", "with", "global", "nonlocal", "elif", "del", "assert", "and", "or", "not",
    "end", "begin", "rescue", "ensure", "unless", "until", "then", "fi", "done", "esac", "local", "readonly", "echo",
    // SQL, upper case as it is usually written
    "SELECT", "FROM", "WHERE", "INSERT", "INTO", "VALUES", "UPDATE", "SET", "DELETE", "CREATE", "TABLE", "DROP", "ALTER",
    "JOIN", "LEFT", "RIGHT", "INNER", "OUTER", "ON", "AND", "OR", "NOT", "NULL", "AS", "ORDER", "BY", "GROUP", "HAVING",
    "LIMIT", "OFFSET", "PRIMARY", "KEY", "INDEX", "UNIQUE", "DEFAULT", "CASE", "WHEN", "THEN", "ELSE", "END", "IS", "IN",
    "EXISTS", "DISTINCT", "UNION", "ALL", "IF", "VIEW", "TRIGGER", "BEGIN", "COMMIT", "INTEGER", "TEXT", "REAL", "BLOB",
)

/**
 * [line] split into tinted runs, in one linear pass; the runs' texts join back to [line]. With [isJson], strings before
 * a `:` are keys and `true`/`false`/`null` keywords. Otherwise any language: line (`//`, `#`, `--`, `;`), block and `<!-- -->`
 * comments, quoted strings, numbers, common keywords and `@annotations`, and a line's leading `key:` (YAML, objects).
 * A line holds no state: a block comment or string spanning lines is tinted only where it starts.
 */
fun tokenizeCodeLine(line: String, isJson: Boolean): List<CodeToken> {
    val out = ArrayList<CodeToken>()
    val n = line.length
    var plainStart = 0
    var i = 0
    var lineStart = true
    var keyPosition = true

    fun emit(start: Int, end: Int, kind: TokenKind) {
        if (plainStart < start) out += CodeToken(line.substring(plainStart, start), TokenKind.PLAIN)
        out += CodeToken(line.substring(start, end), kind)
        plainStart = end
    }
    fun nextNonSpace(from: Int): Int {
        var j = from
        while (j < n && (line[j] == ' ' || line[j] == '\t')) j++
        return j
    }
    fun colonAfter(from: Int): Boolean {
        val j = nextNonSpace(from)
        return j < n && line[j] == ':' && (j + 1 >= n || line[j + 1] != ':')
    }

    while (i < n) {
        val c = line[i]
        val prev = if (i > 0) line[i - 1] else ' '
        if (!isJson) {
            val commentEnd = commentEnd(line, i, lineStart)
            if (commentEnd > i) {
                emit(i, commentEnd, TokenKind.COMMENT)
                i = commentEnd
                continue
            }
        }
        if (c == '"' || (!isJson && (c == '\'' || c == '`'))) {
            val end = stringEnd(line, i)
            if (end > i) {
                val key = colonAfter(end) && (isJson || keyPosition)
                emit(i, end, if (key) TokenKind.KEY else TokenKind.STRING)
                i = end
                lineStart = false
                keyPosition = false
                continue
            }
        }
        val numberStart = !(prev.isLetterOrDigit() || prev == '_' || prev == '$' || prev == '.')
        if (numberStart && (c.isDigit() || ((c == '-' || c == '.') && i + 1 < n && line[i + 1].isDigit() && (c == '.' || isJson)))) {
            var j = i + 1
            while (j < n) {
                val d = line[j]
                j = when {
                    d.isLetterOrDigit() || d == '_' -> j + 1
                    d == '.' && j + 1 < n && line[j + 1].isDigit() -> j + 1
                    (d == '+' || d == '-') && (line[j - 1] == 'e' || line[j - 1] == 'E') && j + 1 < n && line[j + 1].isDigit() -> j + 1
                    else -> break
                }
            }
            emit(i, j, TokenKind.NUMBER)
            i = j
            lineStart = false
            keyPosition = false
            continue
        }
        if (c.isLetter() || c == '_' || c == '$' || (c == '@' && !isJson && i + 1 < n && line[i + 1].isLetter())) {
            var j = i + 1
            while (j < n && (line[j].isLetterOrDigit() || line[j] == '_' || line[j] == '$')) j++
            val word = line.substring(i, j)
            val kind = when {
                isJson -> if (word == "true" || word == "false" || word == "null") TokenKind.KEYWORD else TokenKind.PLAIN
                c == '@' || word in KEYWORDS -> TokenKind.KEYWORD
                keyPosition && colonAfter(j) -> TokenKind.KEY
                else -> TokenKind.PLAIN
            }
            if (kind != TokenKind.PLAIN) emit(i, j, kind)
            i = j
            lineStart = false
            keyPosition = false
            continue
        }
        if (!c.isWhitespace()) {
            lineStart = false
            if (c != '-') keyPosition = false
        }
        i++
    }
    if (plainStart < n) out += CodeToken(line.substring(plainStart), TokenKind.PLAIN)
    return out
}

/** Where a comment starting at [i] ends (the line's end, or past its block or HTML comment closer), or [i] when none starts there. */
private fun commentEnd(line: String, i: Int, lineStart: Boolean): Int {
    val n = line.length
    val c = line[i]
    val next = if (i + 1 < n) line[i + 1] else ' '
    val prev = if (i > 0) line[i - 1] else ' '
    return when {
        c == '/' && next == '/' && prev != ':' -> n
        c == '/' && next == '*' -> line.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 }
        c == '<' && line.startsWith("<!--", i) -> line.indexOf("-->", i + 4).let { if (it < 0) n else it + 3 }
        c == '#' && ((lineStart && (next == ' ' || next == '!' || next == '#' || i + 1 >= n)) || (prev.isWhitespace() && !lineStart && next == ' ')) -> n
        c == '-' && next == '-' && (lineStart || prev.isWhitespace()) && (i + 2 >= n || line[i + 2] == ' ') -> n
        c == ';' && lineStart -> n
        c == '*' && lineStart && (next == ' ' || next == '/' || i + 1 >= n) -> n
        else -> i
    }
}

/** Past the quote closing the one at [i], skipping escapes; the line's end when unclosed, but [i] for an unclosed `'`. */
private fun stringEnd(line: String, i: Int): Int {
    val q = line[i]
    var j = i + 1
    while (j < line.length) {
        when (line[j]) {
            '\\' -> j++
            q -> return j + 1
        }
        j++
    }
    return if (q == '\'') i else line.length
}
