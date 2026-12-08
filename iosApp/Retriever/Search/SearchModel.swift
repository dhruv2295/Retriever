// Ported from Retriever's Android SearchScreen.kt and SearchViewModel.kt (same project): debounced search as you
// type, kind filters run inside the engine, search by photo, recent searches, and the empty, words-only and error
// states. Native chrome follows Apple's sample "Adding a search interface to your app" (Apple sample code licence):
// searchable with scopes and suggestions in a NavigationStack. Modified for Retriever: scopes pass kinds to the
// engine, results mix a photo grid with document rows, and every state has an illustration.

import ImageIO
import PhotosUI
@preconcurrency import RetrieverCore
import SwiftUI
import os

/// Awaits a core search handle (RetrieverIos.kt `searchCancellable` and its twins). Cancelling the task closes the
/// handle, which cancels the Kotlin job, so a replaced search stops and frees the model for the next one.
/// Runs on the caller's actor, so `start` (which captures the caller's state) never crosses an isolation boundary.
func awaitSearch(
    isolation: isolated (any Actor)? = #isolation,
    _ start: (@escaping @Sendable (SearchEngine.SearchResult?, KotlinThrowable?) -> Void) -> KotlinAutoCloseable
) async throws -> SearchEngine.SearchResult {
    let handle = OSAllocatedUnfairLock<KotlinAutoCloseable?>(initialState: nil)
    return try await withTaskCancellationHandler {
        try await withCheckedThrowingContinuation { done in
            // Core calls this exactly once, also when closed before the search starts.
            let started = start { result, error in
                if let result { done.resume(returning: result) } else { done.resume(throwing: error?.asError() ?? CancellationError()) }
            }
            handle.withLock { $0 = started }
            if Task.isCancelled { started.close() }
        }
    } onCancel: {
        handle.withLock { $0 }?.close()
    }
}

@Observable @MainActor
final class SearchModel {
    enum Scope: String, CaseIterable, Identifiable {
        case all, photos, videos, documents, starred

        var id: Self { self }

        var title: String {
            switch self {
            case .all: Words.shared.strings.filterAll
            case .photos: Words.shared.strings.scopePhotos
            case .videos: Words.shared.kindLabelPlural(kind: .video)
            case .documents: Words.shared.strings.scopeDocuments
            case .starred: Words.shared.strings.filterStarred
            }
        }

        /// Filtered inside the engine, so a narrow scope still finds files beyond the mixed top results.
        var kinds: Set<Kind>? {
            switch self {
            case .all, .starred: nil
            case .photos: [.photo, .screenshot]
            case .videos: [.video]
            case .documents: [.pdf, .doc]
            }
        }

        /// One kind per scope, only to tell scopes apart in a `Question`; the engine gets `kinds`.
        var kind: Kind? {
            switch self {
            case .photos: .photo
            case .videos: .video
            case .documents: .pdf
            default: nil
            }
        }

        var needsPhotos: Bool { self == .photos || self == .videos }

        /// What a search in this scope keeps when the words' own filters are dropped, for the relaxed note; nil is everything.
        var kept: String? {
            switch self {
            case .all: nil
            case .starred: Words.shared.strings.starredFiles
            case .photos: Words.shared.strings.kindsInSentence(kind: .photo)
            case .videos: Words.shared.strings.kindsInSentence(kind: .video)
            case .documents: Words.shared.strings.kindsInSentence(kind: .doc)
            }
        }

        /// `-scope photo`, `-scope pdf` and the like.
        init?(arg: String) {
            switch arg {
            case "screenshot", "screenshots": self = .photos
            case "pdf", "pdfs", "doc", "docs": self = .documents
            default:
                guard let s = Self.allCases.first(where: { $0.rawValue == arg || $0.rawValue == arg + "s" }) else { return nil }
                self = s
            }
        }
    }

    /// The date chip's ranges, each from the start of a local day up to now.
    enum DatePreset: String, CaseIterable, Identifiable {
        case last7Days, last30Days, thisYear

