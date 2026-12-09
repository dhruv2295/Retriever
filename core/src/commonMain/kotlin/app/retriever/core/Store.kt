package app.retriever.core

import app.cash.sqldelight.EnumColumnAdapter
import app.cash.sqldelight.TransactionWithReturn
import app.cash.sqldelight.TransactionWithoutReturn
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.retriever.core.db.Files
import app.retriever.core.db.IndexDb
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject

enum class FileState { PENDING, INDEXED, SKIPPED }

/** [userState]: where settings and stars outlive this database; see [UserState]. */
class Store(sqlDriver: SqlDriver, internal val log: (String, Throwable?) -> Unit = { _, _ -> }, private val userState: UserStateFile? = null) {
    private val driver = GatedDriver(sqlDriver)
    private val db = IndexDb(driver, Files.Adapter(stateAdapter = EnumColumnAdapter()))
    private val q = db.indexQueries

    /** People's tables (Faces.sq); [Faces.kt] reads and writes them. */
    internal val faces = db.facesQueries

    /** Closes the database once no statement or transaction is running; a later call throws instead of reaching SQLite. */
    suspend fun close() = driver.closeWhenIdle()

    // Each whole transaction holds the gate, so close waits for its commit and hooks even when one of them throws.
    private fun transaction(body: TransactionWithoutReturn.() -> Unit) = driver.counted { q.transaction(false, body) }

    private fun <R> transactionWithResult(body: TransactionWithReturn<R>.() -> R): R = driver.counted { q.transactionWithResult(false, body) }

    // Every keyword-table write goes through these three, so CJK runs are always stored as their pieces (Cjk.kt).
    private fun insertFts(chunkId: Long, text: String?, labels: String?) = q.insertFts(chunkId, text?.let(::cjkBigrams), labels?.let(::cjkBigrams))

    private fun insertFileFts(fileId: Long, name: String, folder: String) = q.insertFileFts(fileId, cjkBigrams(name), cjkBigrams(folder))

    private fun insertFileFtsForLastRow(name: String, folder: String) = q.insertFileFtsForLastRow(cjkBigrams(name), cjkBigrams(folder))

    /** Retries run by [retryingMatch]; a test spy. */
    internal var retries = 0

    /**
     * SQLite's own per-term document counts over chunk_fts, created on first use (not in Index.sq, so an existing database
     * needs no migration). Lazily, so building a Store opens no database: the first resolution can be on the main thread.
     */
    private val chunkTerms by lazy {
        try {
            driver.execute(null, "CREATE VIRTUAL TABLE IF NOT EXISTS chunk_terms USING fts4aux(chunk_fts)", 0)
        } catch (e: Exception) {
            log("chunk_terms not created", e)
        }
        "chunk_terms"
    }

    /** Runs once, on the first read of settings or the first save, so a save never overwrites what is still to come back. */
    private val restored = lazy { restoreUserState() }

    /** [partial]: the extractor stopped at a cap, so only the first part of the file is searchable. */
    data class StoredFile(
        val id: Long,
        val file: SourceFile,
        val attempts: Int,
        val state: FileState = FileState.PENDING,
        val partial: Boolean = false,
        val extent: ReadExtent? = null,
        val contentRead: Boolean = false,
        val quickHash: String? = null,
        val fullHash: String? = null,
        /** When the person asked for it to be read next (ms); 0, never. */
        val priority: Long = 0L,
    ) {
        // Swift gets no default arguments, so callers written before priority (the iOS fixtures) use this one.
        constructor(
            id: Long,
            file: SourceFile,
            attempts: Int,
            state: FileState,
            partial: Boolean,
            extent: ReadExtent?,
            contentRead: Boolean,
            quickHash: String?,
            fullHash: String?,
        ) : this(id, file, attempts, state, partial, extent, contentRead, quickHash, fullHash, 0L)
    }
    enum class Sort { NEWEST, LARGEST, NAME }

    /** A photo's first picture vector, for [SimilarPhotosFinder]. */
    data class PhotoVector(val id: Long, val file: SourceFile, val fullHash: String?, val vector: ByteArray, val scale: Float)

    /** A chunk of one file with what a search inside it compares ([fileChunksForSearch]). */
    data class SearchChunk(
        val id: Long,
        val ordinal: Int,
        val locator: String,
        val text: String?,
        val labels: String?,
        val vector: ByteArray?,
        val scale: Float?,
        val visual: Boolean,
    )

    /** A null [vector] is a text tail chunk: keyword-searchable at once, embedded later by the deepen pass. */
    data class NewChunk(
        val ordinal: Int,
        val locator: String,
        val text: String?,
        val vector: Vector?,
        val contentText: String? = text,
        val labels: String? = null,
        val visual: Boolean = false,
    )
    data class ChunkRow(val id: Long, val fileId: Long, val ordinal: Int, val locator: String, val text: String?)
    data class TailChunk(
        val id: Long,
        val fileName: String,
        val text: String?,
        val attempts: Int = 0,
        val fileId: Long = 0,
        val ordinal: Int = 1,
        val locator: String = "",
        val visual: Boolean = false,
    )
    data class MediaSpan(val count: Long, val videos: Long, val coverId: Long?)

    /** [tailFiles]: files with a chunk still waiting for the deepen pass. [byKind] includes the whole library. */
    data class Counts(
        val byState: Map<FileState, Long>,
        val byKind: Map<Kind, Long>,
        val tailChunks: Long,
        val tailFiles: Long = 0,
        val byKindState: Map<Pair<Kind, FileState>, Long> = emptyMap(),
        /** Pending files outside the first run's plan, left out of [byState] and [byKindState]; set by Retriever.counts. */
        val waiting: Long = 0,
        val trial: Boolean = false,
        val progress: ReadingProgress = ReadingProgress(),
        val readByKind: Map<Kind, Long> = emptyMap(),
        val sampleProgress: ReadingProgress? = null,
        val sessionRead: Long = 0,
        val meaning: MeaningCounts = MeaningCounts(),
    )

    internal fun <R> inTransaction(body: () -> R): R {
        // restoreUserState writes under the lazy's lock; taking it inside this transaction could deadlock against it.
        restored.value
        return transactionWithResult { body() }
    }

    fun upsertFiles(files: List<SourceFile>) {
        transaction {
            var backfilled = false
            for (f in files) {
                val id = q.fileIdByUri(f.uri).executeAsOneOrNull()
                // The driver returns the changed-row count: no SELECT changes() round trip.
                val changed = q.upsertFile(f.uri, f.name, f.folder, f.mime, f.kind.name, f.size, f.modifiedAt, f.takenAt).value != 0L
                // A new row was written whole, taken_at too, and has no chunks or name row yet.
                if (id == null) {
                    if (changed) insertFileFtsForLastRow(f.name, f.folder)
                    continue
                }
                if (!changed) {
                    // Fills rows synced before taken_at existed or takes a changed date, and leaves state alone so nothing is read again.
                    if (f.takenAt != null && q.setTakenAt(f.takenAt, f.uri).value != 0L) backfilled = true
                    continue
                }
                // The old text must not outlive the change, even if the re-read fails; the file is found by name till then.
                q.chunkIdsForFile(id).executeAsList().forEach { q.deleteFts(it) }
                q.deleteChunksForFile(id)
                q.deleteFileFts(id)
                insertFileFts(id, f.name, f.folder)
                forgetFaces(id)
            }
            // Loaded vectors keep their capture day; the bump tells a warm SearchEngine to load them again.
            if (backfilled) q.bumpMeta(TAKEN_AT_KEY)
        }
    }

