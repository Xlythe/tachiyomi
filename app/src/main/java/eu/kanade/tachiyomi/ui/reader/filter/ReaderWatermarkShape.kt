package eu.kanade.tachiyomi.ui.reader.filter

import kotlin.math.abs
import kotlin.math.ceil

internal fun watermarkBounds(points: List<ImagePoint>) = ImageBounds(
    points.minOf { it.x },
    points.minOf { it.y },
    points.maxOf { it.x },
    points.maxOf { it.y },
)

/** Rasterize the freeform outline with an even-odd fill at pixel centers. */
internal fun watermarkPolygon(width: Int, height: Int, points: List<ImagePoint>): BooleanArray {
    require(points.size in 3..256)
    val mask = BooleanArray(width * height)
    val crossings = DoubleArray(points.size)
    for (row in 0 until height) {
        val y = row + 0.5
        var count = 0
        var a = points.last()
        for (b in points) {
            if ((a.y > y) != (b.y > y)) {
                crossings[count++] = a.x + (b.x - a.x) * (y - a.y) / (b.y - a.y)
            }
            a = b
        }
        crossings.sort(0, count)
        for (i in 0 until count - 1 step 2) {
            val left = ceil(crossings[i] - 0.5).toInt().coerceIn(0, width)
            val right = ceil(crossings[i + 1] - 0.5).toInt().coerceIn(left, width)
            mask.fill(true, row * width + left, row * width + right)
        }
    }
    return mask
}

/** Snap only to an enclosed component whose boundary holds at two colour thresholds. */
internal object ReaderWatermarkSnap {
    fun find(
        pixels: IntArray,
        width: Int,
        height: Int,
        lasso: List<ImagePoint>,
        atLeftEdge: Boolean = false,
        atRightEdge: Boolean = false,
    ): List<ImagePoint>? {
        if (width < 8 || height < 8 || lasso.size < 3) return null
        val inside = watermarkPolygon(width, height, lasso)
        val banner = BannerEdges(pixels, inside, width, height).find(atLeftEdge, atRightEdge)
        if (banner != null) return banner
        val first = component(pixels, width, height, inside, 22) ?: return null
        val second = component(pixels, width, height, inside, 34) ?: return null
        val union = first.indices.count { first[it] || second[it] }
        if (first.indices.count { first[it] && second[it] } < union * 0.8f) return null
        return outline(second, width, height)
    }

    /** Credit banners can contain many colours internally, but have coherent edges on the perimeter. */
    private class BannerEdges(val pixels: IntArray, val inside: BooleanArray, val width: Int, val height: Int) {
        private data class Edge(val coordinate: Int, val score: Int)

        fun find(atLeftEdge: Boolean, atRightEdge: Boolean): List<ImagePoint>? {
            val rows = peaks(1 until height) { y -> line(y, 0, width, horizontal = true, minimum = width / 2) }
            val area = inside.count { it }
            var best: List<ImagePoint>? = null
            var bestScore = 0
            for (top in rows) for (bottom in rows) {
                val span = bottom.coordinate - top.coordinate
                if (span !in 8..(height * 3 / 4)) continue
                val first = top.coordinate + maxOf(1, span / 8)
                val last = bottom.coordinate - maxOf(1, span / 8)
                val columns = peaks(1 until width) { x -> line(x, first, last, horizontal = false, last - first) }
                val lefts = if (atLeftEdge) columns + Edge(0, 0) else columns
                val rights = if (atRightEdge) columns + Edge(width, 0) else columns
                for (left in lefts) for (right in rights) {
                    val across = right.coordinate - left.coordinate
                    if (across < maxOf(width / 2, span * 3 / 2) || across * span !in area / 9..area * 3 / 4) continue
                    if (left.score == 0 && right.score == 0) continue
                    val topScore = line(top.coordinate, left.coordinate, right.coordinate, true, across)
                    val bottomScore = line(bottom.coordinate, left.coordinate, right.coordinate, true, across)
                    if (topScore == 0 || bottomScore == 0) continue
                    val score = topScore + bottomScore + left.score + right.score
                    if (score <= bestScore) continue
                    bestScore = score
                    val l = left.coordinate.toDouble()
                    val r = right.coordinate.toDouble()
                    val t = top.coordinate.toDouble()
                    val b = bottom.coordinate.toDouble()
                    best = listOf(ImagePoint(l, t), ImagePoint(r, t), ImagePoint(r, b), ImagePoint(l, b))
                }
            }
            return best
        }

        private fun peaks(range: IntRange, measure: (Int) -> Int): List<Edge> {
            val found = mutableListOf<Edge>()
            val sorted = range.map { Edge(it, measure(it)) }.sortedByDescending { it.score }
            for (edge in sorted) {
                if (edge.score == 0 || found.size == 5) break
                if (found.none { abs(it.coordinate - edge.coordinate) <= 2 }) found += edge
            }
            return found
        }

