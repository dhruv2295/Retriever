package app.retriever.core

import app.retriever.core.MdBlock.CodeBlock
import app.retriever.core.MdBlock.Heading
import app.retriever.core.MdBlock.ListItem
import app.retriever.core.MdBlock.Paragraph
import app.retriever.core.MdSpan.Bold
import app.retriever.core.MdSpan.BoldItalic
import app.retriever.core.MdSpan.Code
import app.retriever.core.MdSpan.Italic
import app.retriever.core.MdSpan.Link
import app.retriever.core.MdSpan.Plain
import app.retriever.core.MdSpan.Strike
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.measureTime

class DocRenderTest {
    @Test
    fun aFileIsShownByItsExtensionThenItsType() {
        assertEquals(DocKind.MARKDOWN, docKind("Notes/README.MD", ""))
        assertEquals(DocKind.MARKDOWN, docKind("notes", "text/markdown; charset=utf-8"))
        assertEquals(DocKind.HTML, docKind("page.htm", "application/octet-stream"))
        assertEquals(DocKind.CSV, docKind("export", "text/comma-separated-values"))
        assertEquals(DocKind.JSON, docKind("data.json", "text/plain"))
        assertEquals(DocKind.CODE, docKind("build.gradle.kts", "text/plain"))
        assertEquals(DocKind.CODE, docKind("Dockerfile", ""))
        assertEquals(DocKind.OFFICE, docKind("report", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"))
        assertEquals(DocKind.PLAIN, docKind("app.log", "text/plain"))
        assertFalse(DocKind.OFFICE.canReadDirectly)
        assertFalse(DocKind.PLAIN.supportsRawToggle)
        assertFalse(DocKind.OFFICE.supportsRawToggle)
        assertTrue(DocKind.CODE.supportsRawToggle)
    }

    @Test
    fun markdownBlocks() {
        val md = "---\ntitle: Trip\n---\r\n# Plan #\r\nIntro line\r\nwraps here  \r\nand breaks.\r\n\r\nSub\n===\n\n" +
            "- [x] book\n  - [ ] pack\n    1. socks\n* plain\n\n> quoted\n> more\n\n***\n\n```kotlin\nval a = 1\n\n```\n\n" +
            "| Day | Where |\n|:---|---:|\n| Mon | Pune \\| Goa |\n| Tue |\n\n    indented()\n\n```\nnever closed"
        val blocks = parseMarkdown(md)
        assertEquals(
            listOf(
                CodeBlock("yaml", "title: Trip"),
                Heading(1, listOf(Plain("Plan"))),
                Paragraph(listOf(Plain("Intro line wraps here\nand breaks."))),
                Heading(1, listOf(Plain("Sub"))),
                ListItem("•", 0, true, listOf(Plain("book"))),
                ListItem("•", 1, false, listOf(Plain("pack"))),
                ListItem("1.", 2, null, listOf(Plain("socks"))),
                ListItem("•", 0, null, listOf(Plain("plain"))),
                MdBlock.Quote(listOf(Plain("quoted more"))),
                MdBlock.Rule,
                CodeBlock("kotlin", "val a = 1\n"),
                MdBlock.Table(
                    listOf(listOf(Plain("Day")), listOf(Plain("Where"))),
                    listOf(listOf(listOf(Plain("Mon")), listOf(Plain("Pune | Goa"))), listOf(listOf(Plain("Tue")), emptyList())),
                ),
                CodeBlock("", "indented()"),
                CodeBlock("", "never closed"),
            ),
            blocks,
        )
    }

    @Test
    fun markdownInline() {
        assertEquals(
            listOf(
                Bold("bold"), Plain(" "), Italic("it"), Plain(" "), BoldItalic("both"), Plain(" "), Strike("gone"), Plain(" "),
                Code("a*b"), Plain(" "), Link("docs", "https://x.dev/a_(b)"), Plain(" see "), Link("https://y.io/p", "https://y.io/p"),
                Plain(". snake_case_name 2 * 3 *not closed \\ "), Link("pic.png", "img/pic.png"),
            ),
            parseMarkdownInline(
                "**bold** _it_ ***both*** ~~gone~~ `a*b` [**docs**](https://x.dev/a_(b) \"title\") see https://y.io/p. " +
                    "snake\\_case_name 2 * 3 *not closed \\ ![](img/pic.png)",
            ),
        )
        assertEquals(listOf(Bold("see code")), parseMarkdownInline("**see `code`**"))
    }

    @Test
    fun hostileMarkdownStaysLinear() {
        val nasty = "*a _b [c `d ~~e ".repeat(40_000) + "\n" + "[".repeat(50_000) + "](" + "x".repeat(50_000)
        val took = measureTime { parseMarkdown(nasty) }
        assertTrue(took.inWholeSeconds < 5, "took $took")
        val huge = parseMarkdown("word ".repeat(100_000))
        assertEquals(Paragraph(listOf(Plain("…"))), huge.last())
    }

    @Test
    fun csvFollowsRfc4180() {
        val table = parseCsv("\uFEFFname,note,qty\r\n\"Smith, J\",\"said \"\"hi\"\"\nthen left\",3\r\n\r\nshort\r\n")
        assertEquals(listOf("name", "note", "qty"), table.headers)
        assertEquals(listOf(listOf("Smith, J", "said \"hi\"\nthen left", "3"), listOf("short", "", "")), table.rows)
        assertFalse(table.truncated)
        assertEquals(listOf("a", "b"), parseCsv("a;b\n1;2").headers)
        assertEquals(CsvTable(emptyList(), emptyList(), false), parseCsv(""))
    }

    @Test
    fun csvCutsRowsAndColumns() {
        val cut = parseCsv("h1,h2,h3\n1,2,3\n4,5,6\n", maxRows = 1, maxCols = 2)
        assertEquals(CsvTable(listOf("h1", "h2"), listOf(listOf("1", "2")), true), cut)
        assertFalse(parseCsv("h\n1\n2\n\n", maxRows = 2).truncated)
    }

    @Test
    fun jsonIsPrettyPrintedOrLeftAlone() {
        assertEquals(
            "{\n  \"a\": [\n    1,\n    -2.5e+3\n  ],\n  \"b\\\"q\": {},\n  \"c\": [],\n  \"d\": null\n}",
            prettyJson("{\"a\":[1, -2.5e+3],\"b\\\"q\":{ },\"c\":[],\"d\":null}"),
        )
        for (bad in listOf("{\"a\":1,}", "[1 2]", "{\"a\" 1}", "{1:2}", "[1]]", "\"open", "{} {}", "", "[01x]")) {
            assertEquals(bad, prettyJson(bad), bad)
        }
        assertEquals("[1,2]", prettyJson("[1,2]", maxChars = 3))
    }

    @Test
    fun htmlIsSandboxedForOfflineReading() {
        val page = wrapHtmlForOfflinePreview(
            "<HTML><Head><title>t</title><SCRIPT src=x></SCRIPT></head><body><header>h</header>" +
                "<meta http-equiv=\"refresh\" content=\"0;url=https://x\"><script>alert(1)</script><p>ok</p><script>never closed",
            dark = true,
            bgHex = "#000000",
            fgHex = "#fff",
            linkHex = "red;}body{display:none",
            surfaceHex = "#222",
        )
        assertFalse(page.contains("script", ignoreCase = true))
        assertFalse(page.contains("refresh"))
        assertTrue(page.startsWith("<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none';"))
        assertTrue("</style><HTML><Head><title>t</title></head>" in page)
        assertTrue("color-scheme:dark" in page && "background:#000000" in page && "a{color:#8ab4f8;}" in page)
        assertTrue(page.endsWith("<header>h</header><p>ok</p>"))

        val fragment = wrapHtmlForOfflinePreview("<p>hi</p>", false, "#fff", "#000", "#00f", "#eee")
        assertTrue(fragment.startsWith("<!DOCTYPE html>\n<html><head><meta charset=\"utf-8\"><meta http-equiv=\"Content-Security-Policy\""))
        assertTrue(fragment.endsWith("<body>\n<p>hi</p>\n</body></html>"))

        // Asked to run scripts, the page keeps its own, and the policy opens for inline script only.
        val scripted = wrapHtmlForOfflinePreview(
            "<meta http-equiv=\"refresh\" content=\"0;url=https://x\"><script>draw()</script>",
            false,
            "#fff",
            "#000",
            "#00f",
            "#eee",
            scripts = true,
        )
        assertTrue("content=\"default-src 'none'; style-src 'unsafe-inline'; img-src data:; font-src data:; script-src 'unsafe-inline';\"" in scripted)
        assertTrue(scripted.endsWith("<body>\n<script>draw()</script>\n</body></html>"))
        assertFalse(scripted.contains("refresh"))
        assertTrue(htmlHasScripts("<p><SCRIPT src=x>") && !htmlHasScripts("<p>scripted</p>"))
    }

    @Test
    fun htmlPolicyComesBeforeAHeadHiddenInAComment() {
        val trap = "<!-- <head> --><img src=\"https://tracker/p.png\">"
        val csp = "<meta http-equiv=\"Content-Security-Policy\""
        val page = wrapHtmlForOfflinePreview(trap, false, "#fff", "#000", "#00f", "#eee")
        assertTrue(page.startsWith(csp))
        assertTrue(page.indexOf(csp) < page.indexOf("<!--"))
        assertTrue(page.endsWith("</style>$trap"))

        val withDoctype = wrapHtmlForOfflinePreview("\n<!doctype HTML>$trap", false, "#fff", "#000", "#00f", "#eee")
        assertTrue(withDoctype.startsWith("\n<!doctype HTML>$csp"))
        assertTrue(withDoctype.indexOf(csp) < withDoctype.indexOf("<!--"))
    }

    @Test
    fun deepJsonIsLeftAloneQuickly() {
        val deep = "[".repeat(20_000) + "]".repeat(20_000)
        lateinit var pretty: String
        val took = measureTime { pretty = prettyJson(deep) }
        assertEquals(deep, pretty)
        assertTrue(took.inWholeSeconds < 1, "took $took")
        val wide = "[" + List(20_000) { "[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[1]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]" }.joinToString(",") + "]"
        assertEquals(wide, prettyJson(wide, maxChars = Int.MAX_VALUE))
    }

    @Test
    fun longQuoteMarkerRunStaysLinear() {
        lateinit var blocks: List<MdBlock>
        val took = measureTime { blocks = parseMarkdown(">".repeat(200_000) + " deep") }
        assertTrue(took.inWholeMilliseconds < 1_000, "took $took")
        assertEquals(listOf(MdBlock.Quote(listOf(Plain("deep")))), blocks)
        assertEquals(listOf(MdBlock.Quote(listOf(Plain("a b")))), parseMarkdown("> > a\n>>b"))
    }

    @Test
    fun markdownTableRowsAreCapped() {
        val md = "| n |\n|---|\n" + (1..2_000).joinToString("\n") { "| $it |" } + "\n\nafter"
        val blocks = parseMarkdown(md)
        val table = blocks[0] as MdBlock.Table
        assertEquals(MAX_TABLE_ROWS, table.rows.size)
        assertEquals(listOf(Plain("500")), table.rows.last()[0])
        assertTrue(table.truncated)
        assertEquals(Paragraph(listOf(Plain("after"))), blocks[1])
        assertFalse((parseMarkdown("| a |\n|---|\n| 1 |")[0] as MdBlock.Table).truncated)
    }

    @Test
    fun blocksAsPlainText() {
        val blocks = parseMarkdown("# Hi **there**\n\n- [x] done\n\n| a | b |\n|---|---|\n| 1 | `2` |\n\n---\n\n```\ncode\n```")
        assertEquals(listOf("Hi there", "done", "a b\n1 2", "", "code"), blocks.map { it.plainText() })
    }

    @Test
    fun codeLinesNumberRealLinesAndWrapLongOnes() {
        assertEquals(
            listOf(CodeLine(1, "a"), CodeLine(2, ""), CodeLine(3, "bcdef", split = true), CodeLine(null, "gh", split = true), CodeLine(4, "i")),
            codeLines("a\r\n\rbcdefgh\ni\n", maxLineChars = 5),
        )
        val wrapped = codeLines("x\n" + "y".repeat(25), maxLineChars = 10)
        assertEquals(listOf<Int?>(1, 2, null, null), wrapped.map { it.number })
        assertEquals(2, maxLineNumber(wrapped))
        assertEquals(1, maxLineNumber(emptyList()))
        assertEquals(listOf(CodeLine(1, "")), codeLines(""))
        assertEquals(listOf("ab", "\uD83D\uDE00c"), codeLines("ab\uD83D\uDE00c", maxLineChars = 3).map { it.text })
    }

    @Test
    fun csvColumnWidthsComeFromASample() {
        val table = CsvTable(listOf("id", "name"), listOf(listOf("1", "Alexandra"), listOf("12345", "Al"), listOf("1234567", "")), false)
        assertEquals(listOf(5, 9), table.columnChars(sampleRows = 2))
        assertEquals(listOf(7, 9), table.columnChars())
    }

    @Test
    fun codeLinesAreTintedAndJoinBack() {
        fun kinds(line: String, json: Boolean = false) = tokenizeCodeLine(line, json).also {
            assertEquals(line, it.joinToString("") { t -> t.text })
        }.filter { it.kind != TokenKind.PLAIN }.map { it.text to it.kind }

        assertEquals(
            listOf("val" to TokenKind.KEYWORD, "\"a\\\"b\"" to TokenKind.STRING, "0x1F" to TokenKind.NUMBER, "// note" to TokenKind.COMMENT),
            kinds("val s = \"a\\\"b\" + 0x1F // note"),
        )
        assertEquals(
            listOf("\"k\"" to TokenKind.KEY, "-1.5e3" to TokenKind.NUMBER, "true" to TokenKind.KEYWORD, "\"v\"" to TokenKind.STRING),
            kinds("  \"k\": [-1.5e3, true, \"v\"],", json = true),
        )
        assertEquals(listOf("name" to TokenKind.KEY, "# why" to TokenKind.COMMENT), kinds("- name: x2 # why"))
        assertEquals(listOf("@Test" to TokenKind.KEYWORD, "fun" to TokenKind.KEYWORD), kinds("@Test fun it's() {}"))
        assertEquals(listOf("/* a */" to TokenKind.COMMENT, "color" to TokenKind.KEY), kinds("/* a */ color: #fff;"))
        assertEquals(emptyList(), kinds(""))
    }
}
