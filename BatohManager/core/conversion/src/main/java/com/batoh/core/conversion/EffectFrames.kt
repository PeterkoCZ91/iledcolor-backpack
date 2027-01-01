package com.batoh.core.conversion

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/** Tab grouping inside the Effects gallery. */
enum class EffectCategory { ANIMATIONS, FUN }

/** The built-in effects; [frameCount] frames of [delayMs] form one seamless loop. */
enum class PanelEffect(val frameCount: Int, val delayMs: Int, val category: EffectCategory = EffectCategory.ANIMATIONS) {
    PLASMA(32, 90),
    STARS(40, 70),
    TUNNEL(24, 90),
    FIREWORKS(40, 80),
    MATRIX(32, 90),
    FIRE(32, 80),
    EQUALIZER(32, 85),
    RAINBOW(24, 90),
    EYES(36, 90, EffectCategory.FUN),
    COOL(36, 90, EffectCategory.FUN),
    HEART(24, 70, EffectCategory.FUN),
    GHOST(32, 80, EffectCategory.FUN),
}

/**
 * Pure, deterministic frame generators (ARGB, row-major) for [PanelEffect] at any panel size.
 * Colours are posterised so that a frame fits the encoder's 128-colour palette and compresses well.
 */
object EffectFrames {
    private const val TAU = 2 * PI
    private const val BLACK = 0xFF000000.toInt()

    /** A generator of the frames of [effect]; index `frameCount` shows the same picture as index 0. */
    fun frames(effect: PanelEffect, width: Int, height: Int): (index: Int) -> IntArray {
        require(TextBannerLayout.isValidPanelSide(width) && TextBannerLayout.isValidPanelSide(height)) {
            "Unsupported panel size ${width}x$height"
        }
        val count = effect.frameCount
        return when (effect) {
            PanelEffect.PLASMA -> { index -> shade(width, height) { x, y -> plasma(x, y, index.toDouble() / count) } }
            PanelEffect.TUNNEL -> { index -> shade(width, height) { x, y -> tunnel(x, y, index.toDouble() / count) } }
            PanelEffect.STARS -> stars(width, height, count)
            PanelEffect.FIREWORKS -> fireworks(width, height, count)
            PanelEffect.MATRIX -> matrix(width, height, count)
            PanelEffect.FIRE -> { index -> fire(width, height, index.toDouble() / count) }
            PanelEffect.EQUALIZER -> equalizer(width, height, count)
            PanelEffect.RAINBOW -> { index -> rainbow(width, height, index.toDouble() / count) }
            PanelEffect.EYES -> { index -> eyes(width, height, (index.toDouble() / count).mod(1.0)) }
            PanelEffect.COOL -> { index -> coolFace(width, height, (index.toDouble() / count).mod(1.0)) }
            PanelEffect.HEART -> { index -> heart(width, height, (index.toDouble() / count).mod(1.0)) }
            PanelEffect.GHOST -> { index -> ghost(width, height, (index.toDouble() / count).mod(1.0)) }
        }
    }

    /** Calls [pixel] with coordinates from the panel centre, scaled so the picture looks like it does at 64x64. */
    private inline fun shade(width: Int, height: Int, pixel: (Double, Double) -> Int): IntArray {
        val scale = 64.0 / sqrt((width * height).toDouble())
        return IntArray(width * height) { i ->
            pixel((i % width - (width - 1) / 2.0) * scale, (i / width - (height - 1) / 2.0) * scale)
        }
    }

    private fun plasma(x: Double, y: Double, t: Double): Int {
        val a = sin(x / 9 + TAU * t) + sin(y / 7 - TAU * t) +
            sin((x + y) / 11 + TAU * t) + sin(hypot(x, y) / 5 - TAU * 2 * t)
        return hsv(quantize(a / 6 + t, 32), 1.0, 1.0)
    }

    private fun tunnel(x: Double, y: Double, t: Double): Int {
        val r = hypot(x, y) + 0.1
        val ring = sin(140 / r + TAU * 3 * t)
        val spoke = sin(6 * atan2(y, x) + TAU * 2 * t)
        val value = quantize((ring * spoke).pow(2) * min(1.0, r / 14), 5)
        return hsv(quantize(r / 60 - t, 24), 1.0, value)
    }

