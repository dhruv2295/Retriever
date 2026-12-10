// Ported from Retriever's Android PdfPageScreen.kt and PlayerScreen.kt (same project): open a file where it
// matched. Modified for iOS: PDFKit's PDFView at the page with the matched words highlighted, AVPlayerViewController
// at the moment, a zoomable photo, text documents formatted in RichDocView, and Quick Look for everything else.

import AVFoundation
import AVKit
import ImageIO
import PDFKit
import Photos
import QuickLook
import RetrieverCore
import SwiftUI
import VisionKit

/// A file's place in the list it was opened from.
struct Place: Hashable {
    var files: [SourceFile]
    var index: Int

    var file: SourceFile { files[index] }

    /// "2 of 5"; nothing for a lone file, so a restored route never shows a swipe cue it cannot honor.
    static func label(index: Int, count: Int) -> String? {
        count > 1 ? Words.shared.strings.positionOf(at: Int32(truncatingIfNeeded: index + 1), count: Int32(truncatingIfNeeded: count)) : nil
    }
}

/// The words a viewer shows over a file.
enum ViewerCopy {
    static func match(page: Int?) -> String? { page.map { Words.shared.strings.matchOnPage(page: Int32(truncatingIfNeeded: $0)) } }
    static func page(_ page: Int, of total: Int) -> String? {
        total > 1 ? Words.shared.strings.pageOf(page: Int32(truncatingIfNeeded: page), count: Int32(truncatingIfNeeded: total)) : nil
    }
    static func match(ms: Int64?) -> String? { ms.map { Words.shared.strings.matchAt(time: clock(seconds: Int($0 / 1000))) } }

    /// "1:05" or "1:02:05", as the result's badge and Android write it.
    static func clock(seconds: Int) -> String { Locator.shared.time(sec: Int32(clamping: seconds)) }
}

/// A file shown in the app at the place it matched.
enum Viewing: Hashable {
    case pdf(Place, page: Int?, words: [String])
    /// `query` finds the video's other matching moments; "" opens it without them.
    case media(Place, ms: Int64?, query: String = "")
    case photos([SourceFile], index: Int)
    case document(Place, locator: String, words: [String])
}

/// Opens a file at its match: in the app for PDFs, media and library photos, in Quick Look otherwise.
struct OpenFile {
    var action: (SourceFile, String, [String], [SourceFile]) -> Void = { _, _, _, _ in }

    /// `among` is the list the file was tapped in, so photos swipe and the other viewers step through its neighbours.
    func callAsFunction(_ file: SourceFile, locator: String = "", words: [String] = [], among: [SourceFile] = []) {
        action(file, locator, words, among)
    }
}

extension EnvironmentValues {
    @Entry var openFile = OpenFile()
}

/// Library photos open in the app (not iCloud-only PDFs or videos).
private func isPhoto(_ file: SourceFile) -> Bool {
    file.uri.hasPrefix("ph://") && file.kind != .video && file.kind != .pdf
}

/// Opened from another app: not in the index, so nothing that needs its stored row (star, file actions, its read text).
func isOutside(_ file: SourceFile) -> Bool { file.uri.hasPrefix("file://") }

private func isFolderPDF(_ file: SourceFile) -> Bool { file.kind == .pdf && !file.uri.hasPrefix("ph://") }
private func isMedia(_ file: SourceFile) -> Bool { file.kind == .video || file.kind == .audio }
private func isQuickLook(_ file: SourceFile) -> Bool { file.kind != .pdf && !isMedia(file) && !isPhoto(file) }

/// `file` among the neighbours its viewer can step through; alone when the list does not hold it.
private func place(_ file: SourceFile, among: [SourceFile], where keep: (SourceFile) -> Bool) -> Place {
    let list = among.filter(keep)
    guard let index = list.firstIndex(where: { $0.uri == file.uri }) else { return Place(files: [file], index: 0) }
    return Place(files: list, index: index)
}

/// What opening a file means. A page or a moment is a match only when the locator named one.
func viewing(_ file: SourceFile, locator: String, words: [String], among: [SourceFile] = []) -> Viewing {
    if isFolderPDF(file) {
        return .pdf(place(file, among: among, where: isFolderPDF), page: Locator.shared.pageOf(l: locator)?.intValue, words: words)
    }
    if isMedia(file) {
        return .media(place(file, among: among, where: isMedia), ms: Locator.shared.msOf(l: locator)?.int64Value, query: words.joined(separator: " "))
    }
    guard isPhoto(file) else { return .document(place(file, among: among, where: isQuickLook), locator: locator, words: words) }
    let photos = among.filter(isPhoto)
    return .photos(photos.contains { $0.uri == file.uri } ? photos : [file], index: photos.firstIndex { $0.uri == file.uri } ?? 0)
}

/// The words to highlight inside the file: those a keyword match marked, else the query's own words.
func highlightWords(snippet: String?, query: String?) -> [String] {
    let marked = Format.markedWords(snippet)
    if !marked.isEmpty { return marked }
    return query.map { HighlightKt.highlightTerms(query: $0) } ?? []
}

