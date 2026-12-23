// Ported from Retriever's Android DocScreen.kt (same project): a text file read from its own bytes and shown formatted,
// with a toggle back to its raw source. Modified for iOS: Markdown, CSV and code drawn in SwiftUI, HTML in a WKWebView
// that loads nothing from outside the page and runs no script until asked to.

import RetrieverCore
import SwiftUI
import WebKit

/// How a text file is drawn.
enum DocPane: Hashable {
    case markdown, html, csv, plain
    /// Monospaced, numbered lines: JSON pretty-printed or as written, tinted as code or not.
    case source(pretty: Bool, json: Bool, tint: Bool)
}

/// A text file prepared off the main actor for every way it can be shown.
struct DocContent {
    let text: String
    /// The file is longer than the reader reads; only its start is shown.
    let truncated: Bool
    /// The file's numbered rows. Markdown, CSV and HTML build them only when their raw source is first shown (nil until
    /// then), so a large file drawn formatted holds no second copy of itself.
    var lines: [CodeLine]?
    /// JSON pretty-printed; empty for other formats.
    let pretty: [CodeLine]
    let blocks: [any MdBlock]
    /// Each block's words, which Find walks.
    let blockTexts: [String]
    let table: CsvTable?
    /// The header row, then each row, as Find walks them.
    let rowTexts: [String]
    /// The longest cell of each column, in characters.
    let columnChars: [Int]
    /// An HTML page with scripts of its own: it may show little until they run.
    let scripted: Bool

    /// What Find steps through in `pane`: blocks, rows or lines.
    func segments(_ pane: DocPane) -> [String] {
        switch pane {
        case .markdown: blockTexts
        case .csv: rowTexts
        case .html: []
        case .plain: (lines ?? []).map(\.text)
        case .source(let pretty, _, _): (pretty ? self.pretty : lines ?? []).map(\.text)
        }
    }
}

/// The reader's pure parts: reading and decoding the file, choosing a pane, finding words, styling runs.
enum RichDoc {
    static let cap = Int(ExtractionKt.TEXT_BYTES)
    /// Longer lines are cut into rows this long, so one minified line never lays out as a single huge view.
    static let rowChars: Int32 = 1_000
    /// CSV columns are as wide as their widest cell among this many rows.
    static let sampleRows: Int32 = 200

    static func pane(_ kind: DocKind, raw: Bool) -> DocPane {
        if raw && kind.supportsRawToggle { return .source(pretty: false, json: kind == .json, tint: kind == .json || kind == .code || kind == .html) }
        switch kind {
        case .markdown: return .markdown
        case .html: return .html
        case .csv: return .csv
        case .json: return .source(pretty: true, json: true, tint: true)
        case .code: return .source(pretty: false, json: false, tint: true)
        default: return .plain
        }
    }

    /// The file's first `cap` bytes as text, prepared for `name`'s format; nil when it cannot be read.
    @concurrent static func load(_ url: URL, name: String, mime: String) async -> sending DocContent? {
        guard let handle = try? FileHandle(forReadingFrom: url) else { return nil }
        defer { try? handle.close() }
        let data: Data
        do {
            data = try handle.read(upToCount: cap + 1) ?? Data()
        } catch {
            return nil
        }
        return prepare(decode(data.prefix(cap)), truncated: data.count > cap, kind: DocRenderKt.docKind(name: name, mime: mime))
    }

