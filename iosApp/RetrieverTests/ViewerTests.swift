import AVFoundation
import AVKit
import PDFKit
import Photos
import RetrieverCore
import SwiftUI
import WebKit
import XCTest
import os

@testable import Retriever

@MainActor
final class ViewerTests: XCTestCase {
    func testViewerHighlightTermsShareTheCoreStopwordRule() {
        XCTAssertEqual(highlightWords(snippet: nil, query: "a deposit at the bank"), ["deposit", "bank"])
        XCTAssertEqual(highlightWords(snippet: nil, query: "at"), ["at"])
        let words = highlightWords(snippet: nil, query: "Café")
        XCTAssertEqual(ReaderMatches(paragraphs: ["Le Café du coin"], words: words).total, 1, "the typed accent is kept: the match is literal")
    }

    func testPhotosCancellationCompletesWithoutACallbackAndIgnoresLateResults() async throws {
        let callbacks = OSAllocatedUnfairLock<(@Sendable (sending Int?) -> Void)?>(initialState: nil)
        let cancelled = OSAllocatedUnfairLock<[PHImageRequestID]>(initialState: [])
        let task = Task {
            await awaitPhotoRequest(cancel: { id in cancelled.withLock { $0.append(id) } }) { done in
                callbacks.withLock { $0 = done }
                return 42
            }
        }
        let started = await eventually { callbacks.withLock { $0 != nil } }
        XCTAssertTrue(started)
        task.cancel()
        let value = await task.value
        XCTAssertNil(value)
        XCTAssertEqual(cancelled.withLock { $0 }, [42])
        callbacks.withLock { $0 }?(1)
        callbacks.withLock { $0 }?(2)
    }

    func testPhotosCallbackCanArriveSynchronouslyOrOnABackgroundQueue() async {
        let synchronous: Int? = await awaitPhotoRequest(
            cancel: { _ in },
            start: { done in
                done(1)
                done(2)
                return 1
            })
        XCTAssertEqual(synchronous, 1)
        let background: Int? = await awaitPhotoRequest(
            cancel: { _ in },
            start: { done in
                DispatchQueue.global().async { done(3) }
                return 2
            })
        XCTAssertEqual(background, 3)
    }

    func testCancellationBeforeRegistrationNeverStartsPhotos() async {
        let starts = OSAllocatedUnfairLock(initialState: 0)
        let task = Task {
            withUnsafeCurrentTask { $0?.cancel() }
            return await awaitPhotoRequest(cancel: { _ in }) { (done: @escaping @Sendable (sending Int?) -> Void) in
                starts.withLock { $0 += 1 }
                done(1)
                return 1
            }
        }
        let value = await task.value
        XCTAssertNil(value)
        XCTAssertEqual(starts.withLock { $0 }, 0)
    }

    func testCancellationWhilePhotosIsReturningItsRequestID() async {
        let started = OSAllocatedUnfairLock(initialState: false)
        let cancelled = OSAllocatedUnfairLock<[PHImageRequestID]>(initialState: [])
        let release = DispatchSemaphore(value: 0)
        let task = Task {
            await awaitPhotoRequest(cancel: { id in cancelled.withLock { $0.append(id) } }) { (_: @escaping @Sendable (sending Int?) -> Void) in
                started.withLock { $0 = true }
                release.wait()
                return 7
            }
        }
        let began = await eventually { started.withLock { $0 } }
        XCTAssertTrue(began)
        task.cancel()
        release.signal()
        let value = await task.value
        XCTAssertNil(value)
        XCTAssertEqual(cancelled.withLock { $0 }, [7])
    }

    func testPhotoNeighborsAndQuickLookSelection() throws {
        let first = file("first", .photo, library: true)
        let second = file("second", .photo, library: true)
        let video = file("movie", .video, library: true)
        let doc = file("notes", .doc)
        let other = file("other", .doc)
        XCTAssertEqual(viewing(second, locator: "", words: [], among: [first, video, second]), .photos([first, second], index: 1))
        XCTAssertEqual(viewing(second, locator: "", words: [], among: [first]), .photos([second], index: 0))
        XCTAssertEqual(
            viewing(doc, locator: "", words: ["a"], among: [first, doc, video, other]),
            .document(Place(files: [doc, other], index: 0), locator: "", words: ["a"]))
        var opened: [SourceFile] = []
        let open = OpenFile { _, _, _, neighbors in opened = neighbors }
        open(second, among: [first, second])
        XCTAssertEqual(opened.map(\.uri), [first.uri, second.uri])
    }

