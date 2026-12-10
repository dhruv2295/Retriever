/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

// The visible/busy gating pattern is adapted from google-ai-edge/gallery Android/src/app/src/main/java/com/google/ai/edge/gallery/customtasks/smartalbum/SmartAlbumIndexingCoordinator.kt (Apache-2.0). Modified for Retriever: the visible and busy flags gate a shared single-flight index batch, its charging policy and the model while a search runs; model selection, fallback, search and browse are added around them.

package app.retriever.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

data class IndexState(
    val running: Boolean = false,
    val processed: Int = 0,
    val failed: Int = 0,
    val pendingAtStart: Long = 0,
    val current: String? = null,
    /**
     * The file in extraction/embedding now, kept between two files of a batch and cleared whenever reading stops: null
     * while running is only the batch's start, before its first file ("Getting started…").
     */
    val currentFile: SourceFile? = null,
    /** Successful reads, newest first, at most 24; on restart, reversed plan order intersected with INDEXED. */
    val recentFiles: List<SourceFile> = emptyList(),
    val lastStop: StopReason? = null,
    val lastError: String? = null,
    val build: ModelBuild? = null,
    val backend: Backend? = null,
    /** Part of the model running elsewhere than [backend], e.g. the vision encoder on CPU. */
    val detail: String? = null,
    /** While a batch looks for faces, how far it has got: files wait meanwhile, so their count stands still. */
    val faces: FacesProgress? = null,
    /** People's model when the last faces pass found it missing ([FaceReader.ready]); null once it is there. */
    val people: PeopleModel? = null,
    /** A batch waits for the text and label readers still downloading ([Extractor.ready]). */
    val readersMissing: Boolean = false,
)

/**
 * Home's facts besides the counts (read by name only is [ReadingProgress.nameOnly]): the newest pictures, screenshots
 * and documents, starred files, folders, large files, and More on your phone by kind ([kindTotals]: every file Retriever
 * can access, OTHER included, kinds with none absent) and by folder ([folderTotals]: each folder alone, most files
 * first). Never OTHER files in the lists: app databases and dumps are not something to show.
 */
data class HomeFacts(
    val newMedia: List<SourceFile>,
    val newShots: List<SourceFile>,
    val newDocs: List<SourceFile>,
    val starred: List<SourceFile>,
    val starredCount: Long,
    val folders: Long,
    val largeCount: Long,
    val largeBytes: Long,
    /** Files that share a size with another, so could be copies; Home's Find duplicate files shows only when some do. */
    val possibleCopies: Long = 0,
    val kindTotals: Map<Kind, FileTotals> = emptyMap(),
    val folderTotals: List<FolderTotals> = emptyList(),
) {
    /** Home's "Recently added": the three newest lists as one, newest first (taken, else modified), no new query. */
    val recentlyAdded: List<SourceFile> = (newMedia + newShots + newDocs).sortedByDescending { it.takenAt ?: it.modifiedAt }

    /**
     * Home's Browse, in its fixed order: each kind's name and count, no sizes (those are Settings → Storage); PDFs count
     * under Documents, and a kind with no files is left out. Folders is the app's own last tile ([folders]).
     */
    val browse: List<BrowseKind> = listOf(listOf(Kind.PHOTO), listOf(Kind.VIDEO), listOf(Kind.SCREENSHOT), listOf(Kind.DOC, Kind.PDF), listOf(Kind.AUDIO))
        .mapNotNull { kinds ->
            kinds.sumOf { kindTotals[it]?.files ?: 0L }.takeIf { it > 0 }?.let { BrowseKind(Words.kindLabelPlural(kinds.first()), kinds, it) }
        }
}

/** One Browse tile on Home: its name, the kinds it opens, and how many files. */
data class BrowseKind(val title: String, val kinds: List<Kind>, val files: Long)

/** A group of files: how many, the sum of the sizes known, and how many have no known size (iOS Photos). */
data class FileTotals(val files: Long, val knownBytes: Long, val unknownSizes: Long)

data class FolderTotals(val path: String, val totals: FileTotals)

/** The photos and videos taken on one calendar day in [year], with a photo for the cover when there is one. */
data class YearMemory(val year: Int, val photos: Long, val videos: Long, val cover: SourceFile)

/** One piece of a file's text, in reading order, for the in-app reader. */
data class ChunkText(val ordinal: Int, val locator: String, val text: String)

/** What a phone with too little memory for the model reads inside: the words in screenshots, PDFs and documents. */
val textOnlyKinds: Set<Kind> = setOf(Kind.PHOTO, Kind.SCREENSHOT, Kind.PDF, Kind.DOC)

/**
 * When the platform should run the next [Retriever.indexBatch]: in 10 s, after a thermal rest, on power, when idle,
 * after a failed batch ([RETRY]: both platforms rest as for heat), or not until something changes.
 */
enum class NextRun { SOON, AFTER_COOLDOWN, WHEN_CHARGING, WHEN_IDLE, RETRY, DONE }