@MainActor @ViewBuilder func viewer(_ v: Viewing) -> some View {
    switch v {
    case .pdf(let place, let page, let words): PDFViewer(place: place, page: page, words: words)
    case .media(let place, let ms, let query): MediaViewer(place: place, ms: ms, query: query)
    case .photos(let files, let index): PhotoViewer(files: files, index: index)
    case .document(let place, let locator, let words): DocumentViewer(place: place, locator: locator, words: words)
    }
}

// MARK: Shared chrome

/// Back, the name, Share, Star and one overflow. On a narrow screen Star lives in the overflow, which always has it.
private struct ViewerBar<Extra: View>: ViewModifier {
    let file: SourceFile
    var detail: String?
    @ViewBuilder let extra: Extra
    @Environment(\.horizontalSizeClass) private var sizeClass

    func body(content: Content) -> some View {
        content
            .navigationTitle(file.name)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                if let detail {
                    ToolbarItem(placement: .principal) {
                        VStack(spacing: 0) {
                            Text(file.name).font(.headline).lineLimit(1)
                            Text(detail).font(.caption).foregroundStyle(.secondary)
                        }.accessibilityElement(children: .combine)
                    }
                }
                ToolbarItemGroup(placement: .topBarTrailing) {
                    ShareButton(file: file)
                    extra
                    if !isOutside(file) {
                        if sizeClass == .regular { StarButton(file: file) }
                        FileOverflow(file: file)
                    }
                }
            }
    }
}

extension View {
    fileprivate func viewerBar(_ file: SourceFile, detail: String? = nil) -> some View {
        modifier(ViewerBar(file: file, detail: detail) { EmptyView() })
    }

    fileprivate func viewerBar(_ file: SourceFile, detail: String? = nil, @ViewBuilder extra: () -> some View) -> some View {
        modifier(ViewerBar(file: file, detail: detail, extra: extra))
    }
}

/// Previous and next file as buttons, so a pan or a seek is never taken for a page turn.
private struct StepBar: ToolbarContent {
    let count: Int
    @Binding var index: Int

    var body: some ToolbarContent {
        ToolbarItemGroup(placement: .bottomBar) {
            Button {
                index -= 1
            } label: {
                Label(Words.shared.strings.previousFile, systemImage: "chevron.left").labelStyle(.iconOnly)
            }
            .disabled(index == 0)
            Spacer()
            Text(Place.label(index: index, count: count) ?? "").font(.footnote).monospacedDigit()
            Spacer()
            Button {
                index += 1
            } label: {
                Label(Words.shared.strings.nextFile, systemImage: "chevron.right").labelStyle(.iconOnly)
            }
            .disabled(index == count - 1)
        }
    }
}

/// Small labels over the content: where the match is, which page is showing.
private struct Badge: View {
    let lines: [String]

    var body: some View {
        if !lines.isEmpty {
            VStack(spacing: 2) { ForEach(lines, id: \.self) { Text($0) } }
                .font(.caption.weight(.semibold))
                .monospacedDigit()
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
                .background(.regularMaterial, in: Capsule())
                .padding(8)
                .accessibilityElement(children: .combine)
        }
    }
}

/// Find in a document: a field that asks as soon as it shows, and Done to put it away.
struct FindBar: View {
    let prompt: String
    @Binding var text: String
    let submit: () -> Void
    let done: () -> Void
    @FocusState private var focused: Bool

    var body: some View {
        HStack(spacing: 8) {
            TextField(prompt, text: $text)
                .textFieldStyle(.roundedBorder)
                .submitLabel(.search)
                .autocorrectionDisabled()
                .textInputAutocapitalization(.never)
                .focused($focused)
                .onSubmit(submit)
            Button(Words.shared.DONE) {
                focused = false
                done()
            }
        }
        .padding(.horizontal)
        .padding(.vertical, 8)
        .background(.bar)
        .onAppear { focused = true }
    }
}

/// Which match is showing, of how many, with Previous and Next; "No matches" when Find found none.
struct MatchBar: View {
    /// The current match, from 0.
    let match: Int
    let total: Int
    /// Called with -1 or 1.
    let step: (Int) -> Void

    var body: some View {
        HStack {
            if total == 0 {
                Text(Words.shared.strings.matchCount(n: 0)).font(.footnote.weight(.semibold)).frame(minHeight: 44)
            } else {
                Button {
                    step(-1)
                } label: {
                    Label(Words.shared.strings.previousMatch, systemImage: "chevron.up").labelStyle(.iconOnly).frame(minWidth: 44, minHeight: 44)
                }
                Text(Words.shared.strings.matchOf(at: Int32(truncatingIfNeeded: match + 1), total: Int32(truncatingIfNeeded: total)))
                    .font(.footnote.weight(.semibold)).monospacedDigit()
                Button {
                    step(1)
                } label: {
                    Label(Words.shared.strings.nextMatch, systemImage: "chevron.down").labelStyle(.iconOnly).frame(minWidth: 44, minHeight: 44)
                }
            }
        }
        .padding(.horizontal, 12)
        .background(.regularMaterial, in: Capsule())
    }
}