    func testPDFsAndMediaStepThroughTheirOwnKindAndMatchOnlyWhenTheLocatorSaysSo() {
        let a = file("a", .pdf)
        let b = file("b", .pdf)
        let movie = file("movie", .video)
        let song = file("song", .audio)
        let doc = file("notes", .doc)
        XCTAssertEqual(viewing(b, locator: "", words: [], among: [a, doc, b]), .pdf(Place(files: [a, b], index: 1), page: nil, words: []))
        XCTAssertEqual(viewing(a, locator: "p. 3", words: ["x"], among: [a, b]), .pdf(Place(files: [a, b], index: 0), page: 3, words: ["x"]))
        XCTAssertEqual(viewing(song, locator: "1:05", words: [], among: [movie, doc, song]), .media(Place(files: [movie, song], index: 1), ms: 65000))
        XCTAssertEqual(viewing(movie, locator: "", words: [], among: []), .media(Place(files: [movie], index: 0), ms: nil))
        XCTAssertEqual(
            viewing(movie, locator: "0:10", words: ["dog", "beach"], among: []), .media(Place(files: [movie], index: 0), ms: 10000, query: "dog beach"),
            "the search's words find the video's other matching moments")
    }

    func testSpotlightItemsOpenWhatTheyNamed() {
        let photo = file("IMG_1.jpg", .photo, library: true)
        let entry = SpotlightIndex.entry(photo)
        XCTAssertEqual(SpotlightIndex.target(entry.id), .file(uri: photo.uri))
        XCTAssertEqual([entry.title, entry.detail], [photo.name, photo.folder], "only the name and folder go to Spotlight")
        XCTAssertEqual(SpotlightIndex.target(SpotlightIndex.entry(saved: "tax 2025").id), .search("tax 2025"))
        XCTAssertNil(SpotlightIndex.target("file:"))
        XCTAssertNil(SpotlightIndex.target("someone-else"))
    }

    func testPositionAndMatchLabels() {
        XCTAssertEqual(Place.label(index: 1, count: 5), "2 of 5")
        XCTAssertNil(Place.label(index: 0, count: 1), "a lone file has no position to show")
        XCTAssertEqual(ViewerCopy.match(page: 3), "Match on page 3")
        XCTAssertNil(ViewerCopy.match(page: nil))
        XCTAssertEqual(ViewerCopy.page(2, of: 12), "Page 2 of 12")
        XCTAssertNil(ViewerCopy.page(1, of: 1))
        XCTAssertEqual(ViewerCopy.match(ms: 65000), "Match at 1:05")
        XCTAssertEqual(ViewerCopy.match(ms: 3_725_000), "Match at 1:02:05")
        XCTAssertNil(ViewerCopy.match(ms: nil))
        XCTAssertEqual(ViewerCopy.clock(seconds: 5), "0:05")
    }

    func testReaderMatchesAreTheParagraphsWithTheWordsAndStepWrapRound() {
        let matches = ReaderMatches(paragraphs: ["The bank, then the Bank.", "Nothing here", "banking and BANK"], words: ["bank", "at"])
        XCTAssertEqual(matches.total, 2, "a paragraph counts once; whole words only, any case; two-letter words are not marked")
        XCTAssertEqual(matches.paragraph(0), 0)
        XCTAssertEqual(matches.paragraph(1), 2)
        XCTAssertNil(matches.paragraph(2))
        let locators = ["p. 1", "p. 2", "p. 3"]
        XCTAssertTrue(matches.opening(locators: locators, hit: "") == (0, 0), "no hit: the first matching paragraph")
        XCTAssertTrue(matches.opening(locators: locators, hit: "p. 3") == (2, 1), "the hit's own paragraph, second among the matches")
        XCTAssertTrue(matches.opening(locators: locators, hit: "p. 2") == (1, 0), "a hit page without the words opens there")
        XCTAssertEqual(ReaderMatches.step(1, by: 1, total: 2), 0)
        XCTAssertEqual(ReaderMatches.step(0, by: -1, total: 2), 1)
        XCTAssertEqual(ReaderMatches.step(0, by: 1, total: 0), 0)
    }