    private fun stars(width: Int, height: Int, count: Int): (Int) -> IntArray {
        val rng = Random(11)
        // Angle, phase and hue of each star; hues stay between cyan and blue (no dim warm dots).
        val field = List(120 * (width * height) / 4096 + 20) {
            Triple(rng.nextDouble() * TAU, rng.nextDouble(), 0.48 + rng.nextInt(4) * 0.07)
        }
        val reach = max(width, height) * 0.75
        return { index ->
            val image = IntArray(width * height) { BLACK }
            for ((angle, phase, hue) in field) {
                val depth = (phase + index.toDouble() / count).mod(1.0)
                for (tail in 0 until 5) {
                    val d = max(0.0, depth - tail * 0.018).pow(2.2) * reach
                    val value = quantize((0.55 + 0.45 * depth) * (1 - tail / 7.0), 8)
                    plot(image, width, height, width / 2.0 + d * cos(angle), height / 2.0 + d * sin(angle),
                        hsv(hue, 0.4, value))
                }
            }
            image
        }
    }

    private class Burst(val x: Double, val y: Double, val start: Int, val hue: Double, val sparks: List<Pair<Double, Double>>)

    private fun fireworks(width: Int, height: Int, count: Int): (Int) -> IntArray {
        val rng = Random(7)
        val scale = sqrt((width * height).toDouble()) / 64
        // Gold, cyan, green, blue, magenta.
        val hues = doubleArrayOf(0.13, 0.5, 0.33, 0.6, 0.83)
        val order = intArrayOf(0, 2, 4, 1, 3) // left-to-right position of each burst on wide panels
        val bursts = hues.indices.map { i ->
            val x = width * (0.18 + 0.16 * order[i] + rng.nextDouble(-0.05, 0.05))
            val y = height * rng.nextDouble(0.2, 0.55)
            Burst(x, y, i * count / hues.size, hues[i],
                List(28) { rng.nextDouble() * TAU to rng.nextDouble(0.35, 1.0) })
        }
        return { index ->
            val image = IntArray(width * height) { BLACK }
            for (burst in bursts) {
                val age = (index - burst.start).mod(count)
                for ((angle, speed) in burst.sparks) {
                    for (tail in 2 downTo 0) {
                        val a = age - tail * 0.8
                        if (a < 0 || a >= 18) continue
                        val d = speed * 22 * scale * (1 - exp(-a / 7))
                        plot(image, width, height, burst.x + d * cos(angle),
                            burst.y + d * sin(angle) + 0.028 * scale * a * a,
                            hsv(burst.hue, if (a < 4) 0.25 else 0.85, 1.0 - tail * 0.18))
                    }
                }
            }
            image
        }
    }

    private fun matrix(width: Int, height: Int, count: Int): (Int) -> IntArray {
        val rng = Random(23)
        val colWidth = if (width >= 48) 2 else 1
        val cols = (width + colWidth - 1) / colWidth
        // Phase, speed multiplier (integer so t=1 wraps cleanly), and tail length per column.
        val drops = List(cols) {
            Triple(rng.nextDouble(), if (rng.nextBoolean()) 1 else 2, rng.nextInt(5, 11))
        }
        return { index ->
            val image = IntArray(width * height) { BLACK }
            val t = index.toDouble() / count
            for (c in 0 until cols) {
                val (phase, speed, tail) = drops[c]
                val span = height + tail
                val head = (((phase + speed * t) % 1.0) * span).toInt()
                val x0 = c * colWidth
                for (step in 0 until tail) {
                    val y = (head - step).mod(span) - tail
                    if (y !in 0 until height) continue
                    val colour = if (step == 0) 0xFFCCFFCC.toInt()
                    else hsv(0.35, 0.95, quantize(1.0 - step.toDouble() / tail, 6))
                    for (dx in 0 until colWidth) {
                        val x = x0 + dx
                        if (x < width) image[y * width + x] = colour
                    }
                }
            }
            image
        }
    }

    private fun fire(width: Int, height: Int, t: Double): IntArray {
        val scale = 64.0 / sqrt((width * height).toDouble())
        return IntArray(width * height) { i ->
            val x = (i % width).toDouble() * scale
            val y = (i / width).toDouble()
            // 0 at the top, 1 at the bottom base of the flame.
            val base = (y / max(1, height - 1)).coerceIn(0.0, 1.0)
            val wave = 0.5 + 0.5 * (
                sin(x / 6.0 + TAU * t) * 0.5 +
                    sin(x / 3.5 - TAU * 2 * t + y * scale / 7.0) * 0.3 +
                    sin((x + y * scale) / 9.0 + TAU * t) * 0.2
                )
            val heat = quantize((base * base * 1.15 - (1.0 - wave) * (1.0 - base) * 0.85).coerceIn(0.0, 1.0), 10)
            firePalette(heat)
        }
    }

