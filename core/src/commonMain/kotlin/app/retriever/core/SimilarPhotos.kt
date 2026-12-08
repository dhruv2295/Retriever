package app.retriever.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Photos that look nearly the same, taken close together (a burst, retakes): [files] oldest capture first, as a
 * [DuplicateGroup]'s, so keeping the first keeps the original. [maxSimilarity] is the closest pair's cosine.
 */
data class SimilarGroup(val files: List<SourceFile>, val maxSimilarity: Float) {
    /** What deleting all but one would free: every file after the first; an unknown size (0 or less) counts nothing. */
    val wastedBytes: Long get() = files.drop(1).sumOf { it.size.coerceAtLeast(0L) }
}

/**
 * Finds [SimilarGroup]s among the photos and screenshots that have a picture vector. Only photos captured within a
 * window of each other are compared, so the work grows with how many are taken together, not with the library squared.
 * Exact copies (same full hash) are never paired here: Find duplicate files has them.
 */
class SimilarPhotosFinder(private val store: Store) {
    companion object {
        const val THRESHOLD = 0.93f
        const val WINDOW_MS = 24L * 3_600_000L
        const val MAX_PHOTOS = 5_000

        /** The most later photos one photo is compared with, so a day of thousands of shots stays quick. */
        internal const val MAX_NEIGHBORS = 500
    }

    /**
     * Groups of photos whose vectors' cosine is at least [threshold], each linked to another within [windowMs] of capture
     * time (taken, else modified), among the newest [maxPhotos]; the most space to free first, then the newest.
     */
    suspend fun find(threshold: Float = THRESHOLD, windowMs: Long = WINDOW_MS, maxPhotos: Int = MAX_PHOTOS): List<SimilarGroup> {
        // Newest capture first, so each photo's window is the run of photos after it.
        val photos = store.visualPhotoVectors(maxPhotos)
        val at = LongArray(photos.size) { photos[it].file.takenAt ?: photos[it].file.modifiedAt }
        val links = UnionFind(photos.size)
        val closest = FloatArray(photos.size) { Float.NEGATIVE_INFINITY }
        for (i in photos.indices) {
            if (i % 256 == 0) currentCoroutineContext().ensureActive()
            val a = photos[i]
            var j = i + 1
            while (j < photos.size && j - i <= MAX_NEIGHBORS && at[i] - at[j] <= windowMs) {
                val b = photos[j]
                val sameHash = a.fullHash != null && a.fullHash == b.fullHash
                if (!sameHash) {
                    val cos = dotInt8(a.vector, 0, b.vector, b.scale, a.scale)
                    if (cos >= threshold) {
                        links.union(i, j)
                        closest[i] = maxOf(closest[i], cos)
                        closest[j] = maxOf(closest[j], cos)
                    }
                }
                j++
            }
        }
        return photos.indices.groupBy(links::find).values.filter { it.size > 1 }
            .map { members ->
                SimilarGroup(members.map { photos[it].file }.sortedBy { it.takenAt ?: it.modifiedAt }, members.maxOf { closest[it] })
            }
            .sortedWith(compareByDescending<SimilarGroup> { it.wastedBytes }.thenByDescending { g -> g.files.maxOf { it.takenAt ?: it.modifiedAt } })
    }
}

/** Disjoint sets over 0 until [n], with path halving. */
private class UnionFind(n: Int) {
    private val parent = IntArray(n) { it }

    fun find(x: Int): Int {
        var i = x
        while (parent[i] != i) {
            parent[i] = parent[parent[i]]
            i = parent[i]
        }
        return i
    }

    fun union(a: Int, b: Int) {
        val ra = find(a)
        val rb = find(b)
        if (ra != rb) parent[maxOf(ra, rb)] = minOf(ra, rb)
    }
}