    func testPDFJumpWaitsForLayoutAndRunsOnlyOnce() throws {
        let image = UIGraphicsImageRenderer(size: CGSize(width: 600, height: 800)).image { $0.fill(CGRect(x: 0, y: 0, width: 600, height: 800)) }
        let document = PDFDocument()
        document.insert(try XCTUnwrap(PDFPage(image: image)), at: 0)
        document.insert(try XCTUnwrap(PDFPage(image: image)), at: 1)
        let view = JumpPDFView()
        view.autoScales = true
        view.document = document
        view.pending = PDFDestination(page: try XCTUnwrap(document.page(at: 1)), at: CGPoint(x: 0, y: 800))
        view.layoutSubviews()
        XCTAssertNotNil(view.pending, "zero bounds cannot consume the jump")
        view.frame = CGRect(x: 0, y: 0, width: 390, height: 800)
        view.layoutIfNeeded()
        XCTAssertNil(view.pending)
        XCTAssertEqual(view.currentPage, document.page(at: 1))
        view.go(to: try XCTUnwrap(document.page(at: 0)))
        view.setNeedsLayout()
        view.layoutIfNeeded()
        XCTAssertEqual(view.currentPage, document.page(at: 0), "later layout must not repeat the initial jump")
    }

    /// The script seeds this disposable library before testing; sync its names for the subsequent live UI routes.
    func testSeededLibraryVideoOpensOffTheMainActor() async throws {
        let videos = PHAsset.fetchAssets(with: .video, options: nil)
        let video = try XCTUnwrap(videos.firstObject, "scripts/ios-unit-tests.sh must seed a library video")
        let item = await MediaViewer.libraryItem(video.localIdentifier)
        XCTAssertNotNil(item, "the real arbitrary-queue Photos callback must return without trapping")
        let retriever = AppServices.shared.retriever
        try await retriever.pause()
        _ = try await retriever.indexBatchSeconds(seconds: 30)
        let files = try await retriever.files(kind: nil, folder: nil, sort: .name, limit: 100, offset: 0)
        XCTAssertTrue(files.contains { $0.file.kind == .video && $0.file.uri.hasPrefix("ph://") })
        XCTAssertTrue(files.contains { $0.file.kind == .pdf })
    }

    func testFolderViewerUsesItsEnvironmentAndVideoUsesPlaybackAudio() async throws {
        let services = temporaryServices()
        let uri = "folder://documents/environment.pdf"
        let url = try XCTUnwrap(services.folders.resolve(uri))
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        let pdf = UIGraphicsPDFRenderer(bounds: CGRect(x: 0, y: 0, width: 400, height: 600)).pdfData { $0.beginPage() }
        try pdf.write(to: url)
        let file = SourceFile(
            uri: uri, name: "environment.pdf", folder: "test", mime: "application/pdf", kind: .pdf, size: Int64(pdf.count), modifiedAt: 0, takenAt: nil)
        let model = AppModel(services: services)
        let host = UIHostingController(
            rootView: AppStack(model: model, path: .constant([])) { PDFViewer(place: Place(files: [file], index: 0), page: 1, words: []) })
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = host
        window.makeKeyAndVisible()
        defer { window.isHidden = true }
        let opened = await eventually { self.pdfView(in: host.view)?.document != nil }
        XCTAssertTrue(opened, "the PDF lives only under the injected services")

        let video = try XCTUnwrap(PHAsset.fetchAssets(with: .video, options: nil).firstObject)
        let movie = SourceFile(
            uri: "ph://\(video.localIdentifier)", name: "video", folder: "Photos", mime: "video/mp4", kind: .video, size: 1, modifiedAt: 0, takenAt: nil)
        try AVAudioSession.sharedInstance().setCategory(.soloAmbient)
        let player = UIHostingController(rootView: AppStack(model: model, path: .constant([])) { MediaViewer(place: Place(files: [movie], index: 0), ms: 0) })
        window.rootViewController = player
        let playing = await eventually {
            AVAudioSession.sharedInstance().category == .playback && self.playerController(in: player)?.player != nil
        }
        XCTAssertTrue(playing)
        XCTAssertEqual(AVAudioSession.sharedInstance().mode, .moviePlayback)
        let controller = try XCTUnwrap(playerController(in: player))
        let media = try XCTUnwrap(controller.player)
        XCTAssertTrue(CommandLine.arguments.contains("-mutedMedia"), "the test host must launch with muted media")
        XCTAssertTrue(media.isMuted, "the viewer must be muted before playback starts")
        media.pause()
    }

