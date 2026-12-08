package app.retriever.search

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.retriever.core.FileState
import app.retriever.core.Kind
import app.retriever.core.Person
import app.retriever.core.Question
import app.retriever.core.ReadExtent
import app.retriever.core.Retriever
import app.retriever.core.SearchEngine
import app.retriever.core.SearchPhase
import app.retriever.core.SearchSort
import app.retriever.core.SearchTiming
import app.retriever.core.SourceFile
import app.retriever.core.UpgradeStage
import app.retriever.core.Words
import app.retriever.core.android.ImageBytes
import app.retriever.core.isStale
import app.retriever.core.midWord
import app.retriever.core.onFull
import app.retriever.core.onNames
import app.retriever.core.showsEmpty
import app.retriever.files.Selection
import app.retriever.nav.SearchRoute
import app.retriever.ui.components.DocPage
import app.retriever.ui.launchCatching
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZonedDateTime
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds

/** A photo to search by; [uri] names it in the [Question]. Not a data class: equality is identity, so each pick searches. */
@Immutable
class Similar(val uri: String, val label: String?, val thumb: ImageBitmap? = null)

/** Search input owned by the ViewModel; the UI receives only [similar], whose thumbnail is never modified. */
class PickedPhoto(val similar: Similar, val jpeg: ByteArray)

/** The Date chip's choices, each counted back from local midnight, so today is one of the days. */
enum class DatePreset {
    LAST_7_DAYS,
    LAST_30_DAYS,
    THIS_YEAR,
    ;

    /** (from inclusive, to exclusive), epoch ms of capture time, in [now]'s zone. */
    fun range(now: ZonedDateTime): Pair<Long, Long> {
        val today = now.toLocalDate()
        val (start, end) = when (this) {
            LAST_7_DAYS -> today.minusDays(6) to today.plusDays(1)
            LAST_30_DAYS -> today.minusDays(29) to today.plusDays(1)
            THIS_YEAR -> today.withDayOfYear(1).let { it to it.plusYears(1) }
        }
        return start.atStartOfDay(now.zone).toInstant().toEpochMilli() to end.atStartOfDay(now.zone).toInstant().toEpochMilli()
    }
}

/**
 * A [Question] with the filters the screen sets beside it, which core's [Question] doesn't hold: the same words in
 * another folder, date, person or order are another question.
 */
data class SearchQuestion(
    val question: Question,
    val folder: String? = null,
    val datePreset: DatePreset? = null,
    val personId: Long? = null,
    val sort: SearchSort = SearchSort.RELEVANCE,
)

/** People the People chip offers: named ones only, most photos first. */
private const val NAMED_PEOPLE = 20

