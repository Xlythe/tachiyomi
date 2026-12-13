package eu.kanade.presentation.reader

import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.reader.filter.ImageBounds
import eu.kanade.tachiyomi.ui.reader.filter.ImagePoint
import eu.kanade.tachiyomi.ui.reader.filter.ReaderImageTransform
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/** CameraView's SelectionView light, timings and spring adapted to the reader's mask. */
internal class ReaderWatermarkLight {
    enum class Phase(val duration: Int) { DRAW(10_000), REVEAL(1_320), FADE(220), CLEAR(360) }

    class Motion(val phase: Phase, val points: List<ImagePoint> = emptyList(), val previous: ImageBounds? = null) {
        private val elapsed = Animatable(0f)
        val time get() = elapsed.value

        suspend fun animate() {
            elapsed.animateTo(phase.duration.toFloat(), tween(phase.duration, easing = LinearEasing))
        }
    }

    var trace by mutableStateOf(emptyList<ImagePoint>())
        private set
    var motion by mutableStateOf<Motion?>(null)
        private set
    private var glow: WatermarkGlow? = null

    fun start(point: ImagePoint) {
        trace = listOf(point)
        motion = Motion(Phase.DRAW)
    }

    fun track(points: List<ImagePoint>) { trace = points }

    fun select(
        next: ImageBounds?,
        previous: ImageBounds?,
        from: List<ImagePoint>,
        previousOutline: List<ImagePoint>?,
    ) {
        motion = if (next != null) {
            Motion(Phase.REVEAL, from)
        } else {
            previous?.let { Motion(Phase.CLEAR, previousOutline.orEmpty(), it) }
        }
        trace = emptyList()
    }

    fun cancel() {
        if (motion?.phase != Phase.DRAW) return
        motion = Motion(Phase.FADE, trace)
        trace = emptyList()
    }

    fun reset() {
        trace = emptyList()
        motion = null
    }

    @RequiresApi(31)
    fun beginGlow(density: Float): WatermarkGlow {
        val renderer = glow?.takeIf { it.density == density } ?: WatermarkGlow(density).also { glow = it }
        renderer.reset()
        return renderer
    }
}

internal fun watermarkLightPalette(primary: Color, secondary: Color): List<Color> {
    fun vivid(color: Color, turn: Float = 0f): Color {
        val hsv = FloatArray(3)
        android.graphics.Color.colorToHSV(color.toArgb(), hsv)
        hsv[0] = (hsv[0] + turn).mod(360f)
        if (hsv[1] >= 0.06f) {
            hsv[1] = hsv[1].coerceAtLeast(0.7f)
            hsv[2] = hsv[2].coerceAtLeast(0.95f)
        }
        return Color(android.graphics.Color.HSVToColor(hsv))
    }
    return listOf(vivid(primary), vivid(secondary), vivid(primary, -38f))
}