    fun removeFiles(uris: List<String>) {
        transaction {
            for (uri in uris) {
                val id = q.fileIdByUri(uri).executeAsOneOrNull() ?: continue
                q.chunkIdsForFile(id).executeAsList().forEach { q.deleteFts(it) }
                q.deleteChunksForFile(id)
                q.deleteFileFts(id)
                q.deleteFileById(id)
                forgetFaces(id)
            }
        }
    }

    /** A photo changed or left: its faces go, and a changed one is looked at again. Foreign keys are off, so by hand. */
    private fun forgetFaces(fileId: Long) {
        faces.deleteFacesOfFile(fileId)
        faces.deleteFaceRead(fileId)
    }

    /** A provider-confirmed rename keeps the file id, chunks, read state and star. */
    fun renameFile(uri: String, name: String, newUri: String, modifiedAt: Long): SourceFile? = inTransaction {
        val stored = fileByUri(uri) ?: return@inTransaction null
        q.renameFile(newUri, name, modifiedAt, stored.id)
        q.renameStar(newUri, name, modifiedAt, uri)
        q.deleteFileFts(stored.id)
        insertFileFts(stored.id, name, stored.file.folder)
        saveUserState()
        stored.file.copy(uri = newUri, name = name, modifiedAt = modifiedAt)
    }

    /**
     * The newest [limit] read files by modified time, and the read ones among [ids], each with a revision that changes
     * whenever its chunks are replaced: what suggestions read, bounded however large the library.
     */
    fun readContentVersions(limit: Int, ids: Collection<Long> = emptyList()): Map<Long, Long> {
        val version = { id: Long, revision: Long? -> id to (revision ?: 0L) }
        return q.readContentVersions(limit.toLong(), version).executeAsList().toMap() +
            inChunks(ids) { q.contentVersionsIn(it, version).executeAsList() }
    }

    /** The first [limit] chunks of [fileId]'s extracted text, in reading order. */
    fun contentHead(fileId: Long, limit: Int): List<String> = q.contentHead(fileId, limit.toLong()) { it.orEmpty() }.executeAsList()

    fun contentTexts(ids: Collection<Long>): Map<Long, String?> = inChunks(ids) { q.contentByIds(it) { id, text -> id to text }.executeAsList() }.toMap()

    /** [sample]: only the newest [sample] files of each kind are work; the rest stay pending, found by name. */
    fun pending(limit: Int, sample: Int? = null): List<StoredFile> = if (sample == null) {
        q.pendingFiles(limit.toLong(), ::storedFile).executeAsList()
    } else {
        // Stable: within one priority, each kind's files keep the order above.
        Kind.entries.flatMap { q.pendingNewestOfKind(it.name, sample.toLong(), ::storedFile).executeAsList() }
            .sortedByDescending { it.priority }.take(limit)
    }

    /**
     * "Read this next": [uri], if still to read or given up on (it gets fresh attempts), jumps the reading queue; a later
     * ask goes before it. The files it moved.
     */
    fun prioritizeFile(uri: String, at: Long): Long = q.setFilePriority(at, uri).value

    /** [prioritizeFile] for every file in [folder] and below it. */
    fun prioritizeFolder(folder: String, at: Long): Long = q.setFolderPriority(at, folder).value

    /** The pending files among [ids]. */
    fun pendingIn(ids: Collection<Long>): List<StoredFile> = inChunks(ids) { q.pendingIn(it, ::storedFile).executeAsList() }

    /** Bytes still to read of [kind]. */
    fun pendingBytes(kind: Kind): Long = q.pendingBytesOfKind(kind.name).executeAsOne()

    fun skipped(limit: Int, kinds: Set<Kind> = prefs().kinds - Kind.OTHER): List<StoredFile> = q.skippedFiles(
        kinds.map {
            it.name
        },
        limit.toLong(),
        ::storedFile,
    ).executeAsList()

    fun requeue(kinds: Set<Kind>) {
        q.requeue(kinds.map { it.name })
    }

    /** Drops what was read inside files of [kinds] and keeps the files: what extraction gives a kind that is off. */
    fun deleteChunksOfKinds(kinds: Set<Kind>) {
        val k = kinds.map { it.name }
        transaction {
            q.deleteFtsOfKinds(k)
            q.deleteChunksOfKinds(k)
            q.clearPartialOfKinds(k)
            refreshAllReach()
        }
    }

    /** After a write across the library (a kind switched off, a new model): every file that holds or held chunks. */
    private fun refreshAllReach() {
        q.reachedFileIds().executeAsList().chunked(500).forEach(q::refreshReach)
    }

    /** Gives every skipped file three fresh attempts, e.g. after a fix for whatever made them fail. */
    fun retrySkipped() {
        q.retrySkipped()
    }

    fun files(kind: Kind? = null, folder: String? = null, sort: Sort = Sort.NEWEST, limit: Int = 200, offset: Int = 0): List<StoredFile> {
        val k = kind?.name
        val l = limit.toLong()
        val o = offset.toLong()
        return when (sort) {
            Sort.NEWEST -> q.filesNewest(k, folder, l, o, ::storedFile)
            Sort.LARGEST -> q.filesLargest(k, folder, l, o, ::storedFile)
            Sort.NAME -> q.filesName(k, folder, l, o, ::storedFile)
        }.executeAsList()
    }

    fun folders(): List<Pair<String, Long>> = q.folderCounts { folder, n -> folder to n }.executeAsList()

    /** Every folder's facts for the file explorer ([folderTree]). */
    fun folderSummaries(): List<FolderStats> = q.folderSummaries { folder, n, bytes, latest, media, other ->
        FolderStats(folder, n, bytes, latest, media, other)
    }.executeAsList()

    /** The kinds of the files directly in [folder]. */
    fun folderKinds(folder: String): Set<Kind> = q.fileKindsInFolder(folder).executeAsList().mapNotNullTo(HashSet()) { k ->
        Kind.entries.firstOrNull { it.name == k }
    }

    /** The files in [folder] and below it. */
    fun fileIdsInFolder(folder: String): List<Long> = q.fileIdsInFolder(folder).executeAsList()

    fun kindTotals(): Map<Kind, FileTotals> =
        q.kindTotals { kind, n, bytes, unknown -> Kind.valueOf(kind) to FileTotals(n, bytes, unknown) }.executeAsList().toMap()

    /** Most files first. */
    fun folderTotals(): List<FolderTotals> = q.folderTotals { path, n, bytes, unknown -> FolderTotals(path, FileTotals(n, bytes, unknown)) }.executeAsList()

    /** Groups of two or more files with the same size, at least [minSize] bytes, largest size first. */
    fun sizeCollisions(minSize: Long): List<List<StoredFile>> = q.sizeCollisions(minSize, ::storedFile).executeAsList().groupBy { it.file.size }.values.toList()

    /** Kept only while the row still has [hashed]'s size and time. */
    fun setQuickHash(hashed: StoredFile, hash: String) = q.setQuickHash(hash, hashed.id, hashed.file.size, hashed.file.modifiedAt)

    fun setFullHash(hashed: StoredFile, hash: String) = q.setFullHash(hash, hashed.id, hashed.file.size, hashed.file.modifiedAt)

    fun clearHashes(uris: Collection<String>) = uris.chunked(500).forEach { q.clearHashes(it) }

    /** How many files [sizeCollisions] would return, without reading them. */
    fun sizeCollisionCount(minSize: Long): Long = q.sizeCollisionCount(minSize).executeAsOne()

