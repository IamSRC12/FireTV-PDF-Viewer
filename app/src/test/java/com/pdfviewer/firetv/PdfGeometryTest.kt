package com.pdfviewer.firetv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfGeometryTest {

    @Test
    fun isImageNameMatchesSupportedExtensionsCaseInsensitively() {
        assertTrue(PdfGeometry.isImageName("photo.JPG"))
        assertTrue(PdfGeometry.isImageName("scan.webp"))
        assertTrue(PdfGeometry.isImageName("diagram.png"))
        assertFalse(PdfGeometry.isImageName("book.pdf"))
        assertFalse(PdfGeometry.isImageName("notes"))
        assertFalse(PdfGeometry.isImageName(null))
    }

    @Test
    fun cacheKeyBucketsScaleAndSeparatesImageMode() {
        assertEquals("img@3", PdfGeometry.cacheKey(3, 2.5f, isImageMode = true))
        assertEquals("3@30", PdfGeometry.cacheKey(3, 1.5f, isImageMode = false))
        assertEquals(
            PdfGeometry.cacheKey(3, 1.50f, false),
            PdfGeometry.cacheKey(3, 1.51f, false)
        )
    }

    @Test
    fun clampPageBoundsWithinDocumentRange() {
        assertEquals(0, PdfGeometry.clampPage(1, 0))
        assertEquals(1, PdfGeometry.clampPage(-5, 10))
        assertEquals(1, PdfGeometry.clampPage(0, 10))
        assertEquals(5, PdfGeometry.clampPage(5, 10))
        assertEquals(10, PdfGeometry.clampPage(99, 10))
    }

    @Test
    fun actualRenderScaleCapsByWidthAndPixelBudget() {
        // Invalid dimensions fall back safely
        assertEquals(0.01f, PdfGeometry.actualRenderScale(0f, 100f, 2f), 0.0001f)
        // Wide page capped by MAX_BITMAP_W (2048)
        val widthCapped = PdfGeometry.actualRenderScale(1024f, 500f, 4f)
        assertEquals(2.0f, widthCapped, 0.001f)
        // Tall high-area page capped by MAX_BITMAP_PX (2.4 Mpx)
        val areaCapped = PdfGeometry.actualRenderScale(2000f, 4000f, 2f)
        assertTrue(areaCapped * 2000f * areaCapped * 4000f <= PdfGeometry.MAX_BITMAP_PX + 1f)
    }

    @Test
    fun byteLruPolicyEvictsLeastRecentlyUsedEntries() {
        val lru = ByteLruPolicy<String>(maxBytes = 100)
        assertTrue(lru.put("p1", 40).isEmpty())
        assertTrue(lru.put("p2", 40).isEmpty())
        // Touch p1 so p2 becomes least-recently-used
        assertTrue(lru.get("p1"))

        val evicted = lru.put("p3", 40)
        assertEquals(listOf("p2"), evicted)
        assertTrue(lru.contains("p1"))
        assertFalse(lru.contains("p2"))
        assertTrue(lru.contains("p3"))
        assertEquals(80L, lru.currentBytes)

        // Single item larger than budget is rejected without poisoning existing entries
        val oversized = lru.put("huge", 200)
        assertEquals(listOf("huge"), oversized)
        assertEquals(2, lru.size())
        assertEquals(80L, lru.currentBytes)
    }
}
