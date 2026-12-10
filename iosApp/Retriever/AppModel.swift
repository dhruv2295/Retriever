import Observation
import Photos
@preconcurrency import RetrieverCore
import UIKit
import os

/// The app's state for every screen, on the main actor. With services it mirrors the Kotlin facade and runs setup
/// and the foreground reading loop; with a fixture (`init(fixture:)`) it only holds a state, so any screen renders
/// any state without an index, and every action is a no-op.
@Observable @MainActor
final class AppModel {
    /// One RetrieverSnapshot as Swift values.
    struct Snap: Equatable {
        var setUp: Bool?
        var byKind: [Kind: Int] = [:]
        /// Files of each kind still waiting to be read.
        var pendingByKind: [Kind: Int] = [:]
        var readByKind: [Kind: Int] = [:]
        var caughtUpDismissed = false
        var indexed = 0
        var pending = 0
        var trial = false
        /// Files outside the first run's short read, left unread until the person chooses (core's `counts.waiting`).
        var waiting = 0
        var skipped = 0
        /// Long files whose later parts are read for keywords but not yet for meaning.
        var tailFiles = 0
        var partlyRead = 0
        var rereads = 0
        var meaningWaiting = 0
        /// Of those, pictures found by name only until their vector comes (core's `ReadingProgress.meaningNameOnly`).
        var meaningNameOnly = 0
        /// Photos searchable by description whose words are still to read (core's `ReadingProgress.wordsWaiting`).
        var wordsWaiting = 0
        var nameOnly = 0
        /// Core's reading status; nil until the first snapshot, when `Copy.reading` decides the same way.
        var readingStatus: ReadingStatus?
        var automaticReading: ReadingSchedule = .charging
        /// Too little memory to understand photos: files are found by their names and the words inside them.
        var textOnly = false
        var ramGb = 0.0
        var running = false
        var processed = 0
        var failed = 0
        var current: String?
        var reading = ReadingPreview()
        var lastStop: StopReason?
        var lastError: String?
        var backend: Backend?
        var paused = false
        var excludedFolders: Set<String> = []
        var allowMobileData = false
        var rememberSearches = true
        var showOnThisDay = true
        var recognizePeople = false
        /// What Retriever reads inside; the rest is found by name. Settings offers `Snap.inside`.
        var kinds = Set(Snap.inside)
        var downloadBytes: Int64 = 0
        /// Access was chosen in setup (core's mark, not whether it is still granted); reading and its offers follow it.
        var accessChosen = true
        /// For core's policies that read them whole (`UpgradePolicy.showOnHome`); nil on most fixtures.
        var prefs: Prefs?
        /// The phone's files are all counted once; until then Home says "Counting your files…" (core's `ReadingProgress.counted`).
        var counted = true
        /// Not now was chosen on an older version's choice after the demo (core's `ReadingProgress.notNow`).
        var notNow = false

        /// The kinds iOS reads inside, in the order Settings lists them. There is no audio source on iOS.
        static let inside: [Kind] = [.pdf, .doc, .screenshot, .photo, .video]
        /// Text-only iPhones read the words in documents and screenshots only; which kinds those are is core's.
        static let insideTextOnly: [Kind] = inside.filter { RetrieverKt.textOnlyKinds.contains($0) }

        var readProgress: ReadingProgress {
            ReadingProgress(
                read: Int64(max(0, indexed - partlyRead)), partlyRead: Int64(partlyRead), scheduled: Int64(pending), notScheduled: Int64(waiting),
                nameOnly: Int64(nameOnly), couldntRead: Int64(skipped), laterPasses: Int64(tailFiles), sample: trial, rereads: Int64(rereads),
                meaningWaiting: Int64(meaningWaiting), meaningNameOnly: Int64(meaningNameOnly), wordsWaiting: Int64(wordsWaiting), counted: counted,
                notNow: notNow)
        }
        var total: Int { Int(readProgress.libraryTotal) }

