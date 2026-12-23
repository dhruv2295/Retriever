package app.retriever.core

import app.retriever.core.Words.NBSP

/**
 * Italian (it): a machine translation of [English], awaiting review by a native speaker. Checked by translating the
 * sheet (copy-it.txt) back into English with Google Translate.
 * Informal "tu", as Android and iOS Italian use. Plural: 1 is singular, everything else (0 included) plural.
 *
 * Glossary, so a reviewer can check every sentence uses the same words:
 * - process: "elaborare" (elaborato, elaborazione), never "leggere", "analizzare", "indicizzare". Scan: "scansione".
 * - search by description: "ricerca per descrizione" (verb form: "cercare per descrizione").
 * - found by name: "trovato dal nome"; found by what's inside: "trovato dal contenuto".
 * - processed in part: "elaborato in parte".
 * - file, foto, video, audio, PDF, screenshot and app don't change in the plural; foto and app are feminine.
 * - phone: "telefono" (masculine, like "iPhone" and "iPad", so "il tuo"/"questo" fit all three).
 * - Battery Saver (Android) and Low Power Mode (iOS): both systems call it "Risparmio energetico".
 * - Allow access to manage all files: "Consenti l’accesso per gestire tutti i file" (Android's setting).
 * - Settings: "Impostazioni"; Files: "File"; Photos: "Foto"; Downloads: "Download"; Home: "Home"; People: "Persone".
 * - On this day: "Accadde oggi", as in Apple's Photos. Photos library: "Libreria foto".
 * - starred: "preferito" (the collection: "Preferiti"); faces: "volti"; demo: "demo"; mobile data: "dati mobili";
 *   delete: "eliminare"; remove: "rimuovere"; add: "aggiungere"; couldn't: "Impossibile" with the infinitive.
 * - Quotes «»; percent without a space ("50%").
 */
internal object Italian : Strings {
    private fun plural(n: Long, one: String, many: String): String = "${formatCount(n)} ${if (n == 1L) one else many}"

    private fun device(words: DeviceWords) = if (words.ios) words.device else "telefono"

    private const val POWER_SAVE = "Risparmio energetico"

    private fun processed(n: Long) = if (n == 1L) "elaborato" else "elaborati"

    /** Photos are feminine in Italian, and so is a scope of them ("foto preferite"); every other kind is masculine. */
    private fun feminine(scope: String) = scope.startsWith("foto", ignoreCase = true)

    /** "nelle tue foto", "nei tuoi PDF". */
    private fun inYour(scope: String) = (if (feminine(scope)) "nelle tue " else "nei tuoi ") + scope

    private fun joined(parts: List<String>) = if (parts.size <=
        1
    ) {
        parts.firstOrNull().orEmpty()
    } else {
        parts.dropLast(1).joinToString(", ") + " e " + parts.last()
    }

    override val sentenceGap = " "

    override val modified = "Data di modifica"
    override val taken = "Data dello scatto"

    override fun files(n: Long) = "${formatCount(n)} file"

    override fun photos(n: Long) = "${formatCount(n)} foto"

    override fun videos(n: Long) = "${formatCount(n)} video"

    override fun photosAndVideos(n: Long) = "${formatCount(n)} ${if (n == 1L) "foto o video" else "foto e video"}"

    override fun readOf(done: Long, total: Long) = "${formatCount(done)} di ${files(total)} ${processed(total)}"

    override fun meaningOf(done: Long, total: Long) = "${formatCount(done)} di ${files(total)} con ricerca per descrizione"

    override fun facesOf(done: Long, total: Long) =
        "${formatCount(done)} di ${photos(total)} ${if (total == 1L) "controllata" else "controllate"} per trovare persone"

    override val processedInPart = "Elaborato in parte"
    override val couldntBeOpened = "Impossibile aprire"
    override val stillToProcess = "Da elaborare"
    override val longFilesStillBeingFinished = "File lunghi ancora da completare"
    override val checkedForPeople = "Foto già controllate per trovare persone"
    override val stillToCheckForPeople = "Foto ancora da controllare per trovare persone"

    override fun largeFiles(n: Long) = "${files(n)} oltre 100${NBSP}MB"

    override fun readCount(read: Long) = "${files(read)} ${processed(read)}"

    override fun partlyReadCount(n: Long) = "${formatCount(n)} ${processed(n)} in parte"

    override fun extent(extent: ReadExtent?) = when (extent) {
        ReadExtent.FIRST_PART -> "Elaborato in parte · solo l’inizio"
        ReadExtent.MEANING_LIMITED -> "Elaborato in parte · impossibile completare la ricerca per descrizione"
        ReadExtent.FIRST_PART_MEANING_LIMITED -> "Elaborato in parte · solo l’inizio, senza ricerca per descrizione"
        ReadExtent.FIRST_PART_DEEPENING -> "Elaborato in parte · per ora solo l’inizio"
        ReadExtent.DEEPENING -> "Elaborato in parte · la ricerca per descrizione arriverà più tardi"
        ReadExtent.WHOLE, null -> null
    }

    override val couldntProcessLabel = "Impossibile elaborare"
    override val notProcessedYet = "Non ancora elaborato"
    override val partRestToCome = "Elaborato in parte · il resto arriverà più tardi"
    override val partCouldntFinish = "Elaborato in parte · impossibile completare"

    override fun kindLabel(kind: Kind) = when (kind) {
        Kind.PDF -> "PDF"
        Kind.DOC -> "Documento"
        Kind.SCREENSHOT -> "Screenshot"
        Kind.PHOTO -> "Foto"
        Kind.AUDIO -> "Audio"
        Kind.VIDEO -> "Video"
        Kind.OTHER -> "File"
    }

    override fun kindLabelPlural(kind: Kind) = when (kind) {
        Kind.PDF -> "PDF"
        Kind.DOC -> "Documenti"
        Kind.SCREENSHOT -> "Screenshot"
        Kind.PHOTO -> "Foto"
        Kind.AUDIO -> "Audio"
        Kind.VIDEO -> "Video"
        Kind.OTHER -> "Altri file"
    }

    override fun kindsInSentence(kind: Kind) = kindLabelPlural(kind).let { if (it.length > 1 && it[1].isUpperCase()) it else it.lowercase() }

    override fun spokenPage(page: Int) = "pagina $page"

    override fun spokenTime(hours: Long, minutes: Long, seconds: Long): String {
        val parts = listOf(
            Triple(hours, "ora", "ore"),
            Triple(minutes, "minuto", "minuti"),
            Triple(seconds, "secondo", "secondi"),
        ).filter { it.first > 0 }.map { (n, one, many) -> plural(n, one, many) }
        return "Posizione: " + joined(parts).ifEmpty { "0 secondi" }
    }

    override fun textOnlyNote(ramGb: Int, words: DeviceWords) =
        "Questo ${device(words)} ha $ramGb${NBSP}GB di memoria, troppo pochi per la ricerca per descrizione, " +
            "quindi Retriever trova i file dal nome e dalle parole che contengono."

    override fun notReadYet(files: Long) = "${formatCount(files)} da elaborare"

    override fun couldntProcess(files: Long) = "Impossibile elaborare ${files(files)}"

    override val details = "Dettagli"
    override val starting = "Avvio in corso…"
    override val processingNow = "In elaborazione"
    override val recentlyProcessed = "Elaborati di recente"
    override val processingYourFiles = "Elaborazione dei tuoi file"
    override val pause = "Metti in pausa"
    override val processTheseKinds = "Elabora questi tipi di file"

    override val continueAction = "Continua"
    override val tryAgain = "Riprova"
    override val download = "Scarica"
    override val notNow = "Non ora"
    override val cancel = "Annulla"
    override val done = "Fine"

    override fun helloTitle(textOnly: Boolean) = if (textOnly) "Trova i file da ciò che contengono" else "Trova qualsiasi cosa descrivendola"

    override val helloBody = "Foto, screenshot, documenti e video, in un’unica ricerca."
    override val forExample = "Ad esempio"
    override val helloExamples = listOf(
        Words.HelloExample("password del Wi-Fi mandata dal padrone di casa", "Screenshot del 14 marzo", "Dice «Password Wi-Fi: …»"),
        Words.HelloExample("cane che dorme sul divano", "Foto di domenica scorsa", "Trovata dal contenuto", needsModel = true),
        Words.HelloExample("il mio contratto d’affitto", "Contratto d’affitto 2025.pdf", "Pagina 3, la copia firmata"),
    )
    override val downloads = "Download"

    override fun onDevice(words: DeviceWords) = "I tuoi file vengono elaborati sul tuo ${device(words)}"

    override val getStarted = "Inizia"

    override fun downloadNote(size: String) = "Include un download di $size, una sola volta, tramite Wi-Fi."

    override fun downloadLine(size: String) = "Un solo download di $size, soltanto tramite Wi-Fi"

    override val accessTitle = "Scegli dove può cercare Retriever"
    override val accessBody = "Scegli una o più opzioni. Puoi aggiungerne altre in seguito."
    override val allow = "Consenti"
    override val allowAccess = "Consenti l’accesso"
    override val choose = "Scegli"
    override val chooseMore = "Scegli altro"
    override val settings = "Impostazioni"
    override val documents = "Documenti"
    override val includesScreenshots = "Include gli screenshot"
    override val allowed = "Consentito"
    override val somePhotos = "Alcune foto selezionate"
    override val photosOff = "Accesso disattivato. Attivalo in Impostazioni."
    override val pickFolders = "Scegli cartelle in File, come Download"

    override fun foldersAdded(n: Long) = plural(n, "cartella aggiunta", "cartelle aggiunte")