    /** Every known file by URI. */
    fun knownFiles(): Map<String, SourceFile> = HashMap<String, SourceFile>().also { map -> eachFile { map[it.file.uri] = it.file } }

    /** Every known file's [fingerprint] by URI: what a full scan diffs against, without keeping a copy of each row. */
    internal fun knownFingerprints(): HashMap<String, Long> = HashMap<String, Long>().also { map -> eachFile { map[it.file.uri] = it.file.fingerprint() } }

    /** Every known URI, without building a [SourceFile] per row. */
    fun knownUris(): Set<String> = HashSet<String>().also { set -> eachUri { set += it } }

    /** The known URIs [keep] lets through; only those are held. */
    internal fun knownUris(keep: (String) -> Boolean): List<String> = buildList { eachUri { if (keep(it)) add(it) } }

    /** URIs of the files in [folder] and the folders below it. */
    internal fun urisInFolder(folder: String): List<String> = q.urisInFolder(folder).executeAsList()

    private inline fun eachFile(each: (StoredFile) -> Unit) =
        paged(PAGE_ROWS, { it.id }) { after -> q.filesAfter(after, PAGE_ROWS, ::storedFile).executeAsList().onEach(each) }

    private inline fun eachUri(each: (String) -> Unit) =
        paged(PAGE_ROWS, { it.id }) { after -> q.urisAfter(after, PAGE_ROWS).executeAsList().onEach { each(it.uri) } }

    fun fileByUri(uri: String): StoredFile? = q.fileByUri(uri, ::storedFile).executeAsOneOrNull()

    /** The known files among [uris], by URI, in one query per 500. */
    fun filesByUris(uris: Collection<String>): Map<String, StoredFile> =
        inChunks(uris) { q.filesByUris(it, ::storedFile).executeAsList() }.associateBy { it.file.uri }

    /** Ids of the known files among [uris]. */
    fun fileIds(uris: Collection<String>): List<Long> = inChunks(uris) { q.fileIdsByUris(it).executeAsList() }

    /** Every file as the name index keeps it. */
    fun nameEntries(): List<NameEntry> = buildList {
        paged(PAGE_ROWS, { it.id }) { after -> q.nameEntriesAfter(after, PAGE_ROWS, ::nameEntry).executeAsList().also { addAll(it) } }
    }

    fun nameEntries(uris: Collection<String>): List<NameEntry> = inChunks(uris) { q.nameEntriesByUris(it, ::nameEntry).executeAsList() }

    /** Files of [kinds] captured in [[from], [to]), newest capture first; [starredOnly] keeps the starred ones. */
    fun captured(kinds: Set<Kind>, from: Long, to: Long, starredOnly: Boolean, limit: Int): List<StoredFile> =
        q.filesCaptured(kinds.map { it.name }, from, to, if (starredOnly) 1L else 0L, limit.toLong(), ::storedFile).executeAsList()

    fun fileCount(): Long = q.fileCount().executeAsOne()

    fun profile(): DeviceProfile? = meta(PROFILE_KEY)?.let {
        try {
            JSON.decodeFromString<DeviceProfile>(it)
        } catch (e: Exception) {
            log("stored profile is unreadable", e)
            null
        }
    }

    fun setProfile(p: DeviceProfile) {
        setMeta(PROFILE_KEY, JSON.encodeToString(p))
    }

    fun signature(): Signature? = meta(SIGNATURE_KEY)?.let { Signature(it) }

    /** Keeps extracted text and labels; queues only missing vectors for [sig]. Callers compare [signature] first. */
    fun resetForModel(sig: Signature) {
        transaction {
            q.resetForNewModel()
            q.setMeta(SIGNATURE_KEY, sig.value)
            refreshAllReach()
        }
    }

    /**
     * [partial]: the extractor stopped at a cap, so [chunks] cover only the first part of the file. [stillCurrent] runs
     * inside the write's transaction, so a settings change commits wholly before or after it: false (a kind switched
     * while the file was read) writes nothing and gives the attempt back, leaving the file pending to be read again.
     */
    fun replaceChunks(fileId: Long, chunks: List<NewChunk>, partial: Boolean = false, stillCurrent: () -> Boolean = { true }) {
        val index = signature()
        chunks.firstOrNull { it.vector != null && it.vector.signature != index }?.let {
            throw IllegalStateException("vector signature ${it.vector?.signature?.value} does not match index ${index?.value}")
        }
        transaction {
            // The file was removed (excluded folder, deleted duplicate) while it was being indexed.
            val stored = q.fileById(fileId, ::storedFile).executeAsOneOrNull() ?: return@transaction
            if (!stillCurrent()) return@transaction markFailed(fileId, (stored.attempts - 1).coerceAtLeast(0))
            q.chunkIdsForFile(fileId).executeAsList().forEach { q.deleteFts(it) }
            q.deleteChunksForFile(fileId)
            for (c in chunks) {
                insertChunk(fileId, c.ordinal.toLong(), c)
                val chunkId = q.lastId().executeAsOne()
                if (c.text != null || c.labels != null) insertFts(chunkId, c.text, c.labels)
            }
            q.setIndexed(stored.attempts.toLong(), if (partial) 1L else 0L, fileId)
            q.refreshReach(listOf(fileId))
        }
    }

    /** How much of each of [fileIds] is searchable; files read whole and fully embedded are left out. */
    fun readExtents(fileIds: Collection<Long>): Map<Long, ReadExtent> {
        if (fileIds.isEmpty()) return emptyMap()
        val deepening = q.deepeningFiles(fileIds).executeAsList().associateWith { ReadExtent.DEEPENING }
        val extents = deepening + q.failedMeaningFiles(fileIds).executeAsList().associateWith { ReadExtent.MEANING_LIMITED }
        return extents + q.partialFiles(fileIds).executeAsList().associateWith {
            when (extents[it]) {
                ReadExtent.DEEPENING -> ReadExtent.FIRST_PART_DEEPENING
                ReadExtent.MEANING_LIMITED -> ReadExtent.FIRST_PART_MEANING_LIMITED
                else -> ReadExtent.FIRST_PART
            }
        }
    }

    fun chunkLabels(ids: Collection<Long>): Map<Long, String> =
        inChunks(ids) { q.chunkLabels(it) { id, labels -> id to labels.orEmpty() }.executeAsList() }.toMap()

    /** Text chunks still waiting for a vector, in queue priority order. */
    fun tailChunks(limit: Int): List<TailChunk> = q.tailChunks(limit.toLong()) { id, fileId, ordinal, locator, text, name, attempts, visual ->
        TailChunk(
            id,
            name,
            text,
            attempts.toInt(),
            fileId,
            ordinal.toInt(),
            locator,
            visual != 0L,
        )
    }
        .executeAsList()

    /** [tailChunks] of [fileIds] only, oldest chunk first. */
    fun tailChunksIn(fileIds: Collection<Long>): List<TailChunk> = inChunks(fileIds) { ids ->
        q.tailChunksIn(ids) { id, fileId, ordinal, locator, text, name, attempts, visual ->
            TailChunk(
                id,
                name,
                text,
                attempts.toInt(),
                fileId,
                ordinal.toInt(),
                locator,
                visual != 0L,
            )
        }.executeAsList()
    }

    fun setTailAttempts(id: Long, attempts: Int) {
        transaction {
            q.setTailAttempts(attempts.toLong(), id)
            q.fileIdOfChunk(id).executeAsOneOrNull()?.let { q.refreshReach(listOf(it)) }
        }
    }