        /// Everything asked for is read and the reader is idle: the moment CAUGHT_UP is for, once ever.
        var isCaughtUp: Bool { accessChosen && indexed > 0 && !readProgress.unfinished && waiting == 0 && !running && !paused }

        /// What changes with every file read. `AppModel.snap` leaves it at its defaults, so a tick doesn't redraw the
        /// screens that don't show it; read `AppModel.live` where it is shown.
        var progress: Progress {
            get {
                Progress(processed: processed, current: current, lastError: lastError, reading: reading)
            }
            set {
                (processed, current, lastError) = (newValue.processed, newValue.current, newValue.lastError)
                reading = newValue.reading
            }
        }

        /// The same counts and prefs with no per-file progress.
        var settled: Snap {
            var s = self
            s.progress = Progress()
            return s
        }
    }

    struct Progress: Equatable {
        var processed = 0
        var current: String?
        var lastError: String?
        var reading = ReadingPreview()
    }

    /// Bytes Retriever keeps on this device.
    struct Storage: Equatable {
        var index: Int64
        var model: Int64
        var cache: Int64
    }

    enum Tune: Equatable {
        case idle, running
        case done(String)
        case failed
    }

    struct SkippedFile: Identifiable {
        let id: Int64
        let name: String
        let folder: String
    }

    let services: AppServices?
    /// Nil until the first snapshot arrives. Assigned only when it differs, without per-file `progress`.
    var snap: Snap?
    /// Per-file progress, read only by Status and Home's status row.
    var progress = Progress()
    /// `snap` with `progress` put back; reading it follows both.
    var live: Snap? {
        guard var s = snap else { return nil }
        s.progress = progress
        return s
    }

    /// Own properties, so a screen reading one is not redrawn by every count that changes in `snap`.
    private(set) var setUp = false
    private(set) var textOnly = false
    /// Times `snap` was assigned; a test's way to see that an unchanged snapshot is skipped.
    @ObservationIgnored private(set) var snapWrites = 0
    var recent: [String] = []
    var photos: PHAuthorizationStatus
    /// Folders picked in the Files app, by name.
    var folders: [String] = []
    var tune: Tune = .idle
    var skippedFiles: [SkippedFile] = []
    /// Core's setup inputs, without access; nil until core has loaded them. `setup` adds access.
    var setupInputs: SetupInputs?
    /// Setup's stage and next step, with Photos and folder access added.
    var setup: SetupInputs? { setupInputs?.withAccess(given: accessGiven) }
    /// `IndexTask.schedule()` runs once per process for setup's READ_SAMPLE or SCHEDULE step.
    @ObservationIgnored var scheduled = false
    @ObservationIgnored var planning = false
    /// The sample's progress, kept here as Android keeps it on SetupFlow, so a screen opening on it never starts at zero.
    var taste = TasteSnap()
    /// Every planned sample file in plan order, read or not; nil until core's first delivery, which decides what the pile settles.
    var sample: [SampleFile]?

