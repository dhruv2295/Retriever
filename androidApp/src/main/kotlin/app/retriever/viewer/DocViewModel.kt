package app.retriever.viewer

import android.content.Context
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.retriever.core.ChunkText
import app.retriever.core.DocKind
import app.retriever.core.FileState
import app.retriever.core.Kind
import app.retriever.core.Retriever
import app.retriever.core.SourceFile
import app.retriever.core.Store
import app.retriever.core.TEXT_BYTES
import app.retriever.core.Words
import app.retriever.core.decodeText
import app.retriever.core.docKind
import app.retriever.core.nameMatchRanges
import app.retriever.indexing.IndexService
import app.retriever.nav.DocRoute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.mp.KoinPlatform
import java.io.ByteArrayOutputStream

/** What the reader shows: the text the index holds for a file, read once. */
sealed interface DocUi {
    data object Loading : DocUi

    /**
     * [matchIndex]: the paragraph the hit is in, where the list opens; [matches]: every paragraph holding the [query]'s words.
     * [sections]: an office file's locator per paragraph ("slide 2", "sheet Expenses"), shown as a heading where it changes;
     * empty when the text has none.
     */
    data class Text(
        val paragraphs: List<String>,
        val matchIndex: Int,
        val query: String,
        val matches: List<Int> = emptyList(),
        val sections: List<String> = emptyList(),
    ) : DocUi

    /**
     * A text file read as itself and shown in its own format: Markdown, HTML, CSV, JSON, code or plain text. [truncated]:
     * only the file's first [TEXT_BYTES] are here. The matches of [query] are found by the view, in what it shows.
     */
    data class Rich(val kind: DocKind, val rawText: String, val truncated: Boolean, val query: String) : DocUi

    /** The file waits to be read; nothing is wrong with it. */
    data object NotReadYet : DocUi

    /** Read, and nothing came of it (names only, or no words in it). */
    data object Empty : DocUi

    /** The index has no such file, or reading it threw. */
    data object Failed : DocUi
}

@OptIn(ExperimentalCoroutinesApi::class)
class DocViewModel(val route: DocRoute, private val retriever: Retriever, private val store: Store) : ViewModel() {

    /** Wakes the reader after [processNow]: the app's [IndexService]; nothing without Koin, and a test's own. */
    internal var indexNow: () -> Unit = { KoinPlatform.getKoinOrNull()?.getOrNull<IndexService>()?.indexNow() }

    /** How the file is shown, from its name and type. */
    val kind: DocKind = docKind(route.name, route.mime)

    /**
     * The file's own text and whether it was cut at [TEXT_BYTES], or null when it can't be read (no app context, a
     * revoked grant, a test's made-up address). A test's own.
     */
    internal var readRaw: suspend (String) -> Pair<String, Boolean>? = { uri ->
        KoinPlatform.getKoinOrNull()?.getOrNull<Context>()?.let { readTextFile(it, uri) }
    }

    private val reload = MutableStateFlow(0)

    private val _messages = Channel<String>(Channel.BUFFERED)

    /** One-off words for the snackbar. */
    val messages: Flow<String> = _messages.receiveAsFlow()