    private fun firePalette(heat: Double): Int = when {
        heat <= 0.1 -> BLACK
        heat < 0.4 -> hsv(0.02, 1.0, quantize((heat - 0.1) / 0.3, 4))
        heat < 0.75 -> hsv(0.02 + (heat - 0.4) * 0.28, 1.0, 1.0)
        else -> hsv(0.12, (1.0 - (heat - 0.75) / 0.25).coerceIn(0.2, 1.0), 1.0)
    }

    private fun equalizer(width: Int, height: Int, count: Int): (Int) -> IntArray {
        val bars = when {
            width >= 64 -> 12
            width >= 32 -> 8
            else -> 6
        }
        val slotW = max(1, width / bars)
        val barW = max(1, slotW - 1)
        val startX = (width - bars * slotW + 1) / 2
        return { index ->
            val image = IntArray(width * height) { BLACK }
            val t = index.toDouble() / count
            for (b in 0 until bars) {
                val p1 = b * 0.65
                val p2 = b * 1.1
                val level = (0.5 + 0.32 * sin(TAU * t + p1) + 0.18 * sin(TAU * 2 * t - p2)).coerceIn(0.12, 1.0)
                val barH = max(1, (level * height).roundToInt())
                val x0 = startX + b * slotW
                for (row in 0 until barH) {
                    val y = height - 1 - row
                    if (y !in 0 until height) continue
                    val frac = row.toDouble() / max(1, height - 1)
                    // Green -> yellow -> red like a hardware VU meter; cap pixel is bright white.
                    val colour = if (row == barH - 1 && barH > 2) 0xFFFFFFFF.toInt()
                    else hsv(quantize(0.36 * (1.0 - frac), 6), 1.0, 1.0)
                    for (dx in 0 until barW) {
                        val x = x0 + dx
                        if (x in 0 until width) image[y * width + x] = colour
                    }
                }
            }
            image
        }
    }

    private fun rainbow(width: Int, height: Int, t: Double): IntArray {
        val scale = 64.0 / sqrt((width * height).toDouble())
        return IntArray(width * height) { i ->
            val x = (i % width).toDouble() * scale
            val y = (i / width).toDouble() * scale
            // Small offset keeps integer (x + y) away from exact 1/24 posterisation boundaries.
            val hue = quantize(((x + y + 0.37) / 96.0 - t).mod(1.0), 24)
            hsv(hue, 1.0, 1.0)
        }
    }

    private fun eyes(width: Int, height: Int, t: Double): IntArray {
        val image = IntArray(width * height) { BLACK }
        // Preserve aspect ratio; eyes sit side-by-side around the panel centre.
        val unit = min(width / 20.0, height / 12.0)
        val cx = width / 2.0
        val cy = height / 2.0
        val eyeOffsetX = 4.6 * unit
        val rx = 3.6 * unit
        val baseRy = 4.4 * unit
        val pupilDx = when {
            t < 0.22 -> 0.0
            t < 0.42 -> -1.4 * unit
            t < 0.52 -> 0.0
            t < 0.72 -> 1.4 * unit
            else -> 0.0
        }
        val openness = when {
            t in 0.42..0.52 -> (kotlin.math.abs(t - 0.47) / 0.05).coerceIn(0.08, 1.0)
            t in 0.85..0.95 -> (kotlin.math.abs(t - 0.90) / 0.05).coerceIn(0.08, 1.0)
            else -> 1.0
        }
        val ry = max(1.0, baseRy * openness)
        val sclera = 0xFFEAF6FF.toInt()
        val iris = 0xFF00B8FF.toInt()
        val pupil = 0xFF041424.toInt()
        val glint = 0xFFFFFFFF.toInt()
        for (side in listOf(-1.0, 1.0)) {
            val ex = cx + side * eyeOffsetX
            fillEllipse(image, width, height, ex, cy, rx, ry, sclera)
            if (openness > 0.3) {
                val px = ex + pupilDx
                fillEllipse(image, width, height, px, cy, 1.9 * unit, min(ry * 0.8, 2.2 * unit), iris)
                fillEllipse(image, width, height, px, cy, 1.0 * unit, min(ry * 0.6, 1.2 * unit), pupil)
                fillEllipse(image, width, height, px - 0.6 * unit, cy - 0.7 * unit, 0.45 * unit, min(ry * 0.35, 0.45 * unit), glint)
            }
        }
        return image
    }