    func testTextDocumentsOpenInTheRichViewerAndOfficeFilesStayInQuickLook() {
        XCTAssertEqual(DocRenderKt.docKind(name: "README.md", mime: ""), .markdown)
        XCTAssertEqual(DocRenderKt.docKind(name: "page.htm", mime: ""), .html)
        XCTAssertEqual(DocRenderKt.docKind(name: "data", mime: "text/csv"), .csv)
        XCTAssertEqual(DocRenderKt.docKind(name: "Dockerfile", mime: ""), .code)
        XCTAssertEqual(DocRenderKt.docKind(name: "Letter.docx", mime: ""), .office)
        func doc(_ name: String, _ kind: Kind = .doc) -> SourceFile {
            SourceFile(uri: "folder://\(name)", name: name, folder: "test", mime: "", kind: kind, size: 1, modifiedAt: 0, takenAt: nil)
        }
        for name in ["notes.md", "page.html", "sheet.csv", "data.json", "main.swift", "todo.txt"] {
            XCTAssertTrue(readsDirectly(doc(name)), name)
        }
        XCTAssertFalse(readsDirectly(doc("Letter.docx")), "office files keep Quick Look")
        XCTAssertFalse(readsDirectly(doc("IMG_1.jpg", .photo)), "a folder photo is not text")
        XCTAssertFalse(readsDirectly(doc("archive.bin", .other)))
    }

    func testPanesFollowTheFormatAndTheRawToggle() {
        XCTAssertEqual(RichDoc.pane(.markdown, raw: false), .markdown)
        XCTAssertEqual(RichDoc.pane(.markdown, raw: true), .source(pretty: false, json: false, tint: false))
        XCTAssertEqual(RichDoc.pane(.html, raw: false), .html)
        XCTAssertEqual(RichDoc.pane(.html, raw: true), .source(pretty: false, json: false, tint: true))
        XCTAssertEqual(RichDoc.pane(.json, raw: false), .source(pretty: true, json: true, tint: true))
        XCTAssertEqual(RichDoc.pane(.json, raw: true), .source(pretty: false, json: true, tint: true), "raw JSON is the file as written")
        XCTAssertEqual(RichDoc.pane(.csv, raw: false), .csv)
        XCTAssertEqual(RichDoc.pane(.plain, raw: true), .plain, "plain text has no raw toggle")
    }

    func testTextDecodesLikeCoreAndSplitsIntoNumberedRows() async {
        XCTAssertEqual(RichDoc.decode(Data("Café".utf8)), "Café")
        XCTAssertEqual(RichDoc.decode(Data([0xEF, 0xBB, 0xBF] + Array("hi".utf8))), "hi", "the UTF-8 mark is dropped")
        XCTAssertEqual(RichDoc.decode(Data([0xFF, 0xFE, 0x68, 0x00, 0x69, 0x00])), "hi", "UTF-16 goes to core")
        XCTAssertEqual(RichDoc.decode(Data([0x93, 0x68, 0x69, 0x94])), "\u{201C}hi\u{201D}", "Windows-1252 quotes")
        XCTAssertEqual(RichDoc.decode(Data([0x61, 0xC3])), "a", "a sequence cut by the cap is dropped")

        let long = String(repeating: "x", count: Int(RichDoc.rowChars) + 5)
        let lines = await RichDoc.lines("one\r\ntwo\n\n\(long)\n")
        XCTAssertEqual(lines.map(\.number?.intValue), [1, 2, 3, 4, nil], "a long line goes on in an unnumbered row; a last newline adds none")
        XCTAssertEqual(DocRenderKt.maxLineNumber(lines: lines), 4, "the gutter fits the highest number, not the last row's")
    }