    /**
     * A text file is read straight from its bytes, so it shows at once, even before the index reaches it. Otherwise (an
     * office file, or one that can't be opened) the index's text, read again whenever a file changes (renamed, deleted,
     * asked for next) and as the reader goes on after [processNow].
     */
    val ui: StateFlow<DocUi> = flow {
        val raw = if (kind.canReadDirectly) directText() else null
        if (raw != null) {
            emit(DocUi.Rich(kind, raw.first, raw.second, route.query))
            return@flow
        }
        emitAll(
            combine(retriever.fileRevision, reload) { _, _ -> }.flatMapLatest {
                docUi(route.query, route.locator, kind) {
                    // A file opened from a list has no id yet; the index finds it by address. One another app opened
                    // isn't there: its text is read now.
                    val file = withContext(Dispatchers.IO) { if (route.fileId != 0L) store.storedById(route.fileId) else store.fileByUri(route.uri) }
                    file?.let { it.state to retriever.fileText(it.id) }
                        ?: (FileState.INDEXED to retriever.readText(SourceFile(route.uri, route.name, "", route.mime, Kind.DOC, 0, 0)))
                }
            },
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DocUi.Loading)

    private suspend fun directText(): Pair<String, Boolean>? = try {
        readRaw(route.uri)?.takeIf { it.first.isNotBlank() }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /**
     * "Process now": the file goes to the front of the reading queue and the reader wakes. The text is read again each
     * time the reader finishes a file, until this one is no longer waiting.
     */
    fun processNow() {
        viewModelScope.launch {
            try {
                retriever.prioritizeFile(route.uri)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _messages.send(Words.strings.couldntFinishThat)
                return@launch
            }
            indexNow()
            _messages.send(Words.strings.filePrioritized)
            retriever.state.map { it.processed + it.failed to it.running }
                .distinctUntilChanged()
                .drop(1)
                .takeWhile { ui.value == DocUi.NotReadYet }
                .collect { reload.update { it + 1 } }
        }
    }
}

/**
 * The first [TEXT_BYTES] of the file at [uri] as text, and whether there was more; null when nothing opens it. The
 * bytes are decoded as the indexer decodes them.
 */
internal suspend fun readTextFile(context: Context, uri: String): Pair<String, Boolean>? = withContext(Dispatchers.IO) {
    context.contentResolver.openInputStream(uri.toUri())?.use { input ->
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (out.size() <= TEXT_BYTES) {
            val n = input.read(buffer, 0, minOf(buffer.size, TEXT_BYTES + 1 - out.size()))
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        val bytes = out.toByteArray()
        val truncated = bytes.size > TEXT_BYTES
        decodeText(if (truncated) bytes.copyOf(TEXT_BYTES) else bytes) to truncated
    }
}

/** [loadDoc] off the main thread: its match scan runs over every paragraph, up to megabytes of text. */
internal fun docUi(query: String, locator: String, kind: DocKind = DocKind.PLAIN, read: suspend () -> Pair<FileState, List<ChunkText>>?): Flow<DocUi> =
    flow { emit(loadDoc(query, locator, kind, read)) }.flowOn(Dispatchers.Default)

/**
 * Reads the file's state and chunks with [read] (null: no such file) and picks the paragraph to open on. A missing file
 * or a read that throws is [DocUi.Failed]. Markdown, code and JSON whose file couldn't be read directly are shown
 * formatted from the indexed text; an office file's chunks keep their locators as section headings.
 */
internal suspend fun loadDoc(query: String, locator: String, kind: DocKind = DocKind.PLAIN, read: suspend () -> Pair<FileState, List<ChunkText>>?): DocUi {
    val (state, chunks) = try {
        read() ?: return DocUi.Failed
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        return DocUi.Failed
    }
    if (chunks.isEmpty()) return if (state == FileState.PENDING) DocUi.NotReadYet else DocUi.Empty
    if (kind == DocKind.MARKDOWN || kind == DocKind.CODE || kind == DocKind.JSON) {
        return DocUi.Rich(kind, chunks.joinToString("\n\n") { it.text }, truncated = false, query = query)
    }
    // The hit's own page or time first; within it, the paragraph that holds the query's words.
    val here = if (locator.isEmpty()) emptyList() else chunks.indices.filter { chunks[it].locator == locator }
    val matches = chunks.indices.filter { nameMatchRanges(chunks[it].text, query).isNotEmpty() }
    val match = (if (here.isEmpty()) matches.firstOrNull() else here.firstOrNull { matches.binarySearch(it) >= 0 }) ?: here.firstOrNull() ?: 0
    val sections = if (kind == DocKind.OFFICE && chunks.any { it.locator.isNotBlank() }) chunks.map { it.locator } else emptyList()
    return DocUi.Text(chunks.map { it.text }, match, query, matches, sections)
}

/** The match after ([step] 1) or before (-1) paragraph [from], wrapping round the ends; null when nothing matches. */
internal fun stepMatch(matches: List<Int>, from: Int, step: Int): Int? =
    if (step > 0) matches.firstOrNull { it > from } ?: matches.firstOrNull() else matches.lastOrNull { it < from } ?: matches.lastOrNull()