internal fun DrawScope.drawWatermarkLight(
    light: ReaderWatermarkLight,
    transform: ReaderImageTransform,
    selected: ImageBounds?,
    outline: List<ImagePoint>?,
    palette: List<Color>,
) {
    fun project(p: ImagePoint) = transform.toViewport(p).let { Offset(it.x.toFloat(), it.y.toFloat()) }
    fun rect(bounds: ImageBounds) = Rect(
        project(ImagePoint(bounds.left, bounds.top)),
        project(ImagePoint(bounds.right, bounds.bottom)),
    )

    val motion = light.motion
    val time = motion?.time ?: 1_320f
    val blur = if (Build.VERSION.SDK_INT >= 31 && drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
        light.beginGlow(density)
    } else {
        null
    }
    val drawing = motion?.phase == ReaderWatermarkLight.Phase.DRAW
    val clear = motion?.takeIf { it.phase == ReaderWatermarkLight.Phase.CLEAR }
    val reveal = motion?.takeIf { it.phase == ReaderWatermarkLight.Phase.REVEAL && time < 1_320f }
    val focused = if (drawing) null else selected ?: clear?.previous

    focused?.let { bounds ->
        val oval = rect(bounds)
        val trace = reveal?.points?.map(::project).orEmpty()
        val polygon = (if (clear != null) clear.points else outline).orEmpty().map(::project)
        val opening = reveal?.let { (time / 280f).coerceIn(0f, 1f) } ?: 1f
        val arrival = reveal?.let { (time - 280f).coerceAtLeast(0f) } ?: 1_320f
        val pull = spring(arrival / 900f)
        val dim = when {
            clear != null -> 1f - smooth(time / 360f)
            reveal != null -> 1f - (1f - (arrival / 450f).coerceIn(0f, 1f)).let { it * it * it }
            else -> 1f
        }
        val center = oval.center
        val rx = oval.width / 2f
        val ry = oval.height / 2f
        val samples = maxOf(64, polygon.size.coerceAtMost(128))
        val closedTrace = if (trace.isEmpty()) emptyList() else resample(trace + trace.first(), samples, closed = true)
        val start = trace.firstOrNull()?.let {
            atan2((it.y - center.y) / ry.coerceAtLeast(1f), (it.x - center.x) / rx.coerceAtLeast(1f))
        } ?: 0f
        val direction = if (winding(trace, center) < 0) -1 else 1
        // Older saved rules contain only bounds. New gestures always supply a contour.
        val settled = if (polygon.isEmpty()) {
            List(samples) { i ->
                val angle = start + direction * i * (2 * PI / samples)
                center + Offset(rx * cos(angle).toFloat(), ry * sin(angle).toFloat())
            }
        } else if (closedTrace.isEmpty()) {
            polygon
        } else {
            val ordered = if ((winding(polygon, center) < 0) == (direction < 0)) polygon else polygon.asReversed()
            val sampled = resample(ordered + ordered.first(), samples, closed = true)
            val first = sampled.indices.minBy { (sampled[it] - trace.first()).getDistance() }
            List(samples) { sampled[(it + first) % samples] }
        }
        val points = if (closedTrace.isEmpty()) {
            val scale = when {
                clear != null -> 1f + 0.12f * (1f - dim)
                reveal != null -> mix(1.12f, 1f, pull)
                else -> 1f
            }
            settled.map { center + (it - center) * scale }
        } else {
            List(settled.size) { i -> closedTrace[i] + (settled[i] - closedTrace[i]) * pull }
        }
        val contour = Path().apply {
            fillType = PathFillType.EvenOdd
            polygon(points)
        }
        if (dim > 0f) {
            val picture = Rect(
                project(ImagePoint(0.0, 0.0)),
                project(ImagePoint(transform.sourceWidth.toDouble(), transform.sourceHeight.toDouble())),
            )
            clipRect(picture.left, picture.top, picture.right, picture.bottom) {
                drawPath(
                    Path().apply {
                        fillType = PathFillType.EvenOdd
                        addRect(picture)
                        addPath(contour)
                    },
                    Color.Black.copy(alpha = 0.45f * dim),
                )
            }
        }
        if (reveal != null && time >= 520f) {
            val fraction = smooth((time - 520f) / 800f)
            val left = oval.left - oval.width * 0.5f + oval.width * 2f * fraction
            clipPath(contour) {
                drawRect(
                    Brush.linearGradient(
                        listOf(Color.Transparent, Color.White.copy(alpha = 0.35f), Color.Transparent),
                        start = Offset(left, oval.top),
                        end = Offset(left + oval.width * 0.45f, oval.top + oval.height * 0.45f),
                    ),
                    oval.topLeft,
                    oval.size,
                    blendMode = BlendMode.Plus,
                )
            }
        }
        val fade = if (clear == null) 1f else dim
        val glow = if (reveal == null) {
            0.6f
        } else {
            val landing = (arrival - 558f) / 170f
            0.6f + 0.4f * exp(-landing * landing)
        }
        val segments = if (opening < 1f && closedTrace.isNotEmpty()) points.dropLast(1) else points + points.first()
        strokeOfLight(
            segments,
            palette,
            flow = 0.224f * (1f - exp(-time / 320f)),
            core = mix(4f, 1.75f, smooth(arrival / 900f)),
            glow = glow,
            alpha = fade,
            trail = if (closedTrace.isEmpty()) 0f else 1f - smooth(opening),
            blur = blur,
        )
    }

    if (drawing) {
        val points = light.trace.map(::project)
        strokeOfLight(resample(points, minOf(points.size, 72)), palette, time * 0.0007f, 4f, 1f, 1f, blur, trail = 1f)
        points.lastOrNull()?.let { tip ->
            val radius = 12.8.dp.toPx()
            drawCircle(
                Brush.radialGradient(
                    listOf(Color.White, palette.first().copy(alpha = 0.5f), Color.Transparent),
                    center = tip,
                    radius = radius,
                ),
                radius,
                tip,
                blendMode = BlendMode.Plus,
            )
        }
    } else if (motion?.phase == ReaderWatermarkLight.Phase.FADE && time < 220f) {
        strokeOfLight(
            motion.points.map(::project),
            palette,
            time * 0.0007f,
            4f,
            1f,
            1f - smooth(time / 220f),
            blur,
            trail = 1f,
        )
    }
}