    static func prepare(_ text: String, truncated: Bool, kind: DocKind) -> DocContent {
        var blocks: [any MdBlock] = []
        var table: CsvTable?
        var pretty: [CodeLine] = []
        var rowTexts: [String] = []
        var columnChars: [Int] = []
        switch kind {
        case .markdown:
            blocks = DocRenderKt.parseMarkdown(text: text)
        case .csv:
            let parsed = DocRenderKt.parseCsv(text: text, maxRows: 500, maxCols: 64)
            let all = [parsed.headers] + parsed.rows
            rowTexts = all.map { $0.joined(separator: " ") }
            columnChars = parsed.columnChars(sampleRows: sampleRows).map(\.intValue)
            table = parsed
        case .json:
            pretty = DocRenderKt.codeLines(text: DocRenderKt.prettyJson(text: text, maxChars: 200_000), maxLineChars: rowChars)
        default: break
        }
        let drawnAsLines = ![.markdown, .csv, .html].contains(kind)
        return DocContent(
            text: text, truncated: truncated, lines: drawnAsLines ? DocRenderKt.codeLines(text: text, maxLineChars: rowChars) : nil, pretty: pretty,
            blocks: blocks, blockTexts: blocks.map { DocRenderKt.plainText($0) }, table: table, rowTexts: rowTexts, columnChars: columnChars,
            scripted: kind == .html && DocRenderKt.htmlHasScripts(html: text))
    }

    /// `text`'s numbered rows, built off the main actor when raw source is first asked for.
    @concurrent static func lines(_ text: String) async -> sending [CodeLine] {
        DocRenderKt.codeLines(text: text, maxLineChars: rowChars)
    }

    /// UTF-8 straight from Foundation; a BOM, UTF-16, a sequence cut by the cap or a legacy code page goes to core.
    static func decode(_ data: Data) -> String {
        let utf8BOM: [UInt8] = [0xEF, 0xBB, 0xBF]
        if data.starts(with: utf8BOM), let text = String(data: data.dropFirst(3), encoding: .utf8) { return text }
        let utf16 = data.starts(with: [0xFF, 0xFE]) || data.starts(with: [0xFE, 0xFF])
        if !utf16, !data.contains(0), let text = String(data: data, encoding: .utf8) { return text }
        let bytes = KotlinByteArray(size: Int32(data.count))
        for (i, byte) in data.enumerated() { bytes.set(index: Int32(i), value: Int8(bitPattern: byte)) }
        return ExtractionKt.decodeText(bytes: bytes)
    }

    /// Every place any of `terms` occurs in `text`, ignoring case and accents, in order.
    static func ranges(of terms: [String], in text: String) -> [NSRange] {
        let s = text as NSString
        var out: [NSRange] = []
        for term in terms where !term.isEmpty {
            var from = 0
            while from < s.length {
                let found = s.range(of: term, options: [.caseInsensitive, .diacriticInsensitive], range: NSRange(location: from, length: s.length - from))
                if found.location == NSNotFound { break }
                out.append(found)
                from = found.location + max(found.length, 1)
            }
        }
        return out.sorted { $0.location < $1.location }
    }

    /// The segments holding any of `terms`, in order.
    @concurrent static func hits(_ segments: [String], terms: [String]) async -> [Int] {
        let terms = terms.filter { !$0.isEmpty }
        guard !terms.isEmpty else { return [] }
        return segments.indices.filter { i in terms.contains { segments[i].range(of: $0, options: [.caseInsensitive, .diacriticInsensitive]) != nil } }
    }

    /// `text` with `terms` marked, the current match's segment more strongly.
    static func mark(_ text: AttributedString, terms: [String], active: Bool) -> AttributedString {
        guard !terms.isEmpty else { return text }
        var out = text
        for found in ranges(of: terms, in: String(out.characters)) {
            guard let range = Range(found, in: out) else { continue }
            out[range].backgroundColor = active ? .orange : .yellow.opacity(0.6)
            out[range].foregroundColor = .black
        }
        return out
    }

    /// Inline Markdown as one styled run: bold, italic, struck, code and web or mail links.
    static func styled(_ spans: [any MdSpan]) -> AttributedString {
        var out = AttributedString()
        for span in spans {
            var piece = AttributedString(span.text)
            switch span {
            case is MdSpanBold: piece.inlinePresentationIntent = .stronglyEmphasized
            case is MdSpanItalic: piece.inlinePresentationIntent = .emphasized
            case is MdSpanBoldItalic: piece.inlinePresentationIntent = [.stronglyEmphasized, .emphasized]
            case is MdSpanStrike: piece.inlinePresentationIntent = .strikethrough
            case is MdSpanCode:
                piece.inlinePresentationIntent = .code
                piece.backgroundColor = Color(.secondarySystemFill)
            case let link as MdSpanLink:
                if let url = safeLink(link.url) {
                    piece.link = url
                } else {
                    piece.underlineStyle = .single
                }
            default: break
            }
            out += piece
        }
        return out
    }

