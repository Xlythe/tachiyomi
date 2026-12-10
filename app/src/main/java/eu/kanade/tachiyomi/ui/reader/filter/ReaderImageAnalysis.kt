package eu.kanade.tachiyomi.ui.reader.filter

import kotlin.math.abs
import kotlin.math.roundToInt

/** One drag's unsnapped position survives capture, so pulling away can overcome the attraction. */
internal class ReaderImageSnap(
    initial: Float,
    private val edges: List<Float>,
    private val capture: Float,
    private val release: Float,
    private val minimum: Float = 0f,
    private val maximum: Float = 1f,
) {
    private var raw = initial
    private var locked: Float? = null
    var position = initial
        private set

    init { require(capture >= 0f && release > capture && minimum <= maximum) }

    fun moveBy(delta: Float): Float {
        raw = (raw + delta).coerceIn(minimum, maximum)
        val boundary = locked
        if (boundary != null && abs(raw - boundary) > release) locked = null
        if (locked == null) {
            locked = edges.filter { it in minimum..maximum }.minByOrNull { abs(it - raw) }
                ?.takeIf { abs(it - raw) <= capture }
        }
        position = locked ?: raw
        return position
    }

    // Finger-up has no geometry calculation, snap or rounding step.
    fun finish(): Float = position
}

/** Small, colour-preserving signatures. Never classify by a perceptual hash alone. */
internal class ReaderImageSignature(val pixels: IntArray, val width: Int = 48) {
    val height = pixels.size / width

    fun slice(top: Int, bottom: Int) = ReaderImageSignature(pixels.copyOfRange(top * width, bottom * width), width)

    /** Require texture and agreement across the complete proposed removal, including its edges. */
    fun agrees(
        other: ReaderImageSignature,
        start: Int,
        otherStart: Int,
        rows: Int,
        allowLocalEdits: Boolean = false,
    ): Boolean {
        if (width != other.width ||
            rows < 12 ||
            start < 0 ||
            otherStart < 0 ||
            start + rows > height ||
            otherStart + rows > other.height
        ) {
            return false
        }
        var error = 0L
        var detail = 0L
        var bad = 0
        val localEdits = allowLocalEdits && rows >= 18
        var editedRows = 0
        var consecutiveEdits = 0
        for (y in 0 until rows) {
            var rowError = 0L
            for (x in 0 until width) {
                val a = pixels[(start + y) * width + x]
                val b = other.pixels[(otherStart + y) * width + x]
                if ((a ushr 24) != (b ushr 24)) return false
                for (shift in 0..16 step 8) {
                    val value = (a shr shift) and 255
                    rowError += abs(value - ((b shr shift) and 255))
                    if (x > 0) detail += abs(value - ((pixels[(start + y) * width + x - 1] shr shift) and 255))
                }
                if (colourError(a, b) > 36) bad++
            }
            if (rowError > width * 3 * 9) {
                // Credits and issue numbers change on recurring cards. Require stable edges,
                // repeated agreement between edits, and tighter overall colour agreement.
                editedRows++
                consecutiveEdits++
                if (!localEdits || y < 2 || y >= rows - 2 || rowError > width * 3 * 25 ||
                    editedRows > rows / 8 || consecutiveEdits > 2
                ) return false
            } else {
                consecutiveEdits = 0
            }
            error += rowError
        }
        val maxAverageError = if (localEdits) 4 else 5
        val maxChangedPixels = if (localEdits) rows * width * 7 / 100 else rows * width / 50
        return error <= rows.toLong() * width * 3 * maxAverageError && bad <= maxChangedPixels &&
            detail >= rows.toLong() * (width - 1) * 3 * 7
    }

    /** Match a reported prefix or suffix at a page break with the same row proof as a full match. */
    fun edgeMatches(sample: ReaderImageSignature): List<IntRange> {
        if (width != sample.width) return emptyList()
        val result = mutableListOf<IntRange>()
        for (rows in minOf(height, sample.height) downTo 12) {
            val start = sample.height - rows
            if (rowAgrees(sample, 0, start) &&
                rowAgrees(sample, rows - 1, sample.height - 1) &&
                (agrees(sample, 0, start, rows) || agrees(sample, 0, start, rows, allowLocalEdits = true))
            ) {
                result += 0 until rows
                break
            }
        }
        for (rows in minOf(height, sample.height) downTo 12) {
            val start = height - rows
            if (rowAgrees(sample, start, 0) &&
                rowAgrees(sample, height - 1, rows - 1) &&
                (agrees(sample, start, 0, rows) || agrees(sample, start, 0, rows, allowLocalEdits = true))
            ) {
                result += start until height
                break
            }
        }
        return result
    }