data class SearchUi(
    val query: String = "",
    val chip: Kind? = null,
    val similar: Similar? = null,
    /** What the results area shows: "nothing found" only when [SearchPhase.showsEmpty] for [question]. */
    val phase: SearchPhase = SearchPhase.Idle,
    /** Counts the answers to new questions, so the screen starts each at its top; a better answer to the same one doesn't. */
    val answer: Int = 0,
    /** Files in the answer that were not read whole. */
    val extents: Map<Long, ReadExtent> = emptyMap(),
    /** This phone finds files by their names and words only. */
    val textOnly: Boolean = false,
    /** A pass for the question is running. A words-only answer waiting to be asked again is not, so its hits stay undimmed. */
    val searching: Boolean = false,
    val vectorLane: Boolean = true,
    /** "No matches" was seen often enough to show it without motion. */
    val quietNoMatch: Boolean = false,
    /** The model was removed in Settings: names and words answer until it downloads again. */
    val modelMissing: Boolean = false,
    /** The model is in place and tuned ([Retriever.setUp]); before that, reading adds no meaning. */
    val setUp: Boolean = false,
    /** The meaning upgrade's stage, for the hint under few results; the screen fills it in. */
    val upgrade: UpgradeStage = UpgradeStage.UNAVAILABLE,
    val recent: List<String> = emptyList(),
    val starredUris: Set<String> = emptySet(),
    /** Only starred files. */
    val onlyStarred: Boolean = false,
    /** Search the words as typed, without turning "screenshots last week" into filters. */
    val literal: Boolean = false,
    /** Something the person asked for failed; the screen says so once and calls [SearchViewModel.errorShown]. */
    val error: String? = null,
    /** The demo's planned files: every search stays inside them (the demo screen). Null: the whole library. */
    val scope: List<Long>? = null,
    /** The demo's files still waiting, processed and planned ([TasteProgress]), and its photos read; only while [scope] is set. */
    val unread: Int = 0,
    val sampleDone: Int = 0,
    val samplePlanned: Int = 0,
    val photosRead: Int = 0,
    /** The answer filled its limit, so [SearchViewModel.showMore] may find more. */
    val more: Boolean = false,
    /** Keeps the search to this folder and those under it; null, every folder. */
    val folder: String? = null,
    val datePreset: DatePreset? = null,
    /** Keeps the photos showing this person; [personName] is what the chip says. */
    val personId: Long? = null,
    val personName: String? = null,
    val sort: SearchSort = SearchSort.RELEVANCE,
    /** The searches the person saved, the latest saved first. */
    val savedSearches: List<String> = emptyList(),
    /** What the People chip offers: named people, most photos first. */
    val namedPeople: List<Person> = emptyList(),
    /** A short word on what was just done (a search saved); the screen says it once and calls [SearchViewModel.noticeShown]. */
    val notice: String? = null,
) {
    /** Searching by photo needs the model and, on the first run, enough photos read for it to mean something. */
    val canSearchByPhoto get() = !wordsOnly && (scope == null || photosRead >= PHOTOS_FOR_PHOTO_SEARCH)

    /** No model to search by meaning: a words-only phone, or the optional download not in place and tuned. */
    val wordsOnly get() = Words.wordsOnly(textOnly, modelMissing, setUp)

    /** What the fields ask now. A search by photo ignores the words. */
    val question: Question get() = Question(if (similar != null) "" else query.trim(), chip, similar?.uri, onlyStarred, literal, scope)

    /** [question] with the screen's own filters; a search by photo looks in every folder. */
    val searchQuestion: SearchQuestion get() = SearchQuestion(question, folder.takeIf { similar == null }, datePreset, personId, sort)
}

/** Photos read before the first run's search offers the photo button. */
const val PHOTOS_FOR_PHOTO_SEARCH = 5

/** Files read in a burst ask an empty answer again once, after the burst. */
private const val INDEXED_SETTLE_MS = 2_000L

/** What the person set. [photo] carries the bytes of the photo [SearchUi.similar] shows. */
private data class Input(
    val query: String = "",
    val chip: Kind? = null,
    val photo: PickedPhoto? = null,
    val onlyStarred: Boolean = false,
    val literal: Boolean = false,
    val scope: List<Long>? = null,
    val folder: String? = null,
    val datePreset: DatePreset? = null,
    val personId: Long? = null,
    val personName: String? = null,
    val sort: SearchSort = SearchSort.RELEVANCE,
) {
    val question
        get() = SearchQuestion(
            Question(if (photo != null) "" else query.trim(), chip, photo?.similar?.uri, onlyStarred, literal, scope),
            // A search by photo looks in every folder, so the folder chip neither narrows nor re-asks it.
            folder.takeIf { photo == null },
            datePreset,
            personId,
            sort,
        )
}

/** A question as a search asks it: [photo] by identity, so picking the same photo again searches its new bytes. */
private data class Ask(val question: SearchQuestion, val photo: PickedPhoto?, val limit: Int = SearchTiming.LIMIT) {
    val blank get() = photo == null && question.question.text.isEmpty()
}

/** What the screen shows beside the answer, gathered so [SearchViewModel.ui] combines few flows. */
private data class Side(val recent: List<String>, val error: String?, val notice: String?, val saved: List<String>, val people: List<Person>)