    /** Replaces a tail chunk too long for the model with [parts], each a new tail chunk at the same place. */
    fun splitTailChunk(id: Long, parts: List<String>) {
        transaction {
            val c = q.chunkById(id).executeAsOneOrNull() ?: return@transaction
            // A part of the file's own words stays content; a chunk whose content differs from its text has none to split.
            for (text in parts) {
                q.insertChunk(c.file_id, c.ordinal, c.locator, text, null, null, null, c.labels, 0L, c.content)
                insertFts(q.lastId().executeAsOne(), text, c.labels)
            }
            q.deleteFts(id)
            q.deleteChunk(id)
            q.refreshReach(listOf(c.file_id))
        }
    }

    /**
     * Replaces a [LATER] placeholder with what was read there, at its place in the file; with nothing, it just goes.
     * [image]: the words and labels of the file's image chunk at that locator ([WORDS]), set on it in place.
     */
    fun replaceTailChunk(id: Long, chunks: List<NewChunk>, image: NewChunk? = null) {
        val index = signature()
        check(chunks.all { it.vector == null || it.vector.signature == index }) { "vector signature does not match index ${index?.value}" }
        transaction {
            val c = q.chunkById(id).executeAsOneOrNull() ?: return@transaction
            image?.let { words ->
                val imageId = q.visualChunkAt(c.file_id, words.locator).executeAsOneOrNull() ?: return@let
                q.setChunkWords(words.text, words.contentText.takeUnless { words.ownText }, words.labels, if (words.ownText) 1L else 0L, imageId)
                q.deleteFts(imageId)
                if (words.text != null || words.labels != null) insertFts(imageId, words.text, words.labels)
            }
            for (n in chunks) {
                insertChunk(c.file_id, c.ordinal, n)
                if (n.text != null || n.labels != null) insertFts(q.lastId().executeAsOne(), n.text, n.labels)
            }
            q.deleteFts(id)
            q.deleteChunk(id)
            q.refreshReach(listOf(c.file_id))
        }
    }

    /** Content that is the chunk's own text is stored as a flag, not as a second copy of it. */
    private val NewChunk.ownText get() = contentText != null && contentText == text

    private fun insertChunk(fileId: Long, ordinal: Long, c: NewChunk) {
        val own = c.ownText
        q.insertChunk(
            fileId, ordinal, c.locator, c.text, c.vector?.bytes, c.vector?.scale?.toDouble(),
            c.contentText.takeUnless { own }, c.labels, if (c.visual) 1L else 0L, if (own) 1L else 0L,
        )
    }

    internal fun tailCountsIn(ids: Collection<Long>): Pair<Long, Long> {
        val counts = inChunks(ids) { listOf(q.tailCountsIn(it) { chunks, files -> chunks to files }.executeAsOne()) }
        return counts.sumOf { it.first } to counts.sumOf { it.second }
    }

    /** Of [ids], the chunks still waiting only for search by description: no later parts, no photos' words. */
    internal fun describeWaitingIn(ids: Collection<Long>): Long = inChunks(ids) { listOf(q.describeWaitingIn(it).executeAsOne()) }.sum()

    fun tailChunkCount(): Long = q.tailChunkCount().executeAsOne()

    /** [LATER] placeholders with tries left, oldest first. */
    fun laterChunks(limit: Int): List<TailChunk> = q.laterChunks(limit.toLong()) { id, fileId, ordinal, locator, text, name, attempts, visual ->
        TailChunk(id, name, text, attempts.toInt(), fileId, ordinal.toInt(), locator, visual != 0L)
    }.executeAsList()

    fun laterChunkCount(): Long = q.laterChunkCount().executeAsOne()

    /** Photos' [WORDS] placeholders with tries left, newest photo first. */
    fun wordsChunks(limit: Int): List<TailChunk> = q.wordsChunks(limit.toLong()) { id, fileId, ordinal, locator, text, name, attempts, visual ->
        TailChunk(id, name, text, attempts.toInt(), fileId, ordinal.toInt(), locator, visual != 0L)
    }.executeAsList()

    fun wordsChunkCount(): Long = q.wordsChunkCount().executeAsOne()

    /**
     * Gives a tail chunk its vector. The chunk moves to a new id, so a loaded [VectorTable] picks it up by
     * paging past its last id instead of rescanning every row.
     */
    fun setChunkVector(id: Long, vector: Vector) {
        check(vector.signature == signature()) { "vector signature ${vector.signature.value} does not match index" }
        transaction {
            val c = q.chunkById(id).executeAsOneOrNull() ?: return@transaction
            q.insertChunk(c.file_id, c.ordinal, c.locator, c.text, vector.bytes, vector.scale.toDouble(), c.content_text, c.labels, c.visual, c.content)
            val newId = q.lastId().executeAsOne()
            q.deleteFts(id)
            q.deleteChunk(id)
            if (c.text != null || c.labels != null) insertFts(newId, c.text, c.labels)
            q.refreshReach(listOf(c.file_id))
        }
    }

    fun markFailed(fileId: Long, attempts: Int) {
        q.setState(if (attempts < IndexEngine.MAX_FILE_ATTEMPTS) FileState.PENDING else FileState.SKIPPED, attempts.toLong(), fileId)
    }

    /** Counts an attempt and keeps the file pending, so the counts show it waiting while it is read. */
    fun recordAttempt(fileId: Long, attempts: Int) {
        q.setState(FileState.PENDING, attempts.toLong(), fileId)
    }

    /** Vector rows with an id above [afterId], appended onto [into] (or a new table). */
    fun loadVectors(afterId: Long = 0, into: VectorTable? = null): VectorTable {
        val table = into ?: VectorTable.empty()
        paged(PAGE_ROWS, { it.id }, afterId) { after ->
            val rows = q.vectorsAfter(after, PAGE_ROWS).executeAsList()
            table.ensureCapacity(table.size + rows.size)
            for (r in rows) {
                val kind = Kind.valueOf(r.kind)
                table.append(
                    r.id,
                    r.file_id,
                    r.vector,
                    (r.scale ?: 0.0).toFloat(),
                    kind,
                    Modality.of(kind, r.hasText, r.ordinal),
                    r.at.floorDiv(DAY_MS).toInt(),
                )
            }
            rows
        }
        return table
    }

    /** How many vectors were ever deleted; grows monotonically (kept by a trigger). */
    fun vectorsDeleted(): Long = q.vectorsDeleted().executeAsOneOrNull()?.toLongOrNull() ?: 0L

    /** How many syncs backfilled a capture day; grows monotonically. */
    fun takenAtBackfills(): Long = q.getMeta(TAKEN_AT_KEY).executeAsOneOrNull()?.toLongOrNull() ?: 0L

    /**
     * The ids of the [limit] best chunks of files of [kinds] (null: any kind) captured within [dates] (ms, taken or
     * else modified; null: any time). [fileIds] (null: any file) keeps those files only.
     */
    fun keywordSearch(
        query: String,
        limit: Int,
        kinds: Set<Kind>? = null,
        dates: LongRange? = null,
        starredOnly: Boolean = false,
        fileIds: Collection<Long>? = null,
    ): List<Long> = ftsQuery {
        retryingMatch(query) { match ->
            // ponytail: ranks only the FTS_CAP most recently indexed matches (new and changed files first), so a
            // common word's best chunk in an older file can be missed; rank in SQL if keyword recall on stop words matters.
            val scored: (Long, ByteArray?) -> Pair<Long, Double> = { id, info -> id to (info?.let(::bm25) ?: 0.0) }
            val range = dates ?: Long.MIN_VALUE..Long.MAX_VALUE
            val kindNames = (kinds ?: Kind.entries).map { it.name }
            val starred = if (starredOnly) 1L else 0L
            val rows = if (fileIds != null) {
                q.searchFtsOfFiles(match, fileIds, kindNames, range.first, range.last, starred, FTS_CAP, scored)
            } else if (kinds == null && dates == null && !starredOnly) {
                q.searchFts(match, FTS_CAP, scored)
            } else {
                q.searchFtsOfKinds(match, kindNames, range.first, range.last, starred, FTS_CAP, scored)
            }
            rows.executeAsList().sortedByDescending { it.second }.take(limit).map { it.first }
        }
    }