    /// Only web and mail links open, in the browser or mail app the person picks; anything else stays text.
    static func safeLink(_ raw: String) -> URL? {
        guard let url = URL(string: raw.trimmingCharacters(in: .whitespaces)), let scheme = url.scheme?.lowercased() else { return nil }
        return ["http", "https", "mailto"].contains(scheme) ? url : nil
    }

    /// A line of code in its token colors.
    static func tinted(_ line: String, json: Bool) -> AttributedString {
        var out = AttributedString()
        for token in DocRenderKt.tokenizeCodeLine(line: line, isJson: json) {
            var piece = AttributedString(token.text)
            piece.foregroundColor = color(token.kind)
            if token.kind == .keyword { piece.inlinePresentationIntent = .stronglyEmphasized }
            out += piece
        }
        return out
    }

    static func color(_ kind: TokenKind) -> Color {
        switch kind {
        case .keyword, .number: .purple
        case .string: .orange
        case .comment: .secondary
        case .key: .accentColor
        default: .primary
        }
    }

    /// The offline web view loads only the page itself: links, redirects, frames and form posts are all cancelled.
    static func allows(_ url: URL?, type: WKNavigationType) -> Bool {
        type == .other && (url == nil || url?.scheme?.lowercased() == "about")
    }

    /// WebKit blocks every load but the page itself and its data: images and fonts, whatever the page's own
    /// Content-Security-Policy says, so even a page the wrapper misreads fetches nothing from outside. (WebKit's rule
    /// patterns have no `|`, so data: and about: are let through by a rule each.)
    static let offlineRules = #"""
        [{"trigger":{"url-filter":".*"},"action":{"type":"block"}},
        {"trigger":{"url-filter":"^data:"},"action":{"type":"ignore-previous-rules"}},
        {"trigger":{"url-filter":"^about:"},"action":{"type":"ignore-previous-rules"}}]
        """#

    @MainActor private static var compiledRules: WKContentRuleList?

    /// `offlineRules` compiled once per launch; nil if WebKit refuses them, and then no page is shown.
    @MainActor static func offlineRuleList() async -> WKContentRuleList? {
        if let compiledRules { return compiledRules }
        let compiled = try? await WKContentRuleListStore.default().compileContentRuleList(
            forIdentifier: "retriever.offline-preview", encodedContentRuleList: offlineRules)
        compiledRules = compiled
        return compiled
    }

    /// `color` in light or dark as `#rrggbb`.
    static func hex(_ color: UIColor, dark: Bool) -> String {
        let resolved = color.resolvedColor(with: UITraitCollection(userInterfaceStyle: dark ? .dark : .light))
        var (r, g, b, a): (CGFloat, CGFloat, CGFloat, CGFloat) = (0, 0, 0, 0)
        guard resolved.getRed(&r, green: &g, blue: &b, alpha: &a) else { return "" }
        // Wide-gamut colors come back outside 0...1.
        func byte(_ v: CGFloat) -> Int { Int((min(max(v, 0), 1) * 255).rounded()) }
        return String(format: "#%02x%02x%02x", byte(r), byte(g), byte(b))
    }

    /// The page made safe to show offline, in the app's colors; with `scripts`, it keeps its own inline scripts.
    @concurrent static func offlineHTML(_ html: String, dark: Bool, colors: [String], scripts: Bool = false) async -> String {
        DocRenderKt.wrapHtmlForOfflinePreview(
            rawHtml: html, dark: dark, bgHex: colors[0], fgHex: colors[1], linkHex: colors[2], surfaceHex: colors[3], scripts: scripts)
    }
}

/// A text file shown formatted, with its raw source a tap away, Find, and Copy.
struct RichDocView: View {
    let file: SourceFile
    let url: URL
    private let kind: DocKind
    @State private var content: DocContent?
    @State private var failed = false
    @State private var rawMode = false
    @State private var finding = false
    @State private var typed = ""
    /// What is marked: the search's own words when opened from a result, then whatever Find asked for.
    @State private var terms: [String]
    @State private var asked = false
    /// The segments (blocks, rows or lines) holding `terms`, and which of them is current.
    @State private var hits: [Int] = []
    @State private var match = 0
    @State private var jump: PageJump?
    /// Each new value opens the web view's own find bar.
    @State private var findInPage: UUID?
    @State private var html: String?
    /// The page's own scripts run: asked for each time the file is opened.
    @State private var scripts = false
    /// Code lines fold to the width; the choice holds from file to file until the app restarts, as on Android.
    @State private var wrap = RichDocView.wrapLines
    private static var wrapLines = false
    @State private var copied = false
    @Environment(\.colorScheme) private var colorScheme
    @Environment(FileActions.self) private var actions: FileActions?

    init(file: SourceFile, url: URL, words: [String] = []) {
        (self.file, self.url) = (file, url)
        kind = DocRenderKt.docKind(name: file.name, mime: file.mime)
        _terms = State(initialValue: words.filter { $0.count >= 3 })
    }

    private var pane: DocPane { RichDoc.pane(kind, raw: rawMode) }

    private struct HitKey: Equatable {
        let terms: [String]
        let pane: DocPane
        let loaded: Bool
        let lines: Bool
    }

    var body: some View {
        Group {
            if let content {
                reader(content)
            } else if failed {
                StateView(mood: .trouble, title: Words.shared.strings.couldntOpenFile, message: Words.shared.strings.damagedOrUnsupported) {
                    Button(Words.shared.strings.openInAnotherApp) { actions?.select(.open, file: file) }
                }
            } else {
                ProgressView()
            }
        }
        .safeAreaInset(edge: .top, spacing: 0) {
            if finding, content != nil, pane != .html {
                FindBar(prompt: Words.shared.strings.searchInDoc, text: $typed, submit: find) { finding = false }
            }
        }
        .safeAreaInset(edge: .bottom, spacing: 0) {
            if content != nil, pane != .html, !hits.isEmpty || (asked && !terms.isEmpty) {
                MatchBar(match: match, total: hits.count, step: step).padding(.bottom, 8)
            }
        }
        .toolbar {
            ToolbarItemGroup(placement: .topBarTrailing) {
                if let content { tools(content) }
            }
        }
        .onChange(of: wrap) { _, now in Self.wrapLines = now }
        .task {
            guard content == nil, !failed else { return }
            let loaded = await RichDoc.load(url, name: file.name, mime: file.mime)
            guard !Task.isCancelled else { return }
            if let loaded { content = loaded } else { failed = true }
        }
        .task(id: rawMode) {
            guard rawMode, let text = content?.text, content?.lines == nil else { return }
            let lines = await RichDoc.lines(text)
            if !Task.isCancelled { content?.lines = lines }
        }
        .task(id: HitKey(terms: terms, pane: pane, loaded: content != nil, lines: content?.lines != nil)) {
            guard let content else { return }
            let found = await RichDoc.hits(content.segments(pane), terms: terms)
            guard !Task.isCancelled else { return }
            hits = found
            match = 0
            if let first = found.first { jump = PageJump(page: first) }
        }
        .task(id: [colorScheme == .dark, content != nil, scripts]) {
            guard kind == .html, let text = content?.text else { return }
            let dark = colorScheme == .dark
            let link = UIColor(Color.accentColor)
            let colors = [UIColor.systemBackground, .label, link, .secondarySystemBackground].map { RichDoc.hex($0, dark: dark) }
            let page = await RichDoc.offlineHTML(text, dark: dark, colors: colors, scripts: scripts)
            if !Task.isCancelled { html = page }
        }
        .task(id: copied) {
            guard copied else { return }
            try? await Task.sleep(for: .seconds(2))
            if !Task.isCancelled { copied = false }
        }
    }

    @ViewBuilder private func reader(_ content: DocContent) -> some View {
        let active = hits.indices.contains(match) ? hits[match] : nil
        ScrollViewReader { proxy in
            Group {
                switch pane {
                case .markdown: MarkdownPane(blocks: content.blocks, terms: terms, active: active, truncated: content.truncated)
                case .html:
                    if let html {
                        VStack(spacing: 0) {
                            if content.scripted && !scripts {
                                HStack {
                                    Note(Words.shared.strings.scriptsOff)
                                    Spacer()
                                    // A web view runs scripts or not for its whole life: with no page to show, this one goes,
                                    // and the page built with its scripts gets a new one.
                                    Button(Words.shared.strings.runScripts) { (scripts, self.html) = (true, nil) }
                                }
                                .padding(.horizontal)
                                .padding(.vertical, 8)
                                .background(.bar)
                            }
                            HTMLPane(html: html, find: findInPage, scripts: scripts).ignoresSafeArea(edges: .bottom)
                        }
                    } else {
                        ProgressView()
                    }
                case .csv:
                    if let table = content.table {
                        CSVPane(table: table, columnChars: content.columnChars, terms: terms, active: active, truncated: content.truncated)
                    }
                case .plain:
                    if let lines = content.lines { LinesPane(lines: lines, style: .plain, terms: terms, active: active, truncated: content.truncated) }
                case .source(let pretty, let json, let tint):
                    if let lines = pretty ? content.pretty : content.lines {
                        LinesPane(lines: lines, style: .source(json: json, tint: tint), terms: terms, active: active, truncated: content.truncated, wrap: wrap)
                            // Not in the bar: a phone's bar is full, and one more item pushes the file's name out. An inset,
                            // so the last lines scroll clear of it.
                            .safeAreaInset(edge: .bottom, alignment: .trailing, spacing: 0) {
                                Toggle(isOn: $wrap) { Label(Words.shared.strings.wrapLines, systemImage: "arrow.turn.down.left") }
                                    .toggleStyle(.button)
                                    .labelStyle(.iconOnly)
                                    .buttonBorderShape(.circle)
                                    .controlSize(.large)
                                    .background(.regularMaterial, in: Circle())
                                    .padding()
                            }
                    } else {
                        ProgressView()
                    }
                }
            }
            .onChange(of: jump) { _, now in
                if let now { withAnimation { proxy.scrollTo(now.page, anchor: UnitPoint(x: 0, y: 0.4)) } }
            }
        }
    }

    @ViewBuilder private func tools(_ content: DocContent) -> some View {
        if kind.supportsRawToggle {
            Button {
                rawMode.toggle()
            } label: {
                Label(
                    rawMode ? Words.shared.strings.renderedView : Words.shared.strings.rawView,
                    systemImage: rawMode ? "eye" : "chevron.left.forwardslash.chevron.right"
                )
                .labelStyle(.iconOnly)
            }
        }
        Button {
            if pane == .html {
                findInPage = UUID()
            } else {
                finding.toggle()
            }
        } label: {
            Label(Words.shared.strings.searchInDoc, systemImage: "magnifyingglass").labelStyle(.iconOnly)
        }
        Button {
            UIPasteboard.general.string = content.text
            copied = true
            AccessibilityNotification.Announcement(Words.shared.strings.textCopied).post()
        } label: {
            Label(copied ? Words.shared.strings.textCopied : Words.shared.strings.copyDocument, systemImage: copied ? "checkmark" : "doc.on.doc")
                .labelStyle(.iconOnly)
        }
    }

    private func find() {
        let q = typed.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return }
        asked = true
        if terms == [q] {
            match = 0
            if let first = hits.first { jump = PageJump(page: first) }
        }
        terms = [q]
    }

    private func step(_ delta: Int) {
        match = ReaderMatches.step(match, by: delta, total: hits.count)
        if hits.indices.contains(match) { jump = PageJump(page: hits[match]) }
    }
}

// MARK: Markdown

struct MarkdownPane: View {
    let blocks: [any MdBlock]
    let terms: [String]
    let active: Int?
    let truncated: Bool

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 12) {
                if truncated { Note(Words.shared.strings.previewTruncated) }
                ForEach(blocks.indices, id: \.self) { i in
                    MarkdownBlock(block: blocks[i], terms: terms, active: active == i).id(i)
                }
            }
            .textSelection(.enabled)
            .padding()
            .frame(maxWidth: 760, alignment: .leading)
            .frame(maxWidth: .infinity)
        }
    }
}

private struct MarkdownBlock: View {
    let block: any MdBlock
    let terms: [String]
    let active: Bool

    var body: some View {
        switch block {
        case let b as MdBlockHeading:
            Text(text(b.spans)).font(Self.heading(Int(b.level))).foregroundStyle(b.level >= 6 ? .secondary : .primary)
                .padding(.top, b.level <= 2 ? 8 : 2)
                .accessibilityAddTraits(.isHeader)
        case let b as MdBlockParagraph:
            Text(text(b.spans)).fixedSize(horizontal: false, vertical: true)
        case let b as MdBlockCodeBlock:
            ScrollView(.horizontal) {
                Text(RichDoc.mark(AttributedString(b.code), terms: terms, active: active))
                    .font(.system(.callout, design: .monospaced))
                    .fixedSize()
                    .padding(12)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 8))
        case let b as MdBlockQuote:
            HStack(spacing: 10) {
                RoundedRectangle(cornerRadius: 1.5).fill(.tint).frame(width: 3)
                Text(text(b.spans)).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
            }
            .fixedSize(horizontal: false, vertical: true)
        case let b as MdBlockListItem:
            HStack(alignment: .firstTextBaseline, spacing: 8) {
                if let checked = b.checked?.boolValue {
                    Image(systemName: checked ? "checkmark.square.fill" : "square").foregroundStyle(checked ? AnyShapeStyle(.tint) : AnyShapeStyle(.secondary))
                } else {
                    Text(verbatim: b.bullet).monospacedDigit().foregroundStyle(.secondary)
                }
                Text(text(b.spans)).fixedSize(horizontal: false, vertical: true)
            }
            .padding(.leading, CGFloat(b.indent) * 20)
        case let b as MdBlockTable:
            ScrollView(.horizontal) {
                Grid(alignment: .leading, horizontalSpacing: 0, verticalSpacing: 0) {
                    GridRow {
                        ForEach(b.headers.indices, id: \.self) { c in cell(b.headers[c], fill: Color.accentColor.opacity(0.12)).bold() }
                    }
                    ForEach(b.rows.indices, id: \.self) { r in
                        GridRow {
                            ForEach(b.rows[r].indices, id: \.self) { c in
                                cell(b.rows[r][c], fill: r.isMultiple(of: 2) ? Color.clear : Color(.secondarySystemBackground))
                            }
                        }
                    }
                    // Rows past core's limit were left out.
                    if b.truncated {
                        GridRow {
                            Text(verbatim: "…")
                                .foregroundStyle(.secondary)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 4)
                                .gridCellColumns(max(b.headers.count, 1))
                                .accessibilityLabel(Words.shared.strings.previewTruncated)
                        }
                    }
                }
                .overlay { RoundedRectangle(cornerRadius: 6).strokeBorder(Color(.separator)) }
                .clipShape(RoundedRectangle(cornerRadius: 6))
            }
        case is MdBlockRule:
            Divider().padding(.vertical, 4)
        default:
            EmptyView()
        }
    }

    private func text(_ spans: [any MdSpan]) -> AttributedString { RichDoc.mark(RichDoc.styled(spans), terms: terms, active: active) }

    private func cell(_ spans: [any MdSpan], fill: Color) -> some View {
        Text(text(spans))
            .frame(minWidth: 48, maxWidth: 280, alignment: .leading)
            .padding(.horizontal, 10)
            .padding(.vertical, 6)
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
            .background(fill)
            .border(Color(.separator), width: 0.5)
    }

    static func heading(_ level: Int) -> Font {
        switch level {
        case 1: .title.bold()
        case 2: .title2.bold()
        case 3: .title3.weight(.semibold)
        case 4: .headline
        case 5: .subheadline.bold()
        default: .footnote.bold()
        }
    }
}

// MARK: CSV

struct CSVPane: View {
    let table: CsvTable
    let columnChars: [Int]
    let terms: [String]
    let active: Int?
    let truncated: Bool
    @ScaledMetric(relativeTo: .callout) private var charWidth = 8.0

    var body: some View {
        ScrollView([.horizontal, .vertical]) {
            LazyVStack(alignment: .leading, spacing: 0, pinnedViews: [.sectionHeaders]) {
                Section {
                    ForEach(table.rows.indices, id: \.self) { r in
                        row(table.rows[r], segment: r + 1)
                            .background(r.isMultiple(of: 2) ? Color.clear : Color(.secondarySystemBackground))
                            .id(r + 1)
                    }
                    if truncated || table.truncated { Note(Words.shared.strings.previewTruncated).padding() }
                } header: {
                    row(table.headers, segment: 0)
                        .font(.callout.weight(.semibold))
                        .background(Color.accentColor.opacity(0.15))
                        .background(.bar)
                        .id(0)
                }
            }
            .textSelection(.enabled)
        }
    }

    private func row(_ cells: [String], segment: Int) -> some View {
        HStack(spacing: 0) {
            ForEach(cells.indices, id: \.self) { c in
                Text(RichDoc.mark(AttributedString(cells[c]), terms: terms, active: active == segment))
                    .lineLimit(3)
                    .frame(width: width(c), alignment: .leading)
                    .padding(.horizontal, 10)
                    .padding(.vertical, 6)
                    .overlay(alignment: .trailing) { Divider() }
            }
        }
        .font(.callout)
        .overlay(alignment: .bottom) { Divider() }
    }

    private func width(_ column: Int) -> CGFloat {
        let chars = columnChars.indices.contains(column) ? columnChars[column] : 8
        return min(max(CGFloat(chars) * charWidth, 48), 280)
    }
}

// MARK: Lines

struct LinesPane: View {
    enum Style: Equatable {
        case plain
        case source(json: Bool, tint: Bool)
    }

    let lines: [CodeLine]
    let style: Style
    let terms: [String]
    let active: Int?
    let truncated: Bool
    /// Source lines fold to the width instead of scrolling sideways.
    var wrap = false
    @ScaledMetric(relativeTo: .callout) private var digitWidth = 9.0

    var body: some View {
        switch style {
        case .plain:
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 2) {
                    if truncated { Note(Words.shared.strings.previewTruncated).padding(.bottom, 8) }
                    ForEach(lines.indices, id: \.self) { i in
                        Text(RichDoc.mark(AttributedString(lines[i].text.isEmpty ? " " : lines[i].text), terms: terms, active: active == i))
                            .fixedSize(horizontal: false, vertical: true)
                            .id(i)
                    }
                }
                .textSelection(.enabled)
                .padding()
                .frame(maxWidth: 760, alignment: .leading)
                .frame(maxWidth: .infinity)
            }
        case .source(let json, let tint):
            // The highest number, not the last row's: a long last line ends in unnumbered rows.
            let gutter = CGFloat(String(DocRenderKt.maxLineNumber(lines: lines)).count) * digitWidth
            ScrollView(wrap ? .vertical : [.horizontal, .vertical]) {
                LazyVStack(alignment: .leading, spacing: 0) {
                    if truncated { Note(Words.shared.strings.previewTruncated).padding(.bottom, 8) }
                    ForEach(lines.indices, id: \.self) { i in
                        let line = lines[i]
                        HStack(alignment: .firstTextBaseline, spacing: 12) {
                            Text(verbatim: line.number.map { String($0.intValue) } ?? "")
                                .foregroundStyle(.tertiary)
                                .frame(width: gutter, alignment: .trailing)
                                .accessibilityHidden(true)
                            Text(
                                RichDoc.mark(
                                    tint && !line.split ? RichDoc.tinted(line.text, json: json) : AttributedString(line.text.isEmpty ? " " : line.text),
                                    terms: terms,
                                    active: active == i)
                            )
                            .fixedSize(horizontal: !wrap, vertical: true)
                        }
                        .frame(maxWidth: wrap ? .infinity : nil, alignment: .leading)
                        .id(i)
                    }
                }
                .font(.system(.callout, design: .monospaced))
                // No language, so a wrapped line breaks without the hyphens prose gets: they would read as part of the code.
                .typesettingLanguage(.explicit(Locale.Language(identifier: "zxx")))
                .textSelection(.enabled)
                .scrollTargetLayout()
                .padding()
            }
            .modifier(HoldTopRow(wrap: wrap))
        }
    }
}

/// Keeps the top row in place when Wrap lines changes every row's height. A view of its own, so a scroll that moves
/// the top row doesn't run the list's body again.
private struct HoldTopRow: ViewModifier {
    let wrap: Bool
    @State private var top: Int?

    func body(content: Content) -> some View {
        ScrollViewReader { proxy in
            content
                .scrollPosition(id: $top, anchor: .topLeading)
                // The position alone isn't kept when the scroll view also changes its axes.
                .onChange(of: wrap) { proxy.scrollTo(top, anchor: .topLeading) }
        }
    }
}

// MARK: HTML

/// The page in a web view that runs no script and loads nothing: core's wrapper strips scripts and refreshes and adds a
/// Content-Security-Policy that allows only inline styles and data: images and fonts, a content rule list blocks every
/// load but data: and about: whatever the page says, and every navigation after the page itself is cancelled. The page
/// loads only once the rule list is in place. With `scripts`, the page keeps and runs its own inline scripts, for one
/// that draws itself; the loads and navigations stay blocked.
private struct HTMLPane: UIViewRepresentable {
    let html: String
    let find: UUID?
    let scripts: Bool

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIView(context: Context) -> WKWebView {
        let configuration = WKWebViewConfiguration()
        let content = WKUserContentController()
        configuration.userContentController = content
        configuration.defaultWebpagePreferences.allowsContentJavaScript = scripts
        // The rule list stops what a script loads, but not WebRTC: a page with a peer's address written in sent UDP
        // packets out. Lockdown Mode takes WebRTC away from the page (with WebGL, WebAssembly and the JIT). Only ever
        // set on: WebKit throws when an app that is no browser turns it off.
        if scripts { configuration.defaultWebpagePreferences.isLockdownModeEnabled = true }
        configuration.websiteDataStore = .nonPersistent()
        configuration.dataDetectorTypes = []
        let view = WKWebView(frame: .zero, configuration: configuration)
        view.navigationDelegate = context.coordinator
        view.isFindInteractionEnabled = true
        view.isOpaque = false
        view.backgroundColor = .clear
        view.allowsLinkPreview = false
        let coordinator = context.coordinator
        coordinator.shown = html
        coordinator.find = find
        Task { [weak view] in
            guard let rules = await RichDoc.offlineRuleList(), let view else { return }
            content.add(rules)
            coordinator.blocking = true
            view.loadHTMLString(coordinator.shown, baseURL: nil)
        }
        return view
    }

    func updateUIView(_ view: WKWebView, context: Context) {
        if html != context.coordinator.shown {
            context.coordinator.shown = html
            if context.coordinator.blocking { view.loadHTMLString(html, baseURL: nil) }
        }
        if find != context.coordinator.find {
            context.coordinator.find = find
            view.findInteraction?.presentFindNavigator(showingReplace: false)
        }
    }

    @MainActor final class Coordinator: NSObject, WKNavigationDelegate {
        var shown = ""
        var find: UUID?
        /// The rule list is attached; until then nothing loads.
        var blocking = false

        func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction) async -> WKNavigationActionPolicy {
            RichDoc.allows(navigationAction.request.url, type: navigationAction.navigationType) ? .allow : .cancel
        }
    }
}
