import RetrieverCore
import XCTest

@testable import Retriever

@MainActor
final class BrowseTests: XCTestCase {
    func testUnfilteredListIsNeverAllFilesOnIOS() {
        let everything = FileQuery(sort: .largest, title: "Large files")
        XCTAssertEqual(FileListView.title(everything, sort: .newest), "Files Retriever can access")
        XCTAssertEqual(FileListView.title(everything, sort: .largest), "Large files")
        XCTAssertEqual(FileListView.title(FileQuery(title: "Starred", starredOnly: true), sort: .newest), "Starred")
    }

    func testSortsSayWhatTheyOrderBy() {
        XCTAssertEqual(FileQuery.Sort.newest.caption, "Newest first · by date modified")
        XCTAssertEqual(FileQuery.Sort.largest.caption, "Largest first")
        XCTAssertEqual(FileQuery.Sort.name.caption, "By name, A to Z")
    }

    func testFirstPageFailureIsNotAnEmptyAnswerAndCanRetry() async {
        var attempts = 0
        let pages = FilePages { _, _, _ in
            attempts += 1
            if attempts == 1 { throw CocoaError(.fileReadUnknown) }
            return []
        }
        await pages.load(.newest)
        XCTAssertTrue(pages.failed)
        XCTAssertFalse(pages.exhausted)
        XCTAssertFalse(pages.loading)
        await pages.loadPage()
        XCTAssertFalse(pages.failed)
        XCTAssertTrue(pages.exhausted)
        XCTAssertEqual(attempts, 2)
    }

    func testLaterPageFailureKeepsFilesAndRetriesTheSameOffset() async {
        var offsets: [Int32] = []
        let first = (0..<60).map(file)
        let pages = FilePages { _, _, offset in
            offsets.append(offset)
            if offsets.count == 2 { throw CocoaError(.fileReadUnknown) }
            return offset == 0 ? first : []
        }
        await pages.load(.newest)
        await pages.loadPage()
        XCTAssertTrue(pages.failed)
        XCTAssertEqual(pages.files.count, 60)
        XCTAssertFalse(pages.exhausted)
        await pages.loadPage()
        XCTAssertFalse(pages.failed)
        XCTAssertEqual(offsets, [0, 60, 60])
    }

    func testReturningKeepsPagesButChangingSortLoadsAgain() async {
        var requests: [FileQuery.Sort] = []
        let pages = FilePages { sort, _, _ in
            requests.append(sort)
            return []
        }
        await pages.load(.newest)
        await pages.load(.newest)
        XCTAssertEqual(requests, [.newest])
        await pages.load(.largest)
        XCTAssertEqual(requests, [.newest, .largest])
    }

    func testOverlappingPagesAdvanceByFetchedRowsAndDeduplicateWithinAPage() async {
        var offsets: [Int32] = []
        let pages = FilePages { _, _, offset in
            offsets.append(offset)
            switch offset {
            case 0: return (0..<60).map(self.file)
            case 60: return (0..<60).map(self.file)
            default: return [self.file(60), self.file(60), self.file(61)]
            }
        }
        await pages.load(.newest)
        await pages.loadPage()
        await pages.loadPage()
        XCTAssertEqual(offsets, [0, 60, 120])
        XCTAssertEqual(pages.files.map(\.id), (0..<62).map(Int64.init))
        XCTAssertTrue(pages.exhausted)
        await pages.load(.largest)
        XCTAssertEqual(offsets.last, 0)
        XCTAssertEqual(pages.files.count, 60, "a new sort clears the IDs from the previous pages")
    }

    func testPickingAKindLoadsItsFilesAndReloadKeepsIt() async {
        var requests: [Kind?] = []
        let pages = FilePages { _, kind, _ in
            requests.append(kind)
            return []
        }
        await pages.load(.newest)
        await pages.load(.newest, kind: .pdf)
        await pages.load(.newest, kind: .pdf)
        await pages.reload(.newest)
        XCTAssertEqual(requests, [nil, .pdf, .pdf])
        await pages.load(.newest)
        XCTAssertEqual(requests.last, .some(nil))
    }

