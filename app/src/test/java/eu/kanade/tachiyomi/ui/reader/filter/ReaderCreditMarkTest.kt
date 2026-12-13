package eu.kanade.tachiyomi.ui.reader.filter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ReaderCreditMarkTest {
    @Test
    fun aClippedTipStillCoversBothEdgesOfTheInk() {
        val points = listOf(ImagePoint(-5.0, 10.0), ImagePoint(5.0, 0.0), ImagePoint(5.0, 20.0))
        val clipped = ReaderCreditMark.clipToPage(points, 20, 20)
        assertEquals(setOf(5.0, 15.0), clipped.filter { it.x == 0.0 }.map { it.y }.toSet())
    }

    @Test
    fun purpleBlockWithoutTheBoltIsNotASplitCredit() {
        val width = 345
        val pixels = IntArray(width * 65)
        for (y in 41..64) for (x in 83..119) pixels[y * width + x] = 0xc000da
        assertNull(ReaderCreditMark.find(pixels, width, 65))

        // These two dark notches distinguish a fragment ending at the page boundary.
        for (y in 54..56) for (x in 97..104) pixels[y * width + x] = 0
        for (y in 60..62) for (x in 96..105) pixels[y * width + x] = 0
        val outline = requireNotNull(ReaderCreditMark.find(pixels, width, 65))
        assertEquals(130.0, watermarkBounds(outline).bottom)
        assertNull(ReaderCreditMark.find(pixels.copyOf(width * 80), width, 80))
    }
}