        var id: Self { self }

        var title: String {
            switch self {
            case .last7Days: Words.shared.strings.last7Days
            case .last30Days: Words.shared.strings.last30Days
            case .thisYear: Words.shared.strings.thisYear
            }
        }

        /// Epoch ms of the range's first moment: today counts as one of the 7 or 30 days.
        func from(now: Date = .now, calendar: Calendar = .current) -> Int64 {
            let today = calendar.startOfDay(for: now)
            let start: Date
            switch self {
            case .last7Days: start = calendar.date(byAdding: .day, value: -6, to: today) ?? today
            case .last30Days: start = calendar.date(byAdding: .day, value: -29, to: today) ?? today
            case .thisYear: start = calendar.dateInterval(of: .year, for: now)?.start ?? today
            }
            return Int64((start.timeIntervalSince1970 * 1000).rounded())
        }
    }

    /// What the screen narrows a words search to beside its words, never relaxed by core: a folder and below it, a
    /// date range, one person, and the order. A search by photo takes none of them.
    struct Filters: Equatable {
        var folder: String?
        var date: DatePreset?
        var person: Int64?
        var sort: SearchSort = .relevance

        var any: Bool { folder != nil || date != nil || person != nil || sort != .relevance }

        /// Core's `Question` has no field for these, so they ride in `similarTo`, which a words search leaves empty:
        /// another filter is another question, and its answer is never shown for this one.
        var signature: String? {
            guard any else { return nil }
            return ["filters", folder ?? "", date?.rawValue ?? "", person.map(String.init) ?? "", sort.name].joined(separator: "|")
        }
    }

    struct Photo {
        let id = UUID()
        let jpeg: Data
        let thumb: UIImage
        /// The library file "Find similar" started from, so with People on its person's photos lead. A picked photo has none.
        var uri: String?
    }

    struct Key: Equatable {
        var query: String
        var scope: Scope
        var photo: UUID?
        /// The words searched as typed, without reading kinds and dates out of them.
        var literal = false
        /// First run's try-it: only these files may answer.
        var ids: [Int64]?
        var retry = 0
        /// Results asked for; "Show more" raises it for the same question.
        var limit = SearchTiming.shared.LIMIT
        var filters = Filters()

        /// What core's reducer compares; a retry is not part of it, so it keeps the answer it has.
        var question: Question {
            Question(
                text: query, kind: scope.kind, similarTo: photo?.uuidString ?? filters.signature, starredOnly: scope == .starred, literal: literal,
                scope: ids?.map { KotlinLong(value: $0) })
        }
    }

    struct Answer {
        let hits: [SearchEngine.Hit]
        /// The first this many hits are good matches; the rest are the closest of a weak lot.
        let strongCount: Int
        let vectorLane: Bool
        let key: Key
        /// Files read only in part, by file id; the rest were read whole.
        var extents: [Int64: ReadExtent] = [:]
        /// What the words were understood to ask for, and whether a filter left nothing so it was dropped.
        var parsed: ParsedQuery?
        var relaxed = false
        /// Names of the files found by their name, with the matched words in bold, built once per answer.
        let names: [Int64: AttributedString]

        init(_ r: SearchEngine.SearchResult, strong: Int? = nil, key: Key) {
            (hits, strongCount, vectorLane, self.key, parsed, relaxed) = (r.hits, strong ?? Int(r.strongCount), r.vectorLane, key, r.parsed, r.relaxed)
            let words = r.parsed?.text ?? key.query
            names =
                words.isEmpty
                ? [:]
                : Dictionary(
                    r.hits.filter(\.byName).map { ($0.fileId, Format.name($0.file.name, query: words)) },
                    uniquingKeysWith: { first, _ in first })
        }
    }

    /// What the results area shows, from `phase`; "empty" only for a finished answer to the question asked now.
    enum Screen: Equatable {
        case idle
        case searching(slow: Bool)
        case failed, results, empty
    }