    func testFolderOpensAsAGridWhenMostlyPictures() {
        let pictures = (0..<7).map { source($0, .photo) } + (7..<10).map { source($0, .pdf) }
        XCTAssertTrue(FileListView.prefersGrid(pictures))
        XCTAssertFalse(FileListView.prefersGrid(Array(pictures.dropFirst())), "6 of 9 is under 70%")
        XCTAssertTrue(FileListView.prefersGrid([source(0, .screenshot), source(1, .video)]))
        XCTAssertFalse(FileListView.prefersGrid([]))
    }

    func testKindPillsNeedTwoKindsAndLeaveOutOther() {
        XCTAssertEqual(FileListView.kindFilters([.pdf, .photo, .other]), [.photo, .pdf])
        XCTAssertEqual(FileListView.kindFilters([.photo, .other]), [])
        XCTAssertEqual(FileListView.kindFilters([]), [])
    }

    func testFolderRowsSayAppMediaInTheirOwnWordsAndSumUp() {
        XCTAssertEqual(FolderRow.name(node("Android/media/com.whatsapp/WhatsApp/Media", "WhatsApp")), "WhatsApp")
        XCTAssertEqual(FolderRow.name(node("", "")), "Top level")
        XCTAssertEqual(FolderRow.name(node("Download", "Download")), "Download")
        XCTAssertEqual(FolderRow.summary(node("a", "a", files: 12, subfolders: 3)), "3 folders · 12 files")
        XCTAssertEqual(FolderRow.summary(node("a", "a", files: 1, bytes: 2048)), "1 file · \(Copy.bytes(2048))")
    }

    func testFolderPathUsesCoreStepsElseEachPartOfThePath() {
        let app = "Android/media/com.whatsapp/WhatsApp/Media"
        XCTAssertEqual(
            FolderPath.steps(app + "/Images", [FolderBreadcrumb(path: app, label: "WhatsApp"), FolderBreadcrumb(path: app + "/Images", label: "Images")]),
            [FolderPath.Step(path: app, label: "WhatsApp"), FolderPath.Step(path: app + "/Images", label: "Images")])
        XCTAssertEqual(
            FolderPath.steps("DCIM/Camera", []), [FolderPath.Step(path: "DCIM", label: "DCIM"), FolderPath.Step(path: "DCIM/Camera", label: "Camera")])
        XCTAssertEqual(FolderPath.steps("", []), [FolderPath.Step(path: "", label: "Top level")])
    }

    func testFolderSortsOfferEveryOrderRecommendedFirst() {
        XCTAssertEqual(FoldersView.sorts.first, .smart)
        XCTAssertEqual(Set(FoldersView.sorts.map(FoldersView.label)).count, 5)
    }

    private func node(_ path: String, _ name: String, files: Int64 = 1, bytes: Int64 = 0, subfolders: Int32 = 0) -> FolderNode {
        FolderNode(
            path: path, name: name, files: files, bytes: bytes, latestModified: 0, subfolderCount: subfolders, directFiles: files, isMediaHeavy: false,
            subtitlePath: nil)
    }

    private func source(_ id: Int, _ kind: Kind) -> SourceFile {
        SourceFile(uri: "folder://test/\(id)", name: "\(id)", folder: "test", mime: "", kind: kind, size: 1, modifiedAt: 0, takenAt: nil)
    }

    private func file(_ id: Int) -> Store.StoredFile {
        let file = SourceFile(uri: "folder://test/\(id)", name: "\(id)", folder: "test", mime: "", kind: .doc, size: 1, modifiedAt: 0, takenAt: nil)
        return Store.StoredFile(
            id: Int64(id), file: file, attempts: 0, state: .indexed, partial: false, extent: nil, contentRead: true, quickHash: nil, fullHash: nil)
    }
}