    /**
     * File ids of [kinds] (null: any kind) captured within [dates] (as [keywordSearch]), starred if [starredOnly], that
     * [keep] lets through, whose name or folder matches, best first.
     */
    fun fileKeywordSearch(
        query: String,
        limit: Int,
        kinds: Set<Kind>? = null,
        dates: LongRange? = null,
        starredOnly: Boolean = false,
        keep: (Long) -> Boolean = { true },
    ): List<Long> = ftsQuery {
        retryingMatch(query) { match ->
            val range = dates ?: Long.MIN_VALUE..Long.MAX_VALUE
            // ponytail: ranks only the FTS_CAP newest name matches in scope, as keywordSearch does.
            q.searchFileFts(match, (kinds ?: Kind.entries).map { it.name }, range.first, range.last, if (starredOnly) 1L else 0L, FTS_CAP)
                .executeAsList()
                .filter { keep(it.fileId) }
                .sortedByDescending { it.info?.let(::bm25) ?: 0.0 }
                .take(limit)
                .map { it.fileId }
        }
    }

    /**
     * Runs [run] on the AND match of [query]; while that finds nothing and 2+ tokens remain, drops the token found in the
     * most chunks (fts4aux's document count, so no language-specific stop list) and runs again. A token holding CJK is
     * the phrase of its pieces, as the tables store it ([cjkBigrams]), and counts by its rarest piece. The prefix piece
     * counts every word it starts (summed, an upper bound), so a fragment of a common word ("sea" of "seater") is dropped
     * before a rarer word instead of being what is left.
     */
    private inline fun <T> retryingMatch(query: String, run: (String) -> List<T>): List<T> {
        val tokens = ftsTokens(query).map { if (hasCjk(it)) ftsTokens(cjkBigrams(it)) else listOf(it) }
        if (tokens.isEmpty()) return emptyList()
        val terms = matchTerms(tokens).toMutableList()
        var out = run(terms.joinToString(" "))
        if (out.isNotEmpty() || terms.size < 2) return out
        val df = docFreq(tokens).toMutableList()
        while (out.isEmpty() && terms.size > 1) {
            val drop = df.indices.maxBy { df[it] }
            terms.removeAt(drop)
            df.removeAt(drop)
            retries++
            out = run(terms.joinToString(" "))
        }
        return out
    }

    private fun docFreq(tokens: List<List<String>>): List<Long> {
        val folded = tokens.flatten().map(::foldWord).distinct()
        val sql = "SELECT term, documents FROM $chunkTerms WHERE col = '*' AND term IN (${folded.joinToString { "?" }})"
        val df = driver.executeQuery(null, sql, { c ->
            QueryResult.Value(
                buildMap {
                    while (c.next().value) {
                        val term = c.getString(0) ?: continue
                        put(term, c.getLong(1) ?: continue)
                    }
                },
            )
        }, folded.size) { folded.forEachIndexed { i, t -> bindString(i, t) } }.value
        val prefix = if (endsInPrefix(tokens)) foldWord(tokens.last().last()) else null
        // A range on term, which fts4aux seeks to instead of reading every term: the prefix, then anything after it up to
        // U+10FFFF, the last code point (binary order is code point order in UTF-8).
        val started = prefix?.let { p ->
            driver.executeQuery(null, "SELECT SUM(documents) FROM $chunkTerms WHERE col = '*' AND term >= ? AND term < ?", { c ->
                QueryResult.Value(if (c.next().value) c.getLong(0) ?: 0L else 0L)
            }, 2) {
                bindString(0, p)
                bindString(1, p + "\uDBFF\uDFFF")
            }.value
        }
        return tokens.mapIndexed { i, pieces ->
            pieces.indices.minOf { j -> if (started != null && i == tokens.lastIndex && j == pieces.lastIndex) started else df[foldWord(pieces[j])] ?: 0L }
        }
    }

    private inline fun <T> ftsQuery(run: () -> List<T>): List<T> = try {
        run()
    } catch (e: Exception) {
        // Tokens can't carry FTS operators, so a malformed MATCH is rare and harmless; anything else is a real failure.
        if (e.message?.contains("MATCH") != true) log("keyword search failed", e)
        emptyList()
    }

    fun chunks(ids: Collection<Long>): Map<Long, ChunkRow> = if (ids.isEmpty()) {
        emptyMap()
    } else {
        q.chunksByIds(ids) { cid, fid, locator, text -> ChunkRow(cid, fid, 0, locator, text) }
            .executeAsList().associateBy { it.id }
    }

    /**
     * The text of each place's first chunk that has any, e.g. a PDF page's words beside its page image, for many
     * (file id, locator) places in one query; places with no text are left out.
     */
    fun firstTextAt(places: Collection<Pair<Long, String>>): Map<Pair<Long, String>, String> {
        if (places.isEmpty()) return emptyMap()
        val wanted = places.toHashSet()
        return q.firstTextAtMany(places.mapTo(HashSet()) { it.first }, places.mapTo(HashSet()) { it.second }) { fileId, locator, text, _ ->
            (fileId to locator) to text.orEmpty()
        }.executeAsList().filter { it.first in wanted }.toMap()
    }

    /** Every chunk of [fileId] in reading order, with its words, labels and vector. */
    fun fileChunksForSearch(fileId: Long): List<SearchChunk> = q.fileChunksForSearch(fileId) { id, ordinal, locator, text, labels, vector, scale, visual ->
        SearchChunk(id, ordinal.toInt(), locator, text, labels, vector, scale?.toFloat(), visual != 0L)
    }.executeAsList()

    /** Up to [limit] photos' and screenshots' first picture vectors, newest capture first. */
    fun visualPhotoVectors(limit: Int): List<PhotoVector> =
        q.visualPhotoVectors(limit.toLong()) { id, uri, name, folder, mime, kind, size, modifiedAt, takenAt, fullHash, vector, scale ->
            val file = SourceFile(uri, name, folder, mime, Kind.valueOf(kind), size, modifiedAt, takenAt)
            PhotoVector(id, file, fullHash, vector ?: ByteArray(0), scale?.toFloat() ?: 0f)
        }.executeAsList().filter { it.vector.size == DIMS }

    /** The people in the photo [fileId] as (person id, photos they are in), most photos first. */
    internal fun peopleInFile(fileId: Long): List<Pair<Long, Int>> = faces.peopleInFile(fileId) { id, _, photos -> id to photos.toInt() }.executeAsList()

    /** [fileId]'s text chunks in reading order, for the in-app reader. */
    fun chunkTexts(fileId: Long): List<ChunkRow> =
        q.chunkTextsOfFile(fileId) { id, ordinal, locator, text -> ChunkRow(id, fileId, ordinal.toInt(), locator, text) }.executeAsList()