    private fun coolFace(width: Int, height: Int, t: Double): IntArray {
        val image = IntArray(width * height) { BLACK }
        val unit = min(width, height) / 16.0
        val cx = width / 2.0
        val cy = height / 2.0
        val yellow = 0xFFFFD400.toInt()
        val rim = 0xFFFF9800.toInt()
        val dark = 0xFF141418.toInt()
        val frame = 0xFF282834.toInt()
        val white = 0xFFFFFFFF.toInt()

        fillEllipse(image, width, height, cx, cy, 6.8 * unit, 6.8 * unit, rim)
        fillEllipse(image, width, height, cx, cy, 6.1 * unit, 6.1 * unit, yellow)

        // Cheerful smile below the eyes.
        for (px in 0 until width) for (py in 0 until height) {
            val nx = (px + 0.5 - cx) / unit
            val ny = (py + 0.5 - cy) / unit
            if (ny > 1.2 && ny < 4.2 && nx in -3.4..3.4) {
                val dist = hypot(nx, ny - 0.8)
                if (dist in 2.2..3.25) image[py * width + px] = dark
            }
        }

        // Glasses slide down from above, glint, then slide back up for a seamless loop.
        val glassY = when {
            t < 0.08 -> -7.5
            t < 0.32 -> -7.5 + (t - 0.08) / 0.24 * 6.3
            t < 0.78 -> -1.2
            t < 0.96 -> -1.2 - (t - 0.78) / 0.18 * 6.3
            else -> -7.5
        }
        // Subtle eyes peeking when glasses are still up.
        if (glassY < -3.0) {
            for (side in listOf(-2.4, 2.4)) {
                fillEllipse(image, width, height, cx + side * unit, cy - 1.5 * unit, 0.8 * unit, 1.1 * unit, dark)
            }
        }
        val gy = cy + glassY * unit
        // Bridge + arms + lenses.
        fillRect(image, width, height, cx - 5.8 * unit, gy - 1.1 * unit, cx + 5.8 * unit, gy - 0.2 * unit, frame)
        for (side in listOf(-3.1, 3.1)) {
            val lx = cx + side * unit
            fillRect(image, width, height, lx - 2.3 * unit, gy - 0.8 * unit, lx + 2.3 * unit, gy + 1.5 * unit, frame)
            fillRect(image, width, height, lx - 1.9 * unit, gy - 0.4 * unit, lx + 1.9 * unit, gy + 1.1 * unit, dark)
            // White glint sweeping across the lenses.
            if (t in 0.40..0.66) {
                val glintX = lx - 2.0 * unit + (t - 0.40) / 0.26 * 4.0 * unit
                fillRect(image, width, height, glintX - 0.35 * unit, gy - 0.3 * unit, glintX + 0.35 * unit, gy + 1.0 * unit, white)
            }
        }
        return image
    }

    private fun heart(width: Int, height: Int, t: Double): IntArray {
        val image = IntArray(width * height) { BLACK }
        // Classic double-beat ("lub-dub") pulse centred around the middle of the loop.
        val bump1 = exp(-((t - 0.34) / 0.075).pow(2)) * 0.18
        val bump2 = exp(-((t - 0.52) / 0.065).pow(2)) * 0.13
        val pulse = 0.86 + bump1 + bump2
        val scale = min(width, height) * 0.40 * pulse
        val cx = width / 2.0
        val cy = height * 0.54
        val bright = 0xFFFF1E4B.toInt()
        val deep = 0xFFB00028.toInt()
        val shine = 0xFFFF9FB5.toInt()

        for (py in 0 until height) for (px in 0 until width) {
            val nx = (px + 0.5 - cx) / scale
            val ny = -(py + 0.5 - cy) / scale
            val eq = (nx * nx + ny * ny - 1.0).pow(3) - nx * nx * ny * ny * ny
            if (eq <= 0.0) {
                val colour = when {
                    eq > -0.14 -> deep
                    nx in -0.78..-0.28 && ny in 0.25..0.72 -> shine
                    else -> bright
                }
                image[py * width + px] = colour
            }
        }
        return image
    }