    /// Core's reducer state (same rule as Android). `answer` is the last list to draw, which may belong to older words:
    /// it is what stays, dimmed, under a newer search.
    private(set) var phase: any SearchPhase = SearchPhaseIdle.shared
    private(set) var text = ""
    var scope = Scope.all
    private(set) var photo: Photo?
    private(set) var answer: Answer?
    /// Searching for longer than SEARCHING_BAR_MS: only then is a bar worth showing.
    private(set) var slow = false
    /// Searching for longer than SEARCHING_MASCOT_MS: the dog sniffs, when there is nothing else to show.
    private(set) var pondering = false
    private(set) var recent: [String] = []
    /// `loadRecent` has answered, so Home knows whether its chips row shows.
    private(set) var recentLoaded = false
    private(set) var literal = false
    /// The folder, date, person and order chips; kept when the words are cleared, as the person set them.
    var filters = Filters()
    /// The demo's files: while set, every search stays inside them.
    var fileIds: [Int64]?
    private var retries = 0
    /// "Show more" for a question: its bigger limit. Another question asks the first page again.
    private var more: (question: Question, limit: Int32)?
    /// Times "no matches" was shown (Prefs.noMatchSeen); after a few, the dog stops moving for it.
    private(set) var noMatchSeen: Int
    @ObservationIgnored private var wordsOnlyRetries = 0
    @ObservationIgnored private let services: AppServices?
    private let timing = SearchTiming.shared

    init(services: AppServices?) {
        self.services = services
        noMatchSeen = Int(services?.retriever.prefsNow.noMatchSeen ?? 0)
    }

    var query: String { text.trimmingCharacters(in: .whitespacesAndNewlines) }
    var active: Bool { !query.isEmpty || photo != nil }
    var key: Key {
        var k = Key(query: photo == nil ? query : "", scope: scope, photo: photo?.id, literal: literal, ids: fileIds, retry: retries)
        if photo == nil { k.filters = filters }
        if let more, more.question == k.question { k.limit = more.limit }
        return k
    }

    /// The answer filled its limit, so a bigger one may find more.
    var canShowMore: Bool { answer.map { $0.key == key && $0.hits.count >= Int($0.key.limit) } ?? false }

    /// The answer on screen, asked again for another page of results.
    func showMore() {
        let k = key
        more = (k.question, k.limit + timing.LIMIT)
    }
    var question: Question { key.question }

    var screen: Screen {
        guard active else { return .idle }
        let q = question
        if SearchPhaseKt.showsEmpty(phase, current: q) { return .empty }
        if phase is SearchPhaseFailed, !SearchPhaseKt.isStale(phase, current: q) { return .failed }
        if let r = SearchPhaseKt.answerFor(phase, current: q), !r.hits.isEmpty { return .results }
        return .searching(slow: slow)
    }

    var noMatchMood: MascotMood { noMatchSeen > Int(timing.NO_MATCH_QUIET_AFTER) ? .noMatchQuiet : .noMatch }

    /// "Search my exact words": no kind or date is read out of them.
    func searchAsTyped() {
        literal = true
    }

    /// Typing ends a search by photo; clearing the words drops the scope with them.
    func setText(_ new: String) {
        let hadWords = !query.isEmpty
        if new != text {
            literal = false
            typed()
        }
        text = new
        wordsOnlyRetries = 0
        if !query.isEmpty {
            photo = nil
        } else if hadWords {
            scope = .all
        }
    }

    @ObservationIgnored private var typing: Task<Void, Never>?
    /// The words last searched: only new words wait for typing to pause.
    @ObservationIgnored private var askedWords = ""

    /// Reading steps aside for a moment after each keystroke, not for as long as the search stays open; a search
    /// running holds it off in core.
    private func typed() {
        guard let retriever = services?.retriever else { return }
        retriever.setUiBusy(busy: true)
        typing?.cancel()
        typing = Task {
            try? await Task.sleep(for: .milliseconds(SearchTiming.shared.TYPING_MS))
            if !Task.isCancelled { retriever.setUiBusy(busy: false) }
        }
    }

