package eu.kanade.tachiyomi.ui.reader.filter

import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Push-pull fill, adapted from CameraView's Apache-2.0 licensed NadirFill.
 * Coarser levels gather the surrounding colours. Only missing pixels are filled on the way back.
 */
internal object ReaderWatermarkFill {
    private data class Level(val width: Int, val height: Int, val pixels: IntArray, val counts: IntArray)

    fun fill(pixels: IntArray, missing: BooleanArray, width: Int, height: Int) {
        require(width > 0 && height > 0 && pixels.size == width * height && missing.size == pixels.size)
        if (missing.none { it } || missing.all { it }) return
        val levels = mutableListOf(Level(width, height, pixels, IntArray(pixels.size) { if (missing[it]) 0 else 1 }))
        while (levels.last().pixels.size > 1) {
            val fine = levels.last()
            val coarseWidth = (fine.width + 1) / 2
            val coarseHeight = (fine.height + 1) / 2
            val cellCount = coarseWidth * coarseHeight
            val coarse = Level(coarseWidth, coarseHeight, IntArray(cellCount), IntArray(cellCount))
            val channels = LongArray(4)
            for (y in 0 until coarse.height) for (x in 0 until coarse.width) {
                channels.fill(0)
                var count = 0
                for (yy in y * 2 until minOf(y * 2 + 2, fine.height)) {
                    for (xx in x * 2 until minOf(x * 2 + 2, fine.width)) {
                        val index = yy * fine.width + xx
                        val weight = fine.counts[index]
                        count += weight
                        for (channel in channels.indices) {
                            channels[channel] += ((fine.pixels[index] ushr (channel * 8)) and 255).toLong() * weight
                        }
                    }
                }
                val index = y * coarse.width + x
                if (count > 0) {
                    coarse.counts[index] = count
                    for (channel in channels.indices) {
                        coarse.pixels[index] = coarse.pixels[index] or
                            (((channels[channel] + count / 2) / count).toInt() shl (channel * 8))
                    }
                }
            }
            levels += coarse
        }
        for (level in levels.lastIndex - 1 downTo 0) {
            val fine = levels[level]
            val coarse = levels[level + 1]
            for (y in 0 until fine.height) for (x in 0 until fine.width) {
                val index = y * fine.width + x
                if (fine.counts[index] != 0) continue
                fine.pixels[index] = interpolate(coarse, x * 0.5f - 0.25f, y * 0.5f - 0.25f)
            }
        }
    }

    private fun interpolate(level: Level, x: Float, y: Float): Int {
        val xx = x.coerceIn(0f, level.width - 1f)
        val yy = y.coerceIn(0f, level.height - 1f)
        val left = floor(xx).toInt()
        val top = floor(yy).toInt()
        val right = minOf(left + 1, level.width - 1)
        val bottom = minOf(top + 1, level.height - 1)
        val tx = xx - left
        val ty = yy - top
        var pixel = 0
        for (shift in 0..24 step 8) {
            val a = (level.pixels[top * level.width + left] ushr shift) and 255
            val b = (level.pixels[top * level.width + right] ushr shift) and 255
            val c = (level.pixels[bottom * level.width + left] ushr shift) and 255
            val d = (level.pixels[bottom * level.width + right] ushr shift) and 255
            val upper = a + (b - a) * tx
            val lower = c + (d - c) * tx
            pixel = pixel or ((upper + (lower - upper) * ty).roundToInt() shl shift)
        }
        return pixel
    }
}
