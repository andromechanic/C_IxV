package com.lenscam.app

import java.util.stream.IntStream
import kotlin.math.pow

/**
 * Tone and color grade tuned toward the modern iPhone look, applied on top of
 * the vivo X200 FE's own output. vivo's default is more saturated with
 * restrained sharpening, so STANDARD tames high saturation, lifts shadows,
 * warms slightly and adds a little local crispness. This is an approximation,
 * not Apple's actual pipeline.
 */
object ImageLook {

    enum class Style(
        val label: String,
        val gamma: Double,       // <1 brightens midtones
        val contrast: Double,    // S-curve strength
        val shadowLift: Double,
        val warm: Double,        // + red / - blue
        val satLow: Double,      // saturation for muted colors
        val satHigh: Double,     // saturation for already-vivid colors
        val sharpen: Double
    ) {
        STANDARD("iPhone", 0.94, 0.14, 0.030, 0.012, 1.04, 0.92, 0.45),
        VIVID("Vivid", 0.92, 0.22, 0.020, 0.008, 1.15, 1.00, 0.55)
    }

    private fun curve(x: Double, s: Style): Double {
        var y = x.pow(s.gamma)
        y += s.contrast * y * (1 - y) * (2 * y - 1)
        y += s.shadowLift * (1 - y).pow(3.0)
        return y.coerceIn(0.0, 1.0)
    }

    private fun lut(s: Style, gain: Double) = IntArray(256) {
        (curve(it / 255.0, s) * gain * 255.0 + 0.5).toInt().coerceIn(0, 255)
    }

    fun apply(px: IntArray, w: Int, h: Int, s: Style) {
        val lr = lut(s, 1.0 + s.warm)
        val lg = lut(s, 1.0)
        val lb = lut(s, 1.0 - s.warm)
        val lo = (s.satLow * 256).toInt()
        val hi = (s.satHigh * 256).toInt()
        IntStream.range(0, h).parallel().forEach { y ->
            var i = y * w
            val end = i + w
            while (i < end) {
                val p = px[i]
                var r = lr[(p shr 16) and 255]
                var g = lg[(p shr 8) and 255]
                var b = lb[p and 255]
                val chroma = maxOf(r, g, b) - minOf(r, g, b)
                val sat = lo + (((hi - lo) * chroma) shr 8)
                val lum = (54 * r + 183 * g + 19 * b) shr 8
                r = (lum + (((r - lum) * sat) shr 8)).coerceIn(0, 255)
                g = (lum + (((g - lum) * sat) shr 8)).coerceIn(0, 255)
                b = (lum + (((b - lum) * sat) shr 8)).coerceIn(0, 255)
                px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                i++
            }
        }
        sharpen(px, w, h, s.sharpen)
    }

    /** Luma-only unsharp mask (binomial 5-tap blur) with clamped halo. */
    private fun sharpen(px: IntArray, w: Int, h: Int, amount: Double) {
        val n = w * h
        val lum = ByteArray(n)
        IntStream.range(0, h).parallel().forEach { y ->
            val row = y * w
            for (x in 0 until w) {
                val p = px[row + x]
                lum[row + x] = ((54 * ((p shr 16) and 255) + 183 * ((p shr 8) and 255) +
                    19 * (p and 255)) shr 8).toByte()
            }
        }
        val tmp = ByteArray(n)
        IntStream.range(0, h).parallel().forEach { y ->
            val row = y * w
            for (x in 0 until w) {
                val v = (lum[row + maxOf(x - 2, 0)].toInt() and 255) +
                    4 * (lum[row + maxOf(x - 1, 0)].toInt() and 255) +
                    6 * (lum[row + x].toInt() and 255) +
                    4 * (lum[row + minOf(x + 1, w - 1)].toInt() and 255) +
                    (lum[row + minOf(x + 2, w - 1)].toInt() and 255)
                tmp[row + x] = ((v + 8) shr 4).toByte()
            }
        }
        val a = (amount * 256).toInt()
        IntStream.range(0, h).parallel().forEach { y ->
            val row = y * w
            val r0 = maxOf(y - 2, 0) * w
            val r1 = maxOf(y - 1, 0) * w
            val r3 = minOf(y + 1, h - 1) * w
            val r4 = minOf(y + 2, h - 1) * w
            for (x in 0 until w) {
                val blur = ((tmp[r0 + x].toInt() and 255) + 4 * (tmp[r1 + x].toInt() and 255) +
                    6 * (tmp[row + x].toInt() and 255) + 4 * (tmp[r3 + x].toInt() and 255) +
                    (tmp[r4 + x].toInt() and 255) + 8) shr 4
                val d = ((((lum[row + x].toInt() and 255) - blur) * a) shr 8).coerceIn(-20, 20)
                if (d == 0) continue
                val p = px[row + x]
                val r = (((p shr 16) and 255) + d).coerceIn(0, 255)
                val g = (((p shr 8) and 255) + d).coerceIn(0, 255)
                val b = ((p and 255) + d).coerceIn(0, 255)
                px[row + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }
}