    func testFindMarksEveryMatchIgnoringCaseAndAccents() async {
        XCTAssertEqual(
            RichDoc.ranges(of: ["cafe", "the"], in: "The Café, the CAFE"),
            [
                NSRange(location: 0, length: 3), NSRange(location: 4, length: 4), NSRange(location: 10, length: 3), NSRange(location: 14, length: 4),
            ])
        XCTAssertEqual(RichDoc.ranges(of: [""], in: "anything"), [])
        let hits = await RichDoc.hits(["alpha", "Beta", "nothing", "alphabet"], terms: ["ALPHA", "bet"])
        XCTAssertEqual(hits, [0, 1, 3])
        let empty = await RichDoc.hits(["alpha"], terms: [])
        XCTAssertEqual(empty, [])
        let marked = RichDoc.mark(AttributedString("a Bank"), terms: ["bank"], active: true)
        XCTAssertEqual(marked.runs.count, 2)
        XCTAssertEqual(ReaderMatches.step(2, by: 1, total: 3), 0, "stepping past the last match wraps to the first")
    }

    func testMarkdownCsvAndJsonArePreparedForTheirPanes() async {
        var md = RichDoc.prepare("# Title\n\nSome **bold** [site](https://example.com)\n\n- [x] done\n\n---", truncated: false, kind: .markdown)
        XCTAssertEqual(md.blockTexts, ["Title", "Some bold site", "done", ""])
        XCTAssertTrue(md.blocks[3] is MdBlockRule)
        XCTAssertEqual(md.segments(.markdown), md.blockTexts)
        XCTAssertNil(md.lines, "rendered Markdown builds no source lines")
        md.lines = await RichDoc.lines(md.text)
        XCTAssertEqual(md.segments(.source(pretty: false, json: false, tint: false)).count, 7, "raw mode walks the source lines")

        let csv = RichDoc.prepare("name,city\nAda,London\nGrace,New York", truncated: false, kind: .csv)
        XCTAssertEqual(csv.table?.headers, ["name", "city"])
        XCTAssertEqual(csv.rowTexts, ["name city", "Ada London", "Grace New York"])
        XCTAssertEqual(csv.columnChars, [5, 8])
        XCTAssertNil(csv.lines)

        let json = RichDoc.prepare("{\"a\":[1,2]}", truncated: true, kind: .json)
        XCTAssertTrue(json.truncated)
        XCTAssertEqual(json.lines?.count, 1, "JSON keeps its source lines for the raw toggle")
        XCTAssertGreaterThan(json.pretty.count, 1, "rendered JSON is pretty-printed")
        XCTAssertEqual(json.segments(.source(pretty: true, json: true, tint: true)), json.pretty.map(\.text))
    }