    override val androidAccessBody = "Così puoi trovare qualsiasi foto, documento o download descrivendolo."
    override val accessScanning = "Retriever inizia ora la scansione delle tue foto e dei tuoi file, così puoi cercarli."
    override val startScanning = "Avvia la scansione"
    override val allFilesOff =
        "Attiva «Consenti l’accesso per gestire tutti i file» per cercare in tutto il telefono, oppure scegli cosa includere."
    override val includeTitle = "Scegli cosa includere"
    override val sharedFilesAndFolders = "File e cartelle su questo telefono"
    override val photosAndVideosLabel = "Foto e video"
    override val addFolder = "Aggiungi una cartella"
    override val nothingSelected = "Nessun file ancora selezionato. Scegli delle foto o una cartella per iniziare."

    override fun wholeDeviceNote(words: DeviceWords) =
        "Retriever esamina il contenuto dei file su questo ${device(words)}, così puoi trovarli da ciò che contengono."

    override val firstLook = "Un primo sguardo ai tuoi file recenti"

    override fun firstSearchHint(state: DescriptionState) = if (state == DescriptionState.READY) "Descrivi una foto o un file" else "Cerca per nome o parole"

    override fun descriptionLine(state: DescriptionState, percent: Int?) = when (state) {
        DescriptionState.DOWNLOADING -> "Download della ricerca per descrizione" + (percent?.let { " · $it%" } ?: "")
        DescriptionState.WAITING_FOR_WIFI -> "In attesa del Wi-Fi per scaricare la ricerca per descrizione."
        DescriptionState.PREPARING -> "Preparazione della ricerca per descrizione"
        DescriptionState.FAILED -> "Il download della ricerca per descrizione si è interrotto."
        DescriptionState.NO_SPACE -> "Spazio libero insufficiente per scaricare la ricerca per descrizione."
        DescriptionState.READY, DescriptionState.NOT_STARTED, DescriptionState.UNAVAILABLE -> null
    }

    override val descriptionReady = "La ricerca per descrizione è pronta"
    override val descriptionReadyBody = "Ora descrivi i tuoi file recenti per trovarli."

    override val homeIntroTitle = "Cosa succede ora"
    override val homeIntroBody = "La scansione continua mentre usi altre app, con una notifica da cui puoi metterla in pausa."
    override val gotIt = "OK"
    override val newFiles = "Foto e file nuovi"
    override val newFilesBody = "I nuovi file vengono elaborati nei momenti che scegli in Impostazioni."
    override val notifyWhenSearchable = "Avvisami quando si può cercare in tutto"
    override val caughtUpNoticeTitle = "Ora puoi cercare in tutto"

    override fun caughtUpNotice(files: Long, textOnly: Boolean) =
        (if (files == 1L) "Retriever ha elaborato ${files(files)}. " else "Retriever ha elaborato tutti i ${files(files)}. ") +
            when {
                !textOnly -> "Descrivi qualsiasi cosa per trovarla."
                files == 1L -> "Trovalo dal nome o dalle parole che contiene."
                else -> "Trovali dal nome o dalle parole che contengono."
            }

    override fun recentFiles(n: Long) = when (n) {
        0L -> "I tuoi file recenti"
        1L -> "Il tuo file più recente"
        else -> "I tuoi ${formatCount(n)} file recenti"
    }

    override fun otherFiles(rest: Long?) = when (rest) {
        null -> "Il resto dei tuoi file"
        1L -> "L’altro file"
        else -> "Gli altri ${files(rest)}"
    }

    override fun readTime(span: ReadSpan, nights: Int, words: DeviceWords): String {
        val time = when (span) {
            ReadSpan.UNDER_AN_HOUR -> "meno di un’ora"
            ReadSpan.A_FEW_HOURS -> "alcune ore"
            ReadSpan.A_NIGHT -> "circa una notte"
            ReadSpan.NIGHTS -> "circa ${plural(nights.toLong(), "notte", "notti")}"
        }
        val where = when {
            words.ios -> " con Retriever aperto e il caricabatterie collegato, e di più in background"
            span >= ReadSpan.A_NIGHT -> " con il caricabatterie collegato"
            else -> ""
        }
        return "Per elaborarli tutti serve $time$where.".let {
            if (span == ReadSpan.A_FEW_HOURS ||
                (span == ReadSpan.NIGHTS && nights != 1)
            ) {
                it.replace("serve", "servono")
            } else {
                it
            }
        }
    }

    override fun onceOnDevice(words: DeviceWords) = "Una sola volta, sul tuo ${device(words)}"

    override fun onceOnDeviceBody(words: DeviceWords) = "Retriever elabora ogni file una sola volta, qui sul tuo ${device(words)}, " +
        "e i tuoi file non lo lasciano mai. Il tuo ${device(words)} potrebbe scaldarsi durante il lavoro; Retriever si mette in pausa se diventa troppo caldo."

    override fun recentFilesBody(state: DescriptionState) = when (state) {
        DescriptionState.READY -> "Trovali descrivendoli."

        DescriptionState.UNAVAILABLE -> "Trovali per nome o parole. La ricerca per descrizione richiede un telefono con più memoria."

        DescriptionState.WAITING_FOR_WIFI -> "Trovali già ora per nome o parole. In attesa del Wi-Fi per completare un download da fare una sola volta."

        DescriptionState.FAILED -> "Trovali già ora per nome o parole. Il download si è interrotto."

        DescriptionState.NO_SPACE -> "Trovali già ora per nome o parole. Non c’è abbastanza spazio libero per scaricare la ricerca per descrizione."

        // Not "one-time": after a chip build fails on its first run, this is the second download.
        DescriptionState.NOT_STARTED -> "Trovali già ora per nome o parole. La ricerca per descrizione richiede un download."

        DescriptionState.DOWNLOADING, DescriptionState.PREPARING ->
            "Trovali già ora per nome o parole. La ricerca per descrizione arriverà al termine della configurazione."
    }

    override fun recentFilesAction(state: DescriptionState, size: String) = when (state) {
        DescriptionState.WAITING_FOR_WIFI -> "Usa i dati mobili ($size)"
        DescriptionState.FAILED -> tryAgain
        DescriptionState.NOT_STARTED -> "Scarica $size"
        else -> null
    }

    override val demoPicking = "Scelta dei tuoi file recenti…"
    override val demoHint = "Scrivi una parola che ricordi di una foto, uno screenshot o un documento recente."

    override fun demoSearchScope(done: Long, finished: Boolean, words: DeviceWords) = when {
        finished -> "Trova qualsiasi file sul tuo ${device(words)} dal nome e cerca nel contenuto di ${files(done)} della demo."

        // The first frame: nothing processed yet, so no "0 demo files".
        done == 0L -> "Trova qualsiasi file sul tuo ${device(words)} dal nome."

        else -> "Trova qualsiasi file sul tuo ${device(words)} dal nome. " +
            "Cerca nel contenuto di ${files(done)} della demo ${processed(done)} finora."
    }

    override fun seeAll(files: Long) = if (files == 1L) "Vedi il file" else "Vedi i ${files(files)}"

    override val read = "Trovato dal contenuto"
    override val foundByName = "Trovato dal nome"
    override val foundBy = "Trovato da"