    /**
     * Repartitioning a strip can put a full report inside another page, or put a whole
     * page inside the report. Require agreement across the entire shorter image.
     */
    fun containedMatches(sample: ReaderImageSignature, starts: List<Int>): List<IntRange> {
        val shorter = if (height < sample.height) this else sample
        val longer = if (height < sample.height) sample else this
        if (width != sample.width || shorter.height < 12 || height == sample.height) return emptyList()
        val probe = shorter.height / 2
        val matches = mutableListOf<IntRange>()
        val offsets = if (shorter === this) 0..longer.height - shorter.height else starts
        for (offset in offsets) {
            if (offset < 0 || offset > longer.height - shorter.height) continue
            if (!longer.rowAgrees(shorter, offset + probe, probe)) continue
            if (!longer.rowAgrees(shorter, offset, 0) ||
                !longer.rowAgrees(shorter, offset + shorter.height - 1, shorter.height - 1)
            ) continue
            if (longer.agrees(shorter, offset, 0, shorter.height) ||
                longer.agrees(shorter, offset, 0, shorter.height, allowLocalEdits = true)
            ) {
                matches += if (shorter === this) 0 until height else offset until offset + sample.height
                if (shorter === this) break
            }
        }
        return matches
    }

    private fun rowAgrees(other: ReaderImageSignature, row: Int, otherRow: Int): Boolean {
        var error = 0
        for (column in 0 until width) {
            error += colourError(pixels[row * width + column], other.pixels[otherRow * width + column])
            if (error > width * 3 * 9) return false
        }
        return true
    }

    /** Suppress ringing and chroma noise while retaining the full-page colour layout. */
    fun smoothed(): ReaderImageSignature {
        val result = IntArray(pixels.size)
        for (y in 0 until height) for (x in 0 until width) {
            val index = y * width + x
            val center = pixels[index]
            val left = pixels[if (x > 0) index - 1 else index]
            val right = pixels[if (x + 1 < width) index + 1 else index]
            val top = pixels[if (y > 0) index - width else index]
            val bottom = pixels[if (y + 1 < height) index + width else index]
            var value = center and (255 shl 24)
            for (shift in 0..16 step 8) {
                val smoothed = (
                    ((center ushr shift) and 255) * 4 + ((left ushr shift) and 255) +
                        ((right ushr shift) and 255) + ((top ushr shift) and 255) + ((bottom ushr shift) and 255)
                    ) / 8
                value = value or (smoothed shl shift)
            }
            result[index] = value
        }
        return ReaderImageSignature(result, width)
    }

    companion object {
        /** Preserve legacy sampling math but reject oversized optional signatures before allocating. */
        fun rowsFor(width: Int, height: Int): Int {
            require(width > 0 && height > 0)
            val rows = (height * 48f / width).roundToInt().coerceAtLeast(1)
            require(rows <= 4096) { "Optional signature exceeds its row budget" }
            return rows
        }

        /** Keep refined removal inside the pixels whose match was actually verified. */
        fun verifiedRemoval(top: Int, bottom: Int, verifiedTop: Int, verifiedBottom: Int): Boolean =
            verifiedTop >= 0 && verifiedTop <= top && top < bottom && bottom <= verifiedBottom

        fun refineBoundary(value: Int, height: Int, normalizedRows: Int, edges: List<Int>): Int? {
            if (value == 0 || value == height) return value
            val tolerance = height.toFloat() / normalizedRows * 0.75f
            // Ambiguous boundaries and seamless transitions stay visible rather than guessing a cut.
            return edges.distinct().filter { abs(it - value) <= tolerance }.singleOrNull()
        }

        private fun colourError(a: Int, b: Int) = abs((a and 255) - (b and 255)) +
            abs(((a shr 8) and 255) - ((b shr 8) and 255)) + abs(((a shr 16) and 255) - ((b shr 16) and 255))

        /** Wide, sharp transitions only: isolated lettering and gradual shading do not attract handles. */
        fun contrastEdges(pixels: IntArray, width: Int): List<Int> {
            val height = pixels.size / width
            val scores = IntArray(height)
            for (y in 1 until height) {
                var changed = 0
                var total = 0
                for (x in 0 until width) {
                    val difference = colourError(pixels[y * width + x], pixels[(y - 1) * width + x]) / 3
                    total += difference
                    if (difference >= 24) changed++
                }
                if (changed * 100 >= width * 65 && total >= width * 24) scores[y] = total / width
            }
            return (1 until height).filter { y ->
                scores[y] > 0 && scores[y] >= scores[y - 1] && (y + 1 == height || scores[y] > scores[y + 1])
            }
        }

        fun merge(bands: List<IntRange>): List<IntRange> {
            val merged = mutableListOf<IntRange>()
            for (band in bands.sortedBy { it.first }) {
                val last = merged.lastOrNull()
                if (last != null && band.first <= last.last + 1) {
                    merged[merged.lastIndex] = last.first..maxOf(last.last, band.last)
                } else {
                    merged += band
                }
            }
            return merged
        }
    }
}
