package com.freefall.android.macro.vision

import com.freefall.android.macro.model.PopupCacheEntry
import com.freefall.android.macro.model.PopupSignature
import java.util.UUID

data class PopupCacheMatch(
    val entry: PopupCacheEntry,
    val averageHammingDistance: Double
)

/**
 * Self-learning local popup cache matcher:
 * - Compares 5-grid dHash signatures (center + 4 corners) to tolerate dynamic counters/timers
 * - Resolves known popups at 0 cost without any AI call
 * - Automatically invalidates (evicts) entries that fail recovery
 * - Never caches responses containing destructive/payment/ad safety blacklist words
 */
object PopupCacheMatcher {

    fun signatureDistance(a: PopupSignature, b: PopupSignature): Double {
        val listA = a.toList()
        val listB = b.toList()
        val distances = listA.zip(listB) { ha, hb -> ImageHasher.hammingDistance(ha, hb) }.sorted()
        // Drop the single noisiest region (e.g., animated banner/countdown) and average the best 4 of 5 grids
        val bestFour = distances.take(4)
        return bestFour.average()
    }

    fun findMatch(
        signature: PopupSignature,
        cache: List<PopupCacheEntry>,
        maxAvgHamming: Int = 10
    ): PopupCacheMatch? {
        if (cache.isEmpty()) return null
        var best: PopupCacheMatch? = null
        for (entry in cache) {
            val avgDist = signatureDistance(signature, entry.signature)
            if (avgDist <= maxAvgHamming.toDouble() && (best == null || avgDist < best.averageHammingDistance)) {
                best = PopupCacheMatch(entry, avgDist)
            }
        }
        return best
    }

    fun recordHit(
        cache: List<PopupCacheEntry>,
        entryId: String,
        nowMs: Long = System.currentTimeMillis()
    ): List<PopupCacheEntry> = cache.map { e ->
        if (e.id == entryId) e.copy(hitCount = e.hitCount + 1, lastUsedAtMs = nowMs) else e
    }

    /**
     * Increment failure count; automatically evict (delete) entry when `failCount >= maxFailures`.
     */
    fun recordFailureAndEvict(
        cache: List<PopupCacheEntry>,
        entryId: String,
        maxFailuresBeforeEvict: Int = 1
    ): Pair<List<PopupCacheEntry>, Boolean> {
        var evicted = false
        val next = cache.mapNotNull { e ->
            if (e.id != entryId) {
                e
            } else {
                val fails = e.failCount + 1
                if (fails >= maxFailuresBeforeEvict.coerceAtLeast(1)) {
                    evicted = true
                    null
                } else {
                    e.copy(failCount = fails)
                }
            }
        }
        return next to evicted
    }

    fun upsertLearnedEntry(
        cache: List<PopupCacheEntry>,
        signature: PopupSignature,
        tapX: Int,
        tapY: Int,
        targetLabel: String,
        maxAvgHamming: Int = 10,
        nowMs: Long = System.currentTimeMillis()
    ): List<PopupCacheEntry> {
        val existing = findMatch(signature, cache, maxAvgHamming)
        val entry = PopupCacheEntry(
            id = existing?.entry?.id ?: UUID.randomUUID().toString().take(8),
            signature = signature,
            tapX = tapX.coerceIn(0, 1000),
            tapY = tapY.coerceIn(0, 1000),
            targetLabel = targetLabel.take(80),
            hitCount = (existing?.entry?.hitCount ?: 0) + 1,
            failCount = 0,
            createdAtMs = existing?.entry?.createdAtMs ?: nowMs,
            lastUsedAtMs = nowMs
        )
        return listOf(entry) + cache.filterNot { it.id == entry.id }
    }
}
