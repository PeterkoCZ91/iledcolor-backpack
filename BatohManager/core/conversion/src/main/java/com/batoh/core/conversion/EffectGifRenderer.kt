package com.batoh.core.conversion

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream

/** Encodes a [PanelEffect] as a looping GIF at the panel's own size. CPU heavy: call off the main thread. */
object EffectGifRenderer {
    fun render(effect: PanelEffect, width: Int, height: Int, checkCancellation: () -> Unit = {}): ByteArray {
        val frames = EffectFrames.frames(effect, width, height)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val output = ByteArrayOutputStream()
        try {
            val encoder = GifEncoder().apply {
                setSize(width, height)
                setRepeat(0)
                setDelay(effect.delayMs)
                // Every pixel counts: the few bright sparks must not be lost among the black ones.
                setQuality(1)
            }
            check(encoder.start(output)) { "GIF encoder failed to start" }
            for (index in 0 until effect.frameCount) {
                checkCancellation()
                bitmap.setPixels(frames(index), 0, width, 0, 0, width, height)
                check(encoder.addFrame(bitmap)) { "GIF effect frame failed" }
            }
            check(encoder.finish()) { "GIF encoder failed to finish" }
        } finally {
            bitmap.recycle()
        }
        return output.toByteArray()
    }
}
