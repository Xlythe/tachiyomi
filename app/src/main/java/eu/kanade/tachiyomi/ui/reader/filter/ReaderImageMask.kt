package eu.kanade.tachiyomi.ui.reader.filter

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Decode strips so hashing a long banner does not require a full-page bitmap. */
internal class ReaderImageMask(
    private val bytes: ByteArray,
    private val fullDecodePixelLimit: Int = 4_000_000,
) : Closeable {
    // Lossy WebP region boundaries affect decoded pixels. Only lossless PNG requests may
    // share a larger decoded region; preserve the original strip boundaries for other formats.
    private val cachePixelLimit = if (
        bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(
            byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a),
        )
    ) {
        fullDecodePixelLimit
    } else {
        0
    }
    private val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, it)
    }
    val width = bounds.outWidth
    val height = bounds.outHeight
    val isPng get() = bounds.outMimeType == "image/png"

    init { require(width > 0 && height > 0) { "Unsupported image" } }

    @Suppress("DEPRECATION")
    private val decoder = runCatching { BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false) }.getOrNull()
    internal val canDecodeRegions get() = decoder != null
    private var fallback: Bitmap? = null
    private var cachedRegion: Bitmap? = null
    private var cachedRegionTop = 0

    private fun strips(top: Int, bottom: Int, action: (Bitmap, Int) -> Unit) {
        if (top >= bottom) return
        // Region decoding can restart image decompression for every strip/probe. Reuse one
        // bounded bitmap for small images; large pages retain the existing strip-only path.
        if (fallback == null && width.toLong() * height <= cachePixelLimit) {
            fallback = decoder?.decodeRegion(Rect(0, 0, width, height), BitmapFactory.Options())
                ?: BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: error("Cannot decode image")
        }
        val cached = cachedRegion
        if (
            fallback == null && decoder != null && bottom - top >= 64 &&
            width.toLong() * (bottom - top) <= cachePixelLimit &&
            (cached == null || top < cachedRegionTop || bottom > cachedRegionTop + cached.height)
        ) {
            cached?.recycle()
            cachedRegion = null
            cachedRegion = decoder.decodeRegion(Rect(0, top, width, bottom), BitmapFactory.Options())
                ?: error("Cannot decode image region")
            cachedRegionTop = top
        }
        for (row in top until bottom step 64) {
            val count = minOf(64, bottom - row)
            val full = fallback
            val region = cachedRegion
            val bitmap = if (full != null) {
                Bitmap.createBitmap(full, 0, row, width, count)
            } else if (region != null && row >= cachedRegionTop && row + count <= cachedRegionTop + region.height) {
                Bitmap.createBitmap(region, 0, row - cachedRegionTop, width, count)
            } else if (decoder != null) {
                decoder.decodeRegion(Rect(0, row, width, row + count), BitmapFactory.Options())
                    ?: error("Cannot decode image region")
            } else {
                val full = fallback ?: (
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        ?: error("Cannot decode image")
                    ).also { fallback = it }
                Bitmap.createBitmap(full, 0, row, width, count)
            }
            try { action(bitmap, row) } finally {
                if (bitmap !== fallback && bitmap !== cachedRegion) bitmap.recycle()
            }
        }
    }

    fun hashBand(top: Int, bottom: Int): String {
        require(top >= 0 && top < bottom && bottom <= height)
        val digest = MessageDigest.getInstance("SHA-256")
        strips(top, bottom) { bitmap, _ ->
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            val packed = ByteBuffer.allocate(pixels.size * 4)
            packed.asIntBuffer().put(pixels)
            digest.update(packed.array())
        }
        return digest.digest().toHexString()
    }

    /** Prefer a detailed row over blank margins for the cheap exact-match prefilter. */
    fun probeOffset(top: Int, bottom: Int): Int {
        var bestOffset = 0
        var bestScore = -1L
        for (offset in (0 until 16).map { (bottom - top - 1) * it / 15 }.distinct()) {
            strips(top + offset, top + offset + 1) { bitmap, _ ->
                val pixels = IntArray(width)
                bitmap.getPixels(pixels, 0, width, 0, 0, width, 1)
                var score = 0L
                for (x in 1 until width) score += Integer.bitCount(pixels[x] xor pixels[x - 1])
                if (score > bestScore) {
                    bestScore = score
                    bestOffset = offset
                }
            }
        }
        return bestOffset
    }

    fun signature(top: Int = 0, bottom: Int = height): ReaderImageSignature {
        val rows = ReaderImageSignature.rowsFor(width, bottom - top)
        // Pool subpixel samples before comparison so encoder and page-split rounding is less
        // likely to move a line of text into a different signature cell.
        val factor = if (rows <= 1024) 4 else 2
        val sampled = Bitmap.createBitmap(48 * factor, rows * factor, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        var half: Bitmap? = null
        var small: Bitmap? = null
        try {
            val canvas = Canvas(sampled)
            canvas.scale(sampled.width.toFloat() / width, sampled.height.toFloat() / (bottom - top))
            strips(top, bottom) { bitmap, row -> canvas.drawBitmap(bitmap, 0f, (row - top).toFloat(), paint) }
            val intermediate = if (factor == 4) {
                Bitmap.createScaledBitmap(sampled, 96, rows * 2, true).also { half = it }
            } else {
                sampled
            }
            val signature = Bitmap.createScaledBitmap(intermediate, 48, rows, true).also { small = it }
            val pixels = IntArray(48 * rows)
            signature.getPixels(pixels, 0, 48, 0, 0, 48, rows)
            return ReaderImageSignature(pixels)
        } finally {
            small?.recycle()
            half?.recycle()
            sampled.recycle()
        }
    }

    /** Only bounded thin edge regions use this resolution; the legacy48 signature is unchanged. */
    fun detailedSignature(top: Int, bottom: Int, normalizedRows: Int? = null): ReaderImageSignature? {
        require(top >= 0 && top < bottom && bottom <= height)
        val rows = normalizedRows ?: ((bottom - top) * 192f / width).roundToInt()
        if (rows !in 12..48 || width.toLong() * (bottom - top) > 2_000_000) return null
        if (decoder == null && width.toLong() * height > 2_000_000) return null
        val band = if (decoder != null) {
            requireNotNull(decoder.decodeRegion(Rect(0, top, width, bottom), BitmapFactory.Options()))
        } else {
            val full =
                fallback ?: requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)).also {
                    fallback = it
                }
            Bitmap.createBitmap(full, 0, top, width, bottom - top)
        }
        var scaled: Bitmap? = null
        try {
            val small = Bitmap.createScaledBitmap(band, 192, rows, true).also { scaled = it }
            val pixels = IntArray(192 * rows)
            small.getPixels(pixels, 0, 192, 0, 0, 192, rows)
            return ReaderImageSignature(pixels, 192)
        } finally {
            if (scaled !== band) scaled?.recycle()
            if (band !== fallback) band.recycle()
        }
    }

    fun contrastEdges(): List<Float> {
        if (height > 100_000) return emptyList()
        val columns = minOf(width, 64)
        val pixels = IntArray(columns * height)
        strips(0, height) { bitmap, row ->
            for (y in 0 until bitmap.height) for (x in 0 until columns) {
                pixels[(row + y) * columns + x] = bitmap.getPixel(x * width / columns, y)
            }
        }
        return ReaderImageSignature.contrastEdges(pixels, columns).map { it.toFloat() / height }
    }

    fun render(top: Int, bottom: Int): ByteArray = render(listOf(top until bottom))

    fun render(removals: List<IntRange>): ByteArray {
        require(width.toLong() * height <= 40_000_000) { "Image too large to filter safely" }
        val bands = ReaderImageSignature.merge(removals)
        require(bands.all { it.first >= 0 && it.first <= it.last && it.last < height })
        val retained = height - bands.sumOf { it.last - it.first + 1 }
        val result = Bitmap.createBitmap(width, retained.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(result)
            var start = 0
            var removed = 0
            for (band in bands + listOf(height until height)) {
                strips(
                    start,
                    band.first,
                ) { bitmap, row -> canvas.drawBitmap(bitmap, 0f, (row - removed).toFloat(), null) }
                removed += band.last - band.first + 1
                start = band.last + 1
            }
            return ByteArrayOutputStream().use {
                check(result.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally {
            result.recycle()
        }
    }

    fun creditOutline(): List<ImagePoint>? {
        if (width !in 600..1000 || height !in 32..3200) return null
        val options = BitmapFactory.Options().apply { inSampleSize = 2 }
        val sample = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        try {
            val pixels = IntArray(sample.width * sample.height)
            sample.getPixels(pixels, 0, sample.width, 0, 0, sample.width, sample.height)
            return ReaderCreditMark.find(pixels, sample.width, sample.height)?.map {
                ImagePoint(it.x.coerceAtMost(width.toDouble()), it.y.coerceAtMost(height.toDouble()))
            }
        } finally {
            sample.recycle()
        }
    }

    fun snapWatermark(area: Rect, outline: List<ImagePoint>): List<ImagePoint>? {
        creditOutline()?.let { mark ->
            val box = watermarkBounds(mark)
            val overlap = Rect(box.left.toInt(), box.top.toInt(), box.right.toInt(), box.bottom.toInt())
            if (overlap.intersect(area)) {
                val mask = watermarkPolygon(
                    overlap.width(), overlap.height(),
                    outline.map { ImagePoint(it.x - overlap.left, it.y - overlap.top) },
                )
                val covered = mask.count { it }
                val markArea = (box.right - box.left) * (box.bottom - box.top)
                val selectionArea = area.width() * area.height()
                if (covered >= markArea * 0.55 ||
                    covered >= markArea * 0.2 && covered >= selectionArea * 0.08
                ) return mark
            }
        }
        val regional = decoder ?: return null
        val margin = (minOf(area.width(), area.height()) / 7).coerceIn(2, 36)
        val patch = Rect(
            (area.left - margin).coerceAtLeast(0),
            (area.top - margin).coerceAtLeast(0),
            (area.right + margin).coerceAtMost(width),
            (area.bottom + margin).coerceAtMost(height),
        )
        val options = BitmapFactory.Options().apply {
            inSampleSize = 1
            while (maxOf(patch.width(), patch.height()) / inSampleSize > 160) inSampleSize *= 2
        }
        val sample = regional.decodeRegion(patch, options) ?: return null
        try {
            val pixels = IntArray(sample.width * sample.height)
            sample.getPixels(pixels, 0, sample.width, 0, 0, sample.width, sample.height)
            val sx = patch.width().toDouble() / sample.width
            val sy = patch.height().toDouble() / sample.height
            val lasso = outline.map { ImagePoint((it.x - patch.left) / sx, (it.y - patch.top) / sy) }
            fun detect(loop: List<ImagePoint>) = ReaderWatermarkSnap.find(
                pixels, sample.width, sample.height, loop,
                atLeftEdge = patch.left == 0,
                atRightEdge = patch.right == width,
            )
            // A tight circle can intersect the lettering. Retry with a little background
            // on the same decoded patch, keeping the original trace as the manual fallback.
            val snapped = detect(lasso) ?: run {
                val cx = (area.exactCenterX() - patch.left) / sx
                val cy = (area.exactCenterY() - patch.top) / sy
                detect(lasso.map { ImagePoint(cx + (it.x - cx) * 1.18, cy + (it.y - cy) * 1.18) })
            }
            return snapped?.map { ImagePoint(it.x * sx + patch.left, it.y * sy + patch.top) }
        } finally {
            sample.recycle()
        }
    }

    /** Reconstruct the selected pixels using the surrounding image. */
    fun renderWatermark(area: Rect, legacy: Boolean = false, outline: List<ImagePoint>? = null): ByteArray {
        require(width.toLong() * height <= 40_000_000) { "Image too large to filter safely" }
        val inset = if (outline == null) 1 else 0
        require(area.left >= inset && area.top >= 0 && area.right <= width - inset && area.bottom <= height)
        require(area.width() > 1 && area.height() > 1 && area.width().toLong() * area.height() <= 1_000_000)
        require(
            outline == null || !legacy && outline.size in 3..256 && outline.all {
                it.x in (area.left - 0.5)..(area.right + 0.5) && it.y in (area.top - 0.5)..(area.bottom + 0.5)
            },
        )
        // Decode once. Independent WebP region decodes can change pixels outside the selection.
        val options = BitmapFactory.Options().apply {
            inMutable = true
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val result = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
        try {
            val margin = (minOf(area.width(), area.height()) / 8).coerceIn(2, 32)
            val patch = Rect(
                (area.left - margin).coerceAtLeast(0),
                (area.top - margin).coerceAtLeast(0),
                (area.right + margin).coerceAtMost(width),
                (area.bottom + margin).coerceAtMost(height),
            )
            val pixels = IntArray(patch.width() * patch.height())
            result.getPixels(pixels, 0, patch.width(), patch.left, patch.top, patch.width(), patch.height())
            val missing = BooleanArray(pixels.size)
            val cx = (area.left + area.right - 1) / 2f
            val cy = (area.top + area.bottom - 1) / 2f
            val rx = area.width() / 2f
            val ry = area.height() / 2f
            val starts = IntArray(area.height())
            val ends = IntArray(area.height())
            val polygon = outline?.let { points ->
                watermarkPolygon(
                    area.width(),
                    area.height(),
                    points.map { ImagePoint(it.x - area.left, it.y - area.top) },
                )
            }
            for (y in area.top until area.bottom) {
                val row = (y - patch.top) * patch.width()
                if (polygon != null) {
                    val start = (y - area.top) * area.width()
                    polygon.copyInto(missing, row + area.left - patch.left, start, start + area.width())
                    continue
                }
                val dy = (y - cy) / ry
                val span = rx * sqrt((1f - dy * dy).coerceAtLeast(0f))
                val first = ceil(cx - span).toInt().coerceAtLeast(area.left) - patch.left
                val last = floor(cx + span).toInt().coerceAtMost(area.right - 1) - patch.left
                starts[y - area.top] = first
                ends[y - area.top] = last
                if (first <= last) missing.fill(true, row + first, row + last + 1)
            }
            if (!legacy) ReaderWatermarkFill.fill(pixels, missing, patch.width(), patch.height())
            for (y in area.top until area.bottom) {
                val row = (y - patch.top) * patch.width()
                if (polygon != null) {
                    val end = area.right - patch.left
                    var x = area.left - patch.left
                    while (x < end) {
                        if (!missing[row + x]) {
                            x++
                            continue
                        }
                        val start = x
                        while (x < end && missing[row + x]) x++
                        result.setPixels(pixels, row + start, patch.width(), patch.left + start, y, x - start, 1)
                    }
                    continue
                }
                val first = starts[y - area.top]
                val last = ends[y - area.top]
                if (first > last) continue
                if (legacy) {
                    val a = pixels[row + first - 1]
                    val b = pixels[row + last + 1]
                    for (x in first..last) {
                        val t = (x - first + 1f) / (last - first + 2f)
                        var colour = 0
                        for (shift in 0..24 step 8) {
                            val value = ((a ushr shift) and 255) * (1 - t) + ((b ushr shift) and 255) * t
                            colour = colour or (value.roundToInt() shl shift)
                        }
                        pixels[row + x] = colour
                    }
                }
                result.setPixels(pixels, row + first, patch.width(), patch.left + first, y, last - first + 1, 1)
            }
            return ByteArrayOutputStream().use {
                check(result.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally { result.recycle() }
    }

    override fun close() {
        decoder?.recycle()
        fallback?.recycle()
        cachedRegion?.recycle()
    }
}
