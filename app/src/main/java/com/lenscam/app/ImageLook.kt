package com.lenscam.app

import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.pow

/**
 * Tone and color grade aimed at the modern iPhone character: natural skin tones,
 * balanced exposure with protected highlights, realistic (lifted but not flat)
 * shadows, light noise cleanup before sharpening, and restrained crispness.
 * It is applied on top of the vivo X200 FE's own output, which runs more
 * saturated with restrained sharpening. This approximates the look; it is not
 * Apple's actual pipeline.
 */
object ImageLook {

    enum class Style(
        val label: String,
        val gamma: Double,         // <1 brightens midtones
        val contrast: Double,      // S-curve strength
        val shadowLift: Double,
        val highlightRoll: Double, // protects bright areas from clipping
        val warm: Double,          // + red / - blue
        val satLow: Double,        // saturation for muted colors
        val satHigh: Double,       // saturation for already-vivid colors
        val skinSat: Double,       // saturation applied to skin-like colors
        val denoise: Double,       // 0..1 flat-area noise cleanup
        val sharpen: Double
    ) {
        STANDARD("iPhone", 0.96, 0.13, 0.026, 0.25, 0.010, 1.03, 0.92, 0.98, 0.55, 0.35),
        VIVID("Vivid", 0.93, 0.22, 0.020, 0.15, 0.008, 1.15, 1.00, 1.05, 0.40, 0.50)
    }

    private fun curve(x: Double, s: Style): Double {
        var y = x.pow(s.gamma)
        y += s.contrast * y * (1 - y) * (2 * y - 1)
        y += s.shadowLift * (1 - y).pow(3.0)
        if (y > 0.75) {                                   // highlight shoulder, ends stay put
            val t = (y - 0.75) / 0.25
            y -= s.highlightRoll * t * t * (1 - t)
        }
        return y.coerceIn(0.0, 1.0)
    }

    private fun lut(s: Style, gain: Double) = IntArray(256) {
        (curve(it / 255.0, s) * gain * 255.0 + 0.5).toInt().coerceIn(0, 255)
    }

    fun apply(px: IntArray, w: Int, h: Int, s: Style) {
        denoise(px, w, h, s.denoise)

        val lr = lut(s, 1.0 + s.warm)
        val lg = lut(s, 1.0)
        val lb = lut(s, 1.0 - s.warm)
        val lo = (s.satLow * 256).toInt()
        val hi = (s.satHigh * 256).toInt()
        val skin = (s.skinSat * 256).toInt()
        IntStream.range(0, h).parallel().forEach { y ->
            var i = y * w
            val end = i + w
            while (i < end) {
                val p = px[i]
                var r = lr[(p shr 16) and 255]
                var g = lg[(p shr 8) and 255]
                var b = lb[p and 255]
                val chroma = maxOf(r, g, b) - minOf(r, g, b)
                var sat = lo + (((hi - lo) * chroma) shr 8)

                // Skin protection: orange-ish hues (r > g >= b, hue ~10-35 deg), mid chroma
                if (r > g && g >= b && chroma in 18..140) {
                    val t = ((g - b) shl 8) / (r - b)          // 0..256 ~ hue/60deg
                    val wgt = (minOf(t - 40, 150 - t) * 256 / 24).coerceIn(0, 256)
                    if (wgt > 0) sat = (sat * (256 - wgt) + skin * wgt) shr 8
                }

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

    /**
     * Edge-preserving noise cleanup: blend each pixel toward its 3x3 average only
     * where the local luma difference is small (flat areas, skies, walls).
     */
    private fun denoise(px: IntArray, w: Int, h: Int, strength: Double) {
        if (strength <= 0.0 || w < 3 || h < 3) return
        val src = px.copyOf()
        val st = (strength * 256).toInt()
        val thresh = 22
        IntStream.range(1, h - 1).parallel().forEach { y ->
            val row = y * w
            for (x in 1 until w - 1) {
                var sr = 0; var sg = 0; var sb = 0
                var k = row + x - w - 1
                for (dy in 0..2) {
                    for (dx in 0..2) {
                        val q = src[k + dx]
                        sr += (q shr 16) and 255
                        sg += (q shr 8) and 255
                        sb += q and 255
                    }
                    k += w
                }
                val ar = sr / 9; val ag = sg / 9; val ab = sb / 9
                val p = src[row + x]
                val r = (p shr 16) and 255
                val g = (p shr 8) and 255
                val b = p and 255
                val d = abs(((54 * r + 183 * g + 19 * b) shr 8) - ((54 * ar + 183 * ag + 19 * ab) shr 8))
                if (d >= thresh) continue
                val wt = ((thresh - d) * st) / thresh          // 0..256
                val nr = r + (((ar - r) * wt) shr 8)
                val ng = g + (((ag - g) * wt) shr 8)
                val nb = b + (((ab - b) * wt) shr 8)
                px[row + x] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }
    }

    /** Luma-only unsharp mask (binomial 5-tap blur) with a dead zone and clamped halo. */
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
                val raw = (lum[row + x].toInt() and 255) - blur
                if (abs(raw) < 3) continue                      // dead zone: don't amplify noise
                val d = ((raw * a) shr 8).coerceIn(-20, 20)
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