/// Why a file cannot be shown, each with its own way on.
enum ViewerProblem: Error, Equatable {
    case noAccess, missing, locked
    case cantOpen(title: String, message: String)
}

/// The folder behind a file, or the reason it is not there to open.
func reach(_ file: SourceFile, _ folders: FolderSource?) -> Result<URL, ViewerProblem> {
    guard let url = folders?.resolve(file.uri) else { return .failure(.noAccess) }
    return FileManager.default.fileExists(atPath: url.path) ? .success(url) : .failure(.missing)
}

private struct ProblemView: View {
    let file: SourceFile
    let problem: ViewerProblem
    @Environment(FileActions.self) private var actions: FileActions?
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        switch problem {
        case .missing:
            StateView(mood: .trouble, title: Words.shared.strings.fileNoLongerAvailable, message: Words.shared.strings.maybeMovedOrDeleted) {
                Button(Words.shared.strings.goBack) { dismiss() }
            }
        case .noAccess:
            StateView(mood: .trouble, title: Words.shared.strings.folderAccessChanged, message: Words.shared.strings.chooseFolderAgain) {
                NavigationLink(Words.shared.WHAT_IT_CAN_SEE, value: Route.folders)
            }
        case .locked:
            StateView(mood: .trouble, title: Words.shared.strings.pdfNeedsPassword, message: Words.shared.strings.anotherAppCanAsk) { openElsewhere }
        case .cantOpen(let title, let message):
            StateView(mood: .trouble, title: title, message: message) { openElsewhere }
        }
    }

    private var openElsewhere: some View {
        Button(Words.shared.strings.openInAnotherApp) { actions?.select(.open, file: file) }
    }
}

// MARK: PDF

struct PDFViewer: View {
    let place: Place
    let page: Int?
    let words: [String]
    @State private var index: Int

    init(place: Place, page: Int?, words: [String]) {
        (self.place, self.page, self.words) = (place, page, words)
        _index = State(initialValue: place.index)
    }

    var body: some View {
        let first = index == place.index
        PDFPane(file: place.files[index], page: first ? page : nil, words: first ? words : [])
            .id(place.files[index].uri)
            .toolbar { if place.files.count > 1 { StepBar(count: place.files.count, index: $index) } }
    }
}

/// A page to show now: each request is new, so asking for the same page twice still goes there.
struct PageJump: Equatable {
    let page: Int
    let id = UUID()
}

private struct PDFPane: View {
    let file: SourceFile
    /// The matched page; nil when the PDF was opened without a match.
    let page: Int?
    let words: [String]
    @State private var document: PDFDocument?
    @State private var problem: ViewerProblem?
    @State private var current: Int
    /// What the pages are matched against: the result's words, then whatever Find in PDF asked for.
    @State private var query: String
    /// The words marked on a page reached by a jump.
    @State private var marks: [String]
    /// Pages (from 1) that hold `query`, ascending, and which of them is showing.
    @State private var matched: [Int] = []
    @State private var match = 0
    /// Find in PDF asked for `query` (not the result's own words), so its pages are gone to and counted.
    @State private var asked = false
    @State private var finding = false
    @State private var typed = ""
    @State private var jump: PageJump?
    @State private var askingPage = false
    @State private var pageText = ""
    @Environment(AppModel.self) private var model: AppModel?

    init(file: SourceFile, page: Int?, words: [String]) {
        (self.file, self.page, self.words) = (file, page, words)
        _current = State(initialValue: page ?? 1)
        _query = State(initialValue: words.joined(separator: " "))
        _marks = State(initialValue: words)
    }