    func testLoadReadsOnlyTheStartOfAHugeFile() async throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("rich-\(UUID().uuidString).txt")
        defer { try? FileManager.default.removeItem(at: url) }
        try Data(repeating: 0x61, count: RichDoc.cap + 10).write(to: url)
        let loaded = await RichDoc.load(url, name: "big.txt", mime: "text/plain")
        let big = try XCTUnwrap(loaded)
        XCTAssertTrue(big.truncated)
        XCTAssertEqual(big.text.utf8.count, RichDoc.cap)
        try Data("# Hi".utf8).write(to: url)
        let reloaded = await RichDoc.load(url, name: "notes.md", mime: "")
        let small = try XCTUnwrap(reloaded)
        XCTAssertFalse(small.truncated)
        XCTAssertEqual(small.blockTexts, ["Hi"])
        let missing = await RichDoc.load(url.appendingPathExtension("gone"), name: "x.md", mime: "")
        XCTAssertNil(missing)
    }

    func testOfflineHTMLRunsNoScriptAndLoadsNothingElse() async {
        XCTAssertTrue(RichDoc.allows(URL(string: "about:blank"), type: .other))
        XCTAssertTrue(RichDoc.allows(nil, type: .other))
        XCTAssertFalse(RichDoc.allows(URL(string: "https://example.com"), type: .other), "a frame or redirect never loads")
        XCTAssertFalse(RichDoc.allows(URL(string: "about:blank#top"), type: .linkActivated))
        XCTAssertFalse(RichDoc.allows(URL(string: "https://example.com"), type: .linkActivated))
        let page = await RichDoc.offlineHTML(
            "<p>Hi</p><script>alert(1)</script><meta http-equiv=\"refresh\" content=\"0;url=https://x.test\">", dark: true,
            colors: ["#000000", "#ffffff", "#0a84ff", "#1c1c1e"])
        XCTAssertFalse(page.contains("<script"))
        XCTAssertFalse(page.contains("refresh"))
        XCTAssertTrue(page.contains("default-src 'none'"))
        XCTAssertEqual(RichDoc.hex(.black, dark: false), "#000000")
        XCTAssertEqual(RichDoc.hex(.white, dark: true), "#ffffff")
        XCTAssertEqual(RichDoc.hex(UIColor(red: 1, green: 0.5, blue: 0, alpha: 1), dark: false), "#ff8000")
        let rules = await RichDoc.offlineRuleList()
        XCTAssertNotNil(rules, "WebKit compiles the rule list that blocks every outside load")
        XCTAssertNil(RichDoc.safeLink("javascript:alert(1)"))
        XCTAssertEqual(RichDoc.safeLink("https://example.com"), URL(string: "https://example.com"))
    }

    func testRichViewerShowsEachFormatAndHTMLWithoutScript() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("rich-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let samples = [
            "notes.md": "# Title\n\n| a | b |\n|---|---|\n| 1 | 2 |\n\n```swift\nlet x = 1\n```",
            "sheet.csv": "a,b\n1,2", "data.json": "{\"a\":1}", "main.kt": "fun main() = 1", "page.html": "<p>Hi</p><script>x()</script>",
        ]
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.makeKeyAndVisible()
        defer { window.isHidden = true }
        for (name, text) in samples.sorted(by: { $0.key < $1.key }) {
            let url = dir.appendingPathComponent(name)
            try Data(text.utf8).write(to: url)
            let file = SourceFile(uri: "folder://\(name)", name: name, folder: "test", mime: "", kind: .doc, size: 1, modifiedAt: 0, takenAt: nil)
            let host = UIHostingController(rootView: NavigationStack { RichDocView(file: file, url: url) })
            window.rootViewController = host
            if name.hasSuffix(".html") {
                let shown = await eventually { self.webView(in: host.view) != nil }
                XCTAssertTrue(shown, "HTML renders in a web view")
                let web = try XCTUnwrap(webView(in: host.view))
                XCTAssertFalse(web.configuration.defaultWebpagePreferences.allowsContentJavaScript)
                XCTAssertTrue(web.isFindInteractionEnabled)
                let loaded = await eventually { web.url != nil }
                XCTAssertTrue(loaded, "the page loads once the rule list blocking outside loads is attached")
            } else {
                try await Task.sleep(for: .milliseconds(300))
            }
        }
    }

    private func webView(in view: UIView) -> WKWebView? {
        (view as? WKWebView) ?? view.subviews.lazy.compactMap { self.webView(in: $0) }.first
    }

    private func playerController(in controller: UIViewController) -> AVPlayerViewController? {
        (controller as? AVPlayerViewController) ?? controller.children.lazy.compactMap { self.playerController(in: $0) }.first
    }

    private func pdfView(in view: UIView) -> PDFView? {
        (view as? PDFView) ?? view.subviews.lazy.compactMap { self.pdfView(in: $0) }.first
    }

    private func file(_ name: String, _ kind: Kind, library: Bool = false) -> SourceFile {
        SourceFile(uri: "\(library ? "ph" : "folder")://\(name)", name: name, folder: "test", mime: "", kind: kind, size: 1, modifiedAt: 0, takenAt: nil)
    }
}