    /// Prefs.allowMobileData, kept here so the toggle answers at once.
    var useMobileData: Bool
    /// Starred files by uri; Retriever.setStarred changes it.
    var starred: Set<String> = [] {
        didSet { if starred != oldValue { indexStarred() } }
    }
    /// The searches the person saved, latest first, from core (`observeSavedSearches`); Home lists them.
    var savedSearches: [String] = [] {
        didSet { if savedSearches != oldValue, services != nil { SpotlightIndex.indexSaved(savedSearches) } }
    }
    /// A search another screen hands to Home's search: Search takes it and clears it.
    var searchHandoff: SearchHandoff?
    /// The model file is gone: files are found by name until it downloads again.
    var modelMissing = false
    /// Nil until Settings has measured it.
    var storage: Storage?
    /// "Try:" words from the person's own files, offered in the search bar while there is no history.
    var suggestions: [String] = []
    /// The demo's chips: suggestions from its files, held while the demo shows (`watchSetup`).
    var trySuggestions: [String] = []
    /// Home's newest files, folder count and large files; nil until the first load.
    var fileRevision = 0
    var home: HomeFacts?
    /// More on your phone: count and size by kind and by folder, loaded with `home`.
    var kindTotals: [Kind: FileTotals] = [:]
    var folderTotals: [FolderTotals] = []
    /// Past years' photos on today's date (`refreshOnThisDay`); Home draws them while `Snap.showOnThisDay`.
    var memories: [OnThisDay.Card] = []
    /// `refreshOnThisDay` has answered once, found or not.
    var memoriesLoaded = false
    /// Grouped faces, most photos first, and the photos still to look at; empty and 0 while People is off (`watchHome`).
    var people: [Person] = []
    var facesLeft: Int64 = 0
    /// Processing's face counts under Details; nil while People is off (`loadFacesSummary`).
    var facesSummary: FacesSummary?
    /// Pairs of people who may be one, closest first, for Home to ask about one at a time (`answerSamePerson`).
    var samePeople: [SamePerson] = []
    /// A rename, merge or "Not this person" that failed, said on the person's screen.
    var peopleMessage: String?
    /// Open while Home shows (`watchHome`).
    @ObservationIgnored var homeObservations: [KotlinAutoCloseable] = []
    /// Until the old setting is in Prefs, a snapshot's older value must not overwrite it.
    @ObservationIgnored var migratingMobileData = false

    /// The foreground loop keeps the screen awake for the batch it's running.
    var screenKeptOn = false
    var keepScreenAwakeForSession = false
    var readingMessage: String?
    /// What `readingMessage` says while iOS refuses to let reading go on after the person leaves; moot once nothing is
    /// left to read.
    static var handoffRefused: String { Words.shared.strings.keepProcessingFailed(words: Copy.words) }
    /// The session a read the person started carries on in after they leave (IndexTask.continuedId), from the tap until
    /// its task ends; 0 when none. The foreground loop stands aside meanwhile.
    var continuedSession: Int64 = 0
    var continuing: Bool { continuedSession != 0 }
    /// Explicit commands run one after another; each checks it is still the latest after every wait.
    @ObservationIgnored var processingCommand: Task<Void, Never>?
    @ObservationIgnored var processingIntent = UUID()

    /// Status offers to keep reading after the person leaves: iOS 26 and files waiting.
    var canKeepReading: Bool {
        guard #available(iOS 26.0, *), let snap else { return false }
        return snap.accessChosen && snap.readProgress.unfinished && !snap.paused && !continuing
    }

    /// A run the app resumed on opening reads only while it's open; iOS starts a continued task only from a tap.
    var offersKeepGoing: Bool { canKeepReading && snap?.prefs?.started == true }

    private let fixtureDownload: (ModelDownload.State, Double)

    var download: ModelDownload.State { services?.download.state ?? fixtureDownload.0 }
    var downloadProgress: Double { services?.download.progress ?? fixtureDownload.1 }

    /// CAUGHT_UP is due: the first full read finished and was never celebrated. Home's status row or Status's header
    /// plays it and calls `celebrate()`.
    private(set) var caughtUpDue = false
    /// Core's `celebrated` flag as last read, and the persistence behind it (swapped in tests, and a no-op on fixtures).
    @ObservationIgnored private(set) var celebrated = false
    @ObservationIgnored private var checkingCelebration = false
    @ObservationIgnored var readCelebrated: () async -> Bool = { true }
    @ObservationIgnored var markCelebrated: () async -> Void = {}
    /// Get started's download; nil is `downloadModel`. Swapped in tests, which must not start a real one.
    @ObservationIgnored var startDownload: (() -> Void)?