    var body: some View {
        Group {
            if let document {
                PDFPageView(document: document, page: page ?? 1, words: words, jump: jump, marks: marks)
                    .accessibilityIdentifier("viewer.pdf")
                    .ignoresSafeArea(edges: .bottom)
                    .accessibilityLabel(file.name)
            } else if let problem {
                ProblemView(file: file, problem: problem)
            } else {
                ProgressView()
            }
        }
        .safeAreaInset(edge: .top, spacing: 0) {
            if finding, document != nil {
                FindBar(prompt: Words.shared.strings.searchInPdf, text: $typed, submit: find) { finding = false }
            }
        }
        .overlay(alignment: .bottom) {
            if let document {
                VStack(spacing: 0) {
                    if matched.count > 1 { MatchBar(match: match, total: matched.count, step: step).padding(.top, 8) }
                    pageBadge(document)
                }
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: .PDFViewPageChanged)) { note in
            // Not before the opening jump lands: the first page shows first, and would replace the matched one.
            if let view = note.object as? JumpPDFView, view.pending == nil, let shown = view.currentPage, let document = view.document {
                current = document.index(for: shown) + 1
            }
        }
        .viewerBar(file) {
            // Find asks core for the pages it read the words on, and it has read none of an outside file's.
            if document != nil, !isOutside(file) {
                Button {
                    finding.toggle()
                } label: {
                    Label(Words.shared.strings.searchInPdf, systemImage: "magnifyingglass").labelStyle(.iconOnly)
                }
            }
        }
        .alert(Words.shared.strings.goToPage, isPresented: $askingPage) {
            let count = document?.pageCount ?? 0
            TextField(Words.shared.strings.pageRangeHint(count: Int32(truncatingIfNeeded: count)), text: $pageText).keyboardType(.numberPad)
            Button(Words.shared.strings.goAction) {
                if let n = Int(pageText.trimmingCharacters(in: .whitespaces)), (1...max(count, 1)).contains(n) { jump = PageJump(page: n) }
            }
            Button(Words.shared.CANCEL, role: .cancel) {}
        }
        .task {
            guard document == nil, problem == nil else { return }
            switch reach(file, model?.services?.folders) {
            case .failure(let reason): problem = reason
            case .success(let url):
                let doc = await Self.open(url)
                if let doc, !doc.isLocked {
                    document = doc
                } else if doc != nil {
                    problem = .locked
                } else {
                    problem = .cantOpen(title: Words.shared.strings.couldntOpenFile, message: Words.shared.strings.damagedOrUnsupported)
                }
            }
        }
        // Core knows which pages it read the words on, so Previous and Next step through those.
        .task(id: query) {
            guard !query.isEmpty, let retriever = model?.services?.retriever else {
                matched = []
                return
            }
            let pages = ((try? await retriever.pdfMatchPages(uri: file.uri, query: query)) ?? []).map(\.intValue)
            guard !Task.isCancelled else { return }
            matched = pages
            if asked {
                match = 0
                if let first = pages.first { jump = PageJump(page: first) }
            } else {
                match = pages.firstIndex(of: page ?? 1) ?? 0
            }
        }
    }

    private func find() {
        let q = typed.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return }
        asked = true
        marks = HighlightKt.highlightTerms(query: q)
        if q == query, let first = matched.first {
            match = 0
            jump = PageJump(page: first)
        }
        query = q
    }

    private func step(_ delta: Int) {
        match = ReaderMatches.step(match, by: delta, total: matched.count)
        if matched.indices.contains(match) { jump = PageJump(page: matched[match]) }
    }

    /// Where the match is and which page shows; with more than one page, a tap asks which page to go to.
    @ViewBuilder private func pageBadge(_ document: PDFDocument) -> some View {
        let nothing = asked && matched.isEmpty ? Words.shared.strings.matchCount(n: 0) : nil
        let badge = Badge(lines: [nothing ?? ViewerCopy.match(page: page), ViewerCopy.page(current, of: document.pageCount)].compactMap { $0 })
        if document.pageCount > 1 {
            Button {
                pageText = ""
                askingPage = true
            } label: {
                badge
            }
            .buttonStyle(.plain)
            .accessibilityHint(Words.shared.strings.goToPage)
        } else {
            badge
        }
    }

    /// Parses off the main actor; the new document is handed over whole.
    @concurrent private static func open(_ url: URL) async -> sending PDFDocument? {
        PDFDocument(url: url)
    }
}

/// go(to:) lands wrong until autoScales has settled the layout, so the jump waits for the first real bounds.
final class JumpPDFView: PDFView {
    var pending: PDFDestination?

    override func layoutSubviews() {
        super.layoutSubviews()
        guard let destination = pending, !bounds.isEmpty, scaleFactor > 0 else { return }
        pending = nil
        go(to: destination)
    }
}

private struct PDFPageView: UIViewRepresentable {
    let document: PDFDocument
    /// The page it opens on.
    let page: Int
    let words: [String]
    /// A page asked for since, with `marks` marked on it.
    let jump: PageJump?
    let marks: [String]

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIView(context: Context) -> JumpPDFView {
        let view = JumpPDFView()
        view.autoScales = true
        view.displayMode = .singlePageContinuous
        context.coordinator.jumped = jump?.id
        guard let target = document.page(at: page - 1) else {
            view.document = document
            return view
        }
        let found = Self.matches(on: target, words: words)
        // Pending before the document is set, so the first page it shows on the way isn't reported as the page reached.
        view.pending = Self.destination(target, found: found, box: view.displayBox)
        view.document = document
        view.highlightedSelections = found
        return view
    }

    func updateUIView(_ view: JumpPDFView, context: Context) {
        guard let jump, jump.id != context.coordinator.jumped else { return }
        context.coordinator.jumped = jump.id
        guard let target = document.page(at: jump.page - 1) else { return }
        let found = Self.matches(on: target, words: marks)
        view.highlightedSelections = found
        view.go(to: Self.destination(target, found: found, box: view.displayBox))
    }

    final class Coordinator {
        var jumped: UUID?
    }

    /// The first match a little below the top; no match means the top of the page.
    static func destination(_ target: PDFPage, found: [PDFSelection], box: PDFDisplayBox) -> PDFDestination {
        let top = target.bounds(for: box).maxY
        return PDFDestination(page: target, at: CGPoint(x: 0, y: found.first.map { min($0.bounds(for: target).maxY + 120, top) } ?? top))
    }