    fun file(id: Long): SourceFile? = storedById(id)?.file

    fun storedById(id: Long): StoredFile? = q.fileById(id, ::storedFile).executeAsOneOrNull()

    /** The files of [ids] that still exist, by id, in one query. */
    fun files(ids: Collection<Long>): Map<Long, SourceFile> =
        if (ids.isEmpty()) emptyMap() else q.filesByIds(ids, ::storedFile).executeAsList().associate { it.id to it.file }

    internal fun storedIn(ids: Collection<Long>): List<StoredFile> = inChunks(ids) { q.filesByIds(it, ::storedFile).executeAsList() }

    internal fun indexedIn(ids: Collection<Long>): Map<Long, SourceFile> =
        inChunks(ids) { q.filesWithContent(it, ::storedFile).executeAsList() }.associate { it.id to it.file }

    fun countsByState(): Map<FileState, Long> = q.countByState { state, count -> state to count }.executeAsList().toMap()

    /** Pending files of [kinds], counted no further than [limit]. */
    fun pendingUpTo(kinds: Set<Kind>, limit: Long): Long = q.pendingUpTo(kinds.map { it.name }, limit).executeAsOne()

    /** Pending files per kind, read once on the caller's thread. */
    fun pendingByKind(): Map<Kind, Long> = q.countByKindState { kind, state, count -> Triple(Kind.valueOf(kind), state, count) }.executeAsList()
        .filter { it.second == FileState.PENDING }.associate { it.first to it.third }

    /** Any write to files or chunks, once per transaction: one query's flow, so one write is one emission. */
    internal fun countChanges(): Flow<Unit> = q.tailChunkCount().asFlow().map { }

    /** Files alike for the counts: kind, state, partial and [Reach] bits, and how many. */
    private class Group(val kind: Kind, val state: FileState, val partial: Boolean, val reach: Long, val n: Long) {
        fun has(bit: Long) = (reach and bit) != 0L
    }

    private enum class Coverage { READ, PARTIAL, WAITING, NAME, ERROR }

    private class Outcome(val kind: Kind, val coverage: Coverage, val later: Boolean, val meaning: Boolean, val words: Boolean, val n: Long)

    /** The reading contract's buckets; tails and the meaning upgrade count only with [includeTails]. */
    private fun Group.outcome(kinds: Set<Kind>, includeTails: Boolean): Outcome {
        val tails = includeTails && has(Reach.TAIL_TEXT)
        // Words read with no vector yet wait for meaning: a count, never Partly read for the missing vectors.
        val upgrade = includeTails && state == FileState.INDEXED && has(Reach.MEANING_QUEUED) && !has(Reach.MEANING_REACHED)
        val coverage = when {
            kind !in kinds -> Coverage.NAME
            has(Reach.CONTENT) -> if (state != FileState.INDEXED || partial || (tails && !upgrade)) Coverage.PARTIAL else Coverage.READ
            state == FileState.SKIPPED -> Coverage.ERROR
            state == FileState.INDEXED -> Coverage.NAME
            else -> Coverage.WAITING
        }
        return Outcome(
            kind,
            coverage,
            later = includeTails && has(Reach.TAIL_QUEUED) && !upgrade,
            meaning = upgrade && kind in kinds,
            words = includeTails && state == FileState.INDEXED && has(Reach.WORDS_QUEUED) && kind in kinds,
            n,
        )
    }

    /**
     * The whole library is one scan of files_by_reach; [ids] (the sample) adds a lookup of those rows only. No
     * transaction: on Android one takes the write lock, so the reader's writes would queue behind the counts. A write
     * landing between two of these statements notifies [countChanges] again, so the counts that follow are whole.
     */
    internal fun countsNow(ids: Collection<Long>? = null, includeTails: Boolean = true, kinds: Set<Kind> = prefs().kinds - Kind.OTHER): Counts {
        restored.value
        val group = { kind: String, state: FileState, partial: Long, reach: Long, n: Long -> Group(Kind.valueOf(kind), state, partial != 0L, reach, n) }
        val library = q.reachCounts(group).executeAsList()
        val planned = ids?.let { inChunks(it) { part -> q.reachCountsIn(part, group).executeAsList() } }
        val outcomes = library.map { it.outcome(kinds, includeTails) }
        val scoped = planned?.map { it.outcome(kinds, includeTails) } ?: outcomes
        fun List<Outcome>.count(coverage: Coverage) = filter { it.coverage == coverage }.sumOf { it.n }
        val all = library.groupingBy { it.kind to it.state }.fold(0L) { n, g -> n + g.n }
        val pending = planned?.filter { it.state == FileState.PENDING }?.groupingBy { it.kind }?.fold(0L) { n, g -> n + g.n }
        val rows = if (pending == null) {
            all
        } else {
            all.filterKeys { it.second != FileState.PENDING } + Kind.entries.associate { (it to FileState.PENDING) to (pending[it] ?: 0L) }
        }
        val scheduled = scoped.count(Coverage.WAITING)
        val progress = ReadingProgress(
            read = outcomes.count(Coverage.READ),
            partlyRead = outcomes.count(Coverage.PARTIAL),
            scheduled = scheduled,
            notScheduled = outcomes.count(Coverage.WAITING) - scheduled,
            nameOnly = outcomes.count(Coverage.NAME),
            couldntRead = outcomes.count(Coverage.ERROR),
            laterPasses = scoped.filter { it.coverage == Coverage.PARTIAL && it.later }.sumOf { it.n },
            sample = ids != null,
            meaningWaiting = scoped.filter { it.meaning }.sumOf { it.n },
            meaningNameOnly = scoped.filter { it.meaning && it.coverage == Coverage.NAME }.sumOf { it.n },
            wordsWaiting = scoped.filter { it.words }.sumOf { it.n },
            rereads = (rows.filterKeys { it.second == FileState.PENDING && it.first in kinds }.values.sum() - scheduled).coerceAtLeast(0),
            counted = meta(LAST_FULL_SCAN_KEY) != null,
            notNow = ids != null && flag(TASTE_DECIDED_KEY) &&
                meta(SETUP_SESSION_KEY) == null,
        )
        val tails = if (includeTails && ids != null) tailCountsIn(ids) else null
        val indexed = library.filter { it.state == FileState.INDEXED }
        return Counts(
            byState = rows.entries.groupingBy { it.key.second }.fold(0L) { n, e -> n + e.value },
            byKind = all.entries.groupingBy { it.key.first }.fold(0L) { n, e -> n + e.value },
            tailChunks = if (!includeTails) 0 else tails?.first ?: q.tailChunkCount().executeAsOne(),
            tailFiles = if (!includeTails) 0 else tails?.second ?: q.tailFileCount().executeAsOne(),
            byKindState = rows,
            waiting = progress.notScheduled,
            trial = ids != null,
            progress = progress,
            sessionRead = sessionReadCount(kinds),
            sampleProgress = if (ids == null) {
                null
            } else {
                ReadingProgress(
                    read = scoped.count(Coverage.READ),
                    partlyRead = scoped.count(Coverage.PARTIAL),
                    scheduled = progress.scheduled,
                    nameOnly = scoped.count(Coverage.NAME),
                    couldntRead = scoped.count(Coverage.ERROR),
                    laterPasses = progress.laterPasses,
                    sample = true,
                    meaningWaiting = progress.meaningWaiting,
                    meaningNameOnly = progress.meaningNameOnly,
                    wordsWaiting = progress.wordsWaiting,
                    rereads = progress.rereads,
                )
            },
            readByKind = outcomes.filter { it.coverage == Coverage.READ || it.coverage == Coverage.PARTIAL }
                .groupingBy { it.kind }.fold(0L) { n, o -> n + o.n },
            meaning = MeaningCounts(
                notAdded = indexed.filterNot { it.has(Reach.ANY_VECTOR) }.sumOf { it.n },
                partlyAdded = indexed.filter { it.has(Reach.ANY_VECTOR) && it.has(Reach.NO_VECTOR) }.sumOf { it.n },
                added = indexed.filter { it.has(Reach.ANY_VECTOR) && !it.has(Reach.NO_VECTOR) }.sumOf { it.n },
            ),
        )
    }