    override fun kindRead(read: Long, planned: Long, kind: Kind) =
        "${formatCount(read)} di ${formatCount(planned)} ${(if (planned == 1L) kindLabel(kind) else kindLabelPlural(kind)).let {
            if (kind == Kind.PDF) it else it.lowercase()
        }} " + if (kind == Kind.PHOTO) (if (planned == 1L) "elaborata" else "elaborate") else processed(planned)

    override val tryLabel = "Prova:"

    override val startProcessing = "Avvia elaborazione"

    override val progressChannel = "Avanzamento dell’elaborazione"
    override val progressChannelBody = "Mostra a che punto è l’elaborazione e avvisa una volta al termine della demo."
    override val demoDoneNoticeTitle = "La demo è terminata"

    override fun demoDoneNotice(done: Long, planned: Long) = "${readOf(done, planned)}. Apri Retriever per cercare."

    override val searchField = "Che cosa cerchi?"
    override val nameMatches = "Corrispondenze nel nome"
    override val textMatches = "Corrispondenze nel testo"
    override val searchingContents = "Ricerca nel contenuto dei file…"

    override fun copies(n: Int) = plural(n.toLong(), "copia", "copie")

    override fun openCopyIn(folder: String) = "Apri la copia in $folder"

    override val noMatches = "Nessun risultato"

    override fun noMatchesDetail(byMeaning: Boolean) =
        (if (byMeaning) "Descrivi cosa contiene o chiedi cosa dice." else "Prova con una parola presente nel contenuto o nel nome del file.") +
            " Aggiungi una data o un periodo, come «la settimana scorsa»."

    override val moreWaiting = "Retriever sta ancora elaborando i tuoi file, quindi riprova a cercare più tardi."
    override val searchFailed = "Impossibile completare la ricerca"
    override val showingNameMatches = "Corrispondenze nel nome"
    override val searchingWithoutModel = "Ricerca nei nomi e nel testo già elaborato"

    override fun matches(labels: List<String>) = "Corrispondenze: " + labels.joinToString(", ")

    private val monthNames = listOf(
        "gennaio", "febbraio", "marzo", "aprile", "maggio", "giugno", "luglio", "agosto", "settembre", "ottobre", "novembre", "dicembre",
    )
    private val weekdayNames = listOf("lunedì", "martedì", "mercoledì", "giovedì", "venerdì", "sabato", "domenica")

    override fun dateLabel(date: DateFilter) = when (date) {
        DateFilter.Today -> "oggi"

        DateFilter.Yesterday -> "ieri"

        is DateFilter.DaysAgo -> "${plural(date.days.toLong(), "giorno", "giorni")} fa"

        is DateFilter.Period -> when (date.unit) {
            PeriodUnit.WEEK -> if (date.last) "la settimana scorsa" else "questa settimana"
            PeriodUnit.MONTH -> if (date.last) "il mese scorso" else "questo mese"
            PeriodUnit.YEAR -> if (date.last) "l’anno scorso" else "quest’anno"
        }

        // Sunday is the one feminine weekday.
        is DateFilter.Weekday -> when (date.which) {
            Which.LAST -> weekdayNames[date.day] + if (date.day == 6) " scorsa" else " scorso"
            Which.THIS -> (if (date.day == 6) "questa " else "questo ") + weekdayNames[date.day]
            Which.BARE -> weekdayNames[date.day]
        }

        is DateFilter.Month -> monthNames[date.month - 1] + (date.year?.let { " $it" } ?: "")

        is DateFilter.Day -> "${if (date.day == 1) "1º" else "${date.day}"} ${monthNames[date.month - 1]}" + (date.year?.let { " $it" } ?: "")

        is DateFilter.Year -> "${date.year}"
    }

    /** "di" with the date, joined to its article: "della settimana scorsa", "dell’anno scorso", "dell’8 marzo", "di ieri". */
    private fun fromDate(date: DateFilter): String {
        val label = dateLabel(date)
        return when {
            date is DateFilter.Period && date.last -> when (date.unit) {
                PeriodUnit.WEEK -> "del$label"
                PeriodUnit.MONTH -> "del " + label.removePrefix("il ")
                PeriodUnit.YEAR -> "del$label"
            }

            date is DateFilter.Day -> if (date.day == 8 || date.day == 11) "dell’$label" else "del $label"

            date is DateFilter.Year -> "del $label"

            else -> "di $label"
        }
    }

    /** "nessuna foto", "nessuno screenshot", "nessun PDF": Italian says it in the singular. */
    private fun none(kind: Kind) = when (kind) {
        Kind.PHOTO -> "nessuna foto"
        Kind.SCREENSHOT -> "nessuno screenshot"
        Kind.OTHER -> "nessun altro file"
        Kind.PDF -> "nessun PDF"
        Kind.DOC, Kind.AUDIO, Kind.VIDEO -> "nessun " + kindLabel(kind).lowercase()
    }

    override fun noneFound(kinds: List<Kind>, people: List<String>, date: DateFilter?): String {
        val what = when {
            kinds.isNotEmpty() -> kinds.joinToString(" e ", transform = ::none)
            people.isEmpty() && date == null -> "nessun risultato"
            else -> "nessun file"
        }.replaceFirstChar(Char::uppercase)
        val of = if (people.isEmpty()) "" else " con " + people.joinToString(" e ")
        val from = date?.let { " ${fromDate(it)}" }.orEmpty()
        return "$what$from$of"
    }

    override fun relaxedNote(missing: String, scope: String?) = "$missing, quindi ecco " + when {
        scope == null -> "tutti i file."
        feminine(scope) -> "tutte le tue $scope."
        else -> "tutti i tuoi $scope."
    }

    override fun filterQuery(kind: Kind, date: DateFilter) = "${kindsInSentence(kind)} ${fromDate(date)}"

    override val downloadForDescription = "Scarica per la ricerca per descrizione"

    override val readingStatus = "Elaborazione"
    override val recentlyAdded = "Aggiunti di recente"
    override val moreOnPhone = "Sfoglia"
    override val allFolders = "Tutte le cartelle"

    override val howItWorks = "Come funziona Retriever e la tua privacy"
    override val whenToRead = "Quando elaborare"
    override val whatItCanSee = "Cosa può vedere Retriever"
    override val foldersToSkip = "Cartelle da ignorare"
    override val kindOff =
        "Se disattivi un tipo, Retriever trova ancora questi file dal nome, ma ne dimentica il contenuto. I tuoi file non vengono toccati."
    override val showOnThisDay = "Mostra «Accadde oggi» (foto di questa data negli anni passati)"

    override val people = "Persone"
    override val recognizePeople = "Riconosci le persone"
    override val peopleOfferTitle = "Trova le foto delle persone"
    override val peopleOfferBody =
        "Retriever può raggruppare i volti nelle tue foto, così puoi dare un nome a qualcuno e trovarlo per nome. " +
            "I volti vengono elaborati su questo telefono e non lo lasciano mai."
    override val turnOn = "Attiva"
    override fun wholeDeviceTitle(words: DeviceWords) = "Cerca in tutto il tuo ${device(words)}"
    override val wholeDeviceBody = "Trova anche i file in Download, WhatsApp e nelle cartelle delle altre app."
    override val allowAllFiles = "Consenti l’accesso a tutti i file"
    override val changeWhatsIncluded = "Cambia cosa è incluso"
    override val allFilesChoice = "Tutti i file"
    override val recommended = "Consigliato"
    override val allFilesChoiceBody = "Foto, documenti, download e file conservati da altre app. I risultati migliori."
    override val orOnly = "Oppure solo"
    override fun peopleChoiceBody(words: DeviceWords) = "Raggruppa i volti così puoi cercare per nome. Tutto resta su questo ${device(words)}."
    override fun peopleRowBody(words: DeviceWords) =
        "Trova le foto in base a chi c’è. I volti vengono raggruppati su questo ${device(words)}, dopo i tuoi file."
    override val recognizePeopleDetail =
        "Raggruppa i volti nelle tue foto così puoi dare un nome alle persone e trovarle per nome. " +
            "Elaborati su questo telefono, mai inclusi nei backup."
    override val forgetPeopleTitle = "Dimenticare tutti i volti e i nomi?"
    override val forgetPeopleBody = "Retriever dimentica i volti che ha raggruppato e i nomi che hai dato. Le tue foto non vengono toccate."
    override val forget = "Dimentica"
    override val notThisPerson = "Non è questa persona"
    override val addAName = "Aggiungi un nome"
    override val name = "Nome"
    override val save = "Salva"
    override val samePersonAs = "Stessa persona di…"
    override val samePersonAsk = "È la stessa persona?"
    override val samePersonYes = "Stessa persona"
    override val samePersonNo = "Non è la stessa"
    override val samePersonPrevious = "Coppia precedente"
    override val samePersonNext = "Coppia successiva"

    override fun pairOf(at: Int, of: Int) = "$at di $of"

    override fun facesToGo(left: Long) = "${photos(left)} da controllare per trovare persone"

    override val retrieversData = "Dati di Retriever"
    override val temporaryFiles = "File temporanei"

    override fun keptOn(size: String, words: DeviceWords) = "$size · su questo ${device(words)}"

    override val searchByMeaning = "Ricerca per descrizione"
    override val removeDownload = "Rimuovi il download della ricerca"
    override val removeDownloadAsk = "Rimuovere il download della ricerca?"
    override val namesStillWork = "Puoi ancora cercare i nomi dei file e il testo già elaborato."

    override fun downloaded(size: String) = "Scaricato · $size"

    override fun removeDownloadMessage(size: String?) =
        (if (size != null) "Così si liberano $size. " else "") + "$namesStillWork Per la ricerca per descrizione servirà di nuovo il download."

    override val freeUpSpace = "Libera spazio"
    override val largeFilesTitle = "File grandi"
    override val findDuplicates = "Trova file duplicati"
    override val neverDeletes = "Retriever non elimina mai nulla senza prima chiedertelo."

    override fun possibleCopies(n: Long) = if (n == 1L) "${files(n)} potrebbe essere una copia" else "${files(n)} potrebbero essere copie"

    override fun deleteFrom(words: DeviceWords) = "Elimina ${if (words.ios) "dall’${words.device}" else "dal telefono"}"

    override fun deleteConfirm(words: DeviceWords) = "Il file verrà eliminato dal tuo ${device(words)}."

    override val upgradeTitle = "Trova i file descrivendoli"
    override val waitingForWifi = "In attesa del Wi-Fi per il download"
    override val useMobileData = "Usa i dati mobili"
    override val waitForWifi = "Attendi il Wi-Fi"
    override val checkingDownload = "Verifica del download…"
    override val downloadFailed = "Download interrotto. Controlla la connessione e riprova."
    override val noSpace = "Spazio libero insufficiente per il download"
    override val tuneLeaving = "Puoi già cercare i nomi. La configurazione riprenderà quando torni."

    override fun upgradeBody(size: String, words: DeviceWords) = "Un solo download di $size tramite Wi-Fi. " +
        "Poi una ricerca come «tramonto in spiaggia» trova le foto anche senza quelle parole. Tutto resta su questo ${device(words)}."

    override fun downloadProgress(done: String, total: String, percent: Int) = "$done di $total · $percent%"

    override fun mobileDataAsk(size: String) = "Scaricare $size usando i dati mobili?"

    override fun freeUp(size: String) = "Libera $size per continuare"

    override fun tuneTitle(words: DeviceWords) = "Configurazione dell’elaborazione per questo ${device(words)}"

    override fun tuneBody(words: DeviceWords) = "Circa un minuto. Ricerca della velocità di elaborazione più adatta a questo ${device(words)}."

    override fun tuneFailed(words: DeviceWords) = "Impossibile completare la configurazione dell’elaborazione per questo ${device(words)}."

    override fun addingMeaning(done: Long, total: Long) = "Aggiunta della ricerca per descrizione · ${formatCount(done)} di ${files(total)}"

    override val meaningCatchingUp =
        "La ricerca per descrizione funziona già. I file elaborati prima che fosse pronta la ricevono man mano che Retriever va avanti."

    override fun scheduleTitle(schedule: ReadingSchedule) = when (schedule) {
        ReadingSchedule.CHARGING -> "Durante la ricarica"
        ReadingSchedule.BATTERY -> "Anche a batteria"
        ReadingSchedule.MANUAL -> "Quando la avvio io"
    }

    override fun statusAction(action: StatusAction) = when (action) {
        StatusAction.CONTINUE -> continueAction
        StatusAction.ALLOW_ACCESS -> allowAccess
        StatusAction.STOP -> "Interrompi"
        StatusAction.RESUME -> "Riprendi"
        StatusAction.DISMISS -> "Ignora"
        StatusAction.TRY_AGAIN -> tryAgain
        StatusAction.START -> startProcessing
        StatusAction.PAUSE -> pause
    }

    override fun stopCopy(stop: StopReason, words: DeviceWords) = when (stop) {
        StopReason.PAUSED -> "In pausa"
        StopReason.POWER_SAVE -> "In pausa · riprende quando $POWER_SAVE è disattivato"
        StopReason.HOT -> "In pausa · riprende quando il tuo ${device(words)} si raffredda"
        StopReason.LOW_BATTERY, StopReason.UNPLUGGED -> "In pausa · riprende quando colleghi il caricabatterie"
        StopReason.CHARGING_UP -> "In pausa · riprende quando la batteria è un po’ più carica"
        StopReason.MANUAL -> "Elaborazione solo quando la avvii tu"
        StopReason.DISK_FULL -> "In pausa, il tuo ${device(words)} è pieno"
        StopReason.DONE, StopReason.BUDGET -> "Breve pausa"
    }

    override val noAccessTitle = "Retriever non può vedere i tuoi file"

    override fun noAccessDetail(words: DeviceWords) =
        "La ricerca funziona ancora sui file già elaborati." + if (words.ios) " Si apriranno le Impostazioni del tuo ${device(words)}." else ""

    override val finishSetupTitle = "Completa la configurazione"
    override val finishSetupDetail = "Scegli in quali file può cercare Retriever."
    override val downloadPausedTitle = "Download in pausa"

    override fun downloadPausedDetail(words: DeviceWords, size: String) =
        "Il download riprende quando sei connesso al Wi-Fi. Se il tuo ${device(words)} è pieno, servono $size liberi."

    override fun downloadingTitle(percent: Int?) = "Download della ricerca per descrizione" + (percent?.let { " · $it%" } ?: "")

    override val downloadingDetail = "Puoi continuare a usare Retriever."

    override val addingDescriptionTitle = "Aggiunta della ricerca per descrizione in corso"
    override val allFilesProcessedTitle = "Tutti i file elaborati"
    override val gettingReadyTitle = "Preparazione…"
    override val notNowTitle = "Per ora puoi cercare solo per nome"

    override val lookingForFacesTitle = "Ricerca delle persone nelle tue foto"
    override val deepeningTitle = "Elaborazione del resto di alcuni file lunghi"
    override val readingPhotoWordsTitle = "Lettura delle parole nelle tue foto"
    override val learningYourFilesTitle = "Retriever sta imparando cosa c’è nei tuoi file"

    override val stagesHeader = "Cosa puoi cercare"

    override fun stageUnlock(stage: Stage, textOnly: Boolean) = when (stage) {
        Stage.NAMES -> "Trova qualsiasi file dal nome"
        Stage.MEANING -> if (textOnly) "Cerca le parole dentro i tuoi file" else "Trova qualsiasi foto o file descrivendolo"
        Stage.WORDS -> "Cerca le parole nelle tue foto, come scontrini e cartelli"
        Stage.PEOPLE -> "Trova le foto di qualcuno dal suo nome"
        Stage.REST -> "Cerca fino in fondo nei PDF e nei video lunghi"
    }

    override fun stageStateLabel(state: StageState) = when (state) {
        StageState.DONE -> "Completato"
        StageState.NOW -> "In corso"
        StageState.NEXT -> "In arrivo"
        StageState.OFF -> "Facoltativo"
    }

    override fun stepOf(step: Int, steps: Int) = "Passaggio $step di $steps"

    override fun stageNoteTitle(stage: Stage) = when (stage) {
        Stage.NAMES -> "Ogni file si può trovare dal nome"
        Stage.MEANING -> "Ora puoi cercare nei tuoi file"
        Stage.WORDS -> "Ora puoi cercare le parole nelle tue foto"
        Stage.PEOPLE -> "Persone è pronto"
        Stage.REST -> "Ora puoi cercare fino in fondo nei file lunghi"
    }

    override fun stageNote(stage: Stage, textOnly: Boolean) = when (stage) {
        Stage.NAMES -> "Scrivi una parte del nome di un file per trovarlo."

        Stage.MEANING -> if (textOnly) {
            "Cerca una parola in qualsiasi documento. Prova «fattura»."
        } else {
            "Descrivi qualsiasi foto per trovarla. Prova «cane in spiaggia»."
        }

        Stage.WORDS -> "Cerca parole che hai visto in una foto. Prova «scontrino»."

        Stage.PEOPLE -> "Dai un nome a qualcuno in Persone, poi cercalo per nome."

        Stage.REST -> "Cerca qualcosa all’interno di un PDF o di un video lungo, come una frase di una delle ultime pagine."
    }
    override val lookingTitle = "Controllo di nuovi file…"
    override val caughtUpTitle = "Tutto fatto. Retriever ha elaborato tutto ciò che può"

    override val processingReadyDetail =
        "I tuoi progressi sono salvati. Puoi iniziare ora, oppure l’elaborazione continuerà quando le condizioni lo permettono."
    override val keepGoingInBackground = "Continua in background"
    override val processingAdaptiveDetail = "L’elaborazione si adatta per non rallentare il telefono."
    override val processingBatteryOverrideDetail = "L’elaborazione a batteria continua finché la carica non scende al ${ReadingPolicy.RESUMED_BATTERY_FLOOR}%."

    override val processingKeepPaused = "Lascia in pausa"
    override val processingPlugInDetail =
        "Collega il caricabatterie per continuare l’elaborazione. A batteria, Retriever elabora finché la carica non scende al ${ReadingPolicy.RESUMED_BATTERY_FLOOR}%."
    override val processingTapToContinue = "Tocca per continuare"

    override val automaticChargingPreferenceDetail =
        "Tra una scansione e l’altra, Retriever aspetta la ricarica. Con Riprendi puoi elaborare a batteria per questa volta."

    override val automaticProcessingPreferenceTitle = "Quando elaborare"
    override val automaticProcessingPreferenceDetail =
        "Tra una scansione e l’altra, l’elaborazione a batteria si ferma sotto il ${ReadingPolicy.BATTERY_FLOOR}%. Una scansione che avvii o " +
            "riprendi continua finché la carica non scende al ${ReadingPolicy.RESUMED_BATTERY_FLOOR}%."

    override val pausedDetail = "La ricerca funziona ancora."

    override fun powerSaveDetail(words: DeviceWords) = "L’elaborazione riprende quando $POWER_SAVE è disattivato."

    override val hotDetail = "Retriever riprende automaticamente."
    override val lowBatteryDetail = "Collega il caricabatterie e Retriever continua."
    override val chargingUpDetail = "L’elaborazione inizia quando la batteria è un po’ più carica."

    override fun chargingDetail(words: DeviceWords) = "Retriever continua quando il tuo ${device(words)} è in carica."

    override val manualDetail = "Puoi trovare qualsiasi file dal nome."

    override fun meaningDetail(words: DeviceWords) = "Così puoi cercare in base al significato e a ciò che c’è nelle tue foto. Solo su questo ${device(words)}."

    override val peopleDownloadDetail = "Un download per Persone, da fare una sola volta. Puoi già cercare in tutti i tuoi file."
    override val facesDetail = "Un passaggio in più, facoltativo. Puoi già cercare in tutti i tuoi file e nulla viene elaborato di nuovo."

    override fun facesWaitingDetail(words: DeviceWords) =
        "Retriever trova le persone quando il tuo ${device(words)} lo permette. Puoi già cercare in tutti i tuoi file."

    override val deepeningDetail = "Puoi trovarli dal loro inizio."
    override val limitedDetail = "Alcuni file lunghi sono stati elaborati solo in parte. Puoi trovarli dal loro inizio."
    override val readingMeaningDetail = "È in corso anche l’aggiunta della ricerca per descrizione."

    override fun readingDetail(words: DeviceWords) = if (words.ios) {
        "La ricerca funziona sempre. Retriever elabora i tuoi file mentre è aperto e, a volte, quando iOS lo permette."
    } else {
        "Puoi chiudere Retriever: l’elaborazione prosegue. La ricerca funziona sempre."
    }

    override fun waitingLongFilesDetail(words: DeviceWords) =
        "Retriever elabora il resto di alcuni file lunghi quando il tuo ${device(words)} lo permette. La ricerca funziona già."

    override fun waitingPhotoWordsDetail(words: DeviceWords) =
        "Retriever legge le parole nelle tue foto quando il tuo ${device(words)} lo permette. La ricerca funziona già."

    override fun waitingMeaningDetail(words: DeviceWords) =
        "Retriever aggiunge la ricerca per descrizione quando il tuo ${device(words)} lo permette. La ricerca funziona già."

    override val diskFullDetail = "Libera un po’ di spazio e Retriever continua."

    override fun waitingDetail(words: DeviceWords) = "È il tuo ${device(words)} a decidere quando Retriever continua. Non si perde nulla."

    override val caughtUpDetail = "I nuovi file vengono elaborati nei momenti che scegli in Impostazioni."

    override val gettingReadersDetail = "Un download da Google Play Services, una sola volta. La ricerca per nome funziona già."

    override val peopleWaitsForWifi = "Il download di Persone attende il Wi-Fi."

    override fun deepeningLead(left: Long) = "${notReadYet(left)}."

    override fun longFilesWait(n: Long) = "Tutti i file elaborati. Il resto di ${plural(n, "file lungo", "file lunghi")} è in attesa."

    override val allFilesProcessedLead = "Tutti i file elaborati."

    override val foundByOther = "Il nome. Retriever non può ancora guardare dentro questo tipo di file."
    override val foundByBeginningRestPending = "Il nome e l’inizio. Il resto non è ancora elaborato."
    override val foundByPartCouldntFinish = "Il nome e parte del contenuto. Retriever non è riuscito a completare l’elaborazione."
    override val foundByBeginning = "Il nome e l’inizio"
    override val foundByInsideMeaningLimited = "Il nome e il contenuto. Impossibile completare la ricerca per descrizione."
    override val foundByInsideDeepening = "Il nome e il contenuto. La ricerca per descrizione arriverà più tardi."
    override val foundByInside = "Il nome e il contenuto"
    override val foundByReadingOff = "Il nome. L’elaborazione è disattivata per questo tipo di file."

    override fun foundBySkipped(tries: Long) = "Il nome. Retriever non è riuscito a elaborarlo dopo ${plural(tries, "tentativo", "tentativi")}."

    override val foundByNothingInside = "Il nome. Impossibile elaborare il contenuto."
    override val foundByNotYet = "Il nome. Non ancora elaborato."

    override val processingFailed = "Si è verificato un problema durante l’elaborazione dei tuoi file. Retriever riproverà."

    // FileActions
    override val fileNameField = "Nome"

    // Notifications
    override fun notificationBody(count: String?, detail: String?, read: Long) = listOfNotNull(count, detail).joinToString(". ").ifEmpty { readCount(read) }

    // SearchResults
    override fun understoodChip(labels: List<String>) = labels.joinToString(" · ")

    override fun noMatchesMessage(byMeaning: Boolean, waiting: Boolean, wordsOnly: Boolean) =
        listOfNotNull(noMatchesDetail(byMeaning), moreWaiting.takeIf { waiting }, searchingWithoutModel.takeIf { wordsOnly }).joinToString(" ")

    override fun reasonLine(parts: List<String>) = parts.joinToString(" · ")

    // SearchScreen
    override val appSettings = "Impostazioni"

    // SettingsScreen
    override fun scheduleSummary(title: String, body: String) = "$title. $body"

    override val sizePending = "…"

    // FirstRunStages
    override fun folderNames(names: List<String>) = names.joinToString(" · ")

    // AppModel+Setup
    override fun kindsReadSpoken(parts: List<String>) = parts.joinToString(", ")

    // SearchModel
    override val scopePhotos = "Foto"

    override val scopeDocuments = "Documenti"

    // HomeView
    override fun titleDetailSpoken(title: String, detail: String?) = listOfNotNull(title, detail).joinToString(", ")

    // ResultViews
    override fun resultRowSpoken(kind: String, name: String, date: String, position: String?, extent: String?, reason: String?) =
        listOfNotNull(kind, name, date, position, extent, reason).joinToString(", ")

    // Access
    override val onlyPickedPhotos = "Solo le foto che hai scelto"

    override val musicAndRecordings = "Musica e registrazioni"

    override fun notCoveredMedia(photos: Boolean, videos: Boolean, music: Boolean) =
        "Non inclusi: " + joined(listOfNotNull("foto".takeIf { photos }, "video".takeIf { videos }, "musica".takeIf { music }))

    override fun notCoveredDocuments(hasFolders: Boolean) =
        if (hasFolders) "Non inclusi: documenti e download fuori dalle cartelle che hai aggiunto" else "Non inclusi: documenti e download"

    override val pickFolderOnPhone = "Scegli una cartella nella memoria di questo telefono."

    override val alreadySearchesFolder = "Retriever cerca già in quella cartella."

    /** "le tue foto, i tuoi video e 2 cartelle" */
    private fun granted(photos: Boolean, videos: Boolean, music: Boolean, folders: Int) = joined(
        listOfNotNull(
            "le tue foto".takeIf { photos },
            "i tuoi video".takeIf { videos },
            "la tua musica".takeIf { music },
            plural(folders.toLong(), "cartella", "cartelle").takeIf { folders > 0 },
        ),
    )

    override fun canSeeOnly(photos: Boolean, videos: Boolean, music: Boolean, folders: Int) = "Retriever può vedere ${granted(photos, videos, music, folders)}."

    override fun seesPartOf(photos: Boolean, videos: Boolean, music: Boolean, folders: Int, words: DeviceWords) =
        "${granted(photos, videos, music, folders).replaceFirstChar(Char::uppercase)}, non tutto il tuo ${device(words)}"

    override fun seesWholeDevice(words: DeviceWords) = "Tutto il tuo ${device(words)}"

    override fun searchedOnly(photos: Boolean, videos: Boolean, music: Boolean, folders: Int) =
        "Ricerca limitata a: ${granted(photos, videos, music, folders)}. I download e i file di altre app non sono stati inclusi."

    // AccessService
    override val couldntKeepFolder = "Impossibile mantenere l’accesso a quella cartella. Prova a sceglierla di nuovo."

    // BrowseScreen
    override val allFiles = "Tutti i file"

    override val filesRetrieverCanAccess = "File a cui Retriever può accedere"

    override val sortLargestDetail = "Prima i file più grandi"

    override val sortNameDetail = "Per nome, dalla A alla Z"

    override val sortNewestDetail = "Prima i file più recenti · per data di modifica"

    override val couldntChangePerson = "Impossibile modificare questa persona. Riprova."

    override val back = "Indietro"
    override val home = "Home"
    override val fullScreen = "Schermo intero"
    override val showBesideList = "Mostra accanto all’elenco"
    override val searchYourFiles = "Cerca nei tuoi file"

    override val couldntLoadYourFiles = "Impossibile caricare i tuoi file"

    override val wentWrongReadingThem = "Si è verificato un problema durante il caricamento. Riprova."

    override val keepUsefulFilesClose = "Tieni a portata di mano i file utili"

    override val tapStarToFindHere = "Tocca la stella su un file per trovarlo qui."

    override val chooseFilesToSearch = "Scegli i file in cui cercare"

    override val addPhotosOrFolder = "Aggiungi delle foto o una cartella."

    override val manageAccess = "Gestisci l’accesso"

    override val nothingHereYet = "Ancora niente qui"

    override fun filesShowUpHere(words: DeviceWords) = "I file compaiono qui quando Retriever li trova sul tuo ${device(words)}."

    override val moreOptions = "Altre opzioni"

    override val couldntLoadMoreFiles = "Impossibile caricare altri file"

    override val sortNewest = "Più recenti"

    override val sortLargest = "Più grandi"

    override val sortName = "Nome"

    // BrowseViewModel
    override val couldntLoadTheseFiles = "Impossibile caricare questi file."

    // PersonActions
    override val rename = "Rinomina"

    // DuplicatesScreen
    override val duplicates = "Duplicati"

    override val keepOneCopy = "Conserva almeno una copia di ogni file"

    override fun filesCouldntBeDeleted(n: Long) = "Impossibile eliminare ${files(n)}"

    override fun deleteSelected(n: Long, size: String) = "Elimina ${plural(n, "selezionato", "selezionati")} ($size)"

    override val lookingForCopiesEllipsis = "Ricerca delle copie…"

    override val couldntLookForDuplicates = "Impossibile cercare i duplicati"

    override val noDuplicatesFound = "Nessun duplicato trovato"

    override fun comparedFiles(n: Long) = "Retriever ha confrontato ${files(n)}."

    override fun couldBeFreed(size: String) = "Si potrebbero liberare $size"

    override fun copiesEach(n: Long, size: String) = "${plural(n, "copia", "copie")} · $size ciascuna"

    override fun openNamed(name: String) = "Apri $name"

    override val deselect = "Deseleziona"

    override val select = "Seleziona"

    override val deleteFilesTitle = "Eliminare i file?"

    override fun deleteFilesMessage(n: Long) = "Eliminare ${files(n)}? L’operazione non può essere annullata."

    override val delete = "Elimina"

    // DuplicatesViewModel
    override val somethingWentWrongTryAgain = "Si è verificato un problema. Riprova."

    // FileActions
    override val addToStarred = "Aggiungi ai Preferiti"

    override val share = "Condividi"

    override val openInAnotherApp = "Apri in un’altra app"

    override val editPhoto = "Modifica"

    override val setPhotoAs = "Imposta come"

    override val print = "Stampa"

    override val fileInfo = "Informazioni sul file"

    override val removeFromStarred = "Rimuovi dai Preferiti"

    override val topLevel = "Livello principale"

    override val couldntChangeStar = "Impossibile modificare la stella. Riprova."

    override val findSimilar = "Trova simili"

    override val showInFolder = "Mostra nella cartella"

    override fun selectedCount(n: Long) = plural(n, "selezionato", "selezionati")

    override val couldntFinishThat = "Impossibile completare l’operazione. Il file potrebbe essere stato spostato o l’accesso potrebbe essere cambiato."

    override val renameFile = "Rinomina il file"

    override val deleteThisFile = "Eliminare questo file?"

    // FileInfo
    override fun kindAndSize(kind: String, size: String) = "$kind · $size"

    override val locationLabel = "Posizione"

    override val hideFullPath = "Nascondi il percorso completo"

    override val showFullPath = "Mostra il percorso completo"

    override val locationDetails = "Dettagli della posizione"

    override val pathClipLabel = "Percorso"

    override val copyPath = "Copia il percorso"

    override val dimensionsLabel = "Dimensioni"

    override fun dimensions(width: Int, height: Int) = "$width × $height"

    override val durationLabel = "Durata"

    override val pagesLabel = "Pagine"

    override val internalStorage = "Memoria interna/"

    // FoldersScreen
    override val folders = "Cartelle"

    override val foldersDidntLoad = "Cartelle non caricate"

    override val noFoldersYet = "Ancora nessuna cartella"

    override val tryAgainInAMoment = "Riprova tra un momento."

    override val foldersAppearPhone = "Le cartelle compaiono quando Retriever ha esaminato il telefono."

    override fun stopSearchingAsk(name: String) = "Smettere di cercare in $name?"

    override fun stopSearchingMessage(n: Long, name: String) = (
        if (n == 1L) {
            "Il file in $name viene rimosso ora dalla ricerca, e per riaverlo bisognerà elaborarlo di nuovo. "
        } else {
            "I ${files(n)} in $name vengono rimossi ora dalla ricerca, e per riaverli bisognerà elaborarli tutti di nuovo. "
        }
        ) + "Puoi ripristinare la cartella dalla riga di stato in cima alla Home."

    override val stopSearching = "Smetti di cercare"

    override fun filesInParent(n: Long, parent: String?) = if (parent == null) files(n) else "${files(n)} · $parent"

    override fun moreOptionsFor(name: String) = "Altre opzioni per $name"

    override val stopSearchingThisFolder = "Smetti di cercare in questa cartella"

    // FoldersViewModel
    override val couldntLoadYourFolders = "Impossibile caricare le tue cartelle. Riprova tra un momento."

    override val couldntStopSearchingFolder = "Impossibile smettere di cercare in quella cartella. Riprova tra un momento."

    // HomeScreen
    override val onThisDayHidden = "«Accadde oggi» nascosto"

    override val undo = "Annulla"

    override val showProcessingDetails = "Mostra i dettagli dell’elaborazione"

    override val lookingForYourFiles = "Ricerca dei tuoi file"

    override val nothingToSearchYet = "Ancora niente da cercare"

    override val takesAMinute = "Ci vuole un minuto. Puoi cercare per nome non appena compaiono."

    override val saveAPdfHint = "Salva un PDF, fai uno screenshot o una foto, e comparirà qui."

    // HomeSections
    override val showAll = "Mostra tutto"

    override fun sectionSpoken(title: String, subtitle: String) = "$title, $subtitle"

    override val openAction = "Apri"

    override fun personTileSpoken(name: String, photos: Long) = "$name, ${photos(photos)}"

    override fun browseTileSpoken(label: String, count: String) = "$label, $count"

    override val onThisDay = "Accadde oggi"

    override fun onThisDaySpoken(year: Int, count: String, date: String) = "$year, $count, $date"

    override val showThem = "Mostra"

    override val hideOnThisDay = "Nascondi «Accadde oggi»"

    override val starredSection = "Preferiti"

    // ModelDownload
    override val searchModelDownloadTitle = "Modello di ricerca di Retriever"

    // ModelRepository
    override val downloadStopped = "Il download si è interrotto. Controlla la connessione e riprova."

    override val downloadDamaged = "Il download è danneggiato. Riprova."

    override fun needsFreeSpace(gb: String) = "Servono $gb${NBSP}GB liberi. Libera un po’ di spazio, poi riprova."

    // SearchResults
    override fun likeFile(name: String) = "Simile a $name"

    override val photoYoureSearchingWith = "La foto con cui stai cercando"

    override val stopSearchingByPhoto = "Smetti di cercare con la foto"

    override val searchWordsAsTyped = "Cerca invece le parole esatte"

    override val photoSearchAfterSetup = "La ricerca con una foto funzionerà al termine della configurazione."

    override val matchingExactWordsForNow = "Per ora si cercano le parole esatte. I risultati per descrizione torneranno a breve."

    override fun noMatchesIn(scope: String) = "Nessun risultato ${inYour(scope)}"

    override val nothingLikePhotoThere = "Lì non c’è niente di simile a questa foto."

    override fun nothingForThere(query: String) = "Lì non c’è niente per «$query»."

    override val searchAllFiles = "Cerca in tutti i file"

    override val nothingLikeThisYet = "Ancora niente di simile"

    override val tryAnotherPhoto = "Prova con un’altra foto."

    override val tryFewerWords = "Prova con meno parole"

    override val filterAll = "Tutto"

    override val filterStarred = "Preferiti"

    override val expanded = "Espanso"

    override val collapsed = "Compresso"

    override fun lessLikelyMatches(n: Long) = "Risultati meno probabili (${formatCount(n)})"

    override val showMoreResults = "Mostra altri risultati"

    override val moreDocuments = "Altri documenti"

    override val recordings = "Registrazioni"

    override val documentsAndMore = "Documenti e altro"

    // SearchScreen
    override val searchWithPhoto = "Cerca con una foto"

    override val clearSearch = "Cancella la ricerca"

    override val recentSearches = "Ricerche recenti"

    override fun removeFromHistory(query: String) = "Rimuovi $query dalla cronologia"

    override val searchAction = "Cerca"

    override val clearHistory = "Cancella la cronologia"

    // SearchViewModel
    override val likeYourPhoto = "Simile alla tua foto"

    override val couldntOpenPhoto = "Impossibile aprire questa foto. Scegline un’altra."

    override val thatDidntWork = "Non ha funzionato. Riprova."

    // SettingsScreen
    override val includedFilesFooter = "$kindOff Una cartella da ignorare resta fuori dalla ricerca."

    override val onlyWhenYouChoose = "Solo quando avvii o riprendi l’elaborazione."

    override val showProcessingProgress = "Mostra l’avanzamento dell’elaborazione"

    override val processingProgressNotice =
        "Attiva una sola notifica silenziosa per vedere l’avanzamento mentre Retriever elabora i tuoi file."

    override val notificationsOn = "Attive"

    override val includedFiles = "File inclusi"

    override val noneExcluded = "Nessuna"

    override fun includeNamed(folder: String) = "Includi $folder"

    override val includeFolder = "Includi la cartella"

    override val privacy = "Privacy"

    override val saveRecentSearches = "Salva le ricerche recenti"

    override val savedOnDeviceShortcuts = "Le ricerche vengono salvate su questo dispositivo e usate anche per le scorciatoie."

    override val clearRecentSearches = "Cancella le ricerche recenti"

    override val clearSearchesAndShortcutsAsk = "Cancellare le ricerche recenti e le scorciatoie?"

    override val clear = "Cancella"

    override val storage = "Spazio di archiviazione"

    override val appearance = "Aspetto"

    override val wallpaperColours = "Colori dello sfondo"

    override val wallpaperColoursOff = "Se disattivato, viene usata l’ambra calda di Retriever."

    override val about = "Informazioni"

    override val version = "Versione"

    override val openSourceNotices = "Note sul software open source"

    override val removeDownloadConfirm = "Rimuovi il download"

    override fun howItWorksBody(words: DeviceWords) = "${wholeDeviceNote(words)} ${onDevice(words)}. " +
        "I modelli di ricerca e di riconoscimento del testo potrebbero richiedere un download da internet. " +
        "Anche il tuo fornitore di file potrebbe usare internet per aprire i file nel cloud."

    override val howItWorksTimes = "Elabora i tuoi file nei momenti che scegli in «$automaticProcessingPreferenceTitle». " +
        "I file lunghi vengono elaborati un po’ alla volta: prima puoi trovarli dal loro inizio."

    override val runSetupCheck = "Verifica la configurazione"

    override val tuningFewMinutes = "Ottimizzazione… al massimo qualche minuto"

    override fun tuneFailedMessage(message: String) = "Ottimizzazione non riuscita: $message"

    override val processingIsSetUp = "L’elaborazione è configurata"

    override val adjustsProcessingSpeed = "Adatta la velocità di elaborazione a questo telefono."

    override val useMobileDataForDownloads = "Usa i dati mobili per i download"

    override val downloadsWaitForWifiShort = "Se disattivato, i download attendono il Wi-Fi."

    override val loading = "Caricamento…"

    // SettingsViewModel
    override val couldntSaveChange = "Impossibile salvare questa modifica. Riprova."

    override val searchDownloadRemoved = "Download della ricerca rimosso"

    // Starring
    override val starAdded = "Aggiunto ai Preferiti"

    override val starRemoved = "Rimosso dai Preferiti"

    // StatusScreen
    override val checkingYourFiles = "Controllo dei tuoi file…"

    override val hide = "Nascondi"

    override val reviewFiles = "Controlla i file"

    override val letProcessWhileAway = "Lascia che Retriever elabori i file mentre non lo usi"

    override fun batteryMayStop(chargingOnly: Boolean) = "Il telefono potrebbe interromperlo per risparmiare batteria." + sentenceGap +
        if (chargingOnly) automaticChargingPreferenceDetail else automaticProcessingPreferenceDetail

    override val settingsRowDetail = "Cosa elaborare, spazio di archiviazione e altro"

    override val chooseMorePhotos = "Scegli altre foto"

    override val foldersYouAdded = "Cartelle che hai aggiunto"

    override fun removeNamed(name: String) = "Rimuovi $name"

    override val allowAccessToAllFiles = "Consenti l’accesso a tutti i file"

    // Format
    override fun starredScope(kind: String?) = kind?.let { "$it ${if (feminine(it)) "preferite" else "preferiti"}" } ?: starredFiles

    override fun pageBadge(page: Int) = "Pagina $page"

    // FileRow
    override fun openAtPage(page: Int) = "Apri a pagina $page"

    override fun playFrom(time: String) = "Riproduci da $time"

    override fun kindSizeDate(kind: String, size: String, date: String) = "$kind · $size · $date"

    override fun fileRowSpoken(kind: String, name: String, date: String, position: String?, note: String?) =
        "$kind, $name, $date" + (position?.let { ", $it" } ?: "") + (note?.let { ", $it" } ?: "")

    // ReadingFiles
    override val fileActions = "Azioni sul file"

    override fun fileSpoken(name: String, kind: String, date: String) = "$name, $kind, $date"

    // DocScreen
    override val notProcessedThisYet = "Retriever non ha ancora elaborato questo file"

    override val waitingItsTurn = "È in attesa del suo turno con gli altri file nuovi. Aprilo in un’altra app per vederlo ora."

    override val noTextFound = "Retriever non ha trovato testo in questo file"

    override val scanOrPictures = "Potrebbe essere una scansione o contenere solo immagini. Aprilo in un’altra app per vederlo."

    override val couldntOpenFile = "Impossibile aprire questo file"

    override val maybeMovedOrDeleted = "Potrebbe essere stato spostato o eliminato."

    override val previousMatch = "Corrispondenza precedente"

    override fun matchOf(at: Int, total: Int) = "Corrispondenza $at di $total"

    override fun matchCount(n: Long) = plural(n, "corrispondenza", "corrispondenze")

    override val nextMatch = "Corrispondenza successiva"

    // Opener
    override val noAppOpensFile = "Nessuna app su questo telefono può aprire questo file"

    // PdfPageScreen
    override fun pdfSubtitle(page: Int, count: Int, matchedPage: Int?) = (matchedPage?.let { "${matchOnPage(it)} · " } ?: "") + pageOf(page, count)

    override val closePage = "Chiudi la pagina"

    override val pdfNeedsPassword = "Questo PDF richiede una password"

    override val pdfFindableByName = "Retriever può comunque trovarlo dal nome. Puoi aprirlo in un’altra app."

    override val folderAccessChanged = "L’accesso a questa cartella è cambiato"

    override val chooseFolderAgain = "Scegli di nuovo la cartella per aprire questo file."

    override val fileNoLongerAvailable = "Questo file non è più disponibile"

    override val goBack = "Torna indietro"

    override val couldntOpenPdf = "Impossibile aprire questo PDF"

    override fun pageZoomed(page: Int) = "Pagina $page, ingrandita"

    override fun pageOf(page: Int, count: Int) = "Pagina $page di $count"

    override val zoomPage = "Ingrandisci la pagina"

    override fun pageSpoken(label: String, matched: Boolean) = label + if (matched) ", dove è stata trovata la tua ricerca" else ""

    override val matchedHere = "Trovato qui"

    // PhotoScreen
    override val couldntShowPhoto = "Impossibile mostrare questa foto"

    // PlayerScreen
    override fun matchAt(time: String) = "Corrispondenza a $time"

    override fun couldntPlay(audio: Boolean) = if (audio) "Impossibile riprodurre questa registrazione" else "Impossibile riprodurre questo video"

    override val maybeMovedOrCantPlay = "Potrebbe essere stato spostato o eliminato, oppure questo telefono non può riprodurlo."

    // ViewerQueue
    override fun positionOf(at: Int, count: Int) = "$at di $count"

    // ViewerTopBar
    override val previousFile = "File precedente"

    override val nextFile = "File successivo"

    // AppModel+Loop
    override fun keepProcessingFailed(words: DeviceWords) = "Al momento iOS non permette a Retriever di continuare l’elaborazione quando esci dall’app. " +
        "Tienilo aperto, oppure lascia che elabori i tuoi file mentre il tuo ${device(words)} è in carica."

    // AppModel+Settings
    override val couldntChangePersonCurly = "Impossibile modificare questa persona. Riprova."

    // FolderSource
    override val aFolder = "Una cartella"

    // SearchModel
    override val starredFiles = "file preferiti"

    // Copy
    override val photosAccessOff = "L’accesso a Foto è disattivato"

    override val photosOffNoteDetail =
        "La ricerca funziona ancora sui file già elaborati. Attivalo per cercare anche nelle tue foto e nei tuoi screenshot."

    override val seesOnlyPickedPhotos = "Retriever vede solo le foto che hai scelto"

    override val canSearchJustThose = "Retriever può cercare solo in quelle."

    override val folderAdded = "Cartella aggiunta. Retriever ne elaborerà il contenuto."

    override fun folderOverlaps(name: String) = "Quella cartella si sovrappone a «$name», in cui Retriever cerca già."

    override val folderRefused = "iOS non ha permesso a Retriever di conservare quella cartella. Prova con un’altra."

    override fun backgroundNote(words: DeviceWords) = "Retriever elabora i tuoi file mentre è aperto e, a volte, mentre non lo usi, quando iOS lo permette. " +
        "L’elaborazione automatica in background aspetta che il tuo ${device(words)} sia in carica. " +
        "Avviare o riprendere l’elaborazione consuma un po’ di batteria."

    override val screenKeptOn = "Lo schermo resta acceso mentre Retriever elabora i tuoi file. Puoi disattivare questa opzione in Impostazioni."

    override fun showingLabels(labels: List<String>) = "Risultati per: " + labels.joinToString(" · ")

    override val searchMyExactWords = "Cerca le mie parole esatte"

    override fun processedSoFar(n: Long) = "${readCount(n)} finora"

    // Format
    override fun opensAtPage(page: Int) = "Si apre a pagina $page"

    override fun playsFrom(time: String) = "Si riproduce da $time"

    override val opensHint = "Si apre"

    // BrowseView
    override val couldntLoadFiles = "Impossibile caricare i file"

    override val wentWrongReadingList = "Si è verificato un problema durante il caricamento dell’elenco."

    override fun sizeFolderDate(size: String, folder: String, date: String) = "$size · $folder · $date"

    override val sortBy = "Ordina per"

    override val sortMenu = "Ordina"

    override val ok = "OK"

    // DuplicatesView
    override val noDuplicatesMessage =
        "Retriever ha controllato i file nelle cartelle che hai aggiunto e non ha trovato copie più grandi di 1${NBSP}MB. Le foto non vengono controllate."

    override val lookingForCopies = "Ricerca delle copie in corso"

    override val thisCanTakeAMinute = "Può volerci un minuto."

    override fun deleteFilesAsk(n: Long) = "Eliminare ${files(n)}?"

    override val cantBeRecovered = "Non sarà possibile recuperarli."

    override val comparesFilesNote = "Confronta i file nelle cartelle che hai aggiunto, non le foto. " +
        "Viene conservata la copia più vecchia di ogni file. Tocca una copia per cambiare cosa eliminare."

    override fun folderAndDate(folder: String, date: String) = "$folder · $date"

    override val selectedToDeleteHint = "Selezionato per l’eliminazione. Tocca due volte per conservarlo."

    override val keptHint = "Conservato. Tocca due volte per selezionarlo per l’eliminazione."

    override fun filesWerentDeleted(n: Long) = if (n == 1L) "${files(n)} non è stato eliminato" else "${files(n)} non sono stati eliminati"

    // FileActions
    override val couldntOpenFolderUnavailable = "Impossibile aprire questo file. La sua cartella potrebbe non essere disponibile."

    override val photosAppName = "Foto"

    override val moreActions = "Altre azioni"

    override val couldntFinish = "Impossibile completare"

    // FoldersView
    override val foldersWithFiles = "Cartelle con file"

    override val couldntLoadFolderList = "Impossibile caricare l’elenco delle cartelle. Riprova"

    override val removeFolder = "Rimuovi"

    override val cantOpenFolderAnyMore = "Retriever non può più aprire questa cartella. Rimuovila, poi aggiungila di nuovo."

    override val alsoSearchesOwnFolder =
        "Retriever cerca anche nella propria cartella nell’app File. Rimuovere una cartella qui non la elimina mai."

    override val couldntLoadFolders = "Impossibile caricare le cartelle"

    override val wentWrongReadingFolders = "Si è verificato un problema durante il caricamento delle tue cartelle."

    override val foldersAppearFiles = "Le cartelle compaiono quando Retriever ha esaminato i tuoi file."

    override fun stopSearchingForget(n: Long, name: String) =
        "Retriever dimenticherà ${if (n == 1L) "il file" else "i ${files(n)}"} in $name. Puoi ripristinare la cartella qui."

    override fun removeFolderAsk(name: String) = "Rimuovere $name?"

    override val removeFolderMessage =
        "Retriever smetterà di cercare in questa cartella e dimenticherà ciò che ne ha elaborato. La cartella e i suoi file restano dove sono."

    // HomeSections
    override val showsAll = "Mostra tutto"

    override val showsThem = "Mostra gli elementi"

    override val hideOnThisDayIos = "Nascondi «Accadde oggi»"

    override fun homeTileSpoken(kind: String, name: String, date: String, starred: Boolean) = "$kind, $name, $date" + if (starred) ", nei Preferiti" else ""

    // HomeView
    override val addFolderOrPhotos = "Aggiungi una cartella, o consenti a Retriever di vedere le tue foto, e troverà ciò che contengono."

    override val allowPhotosAccess = "Consenti l’accesso a Foto"

    override val turnOnPhotosAccess = "Attiva l’accesso a Foto"

    override val onThisDayTitle = "Accadde oggi"

    override val openSettings = "Apri Impostazioni"

    override val alsoSearchesFolders = "Retriever cerca anche nelle cartelle che aggiungi."

    // ReadingFiles
    override val openFileHint = "Apri il file"

    // ResultViews
    override fun sharedPhotoName(ext: String?) = "Foto.${ext ?: "jpg"}"

    // RootView
    override val setupTitle = "Configurazione"

    // SearchView
    override val docsShort = "Doc."

    override val searchByPhoto = "Cerca con una foto"

    override val removeSearch = "Rimuovi"

    override val removeFromRecentSearches = "Rimuovi dalle ricerche recenti"

    override val somethingWentWrongSearching = "Si è verificato un problema durante la ricerca."

    override val lookingEllipsis = "Ricerca in corso…"

    override fun turnOnToSearchScope(scope: String) = "Attivalo in Impostazioni e Retriever potrà cercare anche ${inYour(scope)}."

    override val noMatchesInPickedPhotos = "Nessun risultato nelle foto che hai scelto"

    override val onlySeesChosenPhotos = "Retriever può vedere solo le foto che hai scelto. Scegline altre per cercare in più foto."

    override val notQuiteReady = "Non ancora pronto"

    override fun nothingLikeThatOn(words: DeviceWords) = "Ancora niente di simile su questo ${device(words)}."

    override fun nothingInScopeFits(scope: String) = "Niente di adatto in $scope. Prova con tutti i tuoi file."

    override fun noStarredMatch(query: String) = "Nessun file preferito corrisponde a «$query»"

    override val onlyStarredShowHere = "Qui compaiono solo i file che hai aggiunto ai Preferiti. Prova con tutti i tuoi file."

    override fun nothingLikePhotoIn(scope: String) = "Niente di simile a questa foto in $scope"

    override fun noMatchesFor(query: String) = "Nessun risultato per «$query»"

    override val tryAllFilesInstead = "Prova invece con tutti i tuoi file."

    override fun nothingInScopeMatches(scope: String) = "Nessuna corrispondenza in $scope. Prova con tutti i tuoi file."

    override val likeThisPhoto = "Simile a questa foto"

    override val photosOffResults = "L’accesso a Foto è disattivato, quindi questi risultati non includono le tue foto."

    // SettingsView
    override val cleared = "Ricerche cancellate"

    override fun savedOnDeviceOnly(words: DeviceWords) = "Le ricerche vengono salvate solo su questo ${device(words)}. Nulla viene inviato altrove."

    override val clearRecentSearchesAsk = "Cancellare le ricerche recenti?"

    override fun privacyBody(words: DeviceWords) =
        "Retriever elabora i tuoi file su questo ${device(words)}. Le tue ricerche, i Preferiti e ciò che trova nei file restano qui. " +
            "Il download della ricerca per descrizione e l’apertura dei file salvati in iCloud potrebbero usare internet."

    override val longFilesBitAtATime =
        "I file lunghi vengono elaborati un po’ alla volta: prima puoi trovarli dal loro inizio, il resto arriva dopo."

    override val onlyWhenYouChooseAnyFile = "Solo quando avvii o riprendi l’elaborazione. Puoi sempre trovare qualsiasi file dal nome."

    override val keepScreenOnToggle = "Tieni lo schermo acceso durante l’elaborazione"

    override fun adjustProcessingFor(words: DeviceWords) = "Adatta l’elaborazione a questo ${device(words)}"

    override val runSetupCheckAgain = "Verifica di nuovo la configurazione."

    override val kindsFooterVideos = "$kindOff Video: solo le immagini, senza audio."

    override val photosLibrary = "Libreria foto"

    override val foldersFromFiles = "Cartelle dall’app File"

    override val addFoldersFooter = "Potrai cercare nei PDF e nei documenti delle cartelle che aggiungi dall’app File."

    override val searchDocumentsToo = "Cerca anche nei documenti"

    override val searchDocumentsTooBody =
        "Aggiungi cartelle dall’app File, come Download o iCloud Drive, e Retriever cercherà nei PDF e nei documenti che contengono."

    override val downloadsOnWifiOrData = "Download tramite Wi-Fi o dati mobili."

    override val downloadsWaitForWifi = "I download attendono il Wi-Fi, così non consumano i tuoi dati."

    override val noticesUnavailable = "Retriever è basato su software open source. Al momento non è possibile mostrarne le licenze."

    // SetupView
    override val searchesForThis = "Cerca questo"

    // SplitRoot
    override val searchTab = "Cerca"

    // StatusView
    override val onlySeesPickedPhotos = "Retriever può vedere solo le foto che hai scelto."

    override val photosOffCantSearch = "L’accesso a Foto è disattivato, quindi Retriever non può cercare nelle tue foto."

    // TextReader
    override val notProcessedOpenOriginal = "Retriever non ha ancora elaborato questo file. Puoi aprire l’originale."

    override val noTextToShow = "Nessun testo da mostrare"

    override val noReadableText = "Retriever non ha trovato testo leggibile in questo file."

    override val couldntShowText = "Impossibile mostrare il testo"

    override val wentWrongReadingIt = "Si è verificato un problema durante il caricamento. Riprova tra un momento."

    override val textFromThisFile = "Testo di questo file"

    override val onlyBeginningIncluded = "È incluso solo l’inizio di questo file."

    // Viewer
    override fun matchOnPage(page: Int) = "Corrispondenza a pagina $page"

    override val anotherAppCanAsk = "Un’altra app può chiederla."

    override val damagedOrUnsupported = "Potrebbe essere danneggiato o in un formato che Retriever non può mostrare."

    override fun couldntPlayIos(audio: Boolean) = if (audio) "Impossibile riprodurre questo audio" else "Impossibile riprodurre questo video"

    override val iCloudOrCantPlay =
        "Potrebbe essere solo in iCloud e non c’è connessione, oppure in un formato che Retriever non può riprodurre."

    override fun photoSpoken(kind: String, name: String) = "$kind, $name"

    override val turnOnToSeePhotos = "Attivalo in Impostazioni per vedere qui le tue foto."

    override val onlyInICloudNow = "Potrebbe essere solo in iCloud, e al momento non c’è connessione."

    override val downloadingFromICloud = "Download da iCloud"

    // FolderExplorer
    override val sortRecent = "Recenti"

    override val sortMostFiles = "Più file"

    override val sortSmart = "Consigliato"

    override val gridView = "Vista griglia"

    override val listView = "Vista elenco"

    override val selectAll = "Seleziona tutto"

    override val deselectAll = "Deseleziona tutto"

    override fun selectedCountWithSize(n: Long, size: String) = "${selectedCount(n)} · $size"

    override fun folderSummary(subfolders: Int, files: Long, size: String) = listOfNotNull(
        plural(subfolders.toLong(), "cartella", "cartelle").takeIf { subfolders > 0 },
        files(files).takeIf { files > 0 || subfolders == 0 },
        size.ifEmpty { null },
    ).joinToString(" · ")

    override val searchInFolder = "Cerca in questa cartella"

    override fun inFolderChip(folder: String) = "In: $folder"

    override val processFolderFirst = "Elabora prima questa cartella"

    override val folderPrioritized = "Questa cartella sarà la prossima a essere elaborata"

    // Viewer
    override val textInPhoto = "Testo"

    override val copyAllText = "Copia tutto"

    override val textCopied = "Testo copiato"

    override val noTextInPhoto = "Nessun testo trovato in questa foto"

    override val searchInPdf = "Cerca nel PDF"

    override val goToPage = "Vai alla pagina"

    override fun pageRangeHint(count: Int) = "1 – ${formatCount(count.toLong())}"

    override val goAction = "Vai"

    override val momentsInVideo = "Momenti corrispondenti"

    override val processNow = "Elabora ora"

    override val filePrioritized = "Questo file sarà il prossimo a essere elaborato"

    override val peopleInPhoto = "Persone in questa foto"

    // SearchFilters
    override val sortRelevance = "Più pertinenti"

    override val anyTime = "Qualsiasi data"

    override val last7Days = "Ultimi 7 giorni"

    override val last30Days = "Ultimi 30 giorni"

    override val thisYear = "Quest’anno"

    override val filterDate = "Data"

    override val clearFilter = "Cancella"

    override val saveSearch = "Salva la ricerca"

    override val removeSavedSearch = "Rimuovi la ricerca salvata"

    override val savedSearches = "Ricerche salvate"

    override val searchSaved = "Ricerca salvata nella Home"

    override val searchRemoved = "Rimossa dalle ricerche salvate"

    // Duplicates and similar shots
    override val exactCopies = "Copie esatte"

    override val similarShots = "Scatti simili"

    override val smartSelect = "Selezione intelligente"

    override val keepOldest = "Conserva il più vecchio"

    override val keepNewest = "Conserva il più recente"

    override val keepLargest = "Conserva il più grande"

    override val clearSelection = "Annulla la selezione"

    override val lookingForSimilarShots = "Ricerca di scatti simili…"

    override val noSimilarShotsFound = "Nessuno scatto simile trovato"

    override val similarShotsHint = "Elabora le foto con la ricerca per descrizione per trovare raffiche e foto quasi identiche."

    override fun similarShotsCount(n: Long) = plural(n, "scatto simile", "scatti simili")

    // Widget
    override val widgetSearchHint = "Cerca nei tuoi file…"

    override val widgetDescription = "Cerca foto, screenshot, documenti e video sul dispositivo"

    // Document viewer
    override val renderedView = "Vista formattata"

    override val rawView = "Testo sorgente"

    override val searchInDoc = "Cerca nel documento"

    override val copyDocument = "Copia il testo"

    override val previewTruncated = "È mostrato l’inizio di un file grande"

    override val wrapLines = "Manda a capo le righe"

    override val scriptsOff = "Gli script di questa pagina sono disattivati"

    override val runScripts = "Esegui gli script"
}