        private fun line(position: Int, start: Int, end: Int, horizontal: Boolean, minimum: Int): Int {
            val stride = if (horizontal) width else 1
            val step = if (horizontal) 1 else width
            val direction = IntArray(6)
            var sampled = 0
            var contrast = 0
            for (i in start until end) {
                val before = (position - 1) * stride + i * step
                val after = before + stride
                if (!inside[before] && !inside[after]) continue
                sampled++
                val a = pixels[before]
                val b = pixels[after]
                val red = ((b ushr 16) and 255) - ((a ushr 16) and 255)
                val green = ((b ushr 8) and 255) - ((a ushr 8) and 255)
                val blue = (b and 255) - (a and 255)
                if (red >= 9) direction[0]++
                if (red <= -9) direction[1]++
                if (green >= 9) direction[2]++
                if (green <= -9) direction[3]++
                if (blue >= 9) direction[4]++
                if (blue <= -9) direction[5]++
                contrast += maxOf(abs(red), abs(green), abs(blue)).coerceAtMost(80)
            }
            val support = direction.max()
            if (sampled < minimum * 9 / 10 || support < sampled * 0.72 || contrast < sampled * 13) return 0
            return contrast * support / (sampled * sampled)
        }
    }

    private inline fun neighbors(p: Int, w: Int, h: Int, visit: (Int) -> Unit) {
        if (p % w > 0) visit(p - 1)
        if (p % w < w - 1) visit(p + 1)
        if (p >= w) visit(p - w)
        if (p < w * (h - 1)) visit(p + w)
    }

    private fun component(pixels: IntArray, w: Int, h: Int, inside: BooleanArray, threshold: Int): BooleanArray? {
        val seen = BooleanArray(pixels.size)
        val queue = IntArray(pixels.size)
        val origin = pixels.copyOf()
        var start = 0
        var end = 0
        for (i in inside.indices) {
            // The rectangular patch has a collar outside the drawn shape.
            if (!inside[i]) {
                seen[i] = true
                queue[end++] = i
            }
        }
        while (start < end) {
            val p = queue[start++]
            neighbors(p, w, h) { n ->
                if (!seen[n] &&
                    distance(pixels[p], pixels[n]) < threshold &&
                    distance(origin[p], pixels[n]) < threshold
                ) {
                    seen[n] = true
                    origin[n] = origin[p]
                    queue[end++] = n
                }
            }
        }
        val remaining = pixels.size - end
        val area = inside.count { it }
        if (remaining < maxOf(16, area / 9) || remaining > area * 0.82f) return null
        val marked = BooleanArray(pixels.size)
        var largest = IntArray(0)
        for (i in inside.indices) {
            if (seen[i] || marked[i]) continue
            start = 0
            end = 1
            queue[0] = i
            marked[i] = true
            var hitsLasso = false
            while (start < end) {
                val p = queue[start++]
                neighbors(p, w, h) { n ->
                    if (!inside[n]) hitsLasso = true
                    if (!seen[n] && !marked[n]) {
                        marked[n] = true
                        queue[end++] = n
                    }
                }
            }
            if (!hitsLasso && end > largest.size) largest = queue.copyOf(end)
        }
        if (largest.size < remaining * 0.75f) return null
        return BooleanArray(pixels.size).apply { for (p in largest) this[p] = true }
    }

    private fun outline(component: BooleanArray, w: Int, h: Int): List<ImagePoint>? {
        val stride = w + 1
        val next = mutableMapOf<Int, Int>()
        fun edge(a: Int, b: Int) = next.put(a, b) == null
        for (p in component.indices) {
            if (!component[p]) continue
            val x = p % w
            val y = p / w
            val a = y * stride + x
            if ((y == 0 || !component[p - w]) && !edge(a, a + 1)) return null
            if ((x == w - 1 || !component[p + 1]) && !edge(a + 1, a + 1 + stride)) return null
            if ((y == h - 1 || !component[p + w]) && !edge(a + 1 + stride, a + stride)) return null
            if ((x == 0 || !component[p - 1]) && !edge(a + stride, a)) return null
        }
        if (next.isEmpty()) return null
        val start = next.keys.min()
        val vertices = mutableListOf<Int>()
        var p = start
        do {
            if (vertices.size >= next.size) return null
            vertices += p
            p = next[p] ?: return null
        } while (p != start)
        // A single outline cannot represent interior holes faithfully.
        if (vertices.size != next.size) return null
        val corners = vertices.indices.filter { i ->
            val a = vertices[(i + vertices.size - 1) % vertices.size]
            val b = vertices[i]
            val c = vertices[(i + 1) % vertices.size]
            b - a != c - b
        }
        if (corners.size !in 3..256) return null
        return corners.map {
            val vertex = vertices[it]
            ImagePoint((vertex % stride).toDouble(), (vertex / stride).toDouble())
        }
    }

    private fun distance(a: Int, b: Int): Int = maxOf(
        abs(((a ushr 16) and 255) - ((b ushr 16) and 255)),
        abs(((a ushr 8) and 255) - ((b ushr 8) and 255)),
        abs((a and 255) - (b and 255)),
    )
}