private fun DrawScope.strokeOfLight(
    points: List<Offset>,
    palette: List<Color>,
    flow: Float,
    core: Float,
    glow: Float,
    alpha: Float,
    blur: WatermarkGlow?,
    trail: Float = 0f,
) {
    if (points.size < 2 || alpha <= 0f) return
    val arc = FloatArray(points.size)
    for (i in 1 until points.size) arc[i] = arc[i - 1] + (points[i] - points[i - 1]).getDistance()
    val cycle = if (trail > 0f) 280.dp.toPx() else arc.last().coerceAtLeast(1f)
    val piece = Path()
    fun DrawScope.drawPieces(width: Float, opacity: Float, isCore: Boolean, additive: Boolean) {
        val step = if (isCore) 2 else 6
        for (start in 0 until points.lastIndex step step) {
            val end = minOf(points.lastIndex, start + step)
            val i = (start + end) / 2 + 1
            val phase = (arc[i] / cycle - flow).mod(1f) * palette.size
            val color = lerp(
                palette[phase.toInt() % palette.size],
                palette[(phase.toInt() + 1) % palette.size],
                smooth(phase - phase.toInt()),
            )
            // SelectionView's 18 dp onset and fading tail, in screen space even when zoomed.
            val along = (arc[(start + end) / 2] + arc[i]) * 0.5f / density
            val behind = arc.last() / density - along
            val onset = 0.15f + 0.85f * smooth(along / 18f)
            val taper = mix(1f, onset * (0.42f + 0.58f * exp(-behind / 220f)), trail)
            val light = if (isCore) 1f else mix(1f, 0.5f + 0.5f * exp(-behind / 320f), trail)
            val heat = trail * exp(-behind / 30f)
            val pigment = if (isCore) lerp(color, Color.White, 0.65f + heat * 0.35f) else color
            piece.rewind()
            piece.moveTo(points[start].x, points[start].y)
            for (point in start + 1..end) piece.lineTo(points[point].x, points[point].y)
            drawPath(
                piece,
                pigment.copy(alpha = opacity * alpha * light),
                style = Stroke((width * density * taper).coerceAtLeast(0.5f), cap = StrokeCap.Round),
                blendMode = if (additive) BlendMode.Plus else BlendMode.SrcOver,
            )
        }
    }
    val glowWidth = mix(6f, 10f, ((core - 1.75f) / 2.25f).coerceIn(0f, 1f))
    if (Build.VERSION.SDK_INT >= 31 && blur != null) {
        val pad = 60.dp.toPx()
        val bounds = Rect(
            points.minOf { it.x } - pad,
            points.minOf { it.y } - pad,
            points.maxOf { it.x } + pad,
            points.maxOf { it.y } + pad,
        ).intersect(Rect(-pad, -pad, size.width + pad, size.height + pad))
        blur.draw(this, bounds, bloom = {
            drawPieces(glowWidth * 1.8f, glow * 0.45f, isCore = false, additive = false)
        }, glow = {
            drawPieces(glowWidth, glow, isCore = false, additive = false)
        })
    } else {
        drawPieces(26f, 0.04f * glow, isCore = false, additive = true)
        drawPieces(16f, 0.08f * glow, isCore = false, additive = true)
        drawPieces(8f, 0.20f * glow, isCore = false, additive = true)
    }
    drawPieces(core, 1f, isCore = true, additive = false)
}

