package app.retriever.core

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Similar shots: alike photos taken close together group, oldest first; exact copies and far-apart lookalikes don't. */
class SimilarPhotosTest {
    private fun vector(vararg dims: Pair<Int, Float>) = Vector.of(FloatArray(DIMS).also { v -> dims.forEach { (i, x) -> v[i] = x } }, SIG)

    private fun Store.photo(name: String, at: Long, size: Long, v: Vector): SourceFile {
        val file = testFile(name, Kind.PHOTO, modifiedAt = at, size = size, takenAt = at)
        upsertFiles(listOf(file))
        replaceChunks(fileByUri(file.uri)!!.id, listOf(Store.NewChunk(1, "", null, v, visual = true)))
        return file
    }

    @Test
    fun burstShotsGroupWithinTheWindowAndExactCopiesStayOut() = runTest {
        val store = newStore()
        val day = 24L * 3_600_000L
        val a = store.photo("a.jpg", 1_000, 100, vector(0 to 1f, 1 to 0.10f))
        val b = store.photo("b.jpg", 2_000, 300, vector(0 to 1f, 1 to 0.15f))
        val h = store.photo("h.jpg", 3_000, 200, vector(0 to 1f, 1 to 0.20f))
        store.photo("d.jpg", 1_500, 900, vector(2 to 1f))
        // a's twin, three days later: past the window.
        val c = store.photo("c.jpg", 3 * day, 50, vector(0 to 1f, 1 to 0.10f))
        val e = store.photo("e.jpg", 10_000, 400, vector(5 to 1f))
        val f = store.photo("f.jpg", 10_500, 400, vector(5 to 1f))
        for (copy in listOf(e, f)) store.setFullHash(store.fileByUri(copy.uri)!!, "same")
        val i = store.photo("i.jpg", 5 * day, 10, vector(7 to 1f))
        val j = store.photo("j.jpg", 5 * day + 1_000, 10, vector(7 to 1f, 8 to 0.05f))

        val groups = SimilarPhotosFinder(store).find()
        assertEquals(listOf(listOf(a, b, h), listOf(i, j)), groups.map { it.files })
        assertEquals(500L, groups[0].wastedBytes)
        assertTrue(groups.all { it.maxSimilarity >= SimilarPhotosFinder.THRESHOLD })

        val wider = SimilarPhotosFinder(store).find(windowMs = 4 * day)
        assertEquals(listOf(a, b, h, c), wider.first().files)
    }
}