/** The app's one entry point. The constructor touches neither the database nor the model. */
class Retriever(
    private val store: Store,
    source: FileSource,
    private val extractor: Extractor,
    private val factory: EmbedderFactory,
    private val monitor: DeviceMonitor,
    private val hasher: ContentHasher,
    val probe: DeviceProbe,
    private val modelReady: (ModelBuild) -> Boolean,
    private val platformReady: () -> Boolean,
    private val log: (String, Throwable?) -> Unit,
    private val now: () -> Long,
    /**
     * The local zone's offset from UTC at an instant (epoch ms), so "yesterday" means the person's yesterday and "March"
     * ends at its own midnight across a daylight-saving change. No default: a platform must pass it.
     */
    private val zoneOffsetMs: (Long) -> Long,
    private val dispatchers: CoreDispatchers = CoreDispatchers(),
    /**
     * The process before this one died of a native crash or a signal. Only then does a model open it left unfinished
     * count against the NPU build or the GPU. The default blames every unfinished open.
     */
    lastExitCrashed: () -> Boolean = { true },
    private val frames: FrameSource? = null,
    /** The device's own names in shared sentences; iOS passes its words. */
    private val words: DeviceWords = DeviceWords.ANDROID,
    /** Up to this many files waiting are read at once, on battery and in use ([ReadingPolicy.FEW_WAITING]); tests of the charger rule pass 0. */
    private val fewWaitingLimit: Int = ReadingPolicy.FEW_WAITING,
    /** People's face finder; null where the platform has none, and People stays off. */
    private val faceReader: FaceReader? = null,
    /** An installed app's own name for its package ("com.whatsapp" → "WhatsApp"), naming its media folder; null when unknown. */
    private val appLabel: (String) -> String? = { null },
) {
    private val variant = ModelBuilds.variantFor(probe)

    /** Too little memory for the model: file names and text are indexed for keyword search, nothing is embedded. */
    val textOnly: Boolean = Tiers.textOnly(probe.ramGb)

    /** What text-only mode reads with: no model, no video frames, no audio. */
    private val textOnlyProfile = DeviceProfile(Tier.LIGHT, variant, Backend.CPU, 70, 0, false, false)
    private val sync = LibrarySync(store, source, now)

    private val _requiredBuild = MutableStateFlow(ModelBuilds.buildFor(variant, probe, emptySet()))

    /** The one file platforms download. Settled by [refreshSetUp], which reads past NPU failures. */
    val requiredBuild: StateFlow<ModelBuild> = _requiredBuild.asStateFlow()

    private val _state = MutableStateFlow(IndexState())
    val state: StateFlow<IndexState> = _state.asStateFlow()

    private val _setUp = MutableStateFlow<Boolean?>(null)
    val setUp: StateFlow<Boolean?> = _setUp.asStateFlow()

    private val _prefs = MutableStateFlow(Prefs())
    val prefs: StateFlow<Prefs> = _prefs.asStateFlow()

    private val _modelMissing = MutableStateFlow(!textOnly)
    private val _modelPresent = MutableStateFlow(false)

    /** Downloaded bytes are present; tuning/opening is a separate concern. Refreshed by refreshSetUp and each batch. */
    val modelPresent: StateFlow<Boolean> = _modelPresent.asStateFlow()
    val modelDownloadBytes: Long get() = requiredBuild.value.sizeBytes

    /** Set up, but the model file is gone (freed, or a fallback build not downloaded yet): names and words search only. */
    val modelMissing: StateFlow<Boolean> = _modelMissing.asStateFlow()

    private val _starred = MutableStateFlow<Set<String>>(emptySet())

    /** Starred URIs, so a row's star is one lookup. */
    val starred: StateFlow<Set<String>> = _starred.asStateFlow()

    /** The first run's planned ids while only they are read (scope SAMPLE); null reads everything. Mirrors Store meta. */
    private val sampleIds = MutableStateFlow<List<Long>?>(null)

    private fun loadScope(): List<Long>? = exclusive {
        store.sampleIds().also {
            sampleIds.value = it
            _setup.value = readSetup()
        }
    }

    /** The planned ids while only they are read, for a search scoped to them ([search]'s `scope`); null once everything is read. */
    val scopeIds: StateFlow<List<Long>?> = sampleIds.asStateFlow()

    private val _setup = MutableStateFlow<SetupInputs?>(null)

    /** Setup's persisted inputs, null until [refreshSetUp] loads them; the platform adds [SetupInputs.withAccess]. */
    val setup: StateFlow<SetupInputs?> = _setup.asStateFlow()

    /**
     * Reads and publishes as one step: the launch's reload and an answer run at once, and a read taken before the answer
     * was written must not land after it (it sent iOS back to the welcome, which then marked access chosen over CHOOSING).
     */
    private fun loadSetup(): SetupInputs = exclusive { readSetup().also { _setup.value = it } }

    private fun readSetup(): SetupInputs {
        val stored = store.meta(SETUP_MARK_KEY)
        val saved = SetupMark.saved(stored)
        // Set up before this setup existed: past access and done with setup, a sample still running included. A text-only
        // phone never tunes, and from before setupStarted it shows only as saved prefs.
        val legacy = stored == null && (store.prefs().setupStarted || store.profile() != null || (textOnly && store.hasPrefs()))
        val scope = store.meta(TASTE_SCOPE_KEY)
        return SetupInputs(
            mark = if (legacy) SetupMark.ACCESS_CHOSEN else saved ?: SetupMark.NONE,
            skipped = legacy || store.flag(SETUP_SKIPPED_KEY),
            // No scope yet reads as ALL elsewhere; here it is a plan still to make, unless setup predates plans.
            decided = store.flag(TASTE_DECIDED_KEY) || (scope == Scope.ALL.name && store.meta(SETUP_SESSION_KEY) == null) || (scope == null && legacy),
            planned = store.tasteIds().size,
        )
    }

    /** The person's answer on a setup screen: Get started (GREETED), the access screen's Continue, or Back to Hello (NONE). */
    @Throws(Throwable::class)
    suspend fun setSetupMark(mark: SetupMark): SetupInputs = io {
        store.setMeta(SETUP_MARK_KEY, mark.name)
        loadSetup()
    }

    /**
     * The first search's Continue ends navigation and shows Home's card. A held setup demo keeps its order until
     * its first reads finish; Continue never launches or replaces its reader.
     */
    @Throws(Throwable::class)
    suspend fun finishSetup() {
        updatePrefs { it.copy(homeIntroDue = true) }
        if (setupDemoHeld()) {
            io { store.setFlag(TASTE_DECIDED_KEY) }
        } else {
            commitScope()
        }
        io { loadSetup() }
    }

    /** Home's one-time card: Got it. */
    @Throws(Throwable::class)
    suspend fun dismissHomeIntro() = updatePrefs { it.copy(homeIntroDue = false) }

    /** Not now on Home's offer to search more (all files on Android, a Files folder on iOS). */
    @Throws(Throwable::class)
    suspend fun dismissWidenAccessOffer() = updatePrefs { it.copy(widenAccessOfferDismissed = true) }

    /** Showing drops a pending model release; reading still honors the saved schedule. */
    @Volatile
    var uiVisible: Boolean = false
        set(v) {
            field = v
            if (v) releaseWanted = false
        }

    /** A hidden-idle release was asked for and hasn't happened yet: a batch or search held the model. */
    @Volatile
    private var releaseWanted = false

    private val uiBusy = MutableStateFlow(false)
    private val searching = MutableStateFlow(0)

    @Volatile
    private var changedSinceSync = false

    @Volatile
    private var batchJob: Job? = null

    /**
     * The pace of the configuration in use ([speedKey]), outliving batches and launches. Read from the store on first use,
     * so the constructor stays off the database.
     */
    private val speedBook by lazy { MutableStateFlow(SpeedBook.decode(store.meta(SPEED_KEY))).also { savedBook = it.value } }
    private var savedBook: SpeedBook? = null
    private var speedKey = SPEED_KEY
    private var bookSavedAt = 0L

    private val sessionCommands = Mutex()
    private val indexLock = Mutex()
    private var batchSoon = false // guarded by indexLock, including the gap before a SOON follow-up

    /** Outlives any one embedder, so a reopen keeps the loaded vector table; [trimMemory] drops it. Read and set under [model]'s lock. */
    private var engine: SearchEngine? = null

    /** The one embedder for indexing and search. Lock order: [indexLock] first, then its lock. */
    private val model = ModelHost(
        store, factory, textOnly, requiredBuild, modelReady, log, dispatchers,
        reload = ::reload,
        onOpened = { e, build ->
            engine?.embedder = e
            _state.update { it.copy(build = build, backend = e.backend, detail = e.detail) }
        },
        onClosed = { engine?.embedder = NoModel },
        lastExitCrashed = lastExitCrashed,
        visible = { onScreen },
    )

    /**
     * For the model's open off a search's path: it outlives the search that started it. A failure no launch caught is
     * logged: uncaught, it would end the process.
     */
    private val background = CoroutineScope(SupervisorJob() + dispatchers.default + CoroutineExceptionHandler { _, e -> log("Background work failed", e) })

    @Volatile
    private var opening: Job? = null

    @Throws(Throwable::class)
    suspend fun refreshSetUp() = withContext(dispatchers.io) {
        reload()
        _starred.value = store.starredUris()
    }

    private fun reload() {
        reconcileRecentFiles()
        loadPrefs()
        val ids = loadScope()
        if (_state.value.recentFiles.isEmpty() && ids != null) {
            val indexed = store.indexedIn(ids)
            _state.update { it.copy(recentFiles = ids.asReversed().mapNotNull(indexed::get).take(RECENT_FILES)) }
        }
        _requiredBuild.value = ModelBuilds.installedOrSelected(probe, store.profile(), store.signature(), model.npuFailed(), modelReady)
        // Tune writes the profile with the model present, so it marks a finished setup; losing the file later keeps it.
        val tuned = store.profile() != null
        _modelPresent.value = modelReady(_requiredBuild.value)
        _modelMissing.value = !textOnly && !_modelPresent.value
        _setUp.value = platformReady() && (textOnly || tuned)
    }

    /** Reading adds no meaning until the tune: an untuned open could pick other vision tokens and redo every vector. */
    private fun noModel() = textOnly || _setUp.value != true || !modelReady(requiredBuild.value)

    /** A launch refresh must not publish preferences older than a concurrent Start or Pause. */
    private fun loadPrefs() = exclusive { store.prefs().also { _prefs.value = it } }

    fun setUiBusy(busy: Boolean) {
        uiBusy.value = busy
    }

    /** Files changed (a MediaStore or PhotoKit notification): the running batch syncs again when it ends. */
    fun notifyChanged() {
        changedSinceSync = true
    }

    /** No included source is permitted. Keep preferences and stars, but drop inaccessible file revisions. */
    @Throws(Throwable::class)
    suspend fun clearUnavailableLibrary() {
        // Callers decide before a wait (the worker's model download and tune, this lock): access given meanwhile keeps the
        // library a scan just listed.
        if (platformReady()) return
        cancelBatch()
        indexLock.withLock {
            if (platformReady()) return@withLock
            io {
                sync.clear()
                reconcileRecentFiles()
                _starred.value = store.starredUris()
                libraryChanged()
            }
        }
    }

    /** Stops the running batch within one file; that [indexBatch] returns [NextRun.SOON]. */
    fun cancelBatch() {
        batchJob?.cancel()
    }

    @Throws(Throwable::class)
    suspend fun pause() = sessionCommands.withLock {
        updatePrefs { endSession(it).copy(paused = true, processingRequested = false) }
        if (_state.value.currentFile != null) cancelBatch()
    }

    @Throws(Throwable::class)
    suspend fun resume() = updatePrefs { it.copy(paused = false) }

    /** Ends the current platform hold without pausing; automatic reading returns to its saved schedule. */
    @Throws(Throwable::class)
    suspend fun endReadNowSession() = sessionCommands.withLock { updatePrefs { endSession(it) } }

    /** Identity of the explicit run, persisted so a cold continued-task launch can verify its owner; zero when none runs. */
    val readNowSession: Long get() = if (store.prefs().started) store.meta(SESSION_GENERATION_KEY)?.toLongOrNull() ?: 0 else 0

    /**
     * The identity is checked inside the transaction, after switching dispatchers; stale async cleanup is harmless. Native
     * read cancellation runs under the same ownership lock, before any successor can start.
     */
    @Throws(Throwable::class)
    suspend fun endReadNowSession(expectedSession: Long, cancelReads: () -> Unit = {}): Boolean = sessionCommands.withLock {
        var ended = false
        updatePrefs {
            if (expectedSession != 0L && readNowSession == expectedSession) {
                ended = true
                endSession(it)
            } else {
                it
            }
        }
        if (ended) {
            cancelBatch()
            cancelReads()
        }
        ended
    }

    @Throws(Throwable::class)
    suspend fun cancelSessionBatch(expectedSession: Long) = sessionCommands.withLock {
        if (readNowSession == expectedSession) cancelBatch()
    }

    /** An ordinary system task must not cancel a newer human-owned run. */
    @Throws(Throwable::class)
    suspend fun cancelAutomaticBatch(cancelReads: () -> Unit = {}) = sessionCommands.withLock {
        if (readNowSession == 0L) {
            cancelBatch()
            cancelReads()
        }
    }

    @Throws(Throwable::class)
    suspend fun updatePrefs(t: (Prefs) -> Prefs) {
        withContext(dispatchers.io) {
            // "Stop searching" acts here, paused or not: every platform's switch lands in this one place.
            var before = Prefs()
            val new = store.updatePrefs { old ->
                before = old
                t(old).also {
                    if (old.rememberSearches && !it.rememberSearches) store.clearRecentQueries()
                    if (old.recognizePeople && !it.recognizePeople) store.forgetAllFaces()
                    (old.kinds - it.kinds).takeIf { k -> k.isNotEmpty() }?.let(store::deleteChunksOfKinds)
                    (it.kinds - old.kinds).takeIf { k -> k.isNotEmpty() }?.let(store::requeue)
                }
            }
            loadPrefs()
            if (before.recognizePeople != new.recognizePeople) peopleChanged()
            // Its model starts downloading now, not when the faces pass first runs, which waits for every file.
            if (!before.recognizePeople && new.recognizePeople) faceReader?.let { r -> background.launch { r.ready(new.allowMobileData) } }
            // Files of a switched-off kind pass by unread in milliseconds: that pace would under-read them once back on.
            (new.kinds - before.kinds).takeIf { it.isNotEmpty() }?.let { k -> speedBook.update { it.copy(paces = it.paces - k) } }
            // Stars of dropped files stay, hidden until the folder is put back.
            if (!before.excludedFolders.containsAll(new.excludedFolders) && sync.dropExcluded(new) > 0) {
                _starred.value = store.starredUris()
                reconcileRecentFiles()
                libraryChanged()
            }
            if (new.paused) releaseIfIdle()
        }
    }

    /**
     * [read] of the latest [changes], once per burst of them (conflated) and once for all collectors (shared), only while
     * something collects: a screen that is gone costs nothing, and ten screens cost one. A new collector first gets a
     * fresh [read] of [current], never a value from before its subscription. No failure reaches a collector (on iOS an
     * uncaught one ends the process): one in the shared read is logged and read again after a pause that doubles, so a
     * passing disk error doesn't freeze every screen; a good read starts the pauses over. [WATCH_RETRIES] failures in a
     * row end the sharing, as a failure that always recurs would otherwise run and log forever. A failed first read is
     * logged and skipped, and the collector waits for the next change. Blocking reads, so on [CoreDispatchers.io].
     */
    private fun <K, T> watched(changes: Flow<K>, current: () -> K, read: (K) -> T): Flow<T> {
        val shared = flow {
            // In a row, for this sharing only: retryWhen's attempt never goes back down.
            var failures = 0
            emitAll(
                changes.conflate().map { read(it) }.onEach { failures = 0 }
                    .retryWhen { e, _ ->
                        log("A watched read failed", e)
                        (failures < WATCH_RETRIES).also { if (it) delay(1_000L shl failures++) }
                    },
            )
        }
            // The last failure, logged above, ends the sharing here: it never reaches a collector.
            .catch { }
            .flowOn(dispatchers.io)
            .shareIn(background, SharingStarted.WhileSubscribed())
        return shared.onSubscription {
            runCatching { read(current()) }.onSuccess { emit(it) }.onFailure { log("A watched read failed", it) }
        }.distinctUntilChanged().flowOn(dispatchers.io)
    }

    /** Meaning work waits for the model and its tune, as reading does. */
    private fun countsKey(missing: Boolean, setUp: Boolean?, ids: List<Long>?, p: Prefs) =
        Triple(ids, !textOnly && !missing && setUp == true, p.kinds intersect readableKinds)

    private fun countsOf(key: Triple<List<Long>?, Boolean, Set<Kind>>) = store.countsNow(key.first, includeTails = key.second, kinds = key.third)

    private fun countsKeyNow() = countsKey(modelMissing.value, setUp.value, sampleIds.value, prefs.value)

    private val sharedCounts: Flow<Store.Counts> by lazy {
        // [library] too: a full scan's end (ReadingProgress.counted) is a meta write, which countChanges never sees.
        val changes = merge(store.countChanges(), library.drop(1).map { })
        watched(combine(changes, modelMissing, setUp, sampleIds, prefs) { _, m, s, ids, p -> countsKey(m, s, ids, p) }, ::countsKeyNow, ::countsOf)
    }

    /** Counts always describe usable content, including saved text when the model is absent. Shared; see [watched]. */
    fun counts(): Flow<Store.Counts> = sharedCounts

    @Volatile
    private var lowBattery = false

    private fun batteryIsLow(device: DeviceState): Boolean {
        lowBattery = !device.charging && (
            device.batteryPct in 0..ReadingPolicy.LOW_BATTERY ||
                (lowBattery && device.batteryPct in 0..ReadingPolicy.BATTERY_RECOVERED)
            )
        return lowBattery
    }

    /** The demo runs in front: planned, and [SetupInputs.demoRunning]. */
    private fun sampleSession(): Boolean = store.sampleIds() != null && (
        SetupInputs(
            mark = SetupMark.saved(store.meta(SETUP_MARK_KEY)) ?: SetupMark.NONE,
            skipped = store.flag(SETUP_SKIPPED_KEY),
            decided = store.flag(TASTE_DECIDED_KEY),
        ).demoRunning || store.meta(SETUP_SESSION_KEY) != null
        )

    /**
     * Why content can't be read now, or null when it can. Called between chunks, by the subscribed UI, and by a platform deciding
     * whether a run is worth a foreground service; safety stops never renew a session.
     */
    fun readingBlocker(): StopReason? {
        val device = monitor.state()
        val low = batteryIsLow(device)
        val p = store.prefs()
        val sample = sampleSession()
        // Setup's files take the tune's rule: its fifty-percent floor, whatever the schedule.
        val setup = !sample && setupDescribing()
        return ReadingPolicy.blocker(p, device, sample || setup, low, setup || fewWaiting())
    }

    /**
     * Setup's own files ([tasteIds]) still waiting for search by description once the model is ready. Home's card says it
     * comes when setup finishes, but a session that ended while the model downloaded left them to the charger rule. Every
     * batch then reads them alone ([runBatch]), or this rule would read the whole library; later parts wait for the charger.
     */
    private fun setupDescribing(): Boolean = !noModel() && store.tasteIds().let { it.isNotEmpty() && store.describeWaitingIn(it) > 0 }

    /**
     * Something is on the screen: Retriever, or another app while files are processed. A GPU that stalls rendering
     * ([DeviceProfile.gpuStallsRendering]) then gives way to the CPU, so the phone in use never stutters. Not while
     * Retriever sits untouched on a charger ([idleInFront]): the next file then reads on the GPU, and the first input
     * turns it back. Each turn ends the batch and reopens the model (3-9 s), so it happens once per idle spell, not per touch.
     */
    private val onScreen: Boolean get() = (uiVisible || monitor.state().screenOn) && !idle

    private val idle: Boolean get() = idleInFront(uiVisible, monitor.state().pluggedIn, lastInputMs, now())

    /** When the platform last saw input on Retriever's screens, or null when it doesn't report it ([inputSeen]). */
    @Volatile
    private var lastInputMs: Long? = null

    /** A touch or key on Retriever, or Retriever coming to the front: it is in use again. Android only; iOS never calls it. */
    fun inputSeen() {
        lastInputMs = now()
    }

    /**
     * Between 1 and [fewWaitingLimit] files left to read. With none, only later parts can be left, and they keep the charger
     * rule. A bounded count, so it is cheap before every chunk and never stale after a sync adds files.
     */
    private fun fewWaiting(): Boolean = store.pendingUpTo(readInside(), fewWaitingLimit + 1L) in 1..fewWaitingLimit

    /**
     * What the status line reads from the device and the clock once a second. [language]: a language change while nothing
     * else moves still redraws the line in the new words.
     */
    private data class Tick(val blocker: StopReason?, val pluggedIn: Boolean, val battery: Int, val adaptive: Boolean, val language: Language = Words.language)

    private data class StatusKey(val counts: Store.Counts, val prefs: Prefs, val state: IndexState, val tick: Tick)

    private fun tick(): Tick = monitor.state().let { Tick(readingBlocker(), it.pluggedIn, it.batteryPct, onScreen) }

    /** Each conflated count change is one decision, so the line's "N of M files processed" moves as files finish. */
    private val sharedStatus: Flow<ReadingStatus> by lazy {
        val ticks = flow {
            while (true) {
                emit(tick())
                delay(1_000.milliseconds)
            }
        }.flowOn(dispatchers.io).distinctUntilChanged()
        watched(
            combine(sharedCounts, prefs, state, ticks, ::StatusKey),
            { StatusKey(countsOf(countsKeyNow()), prefs.value, state.value, tick()) },
        ) { (counts, p, state) ->
            // Fresh, not the key's tick: that can be a second old, and Start or Resume shows at once.
            val t = tick()
            // No device check sees a full disk: the batch that stopped for it says so until the next one runs.
            val diskFull = state.lastStop?.takeIf { it == StopReason.DISK_FULL && !state.running }
            // Every file processed, or a faces pass under way (a one-row read): photos may still wait for faces, counted only
            // then, never per file read.
            val facesOn = faceReader != null && p.recognizePeople && Kind.PHOTO in p.kinds
            val facesStarted = facesOn && store.facesRunning()
            val facesWaiting = if (facesOn && (counts.progress.waiting == 0L || facesStarted)) {
                store.facesProgress().takeIf { it.pending > 0 }
            } else {
                null
            }
            ReadingPolicy.decide(
                counts.progress,
                if (p.paused) StopReason.PAUSED else t.blocker ?: diskFull,
                state.running,
                state.currentFile != null,
                words,
                p.started,
                t.pluggedIn,
                state.faces,
                facesWaiting,
                state.people,
                state.readersMissing,
                battery = t.battery,
                requested = p.processingRequested,
                // Processing has run beyond the demo's files, so a stop offers Resume.
                processingStarted = p.processingRequested || store.meta(SESSION_START_KEY) != null ||
                    counts.progress.contentRead > store.tasteIds().size,
                adaptive = t.adaptive,
                facesStarted = facesStarted,
                peopleOn = facesOn,
                textOnly = textOnly,
                photosExcluded = Kind.PHOTO !in p.kinds,
            ).let { withStagesDone(it, p) }
        }
    }

    /** Records the stages that finished ([Journey.remembered]) in the same transaction that reads them. */
    private fun withStagesDone(status: ReadingStatus, p: Prefs): ReadingStatus {
        val journey = status.journey ?: return status
        val offered = faceReader != null && Kind.PHOTO in p.kinds
        val (shown, changed) = journey.remembered(p, offered)
        if (changed != null) {
            store.updatePrefs { old -> journey.remembered(old, offered).second ?: old }
            loadPrefs()
        }
        return status.copy(journey = shown)
    }

    /** Home's Got it on a stage's note. */
    @Throws(Throwable::class)
    suspend fun dismissStageNote() = updatePrefs { it.copy(stageNote = null) }

    /** Shared over [counts], like it: its once-a-second blocker check runs once however many screens watch. */
    fun readingStatus(): Flow<ReadingStatus> = sharedStatus

    private fun startSession(prefs: Prefs): Prefs {
        store.setMeta(SESSION_START_KEY, store.lastChunkId().toString())
        store.setMeta(SESSION_READ_KEY, "0")
        val generation = (store.meta(SESSION_GENERATION_KEY)?.toLongOrNull() ?: 0L) + 1
        store.setMeta(SESSION_GENERATION_KEY, generation.toString())
        return prefs.copy(paused = false, started = true, processingRequested = true)
    }

    private fun endSession(prefs: Prefs): Prefs {
        if (prefs.started) store.setMeta(SESSION_READ_KEY, store.sessionReadCount(prefs.kinds intersect readableKinds).toString())
        return prefs.copy(started = false)
    }

    /** A Start/Resume checks the explicit fifty-percent floor, independent of the saved automatic schedule. */
    fun explicitProcessingBlocker(): StopReason? =
        ReadingPolicy.resourceBlocker(prefs.value.copy(paused = false), monitor.state(), floor = ReadingPolicy.RESUMED_BATTERY_FLOOR)

    val processingRequestGeneration: Long get() = if (store.prefs().processingRequested) {
        store.meta(SESSION_GENERATION_KEY)?.toLongOrNull() ?: 0L
    } else {
        0L
    }

    /** Remembers a blocked human request without starting content processing or disturbing an existing host. */
    @Throws(Throwable::class)
    suspend fun requestProcessing(setup: Boolean): Long = sessionCommands.withLock {
        updatePrefs(::requestedPrefs)
        if (setup) prepareSetupSession()
        processingRequestGeneration
    }

    private fun requestedPrefs(prefs: Prefs): Prefs {
        if (!prefs.processingRequested || store.meta(SESSION_GENERATION_KEY) == null) {
            val generation = (store.meta(SESSION_GENERATION_KEY)?.toLongOrNull() ?: 0L) + 1
            store.setMeta(SESSION_GENERATION_KEY, generation.toString())
        }
        return prefs.copy(processingRequested = true, paused = false)
    }

    /** Completion can clear only the request whose work was checked; a later tap is never consumed. */
    @Throws(Throwable::class)
    suspend fun finishProcessingRequest(expectedGeneration: Long): Boolean = sessionCommands.withLock {
        var finished = false
        updatePrefs { prefs ->
            if (expectedGeneration != 0L && prefs.processingRequested && processingRequestGeneration == expectedGeneration &&
                store.meta(LAST_FULL_SCAN_KEY) != null &&
                !hasWorkNow() &&
                !(faceReader != null && prefs.recognizePeople && Kind.PHOTO in prefs.kinds && store.facesProgress().pending > 0)
            ) {
                finished = true
                endSession(prefs).copy(processingRequested = false)
            } else {
                prefs
            }
        }
        finished
    }

    /**
     * Starts an explicit run, lifting a pause without changing the saved automatic schedule. [setup]: access Continue, whose
     * first reads remain the demo even if the person leaves it. Zero while resources require waiting, with the request kept.
     */
    @Throws(Throwable::class)
    suspend fun startProcessing(setup: Boolean): Long = sessionCommands.withLock {
        val demoHeld = setupDemoHeld()
        var started = false
        updatePrefs {
            if (explicitProcessingBlocker() != null) requestedPrefs(it) else startSession(it).also { started = true }
        }
        if (started) cancelBatch()
        when {
            setup -> prepareSetupSession()
            !started -> Unit
            demoHeld -> io { store.setMeta(SETUP_SESSION_KEY, readNowSession.toString()) }
            else -> commitScope()
        }
        if (started) readNowSession else 0L
    }

    private fun setupDemoHeld() = store.meta(SETUP_SESSION_KEY) != null && store.sampleIds() != null

    private suspend fun prepareSetupSession() {
        io {
            if (SetupMark.saved(store.meta(SETUP_MARK_KEY)) == SetupMark.GREETED && store.tasteIds().isEmpty()) {
                store.deleteMeta(TASTE_DECIDED_KEY)
                store.deleteMeta(TASTE_SCOPE_KEY)
            }
            store.setMeta(SETUP_SESSION_KEY, readNowSession.toString())
        }
        setSetupMark(SetupMark.ACCESS_CHOSEN)
        planOrCommit()
    }

    /** Only the owning held run can advance past the demo, and only after all its first reads finish. */
    @Throws(Throwable::class)
    suspend fun completeSetupSample(expectedSession: Long): Boolean = sessionCommands.withLock {
        io {
            val owns = readNowSession == expectedSession && store.meta(SETUP_SESSION_KEY) != null &&
                (expectedSession == 0L || (store.prefs().started && store.meta(SETUP_SESSION_KEY)?.toLongOrNull() == expectedSession))
            if (!owns || store.prefs().paused || store.sampleIds() == null ||
                store.pendingIn(store.tasteIds()).isNotEmpty()
            ) {
                false
            } else {
                store.setMeta(TASTE_SCOPE_KEY, Scope.ALL.name)
                loadScope()
                changedSinceSync = true
                true
            }
        }
    }

    @Throws(Throwable::class)
    suspend fun setReadingSchedule(schedule: ReadingSchedule) {
        updatePrefs { it.withSchedule(schedule) }
        if (schedule != ReadingSchedule.MANUAL && !setupDemoHeld()) commitScope()
        changedSinceSync = true
    }

    /** Home card's Notify me: one notice once everything is searchable. */
    @Throws(Throwable::class)
    suspend fun requestCaughtUpNotice() = updatePrefs { it.copy(notifyWhenCaughtUp = true) }

    /**
     * True once, when the notice was asked for and every file is processed, including search by description where the
     * phone has it (a model still on its way is not "everything"). The platform posts [Words.CAUGHT_UP_NOTICE_TITLE].
     */
    @Throws(Throwable::class)
    suspend fun claimCaughtUpNotice(): Boolean = io {
        store.inTransaction {
            val done = store.tasteScope() == Scope.ALL && store.pendingByKind().values.sum() == 0L &&
                (textOnly || (!noModel() && store.tailChunkCount() == 0L))
            if (!store.prefs().notifyWhenCaughtUp || store.flag(CAUGHT_UP_NOTIFIED_KEY) || !done) {
                false
            } else {
                store.setFlag(CAUGHT_UP_NOTIFIED_KEY)
                true
            }
        }
    }

    /** Claim only when the platform can post; survives process death and worker handoffs. */
    @Throws(Throwable::class)
    suspend fun claimSampleNotification(): Boolean = io {
        store.inTransaction {
            if (!sampleSession() || store.flag("sample_notified") ||
                store.indexedIn(store.tasteIds()).isEmpty()
            ) {
                false
            } else {
                // Seen on screen counts as told: a later hidden batch must not announce a sample already tried.
                store.setFlag("sample_notified")
                !uiVisible
            }
        }
    }

    /** The files among [fileIds] that search can't reach in full; files read whole are left out. */
    @Throws(Throwable::class)
    suspend fun readExtents(fileIds: List<Long>): Map<Long, ReadExtent> = io {
        store.readExtents(fileIds).mapNotNull { (id, extent) -> visibleExtent(extent)?.let { id to it } }.toMap()
    }

    /**
     * [deepen] false reads pending files only, so a batch with none left ends DONE instead of embedding long files'
     * later parts. [waitForLock]: wait for a running batch (being cancelled) however long it takes. Otherwise a batch still
     * unwinding gets [LOCK_WAIT]: a run that replaced a cancelled one found its lock held, ended DONE, and nothing came after
     * (a Pixel 8 Pro read nothing until the 6-hour run). A batch still running after that keeps the work. [onLocked] runs
     * once the lock is taken, so a platform's wake lock covers the batch and not the wait.
     */
    @Throws(Throwable::class)
    suspend fun indexBatch(
        budget: Duration,
        deepen: Boolean = true,
        waitForLock: Boolean = false,
        expectedSession: Long? = null,
        onLocked: () -> Unit = {},
    ): NextRun {
        if (waitForLock) {
            indexLock.lock()
        } else if (withTimeoutOrNull(LOCK_WAIT) { indexLock.lock() } == null) {
            log("Batch skipped: another batch held the index for ${LOCK_WAIT.inWholeSeconds} s", null)
            changedSinceSync = true
            return NextRun.DONE
        }
        batchSoon = false
        try {
            onLocked()
            return coroutineScope {
                // Lazy, so [batchJob] is set before the batch runs: a cancelBatch() from the batch's first files must land.
                val work = async(dispatchers.indexing, start = CoroutineStart.LAZY) {
                    runBatch(budget, deepen, expectedSession)
                }
                batchJob = work
                try {
                    work.await()
                } catch (_: CancellationException) {
                    ensureActive() // the caller was cancelled, not just this batch
                    val reason = readingBlocker() ?: StopReason.BUDGET
                    _state.update { it.copy(running = false, current = null, currentFile = null, lastStop = reason) }
                    nextRunFor(reason, changedSinceSync)
                }
            }.also { batchSoon = it == NextRun.SOON }
        } finally {
            batchJob = null
            indexLock.unlock()
            releaseIfIdle()
        }
    }

    private suspend fun runBatch(budget: Duration, mayDeepen: Boolean, expectedSession: Long?): NextRun {
        // The budget covers the sync and the model's open too, so a platform's time limit holds.
        val started = TimeSource.Monotonic.markNow()
        val changed = changedSinceSync
        changedSinceSync = false
        _state.update {
            IndexState(
                running = true,
                lastStop = it.lastStop,
                build = it.build,
                backend = it.backend,
                detail = it.detail,
                recentFiles = it.recentFiles,
            )
        }
        var stop: StopReason? = null
        var error: String? = null
        var used: Embedder? = null
        var build: ModelBuild? = null
        var watchdog: Job? = null
        val processedBefore = _state.value.processed
        var facesLooked = 0
        fun end(reason: StopReason): NextRun {
            stop = reason
            return nextRunFor(reason, changedSinceSync)
        }
        try {
            // A sync still running (the plan's tail) covers this batch, which reads now instead of waiting for it; a change
            // it may have scanned past stays marked, so the next batch syncs.
            sync.syncUnlessRunning()?.let(::synced) ?: run { if (changed) changedSinceSync = true }
            reload()
            val keywordOnly = noModel()
            val stored = if (keywordOnly) textOnlyProfile else store.profile() ?: requiredBuild.value.initialProfile()
            // Read per file, so a switch flipped mid-batch applies at once.
            val settings = {
                val p = batchPrefs()
                IndexSettings(p.effective(if (keywordOnly) textOnlyProfile else store.profile() ?: stored), p.kinds, p.paused)
            }
            // The platform's policy covers use and power, so the engine's own charger rule stays off.
            val lostOwner = { expectedSession != null && readNowSession != expectedSession }
            val policyStop = { if (lostOwner()) StopReason.MANUAL else readingBlocker() }
            policyStop()?.let { return end(it) }
            // The demo was stopped (its Continue, Skip, or Not now) while its scope stands: what it didn't finish waits for the
            // choice, whose wider scope takes it with the rest. MANUAL, so no follow-up is scheduled until then.
            if (store.sampleIds() != null && !sampleSession()) return end(StopReason.MANUAL)
            // Cancels cooperative extraction too, including a long PDF before its first embedding chunk.
            val owner = currentCoroutineContext().job
            watchdog = background.launch(dispatchers.watchdog) {
                while (isActive) {
                    delay(1_000)
                    // The full scheduling policy runs per file. This watchdog only stops unsafe long reads or a lost owner.
                    val stop = try {
                        val device = monitor.state()
                        if (lostOwner()) {
                            StopReason.MANUAL
                        } else {
                            ReadingPolicy.resourceBlocker(_prefs.value, device, batteryIsLow(device), ReadingPolicy.RESUMED_BATTERY_FLOOR)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log("The batch's policy check failed", e)
                        null
                    }
                    if (stop != null) {
                        owner.cancel()
                        break
                    }
                }
            }
            // Under the first run's SAMPLE scope only the plan is work: the idle check and the engine's pages.
            selectPace(factory.profileNow(stored, onScreen))
            // Or setup's files alone, on their own rule (setupDescribing); the next batch reads the rest on its rule.
            val sample = loadScope()
            val setupFiles = if (sample == null && setupDescribing()) store.tasteIds() else null
            val ids = sample ?: setupFiles
            val pending = if (ids == null) store.pendingByKind().values.sum() else store.pendingIn(ids).size.toLong()

            // Later parts follow the same safety/session policy, then the saved schedule.
            fun deepenBlocker(): StopReason? =
                if (setupFiles != null) readingBlocker() else ReadingPolicy.blocker(store.prefs(), monitor.state(), uiVisible && sampleSession())
            fun canDeepen(): Boolean = (mayDeepen || setupFiles != null || (uiVisible && sampleSession())) && !keywordOnly && deepenBlocker() == null
            val deepen = canDeepen()
            val tails = when {
                deepen || keywordOnly -> 0L
                ids == null -> store.tailChunkCount()
                else -> store.tailCountsIn(ids).first
            }
            // People (Faces.kt) once every file is read and has search by description, which is what the person came for;
            // under the deepen pass's rule (in the background only on the charger), before the model opens, which faces
            // never need. Faces used to go first: turned on mid-read on a Pixel 11 (23,413 photos at 0.4-0.6 s each),
            // they held the files and the search by description behind them for hours, and the status line said only faces.
            val reader = faceReader
            val facesOn = reader != null && ids == null && store.prefs().let { it.recognizePeople && Kind.PHOTO in it.kinds }
            if (facesOn && store.regroupDue()) {
                store.groupNewFaces()
                peopleChanged()
            }
            var facesLeft = facesOn && store.facesProgress().pending > 0
            // Photos' words are first-pass work: they run with or without the deepen rule, before faces and long files' rest.
            val wordsLeft = if (ids == null) store.wordsChunkCount() else store.tailChunksIn(ids).count { it.locator == LATER + WORDS }.toLong()
            // One task at a time: once begun, faces finish before files that came meanwhile, or the two take turns.
            val facesFirst = store.facesRunning() ||
                // With tails: without them the counts leave the meaning pass out (Store.outcome) and this read 0.
                (pending == 0L && wordsLeft == 0L && (keywordOnly || store.countsNow().progress.meaningWaiting == 0L))
            if (reader != null && facesLeft && facesFirst && deepenBlocker() == null) {
                when (peopleModel(reader, minOf(DOWNLOAD_WAIT, budget - started.elapsedNow()))) {
                    PeopleModel.READY -> Unit

                    // Still downloading: rest and look again (ThermalRest.RECHECK), as for heat, instead of holding the batch.
                    PeopleModel.GETTING -> {
                        stop = StopReason.DONE
                        return NextRun.AFTER_COOLDOWN
                    }

                    // Wi-Fi, a network or Play to come: the next wake-up (the charger, the periodic run, the app) asks again.
                    PeopleModel.WAITING_FOR_WIFI, PeopleModel.UNAVAILABLE -> return end(StopReason.DONE)
                }
                store.setFacesRunning(true)
                _state.update { it.copy(faces = store.facesProgress()) }
                val faces = FacePass(store, reader, log, onLooked = {
                    facesLooked++
                    _state.update { s -> s.copy(faces = s.faces?.let { FacesProgress(it.done + 1, (it.pending - 1).coerceAtLeast(0)) }) }
                }, onCurrent = ::onCurrent, onGrouped = ::peopleChanged).run(budget - started.elapsedNow(), policyStop, ::awaitUi)
                _state.update { it.copy(faces = null) }
                if (faces != StopReason.DONE) return end(faces)
                store.setFacesRunning(false)
                facesLeft = false
            }
            // Nothing to read, no tail to embed, and vectors of the current model: opening it would do nothing.
            val idle = pending == 0L &&
                (!deepen || (if (ids == null) store.tailChunkCount() else store.tailCountsIn(ids).first) == 0L) &&
                (keywordOnly || store.signature() == Signature.of(requiredBuild.value, stored.visionTokens, stored.maxTokens)) &&
                // Pages or moments left for a deepen pass the absent model can't run, or photos' words: this batch resolves them.
                (if (keywordOnly) store.laterChunkCount() else wordsLeft) == 0L
            // Later parts left that may not run now: stop for that reason, so the platform comes back on the charger or at screen-off.
            if (idle) return end(if (tails > 0 || facesLeft) deepenBlocker() ?: StopReason.DONE else StopReason.DONE)
            // Play services delivers the text and label readers after install: no file is read without them.
            if (!readersReady(minOf(DOWNLOAD_WAIT, budget - started.elapsedNow()))) {
                stop = StopReason.DONE
                return NextRun.AFTER_COOLDOWN
            }
            val e = if (keywordOnly) {
                null
            } else {
                // A missing model file returns here, like the untuned case above.
                val (opened, b) = model.open() ?: run {
                    log("Batch stopped: the model didn't open", null)
                    return end(StopReason.DONE)
                }
                used = opened
                build = b
                if (store.signature() != opened.signature) {
                    log("Model signature changed from ${store.signature()?.value} to ${opened.signature.value}; adding meaning to saved content", null)
                    store.resetForModel(opened.signature)
                }
                opened
            }
            val openedProfile = factory.profileNow(stored, onScreen).copy(
                backend = e?.backend ?: Backend.CPU,
                visionBackend = e?.visionBackend ?: Backend.CPU,
            )
            selectPace(openedProfile)
            val configuration = model.currentConfiguration
            val changedConfiguration = {
                val current = factory.profileNow(store.profile() ?: stored, onScreen)
                deepen != canDeepen() || (!keywordOnly && configuration != (current.backend to current.visionBackend))
            }
            _state.update { it.copy(pendingAtStart = pending) }
            val engine = if (ids == null) {
                IndexEngine(
                    store, extractor, e, monitor, settings, ::onFile, awaitUi = ::awaitUi,
                    onCurrent = ::onCurrent, configurationChanged = changedConfiguration, policyStop = policyStop,
                    readAheadDepth = { IndexEngine.readAheadDepth(it, uiVisible, monitor.lowMemory(), idle) }, readAheadContext = dispatchers.readAhead,
                    queueVersion = { queueVersion.value },
                )
            } else {
                val rank = ids.withIndex().associate { it.value to it.index }
                // The demo's plan as it stands, so its Continue stops this batch; or setup's files.
                val planned = { sampleIds.value ?: setupFiles.orEmpty() }
                // Setup's files leave their later parts to the charger, as setupDescribing counts them.
                val tail = { c: Store.TailChunk -> if (setupFiles != null) !c.locator.startsWith(LATER) else c.locator != LATER + WORDS }
                // Tails of planned files deepen after their heads; an empty plan stops DONE and nothing else is read.
                IndexEngine(
                    store, extractor, e, monitor, settings, ::onFile, awaitUi = ::awaitUi,
                    // One at a time, strictly in plan order.
                    pendingPage = { store.pendingIn(planned()).sortedBy { rank[it.id] }.take(1) },
                    tailPage = { store.tailChunksIn(planned()).filter(tail) },
                    wordsPage = { store.tailChunksIn(planned()).filter { it.locator == LATER + WORDS } },
                    onCurrent = ::onCurrent,
                    configurationChanged = changedConfiguration,
                    policyStop = policyStop,
                    readAheadDepth = { IndexEngine.readAheadDepth(it, uiVisible, monitor.lowMemory(), idle) },
                    readAheadContext = dispatchers.readAhead,
                )
            }
            // Faces go before the long files' rest (the order above). A batch that reads new files while faces are left
            // stops after them: given the rest, every new file handed a whole batch to it, and the two took turns. Not while
            // a file waits for search by description (also a tail, and faces wait for it), nor before People's model is here.
            val facesNext = reader != null && facesLeft && deepen && store.countsNow().progress.meaningWaiting == 0L &&
                reader.ready(store.prefs().allowMobileData) == PeopleModel.READY
            val result = engine.runBatch(budget - started.elapsedNow(), deepen = deepen && !facesNext)
            // Read, with photos still to look at for faces: the next batch gives them all its time, or the deepen rule's time.
            if (result.stopReason == StopReason.DONE && facesOn && store.facesProgress().pending > 0) {
                return deepenBlocker()?.let(::end) ?: end(StopReason.DONE).let { NextRun.SOON }
            }
            // Setup's files done: the rest now if its own rule allows, else for the reason it waits.
            if (result.stopReason == StopReason.DONE && setupFiles != null && !setupDescribing()) {
                return readingBlocker()?.let(::end) ?: end(StopReason.DONE).let { NextRun.SOON }
            }
            return end(result.stopReason)
        } catch (e: CancellationException) {
            throw e
        } catch (e: EmbedderClosedException) {
            log("The model closed mid-batch", e)
            val broke = model.broke(used, build, e)
            // An open refused for now (too little memory) rests, or the platform loops straight into another refusal.
            // A failed NPU build waits for the generic download; anything else reopens and carries on.
            return when {
                used == null && !e.broken -> NextRun.AFTER_COOLDOWN
                broke && build?.isNpu == true -> NextRun.DONE
                else -> NextRun.SOON
            }
        } catch (e: Exception) {
            // Outside a file's read (the sync's writes, an attempt's commit): a reason to stop, not an error to report.
            if (e.isDiskFull()) {
                log("Indexing stopped: storage is full", e)
                return end(StopReason.DISK_FULL)
            }
            log("Indexing failed", e)
            error = Words.strings.processingFailed
            return NextRun.RETRY
        } finally {
            watchdog?.cancel()
            saveBook()
            _state.update { it.copy(running = false, current = null, currentFile = null, lastStop = stop, lastError = error, faces = null) }
            // Why each batch ended, so a phone that reads nothing says which rule stopped it.
            val device = monitor.state()
            val why = stop?.name ?: if (error != null) "error" else "cancelled"
            log(
                "Batch ended: $why after ${started.elapsedNow().inWholeSeconds} s, ${_state.value.processed - processedBefore} files, " +
                    "$facesLooked photos looked at for faces; " +
                    "thermal ${device.thermal}, headroom ${device.headroom}, screen ${if (device.screenOn) "on" else "off"}, plugged ${device.pluggedIn}",
                null,
            )
        }
    }

    /** Reading words and labels never requires the optional model; audio is always name-only. */
    private fun batchPrefs(): Prefs = store.prefs().let { it.copy(kinds = it.kinds intersect readableKinds) }

    /** Bumped whenever files come, go or change, so [home] reads again; reading files leaves it alone. */
    private val library = MutableStateFlow(0L)

    private fun libraryChanged() = library.update { it + 1 }

    /** After a sync: stars follow their files (hidden while a file is gone, back when it returns), and Home looks again. */
    private fun synced(result: SyncResult) {
        if (result.removed > 0 || result.added > 0) _starred.value = store.starredUris()
        if (result.removed > 0) reconcileRecentFiles()
        if (result.fullScan || result.added > 0 || result.changed > 0 || result.removed > 0) libraryChanged()
    }

    private fun reconcileRecentFiles() {
        _state.update { state -> state.copy(recentFiles = state.recentFiles.filter { store.fileByUri(it.uri) != null }) }
    }

    /** The text and label readers, waited for while they download, at most [wait]; the status line says so meanwhile. */
    private suspend fun readersReady(wait: Duration): Boolean {
        val start = TimeSource.Monotonic.markNow()
        var ready = extractor.ready()
        while (!ready && start.elapsedNow() < wait) {
            _state.update { it.copy(readersMissing = true) }
            delay(DOWNLOAD_POLL)
            ready = extractor.ready()
        }
        _state.update { it.copy(readersMissing = !ready) }
        if (!ready) log("The text and label readers aren't here yet", null)
        return ready
    }

    /**
     * People's model, waited for while it downloads, at most [wait]; the status line says so meanwhile ([IndexState.people]).
     * A Play install fetches it when People is turned on, so it is usually there by the time the files are read.
     */
    private suspend fun peopleModel(reader: FaceReader, wait: Duration): PeopleModel {
        val mobileData = store.prefs().allowMobileData
        val start = TimeSource.Monotonic.markNow()
        var model = reader.ready(mobileData)
        while (model == PeopleModel.GETTING && start.elapsedNow() < wait) {
            _state.update { it.copy(people = model) }
            delay(DOWNLOAD_POLL)
            model = reader.ready(mobileData)
        }
        _state.update { it.copy(people = model.takeUnless { m -> m == PeopleModel.READY }) }
        if (model != PeopleModel.READY) log("People's model isn't here yet: $model", null)
        return model
    }

    private fun onCurrent(file: SourceFile) {
        if (_prefs.value.caughtUpDismissed) {
            store.updatePrefs { it.readingStarted() }
            loadPrefs()
        }
        _state.update { it.copy(current = file.name, currentFile = file) }
    }

    private fun onFile(m: FileMetric) {
        retierFrom(m)
        if (!m.ok) {
            log("Couldn't index ${m.file.kind} (${m.file.mime}, ${m.file.size} B): ${m.cause?.let { it::class.simpleName }}", m.cause)
        } else {
            log("Indexed ${m.file.kind}: extract ${m.extractMs.toInt()} ms, embed ${m.embedMs.toInt()} ms, ${m.pieces} pieces", null)
        }
        speedBook.update { it.add(m.file.kind, m.extractMs + m.embedMs, SpeedBook.units(m)) }
        if (now() - bookSavedAt >= SAVE_EVERY_MS) saveBook()
        _state.update {
            it.copy(
                processed = it.processed + if (m.ok) 1 else 0,
                failed = it.failed + if (m.ok) 0 else 1,
                recentFiles = if (m.ok && store.fileByUri(m.file.uri)?.let { store.indexedIn(listOf(it.id)).isNotEmpty() } == true) {
                    (listOf(m.file) + it.recentFiles.filterNot { f -> f.uri == m.file.uri }).take(RECENT_FILES)
                } else {
                    it.recentFiles
                },
            )
        }
    }

    private fun saveBook() {
        val book = speedBook.value
        bookSavedAt = now()
        if (book == savedBook) return
        store.setMeta(speedKey, book.encode())
        savedBook = book
    }

    private fun paceKey(profile: DeviceProfile): String = if (profile.backend == Backend.CPU) {
        SPEED_KEY
    } else {
        "speed_by_kind_${profile.backend}_${profile.visionBackend ?: profile.backend}"
    }

    private fun bookFor(profile: DeviceProfile): SpeedBook {
        val key = paceKey(profile)
        val book = if (key == speedKey) speedBook.value else SpeedBook.decode(store.meta(key))
        val seed = if ((profile.visionBackend ?: profile.backend) == Backend.CPU) profile.cpuImageMs else profile.gpuImageMs
        return book.copy(photoSeedMs = seed ?: book.photoSeedMs)
    }

    private fun selectPace(profile: DeviceProfile) {
        val key = paceKey(profile)
        val book = bookFor(profile)
        if (key == speedKey) {
            speedBook.value = book
            return
        }
        saveBook()
        speedKey = key
        speedBook.value = book
        savedBook = null
        photoMs.clear()
    }

    /**
     * The whole remaining read at this phone's measured pace; null before any file is measured. No hours from it while
     * [ESTIMATE_CALIBRATED] is false.
     */
    @Throws(Throwable::class)
    suspend fun estimateAll(): ReadEstimate? = io {
        val ios = probe.platform == Platform.IOS
        val book = if (_state.value.running) speedBook.value else store.profile()?.let { bookFor(factory.profileNow(it, uiVisible)) } ?: speedBook.value
        // The kinds the counts call waiting ([ReadingProgress.rest]): a kind turned off is never processed, so it takes no time.
        val kinds = store.prefs().kinds - Kind.OTHER
        val pending = store.pendingByKind().filterKeys { it in kinds }
        val videoBytes = if (Kind.VIDEO in kinds) store.pendingBytes(Kind.VIDEO) else 0L
        readEstimate(book, pending, videoBytes, ios, if (ios) BgSpeed.decode(store.meta(BG_SPEED_KEY)) else null)
    }

    /** iOS: one background run read [files] in [seconds]; after the first, [estimateAll] counts nights. */
    @Throws(Throwable::class)
    suspend fun recordBackgroundRun(files: Int, seconds: Long) = io {
        store.setMeta(BG_SPEED_KEY, (BgSpeed.decode(store.meta(BG_SPEED_KEY)) ?: BgSpeed()).add(files, seconds).encode())
    }

    private suspend fun awaitUi() {
        currentCoroutineContext().ensureActive()
        combine(uiBusy, searching) { busy, n -> !busy && n == 0 }.first { it }
    }

    // --- First run ---

    /** [planTaste] at its 90-second budget; Swift sees no default arguments. */
    @Throws(Throwable::class)
    suspend fun planTaste(): TastePlan = planTaste(TASTE_BUDGET)

    /**
     * Syncs the names, then plans a varied slice of the library that reads in about [budget] at this phone's pace (the
     * tune's photo time and measured paces, else seeds) and sets the scope to SAMPLE. Writes Store meta, never Prefs, so
     * the first tune still applies its tier defaults. Text-only phones plan only the kinds they read inside.
     */
    @Throws(Throwable::class)
    suspend fun planTaste(budget: Duration): TastePlan = indexLock.withLock {
        io {
            val (plan, rest) = planLocked(budget)
            rest.join()
            plan
        }
    }

    /**
     * [SetupStep.PLAN]: plans the sample once access is chosen, or, with nothing eligible to read, reads everything as files
     * arrive. A plan already made or a choice already taken is kept, so a second call does nothing. Returns once the plan's
     * files are written, so the sample starts reading while the rest of the library is written (unlike [planTaste]).
     */
    @Throws(Throwable::class)
    suspend fun planOrCommit() {
        val nothingToRead = indexLock.withLock {
            io {
                val s = loadSetup()
                if (s.decided || s.planned > 0) {
                    false
                } else {
                    planLocked(TASTE_BUDGET)
                    store.tasteIds().isEmpty()
                }
            }
        }
        if (nothingToRead) commitScope()
    }

    /**
     * Plans from the scan itself: a full scan hands its files over before any row is written, the plan's files are written
     * first, and the plan is set; the sync then writes the rest on its own (the returned job). An incremental sync plans
     * from the store once it ends, as every file is in it.
     */
    private suspend fun planLocked(budget: Duration): Pair<TastePlan, Job> {
        val planned = CompletableDeferred<TastePlan>()
        // The scan and its writes block (a full listing, PhotoKit on iOS): on io, not one of default's few threads.
        val rest = background.launch(dispatchers.io) {
            try {
                synced(sync.sync(first = { scanned -> planned.complete(plan(scanned, budget)) }))
                if (!planned.isCompleted) planned.complete(plan(store.knownFiles().values, budget))
            } catch (e: kotlinx.coroutines.CancellationException) {
                // kotlinx's type, which cancel() takes: common metadata sees it apart from kotlin's (one class on each platform).
                planned.cancel(e)
                throw e
            } catch (e: Throwable) {
                // An Error too (memory, at 100k files): the waiting caller holds indexLock and rethrows it.
                if (!planned.completeExceptionally(e)) log("The library sync after the sample's plan failed", e)
            }
        }
        return planned.await() to rest
    }

    private fun plan(scanned: Collection<SourceFile>, budget: Duration): TastePlan {
        val kinds = store.prefs().kinds intersect readableKinds
        val files = scanned.filter { it.kind in kinds }
        store.profile()?.let { selectPace(factory.profileNow(it, uiVisible)) }
        val plan = FileRules.planTaste(files, speedBook.value::costMs, budget)
        val picked = plan.ids.toHashSet()
        store.upsertFiles(files.filter { it.uri in picked })
        val byUri = store.filesByUris(plan.ids)
        store.setTaste(plan.ids.mapNotNull { byUri[it]?.id })
        loadScope()
        return plan
    }

    /** The short read: one batch of the planned files, which ends DONE once they and their tails are read. */
    @Throws(Throwable::class)
    suspend fun taste(): NextRun = indexBatch(TASTE_BATCH, waitForLock = true)

    @Throws(Throwable::class)
    suspend fun hasPendingTaste(): Boolean = io {
        // Paused, stopped or decided (Not now), the demo waits for the person, so screen-off and Battery Saver changes must not resume it.
        !store.prefs().paused && sampleSession() &&
            store.tasteIds().let { store.pendingIn(it).isNotEmpty() || (!noModel() && store.tailCountsIn(it).first > 0) }
    }

    /** Files to read or later parts to embed, so a batch would read something. */
    @Throws(Throwable::class)
    suspend fun hasWork(): Boolean = io { hasWorkNow() }

    private fun hasWorkNow(): Boolean = store.pendingByKind().values.sum() > 0 || (!noModel() && store.tailChunkCount() > 0)

    /** The phone's power and heat now, for a platform deciding whether to hold a foreground run. */
    fun deviceState(): DeviceState = monitor.state()

    private val sharedTaste: Flow<TasteProgress> by lazy {
        watched(combine(store.countChanges(), sampleIds) { _, _ -> }, {}) {
            val ids = store.tasteIds()
            val planned = store.storedIn(ids).groupingBy { it.file.kind }.eachCount()
            val pending = store.pendingIn(ids).groupingBy { it.file.kind }.eachCount()
            val searchable = store.indexedIn(ids).values.groupingBy { it.kind }.eachCount()
            TasteProgress.of(ids.size, planned, pending, searchable)
        }
    }

    /** How far the short read is; re-emits as files are read. One shared flow; see [watched]. */
    fun tasteProgress(): Flow<TasteProgress> = sharedTaste

    private val sharedSample: Flow<List<SampleFile>> by lazy {
        watched(combine(store.countChanges(), sampleIds) { _, _ -> }, {}) {
            val ids = store.tasteIds()
            val byId = withExtents(store.storedIn(ids)).associateBy { it.id }
            val inside = readInside()
            ids.mapIndexedNotNull { i, id -> byId[id]?.let { SampleFile(i, it.file, it.contentRead, Words.coverage(it, inside)) } }
        }
    }

    /**
     * Every planned file in plan order, read or not, with its plan position and what of it is findable; re-emits as files
     * are read. One shared flow; see [watched].
     */
    fun sampleFiles(): Flow<List<SampleFile>> = sharedSample

    /**
     * Read everything, with nothing to choose (an empty plan, or a plan that already was everything): scope ALL and decided.
     * Never touches the schedule or a session, so the person's saved choice holds.
     */
    @Throws(Throwable::class)
    suspend fun commitScope() {
        io {
            store.inTransaction {
                store.setMeta(TASTE_SCOPE_KEY, Scope.ALL.name)
                store.setFlag(TASTE_DECIDED_KEY)
                store.deleteMeta(SETUP_SESSION_KEY)
            }
            loadScope()
        }
        // A short read still running ends DONE; this makes it SOON, so the next batch reads the rest.
        changedSinceSync = true
    }

    /** True once the person chose (commit or Not yet) or never had a short read: the try-it and commit screens are done. */
    @Throws(Throwable::class)
    suspend fun tasteDecided(): Boolean = io { store.tasteScope() == Scope.ALL || store.flag(TASTE_DECIDED_KEY) }

    /** Whether the first full read was celebrated; for the CAUGHT_UP hook. */
    @Throws(Throwable::class)
    suspend fun celebrated(): Boolean = io { store.flag(CELEBRATED_KEY) }

    @Throws(Throwable::class)
    suspend fun markCelebrated() = io { store.setFlag(CELEBRATED_KEY) }

    // --- Model ---

    /** Frees the model's memory; the next search or batch opens it again. */
    @Throws(Throwable::class)
    suspend fun release() {
        model.release()
    }

    /**
     * Closes the index database, for a facade that is done (tests make one per case); the app's lives as long as it does.
     * Stops the batch and the background sync first; the store then waits out any statement still running.
     */
    @Throws(Throwable::class)
    suspend fun close() {
        cancelBatch()
        background.coroutineContext.job.cancelAndJoin()
        store.close()
    }

    /** Hidden work gives memory back when its last user finishes; an imminent follow-up keeps the model warm. */
    @Throws(Throwable::class)
    suspend fun releaseIfIdle() {
        if (uiVisible) return
        releaseWanted = true
        retryRelease()
    }

    /**
     * The system is short of memory (Android's onTrimMemory from TRIM_MEMORY_BACKGROUND, an iOS memory warning): gives back
     * what is rebuilt on demand. The model closes, even when an imminent follow-up would keep it warm, unless the app is in
     * front or a batch or search is using it; the vector table goes too, and the next search or warm-up loads it again.
     */
    @Throws(Throwable::class)
    suspend fun trimMemory() {
        withContext(NonCancellable) {
            if (uiVisible) return@withContext
            if (indexLock.tryLock()) {
                try {
                    if (model.releaseIf { !uiVisible && searching.value == 0 }) releaseWanted = false
                } finally {
                    indexLock.unlock()
                }
            }
            model.lock.withLock { engine = null }
        }
    }

    /**
     * Finishes a release that was asked for. Searches and warm-ups call only this, never [releaseIfIdle]: a hidden search
     * (a Shortcut) that closed the model it had just warmed would leave every later hidden search on keywords alone.
     */
    private suspend fun retryRelease() = withContext(NonCancellable) {
        if (!releaseWanted || uiVisible || searching.value != 0) return@withContext
        if (!indexLock.tryLock()) return@withContext
        try {
            if (model.releaseIf { !uiVisible && (!batchSoon || prefs.value.paused) && searching.value == 0 }) releaseWanted = false
        } finally {
            indexLock.unlock()
        }
    }

    // --- Search ---

    // Swift sees no default arguments, so its three-argument calls keep this overload.
    @Throws(Throwable::class)
    suspend fun search(q: String, kinds: Set<Kind>?, limit: Int): SearchEngine.SearchResult = search(q, kinds, limit, false)

    /**
     * [q] is parsed: kind words and dates become filters on top of the UI's [kinds]. [literal] searches the words as typed.
     * [onlyStarred] keeps starred files only. [scope] (the sample's [scopeIds]) narrows what is found by words and
     * meaning; names always cover the whole library.
     */
    @Throws(Throwable::class)
    suspend fun search(
        q: String,
        kinds: Set<Kind>? = null,
        limit: Int = 20,
        onlyStarred: Boolean = false,
        literal: Boolean = false,
        scope: List<Long>? = null,
    ): SearchEngine.SearchResult = searchWith { s -> parsedSearch(q, kinds, limit, onlyStarred, literal, relax = true, scope) { s.search(it) } }

    /**
     * [search] narrowed by the UI's own filters, which are never relaxed: [folder] keeps the files in it and below it,
     * [personIds] the photos showing every one of those people, and [from] (inclusive) and [to] (exclusive), epoch ms of
     * capture time, replace a date the query names. [sort] orders the results. [folder] has no default, so a call
     * without it still means the overload above (Swift's too).
     */
    @Throws(Throwable::class)
    suspend fun search(
        q: String,
        kinds: Set<Kind>? = null,
        limit: Int = 20,
        onlyStarred: Boolean = false,
        literal: Boolean = false,
        scope: List<Long>? = null,
        folder: String?,
        from: Long? = null,
        to: Long? = null,
        personIds: Set<Long>? = null,
        sort: SearchSort = SearchSort.RELEVANCE,
    ): SearchEngine.SearchResult {
        val filters = UiFilters(folder, from, to, personIds, sort)
        return searchWith { s -> parsedSearch(q, kinds, limit, onlyStarred, literal, relax = true, scope, filters) { s.search(it) } }
    }

    /**
     * Phase one, as the user types: names only, from memory once [warmSearch] built the name index; no model. Never
     * relaxed: names alone finding nothing under a filter says nothing about what the full search will find. Names cover
     * the whole library, so [scope] changes nothing here; it is taken so both phases are called alike.
     */
    @Throws(Throwable::class)
    suspend fun searchNames(
        q: String,
        kinds: Set<Kind>? = null,
        limit: Int = 20,
        onlyStarred: Boolean = false,
        literal: Boolean = false,
        scope: List<Long>? = null,
    ): SearchEngine.SearchResult = io { parsedSearch(q, kinds, limit, onlyStarred, literal, relax = false, scope) { newEngine(NoModel).names(it) } }

    /** [searchNames] with the UI's filters, as the second [search] takes them, so both phases find the same files. */
    @Throws(Throwable::class)
    suspend fun searchNames(
        q: String,
        kinds: Set<Kind>? = null,
        limit: Int = 20,
        onlyStarred: Boolean = false,
        literal: Boolean = false,
        scope: List<Long>? = null,
        folder: String?,
        from: Long? = null,
        to: Long? = null,
        personIds: Set<Long>? = null,
        sort: SearchSort = SearchSort.RELEVANCE,
    ): SearchEngine.SearchResult {
        val filters = UiFilters(folder, from, to, personIds, sort)
        return io { parsedSearch(q, kinds, limit, onlyStarred, literal, relax = false, scope, filters) { newEngine(NoModel).names(it) } }
    }

    /** The filters a search screen sets itself, beside the query; see the [search] that takes them. */
    private class UiFilters(
        val folder: String? = null,
        val from: Long? = null,
        val to: Long? = null,
        val personIds: Set<Long>? = null,
        val sort: SearchSort = SearchSort.RELEVANCE,
    ) {
        val dated get() = from != null || to != null
        val any get() = folder != null || !personIds.isNullOrEmpty() || dated
    }

    /** The files [filters] and [onlyStarred] allow; null, any. */
    private fun allowedIds(onlyStarred: Boolean, filters: UiFilters): Set<Long>? {
        var ids = starredIds(onlyStarred)
        fun keep(more: Collection<Long>) {
            val kept = ids
            ids = if (kept == null) more.toHashSet() else more.filterTo(HashSet()) { it in kept }
        }
        filters.folder?.let { keep(store.fileIdsInFolder(it)) }
        filters.personIds.orEmpty().forEach { keep(store.personFileIds(it)) }
        return ids
    }

    /**
     * Searches with the filters [q] was understood to ask for. When they leave nothing and [relax], searches once more
     * without them, keeping the UI's kinds and the starred scope, and marks the result relaxed.
     */
    private suspend fun parsedSearch(
        q: String,
        uiKinds: Set<Kind>?,
        limit: Int,
        onlyStarred: Boolean,
        literal: Boolean,
        relax: Boolean,
        scope: List<Long>?,
        filters: UiFilters = UiFilters(),
        run: suspend (SearchRequest) -> SearchEngine.SearchResult,
    ): SearchEngine.SearchResult {
        val parsed = if (literal) ParsedQuery(q.trim()) else QueryParser.parse(q, now(), zoneOffsetMs = zoneOffsetMs)
        // A named person's name keeps the photos they are in, as a kind word keeps its kind.
        val (rest, named) = if (literal || !prefs.value.recognizePeople) parsed.text to emptyList() else namedIn(parsed.text, store.namedPersons())
        val names = named.map { it.second }
        val p = if (named.isEmpty()) parsed else parsed.copy(text = rest, people = names)
        // The starred scope and the UI's filters stay when the query's own filters are relaxed.
        val allowed = allowedIds(onlyStarred, filters)
        val ids = named.fold(allowed) { kept, (person, _) -> store.personFileIds(person).filterTo(HashSet()) { kept == null || it in kept } }
        // Nothing to search, so nothing by meaning is missing.
        if (ids != null && ids.isEmpty() && named.isEmpty()) return SearchEngine.SearchResult(emptyList(), vectorLane = true, parsed = p)
        val parsedKinds = p.kinds.ifEmpty { null }
        val kinds = if (parsedKinds == null) uiKinds else uiKinds?.intersect(parsedKinds) ?: parsedKinds
        val (from, to) = if (filters.dated) filters.from to filters.to else p.from to p.to
        val req = SearchRequest(p.text, kinds, from, to, ids, limit, onlyStarred = onlyStarred, contentIds = scope?.toSet(), sort = filters.sort)
        val filtered = parsedKinds != null || (p.from != null && !filters.dated) || named.isNotEmpty()
        val search: suspend (SearchRequest) -> SearchEngine.SearchResult = if (p.text.isBlank()) ::browse else run
        if (p.text.isBlank() && !filtered && !filters.any) return SearchEngine.SearchResult(emptyList(), vectorLane = true, parsed = p)
        val first = if (ids != null && ids.isEmpty()) SearchEngine.SearchResult(emptyList(), vectorLane = true) else search(req)
        if (first.hits.isNotEmpty() || !filtered || !relax) return first.copy(parsed = p)
        if (allowed != null && allowed.isEmpty()) return first.copy(parsed = p)
        val relaxed = req.copy(kinds = uiKinds, from = filters.from, to = filters.to, fileIds = allowed)
        return search(relaxed).copy(parsed = p, relaxed = true)
    }

    private fun starredIds(onlyStarred: Boolean): Set<Long>? = if (onlyStarred) store.starredFiles(Int.MAX_VALUE).mapTo(HashSet()) { it.id } else null

    /** The files a search may return: the starred ones and/or the first run's planned [scope]; null, any. */
    private fun fileIdsFor(onlyStarred: Boolean, scope: List<Long>?): Set<Long>? {
        val starred = starredIds(onlyStarred)
        return when {
            scope == null -> starred
            starred == null -> scope.toSet()
            else -> scope.filterTo(HashSet()) { it in starred }
        }
    }

    /** A query that was all filters ("screenshots last week"): the newest files that pass them, filtered in SQL. */
    private fun browse(req: SearchRequest): SearchEngine.SearchResult {
        val kinds = req.kinds ?: Kind.entries.toSet()
        val from = req.from ?: Long.MIN_VALUE
        val to = req.to ?: Long.MAX_VALUE
        val files = req.fileIds?.let { ids ->
            // A person's photos ("Asha", "Asha last year"): every one of theirs that passes the other filters, newest taken
            // first. They are a known set, not a ranking, so the limit would only hide some.
            ids.chunked(500).flatMap { store.files(it).toList() }
                .filter { (_, f) -> f.kind in kinds && (f.takenAt ?: f.modifiedAt) in from until to }
                .sortedByDescending { (_, f) -> f.takenAt ?: f.modifiedAt }
        } ?: store.captured(kinds, from, to, req.onlyStarred, req.limit).map { it.id to it.file }
        val hits = files.map { (id, f) -> SearchEngine.Hit(f, id, 0L, "", null, 0.0, false) }
        // No words were left to match by meaning, so nothing is missing: the screen must not say meaning results are on the way.
        return SearchEngine.SearchResult(SearchEngine.foldCopies(hits), vectorLane = true)
    }

    private fun newEngine(e: Embedder) = SearchEngine(store, e, nameIndex = { sync.names })

    /**
     * [jpeg]: a picked or camera photo, longest side at most 1024 px. Vector lane only. [onlyStarred] keeps starred files
     * only. [uri]: where the photo is, so that with People on every photo of the people in it comes first, past [limit].
     */
    @Throws(Throwable::class)
    suspend fun searchImage(
        jpeg: ByteArray,
        kinds: Set<Kind>? = null,
        limit: Int = 20,
        onlyStarred: Boolean = false,
        scope: List<Long>? = null,
        uri: String? = null,
    ): SearchEngine.SearchResult {
        val ids = io { fileIdsFor(onlyStarred, scope) }
        if (ids != null && ids.isEmpty()) return SearchEngine.SearchResult(emptyList(), vectorLane = true)
        // Inside the search, so reading waits meanwhile and the faces pass yields to this one photo.
        return searchWith { it.searchImage(jpeg, limit = limit, kinds = kinds, fileIds = ids, first = uri?.let { u -> photosOfThePeopleIn(u, ids) }) }
    }

    /**
     * The photos, among [within], of the people in the photo at [uri], each with how many of them it shows; null with People
     * off, no face, or nobody known. Never asks [FaceReader.ready], which starts People's download: a reader without its
     * model finds no face.
     */
    private suspend fun photosOfThePeopleIn(uri: String, within: Set<Long>?): Map<Long, Int>? = io {
        val reader = faceReader?.takeIf { prefs.value.recognizePeople } ?: return@io null
        val found = try {
            reader.faces(uri)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Couldn't look for a face in the search photo", e)
            null
        } ?: return@io null
        val shown = HashMap<Long, Int>()
        for (p in store.peopleIn(found)) store.personFileIds(p).forEach { if (within == null || it in within) shown[it] = (shown[it] ?: 0) + 1 }
        shown.ifEmpty { null }
    }

    private suspend fun <T> searchWith(run: suspend (SearchEngine) -> T): T {
        searching.update { it + 1 }
        try {
            return withContext(dispatchers.default) {
                val (engine, used, build) = engine()
                try {
                    run(engine)
                } catch (e: EmbedderClosedException) {
                    log("The model closed during a search; keyword results only", e)
                    model.broke(used, build, e)
                    run(newEngine(NoModel))
                }
            }
        } finally {
            searching.update { it - 1 }
            retryRelease()
        }
    }

    /**
     * The search engine with the embedder it uses and that embedder's build (both null: keyword-only). Never opens the
     * model on the search's path: with none open it answers from keywords now and opens it off the path for the next.
     */
    private fun engine(): Triple<SearchEngine, Embedder?, ModelBuild?> {
        // The model is opening (seconds) or Tune is measuring: answer from keywords now instead of waiting. A model file that
        // went away under an open embedder stops answering by meaning too, as a reopen would.
        if (_modelMissing.value || !model.lock.tryLock()) return Triple(newEngine(NoModel), null, null)
        val found = try {
            Triple(engine ?: newEngine(model.current ?: NoModel).also { engine = it }, model.current, model.currentBuild)
        } finally {
            model.lock.unlock()
        }
        // ponytail: two searches at once can both start an open; the second waits on the lock and finds it open.
        if (found.second == null && !noModel() && opening?.isActive != true) opening = background.launch { openAhead() }
        return found
    }

    /** Only the name index, for a search that can't wait for [warmSearch]: the system file picker's, from a cold app. */
    @Throws(Throwable::class)
    suspend fun loadNames() = io { sync.loadNames() }

    /** Opens the model ahead of a search, once set up; a failure is logged and the search stays on keywords. */
    private suspend fun openAhead() {
        if (_setUp.value != true || textOnly) return
        try {
            // A search warm-up must not replace the handle held by a running file or batch, so it opens only when none is open.
            // It doesn't wait for indexLock: a batch looking for faces holds that for minutes without the model.
            model.openIfClosed()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Exception) {
            log("Couldn't open the model ahead of a search", t)
        } finally {
            retryRelease()
        }
    }

    /**
     * Readies search off its path, e.g. when the app comes to the front or the search bar takes focus: the name index,
     * the vector table and, once set up, the model. Searches meanwhile answer from keywords instead of waiting.
     * The first warm-up after the schema 3 upgrade also refills the keyword tables, last, so names and the model are
     * ready first; one warm-up refills them however many run at once.
     */
    @Throws(Throwable::class)
    suspend fun warmSearch() = io {
        // Reads only `files`, which the upgrade left whole, so names answer while the keyword tables are still empty.
        sync.loadNames()
        val s = model.lock.withLock { engine ?: newEngine(model.current ?: NoModel).also { engine = it } }
        coroutineScope {
            launch { s.refresh() }
            openAhead()
        }
        if (ftsRefill.tryLock()) {
            try {
                store.rebuildFtsIfPending()
            } finally {
                ftsRefill.unlock()
            }
        }
    }

    private val ftsRefill = Mutex()

    /** Marks that the person has searched; the query is kept only while remembering searches is on. */
    @Throws(Throwable::class)
    suspend fun recordQuery(q: String) {
        if (!prefs.value.searchTried) updatePrefs { it.copy(searchTried = true) }
        io { if (store.prefs().rememberSearches) store.addRecentQuery(q, now()) }
    }

    /** A search result was opened: counts it and says whether the OS rating prompt should be requested now. */
    @Throws(Throwable::class)
    suspend fun resultOpened(): Boolean = io {
        val opens = (store.meta(REVIEW_OPENS)?.toIntOrNull() ?: 0) + 1
        val at = now()
        val due = ReviewAsk.due(opens, store.meta(REVIEW_ASKED_AT)?.toLongOrNull(), at)
        store.setMeta(REVIEW_OPENS, opens.toString())
        if (due) store.setMeta(REVIEW_ASKED_AT, at.toString())
        due
    }

    @Throws(Throwable::class)
    suspend fun dismissUpgradeOffer() = updatePrefs { it.copy(upgradeOfferDismissed = true) }

    @Throws(Throwable::class)
    suspend fun recentQueries(): List<String> = io { store.recentQueries() }

    @Throws(Throwable::class)
    suspend fun removeRecentQuery(q: String) = io { store.removeRecentQuery(q) }

    @Throws(Throwable::class)
    suspend fun clearRecentQueries() = io { store.clearRecentQueries() }

    // --- Saved searches ---

    /** Bumped when a search is saved or removed, so [savedSearches] reads again. */
    private val savedVersion = MutableStateFlow(0L)

    private val sharedSaved: Flow<List<String>> by lazy { watched(savedVersion, { savedVersion.value }) { store.savedSearches() } }

    /** The searches the person saved, the latest saved first; kept whether or not recent searches are remembered. */
    fun savedSearches(): Flow<List<String>> = sharedSaved

    /** [savedSearches] once, for platforms that read it on demand. */
    @Throws(Throwable::class)
    suspend fun savedSearchesNow(): List<String> = io { store.savedSearches() }

    /** Saves [phrase] (trimmed; blank does nothing), or moves it to the front when already saved. */
    @Throws(Throwable::class)
    suspend fun saveSearch(phrase: String) = io {
        val trimmed = phrase.trim()
        if (trimmed.isNotEmpty()) {
            store.saveSearch(trimmed, now())
            savedVersion.update { it + 1 }
        }
    }

    @Throws(Throwable::class)
    suspend fun removeSavedSearch(phrase: String) = io {
        store.removeSavedSearch(phrase)
        savedVersion.update { it + 1 }
    }

    // --- Starred ---

    /** Starring a file that isn't in the index does nothing. */
    @Throws(Throwable::class)
    suspend fun setStarred(uri: String, on: Boolean) = io {
        store.setStarred(uri, on, now())
        _starred.value = store.starredUris()
    }

    /** Starred files still in the index, most recently starred first. */
    @Throws(Throwable::class)
    suspend fun starredFiles(limit: Int = 200, offset: Int = 0): List<Store.StoredFile> = io { withExtents(store.starredFiles(limit, offset)) }

    // --- Home ---

    private val sharedHome: Flow<HomeFacts> by lazy {
        watched(combine(library, starred) { _, _ -> }, {}) {
            val (largeCount, largeBytes) = store.largeFiles(LARGE_FILE)
            HomeFacts(
                newMedia = store.newestFiles(setOf(Kind.PHOTO, Kind.VIDEO), 15).map { it.file },
                newShots = store.newestFiles(setOf(Kind.SCREENSHOT), 10).map { it.file },
                newDocs = store.newestFiles(setOf(Kind.PDF, Kind.DOC), 8).map { it.file },
                starred = store.starredVisible(10).map { it.file },
                starredCount = store.starredVisibleCount(),
                folders = store.folderCount(),
                largeCount = largeCount,
                largeBytes = largeBytes,
                possibleCopies = store.sizeCollisionCount(DuplicateFinder.MIN_SIZE),
                kindTotals = store.kindTotals(),
                folderTotals = store.folderTotals(),
            )
        }
    }

    /**
     * Home's facts, again whenever files come, go or change, or a star does; never because a file was read. One shared
     * flow; see [watched].
     */
    fun home(): Flow<HomeFacts> = sharedHome

    /**
     * Past years' photos and videos taken on today's date. [days]: (year, local midnight ms, next local midnight ms - 1),
     * newest year first, built by the platform with real zone rules so core needs no date library. Stops at five years
     * with something, and skips years older than the oldest photo.
     */
    @Throws(Throwable::class)
    suspend fun onThisDay(days: List<Triple<Int, Long, Long>>): List<YearMemory> = io {
        val earliest = store.mediaTakenSince() ?: return@io emptyList()
        val hits = ArrayList<Pair<Int, Store.MediaSpan>>(5)
        for ((year, from, to) in days) {
            if (hits.size == 5) break
            if (to < earliest) continue
            val span = store.mediaTakenBetween(from, to)
            if (span.count > 0 && span.coverId != null) hits += year to span
        }
        val covers = store.files(hits.mapNotNull { it.second.coverId })
        hits.mapNotNull { (year, s) -> covers[s.coverId]?.let { YearMemory(year, s.count - s.videos, s.videos, it) } }
    }

    // --- People ---

    /** Bumped when faces are grouped or a person is named, merged or corrected, so [people] reads again. */
    private val peopleVersion = MutableStateFlow(0L)

    private fun peopleChanged() = peopleVersion.update { it + 1 }

    private val sharedPeople: Flow<List<Person>> by lazy {
        watched(combine(library, peopleVersion, prefs) { _, _, p -> p.recognizePeople }, { prefs.value.recognizePeople }) { on ->
            if (on) store.people() else emptyList()
        }
    }

    /** Home's people: named ones, and unnamed ones in [PERSON_MIN_PHOTOS] photos or more; empty while People is off. */
    fun people(): Flow<List<Person>> = sharedPeople

    /** [people] once, for platforms that read it on demand. */
    @Throws(Throwable::class)
    suspend fun peopleNow(): List<Person> = io { if (prefs.value.recognizePeople) store.people() else emptyList() }

    private val sharedSamePeople: Flow<List<SamePerson>> by lazy {
        watched(combine(library, peopleVersion, prefs) { _, _, p -> p.recognizePeople }, { prefs.value.recognizePeople }) { on ->
            if (on) store.samePersonQuestions() else emptyList()
        }
    }

    /** Pairs of people Home shows who may be one, closest first, for Home to ask about one at a time. */
    fun samePeople(): Flow<List<SamePerson>> = sharedSamePeople

    /** [samePeople] once, for platforms that read it on demand. */
    @Throws(Throwable::class)
    suspend fun samePeopleNow(): List<SamePerson> = io { if (prefs.value.recognizePeople) store.samePersonQuestions() else emptyList() }

    /** The answer to one of [samePeople]: the same, and they merge into the one in more photos; not, and the pair is never asked again. */
    @Throws(Throwable::class)
    suspend fun answerSamePerson(question: SamePerson, same: Boolean) = io {
        if (same) store.mergePeople(question.first.id, question.second.id) else store.declineSamePerson(question.first.id, question.second.id)
        // A merge moves the person's mean, and a library grouped before joining existed joins here too.
        store.joinSamePeople()
        peopleChanged()
    }

    /** Photos looked at for faces so far, and still to look at. */
    @Throws(Throwable::class)
    suspend fun facesProgress(): FacesProgress = io { store.facesProgress() }

    private fun facesSummaryOf(people: List<Person>): FacesSummary? = prefs.value.takeIf {
        faceReader != null && it.recognizePeople && Kind.PHOTO in it.kinds
    }?.let { FacesSummary(store.facesProgress(), people.size) }

    /** Processing's face counts, read again as faces are grouped; null while People is off or photos aren't included. */
    fun facesSummary(): Flow<FacesSummary?> = sharedPeople.map(::facesSummaryOf).flowOn(dispatchers.io)

    /** [facesSummary] once, for platforms that read it on demand. */
    @Throws(Throwable::class)
    suspend fun facesSummaryNow(): FacesSummary? = io { facesSummaryOf(if (prefs.value.recognizePeople) store.people() else emptyList()) }

    /** [id]'s photos, newest first, a page at a time. */
    @Throws(Throwable::class)
    suspend fun personPhotos(id: Long, limit: Int, offset: Int): List<Store.StoredFile> = io { withExtents(store.personFiles(id, limit, offset)) }

    /**
     * The people Home shows ([people]) who are in the file at [uri], most photos first, each with their picture; empty while
     * People is off or for a file nobody known is in.
     */
    @Throws(Throwable::class)
    suspend fun filePeople(uri: String): List<Person> = io {
        if (!prefs.value.recognizePeople) return@io emptyList()
        val file = store.fileByUri(uri) ?: return@io emptyList()
        val inFile = store.peopleInFile(file.id)
        if (inFile.isEmpty()) return@io emptyList()
        val shown = store.people().associateBy { it.id }
        inFile.mapNotNull { (id, _) -> shown[id] }
    }

    /** A blank [name] makes the person unnamed again. */
    @Throws(Throwable::class)
    suspend fun renamePerson(id: Long, name: String) = io {
        store.renamePerson(id, name)
        peopleChanged()
    }

    /** [from]'s photos become [into]'s; [from] goes. */
    @Throws(Throwable::class)
    suspend fun mergePeople(into: Long, from: Long) = io {
        store.mergePeople(into, from)
        peopleChanged()
    }

    /** The photo at [fileId] isn't of [person]: their face in it leaves them for good. */
    @Throws(Throwable::class)
    suspend fun notThisPerson(person: Long, fileId: Long) = io {
        store.notThisPerson(person, fileId)
        peopleChanged()
    }

    /** A file's text in reading order: what the in-app reader shows. Empty for files read by name only. */
    @Throws(Throwable::class)
    suspend fun fileText(fileId: Long): List<ChunkText> = io {
        store.chunkTexts(fileId).mapNotNull { c -> c.text?.let { ChunkText(c.ordinal, c.locator, it) } }
    }

    /** [fileText] of a file the index doesn't hold (one another app opened), read now as the indexer reads it. */
    @Throws(Throwable::class)
    suspend fun readText(file: SourceFile): List<ChunkText> = io {
        extractor.extract(file, store.profile() ?: textOnlyProfile)
            .mapIndexedNotNull { i, p -> p.contentText?.takeIf { it.isNotBlank() }?.let { ChunkText(i, p.locator, it) } }
    }

    /** [fileText] of the file at [uri] as one text, its parts a blank line apart; null when nothing inside was read. */
    @Throws(Throwable::class)
    suspend fun fileTextByUri(uri: String): String? = io {
        val id = store.fileByUri(uri)?.id ?: return@io null
        store.chunkTexts(id).mapNotNull { c -> c.text?.takeIf { it.isNotBlank() } }.joinToString("\n\n").ifEmpty { null }
    }

    /**
     * The pages (from 1, ascending) of the PDF at [uri] whose words hold every word of [query] that a highlight marks, or,
     * when no page holds them all, any of them; empty when none does or nothing inside was read.
     */
    @Throws(Throwable::class)
    suspend fun pdfMatchPages(uri: String, query: String): List<Int> = io {
        val id = store.fileByUri(uri)?.id ?: return@io emptyList()
        val words = matchWords(query)
        if (words.isEmpty()) return@io emptyList()
        matching(store.fileChunksForSearch(id), words).mapNotNull { Locator.pageOf(it.locator) }.distinct().sorted()
    }

    /**
     * The moments (ms from the start, ascending, at most [MAX_MATCH_MOMENTS]) of the video at [uri] that match [query]: the
     * ones whose words or labels hold it, as [pdfMatchPages] finds pages, then, with the model open, the frames closest
     * to it by meaning. Empty for a video with no moments read.
     */
    @Throws(Throwable::class)
    suspend fun videoMatchMoments(uri: String, query: String): List<Long> {
        val (timed, words) = io {
            val id = store.fileByUri(uri)?.id ?: return@io null
            store.fileChunksForSearch(id).filter { Locator.msOf(it.locator) != null } to matchWords(query)
        } ?: return emptyList()
        if (timed.isEmpty()) return emptyList()
        val byWords = if (words.isEmpty()) emptyList() else matching(timed, words)
        val text = searchText(query)
        val qv = if (text.isBlank() || noModel()) null else searchWith { it.queryVector(text) }
        val byMeaning = qv?.let { v ->
            val scored = timed.mapNotNull { c ->
                val vector = c.vector?.takeIf { c.visual && it.size == DIMS }
                val scale = c.scale
                if (vector == null || scale == null) null else c to dotInt8(vector, 0, v.bytes, v.scale, scale)
            }.sortedByDescending { it.second }
            val best = scored.firstOrNull()?.second ?: 0f
            if (best <= 0f) emptyList() else scored.takeWhile { it.second >= best - MOMENT_MARGIN }.take(MEANING_MOMENTS).map { it.first }
        }.orEmpty()
        return (byWords + byMeaning).mapNotNull { Locator.msOf(it.locator) }.distinct().take(MAX_MATCH_MOMENTS).sorted()
    }

    /** What [q] asks for beyond the filters it names ("invoice" of "invoice pdf last week"); [q] when that is all. */
    private fun searchText(q: String): String = QueryParser.parse(q, now(), zoneOffsetMs = zoneOffsetMs).text.ifBlank { q }.trim()

    /** The words of [q] to look for inside one file: those a highlight marks ([highlightTerms]), folded as the highlighter compares them. */
    private fun matchWords(q: String): List<String> = highlightTerms(searchText(q)).map(::foldWord).distinct()

    /** [chunks] whose words or labels hold every one of [words]; when none holds them all, those that hold any. */
    private fun matching(chunks: List<Store.SearchChunk>, words: List<String>): List<Store.SearchChunk> {
        fun holds(c: Store.SearchChunk, word: String) = listOfNotNull(c.text, c.labels).any { wordMatchRanges(it, listOf(word)).isNotEmpty() }
        return chunks.filter { c -> words.all { holds(c, it) } }.ifEmpty { chunks.filter { c -> words.any { holds(c, it) } } }
    }

    @Throws(Throwable::class)
    suspend fun fileCount(): Long = io { store.fileCount() }

    /**
     * One [suggestions] flow per file set while it is shared; racing first calls may each make one, and the last one
     * made is kept.
     */
    @Volatile
    private var sharedSuggestions = mapOf<Set<Long>?, Flow<List<String>>>()

    /**
     * Three things to search for from the content of [fileIds] (null: the newest files read), with document frequencies
     * from the newest [ContentSuggestions.FILES] files read plus [fileIds]; empty when there are not three good ones.
     * Again as files are read, at most once a second, while collected. Collectors of one file set share one
     * computation, and its term maps go [SUGGESTIONS_KEPT_MS] after the last one leaves. A failed read is logged and
     * answers empty, then the flow ends, as [watched] does: it never reaches a collector, and a screen waiting on
     * suggestions still draws.
     */
    fun suggestions(fileIds: Set<Long>? = null): Flow<List<String>> = sharedSuggestions[fileIds] ?: flow {
        val terms = ContentSuggestions(fileIds)
        store.countChanges().conflate().collect {
            terms.refresh(store.readContentVersions(ContentSuggestions.FILES, fileIds.orEmpty()), store::file) { id ->
                store.contentHead(id, ContentSuggestions.CHUNKS)
            }
            val found = terms.suggestions()
            emit(if (fileIds == null) recentChip()?.let { found.take(2) + it } ?: found else found)
            // Indexing writes many times a second; the next recount waits, then takes the latest state.
            delay(1.seconds)
        }
    }.catch {
        log("Suggestions failed", it)
        emit(emptyList())
    }.distinctUntilChanged()
        .flowOn(dispatchers.default)
        // Sharing stops a while after its last collector: the entry goes too, so file sets of screens gone aren't kept.
        .onCompletion { sharedSuggestions = sharedSuggestions - fileIds }
        .shareIn(background, SharingStarted.WhileSubscribed(SUGGESTIONS_KEPT_MS, replayExpirationMillis = 0), replay = 1)
        .also { sharedSuggestions = sharedSuggestions + (fileIds to it) }

    /**
     * A filter search the library answers ("photos from last week"): the first period and kind with three files, worded
     * as the parser reads it. Text chips are only words, and a photo has none; this one shows dates and kinds work.
     */
    private fun recentChip(): String? {
        for (date in listOf(DateFilter.Period(PeriodUnit.WEEK, last = true), DateFilter.Period(PeriodUnit.MONTH, last = true))) {
            for (kind in listOf(Kind.PHOTO, Kind.SCREENSHOT, Kind.PDF, Kind.VIDEO)) {
                val chip = Words.strings.filterQuery(kind, date)
                val p = QueryParser.parse(chip, now(), zoneOffsetMs = zoneOffsetMs)
                if (store.captured(p.kinds, p.from ?: continue, p.to ?: continue, false, 3).size == 3) return chip
            }
        }
        return null
    }

    /** The kinds whose insides are read: the Settings switches, cut to what this phone can read. Others are found by name. */
    fun readInside(): Set<Kind> = _prefs.value.kinds intersect readableKinds

    /** The kinds this phone can read inside, and so the switches Settings shows. */
    val readableKinds: Set<Kind> get() = if (textOnly) textOnlyKinds else Kind.entries.toSet() - setOf(Kind.OTHER, Kind.AUDIO)

    @Throws(Throwable::class)
    suspend fun dismissCaughtUp() = updatePrefs { it.dismissCaughtUp() }

    @Throws(Throwable::class)
    suspend fun storedFile(uri: String): Store.StoredFile? = io { store.fileByUri(uri)?.let { withExtents(listOf(it)).first() } }

    private val _fileRevision = MutableStateFlow(0L)
    val fileRevision: StateFlow<Long> = _fileRevision.asStateFlow()

    /**
     * Holds the index lock across the platform rename and index update so no batch or plan replaces the file id meanwhile.
     * A running batch stops within one file instead of holding the person's rename until it ends (up to 8 minutes); its
     * file's attempt is given back and the platform runs the next batch as usual ([NextRun.SOON]).
     */
    @Throws(Throwable::class)
    suspend fun renameFile(uri: String, operation: (SourceFile) -> SourceFile?): SourceFile? = io {
        cancelBatch()
        indexLock.withLock {
            val old = store.fileByUri(uri)?.file ?: return@withLock null
            val changed = operation(old) ?: return@withLock null
            renamedFileLocked(uri, changed.name, changed.uri, changed.modifiedAt)
        }
    }

    private suspend fun renamedFileLocked(uri: String, name: String, newUri: String, modifiedAt: Long): SourceFile? {
        val file = sync.rename(uri, name, newUri, modifiedAt) ?: return null
        _state.update { it.copy(recentFiles = it.recentFiles.map { old -> if (old.uri == uri) file else old }) }
        _starred.value = store.starredUris()
        _fileRevision.update { it + 1 }
        libraryChanged()
        return file
    }

    /** Stops a running batch first, as [renameFile] does. */
    @Throws(Throwable::class)
    suspend fun deletedFiles(uris: List<String>) = io {
        cancelBatch()
        indexLock.withLock {
            sync.remove(uris)
            _fileRevision.update { it + 1 }
            libraryChanged()
            reconcileRecentFiles()
            _starred.value = store.starredUris()
        }
    }

    // --- Browse ---

    private fun visibleExtent(extent: ReadExtent): ReadExtent? = if (!noModel()) {
        extent
    } else {
        when (extent) {
            ReadExtent.DEEPENING, ReadExtent.MEANING_LIMITED -> null
            ReadExtent.FIRST_PART_DEEPENING, ReadExtent.FIRST_PART_MEANING_LIMITED -> ReadExtent.FIRST_PART
            else -> extent
        }
    }

    private fun withExtents(files: List<Store.StoredFile>): List<Store.StoredFile> {
        val extents = store.readExtents(files.map { it.id })
        return files.map { file -> file.copy(extent = extents[file.id]?.let(::visibleExtent)) }
    }

    @Throws(Throwable::class)
    suspend fun files(kind: Kind?, folder: String?, sort: Store.Sort, limit: Int, offset: Int): List<Store.StoredFile> =
        io { withExtents(store.files(kind, folder, sort, limit, offset)) }

    /** The photos and videos taken from [from] to [to] (ms, both ends in), oldest first: what a year card of On this day opens. */
    @Throws(Throwable::class)
    suspend fun filesTakenBetween(from: Long, to: Long, limit: Int, offset: Int): List<Store.StoredFile> =
        io { withExtents(store.filesTakenBetween(from, to, limit, offset)) }

    @Throws(Throwable::class)
    suspend fun folders(): List<Pair<String, Long>> = io { store.folders() }

    /** The folders directly under [parent] (null: the top), as [folderChildren] sets them out. */
    @Throws(Throwable::class)
    suspend fun subfolders(parent: String?): List<FolderNode> = io { folderChildren(store.folders(), parent) }

    @Throws(Throwable::class)
    suspend fun duplicates(minSize: Long): List<DuplicateGroup> = io { DuplicateFinder(store, hasher).find(minSize) }

    /**
     * Of [selected], the copies that still match the file kept in their group (its first unselected one), read again
     * now; only these may be deleted. A group with no kept file gives none. A group that no longer matches loses its
     * cached hashes, so the next scan reads it afresh.
     */
    @Throws(Throwable::class)
    suspend fun verifiedCopies(groups: List<DuplicateGroup>, selected: Set<String>): List<String> = io {
        val finder = DuplicateFinder(store, hasher)
        groups.flatMap { g ->
            val copies = g.files.map { it.uri }.filter { it in selected }
            val keep = g.files.firstOrNull { it.uri !in selected } ?: return@flatMap emptyList()
            finder.stillCopies(keep.uri, copies).also { if (it.size < copies.size) store.clearHashes(g.files.map { f -> f.uri }) }
        }
    }

    @Throws(Throwable::class)
    suspend fun skipped(limit: Int): List<Store.StoredFile> = io { store.skipped(limit, store.prefs().kinds intersect readableKinds) }

    @Throws(Throwable::class)
    suspend fun retrySkipped() = io { store.retrySkipped() }

    @Throws(Throwable::class)
    suspend fun requeue(kinds: Set<Kind>) = io { store.requeue(kinds) }

    /** The file explorer's folders directly under [parent] (null: the top), as [folderTree] sets them out and orders them. */
    @Throws(Throwable::class)
    suspend fun folderTree(parent: String? = null, sort: FolderSort = FolderSort.SMART): List<FolderNode> =
        io { app.retriever.core.folderTree(store.folderSummaries(), parent, sort, appLabel = appLabel) }

    /** The path bar's steps to [path], an app's media wrappers joined under its name, as [folderBreadcrumbs] sets them. */
    @Throws(Throwable::class)
    suspend fun folderBreadcrumbs(path: String): List<FolderBreadcrumb> = io { app.retriever.core.folderBreadcrumbs(path, store.folderSummaries(), appLabel) }

    /** The kinds of the files directly in [folder]. */
    @Throws(Throwable::class)
    suspend fun folderKinds(folder: String): Set<Kind> = io { store.folderKinds(folder) }

    /** Bumped when a file or folder is asked for, so a running batch takes its queue again with them first. */
    private val queueVersion = MutableStateFlow(0L)

    /** "Read this next": the file at [uri], still to read or given up on, goes to the front of the reading queue. */
    @Throws(Throwable::class)
    suspend fun prioritizeFile(uri: String) = io { prioritized(store.prioritizeFile(uri, now())) }

    /** [prioritizeFile] for every file in [folder] and below it. */
    @Throws(Throwable::class)
    suspend fun prioritizeFolder(folder: String) = io { prioritized(store.prioritizeFolder(folder, now())) }

    private fun prioritized(files: Long) {
        if (files == 0L) return
        queueVersion.update { it + 1 }
        notifyChanged()
        _fileRevision.update { it + 1 }
    }

    /** Photos that look nearly the same, taken close together; see [SimilarPhotosFinder]. */
    @Throws(Throwable::class)
    suspend fun findSimilarPhotos(): List<SimilarGroup> = io { SimilarPhotosFinder(store).find() }

    private suspend fun <T> io(block: suspend () -> T): T = withContext(dispatchers.io) { block() }

    // --- Calibration ---

    /** Tuning ignores the file schedule, but shares pause, safety and a session's battery floor. */
    fun calibrationBlocker(): StopReason? {
        val device = monitor.state()
        return ReadingPolicy.resourceBlocker(store.prefs(), device, batteryIsLow(device), ReadingPolicy.RESUMED_BATTERY_FLOOR)
    }

    private fun checkCalibrationResources() {
        calibrationBlocker()?.let { throw CalibrationDeferred(it) }
    }

    /**
     * Tunes once more when a Tune turned the GPU down without a crash (a Pixel 8 Pro's first tune did, then passed it twice),
     * so one bad measure doesn't keep a phone on CPU. Only hidden on a charger, and once per phone. Null when not due.
     */
    @Throws(Throwable::class)
    suspend fun retestGpuIfDue(samples: suspend () -> Samples): CalibrationResult? {
        val due = io {
            val p = store.profile()
            !textOnly && !uiVisible && monitor.state().pluggedIn && readingBlocker() == null &&
                p != null && p.backend == Backend.CPU && p.gpuError != null &&
                store.meta(GPU_RETESTED) != "1" && modelReady(requiredBuild.value)
        }
        if (!due) return null
        io { store.setMeta(GPU_RETESTED, "1") }
        log("Tune turned the GPU down before; measuring it once more", null)
        try {
            return calibrate(samples(), tuneAgain = true)
        } catch (e: CancellationException) {
            withContext(NonCancellable) { io { store.setMeta(GPU_RETESTED, "0") } }
            throw e
        }
    }

    @Throws(Throwable::class)
    suspend fun calibrate(samples: Samples, tuneAgain: Boolean): CalibrationResult {
        check(!textOnly) { "This phone has too little memory for the model, so there is nothing to tune: Retriever searches file names and text." }
        checkCalibrationResources()
        cancelBatch()
        // Holding the model lock keeps searches keyword-only meanwhile, so two copies of the model never load.
        return indexLock.withLock {
            // Names first: finding files by name needs no model, and a first tune holds reading for a minute or, where the GPU
            // falls back to WebGPU, far longer. The reading itself waits, so it can't slow what the tune measures.
            io { sync.syncUnlessRunning()?.let(::synced) }
            checkCalibrationResources()
            model.lock.withLock {
                io {
                    model.closeLocked()
                    calibrateLocked(samples, tuneAgain)
                }
            }
        }
    }

    private suspend fun calibrateLocked(samples: Samples, tuneAgain: Boolean): CalibrationResult {
        reload()
        if (tuneAgain) model.clearGpuUnsafe()
        model.checkUnfinishedOpens()
        val build = requiredBuild.value
        val stored = store.profile()
        val result = try {
            model.countedOpen {
                Calibration(model.measurable(), frames = frames, visible = {
                    uiVisible
                }, checkResources = ::checkCalibrationResources).run(samples, build, probe.ramGb)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (build.isNpu) model.npuFailedOnce(build, e)
            throw e
        }
        log(
            "Tune: " + result.backends.joinToString("; ") {
                "${it.backend} image ${it.imageMs?.toInt()} ms, query ${it.queryMs?.toInt()} ms, frame gap ${it.maxFrameGapMs.toInt()} ms" +
                    if (it.ok) "" else " (failed: ${it.error})"
            } + "; chose ${result.chosen}",
            null,
        )
        // Measured at the reference vision tokens; Tune again keeps the stored ones, or every vector would be stale.
        currentCoroutineContext().ensureActive()
        checkCalibrationResources()
        val profile = if (tuneAgain && stored != null) result.profile.copy(visionTokens = stored.visionTokens) else result.profile
        applyProfile(stored, profile)
        selectPace(factory.profileNow(profile, uiVisible))
        val vision = factory.profileNow(profile, uiVisible).visionBackend
        speedBook.update { it.copy(photoSeedMs = if (vision == Backend.CPU) profile.cpuImageMs else profile.gpuImageMs) }
        saveBook()
        return result.copy(profile = profile)
    }

    /** Stores [profile]; settings still at [stored]'s defaults take its defaults, and files read under the old ones are read again. */
    private fun applyProfile(stored: DeviceProfile?, profile: DeviceProfile) {
        store.setProfile(profile)
        if (!store.hasPrefs()) {
            store.updatePrefs { Prefs.defaultFor(profile) }
        } else if (stored == null) {
            // First tune after an earlier write (mobile data, the welcome tap): each field still untouched takes the tier default.
            store.updatePrefs { it.retuned(null, profile) }
        } else if (stored.tier != profile.tier) {
            val old = store.prefs()
            val new = store.updatePrefs { it.retuned(stored, profile) }
            rereadAfterRetune(old, stored, new, profile).takeIf { it.isNotEmpty() }?.let(store::requeue)
        }
        reload()
    }

    private val photoMs = ArrayDeque<Double>()

    /**
     * Calibration times one moment, and whatever else runs then (an install, a sync) only ever slows the model down.
     * So when photos read while indexing are fast enough for a higher tier, the phone moves up. Never down: Tune again
     * does that. Vision tokens stay, or every vector would be stale.
     */
    private fun retierFrom(m: FileMetric) {
        if (textOnly || !m.ok || m.file.kind != Kind.PHOTO || m.pieces != 1 || m.embedMs <= 0) return
        photoMs.addLast(m.embedMs)
        if (photoMs.size > RETIER_WINDOW) photoMs.removeFirst()
        if (photoMs.size < RETIER_WINDOW) return
        val stored = store.profile() ?: return
        val ms = photoMs.sorted()[RETIER_WINDOW / 2]
        val seen = Tiers.profileFor(ms, probe.ramGb, stored.backend, stored.model, stored.maxTokens)
        if (seen.tier >= stored.tier) return
        log("Photos read in ${ms.toInt()} ms each, faster than tuning measured: ${stored.tier} to ${seen.tier}", null)
        photoMs.clear()
        applyProfile(
            stored,
            stored.copy(tier = seen.tier, videoFrameEverySec = seen.videoFrameEverySec, audio = seen.audio, bulkOnlyWhenCharging = seen.bulkOnlyWhenCharging),
        )
    }

    internal companion object {
        const val RECENT_FILES = 24

        /** [videoMatchMoments]: the most moments it gives, the most it adds by meaning, and how far below the closest frame those may be. */
        const val MAX_MATCH_MOMENTS = 12
        const val MEANING_MOMENTS = 3
        const val MOMENT_MARGIN = 0.02f

        /** A batch waits this long for a reader or People's model downloading; then it rests and looks again. */
        val DOWNLOAD_WAIT = 2.minutes

        val DOWNLOAD_POLL = 2.seconds

        /** Reads again of a watched read failing in a row (1 + 2 + 4 + 8 + 16 s apart) before its sharing ends. */
        private const val WATCH_RETRIES = 5

        /** How long [suggestions] keep sharing after the last collector leaves, so a rotation or a quick trip away recounts nothing. */
        const val SUGGESTIONS_KEPT_MS = 5_000L
        const val LARGE_FILE = 100L * 1024 * 1024

        const val GPU_RETESTED = "gpu_retested"

        /** Long enough for a cancelled batch to unwind, short enough that a waiting job never nears its 10 minute limit. */
        val LOCK_WAIT = 30.seconds
        const val SPEED_KEY = "speed_by_kind_CPU_CPU"
        private const val REVIEW_OPENS = "review_opens"
        private const val REVIEW_ASKED_AT = "review_asked_at_ms"
        const val BG_SPEED_KEY = "bg_speed"
        const val SAVE_EVERY_MS = 30_000L

        /** The short read's plan, and the hard cap of its batch (onboarding §3.2). */
        val TASTE_BUDGET = 90.seconds
        val TASTE_BATCH = 120.seconds

        /** Photos whose median read time can move the tier up; an odd quick one alone can't. */
        const val RETIER_WINDOW = 5

        fun nextRunFor(reason: StopReason, changedSinceSync: Boolean): NextRun = when (reason) {
            StopReason.BUDGET -> NextRun.SOON
            StopReason.HOT -> NextRun.AFTER_COOLDOWN
            StopReason.POWER_SAVE -> NextRun.DONE
            StopReason.UNPLUGGED -> NextRun.WHEN_CHARGING
            StopReason.DONE -> if (changedSinceSync) NextRun.SOON else NextRun.DONE
            StopReason.PAUSED, StopReason.MANUAL -> NextRun.DONE
            StopReason.LOW_BATTERY, StopReason.CHARGING_UP -> NextRun.WHEN_CHARGING
            StopReason.DISK_FULL -> NextRun.RETRY
        }
    }
}