/** What a search said about [question], in the order it said it. */
private sealed interface Step {
    val question: SearchQuestion

    /** The fields ask something new; steps for any other question are old from here on. */
    data class Asked(override val question: SearchQuestion) : Step

    data class Names(override val question: SearchQuestion, val result: SearchEngine.SearchResult) : Step

    /** A full pass started: the first, a words-only answer asked again, or a retry. */
    data class Started(override val question: SearchQuestion) : Step

    /** Nothing yet for a word still being typed: the answer on screen stays until typing pauses. */
    data class Waiting(override val question: SearchQuestion) : Step

    /** [more]: it filled its limit, so a bigger one may find more. */
    data class Full(override val question: SearchQuestion, val result: SearchEngine.SearchResult, val askAgain: Boolean, val more: Boolean) : Step

    data class Read(override val question: SearchQuestion, val extents: Map<Long, ReadExtent>) : Step

    data class Failed(override val question: SearchQuestion) : Step
}

/** What the steps so far put on screen. [first] is the question whose first answer counted in [answer]. */
private data class Shown(
    val asked: SearchQuestion? = null,
    val phase: SearchPhase = SearchPhase.Idle,
    /** The question, filters and all, that put [phase] up; core's phase knows only its [Question]. */
    val phaseFor: SearchQuestion? = null,
    val first: SearchQuestion? = null,
    val answer: Int = 0,
    val searching: Boolean = false,
    val vectorLane: Boolean = true,
    val extents: Map<Long, ReadExtent> = emptyMap(),
    val quietNoMatch: Boolean = false,
    /** This step put up a "no matches" for its question; [quiet] says whether it was seen often enough before. */
    val noMatch: Boolean = false,
    val more: Boolean = false,
) {
    fun after(step: Step, quiet: () -> Boolean): Shown {
        val next = take(step)
        val q = next.asked?.question
        val noMatch = q != null && next.phase.showsEmpty(q) && !phase.showsEmpty(q)
        return next.copy(noMatch = noMatch, quietNoMatch = if (noMatch) quiet() else quietNoMatch)
    }

    private fun take(step: Step): Shown {
        val key = step.question
        val q = key.question
        if (step is Step.Asked) {
            // Retyping the same words is a new search: its first answer counts again.
            // Not searching yet: typed words wait for the pause, and the search marks itself when it starts.
            if (q.text.isEmpty() && q.similarTo == null) return Shown(key, answer = answer, quietNoMatch = quietNoMatch)
            // The same words under other filters: core's phase can't tell the old answer from the new one, so it goes.
            val refiltered = phase !is SearchPhase.Idle && phaseFor != key && !phase.isStale(q)
            return if (refiltered) {
                copy(
                    asked = key,
                    searching = false,
                    phase = SearchPhase.Searching(q),
                    phaseFor = key,
                )
            } else {
                copy(asked = key, searching = false)
            }
        }
        if (key != asked) return this
        val next = when (step) {
            is Step.Started -> copy(searching = true)

            is Step.Waiting -> copy(searching = false)

            is Step.Read -> copy(extents = step.extents)

            is Step.Failed -> copy(phase = SearchPhase.Failed(q), searching = false)

            // A names answer that comes after the full one (or its failure) says nothing new.
            is Step.Names -> if ((phase is SearchPhase.Results || phase is SearchPhase.Failed) && !phase.isStale(q)) {
                this
            } else {
                answered(phase.onNames(q, step.result), step.result).copy(searching = true, more = false)
            }

            is Step.Full -> answered(
                phase.onFull(q, step.result, step.askAgain),
                step.result,
            ).copy(searching = false, vectorLane = step.result.vectorLane, more = step.more)
        }
        return if (next.phase !== phase) next.copy(phaseFor = key) else next
    }

    /** An empty names answer leaves the earlier words' answer up: it answers nothing here, so the screen keeps its place. */
    private fun answered(next: SearchPhase, r: SearchEngine.SearchResult): Shown {
        val q = asked
        if (q == null || next !is SearchPhase.Results || next.isStale(q.question)) return copy(phase = next)
        val ids = r.hits.mapTo(HashSet()) { it.fileId }
        return copy(phase = next, first = q, answer = if (first == q) answer else answer + 1, extents = extents.filterKeys { it in ids })
    }
}