    /// One core search. A photo search is never scoped or filtered: during the short read only the planned files hold
    /// vectors, and core matches a photo against every file.
    private func ask(_ key: Key, _ retriever: Retriever, limit: Int32, namesOnly: Bool, photo: Photo? = nil) async throws -> SearchEngine.SearchResult {
        let jpeg = photo?.jpeg
        let kinds = key.scope.kinds
        let starred = key.scope == .starred
        let scope = key.ids?.map { KotlinLong(value: $0) }
        let f = key.filters
        let from = f.date.map { KotlinLong(value: $0.from()) }
        let people = f.person.map { Set([KotlinLong(value: $0)]) }
        return try await awaitSearch {
            if namesOnly {
                retriever.searchNamesFilteredCancellable(
                    q: key.query, kinds: kinds, limit: limit, onlyStarred: starred, literal: key.literal, scope: scope, folder: f.folder, from: from,
                    to: nil, personIds: people, sort: f.sort, done: $0)
            } else if let jpeg {
                retriever.searchImageDataCancellable(jpeg: jpeg, kinds: kinds, limit: limit, onlyStarred: starred, uri: photo?.uri, done: $0)
            } else {
                retriever.searchFilteredCancellable(
                    q: key.query, kinds: kinds, limit: limit, onlyStarred: starred, literal: key.literal, scope: scope, folder: f.folder, from: from,
                    to: nil, personIds: people, sort: f.sort, done: $0)
            }
        }
    }

    /// Browse's "Search in this folder": later words look only in `folder` and below it.
    func search(inFolder folder: String) {
        photo = nil
        filters.folder = folder
    }

    func search(_ key: Key) async {
        guard let retriever = services?.retriever else { return }
        guard key.photo != nil || !key.query.isEmpty else {
            phase = SearchPhaseIdle.shared
            answer = nil
            return
        }
        let q = key.question
        // Reuse a finished meaning answer only for the same request; retries and words-only answers ask again.
        if let done = phase as? SearchPhaseResults, done.complete, answer?.key == key, done.result.vectorLane { return }
        phase = SearchPhaseKt.onAsk(phase, q: q)
        let limit = timing.LIMIT
        // Debounce: each key replaces this task (`.task(id:)`), so typed words are searched once they hold still. A chip,
        // filter or photo asks at once.
        if key.photo == nil, key.query != askedWords {
            try? await Task.sleep(for: .milliseconds(timing.PAUSE_MS))
            guard !Task.isCancelled else { return }
            askedWords = key.query
        }
        let waiting = Task {
            try await Task.sleep(for: .milliseconds(timing.SEARCHING_BAR_MS))
            slow = true
            try await Task.sleep(for: .milliseconds(timing.SEARCHING_MASCOT_MS - timing.SEARCHING_BAR_MS))
            pondering = true
        }
        defer {
            waiting.cancel()
            slow = false
            pondering = false
        }
        do {
            // Phase one: names, from memory, with no model. Nothing found yet isn't "no matches", so the reducer
            // doesn't show it; a retry of the same question keeps its full answer instead.
            if key.photo == nil, SearchPhaseKt.answerFor(phase, current: q) == nil {
                let names = try await ask(key, retriever, limit: limit, namesOnly: true)
                guard !Task.isCancelled else { return }
                phase = SearchPhaseKt.onNames(phase, q: q, r: names)
                if !names.hits.isEmpty { answer = Answer(names, strong: names.hits.count, key: key) }
            }
            let asked = photo.flatMap { $0.id == key.photo ? $0 : nil }
            let result = try await ask(key, retriever, limit: key.limit, namesOnly: false, photo: asked)
            guard !Task.isCancelled else { return }
            // Nothing yet for a word still being typed: the answer on screen stays until typing pauses. A key cancels this.
            if result.hits.isEmpty, key.photo == nil, SearchPhaseKt.midWord(typed: text) {
                slow = false
                try? await Task.sleep(for: .milliseconds(timing.TYPING_MS))
                guard !Task.isCancelled else { return }
            }
            // Words only while the model was busy opening: ask again shortly, a few times, for results by meaning.
            // Not when it was removed in Settings: asking again can't bring it back.
            let settled = result.vectorLane || retriever.textOnly || retriever.modelMissingNow
            let willRetry = !settled && wordsOnlyRetries < Int(timing.WORDS_ONLY_RETRIES)
            withAnimation(.smooth) {
                phase = SearchPhaseKt.onFull(phase, q: q, r: result, willRetry: willRetry)
                answer = Answer(result, key: key)
            }
            if !willRetry {
                slow = false
                pondering = false
            }
            if SearchPhaseKt.showsEmpty(phase, current: q) { countNoMatch() }
            if let found = try? await retriever.readExtents(fileIds: result.hits.map { KotlinLong(value: $0.fileId) }), !Task.isCancelled,
                answer?.key.question == q
            {
                answer?.extents = Self.extentsByFile(found)
            }
            if settled {
                wordsOnlyRetries = 0
            } else if willRetry {
                wordsOnlyRetries += 1
                try? await Task.sleep(for: .milliseconds(timing.WORDS_ONLY_WAIT_MS))
                if !Task.isCancelled { retries += 1 }
            }
        } catch {
            guard !Task.isCancelled else { return }
            phase = SearchPhaseKt.onError(phase, q: q)
        }
    }

