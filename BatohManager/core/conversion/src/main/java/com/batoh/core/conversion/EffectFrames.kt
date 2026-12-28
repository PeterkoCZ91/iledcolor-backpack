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

/** The built-in effects; [frameCount] frames of [delayMs] form one seamless loop. */
enum class PanelEffect(val frameCount: Int, val delayMs: Int) {
    PLASMA(32, 90),
    STARS(40, 70),
    TUNNEL(24, 90),
    FIREWORKS(40, 80),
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