    /// Whole-word matches on one page only, so a long PDF never blocks the main thread.
    static func matches(on page: PDFPage, words: [String]) -> [PDFSelection] {
        guard let text = page.string else { return [] }
        return WordMatcher(words: words).ranges(in: text).compactMap { range in
            let selection = page.selection(for: range)
            selection?.color = .systemYellow
            return selection
        }
    }
}

// MARK: Media

struct MediaViewer: View {
    let place: Place
    let ms: Int64?
    let query: String
    @State private var index: Int

    init(place: Place, ms: Int64?, query: String = "") {
        (self.place, self.ms, self.query) = (place, ms, query)
        _index = State(initialValue: place.index)
    }

    var body: some View {
        let first = index == place.index
        MediaPane(file: place.files[index], ms: first ? ms : nil, query: first ? query : "")
            .id(place.files[index].uri)
            .toolbar { if place.files.count > 1 { StepBar(count: place.files.count, index: $index) } }
    }

    /// Off the main actor: Photos calls back on its own queue, and a closure formed here would trap there.
    nonisolated static func libraryItem(_ id: String) async -> sending AVPlayerItem? {
        guard let asset = PHAsset.fetchAssets(withLocalIdentifiers: [id], options: nil).firstObject else { return nil }
        let manager = PHImageManager.default()
        return await awaitPhotoRequest(
            cancel: { manager.cancelImageRequest($0) },
            start: { done in
                let options = PHVideoRequestOptions()
                options.isNetworkAccessAllowed = true
                options.deliveryMode = .automatic
                return manager.requestPlayerItem(forVideo: asset, options: options) { @Sendable item, _ in done(item) }
            })
    }
}

private struct MediaPane: View {
    let file: SourceFile
    /// The matched moment; nil when there is no real locator.
    let ms: Int64?
    /// The search that found it, for its other matching moments; "" for none.
    let query: String
    @State private var player: AVPlayer?
    @State private var problem: ViewerProblem?
    /// Every moment that matches `query`, ms from the start, ascending; the one last gone to.
    @State private var moments: [Int64] = []
    @State private var at: Int64?
    @Environment(AppModel.self) private var model: AppModel?

    var body: some View {
        Group {
            if let player {
                PlayerController(player: player).ignoresSafeArea(edges: .horizontal).accessibilityIdentifier("viewer.video")
            } else if let problem {
                ProblemView(file: file, problem: problem)
            } else {
                ProgressView()
            }
        }
        .overlay(alignment: .top) {
            if player != nil, let label = ViewerCopy.match(ms: at ?? ms) { Badge(lines: [label]) }
        }
        .safeAreaInset(edge: .bottom, spacing: 0) {
            if let player, moments.count > 1 { momentChips(player) }
        }
        .viewerBar(file)
        .toolbarBackground(.visible, for: .navigationBar)
        .toolbarColorScheme(.dark, for: .navigationBar)
        .task(id: query) {
            guard !query.isEmpty, let retriever = model?.services?.retriever else { return }
            let found = ((try? await retriever.videoMatchMoments(uri: file.uri, query: query)) ?? []).map(\.int64Value)
            if !Task.isCancelled { moments = found }
        }
        .task {
            guard player == nil, problem == nil else { return }
            let item: AVPlayerItem?
            if file.uri.hasPrefix("ph://") {
                item = await MediaViewer.libraryItem(String(file.uri.dropFirst(5)))
            } else {
                switch reach(file, model?.services?.folders) {
                case .failure(let reason):
                    problem = reason
                    return
                case .success(let url): item = AVPlayerItem(url: url)
                }
            }
            guard !Task.isCancelled else { return }
            guard let item else {
                problem = .cantOpen(
                    title: Words.shared.strings.couldntPlayIos(audio: file.kind == .audio),
                    message: Words.shared.strings.iCloudOrCantPlay)
                return
            }
            // The lock screen and Picture in Picture name what plays; a file without a title tag would show none.
            let title = AVMutableMetadataItem()
            title.identifier = .commonIdentifierTitle
            title.value = file.name as NSString
            item.externalMetadata = [title]
            let player = AVPlayer(playerItem: item)
            #if DEBUG
                player.isMuted = CommandLine.arguments.contains("-mutedMedia")
            #endif
            // Opens at the moment, paused: nothing plays until the person presses play.
            await player.seek(to: CMTime(value: ms ?? 0, timescale: 1000), toleranceBefore: .zero, toleranceAfter: .zero)
            guard !Task.isCancelled else { return }
            self.player = player
            try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback)
        }
        .onDisappear {
            guard let player else { return }
            player.pause()
        }
    }
}