    @ObservationIgnored var observation: KotlinAutoCloseable?
    @ObservationIgnored var savedObservation: KotlinAutoCloseable?
    /// The starred files' next Spotlight update, replaced by each change so a burst of stars indexes once.
    @ObservationIgnored private var spotlightStarred: Task<Void, Never>?
    /// Open only while the demo shows (`watchSetup`).
    @ObservationIgnored var sampleObservations: [KotlinAutoCloseable] = []
    @ObservationIgnored var trySuggestionsObservation: (ids: [Int64], handle: KotlinAutoCloseable)?
    @ObservationIgnored var tokens: [NSObjectProtocol] = []
    @ObservationIgnored var active = false
    @ObservationIgnored var loop: Task<Void, Never>?
    @ObservationIgnored var waiter: CheckedContinuation<Void, Never>?
    @ObservationIgnored var woken = false
    /// A foreground batch is running; a thermal change re-checks the screen.
    @ObservationIgnored var reading = false
    /// The app left the front while the tune ran, so its graphics-chip test failed: tune again once back.
    @ObservationIgnored var tuneLeft = false
    /// The running tune is a Tune again (DEBUG), so it keeps the stored photo detail.
    @ObservationIgnored var tuningAgain = false

    /// Where mobile data was kept before it moved into Prefs.
    static let legacyMobileDataKey = "useMobileData"
    static let log = Logger(subsystem: "app.retriever", category: "app")

