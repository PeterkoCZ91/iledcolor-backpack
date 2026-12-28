package com.batoh.core.conversion

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class EffectFramesTest {
    private val sizes = listOf(64 to 64, 32 to 32, 64 to 16)

    @Test fun framesHaveThePanelSizeAndAreOpaque() {
        for (effect in PanelEffect.entries) for ((w, h) in sizes) {
            val frames = EffectFrames.frames(effect, w, h)
            for (index in 0 until effect.frameCount) {
                val frame = frames(index)
                assertEquals(w * h, frame.size)
                assertTrue(frame.all { it ushr 24 == 0xFF })
            }
        }
    }

    @Test fun animationMoves() {
        for (effect in PanelEffect.entries) for ((w, h) in sizes) {
            val frames = EffectFrames.frames(effect, w, h)
            assertFalse("$effect ${w}x$h", frames(0).contentEquals(frames(effect.frameCount / 2)))
        }
    }

    @Test fun frameAfterTheLastOneIsTheFirstOne() {
        for (effect in PanelEffect.entries) for ((w, h) in sizes) {
            val frames = EffectFrames.frames(effect, w, h)
            val first = frames(0)
            val wrapped = frames(effect.frameCount)
            // Floating point may move a channel by one level or flip a pixel on a posterisation boundary.
            val different = first.indices.count { i ->
                listOf(0, 8, 16).any { abs((first[i] shr it and 0xFF) - (wrapped[i] shr it and 0xFF)) > 1 }
            }
            assertTrue("$effect ${w}x$h: $different pixels differ", different <= first.size / 100)
        }
    }

    @Test fun generationIsDeterministic() {
        for (effect in PanelEffect.entries) {
            val a = EffectFrames.frames(effect, 64, 64)
            val b = EffectFrames.frames(effect, 64, 64)
            for (index in 0 until effect.frameCount) assertArrayEquals(a(index), b(index))
        }
    }

    @Test fun framesFitTheEncoderPalette() {
        for (effect in PanelEffect.entries) {
            val frames = EffectFrames.frames(effect, 64, 64)
            for (index in 0 until effect.frameCount) {
                val colours = frames(index).toHashSet().size
                assertTrue("$effect frame $index: $colours colours", colours <= 128)
            }
        }
    }
}