extension MediaPane {
    /// The other places the search matched, each a tap away; the player stays paused or playing as it was.
    fileprivate func momentChips(_ player: AVPlayer) -> some View {
        ScrollView(.horizontal) {
            HStack(spacing: 8) {
                ForEach(moments, id: \.self) { moment in
                    let on = moment == (at ?? ms)
                    Button {
                        at = moment
                        player.seek(to: CMTime(value: moment, timescale: 1000), toleranceBefore: .zero, toleranceAfter: .zero)
                    } label: {
                        Text(ViewerCopy.clock(seconds: Int(moment / 1000)))
                            .font(.subheadline.weight(.semibold)).monospacedDigit()
                            .padding(.horizontal, 14)
                            .frame(minHeight: 36)
                            .background(on ? AnyShapeStyle(.tint) : AnyShapeStyle(.fill.secondary), in: Capsule())
                            .foregroundStyle(on ? AnyShapeStyle(.white) : AnyShapeStyle(.primary))
                    }
                    .buttonStyle(.plain)
                    .accessibilityAddTraits(on ? .isSelected : [])
                }
            }
            .padding(.horizontal)
            .padding(.vertical, 8)
        }
        .scrollIndicators(.hidden)
        .background(.bar)
        .environment(\.colorScheme, .dark)
        .accessibilityElement(children: .contain)
        .accessibilityLabel(Words.shared.strings.momentsInVideo)
    }
}

private struct PlayerController: UIViewControllerRepresentable {
    let player: AVPlayer

    func makeUIViewController(context: Context) -> AVPlayerViewController {
        let controller = AVPlayerViewController()
        controller.player = player
        // With the audio background mode, sound plays on after the person leaves; a video goes on only in Picture in
        // Picture, which this starts from the inline player (the system pauses video otherwise).
        controller.canStartPictureInPictureAutomaticallyFromInline = true
        return controller
    }

    func updateUIViewController(_ controller: AVPlayerViewController, context: Context) {}
}

// MARK: Photo

struct PhotoViewer: View {
    let files: [SourceFile]
    @State private var selection: Int
    /// The words read in the photo showing, nil while loading or when none were read.
    @State private var text: String?
    /// The known people in it, most photos first.
    @State private var people: [Person] = []
    @State private var reading = false
    @Environment(AppModel.self) private var model: AppModel?

    init(files: [SourceFile], index: Int) {
        self.files = files
        _selection = State(initialValue: index)
    }

    var body: some View {
        let file = files[selection]
        TabView(selection: $selection) {
            ForEach(files.indices, id: \.self) { PhotoPage(file: files[$0], highlighted: reading && $0 == selection).tag($0) }
        }
        .tabViewStyle(.page(indexDisplayMode: .never))
        .background(Color.black.ignoresSafeArea())
        .safeAreaInset(edge: .bottom, spacing: 0) {
            if !people.isEmpty { PeopleInPhoto(people: people) }
        }
        .viewerBar(file, detail: Place.label(index: selection, count: files.count)) {
            // Live Text finds the words on the photo itself; this lights them up, as its own corner button would.
            if let text, !text.isEmpty, ImageAnalyzer.isSupported {
                Toggle(isOn: $reading) {
                    Label(Words.shared.strings.textInPhoto, systemImage: "text.viewfinder").labelStyle(.iconOnly)
                }
                .toggleStyle(.button)
            }
            // Matching a photo needs search by meaning, as Search's own photo button.
            if let model, model.meaningSearch {
                Button {
                    if !isOutside(file) {
                        model.searchHandoff = .similar(file)
                    } else if let url = URL(string: file.uri) {
                        Task { if let data = await Task.detached(operation: { try? Data(contentsOf: url) }).value { model.searchHandoff = .photo(data) } }
                    }
                } label: {
                    Label(Words.shared.strings.findSimilar, systemImage: "photo.badge.magnifyingglass").labelStyle(.iconOnly)
                }
            }
        }
        .toolbarBackground(.visible, for: .navigationBar)
        .toolbarColorScheme(.dark, for: .navigationBar)
        .task(id: file.uri) {
            reading = false
            text = nil
            people = []
            guard let retriever = model?.services?.retriever else { return }
            let found = try? await retriever.fileTextByUri(uri: file.uri)
            let inIt = (try? await retriever.filePeople(uri: file.uri)) ?? []
            guard !Task.isCancelled else { return }
            (text, people) = (found, inIt)
        }
    }
}

/// The known people in the photo showing; a tap opens their photos.
private struct PeopleInPhoto: View {
    let people: [Person]
    @ScaledMetric(relativeTo: .caption) private var side = 36.0

    var body: some View {
        ScrollView(.horizontal) {
            HStack(spacing: 12) {
                ForEach(people, id: \.id) { p in
                    let title = Words.shared.personTitle(name: p.name)
                    NavigationLink(value: Route.files(FileQuery(title: title, person: p.id))) {
                        HStack(spacing: 6) {
                            FaceAvatar(cover: p.cover, name: p.name, side: side)
                            if let name = p.name, !name.isEmpty { Text(name).font(.caption).lineLimit(1) }
                        }
                    }
                    .buttonStyle(.plain)
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel(title)
                    .accessibilityAddTraits(.isLink)
                }
            }
            .padding(.horizontal)
            .padding(.vertical, 8)
        }
        .scrollIndicators(.hidden)
        .background(.bar)
        .environment(\.colorScheme, .dark)
        .accessibilityElement(children: .contain)
        .accessibilityLabel(Words.shared.strings.peopleInPhoto)
    }
}

