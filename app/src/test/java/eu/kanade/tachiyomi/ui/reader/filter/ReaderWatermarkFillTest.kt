package eu.kanade.tachiyomi.ui.reader.filter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ReaderWatermarkFillTest {
    @Test
    fun usesVerticalContextAndPreservesEveryPixelOutsideTheMask() {
        val width = 13
        val height = 11
        val missing = BooleanArray(width * height) { it % width in 4..8 && it / width in 2..8 }
        val original = IntArray(width * height) {
            if (missing[it]) 0xffff00ff.toInt() else 0xff000000.toInt() or (it / width * 24 * 0x010101)
        }
        val filled = original.copyOf()

        ReaderWatermarkFill.fill(filled, missing, width, height)

        for (index in original.indices) {
            if (!missing[index]) {
                assertEquals(original[index], filled[index])
            } else {
                val blue = filled[index] and 255
                assertTrue(blue in 24..216)
                assertEquals(blue, (filled[index] ushr 16) and 255)
            }
        }
        assertTrue((filled[3 * width + 6] and 255) < (filled[7 * width + 6] and 255))
    }
}