/** [recentShortcuts] gets the latest searches after they change. */
@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
class SearchViewModel(private val retriever: Retriever, private val recentShortcuts: RecentShortcuts, private val photos: PhotoReader) : ViewModel() {
    private val input = MutableStateFlow(Input())
    private val retries = MutableStateFlow(0)
    private val recent = MutableStateFlow(emptyList<String>())
    private val error = MutableStateFlow<String?>(null)
    private val notice = MutableStateFlow<String?>(null)

    /** The local clock the Date chip counts back from; replaced in tests. */
    internal var now: () -> ZonedDateTime = { ZonedDateTime.now() }

    private val saved: StateFlow<List<String>> = retriever.savedSearches()
        .catch { Log.e("Retriever", "SearchViewModel", it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val namedPeople: StateFlow<List<Person>> = retriever.people()
        .map { people -> people.filter { !it.name.isNullOrBlank() }.sortedByDescending { it.photos }.take(NAMED_PEOPLE) }
        .catch { Log.e("Retriever", "SearchViewModel", it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** "Show more" for a question: its bigger limit. Another question asks the first page again. */
    private val more = MutableStateFlow<Pair<SearchQuestion, Int>?>(null)
    private var typing: Job? = null
    private var scrolling = false
    private var started = false

    /**
     * Once per ViewModel: a retained screen keeps its edits; after process death its route restores the original search.
     * [folder] keeps it to that folder from the first search on.
     */
    fun start(route: SearchRoute, folder: String? = null) {
        if (started) return
        started = true
        if (folder != null) setFolder(folder)
        when {
            route.photo != null -> searchPhoto(route.photo)

            route.run -> {
                recentShortcuts.used(route.query)
                submit(route.query)
            }
        }
    }

    /** The question with the typed words debounced; clearing them, a chip, a filter or a photo asks at once. */
    private val typed = input.map { it.query }.distinctUntilChanged().debounce { if (it.isBlank()) 0L else SearchTiming.PAUSE_MS }
    private val asks = combine(typed, input, more) { q, i, m ->
        val question = i.copy(query = q).question
        Ask(question, i.photo, m?.takeIf { it.first == question }?.second ?: SearchTiming.LIMIT)
    }.distinctUntilChanged()

    /** File names alone, in memory, first once typing paused; a search by photo has none. */
    private val names: Flow<Step> = asks.mapLatest { a ->
        val key = a.question
        val q = key.question
        if (a.blank || a.photo != null) return@mapLatest null
        val (from, to) = dates(key)
        // The quick answer failing is no news: the full one is on its way.
        logged {
            retriever.searchNames(
                q.text, q.kind?.let(::setOf), SearchTiming.LIMIT, q.starredOnly, q.literal, q.scope,
                folder = key.folder, from = from, to = to, personIds = key.personId?.let(::setOf), sort = key.sort,
            )
        }?.let { Step.Names(key, it) }
    }.filterNotNull()

    /** The Date chip's span for [key], counted now: (null, null) for any time. */
    private fun dates(key: SearchQuestion): Pair<Long?, Long?> = key.datePreset?.range(now()) ?: (null to null)

    /** The full search once typing paused, asked again on Retry, when files change and when files read may fill an empty answer. */
    private val full: Flow<Step> = combine(asks, retries, retriever.fileRevision) { a, _, _ -> a }.flatMapLatest(::fullSearch)

    private val shown: StateFlow<Shown> = merge(input.map { Step.Asked(it.question) }.distinctUntilChanged(), names, full)
        .scan(Shown()) { s, step -> s.after(step) { retriever.prefs.value.noMatchSeen >= SearchTiming.NO_MATCH_QUIET_AFTER } }
        .onEach { if (it.noMatch) launchCatching { retriever.updatePrefs { p -> p.copy(noMatchSeen = p.noMatchSeen + 1) } } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, Shown())

    /** The short read's progress, only while a screen scopes the search to it. */
    private val library = combine(
        retriever.setUp,
        retriever.modelMissing,
        retriever.starred,
        input.map { it.scope != null }.distinctUntilChanged().flatMapLatest { if (it) retriever.tasteProgress() else flowOf(null) },
    ) { setUp, missing, starred, p ->
        SearchUi(
            textOnly = retriever.textOnly,
            setUp = setUp == true,
            modelMissing = missing,
            starredUris = starred,
            unread = p?.pending ?: 0,
            sampleDone = p?.done ?: 0,
            samplePlanned = p?.planned ?: 0,
            photosRead = p?.byKind[Kind.PHOTO]?.first ?: 0,
        )
    }

    private val side = combine(recent, error, notice, saved, namedPeople, ::Side)

    val ui: StateFlow<SearchUi> = combine(input, shown, side, library) { i, s, side, lib ->
        lib.copy(
            query = i.query,
            chip = i.chip,
            similar = i.photo?.similar,
            onlyStarred = i.onlyStarred,
            literal = i.literal,
            scope = i.scope,
            phase = s.phase,
            answer = s.answer,
            extents = s.extents,
            searching = s.searching,
            vectorLane = s.vectorLane,
            quietNoMatch = s.quietNoMatch,
            more = s.more,
            folder = i.folder,
            datePreset = i.datePreset,
            personId = i.personId,
            personName = i.personName,
            sort = i.sort,
            recent = side.recent,
            error = side.error,
            notice = side.notice,
            savedSearches = side.saved,
            namedPeople = side.people,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, SearchUi(textOnly = retriever.textOnly))

    /** Not kept past process death: the search runs again then, and its answer may differ. */
    val selection = Selection()

    init {
        // Files read since an answer found nothing may hold the match: ask the same question again. Only an empty
        // answer, so a list being read never reshuffles; and core's counts are watched only while one is on screen, not
        // for every write of a reading run behind other screens or in the background. Reading waits while a search
        // runs, so the count read on subscribing is the one the answer saw, and is dropped.
        viewModelScope.launch {
            ui.map { it.phase.showsEmpty(it.question) }.distinctUntilChanged().flatMapLatest { empty ->
                if (!empty) {
                    emptyFlow()
                } else {
                    retriever.counts().map { it.byState[FileState.INDEXED] }.distinctUntilChanged().drop(1).debounce(INDEXED_SETTLE_MS)
                }
            }.collect { retry() }
        }
        launchCatching { loadRecent() }
        // A whole new answer (a chip changed, files changed): a picked file it no longer holds can't stay picked.
        viewModelScope.launch {
            ui.mapNotNull { (it.phase as? SearchPhase.Results)?.takeIf { r -> r.complete }?.result?.hits }
                .distinctUntilChanged()
                .collect { hits -> selection.keepOnly(hits.map { it.file.uri }) }
        }
    }

    /**
     * One full pass for [a], cancelled by the next question. Words only, because the model was still opening (it opens on
     * focus and holds the lock for seconds): asked again in a moment, a few times, for results by meaning; not when there
     * is no model to wait for.
     */
    private fun fullSearch(a: Ask): Flow<Step> = flow {
        if (a.blank) return@flow
        val key = a.question
        val q = key.question
        val kinds = q.kind?.let(::setOf)
        var askedAgain = 0
        while (true) {
            emit(Step.Started(key))
            val r = logged {
                if (a.photo != null) {
                    // A search by photo has no weak tail.
                    retriever.searchImage(a.photo.jpeg, kinds, a.limit, q.starredOnly, q.scope, a.photo.similar.uri).let {
                        it.copy(strongCount = it.hits.size)
                    }
                } else {
                    val (from, to) = dates(key)
                    retriever.search(
                        q.text, kinds, a.limit, q.starredOnly, q.literal, q.scope,
                        folder = key.folder, from = from, to = to, personIds = key.personId?.let(::setOf), sort = key.sort,
                    )
                }
            }
            if (r == null) {
                emit(Step.Failed(key))
                return@flow
            }
            if (r.hits.isEmpty() && a.photo == null && midWord(input.value.query)) {
                emit(Step.Waiting(key))
                delay(SearchTiming.TYPING_MS.milliseconds)
            }
            val noModelComing = retriever.textOnly || retriever.modelMissing.value || retriever.setUp.value != true
            val again = !r.vectorLane && !noModelComing && askedAgain < SearchTiming.WORDS_ONLY_RETRIES
            emit(Step.Full(key, r, again, r.hits.size >= a.limit))
            // After the rows are up; the read notes join them a moment later.
            logged { retriever.readExtents(r.hits.map { it.fileId }) }?.let { emit(Step.Read(key, it)) }
            if (!again) return@flow
            askedAgain++
            delay(SearchTiming.WORDS_ONLY_WAIT_MS.milliseconds)
        }
    }

    /** [block]'s value, or null when it failed, logged. A cancellation (a newer question) goes through. */
    private suspend fun <T> logged(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e("Retriever", "search failed", e)
        null
    }

    /** Typing words ends a search by photo; clearing the words drops the filters with them. */
    fun setQuery(q: String) {
        val before = input.value.query
        input.update {
            when {
                q.isBlank() -> if (it.query.isNotBlank()) {
                    it.copy(query = q, chip = null, onlyStarred = false, literal = false, datePreset = null, personId = null, personName = null)
                } else {
                    it.copy(query = q)
                }

                q.trim() == it.query.trim() -> it.copy(query = q, photo = null)

                else -> it.copy(query = q, photo = null, literal = false)
            }
        }
        if (q != before) typed()
    }

    /** Indexing stays out of the way for a moment after each keystroke; a search running holds it off in core. */
    private fun typed() {
        typing?.cancel()
        retriever.setUiBusy(true)
        typing = viewModelScope.launch {
            delay(SearchTiming.TYPING_MS)
            typing = null
            retriever.setUiBusy(scrolling)
        }
    }

    /** Keeps every search inside [ids] (the first run's planned files); null lifts it. */
    fun setScope(ids: List<Long>?) = input.update { it.copy(scope = ids) }

    fun setChip(kind: Kind?) = input.update { it.copy(chip = kind) }

    fun setOnlyStarred(on: Boolean) = input.update { it.copy(onlyStarred = on) }

    /** Keeps the search to [folder] and the folders under it; null widens it to every file again. */
    fun setFolder(folder: String?) = input.update { it.copy(folder = folder) }

    fun setDatePreset(preset: DatePreset?) = input.update { it.copy(datePreset = preset) }

    /** Keeps the photos showing [person]; null shows everyone again. */
    fun setPerson(person: Person?) = input.update { it.copy(personId = person?.id, personName = person?.name) }

    fun setSort(sort: SearchSort) = input.update { it.copy(sort = sort) }

    /** The bookmark on the field: saves the words searched, or removes them when already saved, and says which. */
    fun toggleSavedSearch() {
        val q = input.value.query.trim()
        if (q.isEmpty()) return
        val wasSaved = q in saved.value
        attempt {
            if (wasSaved) retriever.removeSavedSearch(q) else retriever.saveSearch(q)
            notice.value = if (wasSaved) Words.strings.searchRemoved else Words.strings.searchSaved
        }
    }

    fun noticeShown() {
        notice.value = null
    }

    /** The X on the understood filters: search the words as typed. */
    fun searchWordsAsTyped() = input.update { it.copy(literal = true) }

    fun setStarred(file: SourceFile, on: Boolean) = attempt { retriever.setStarred(file.uri, on) }

    /** The search bar took focus: the first touch is the time to ready search. Focus alone, e.g. browsing results, isn't busy. */
    fun setFocused(on: Boolean) {
        if (on) launchCatching { retriever.warmSearch() }
    }

    fun setScrolling(on: Boolean) {
        scrolling = on
        retriever.setUiBusy(scrolling || typing != null)
    }

    fun retry() = retries.update { it + 1 }

    /** The answer on screen, asked again for another page of results. */
    fun showMore() {
        val q = shown.value.asked ?: return
        more.update { m -> q to (m?.takeIf { it.first == q }?.second ?: SearchTiming.LIMIT) + SearchTiming.LIMIT }
    }

    /** The keyboard's search key, or a suggestion picked. */
    fun submit(q: String = input.value.query) {
        setQuery(q)
        record(q)
    }

    private var reviewDue = false

    /** Counts an opened result; the store rating is requested on coming back to the results ([takeReviewDue]). */
    fun resultOpened() = launchCatching { if (retriever.resultOpened()) reviewDue = true }

    fun takeReviewDue(): Boolean = reviewDue.also { reviewDue = false }

    fun opened() {
        input.value.let { if (it.photo == null) record(it.query) }
    }

    private fun record(q: String) {
        if (q.isBlank()) return
        attempt {
            retriever.recordQuery(q)
            loadRecent()
            if (retriever.prefs.value.rememberSearches) recentShortcuts.push(recent.value)
        }
    }

    fun removeRecent(q: String) = attempt {
        retriever.removeRecentQuery(q)
        loadRecent()
        recentShortcuts.push(recent.value)
    }

    fun clearRecent() = attempt {
        retriever.clearRecentQueries()
        loadRecent()
        recentShortcuts.push(recent.value)
    }

    /** Settings can clear the searches while this screen stays alive behind it. */
    fun refreshRecent() = launchCatching { loadRecent() }

    private suspend fun loadRecent() {
        recent.value = retriever.recentQueries()
    }

    fun findSimilar(file: SourceFile) = showSimilar(file.uri, file.name)

    /** A photo from the picker. */
    fun searchPhoto(uri: String) = showSimilar(uri, null)

    private fun showSimilar(uri: String, label: String?) = attempt {
        val picked = photos.read(uri, label)
        if (picked == null) {
            error.value = Words.strings.couldntOpenPhoto
            return@attempt
        }
        input.update { it.copy(photo = picked, query = "") }
    }

    fun clearSimilar() = input.update { it.copy(photo = null) }

    fun errorShown() {
        error.value = null
    }

    /** Cleared while typing, the typing pause would never end: reading would wait for the UI for good. */
    override fun onCleared() = retriever.setUiBusy(false)

    /** Something the person asked for: a failure is logged and said on screen. */
    private fun attempt(block: suspend () -> Unit) = launchCatching(onError = {
        Log.e("Retriever", "SearchViewModel", it)
        error.value = Words.strings.thatDidntWork
    }) { block() }
}

/** A picked photo or a file as the search by photo needs it, or null when it can't be read. */
fun interface PhotoReader {
    suspend fun read(uri: String, label: String?): PickedPhoto?
}

/** A JPEG at most 1024 px on its longest side, decoded once here, not in composition: the chip shows it as its avatar. */
fun photoReader(context: Context) = PhotoReader { uri, label ->
    withContext(Dispatchers.IO) { ImageBytes.jpeg(context, uri.toUri(), 1024) }?.let { jpeg ->
        val thumb = withContext(Dispatchers.Default) { avatar(jpeg) }
        PickedPhoto(Similar(uri, label, thumb), jpeg)
    }
}

/** The avatar is 24 dp: decoded subsampled to at least [AVATAR_PX] on its short side, not the whole 1024 px (about 3 MB). */
internal fun avatar(jpeg: ByteArray): ImageBitmap? = DocPage.decodeSampled(jpeg, AVATAR_PX, ::minOf)?.asImageBitmap()

/** 24 dp on the densest screens, with room to spare. */
private const val AVATAR_PX = 128