private struct PhotoPage: View {
    let file: SourceFile
    var highlighted = false
    @State private var image: UIImage?
    @State private var progress: Double?
    @State private var failed = false
    @State private var attempt = 0
    @Environment(\.openURL) private var openURL

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            if let image {
                ZoomableImage(image: image, highlighted: highlighted)
                    .accessibilityIdentifier("viewer.photo")
                    .ignoresSafeArea()
                    .accessibilityLabel(Words.shared.strings.photoSpoken(kind: Words.shared.kindLabel(kind: file.kind), name: file.name))
                    .accessibilityAddTraits(.isImage)
            } else if failed, !isOutside(file), [.denied, .restricted].contains(PHPhotoLibrary.authorizationStatus(for: .readWrite)) {
                StateView(art: "IllusWelcome", title: Words.shared.strings.photosAccessOff, message: Words.shared.strings.turnOnToSeePhotos) {
                    Button(Words.shared.strings.openSettings) { if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) } }
                }
            } else if failed {
                StateView(
                    mood: .trouble, title: Words.shared.strings.couldntShowPhoto,
                    message: isOutside(file) ? Words.shared.strings.damagedOrUnsupported : Words.shared.strings.onlyInICloudNow
                ) {
                    Button(Words.shared.TRY_AGAIN) { attempt += 1 }
                }
            } else if let progress {
                ProgressView(Words.shared.strings.downloadingFromICloud, value: progress).tint(.white).foregroundStyle(.white).padding(40)
            } else {
                ProgressView().tint(.white)
            }
        }
        .environment(\.colorScheme, .dark)
        .task(id: attempt) {
            guard image == nil else { return }
            failed = false
            if isOutside(file) {
                image = await Self.read(file.uri)
            } else {
                image = await Self.load(String(file.uri.dropFirst(5))) { p in Task { @MainActor in progress = p } }
            }
            failed = image == nil && !Task.isCancelled
        }
    }

    /// A photo opened from another app, decoded off the main actor at the size library photos load at.
    @concurrent private static func read(_ uri: String) async -> sending UIImage? {
        guard let url = URL(string: uri), let source = CGImageSourceCreateWithURL(url as CFURL, nil) else { return nil }
        return downsampled(source, maxSide: 3000)
    }

    /// Network is allowed only here: the person asked to see this one photo. Off the main actor, because Photos
    /// calls both handlers on its own queue. Swiping away cancels the request.
    nonisolated private static func load(_ id: String, onProgress: @escaping @Sendable (Double) -> Void) async -> UIImage? {
        guard let asset = PHAsset.fetchAssets(withLocalIdentifiers: [id], options: nil).firstObject else { return nil }
        let manager = PHImageManager.default()
        return await awaitPhotoRequest(
            cancel: { manager.cancelImageRequest($0) },
            start: { done in
                let options = PHImageRequestOptions()
                options.isNetworkAccessAllowed = true
                options.deliveryMode = .highQualityFormat
                options.progressHandler = { @Sendable p, _, _, _ in onProgress(p) }
                return manager.requestImage(for: asset, targetSize: CGSize(width: 3000, height: 3000), contentMode: .aspectFit, options: options) {
                    @Sendable image, info in
                    guard info?[PHImageResultIsDegradedKey] as? Bool != true else { return }
                    done(image)
                }
            })
    }
}

/// Pinch or double-tap to zoom. Its words are Live Text: a long-press selects them, and `highlighted` lights them up.
private struct ZoomableImage: UIViewRepresentable {
    let image: UIImage
    var highlighted = false

    func makeUIView(context: Context) -> UIScrollView {
        let scroll = UIScrollView()
        scroll.delegate = context.coordinator
        scroll.maximumZoomScale = 5
        scroll.showsHorizontalScrollIndicator = false
        scroll.showsVerticalScrollIndicator = false
        let view = UIImageView(image: image)
        view.contentMode = .scaleAspectFit
        view.frame = scroll.bounds
        view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        scroll.addSubview(view)
        context.coordinator.imageView = view
        if ImageAnalyzer.isSupported {
            // Live Text needs the image view's touches; the scroll view's gestures still get them.
            view.isUserInteractionEnabled = true
            let interaction = ImageAnalysisInteraction()
            // The viewer's Text button stands in for the corner one, which would sit under the bars and zoom with the photo.
            interaction.isSupplementaryInterfaceHidden = true
            view.addInteraction(interaction)
            context.coordinator.interaction = interaction
        }
        let tap = UITapGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.doubleTap(_:)))
        tap.numberOfTapsRequired = 2
        scroll.addGestureRecognizer(tap)
        return scroll
    }

    func updateUIView(_ scroll: UIScrollView, context: Context) {
        context.coordinator.show(image, highlighted: highlighted)
    }

    func makeCoordinator() -> Coordinator { Coordinator() }

    @MainActor final class Coordinator: NSObject, UIScrollViewDelegate {
        weak var imageView: UIImageView?
        var interaction: ImageAnalysisInteraction?
        private static let analyzer = ImageAnalyzer()
        private var analyzed: UIImage?
        private var analysis: Task<Void, Never>?
        private var highlighted = false

        /// Shows `image`, read for Live Text once per image, with its words lit while `highlighted`.
        func show(_ image: UIImage, highlighted: Bool) {
            imageView?.image = image
            self.highlighted = highlighted
            guard let interaction else { return }
            interaction.selectableItemsHighlighted = highlighted
            guard image !== analyzed else { return }
            analyzed = image
            analysis?.cancel()
            interaction.analysis = nil
            analysis = Task { [weak self] in
                let found = try? await Self.analyzer.analyze(image, configuration: ImageAnalyzer.Configuration([.text]))
                guard !Task.isCancelled, let found, let self else { return }
                interaction.analysis = found
                interaction.preferredInteractionTypes = .automatic
                interaction.selectableItemsHighlighted = self.highlighted
            }
        }

        func viewForZooming(in scrollView: UIScrollView) -> UIView? { imageView }

        @objc func doubleTap(_ tap: UITapGestureRecognizer) {
            guard let scroll = tap.view as? UIScrollView else { return }
            scroll.setZoomScale(scroll.zoomScale > 1 ? 1 : 2.5, animated: true)
        }
    }
}

