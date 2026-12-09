package app.retriever.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class ReadingContractTest {
    /** A store whose first full scan is written, so its counts are whole ([ReadingProgress.counted]). */
    private fun scanned() = newStore().also { it.setMeta(LAST_FULL_SCAN_KEY, "1") }

    @Test fun keywordReadingCountsAsReadAndWaitingForMeaningIsSeparate() {
        val store = scanned()
        val files = listOf(testFile("a.txt"), testFile("b.jpg", Kind.PHOTO), testFile("c.jpg", Kind.PHOTO), testFile("d.txt"))
        store.upsertFiles(files)
        val (a, b, c, d) = files.map { store.fileByUri(it.uri)!!.id }
        val vector = Vector.of(FloatArray(DIMS) { 1f }, SIG)
        store.replaceChunks(a, listOf(Store.NewChunk(1, "", "words", null)))
        store.replaceChunks(b, listOf(Store.NewChunk(1, "img", null, null, labels = "beach", visual = true)))
        store.replaceChunks(c, listOf(Store.NewChunk(1, "img", null, null, visual = true)))
        store.replaceChunks(d, listOf(Store.NewChunk(1, "", "head", vector), Store.NewChunk(2, "", "tail", null)))
        val kinds = setOf(Kind.DOC, Kind.PHOTO)

        val keyword = store.countsNow(includeTails = false, kinds = kinds).progress
        assertEquals(ReadingProgress(read = 3, nameOnly = 1), keyword, "text and labels are read without a model")
        val model = store.countsNow(kinds = kinds).progress
        assertEquals(ReadingProgress(read = 2, partlyRead = 1, nameOnly = 1, laterPasses = 1, meaningWaiting = 3, meaningNameOnly = 1), model)
        assertEquals(keyword.contentRead, model.contentRead, "the meaning upgrade never moves files out of C = F + P")
        assertEquals(1L to 4L, model.meaningDone to model.meaningTotal, "c waits outside C, so it counts in the total: never 0 of 3")

        store.setTailAttempts(store.tailChunksIn(listOf(a)).single().id, 3)
        val exhausted = store.countsNow(kinds = kinds).progress
        assertEquals(ReadingProgress(read = 1, partlyRead = 2, nameOnly = 1, laterPasses = 1, meaningWaiting = 2, meaningNameOnly = 1), exhausted)
    }

    @Test fun realOutcomesPartitionMetadataFailuresTailsAndDisabledKinds() {
        val store = scanned()
        val files = (1..9).map { testFile("$it.txt", if (it == 9) Kind.AUDIO else Kind.DOC) }
        store.upsertFiles(files)
        val ids = files.map { store.fileByUri(it.uri)!!.id }
        val vector = Vector.of(FloatArray(DIMS) { 1f }, SIG)
        store.replaceChunks(ids[0], listOf(Store.NewChunk(1, "", "words", vector)))
        // A long file whose tail still waits for a vector beside its embedded head.
        store.replaceChunks(ids[1], listOf(Store.NewChunk(1, "", "head", vector), Store.NewChunk(2, "", "words", null)))
        store.replaceChunks(ids[2], listOf(Store.NewChunk(1, "", "words", vector)), partial = true)
        store.replaceChunks(ids[3], listOf(Store.NewChunk(0, "", null, vector)))
        store.replaceChunks(ids[4], emptyList())
        store.markFailed(ids[5], 3)
        val c = store.countsNow(ids.take(7), kinds = setOf(Kind.DOC)).progress
        assertEquals(ReadingProgress(1, 2, 1, 1, 3, 1, 1, true), c)
        assertEquals(9, c.libraryTotal)
        assertEquals(3, c.contentRead)
        store.setTailAttempts(store.tailChunks(10).single().id, 3)
        assertEquals(ReadExtent.MEANING_LIMITED, store.readExtents(listOf(ids[1]))[ids[1]])
        val exhausted = store.countsNow().progress
        assertEquals(2, exhausted.partlyRead)
        assertEquals(0, exhausted.laterPasses)
        store.upsertFiles(listOf(files[0].copy(modifiedAt = 2)))
        assertEquals(2, store.countsNow().progress.contentRead, "an old revision's content is gone immediately")
        store.removeFiles(listOf(files[2].uri))
        assertEquals(8, store.countsNow().progress.libraryTotal)
    }

    @Test fun defaultsMigrateWithoutChangingExistingChoicesOrRetuningThem() {
        val store = newStore()
        assertEquals(ReadingSchedule.CHARGING, store.prefs().automaticReading)
        store.setMeta("prefs", "{}")
        assertEquals(ReadingSchedule.BATTERY, store.prefs().automaticReading)
        store.setMeta("prefs", "{\"onlyWhileCharging\":true}")
        assertEquals(ReadingSchedule.CHARGING, store.prefs().automaticReading)
        store.updatePrefs { it.withSchedule(ReadingSchedule.MANUAL) }
        assertEquals(ReadingSchedule.MANUAL, store.prefs().retuned(PROFILE, PROFILE.copy(tier = Tier.LIGHT)).automaticReading)
    }

    @Test fun sessionEndPauseAndNotNowPersistAcrossFacadeHandoffs() = runBlocking {
        val file = testFile("words.txt")
        val store = newStore(Signature.of(ModelVariant.M740.generic, PROFILE.visionTokens, PROFILE.maxTokens)).also { it.setProfile(PROFILE) }
        val monitor = FakeMonitor(DeviceState(8.0, false, 80, Thermal.NONE))
        fun facade() = testRetriever(store, listOf(file), FakeExtractor(mapOf(file.name to listOf(textPiece("words")))), monitor = monitor).apply {
            uiVisible =
                true
        }
        val first = facade()
        first.startProcessing(false)
        val active = store.prefs().started
        val second = facade()
        second.refreshSetUp()
        assertEquals(active, second.prefs.value.started)
        second.endReadNowSession()
        assertEquals(NextRun.WHEN_CHARGING, second.indexBatch(1.minutes))
        assertFalse(store.prefs().started)
        second.startProcessing(false)
        second.pause()
        assertFalse(store.prefs().started)
        val third = facade()
        third.refreshSetUp()
        assertTrue(third.prefs.value.paused)
        third.resume()
        assertEquals(NextRun.WHEN_CHARGING, third.indexBatch(1.minutes))
        third.planTaste()
        store.setFlag(TASTE_DECIDED_KEY)
        third.pause()
        third.refreshSetUp()
        assertEquals(NextRun.DONE, third.taste())
        assertEquals(StopReason.PAUSED, third.state.value.lastStop)
        assertTrue(third.searchNames("words").hits.isNotEmpty(), "Pause keeps name updates alive")
    }

    /** Start processing intent is seen at once without claiming a reader is running; counts remain live. */
    @Test fun theStatusLineShowsStartIntentAtOnceAndCountsLive() = runBlocking {
        val store = newStore().also { it.setProfile(PROFILE) }
        val files = (1..4).map { testFile("$it.txt") }
        store.upsertFiles(files)
        store.setMeta(LAST_FULL_SCAN_KEY, "1")
        store.replaceChunks(store.fileByUri(files[0].uri)!!.id, listOf(Store.NewChunk(1, "", "words", null)))
        val unplugged = FakeMonitor(DeviceState(8.0, false, 80, Thermal.NONE))
        fun facade() = testRetriever(store, files, FakeExtractor(), monitor = unplugged)
        val first = facade().apply { refreshSetUp() }
        val waiting = first.readingStatus().first()
        assertEquals(
            listOf("Paused · continues when you plug in", "1 of 4 files processed", "Retriever carries on when your phone is charging.", 1L, 4L),
            listOf(waiting.title, waiting.count, waiting.detail, waiting.done, waiting.total),
        )
        first.startProcessing(false)
        val tapped = first.readingStatus().first { it.phase == ReadingPhase.WAITING }
        assertEquals(Words.strings.processingYourFiles to StatusAction.PAUSE, tapped.title to tapped.action)
        assertFalse(tapped.active)

        // Four new files reach a collector already watching: 1 of 8, with no relaunch or new subscription.
        val lines = Channel<ReadingStatus>(Channel.UNLIMITED)
        val watching = launch(Dispatchers.Default) { first.readingStatus().collect { lines.send(it) } }
        suspend fun next(count: String) = withTimeout(5_000) {
            var s: ReadingStatus
            do {
                s = lines.receive()
            } while (s.count != count)
            s
        }
        next("1 of 4 files processed")
        store.upsertFiles((5..8).map { testFile("$it.txt") })
        assertEquals(1L to 8L, next("1 of 8 files processed").let { it.done to it.total })
        watching.cancel()
        val second = facade().apply { refreshSetUp() }
        second.endReadNowSession()
        assertEquals("Paused · continues when you plug in" to 8L, second.readingStatus().first().let { it.title to it.total })
    }

    @Test fun lostAndroidSessionOffersResumeWithoutClaimingProcessing() = runBlocking {
        val store = scanned().also { it.setProfile(PROFILE) }
        val file = testFile("waiting.txt")
        store.upsertFiles(listOf(file))
        store.updatePrefs { it.withSchedule(ReadingSchedule.BATTERY) }
        val r = testRetriever(store, listOf(file), FakeExtractor(), monitor = FakeMonitor(DeviceState(8.0, false, 80, Thermal.NONE)))
        r.startProcessing(false)
        r.endReadNowSession()
        val fresh = testRetriever(store, listOf(file), FakeExtractor(), monitor = FakeMonitor(DeviceState(8.0, false, 80, Thermal.NONE)))
        fresh.refreshSetUp()
        val status = fresh.readingStatus().first()
        assertEquals(ReadingPhase.WAITING to StatusAction.RESUME, status.phase to status.action)
        assertFalse(status.active)
    }

    @Test fun demoAtSixtyPercentCanPrepareAndReadButDoesNotStartTheFullLibrary() = runBlocking {
        val store = scanned().also { it.setProfile(PROFILE) }
        val files = listOf(testFile("demo.txt"), testFile("later.txt"))
        store.upsertFiles(files)
        store.setTaste(listOf(store.fileByUri(files[0].uri)!!.id))
        val monitor = FakeMonitor(DeviceState(8.0, false, 60, Thermal.NONE, screenOn = true))
        val r = testRetriever(store, files, FakeExtractor(mapOf("demo.txt" to listOf(textPiece("demo words")))), monitor = monitor).apply { uiVisible = true }
        r.refreshSetUp()
        assertEquals(StopReason.UNPLUGGED, r.readingBlocker(), "unowned automatic demo work uses seventy-five")
        val session = r.startProcessing(true)
        assertEquals(50, ReadingPolicy.batteryFloor(r.prefs.value))
        assertEquals(null, r.readingBlocker())
        assertEquals(null, r.calibrationBlocker())
        r.indexBatch(1.minutes)
        assertEquals(1L, store.countsNow().progress.contentRead)
        r.commitScope()
        r.endReadNowSession(session)
        val fullLibrary = r.readingStatus().first()
        assertEquals(StatusAction.RESUME, fullLibrary.action, "access Continue was a previous explicit run, independent of demo counts")
        assertEquals(StopReason.UNPLUGGED, r.readingBlocker(), "the automatic preference resumes after the demo")
        monitor.state = monitor.state.copy(thermal = Thermal.SEVERE)
        assertEquals(StopReason.HOT, r.calibrationBlocker())
    }

    /** Android keeps the process across a language change: a line nothing else moves is drawn again in the new words. */
    @Test fun aLanguageChangeRedrawsAnIdleLine() = runBlocking {
        val store = newStore().also { it.setProfile(PROFILE) }
        val files = (1..4).map { testFile("$it.txt") }
        store.upsertFiles(files)
        store.setMeta(LAST_FULL_SCAN_KEY, "1")
        val unplugged = FakeMonitor(DeviceState(8.0, false, 80, Thermal.NONE))
        val r = testRetriever(store, files, FakeExtractor(), monitor = unplugged).apply { refreshSetUp() }
        val lines = Channel<ReadingStatus>(Channel.UNLIMITED)
        val watching = launch(Dispatchers.Default) { r.readingStatus().collect { lines.send(it) } }
        try {
            assertEquals("Paused · continues when you plug in", withTimeout(5_000) { lines.receive() }.title)
            Words.language = Language.DE
            val german = Language.DE.strings.stopCopy(StopReason.UNPLUGGED, DeviceWords.ANDROID)
            withTimeout(5_000) {
                do {
                    val line = lines.receive()
                } while (line.title != german)
            }
        } finally {
            Words.language = Language.EN
            watching.cancel()
        }
    }

    /**
     * "Getting ready…" until the first full scan is written, then the count, without a relaunch. The scan's end is a
     * meta write, which countChanges never sees; the sync's own signal ([Retriever.synced]) wakes the line. This run also
     * re-reads for other reasons, so it pins the outcome, not that signal alone.
     */
    @Test fun theLineCountsOnceTheFirstFullScanIsWritten() = runBlocking {
        val store = newStore().also { it.setProfile(PROFILE) }
        val files = (1..4).map { testFile("$it.txt") }
        store.upsertFiles(files)
        val unplugged = FakeMonitor(DeviceState(8.0, false, 80, Thermal.NONE))
        val r = testRetriever(store, files, FakeExtractor(), monitor = unplugged).apply { refreshSetUp() }
        val lines = Channel<ReadingStatus>(Channel.UNLIMITED)
        val watching = launch(Dispatchers.Default) { r.readingStatus().collect { lines.send(it) } }
        assertEquals("Getting ready…", withTimeout(5_000) { lines.receive() }.title)
        r.indexBatch(1.minutes) // its sync is the first full scan, and every row is already in
        val counted = withTimeout(5_000) {
            var s: ReadingStatus
            do {
                s = lines.receive()
            } while (s.phase == ReadingPhase.COUNTING)
            s
        }
        assertEquals("0 of 4 files processed", counted.count)
        watching.cancel()
    }

    /** Heat and power saving pause work without consuming the person’s request or host. */
    @Test fun heatAndPowerSavingPreserveTheExplicitSession() = runBlocking {
        for (platform in Platform.entries) {
            for (hot in listOf(false, true)) {
                val store = newStore().also { it.setProfile(PROFILE) }
                val monitor = FakeMonitor(DeviceState(8.0, true, 80, Thermal.NONE))
                val r = testRetriever(store, listOf(testFile("a.txt")), FakeExtractor(), probe = PIXEL.copy(platform = platform), monitor = monitor)
                r.uiVisible = true
                r.startProcessing(false)
                monitor.state = monitor.state.copy(thermal = if (hot) Thermal.SEVERE else Thermal.NONE, powerSave = !hot)
                r.indexBatch(1.minutes)
                assertTrue(store.prefs().started, "$platform, hot $hot")
                assertEquals(if (hot) StopReason.HOT else StopReason.POWER_SAVE, r.state.value.lastStop)
            }
        }
    }

    @Test fun failedSampleNeverUnlocksOrSendsReadyAndNoticeIsClaimedOnce() = runBlocking {
        val store = newStore()
        val file = testFile("a.txt")
        store.upsertFiles(listOf(file))
        val id = store.fileByUri(file.uri)!!.id
        store.setTaste(listOf(id))
        val r = testRetriever(store, listOf(file), FakeExtractor())
        store.markFailed(id, 3)
        assertEquals(0, r.tasteProgress().first().read)
        assertFalse(r.claimSampleNotification())
        store.replaceChunks(id, listOf(Store.NewChunk(1, "", "read content", null)))
        assertTrue(r.claimSampleNotification())
        assertFalse(testRetriever(store, listOf(file), FakeExtractor()).claimSampleNotification())
    }

    @Test fun noAccessDropsTheCountButRetainsPreferences() = runBlocking {
        val store = newStore()
        val file = testFile("private.txt")
        store.upsertFiles(listOf(file))
        store.replaceChunks(store.fileByUri(file.uri)!!.id, listOf(Store.NewChunk(1, "", "content", null)))
        val r = testRetriever(store, listOf(file), FakeExtractor(), platformReady = { false })
        r.pause()
        r.clearUnavailableLibrary()
        assertEquals(0, r.counts().first().progress.libraryTotal)
        assertTrue(r.prefs.value.paused)
        assertTrue(r.searchNames("private").hits.isEmpty())
    }

    /** The worker decides "no access" before a minute's model download; access given meanwhile keeps what setup scanned. */
    @Test fun accessGivenBeforeTheClearKeepsTheLibrary() = runBlocking {
        val store = newStore()
        val file = testFile("kept.txt")
        store.upsertFiles(listOf(file))
        testRetriever(store, listOf(file), FakeExtractor(), platformReady = { true }).clearUnavailableLibrary()
        assertEquals(setOf(file.uri), store.knownUris())
    }

    /** A MediaStore-like source lists only what changed since a token, so a cleared library must not resume from it. */
    @Test fun aClearedLibraryIsListedAgainByTheNextSync() = runBlocking {
        val store = newStore()
        val file = testFile("back.txt")
        val source = object : FileSource {
            override suspend fun changes(since: String?) = if (since == null) {
                Changes(listOf(file), emptyList(), "generation 1", isFullScan = true)
            } else {
                Changes(emptyList(), emptyList(), since)
            }
        }
        val sync = LibrarySync(store, source, now = { 0L })
        sync.sync()
        sync.clear()
        sync.sync()
        assertEquals(setOf(file.uri), store.knownUris())
    }

    @Test fun aCapAndQueuedMeaningWorkRemainSeparateFacts() {
        val store = scanned()
        val file = testFile("long.txt")
        store.upsertFiles(listOf(file))
        val id = store.fileByUri(file.uri)!!.id
        val head = Store.NewChunk(1, "", "head", Vector.of(FloatArray(DIMS) { 1f }, SIG))
        store.replaceChunks(id, listOf(head, Store.NewChunk(2, "", "content", null)), partial = true)
        assertEquals(ReadExtent.FIRST_PART_DEEPENING, store.readExtents(listOf(id))[id])
        assertEquals(1, store.countsNow().progress.partlyRead)
        assertEquals(1, store.countsNow().progress.laterPasses)
        // Read without the model: the cap stays Partly read and the vectors wait for the meaning upgrade.
        store.replaceChunks(id, listOf(Store.NewChunk(1, "", "content", null)), partial = true)
        assertEquals(ReadingProgress(partlyRead = 1, meaningWaiting = 1), store.countsNow().progress)
    }

    @Test fun aFailedRereadWithUsableContentStaysPartial() {
        val store = newStore()
        val file = testFile("again.txt")
        store.upsertFiles(listOf(file))
        val id = store.fileByUri(file.uri)!!.id
        store.replaceChunks(id, listOf(Store.NewChunk(1, "", "content", Vector.of(FloatArray(DIMS) { 1f }, SIG))))
        store.markFailed(id, 1)
        assertTrue(store.countsNow().progress.unfinished, "a queued reread must prevent completion even with usable content")
        assertEquals(1, store.countsNow().progress.rereads)
        store.markFailed(id, 3)
        val progress = store.countsNow().progress
        assertEquals(1, progress.partlyRead)
        assertEquals(0, progress.read)
        assertEquals(0, progress.couldntRead)
        assertTrue(store.skipped(50).isEmpty(), "usable content is not in the Couldn’t read disclosure")
        assertEquals(1, progress.contentRead)
    }

    @Test fun pendingFilesCannotStarveQueuedMeaningWork() = runBlocking {
        val store = newStore()
        val files = (0..10).map { testFile("$it.txt") }
        store.upsertFiles(files)
        val first = store.fileByUri(files[0].uri)!!.id
        store.replaceChunks(first, listOf(Store.NewChunk(1, "", "earlier words", null)))
        var heads = 0
        var served = false
        val engine = IndexEngine(
            store,
            FakeExtractor(files.associate { it.name to listOf(textPiece("new words")) }),
            FakeEmbedder(),
            FakeMonitor(),
            settingsOf(),
            onFile = { if (++heads == 9) served = store.tailChunkCount() == 0L },
        )
        engine.runBatch(1.minutes, requireCharging = false, deepen = true)
        assertTrue(served, "a tail opportunity is reserved before all first passes finish")
    }

    @Test fun aLargeSampleCountsEachRevisionOnceAcrossSqlParameterBatches() {
        val store = newStore()
        store.upsertFiles((1..1501).map { testFile("$it.txt") })
        val ids = store.pending(1001).map { it.id }
        val counts = store.countsNow(ids)
        assertEquals(1501, counts.progress.libraryTotal)
        assertEquals(1001, counts.progress.scheduled)
        assertEquals(500, counts.progress.notScheduled)
        assertEquals(1001, counts.sampleProgress?.libraryTotal)
    }

    @Test fun endingAnOwnedSessionCancelsSuspendedExtractionAtASafeBoundary() = runBlocking {
        val store = newStore(Signature.of(ModelVariant.M740.generic, PROFILE.visionTokens, PROFILE.maxTokens)).also { it.setProfile(PROFILE) }
        val file = testFile("slow.pdf", Kind.PDF)
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val extractor = object : Extractor {
            override suspend fun extract(file: SourceFile, profile: DeviceProfile): List<Piece> {
                entered.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
        }
        val r =
            testRetriever(
                store,
                listOf(file),
                extractor,
                probe = PIXEL.copy(platform = Platform.IOS),
                monitor = FakeMonitor(DeviceState(8.0, false, 80, Thermal.NONE)),
            )
        val session = r.startProcessing(false)
        val batch = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).async { r.indexBatch(1.minutes, expectedSession = session) }
        kotlinx.coroutines.withTimeout(3_000) { entered.await() }
        assertTrue(r.endReadNowSession(session))
        val next = kotlinx.coroutines.withTimeout(3_000) { batch.await() }
        assertTrue(entered.isCompleted)
        assertEquals(NextRun.WHEN_CHARGING, next)
        assertFalse(store.prefs().started)
        assertEquals(0, store.fileByUri(file.uri)?.attempts)
        assertEquals(FileState.PENDING, store.fileByUri(file.uri)?.state)
    }

    @Test fun pauseLetsAnInFlightNameScanFinish() = runBlocking {
        val store = newStore().also { it.setProfile(PROFILE) }
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val proceed = kotlinx.coroutines.CompletableDeferred<Unit>()
        val file = testFile("names.txt")
        val source = object : FileSource {
            override suspend fun changes(since: String?): Changes {
                entered.complete(Unit)
                proceed.await()
                return Changes(listOf(file), emptyList(), "1", isFullScan = true)
            }
        }
        val hasher = object : ContentHasher {
            override suspend fun quickHash(uri: String, size: Long): String? = null
            override suspend fun fullHash(uri: String): String? = null
        }
        val r =
            Retriever(store, source, FakeExtractor(), FakeFactory(), FakeMonitor(), hasher, PIXEL, {
                true
            }, { true }, { _, _ -> }, System::currentTimeMillis, { 0L })
        val batch = async { r.indexBatch(1.minutes) }
        entered.await()
        r.pause()
        proceed.complete(Unit)
        assertEquals(NextRun.DONE, batch.await())
        assertEquals(1, store.fileCount())
        assertTrue(store.prefs().paused)
    }

    @Test fun sessionCountsSurviveHandoffsAndCountLaterPassesWithoutLibraryDeltas() = runBlocking {
        val store = newStore()
        val files = (1..4).map { testFile("$it.txt") }
        store.upsertFiles(files)
        val ids = files.map { store.fileByUri(it.uri)!!.id }
        val vector = Vector.of(FloatArray(DIMS) { 1f }, SIG)
        store.replaceChunks(ids[0], listOf(Store.NewChunk(1, "", "old content", vector)))
        store.replaceChunks(ids[1], listOf(Store.NewChunk(1, "", "a text tail", null)))
        val r = testRetriever(store, files, FakeExtractor())
        r.startProcessing(false)
        store.replaceChunks(ids[2], listOf(Store.NewChunk(1, "", "new content", vector)))
        store.replaceChunks(ids[3], listOf(Store.NewChunk(0, "", null, vector)))
        store.removeFiles(listOf(files[0].uri))
        assertEquals(1, r.counts().first().sessionRead)
        store.setChunkVector(store.tailChunks(1).single().id, vector)
        assertEquals(2, testRetriever(store, files, FakeExtractor()).counts().first().sessionRead)
        r.pause()
        store.replaceChunks(ids[3], listOf(Store.NewChunk(1, "", "later automatic content", vector)))
        assertEquals(2, r.counts().first().sessionRead, "a finished session is frozen")
        r.startProcessing(false)
        assertEquals(0, r.counts().first().sessionRead)
    }

    /**
     * A Pixel's 3,609 photos read without the model never got search by description: their chunks queued behind 28,000
     * later pages of PDFs and documents that already had it, sorted first by kind.
     */
    @Test fun aFileWithNoMeaningYetGetsItsVectorBeforeMorePagesOfAFileThatHasIt() {
        val store = newStore()
        val files = listOf(testFile("long.pdf", Kind.PDF), testFile("beach.jpg", Kind.PHOTO))
        store.upsertFiles(files)
        val (pdf, photo) = files.map { store.fileByUri(it.uri)!!.id }
        val vector = Vector.of(FloatArray(DIMS) { 1f }, SIG)
        store.replaceChunks(pdf, listOf(Store.NewChunk(1, "", "page one", vector), Store.NewChunk(2, "", "page two", null)))
        store.replaceChunks(photo, listOf(Store.NewChunk(1, "", "sand and sea", null)))
        assertEquals(listOf(photo, pdf), store.tailChunks(10).map { it.fileId })
    }

    /** Merge review: a file that only waits for meaning is Read in the counts, so its row and File info carry no Partly read extent. */
    @Test fun aFileWaitingOnlyForMeaningHasNoPartlyReadExtent() {
        val store = newStore()
        val files = listOf(testFile("words.txt"), testFile("beach.jpg", Kind.PHOTO), testFile("long.txt"))
        store.upsertFiles(files)
        val (words, photo, long) = files.map { store.fileByUri(it.uri)!!.id }
        store.replaceChunks(words, listOf(Store.NewChunk(1, "", "words", null)))
        store.replaceChunks(photo, listOf(Store.NewChunk(1, "img", null, null, labels = "beach", visual = true)))
        store.replaceChunks(long, listOf(Store.NewChunk(1, "", "head", Vector.of(FloatArray(DIMS) { 1f }, SIG)), Store.NewChunk(2, "", "tail", null)))
        val progress = store.countsNow(kinds = setOf(Kind.DOC, Kind.PHOTO)).progress
        assertEquals(1, progress.partlyRead)
        assertEquals(2, progress.meaningWaiting)
        assertEquals(mapOf(long to ReadExtent.DEEPENING), store.readExtents(listOf(words, photo, long)))
    }

    /** Q1 6: the attempt is counted before extraction without skipping the file, so a long read shows Waiting, not Couldn't read. */
    @Test fun aFileOnItsLastAttemptCountsAsWaitingWhileItIsRead() = runBlocking {
        val store = newStore()
        val file = testFile("big.pdf", Kind.PDF)
        store.upsertFiles(listOf(file))
        val id = store.fileByUri(file.uri)!!.id
        store.markFailed(id, 2)
        var during: ReadingProgress? = null
        IndexEngine(store, FakeExtractor(fail = true) { during = store.countsNow().progress }, null, FakeMonitor(), settingsOf())
            .runBatch(1.minutes, requireCharging = false)
        assertEquals(0, during!!.couldntRead)
        assertEquals(1, during.waiting)
        assertEquals(1, store.countsNow().progress.couldntRead, "the third failure skips it")
    }

    /** Q1 6: a file that stopped the app on its third attempt is skipped at the next pick, never read a fourth time. */
    @Test fun aFileThatStoppedTheAppThreeTimesIsSkippedUnread() = runBlocking {
        val store = newStore()
        val file = testFile("crash.pdf", Kind.PDF)
        store.upsertFiles(listOf(file))
        store.recordAttempt(store.fileByUri(file.uri)!!.id, 3)
        val extractor = FakeExtractor()
        IndexEngine(store, extractor, null, FakeMonitor(), settingsOf()).runBatch(1.minutes, requireCharging = false)
        assertTrue(extractor.names.isEmpty())
        assertEquals(1, store.countsNow().progress.couldntRead)
    }

    /** Q1 1: a system expiry ends Read now and returns to the saved schedule; only the person's Pause pauses. */
    @Test fun endingTheReadNowSessionNeverPauses() = runBlocking {
        val store = newStore()
        val r = testRetriever(store, emptyList(), FakeExtractor())
        r.startProcessing(false)
        assertTrue(store.prefs().started)
        r.endReadNowSession()
        assertFalse(store.prefs().started)
        assertFalse(store.prefs().paused)
    }

    /** Q1 4: the automatic "nothing left to choose" path reads everything without touching the saved schedule or starting a session. */
    @Test fun commitScopeKeepsTheSavedScheduleAndStartsNoSession() = runBlocking {
        val store = newStore()
        val file = testFile("a.txt")
        store.upsertFiles(listOf(file))
        store.setTaste(listOf(store.fileByUri(file.uri)!!.id))
        val r = testRetriever(store, listOf(file), FakeExtractor())
        r.setReadingSchedule(ReadingSchedule.MANUAL)
        r.commitScope()
        assertEquals(ReadingSchedule.MANUAL, store.prefs().automaticReading)
        assertFalse(store.prefs().started)
        assertTrue(r.tasteDecided())
        assertEquals(null, r.scopeIds.value)
    }

    /** Q1 2: Pause and Not now hold the sample, so screen-off and Battery Saver changes must not hand it to a trial worker. */
    @Test fun aPausedOrDecidedSampleIsNotPendingTaste() = runBlocking {
        val store = newStore()
        val file = testFile("a.txt")
        store.upsertFiles(listOf(file))
        store.setTaste(listOf(store.fileByUri(file.uri)!!.id))
        val r = testRetriever(store, listOf(file), FakeExtractor())
        assertTrue(r.hasPendingTaste())
        r.pause()
        assertFalse(r.hasPendingTaste())
        r.resume()
        assertTrue(r.hasPendingTaste())
        store.setFlag(TASTE_DECIDED_KEY)
        r.pause()
        r.refreshSetUp()
        r.resume()
        assertFalse(r.hasPendingTaste(), "Not now leaves the scope SAMPLE but the person decided")
    }

    /** Q1 2: a paused run reports why it can't read, so the platform skips its foreground service. */
    @Test fun readingBlockerSaysPaused() = runBlocking {
        val r = testRetriever(newStore(), emptyList(), FakeExtractor())
        assertEquals(null, r.readingBlocker())
        r.pause()
        assertEquals(StopReason.PAUSED, r.readingBlocker())
    }

    /** Q1 9: a sample seen on screen, or one the person already answered, is never announced later. */
    @Test fun theSampleNoticeIsClaimedOnSightAndNeverAfterADecision() = runBlocking {
        fun sample(): Pair<Store, SourceFile> {
            val store = newStore()
            val file = testFile("a.txt")
            store.upsertFiles(listOf(file))
            val id = store.fileByUri(file.uri)!!.id
            store.setTaste(listOf(id))
            store.replaceChunks(id, listOf(Store.NewChunk(1, "", "read content", null)))
            return store to file
        }
        val (seen, file) = sample()
        val r = testRetriever(seen, listOf(file), FakeExtractor()).apply { uiVisible = true }
        assertFalse(r.claimSampleNotification(), "nothing to post while visible")
        r.uiVisible = false
        assertFalse(r.claimSampleNotification(), "already seen on screen")
        val (decided, other) = sample()
        val later = testRetriever(decided, listOf(other), FakeExtractor())
        decided.setFlag(TASTE_DECIDED_KEY)
        later.pause()
        later.refreshSetUp()
        assertFalse(later.claimSampleNotification())
    }
}