    private fun ghost(width: Int, height: Int, t: Double): IntArray {
        val image = IntArray(width * height) { BLACK }
        val unit = min(width, height) / 16.0
        val cx = width / 2.0
        val bob = sin(TAU * t) * 1.1 * unit
        val cy = height / 2.0 + bob
        val bodyHue = quantize(0.5 + t, 8)
        val body = hsv(bodyHue, 0.85, 1.0)
        val rim = hsv(bodyHue, 0.95, 0.65)
        val sclera = 0xFFFFFFFF.toInt()
        val pupil = 0xFF101028.toInt()
        val lookX = sin(TAU * t) * 0.75 * unit

        for (py in 0 until height) for (px in 0 until width) {
            val nx = (px + 0.5 - cx) / unit
            val ny = (py + 0.5 - cy) / unit
            val inHead = ny <= -0.5 && hypot(nx, ny + 0.5) <= 5.0
            val wave = sin((nx + 5.0) * 0.95 + TAU * 2 * t) * 0.65
            val inBody = ny > -0.5 && ny <= 4.8 + wave && nx in -5.0..5.0
            if (inHead || inBody) {
                val edge = (inHead && hypot(nx, ny + 0.5) > 4.2) ||
                    (inBody && (kotlin.math.abs(nx) > 4.2 || ny > 4.1 + wave))
                image[py * width + px] = if (edge) rim else body
            }
        }
        for (side in listOf(-2.0, 2.0)) {
            val ex = cx + side * unit
            val ey = cy - 1.1 * unit
            fillEllipse(image, width, height, ex, ey, 1.35 * unit, 1.65 * unit, sclera)
            fillEllipse(image, width, height, ex + lookX, ey, 0.7 * unit, 0.85 * unit, pupil)
        }
        return image
    }

    private fun fillRect(image: IntArray, width: Int, height: Int, x0: Double, y0: Double, x1: Double, y1: Double, colour: Int) {
        val left = max(0, floor(x0).toInt())
        val right = min(width - 1, floor(x1).toInt())
        val top = max(0, floor(y0).toInt())
        val bottom = min(height - 1, floor(y1).toInt())
        for (y in top..bottom) for (x in left..right) image[y * width + x] = colour
    }

    private fun fillEllipse(image: IntArray, width: Int, height: Int, cx: Double, cy: Double, rx: Double, ry: Double, colour: Int) {
        if (rx <= 0.0 || ry <= 0.0) return
        val left = max(0, floor(cx - rx).toInt())
        val right = min(width - 1, floor(cx + rx).toInt())
        val top = max(0, floor(cy - ry).toInt())
        val bottom = min(height - 1, floor(cy + ry).toInt())
        for (y in top..bottom) for (x in left..right) {
            val dx = (x + 0.5 - cx) / rx
            val dy = (y + 0.5 - cy) / ry
            if (dx * dx + dy * dy <= 1.0) image[y * width + x] = colour
        }
    }

    /** Sets a pixel if it is inside the picture; where sparks or stars overlap the brighter one wins. */
    private fun plot(image: IntArray, width: Int, height: Int, x: Double, y: Double, colour: Int) {
        val px = floor(x).toInt()
        val py = floor(y).toInt()
        if (px !in 0 until width || py !in 0 until height) return
        val i = py * width + px
        if (brightness(colour) > brightness(image[i])) image[i] = colour
    }

    private fun brightness(c: Int) = (c shr 16 and 0xff) + (c shr 8 and 0xff) + (c and 0xff)

    private fun quantize(value: Double, steps: Int) = (value * steps).roundToInt().toDouble() / steps

    private fun hsv(hue: Double, saturation: Double, value: Double): Int {
        val h = hue.mod(1.0) * 6
        val sector = h.toInt() % 6
        val f = h - floor(h)
        val v = (value.coerceIn(0.0, 1.0) * 255).roundToInt()
        val p = (v * (1 - saturation)).roundToInt()
        val q = (v * (1 - saturation * f)).roundToInt()
        val t = (v * (1 - saturation * (1 - f))).roundToInt()
        val (r, g, b) = when (sector) {
            0 -> Triple(v, t, p)
            1 -> Triple(q, v, p)
            2 -> Triple(p, v, t)
            3 -> Triple(p, q, v)
            4 -> Triple(t, p, v)
            else -> Triple(v, p, q)
        }
        return BLACK or (r shl 16) or (g shl 8) or b
    }
}
