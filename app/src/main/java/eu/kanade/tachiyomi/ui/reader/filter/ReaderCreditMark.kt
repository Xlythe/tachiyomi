package eu.kanade.tachiyomi.ui.reader.filter

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Contrast probes for the lettering and colour of two recurring scan credits. Coordinates are
 * relative to the original mark. Provenance: Mangabat, The Genius Who Reads the World (WebP).
 * Each pair is a bright stroke measured against the dark inset at the same x.
 */
internal object ReaderCreditMark {
    // Thunder Scans geometry measured from chapter 64 page 10 and chapter 70 page 7.
    // Kayn Scans templates store paired bright and dark columns on two sampled rows.
    private class Banner(val width: Int, val height: Int, val probes: IntArray)

    private val banners = listOf(
        // Chapter 60 page 6, SHA-256 99432480a37db780ccedafbaa1d8c2c041bb905d2339fca3d179f87ced766d54
        Banner(
            256, 60,
            intArrayOf(
                12, 14, 9, 16, 22, 29, 23, 30, 33, 38, 43, 48, 50, 57, 55, 64, 60,
                70, 72, 78, 76, 84, 82, 88, 91, 100, 96, 105, 103, 113, 114, 120, 115,
                17, 14, 10, 16, 21, 29, 24, 30, 35, 41, 39, 48, 50, 52, 54, 60, 58,
                70, 68, 73, 75, 83, 85, 87, 91, 100, 98, 107, 105, 109, 114, 122, 115,
            ),
        ),
        // Chapter 66 page 2, SHA-256 5ca6943b3433b51c8dc01b8e5dc90fc61e9f9e436e4da68c6bcfc35a70279aa3
        Banner(
            250, 78,
            intArrayOf(
                16, 13, 9, 15, 20, 28, 22, 29, 33, 37, 42, 47, 43, 56, 54, 57, 62,
                70, 68, 71, 73, 80, 82, 85, 90, 92, 97, 100, 102, 106, 108, 113, 116,
                21, 12, 9, 21, 17, 28, 23, 29, 32, 39, 41, 47, 49, 51, 53, 59, 57,
                70, 65, 77, 72, 80, 82, 87, 85, 94, 97, 99, 101, 112, 107, 115, 119,
            ),
        ),
        // Chapter 67 page 4, SHA-256 5f36bc83a25a1048f7c748f12f752df5a401f2e322c35d0ce6558492a1176cc0
        Banner(
            286, 96,
            intArrayOf(
                21, 15, 9, 17, 22, 32, 25, 33, 37, 42, 48, 53, 49, 58, 63, 65, 71,
                80, 75, 81, 83, 96, 94, 97, 99, 105, 112, 114, 116, 126, 124, 130, 137,
                26, 15, 9, 17, 22, 32, 25, 33, 37, 42, 47, 54, 56, 58, 61, 68, 72,
                80, 73, 88, 83, 92, 94, 100, 104, 107, 111, 113, 116, 121, 123, 131, 137,
            ),
        ),
    )