    /** The bits of files.reach; refreshReach in Index.sq says what each means. */
    internal object Reach {
        const val CONTENT = 1L
        const val TAIL_TEXT = 2L
        const val TAIL_QUEUED = 4L
        const val MEANING_QUEUED = 8L
        const val MEANING_REACHED = 16L
        const val ANY_VECTOR = 32L
        const val NO_VECTOR = 64L
        const val WORDS_QUEUED = 128L
    }

    /** The [limit] newest files of [kinds], newest first. */
    fun newestFiles(kinds: Set<Kind>, limit: Int): List<StoredFile> = q.filesNewestOfKinds(kinds.map { it.name }, limit.toLong(), ::storedFile).executeAsList()

    fun folderCount(): Long = q.folderCount().executeAsOne()

    /** How many files are at least [minSize] bytes, and their total size. */
    fun largeFiles(minSize: Long): Pair<Long, Long> = q.largeFiles(minSize) { n, bytes -> n to (bytes ?: 0L) }.executeAsOne()

    /** Indexed files of which only the name is searchable: nothing inside them became a chunk. */
    fun nameOnlyCount(): Long = q.nameOnlyCount().executeAsOne()

    fun setStarred(uri: String, starred: Boolean, at: Long) {
        if (starred) q.star(at, uri) else q.unstar(uri)
        saveUserState()
    }

    /** Moves stars of files that are gone to the same file under a new uri; see Index.sq. */
    internal fun relinkStars() {
        // Counts every orphaned star, moved or not: a spare save at worst.
        if (q.relinkStars().value > 0) saveUserState()
    }

    /** Every starred URI of a file still in the index, as a HashSet so a row's star is one lookup. */
    fun starredUris(): Set<String> = q.starredUris().executeAsList().toHashSet()

    /** Starred files that are still in the index, most recently starred first. */
    fun starredFiles(limit: Int, offset: Int = 0): List<StoredFile> = q.starredFiles(limit.toLong(), offset.toLong(), ::storedFile).executeAsList()

    fun starredCount(): Long = q.starredCount().executeAsOne()

    /** [starredFiles] without OTHER, for Home's strip. */
    fun starredVisible(limit: Int): List<StoredFile> = q.starredVisible(limit.toLong(), ::storedFile).executeAsList()

    fun starredVisibleCount(): Long = q.starredVisibleCount().executeAsOne()

    /** The earliest capture time of a photo that has one, or null. */
    fun mediaTakenSince(): Long? = q.mediaTakenSince().executeAsOne().MIN

    /** Photos and videos captured in [[from], [to]]: count, videos among them, and a cover id (a photo if any). */
    fun mediaTakenBetween(from: Long, to: Long): MediaSpan =
        q.mediaTakenBetween(from, to) { n, videos, cover -> MediaSpan(n, videos ?: 0L, cover) }.executeAsOne()

    /** Photos and videos captured in [[from], [to]], oldest first. */
    fun filesTakenBetween(from: Long, to: Long, limit: Int, offset: Int = 0): List<StoredFile> =
        q.filesTakenBetween(from, to, limit.toLong(), offset.toLong(), ::storedFile).executeAsList()

    /** [person]'s photos, newest first (Faces.kt). */
    fun personFiles(person: Long, limit: Int, offset: Int = 0): List<StoredFile> =
        faces.personFiles(person, limit.toLong(), offset.toLong(), ::storedFile).executeAsList()

    internal fun lastChunkId(): Long = q.lastChunkId().executeAsOne()

    /** New usable chunks include successful later passes; deleting older library files cannot subtract session work. */
    internal fun sessionReadCount(kinds: Set<Kind>): Long {
        val start = meta(SESSION_START_KEY)?.toLongOrNull() ?: return 0
        return if (!prefs().started) {
            meta(SESSION_READ_KEY)?.toLongOrNull() ?: 0
        } else {
            q.sessionReadCount(start, kinds.map { it.name }).executeAsOne()
        }
    }

    fun chunkCount(): Long = q.chunkCount().executeAsOne()

    fun addRecentQuery(query: String, at: Long) {
        q.addRecentQuery(query.trim(), at)
    }

    /** The newest ten, newest first. */
    fun recentQueries(): List<String> = q.recentQueries().executeAsList()

    fun removeRecentQuery(query: String) {
        q.removeRecentQuery(query.trim())
    }

    /** Saved searches, the latest saved first. */
    fun savedSearches(): List<String> = q.savedSearches().executeAsList()

    fun saveSearch(phrase: String, at: Long) {
        q.upsertSavedSearch(phrase, at)
    }

    fun removeSavedSearch(phrase: String) {
        q.deleteSavedSearch(phrase)
    }

    fun clearRecentQueries() {
        q.clearRecentQueries()
    }

    fun meta(key: String): String? {
        restored.value
        return q.getMeta(key).executeAsOneOrNull()
    }

    fun setMeta(key: String, value: String) {
        q.setMeta(key, value)
        if (key == PREFS_KEY) saveUserState()
    }

    internal fun deleteMeta(key: String) {
        q.deleteMeta(key)
    }

    /** Into a database with no settings yet (new, or deleted and made again); never through [meta] or [setMeta]. */
    private fun restoreUserState() {
        val file = userState ?: return
        if (q.getMeta(PREFS_KEY).executeAsOneOrNull() != null) return
        val state = try {
            file.read()?.let { raw ->
                val saved = JSON.parseToJsonElement(raw).jsonObject["prefs"]
                JSON.decodeFromString<UserState>(raw).copy(prefs = saved?.takeUnless { it == JsonNull }?.let { decodePrefs(it.toString()) })
            } ?: return
        } catch (e: Exception) {
            // The class only: a parse error quotes the file, and the file holds file names.
            log("user state is unreadable (${e::class.simpleName}); starting without it", null)
            return
        }
        transaction {
            // A new index starts its journey over: its stages are to come, not new files.
            state.prefs?.let { q.setMeta(PREFS_KEY, JSON.encodeToString(it.copy(stagesDone = null, stageNote = null))) }
            state.starred.forEach { q.restoreStar(it.uri, it.starredAt, it.name, it.size, it.modifiedAt) }
        }
    }

    private fun saveUserState() {
        val file = userState ?: return
        restored.value
        val prefs = q.getMeta(PREFS_KEY).executeAsOneOrNull()?.let { runCatching { JSON.decodeFromString<Prefs>(it) }.getOrNull() }
        val starred = q.allStars { uri, at, name, size, modifiedAt -> StarredRow(uri, at, name, size, modifiedAt) }.executeAsList()
        try {
            file.write(JSON.encodeToString(UserState(prefs, starred)))
        } catch (e: Exception) {
            log("user state not saved (${e::class.simpleName})", null)
        }
    }

