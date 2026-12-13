package eu.kanade.tachiyomi.ui.reader.filter

import android.graphics.BitmapFactory
import android.graphics.Rect
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile
import kotlin.math.cos
import kotlin.math.sin

/** Optional private replay corpus. Each mark- or control- entry is an unmodified downloaded page. */
class ReaderCreditMarkReplayTest {
    @Test fun replayMarksAndControls() {
        val directory = InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null)
        val input = File(directory, "replay.zip")
        assumeTrue(input.isFile)
        val results = File(directory, "credit-replay").apply { mkdirs() }
        val failures = mutableListOf<String>()
        ZipFile(input).use { zip ->
            for (entry in zip.entries().asSequence()) {
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                ReaderImageMask(bytes).use { image ->
                    val mark = image.creditOutline()
                    if ((mark != null) != entry.name.startsWith("mark-")) failures += entry.name
                    if (mark == null) return@use
                    val bounds = watermarkBounds(mark)
                    val cx = (bounds.left + bounds.right) / 2
                    val cy = (bounds.top + bounds.bottom) / 2
                    val loop = List(32) {
                        val angle = it * Math.PI / 16
                        ImagePoint(
                            (cx + (cx - bounds.left + 30) * cos(angle)).coerceIn(0.0, image.width.toDouble()),
                            (cy + (cy - bounds.top + 24) * sin(angle)).coerceIn(0.0, image.height.toDouble()),
                        )
                    }
                    fun area(points: List<ImagePoint>) = watermarkBounds(points).let {
                        Rect(it.left.toInt(), it.top.toInt(), it.right.toInt(), it.bottom.toInt())
                    }
                    assertEquals(entry.name, mark, image.snapWatermark(area(loop), loop))
                    val rendered = image.renderWatermark(area(mark), outline = mark)
                    val result = BitmapFactory.decodeByteArray(rendered, 0, rendered.size)
                    assertEquals(image.width, result.width)
                    assertEquals(image.height, result.height)
                    val mask = watermarkPolygon(image.width, image.height, mark)
                    val original = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    val before = IntArray(image.width)
                    val after = IntArray(image.width)
                    var changed = 0
                    for (y in 0 until image.height) {
                        original.getPixels(before, 0, image.width, 0, y, image.width, 1)
                        result.getPixels(after, 0, image.width, 0, y, image.width, 1)
                        for (x in before.indices) {
                            if (before[x] == after[x]) continue
                            check(mask[y * image.width + x]) { "Changed outside ${entry.name} ($x,$y)" }
                            changed++
                        }
                    }
                    assertTrue(changed > 0)
                    original.recycle()
                    result.recycle()
                    File(results, entry.name + ".png").writeBytes(rendered)
                }
            }
        }
        assertTrue(failures.joinToString(), failures.isEmpty())
    }
}
