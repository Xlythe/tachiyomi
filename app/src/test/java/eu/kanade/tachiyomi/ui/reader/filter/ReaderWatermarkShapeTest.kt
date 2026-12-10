package eu.kanade.tachiyomi.ui.reader.filter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ReaderWatermarkShapeTest {
    private val width = 60
    private val height = 48
    private val lasso = listOf(
        ImagePoint(3.0, 3.0),
        ImagePoint(57.0, 3.0),
        ImagePoint(57.0, 45.0),
        ImagePoint(3.0, 45.0),
    )
    private val background = 0xff1e5082.toInt()
    private val mark = 0xff462864.toInt()

    @Test
    fun snapsToTheOutlineOfAnEnclosedMarkIncludingItsConcavity() {
        val pixels = IntArray(width * height) {
            val x = it % width
            val y = it / width
            if ((x in 14..24 && y in 11..36) || (x in 14..45 && y in 27..36)) mark else background
        }
        val outline = requireNotNull(ReaderWatermarkSnap.find(pixels, width, height, lasso))
        assertEquals(ImageBounds(14.0, 11.0, 46.0, 37.0), watermarkBounds(outline))
        val mask = watermarkPolygon(width, height, outline)
        assertTrue(mask[14 * width + 17])
        assertTrue(mask[33 * width + 40])
        assertFalse(mask[14 * width + 40])
        for (i in pixels.indices) assertEquals(pixels[i] == mark, mask[i], "Pixel $i")
    }

    @Test
    fun leavesAnUncertainOrClippedSelectionAsDrawn() {
        assertNull(ReaderWatermarkSnap.find(IntArray(width * height) { background }, width, height, lasso))
        val cutByLasso = IntArray(width * height) {
            if (it % width in 0..28 && it / width in 12..34) mark else background
        }
        assertNull(ReaderWatermarkSnap.find(cutByLasso, width, height, lasso))
    }

    @Test
    fun snapsAPrintedBannerAtThePageEdgeAndKeepsItsFullMask() {
        val lettering = 0xffc9d0d6.toInt()
        val pixels = IntArray(width * height) {
            val x = it % width
            val y = it / width
            when {
                x in 8..36 && y in 19..23 && x % 4 < 2 -> lettering
                x < 44 && y in 15..28 -> 0xff1c3c6b.toInt()
                else -> background
            }
        }
        val toPageEdge = lasso.map { if (it.x == 3.0) ImagePoint(0.0, it.y) else it }
        val outline = requireNotNull(ReaderWatermarkSnap.find(pixels, width, height, toPageEdge, atLeftEdge = true))
        val bounds = watermarkBounds(outline)
        assertEquals(ImageBounds(0.0, 15.0, 44.0, 29.0), bounds)
        assertEquals(ImagePixels(0, 15, 44, 29), bounds.pixels(width, height, allowSideEdges = true))
        assertTrue(watermarkPolygon(width, height, outline)[15 * width])
        assertNull(ReaderWatermarkSnap.find(pixels, width, height, lasso))
    }
}