    // A component in the logo colour gives the location and scale. Confirm the two lines of
    // lettering independently, including when one line has been clipped by a page boundary.
    fun find(pixels: IntArray, width: Int, height: Int): List<ImagePoint>? {
        if (width !in 300..500 || height < 16) return null
        for (banner in banners) {
            var bestScore = 0
            var left = 0
            var top = 0
            for (y in 0..height - banner.height / 2) {
                for (x in 0..3) {
                    val score = bannerScore(banner.probes, pixels, y * width + x, width)
                    if (score > bestScore && darkInsets(pixels, width, x, y, banner)) {
                        bestScore = score
                        left = x * 2
                        top = y * 2
                    }
                }
            }
            if (bestScore > 0) {
                val x = (left - 4).coerceAtLeast(0).toDouble()
                val y = (top - 3).coerceAtLeast(0).toDouble()
                val right = (left + banner.width + 3).toDouble()
                val bottom = (top + banner.height + 3).coerceAtMost(height * 2).toDouble()
                return listOf(ImagePoint(x, y), ImagePoint(right, y), ImagePoint(right, bottom), ImagePoint(x, bottom))
            }
        }
        val candidates = BooleanArray(pixels.size)
        val queue = IntArray(pixels.size.coerceAtMost(3000))
        for (i in pixels.indices) {
            val color = pixels[i]
            val green = color ushr 8 and 255
            candidates[i] = green < 70 && (color ushr 16 and 255) > 108 && (color and 255) > 117
        }
        for (i in candidates.indices) {
            if (!candidates[i]) continue
            var left = i % width
            var right = left
            val top = i / width
            var bottom = top
            var head = 0
            var count = 1
            queue[0] = i
            candidates[i] = false
            while (head < count && count < queue.size - 4) {
                val index = queue[head++]
                val x = index % width
                val y = index / width
                left = minOf(left, x)
                right = maxOf(right, x)
                bottom = maxOf(bottom, y)
                fun visit(next: Int) {
                    if (candidates[next]) {
                        candidates[next] = false
                        queue[count++] = next
                    }
                }
                if (x > 0) visit(index - 1)
                if (x + 1 < width) visit(index + 1)
                if (y > 0) visit(index - width)
                if (y + 1 < height) visit(index + width)
            }
            if (count !in 230..1500 || right - left !in 24..45 || bottom - top !in 9..44) continue
            // A diagonal credit can break between the bolt and its caption. Validate the
            // exposed bolt itself rather than accepting an unlettered patch of purple.
            if (bottom == height - 1 && right - left in 34..39 && bottom - top in 21..25 &&
                clippedBolt(pixels, width, left, top)
            ) {
                val x = left * 2
                val y = top * 2
                fun at(dx: Int, dy: Int) = ImagePoint(
                    (x + dx).coerceIn(0, width * 2).toDouble(),
                    (y + dy).coerceIn(0, height * 2).toDouble(),
                )
                return listOf(at(-5, 32), at(23, -4), at(68, 3), at(77, 19), at(199, 52), at(-2, 52))
            }
            if (top != 0 && bottom - top < 12) continue
            val size = if (top == 0 || bottom == height - 1) right - left + 1 else bottom - top + 1
            val scale = when {
                top == 0 && bottom <= 14 && size in 31..35 -> 1.14
                size <= 33 -> 1.0
                size <= 36 -> 1.14
                else -> 1.22
            }
            val cx = when {
                left == 0 -> right + 1 - 16 * scale
                top == 0 && bottom <= 14 -> (left + right + 1) * 0.5 - 1
                else -> (left + right + 1) * 0.5
            }
            val cy = when {
                top == 0 -> bottom + 1 - 15.5 * scale
                bottom == height - 1 -> top + 15.5 * scale
                else -> (top + bottom + 1) * 0.5
            }
            val mark = arrow(pixels, width, height, cx, cy, scale)
            if (mark != null) return mark
        }
        return null
    }

    // Mangabat chapter 63, p.69 (upper fragment) and p.70 (caption).
    // The two rows cross the lightning cutout and the bright purple on either side.
    private fun clippedBolt(pixels: IntArray, width: Int, left: Int, top: Int): Boolean {
        for (dy in -1..1) {
            fun red(x: Int, y: Int) = pixels[(top + y + dy) * width + left + x] ushr 16 and 255
            if (red(8, 14) > 130 && red(27, 14) > 130 && red(15, 14) < 95 && red(19, 14) < 95 &&
                red(8, 20) > 120 && red(28, 20) > 110 && red(14, 20) < 95 && red(20, 20) < 95 &&
                red(17, 8) > 160 && red(23, 8) > 150
            ) return true
        }
        return false
    }