// MARK: Documents

/// A text document (Markdown, HTML, CSV, JSON, code, plain) the app reads and formats itself; office files and
/// anything that is not a document stay in Quick Look.
func readsDirectly(_ file: SourceFile) -> Bool {
    file.kind == .doc && DocRenderKt.docKind(name: file.name, mime: file.mime).canReadDirectly
}

/// Text documents open formatted with their raw source a tap away; Quick Look keeps its native rendering and paging for
/// the rest. The app bar supplies the same file actions as other viewers.
private struct DocumentViewer: View {
    let place: Place
    let locator: String
    let words: [String]
    @Environment(\.services) private var services

    var body: some View {
        let items = place.files.compactMap { f in services?.folders.resolve(f.uri).map { (f, $0) } }
        if !items.contains(where: { $0.0.uri == place.file.uri }) {
            ProblemView(file: place.file, problem: .noAccess).viewerBar(place.file)
        } else {
            DocumentPane(items: items, initial: place.file.uri, locator: locator, words: words)
        }
    }
}

private struct DocumentPane: View {
    let items: [(SourceFile, URL)]
    let locator: String
    let words: [String]
    /// The file it opened on, the one whose search words are marked.
    let initial: String
    @State private var index: Int
    @State private var reading = false

    init(items: [(SourceFile, URL)], initial: String, locator: String, words: [String]) {
        (self.items, self.initial, self.locator, self.words) = (items, initial, locator, words)
        _index = State(initialValue: items.firstIndex { $0.0.uri == initial } ?? 0)
    }

    var body: some View {
        let (file, url) = items[index]
        Group {
            if readsDirectly(file) {
                RichDocView(file: file, url: url, words: file.uri == initial ? words : []).id(file.uri)
            } else {
                DocumentPreview(items: items, index: $index).ignoresSafeArea(edges: .bottom)
            }
        }
        .viewerBar(file) {
            // A file read directly already shows its text.
            if file.kind == .doc && !readsDirectly(file) && !isOutside(file) {
                Button {
                    reading = true
                } label: {
                    Label(Words.shared.strings.textFromThisFile, systemImage: "text.alignleft").labelStyle(.iconOnly)
                }
            }
        }
        .toolbar { if items.count > 1 { StepBar(count: items.count, index: $index) } }
        .sheet(isPresented: $reading) { TextReader(file: file, locator: locator, words: words) }
    }
}

private struct DocumentPreview: UIViewControllerRepresentable {
    let items: [(SourceFile, URL)]
    @Binding var index: Int

    func makeCoordinator() -> Coordinator { Coordinator(self) }
    func makeUIViewController(context: Context) -> QLPreviewController {
        let controller = QLPreviewController()
        controller.dataSource = context.coordinator
        controller.currentPreviewItemIndex = index
        context.coordinator.observation = controller.observe(\.currentPreviewItemIndex, options: [.new]) { _, change in
            let shown = change.newValue ?? 0
            Task { @MainActor in
                if items.indices.contains(shown), shown != index { index = shown }
            }
        }
        return controller
    }
    func updateUIViewController(_ controller: QLPreviewController, context: Context) {
        if controller.currentPreviewItemIndex != index { controller.currentPreviewItemIndex = index }
    }
    final class Coordinator: NSObject, QLPreviewControllerDataSource {
        let parent: DocumentPreview
        var observation: NSKeyValueObservation?
        init(_ parent: DocumentPreview) { self.parent = parent }
        func numberOfPreviewItems(in controller: QLPreviewController) -> Int { parent.items.count }
        func previewController(_ controller: QLPreviewController, previewItemAt index: Int) -> QLPreviewItem { parent.items[index].1 as NSURL }
    }
}