    /// Kotlin/Native hands a map's boxed Long keys over as plain NSNumbers, not the KotlinLong its header promises, so
    /// reading `found` as typed aborts on a failed cast once any file is only partly read. Read the keys as NSNumber.
    static func extentsByFile(_ found: [KotlinLong: ReadExtent]) -> [Int64: ReadExtent] {
        var byFile: [Int64: ReadExtent] = [:]
        for (key, value) in found as NSDictionary {
            if let id = key as? NSNumber, let extent = value as? ReadExtent { byFile[id.int64Value] = extent }
        }
        return byFile
    }

    /// The person saw "no matches" once more (Prefs.noMatchSeen).
    private func countNoMatch() {
        noMatchSeen += 1
        guard let retriever = services?.retriever else { return }
        Task {
            try? await retriever.updatePrefs { @Sendable p in
                p.doCopy(
                    kinds: p.kinds, onlyWhileCharging: p.onlyWhileCharging, schedule: p.schedule, started: p.started,
                    excludedFolders: p.excludedFolders,
                    paused: p.paused,
                    sampleSize: p.sampleSize, allowMobileData: p.allowMobileData, rememberSearches: p.rememberSearches,
                    dynamicColor: p.dynamicColor, setupStarted: p.setupStarted,
                    notificationsOfferDismissed: p.notificationsOfferDismissed,
                    notificationsPermissionRequested: p.notificationsPermissionRequested,
                    noMatchSeen: p.noMatchSeen + 1, showOnThisDay: p.showOnThisDay, readingCycle: p.readingCycle,
                    dismissedReadingCycle: p.dismissedReadingCycle,
                    searchTried: p.searchTried, upgradeOfferDismissed: p.upgradeOfferDismissed, homeIntroDue: p.homeIntroDue,
                    notifyWhenCaughtUp: p.notifyWhenCaughtUp, recognizePeople: p.recognizePeople,
                    peopleOfferDismissed: p.peopleOfferDismissed,
                    processingRequested: p.processingRequested, widenAccessOfferDismissed: p.widenAccessOfferDismissed,
                    stagesDone: p.stagesDone, stageNote: p.stageNote)
            }
        }
    }

    func retry() {
        retries += 1
    }

    /// On submit, or when a result is opened.
    func record() {
        guard let retriever = services?.retriever, photo == nil, !query.isEmpty else { return }
        let q = query
        Task {
            try? await retriever.recordQuery(q: q)
            await loadRecent()
        }
    }