    private fun arrow(
        pixels: IntArray,
        width: Int,
        height: Int,
        cx: Double,
        cy: Double,
        scale: Double,
    ): List<ImagePoint>? {
        var best = 0
        var angle = 0.0
        var offset = 0
        for (degree in -22..22) {
            val radians = Math.toRadians(degree.toDouble())
            val dx = cos(radians) * scale / 2
            val dy = sin(radians) * scale / 2
            for (shift in -2..2) {
                var ink = 0
                var dark = 0
                var total = 0
                for (x in 46..204 step 3) {
                    val px = cx + dx * x
                    val py = cy + dy * x + shift
                    for (line in 0..1) {
                        val row = if (line == 0) -4 else 10
                        val border = if (line == 0) -11 else 19
                        val ix = (px - dy * row).toInt()
                        val iy = (py + dx * row).toInt()
                        val by = (py + dx * border).toInt()
                        if (ix !in 0 until width || iy !in 0 until height || by !in 0 until height) continue
                        total++
                        if ((pixels[iy * width + ix] ushr 8 and 255) > 100) ink++
                        if ((pixels[by * width + ix] ushr 8 and 255) < 75) dark++
                    }
                }
                if (total < 42 || dark * 10 < total * 9 || ink * 100 < total * 36) continue
                val score = ink * 3 + dark - abs(shift)
                if (score > best) {
                    best = score
                    angle = radians
                    offset = shift
                }
            }
        }
        if (best == 0) return null
        fun point(x: Int, y: Int): ImagePoint {
            val dx = (x - 32) * scale
            val dy = (y - 31) * scale
            return ImagePoint(
                (cx * 2 + dx * cos(angle) - dy * sin(angle)).roundToInt().toDouble(),
                ((cy + offset) * 2 + dy * cos(angle) + dx * sin(angle)).roundToInt().toDouble(),
            )
        }
        // Leave a small margin for the purple keyline and WebP chroma bleed.
        val arrow = listOf(
            point(-10, 31), point(7, -8), point(57, -8), point(65, 5),
            point(255, 5), point(280, 33), point(255, 62), point(64, 62),
            point(57, 71), point(7, 71),
        )
        return clipToPage(arrow, width * 2, height * 2)
    }

    // Clamping individual vertices cuts off corners where the mark continues onto another
    // page. Insert the true edge intersections so the fill never samples that leftover ink.
    internal fun clipToPage(points: List<ImagePoint>, width: Int, height: Int): List<ImagePoint> {
        var polygon = points
        fun clip(distance: (ImagePoint) -> Double) {
            if (polygon.all { distance(it) >= 0 }) return
            val output = mutableListOf<ImagePoint>()
            var a = polygon.last()
            for (b in polygon) {
                val da = distance(a)
                val db = distance(b)
                if ((da < 0 && db > 0) || (da > 0 && db < 0)) {
                    val fraction = da / (da - db)
                    output += ImagePoint(a.x + fraction * (b.x - a.x), a.y + fraction * (b.y - a.y))
                }
                if (db >= 0) output += b
                a = b
            }
            polygon = output
        }
        clip { it.x }
        clip { width - it.x }
        clip { it.y }
        clip { height - it.y }
        return polygon.map {
            ImagePoint(it.x.roundToInt().toDouble(), it.y.roundToInt().toDouble())
        }.distinct()
    }

    private fun darkInsets(pixels: IntArray, width: Int, x: Int, y: Int, banner: Banner): Boolean {
        // Ordinary dialogue can have similar strokes. The credit sits in a dark box.
        for (row in listOf(y + 4, y + banner.height / 2 - 5)) {
            var bright = 0
            for (column in 32 until banner.width / 2 - 6 step 3) {
                if ((pixels[row * width + x + column] ushr 8 and 255) > 106) bright++
            }
            if (bright > 4) return false
        }
        return true
    }

    private fun bannerScore(probes: IntArray, pixels: IntArray, origin: Int, width: Int): Int {
        var score = 0
        var index = 0
        repeat(2) {
            val row = origin + probes[index++] * width
            var hits = 0
            repeat(16) { column ->
                val ink = pixels[row + probes[index++]] ushr 8 and 255
                val gap = pixels[row + probes[index++]] ushr 8 and 255
                if (ink - gap >= 45 && ink > 85) {
                    hits++
                    score += ink - gap
                }
                if (column == 5 && hits < 2) return 0
            }
            if (hits < 10) return 0
        }
        return score
    }
}
