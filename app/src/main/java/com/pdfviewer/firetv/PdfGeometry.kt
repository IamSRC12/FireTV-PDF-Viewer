package com.pdfviewer.firetv

import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure JVM geometry, page-bounds, cache-key, and LRU eviction helpers
 * shared between [PdfEngine] and unit tests (no Android runtime required).
 */
object PdfGeometry {
    const val MAX_BITMAP_PX = 2_400_000
    const val MAX_BITMAP_W = 2048

    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")

    fun isImageName(name: String?): Boolean {
        if (name == null) return false
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in IMAGE_EXTENSIONS
    }

    fun cacheKey(page: Int, logicalScale: Float, isImageMode: Boolean): String =
        if (isImageMode) "img@$page" else "$page@${(logicalScale * 20f).roundToInt()}"

    fun clampPage(page: Int, pageCount: Int): Int {
        if (pageCount <= 0) return 0
        return page.coerceIn(1, pageCount)
    }

    fun actualRenderScale(
        pw: Float,
        ph: Float,
        logicalScale: Float,
        maxW: Int = MAX_BITMAP_W,
        maxPx: Int = MAX_BITMAP_PX
    ): Float {
        if (pw <= 0f || ph <= 0f) return 0.01f
        var s = min(logicalScale, maxW / pw)
        s = min(s, sqrt(maxPx / (pw * ph)))
        return s.coerceAtLeast(0.01f)
    }
}

/**
 * Deterministic byte-budgeted LRU cache policy for unit-testing eviction order.
 */
class ByteLruPolicy<K>(private val maxBytes: Long) {
    private val map = LinkedHashMap<K, Long>(16, 0.75f, true)
    var currentBytes: Long = 0L
        private set

    fun get(key: K): Boolean = map.containsKey(key).also { if (it) map[key] }

    fun put(key: K, bytes: Long): List<K> {
        require(bytes >= 0) { "Entry size must be non-negative" }
        val evicted = mutableListOf<K>()
        map.remove(key)?.let { currentBytes -= it }
        if (bytes > maxBytes) {
            evicted.add(key)
            return evicted
        }
        map[key] = bytes
        currentBytes += bytes
        val it = map.entries.iterator()
        while (currentBytes > maxBytes && it.hasNext()) {
            val eldest = it.next()
            currentBytes -= eldest.value
            evicted.add(eldest.key)
            it.remove()
        }
        return evicted
    }

    fun contains(key: K): Boolean = map.containsKey(key)

    fun size(): Int = map.size
}