    init(services: AppServices) {
        self.services = services
        photos = services.photos.status
        setupInputs = services.retriever.setupNow
        // The pref is read once the snapshot arrives; until then, and for a download that starts first, the old key answers.
        useMobileData = UserDefaults.standard.bool(forKey: Self.legacyMobileDataKey)
        fixtureDownload = (.idle, 0)
        folders = Self.pickedFolders(services)
        let textOnly = services.retriever.textOnly
        // Known now, not at the first snapshot: Hello's title and download note read them on its first frame.
        self.textOnly = textOnly
        modelMissing = (services.retriever.modelMissing.value as? Bool) ?? !textOnly
        let ramGb = services.retriever.probe.ramGb
        observation = services.retriever.observeAll { @Sendable [weak self] snapshot in
            let snap = Snap(snapshot, textOnly: textOnly, ramGb: ramGb)
            Task { @MainActor in
                self?.apply(snap, starred: snapshot.starred, modelMissing: snapshot.modelMissing, suggestions: self?.suggestions ?? [])
                self?.applySetup(snapshot.setup)
            }
        }
        savedObservation = services.retriever.observeSavedSearches { @Sendable [weak self] phrases in
            Task { @MainActor in if let self, self.savedSearches != phrases { self.savedSearches = phrases } }
        }
        watchSetup(stage: setup?.stage)
        // Setup's inputs load with it; a first launch has nothing else that would.
        Task { try? await services.retriever.refreshSetUp() }
        readCelebrated = { (try? await services.retriever.celebrated().boolValue) ?? true }
        markCelebrated = { try? await services.retriever.markCelebrated() }
        migrateMobileData(services)
        services.lifecycle?.onLibraryChange = { [weak self] in self?.wake() }
        services.lifecycle?.keepsReading = { [weak self] in self?.continuing ?? false }
        tokens.append(
            NotificationCenter.default.addObserver(forName: IndexTask.ended, object: nil, queue: .main) { [weak self] note in
                let continued = (note.object as? String) == IndexTask.continuedId
                let session = note.userInfo?["session"] as? Int64
                MainActor.assumeIsolated {
                    guard let self else { return }
                    // An older task's end leaves a newer handoff continuing; the loop's own guards decide the rest.
                    if continued, session == self.continuedSession { self.continuedSession = 0 }
                    self.recoverProcessingRequest()
                    self.startLoop()
                    self.wake()
                }
            })
        for name in [
            ProcessInfo.thermalStateDidChangeNotification, Notification.Name.NSProcessInfoPowerStateDidChange,
            UIDevice.batteryLevelDidChangeNotification, UIDevice.batteryStateDidChangeNotification,
        ] {
            tokens.append(
                NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in
                    MainActor.assumeIsolated {
                        self?.keepScreenOn(self?.reading ?? false)
                        self?.recoverProcessingRequest()
                        self?.wake()
                    }
                })
        }
        watchDownload()
    }

    /// Fixture state; see init(fixture:).
    init(
        snap: Snap, photos: PHAuthorizationStatus, download: (ModelDownload.State, Double), tune: Tune, setup: SetupInputs, folders: [String],
        modelMissing: Bool, skipped: [SkippedFile]
    ) {
        services = nil
        self.snap = snap.settled
        progress = snap.progress
        setUp = snap.setUp == true
        textOnly = snap.textOnly
        self.photos = photos
        fixtureDownload = download
        self.tune = tune
        setupInputs = setup
        self.modelMissing = modelMissing
        skippedFiles = skipped
        self.folders = folders
        useMobileData = false
        screenKeptOn = false
    }

    /// Each property is assigned only when it differs, so a snapshot that changed nothing a screen shows redraws nothing.
    func apply(_ incoming: Snap, starred: Set<String>, modelMissing: Bool, suggestions: [String]) {
        if self.starred != starred { self.starred = starred }
        if self.modelMissing != modelMissing { self.modelMissing = modelMissing }
        if self.suggestions != suggestions { self.suggestions = suggestions }
        if !migratingMobileData, useMobileData != incoming.allowMobileData { useMobileData = incoming.allowMobileData }
        if progress != incoming.progress { progress = incoming.progress }
        let new = incoming.settled
        guard snap != new else { return }
        let becameSetUp = new.setUp == true && snap?.setUp != true
        // Files waiting or not decides the screen, so re-decide when that flips (the first counts included).
        let waitingChanged = (new.pending > 0) != ((snap?.pending ?? 0) > 0)
        // A request with no session: loaded after activation, or left when an earlier process's session was ended.
        let requestWaiting = new.prefs?.processingRequested == true && new.prefs?.started != true
        snap = new
        snapWrites += 1
        if !new.readProgress.unfinished, readingMessage == Self.handoffRefused { readingMessage = nil }
        if setUp != (new.setUp == true) { setUp = new.setUp == true }
        if textOnly != new.textOnly { textOnly = new.textOnly }
        if waitingChanged { keepScreenOn(reading) }
        considerCelebration(new)
        if requestWaiting { recoverProcessingRequest() }
        guard becameSetUp else { return }
        // Tuned in an earlier launch: say so rather than "starts after the download".
        if tune == .idle { tune = .done(new.backend.map { Copy.tuneSummary($0, imageMs: nil) } ?? "Tuned for this \(Copy.device)") }
        wake()
    }

    /// Core's setup inputs changed: run the step they ask for.
    func applySetup(_ inputs: SetupInputs?) {
        guard let inputs, inputs != setupInputs else { return }
        setupInputs = inputs
        watchSetup(stage: setup?.stage)
        advance()
    }

    /// Core's Home facts follow a rename or delete on their own (`watchHome`).
    func filesChanged() async {
        fileRevision += 1
    }

    func dismissStageNote() {
        Task { try? await services?.retriever.dismissStageNote() }
    }

    func dismissCaughtUp() {
        snap?.caughtUpDismissed = true
        Task { try? await services?.retriever.dismissCaughtUp() }
    }

    /// Saves the search, or removes it; the list answers at once and core's next delivery settles it.
    func setSaved(_ phrase: String, _ on: Bool) {
        let trimmed = phrase.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let services, !trimmed.isEmpty else { return }
        savedSearches.removeAll { $0 == trimmed }
        if on { savedSearches.insert(trimmed, at: 0) }
        Task {
            if on {
                try? await services.retriever.saveSearch(phrase: trimmed)
            } else {
                try? await services.retriever.removeSavedSearch(phrase: trimmed)
            }
        }
    }

    /// The starred files in Spotlight, so a search on the device finds them; none once nothing is starred.
    private func indexStarred() {
        guard let retriever = services?.retriever else { return }
        spotlightStarred?.cancel()
        let none = starred.isEmpty
        spotlightStarred = Task {
            try? await Task.sleep(for: .seconds(1))
            guard !Task.isCancelled else { return }
            let files = none ? [] : ((try? await retriever.starredFiles(limit: SpotlightIndex.maxItems, offset: 0)) ?? []).map(\.file)
            guard !Task.isCancelled else { return }
            SpotlightIndex.indexStarred(files)
        }
    }

    /// Asks core once per catch-up whether the first full read was celebrated; once it was (or is known to be), never again.
    private func considerCelebration(_ s: Snap) {
        guard s.isCaughtUp else {
            if caughtUpDue { caughtUpDue = false }
            return
        }
        guard !celebrated, !caughtUpDue, !checkingCelebration else { return }
        checkingCelebration = true
        Task {
            celebrated = await readCelebrated()
            checkingCelebration = false
            caughtUpDue = !celebrated && snap?.isCaughtUp == true
        }
    }

    /// The dog played CAUGHT_UP: never offer it again, in this launch or a later one.
    func celebrate() {
        guard caughtUpDue else { return }
        caughtUpDue = false
        celebrated = true
        Task { await markCelebrated() }
    }

}

