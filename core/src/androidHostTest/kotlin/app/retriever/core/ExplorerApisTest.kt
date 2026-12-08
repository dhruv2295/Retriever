package app.retriever.core

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** The explorer's and the viewer's calls: folder and people filters, newest first, matches inside a file, saved searches, read next. */
class ExplorerApisTest {
    @Test
    fun aSearchStaysInItsFolderAndCanListNewestFirst() = runBlocking {
        val store = newStore()
        val files = listOf(
            testFile("receipt-a.txt", folder = "Download", modifiedAt = 3),
            testFile("receipt-b.txt", folder = "Documents/Tax", modifiedAt = 1),
            testFile("receipt-c.txt", folder = "Documents", modifiedAt = 2),
            testFile("receipt-d.txt", folder = "Documents2", modifiedAt = 4),
        )
        store.upsertFiles(files)
        val r = testRetriever(store, files, FakeExtractor())
        fun names(result: SearchEngine.SearchResult) = result.hits.map { it.file.name }

        assertEquals(4, r.search("receipt", null, 20).hits.size)
        assertEquals(listOf("receipt-c.txt", "receipt-b.txt"), names(r.search("receipt", folder = "Documents", sort = SearchSort.NEWEST)))
        assertEquals(setOf("receipt-c.txt", "receipt-b.txt"), names(r.searchNames("receipt", folder = "Documents")).toSet())
        assertEquals(listOf("receipt-c.txt", "receipt-b.txt"), names(r.search("", folder = "Documents")), "a folder alone lists it, newest first")
        assertEquals(listOf("receipt-a.txt", "receipt-c.txt"), names(r.search("receipt", folder = null, from = 2, to = 4, sort = SearchSort.NEWEST)))
        assertEquals(emptyList(), names(r.search("receipt", folder = "Pictures")), "a folder filter is never relaxed")
    }

    @Test
    fun aPdfOpensOnTheMatchingPagesAndItsTextReadsAsOne() = runBlocking {
        val store = newStore()
        val pdf = testFile("lease.pdf", Kind.PDF)
        store.upsertFiles(listOf(pdf))
        val id = store.fileByUri(pdf.uri)!!.id
        store.replaceChunks(
            id,
            listOf(
                Store.NewChunk(1, Locator.page(1), "Invoice total due", null),
                Store.NewChunk(2, Locator.page(2), "Nothing here", null),
                Store.NewChunk(3, Locator.page(3), "Payment terms for each invoice", null),
                Store.NewChunk(4, Locator.page(3), "More invoices", null),
            ),
        )
        val r = testRetriever(store, listOf(pdf), FakeExtractor())

        assertEquals(listOf(1, 3), r.pdfMatchPages(pdf.uri, "invoice"))
        assertEquals(listOf(3), r.pdfMatchPages(pdf.uri, "invoice terms"), "pages with every word, when some have them all")
        assertEquals(listOf(1, 3), r.pdfMatchPages(pdf.uri, "invoice pdf"), "a kind word is a filter, not a word to find")
        assertEquals(emptyList(), r.pdfMatchPages(pdf.uri, "zebra"))
        assertEquals(emptyList(), r.pdfMatchPages("content://test/gone.pdf", "invoice"))
        assertEquals("Invoice total due\n\nNothing here\n\nPayment terms for each invoice\n\nMore invoices", r.fileTextByUri(pdf.uri))
        assertNull(r.fileTextByUri("content://test/gone.pdf"))
    }

    @Test
    fun aVideoOpensOnTheMomentsThatMatchByWordsOrByMeaning() = runBlocking {
        // The fake model puts an image of n bytes on dimension n and a word on its hash's: this frame is a "sunset".
        val sunset = abs("sunset".hashCode()) % DIMS
        val clip = testFile("trip.mp4", Kind.VIDEO)
        val frames = listOf(
            Piece("0:05", listOf(Part.Image(ByteArray(sunset))), null),
            Piece("0:10", listOf(Part.Image(ByteArray((sunset + 1) % DIMS))), null),
            Piece("1:02:03", listOf(Part.Text("birthday cake")), "birthday cake", "birthday cake"),
        )
        val store = newStore()
        val r = testRetriever(store, listOf(clip), FakeExtractor(mapOf(clip.name to frames)))
        store.setProfile(PROFILE)
        r.uiVisible = true
        r.indexBatch(1.minutes)
        r.warmSearch()

        assertEquals(listOf(3_723_000L), r.videoMatchMoments(clip.uri, "cake"))
        assertEquals(listOf(5_000L), r.videoMatchMoments(clip.uri, "sunset"))
        assertEquals(emptyList(), r.videoMatchMoments("content://test/gone.mp4", "cake"))
    }