    /// A result was opened; true when the system's rating prompt should be requested now.
    func resultOpened() async -> Bool {
        guard let retriever = services?.retriever else { return false }
        return (try? await retriever.resultOpened())?.boolValue ?? false
    }

    func loadRecent() async {
        defer { recentLoaded = true }
        guard let retriever = services?.retriever else { return }
        recent = (try? await retriever.recentQueries()) ?? recent
    }

    func removeRecent(_ q: String) {
        recent.removeAll { $0 == q }
        guard let retriever = services?.retriever else { return }
        Task { try? await retriever.removeRecentQuery(q: q) }
    }

    func clearRecent() {
        recent = []
        guard let retriever = services?.retriever else { return }
        Task { try? await retriever.clearRecentQueries() }
    }

    /// "Find similar", or nil without search by meaning (`AppModel.meaningSearch`): no model to match a photo with.
    func similar(_ meaning: Bool) -> ((SourceFile) -> Void)? {
        meaning ? { [weak self] file in self?.findSimilar(file) } : nil
    }

    func findSimilar(_ file: SourceFile) {
        guard let extractor = services?.extractor else { return }
        let uri = file.uri
        Task {
            let jpeg = await FileExtractor.blocking { extractor.imageJpeg(uri: uri, maxSide: FileExtractor.queryPhotoSide) }
            if let jpeg { show(jpeg, uri: uri) }
        }
    }

    /// A photo from the picker, at most `FileExtractor.queryPhotoSide` px on its longest side.
    func pick(_ item: PhotosPickerItem) async {
        guard let data = try? await item.loadTransferable(type: Data.self) else { return }
        let jpeg = await Task.detached { () -> Data? in
            guard let source = CGImageSourceCreateWithData(data as CFData, nil),
                let image = CGImageSourceCreateThumbnailAtIndex(
                    source, 0,
                    [
                        kCGImageSourceCreateThumbnailFromImageAlways: true,
                        kCGImageSourceCreateThumbnailWithTransform: true,
                        kCGImageSourceThumbnailMaxPixelSize: FileExtractor.queryPhotoSide,
                    ] as CFDictionary)
            else { return nil }
            return UIImage(cgImage: image).jpegData(compressionQuality: 0.85)
        }.value
        if let jpeg { show(jpeg) }
    }

    private func show(_ jpeg: Data, uri: String? = nil) {
        guard let thumb = UIImage(data: jpeg) else { return }
        text = ""
        photo = Photo(jpeg: jpeg, thumb: thumb, uri: uri)
    }

    func clearPhoto() {
        photo = nil
    }

    /// Fixed state for screenshots and previews; nothing runs.
    static func fixture(
        text: String = "", scope: Scope = .all, hits: [SearchEngine.Hit]? = nil, strongCount: Int? = nil, extents: [Int64: ReadExtent] = [:],
        vectorLane: Bool = true, failed: Bool = false, slow: Bool = false, photo: UIImage? = nil, recent: [String] = [], filters: Filters = Filters()
    ) -> SearchModel {
        let m = SearchModel(services: nil)
        m.text = text
        m.scope = scope
        m.filters = filters
        if let photo, let jpeg = photo.jpegData(compressionQuality: 0.8) { m.photo = Photo(jpeg: jpeg, thumb: photo) }
        if let hits {
            let result = SearchEngine.SearchResult(
                hits: hits, vectorLane: vectorLane, strongCount: Int32(strongCount ?? hits.count), parsed: nil, relaxed: false)
            m.phase = SearchPhaseResults(question: m.question, result: result, complete: true)
            m.answer = Answer(result, key: m.key)
            m.answer?.extents = extents
        }
        if failed { m.phase = SearchPhaseFailed(question: m.question) }
        m.slow = slow
        m.recent = recent
        m.recentLoaded = true
        return m
    }
}