/// What another screen asks Home's search to do.
enum SearchHandoff: Equatable {
    /// "Find similar" from the photo viewer.
    case similar(SourceFile)
    /// "Find similar" for a photo outside the index: its bytes, read while the file can still be reached.
    case photo(Data)
    /// Browse's "Search in this folder".
    case folder(String)
}

extension AppModel.Snap {
    init(_ s: RetrieverSnapshot, textOnly: Bool = false, ramGb: Double = 0) {
        self.textOnly = textOnly
        self.ramGb = ramGb
        let coverage = s.counts.progress
        setUp = s.setUp?.boolValue
        byKind = s.counts.byKind.mapValues { $0.intValue }
        for (key, n) in s.counts.byKindState where key.second == FileState.pending {
            if let kind = key.first { pendingByKind[kind] = n.intValue }
        }
        readByKind = s.counts.readByKind.mapValues { $0.intValue }
        caughtUpDismissed = s.prefs.caughtUpDismissed
        allowMobileData = s.prefs.allowMobileData
        rememberSearches = s.prefs.rememberSearches
        showOnThisDay = s.prefs.showOnThisDay
        recognizePeople = s.prefs.recognizePeople
        kinds = s.prefs.kinds
        indexed = Int(coverage.contentRead)
        pending = Int(coverage.scheduled)
        partlyRead = Int(coverage.partlyRead)
        rereads = Int(coverage.rereads)
        meaningWaiting = Int(coverage.meaningWaiting)
        meaningNameOnly = Int(coverage.meaningNameOnly)
        wordsWaiting = Int(coverage.wordsWaiting)
        nameOnly = Int(coverage.nameOnly)
        counted = coverage.counted
        notNow = coverage.notNow
        readingStatus = s.reading
        automaticReading = s.prefs.automaticReading
        waiting = Int(s.counts.waiting)
        trial = s.counts.trial
        skipped = Int(coverage.couldntRead)
        tailFiles = Int(coverage.laterPasses)
        running = s.state.running
        processed = Int(s.state.processed)
        failed = Int(s.state.failed)
        current = s.state.current
        reading = ReadingPreview(current: s.state.currentFile, recent: s.state.recentFiles, pauseReason: s.reading.pause)
        lastStop = s.state.lastStop
        lastError = s.state.lastError
        backend = s.state.backend
        paused = s.prefs.paused
        excludedFolders = s.prefs.excludedFolders
        downloadBytes = s.requiredBuild.sizeBytes
        accessChosen = s.setup?.withAccess(given: true).libraryChosen ?? false
        prefs = s.prefs
    }
}