    @Test
    fun theViewerNamesThePeopleInAPhotoAndSearchKeepsTheirs() = runBlocking {
        fun face() = FloatArray(FACE_DIMS).also {
            it[0] = 12f
            it[1] = 2.4f
        }
        val photos = (1..4).map { n ->
            val folder = if (n <= 2) "DCIM" else "Pictures"
            testFile("p$n.jpg", Kind.PHOTO, modifiedAt = n.toLong(), takenAt = n * 1000L, folder = folder)
        }
        val reader = object : FaceReader {
            override suspend fun faces(uri: String): List<FoundFace> =
                if (uri.endsWith("p4.jpg")) emptyList() else listOf(FoundFace(FaceBox(0f, 0f, 0.5f, 0.5f), face()))
        }
        val store = newStore()
        val r = testRetriever(store, photos, FakeExtractor(), faceReader = reader)
        store.setProfile(PROFILE)
        r.uiVisible = true
        r.updatePrefs { it.copy(recognizePeople = true) }
        r.indexBatch(1.minutes)
        r.indexBatch(1.minutes)

        val asha = r.peopleNow().single()
        assertEquals(listOf(asha), r.filePeople(photos[0].uri))
        assertEquals(emptyList(), r.filePeople(photos[3].uri))
        val theirs = r.search("", folder = null, personIds = setOf(asha.id)).hits.map { it.file.name }
        assertEquals(listOf("p3.jpg", "p2.jpg", "p1.jpg"), theirs)
        assertEquals(listOf("p2.jpg", "p1.jpg"), r.search("", folder = "DCIM", personIds = setOf(asha.id)).hits.map { it.file.name })

        r.updatePrefs { it.copy(recognizePeople = false) }
        assertEquals(emptyList(), r.filePeople(photos[0].uri))
    }

    @Test
    fun savedSearchesKeepTheLatestFirst() = runBlocking {
        var clock = 0L
        val r = testRetriever(newStore(), emptyList(), FakeExtractor(), now = { ++clock })
        r.saveSearch("rent")
        r.saveSearch("tax")
        r.saveSearch(" rent ")
        r.saveSearch(" ")
        assertEquals(listOf("rent", "tax"), r.savedSearches().first())
        r.removeSavedSearch("rent")
        assertEquals(listOf("tax"), r.savedSearchesNow())
        assertEquals(listOf("tax"), r.savedSearches().first())
    }

    @Test
    fun aFileOrFolderAskedForIsReadNext() = runBlocking {
        val store = newStore()
        val files = listOf(
            testFile("new.txt", modifiedAt = 4),
            testFile("old.txt", modifiedAt = 1),
            testFile("scan.pdf", Kind.PDF, folder = "Download/Scans", modifiedAt = 2),
            testFile("given-up.pdf", Kind.PDF, folder = "Download", modifiedAt = 3),
            testFile("done.pdf", Kind.PDF, folder = "Download", modifiedAt = 5),
        )
        store.upsertFiles(files)
        store.markFailed(store.fileByUri(files[3].uri)!!.id, 3)
        store.replaceChunks(store.fileByUri(files[4].uri)!!.id, listOf(Store.NewChunk(1, "", "read", null)))
        var clock = 0L
        val r = testRetriever(store, files, FakeExtractor(), now = { ++clock })
        fun queue() = store.pending(10).map { it.file.name }
        assertEquals(listOf("new.txt", "old.txt", "scan.pdf"), queue())

        val revision = r.fileRevision.value
        r.prioritizeFile(files[1].uri)
        assertEquals(listOf("old.txt", "new.txt", "scan.pdf"), queue())
        assertTrue(r.fileRevision.value > revision)
        r.prioritizeFolder("Download")
        assertEquals(listOf("given-up.pdf", "scan.pdf", "old.txt", "new.txt"), queue(), "the folder's files, the one given up on too")
        assertEquals(0, store.fileByUri(files[3].uri)!!.attempts)
        assertEquals(FileState.INDEXED, store.fileByUri(files[4].uri)!!.state)
    }

    @Test
    fun aFileAskedForLeavesTheFrontOnceReadOrGivenUpOn() = runBlocking {
        val store = newStore()
        val files = listOf(testFile("read.txt"), testFile("failing.pdf", Kind.PDF), testFile("requeued.txt"))
        store.upsertFiles(files)
        fun priority(i: Int) = store.fileByUri(files[i].uri)!!.priority
        files.forEach { store.prioritizeFile(it.uri, 1) }

        store.replaceChunks(store.fileByUri(files[0].uri)!!.id, listOf(Store.NewChunk(1, "", "read", null)))
        assertEquals(0L, priority(0), "read")

        val failing = store.fileByUri(files[1].uri)!!.id
        store.markFailed(failing, 1)
        assertEquals(1L, priority(1), "still pending, still first")
        store.markFailed(failing, IndexEngine.MAX_FILE_ATTEMPTS)
        assertEquals(FileState.SKIPPED, store.fileByUri(files[1].uri)!!.state)
        assertEquals(0L, priority(1), "given up on")
        store.retrySkipped()
        assertEquals(0L, priority(1), "a bulk retry puts it back in its usual place")

        store.replaceChunks(store.fileByUri(files[2].uri)!!.id, listOf(Store.NewChunk(1, "", "read", null)))
        store.requeue(setOf(Kind.DOC))
        assertEquals(FileState.PENDING, store.fileByUri(files[2].uri)!!.state)
        assertEquals(0L, priority(2))
    }

    @Test
    fun aFileAskedForMidBatchIsReadNext() = runBlocking {
        val store = newStore()
        val files = (1..4).map { testFile("f$it.txt", modifiedAt = 10L - it) }
        store.upsertFiles(files)
        var version = 0L
        val extractor = FakeExtractor(
            onExtract = { f ->
                if (f.name == "f1.txt") {
                    store.prioritizeFile(files[3].uri, 1)
                    version++
                }
            },
        )
        IndexEngine(store, extractor, FakeEmbedder(), FakeMonitor(), settingsOf(), queueVersion = { version }).runBatch(1.minutes)
        assertEquals(listOf("f1.txt", "f4.txt", "f2.txt", "f3.txt"), extractor.names)
    }
}