    /**
     * Refills the keyword tables once after an upgrade recreated them empty, and writes the rows that hold CJK again
     * until done when the tables were written with another [FTS_TOKENS] (before CJK pieces, or by that refill, which
     * copies text whole and clears the key); true if either ran. A page per transaction, so writes never wait long.
     */
    fun rebuildFtsIfPending(): Boolean {
        val refill = meta("fts_rebuild") != null
        if (!refill && meta(FTS_TOKENS_KEY) == FTS_TOKENS) return false
        if (refill) q.rebuildFts()
        paged(FTS_PAGE, { it.id }) { after ->
            transactionWithResult {
                q.ftsChunkPage(after, FTS_PAGE).executeAsList().onEach { c ->
                    if (hasCjk(c.text) || hasCjk(c.labels)) {
                        q.deleteFts(c.id)
                        insertFts(c.id, c.text, c.labels)
                    }
                }
            }
        }
        paged(FTS_PAGE, { it.id }) { after ->
            transactionWithResult {
                q.ftsFilePage(after, FTS_PAGE).executeAsList().onEach { f ->
                    if (hasCjk(f.name) || hasCjk(f.folder)) {
                        q.deleteFileFts(f.id)
                        insertFileFts(f.id, f.name, f.folder)
                    }
                }
            }
        }
        setMeta(FTS_TOKENS_KEY, FTS_TOKENS)
        return true
    }

    companion object {
        const val DB_NAME = "retriever.db"

        private const val SIGNATURE_KEY = "model_signature"
        private const val PROFILE_KEY = "profile"
        private const val TAKEN_AT_KEY = "taken_at_backfills"

        /** How the keyword tables' text was written; a new value rewrites it once ([rebuildFtsIfPending]). */
        private const val FTS_TOKENS_KEY = "fts_tokens"
        private const val FTS_TOKENS = "cjk-bigrams"
        private const val FTS_PAGE = 500L

        /** The key Prefs.kt keeps settings under. */
        private const val PREFS_KEY = "prefs"
        private val JSON = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
        private val NON_WORD = Regex("[^\\p{L}\\p{M}\\p{N}]+")

        /** Keyword matches ranked per query. */
        internal const val FTS_CAP = 5_000L

        /**
         * Rows per page of a bulk read. Android refills a 2 MB cursor window by running the query again from its first
         * row, so a result past one window costs quadratic steps; this many rows of files, names or vectors fit in one.
         */
        internal const val PAGE_ROWS = 4_000L

        /**
         * Drops every table, index and trigger and creates the current schema: for an index written by a newer app
         * (a downgrade), which the files can rebuild. Settings and stars come back from the user-state file, as after a
         * deleted index. Virtual tables go first, taking their shadow tables with them.
         */
        fun resetSchema(driver: SqlDriver) {
            val objects = driver.executeQuery(null, "SELECT type, name, sql FROM sqlite_master WHERE name NOT LIKE 'sqlite%'", { c ->
                QueryResult.Value(
                    buildList {
                        while (c.next().value) {
                            val type = c.getString(0) ?: continue
                            add(Triple(type, c.getString(1) ?: continue, c.getString(2).orEmpty()))
                        }
                    },
                )
            }, 0).value
            val (virtual, plain) = objects.partition { it.third.startsWith("CREATE VIRTUAL TABLE", ignoreCase = true) }
            for ((type, name) in virtual + plain) driver.execute(null, "DROP ${type.uppercase()} IF EXISTS \"${name.replace("\"", "\"\"")}\"", 0)
            IndexDb.Schema.create(driver).value
        }

        /** Query tokens; the FTS tables fold case and accents themselves with the same unicode61 tokenizer. */
        fun ftsTokens(s: String): List<String> = s.lowercase().split(NON_WORD).filter { it.isNotEmpty() }

        /**
         * One MATCH term per token, each a list of its pieces: one, or a CJK run's ([cjkBigrams]), searched as a phrase.
         * The last piece of the last token matches as a prefix; a one- or two-letter prefix ("a*") matches almost every
         * row, so short ones match exactly, except one CJK character, whose pieces start with it.
         */
        private fun matchTerms(tokens: List<List<String>>) = tokens.mapIndexed { i, pieces ->
            val last = pieces.last()
            val prefix = i == tokens.lastIndex && endsInPrefix(tokens)
            val phrase = (pieces.dropLast(1) + if (prefix) "$last*" else last).joinToString(" ")
            if (prefix && pieces.size == 1) phrase else "\"$phrase\""
        }

        /** Whether the last piece of the last token matches as a prefix ([matchTerms]). */
        private fun endsInPrefix(tokens: List<List<String>>): Boolean = tokens.last().last().let { if (hasCjk(it)) singleCjk(it) else it.length >= 3 }

        /** BM25 (k1 = 1.2, b = 0.75) from FTS4 matchinfo 'pcnalx': little-endian uint32s. */
        fun bm25(info: ByteArray): Double {
            fun u(i: Int): Double = (
                (info[i * 4].toLong() and 0xFF) or
                    ((info[i * 4 + 1].toLong() and 0xFF) shl 8) or
                    ((info[i * 4 + 2].toLong() and 0xFF) shl 16) or
                    ((info[i * 4 + 3].toLong() and 0xFF) shl 24)
                ).toDouble()
            val phrases = u(0).toInt()
            val cols = u(1).toInt()
            val n = u(2)
            var score = 0.0
            for (p in 0 until phrases) {
                for (c in 0 until cols) {
                    val avg = u(3 + c).coerceAtLeast(1.0)
                    val len = u(3 + cols + c)
                    val x = 3 + 2 * cols + 3 * (p * cols + c)
                    val tf = u(x)
                    val df = u(x + 2)
                    val idf = kotlin.math.ln((n - df + 0.5) / (df + 0.5) + 1)
                    score += idf * tf * 2.2 / (tf + 1.2 * (0.25 + 0.75 * len / avg))
                }
            }
            return score
        }
    }
}

/**
 * Every row past [after] once, in id order: [page] reads (and handles) at most [size] rows past an id, each page past the
 * last one's, and a short page is the last.
 */
private inline fun <T> paged(size: Long, id: (T) -> Long, after: Long = Long.MIN_VALUE, page: (after: Long) -> List<T>) {
    var last = after
    while (true) {
        val rows = page(last)
        if (rows.size < size) return
        last = id(rows.last())
    }
}

/** Android 11's SQLite binds at most 999 variables, so a long `IN ?` list runs in parts. */
private inline fun <K, T> inChunks(items: Collection<K>, run: (Collection<K>) -> List<T>): List<T> =
    if (items.isEmpty()) emptyList() else items.chunked(500).flatMap(run)

private fun nameEntry(id: Long, name: String, folder: String, kind: String, at: Long): NameEntry = NameEntry(id, name, folder, Kind.valueOf(kind), at)

private fun storedFile(
    id: Long,
    uri: String,
    name: String,
    folder: String,
    mime: String,
    kind: String,
    size: Long,
    modifiedAt: Long,
    state: FileState,
    attempts: Long,
    partial: Long,
    takenAt: Long?,
    reach: Long,
    quickHash: String?,
    fullHash: String?,
    priority: Long,
): Store.StoredFile = Store.StoredFile(
    id,
    SourceFile(uri, name, folder, mime, Kind.valueOf(kind), size, modifiedAt, takenAt),
    attempts.toInt(),
    state,
    partial != 0L,
    contentRead = (reach and Store.Reach.CONTENT) != 0L,
    quickHash = quickHash,
    fullHash = fullHash,
    priority = priority,
)

private const val DAY_MS = 86_400_000L