/** The paired tight glow and wide bloom from CameraView's LightLine. */
@RequiresApi(31)
internal class WatermarkGlow(val density: Float) {
    private val drawScope = CanvasDrawScope()
    private val paint = Paint().apply { blendMode = android.graphics.BlendMode.PLUS }
    private val nodes = Array(4) { index ->
        RenderNode("Watermark light").apply {
            val radius = (if (index % 2 == 0) 14f else 3.5f) * density
            setRenderEffect(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.DECAL))
            setUseCompositingLayer(true, paint)
        }
    }
    private var index = 0

    fun reset() { index = 0 }

    fun draw(scope: DrawScope, bounds: Rect, bloom: DrawScope.() -> Unit, glow: DrawScope.() -> Unit) {
        if (bounds.width <= 0f || bounds.height <= 0f) return
        val left = floor(bounds.left).toInt()
        val top = floor(bounds.top).toInt()
        val right = ceil(bounds.right).toInt()
        val bottom = ceil(bounds.bottom).toInt()
        for (draw in listOf(bloom, glow)) {
            val node = nodes[index++]
            node.setPosition(left, top, right, bottom)
            val canvas = node.beginRecording(right - left, bottom - top)
            canvas.translate(-left.toFloat(), -top.toFloat())
            try {
                drawScope.draw(scope, scope.layoutDirection, Canvas(canvas), scope.size, draw)
            } finally {
                node.endRecording()
            }
            scope.drawContext.canvas.nativeCanvas.drawRenderNode(node)
        }
    }
}

private fun Path.polygon(points: List<Offset>) {
    moveTo(points.first().x, points.first().y)
    for (i in 1 until points.size) lineTo(points[i].x, points[i].y)
    close()
}

private fun winding(points: List<Offset>, center: Offset): Double = points.indices.sumOf { i ->
    val a = points[i] - center
    val b = points[(i + 1) % points.size] - center
    a.x.toDouble() * b.y - b.x.toDouble() * a.y
}

private fun resample(points: List<Offset>, count: Int, closed: Boolean = false): List<Offset> {
    if (points.size < 2 || count < 2) return points
    val arc = FloatArray(points.size)
    for (i in 1 until points.size) arc[i] = arc[i - 1] + (points[i] - points[i - 1]).getDistance()
    var segment = 1
    return List(count) { i ->
        val distance = arc.last() * i / (if (closed) count else count - 1)
        while (segment < arc.lastIndex && arc[segment] < distance) segment++
        val length = (arc[segment] - arc[segment - 1]).coerceAtLeast(0.001f)
        points[segment - 1] + (points[segment] - points[segment - 1]) * ((distance - arc[segment - 1]) / length)
    }
}

private fun smooth(fraction: Float): Float {
    val x = fraction.coerceIn(0f, 1f)
    return x * x * (3f - 2f * x)
}

private fun mix(from: Float, to: Float, fraction: Float) = from + (to - from) * fraction

private fun spring(fraction: Float): Float {
    val t = fraction.coerceIn(0f, 1f)
    val damping = 0.74f
    val frequency = 5.6f
    val damped = frequency * sqrt(1f - damping * damping)
    val pull = 1f - exp(-damping * frequency * t) *
        (cos(damped * t) + damping * frequency / damped * sin(damped * t))
    return mix(pull, 1f, smooth((t - 0.75f) / 0.25f))
}
