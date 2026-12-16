package com.lenscam.app

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.util.stream.IntStream

/**
 * Software portrait mode: segment the person, blur the background
 * (excluding the subject's colors so there is no halo), composite.
 */
object Portrait {

    /** Modifies [px] in place. Returns false if no person was found. */
    fun apply(bmp: Bitmap, px: IntArray, w: Int, h: Int): Boolean {
        // 1) Segmentation mask on a downscaled copy
        val scale = 768f / maxOf(w, h)
        val sw = (w * scale).toInt().coerceAtLeast(1)
        val sh = (h * scale).toInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(bmp, sw, sh, true)
        val options = SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
            .enableRawSizeMask()
            .build()
        val segmenter = Segmentation.getClient(options)
        val mask = try {
            Tasks.await(segmenter.process(InputImage.fromBitmap(small, 0)))
        } finally {
            segmenter.close()
            small.recycle()
        }
        val mw = mask.width
        val mh = mask.height
        val buf = mask.buffer
        buf.rewind()
        val m = FloatArray(mw * mh)
        var fg = 0
        for (i in m.indices) {
            val c = buf.get()
            val t = ((c - 0.3f) / 0.5f).coerceIn(0f, 1f)
            m[i] = t * t * (3f - 2f * t)            // smoothstep
            if (c > 0.5f) fg++
        }
        if (fg.toFloat() / m.size < 0.02f) return false
        val mtmp = FloatArray(m.size)
        repeat(2) { boxBlur(m, mw, mh, 2, mtmp) }    // feather the edge

        // 2) Background: weighted blur at 1/4 resolution (weight = 1 - mask)
        val bw = (w / 4).coerceAtLeast(1)
        val bh = (h / 4).coerceAtLeast(1)
        val bgSmall = Bitmap.createScaledBitmap(bmp, bw, bh, true)
        val bp = IntArray(bw * bh)
        bgSmall.getPixels(bp, 0, bw, 0, 0, bw, bh)
        bgSmall.recycle()
        val n = bw * bh
        val cr = FloatArray(n); val cg = FloatArray(n); val cb = FloatArray(n); val cw = FloatArray(n)
        for (y in 0 until bh) for (x in 0 until bw) {
            val i = y * bw + x
            val wgt = 1f - sample(m, mw, mh, (x + 0.5f) * mw / bw - 0.5f, (y + 0.5f) * mh / bh - 0.5f)
            val p = bp[i]
            cr[i] = ((p shr 16) and 255) * wgt
            cg[i] = ((p shr 8) and 255) * wgt
            cb[i] = (p and 255) * wgt
            cw[i] = wgt
        }
        val radius = maxOf(6, bw / 80)
        val tmp = FloatArray(n)
        repeat(3) {
            boxBlur(cr, bw, bh, radius, tmp); boxBlur(cg, bw, bh, radius, tmp)
            boxBlur(cb, bw, bh, radius, tmp); boxBlur(cw, bw, bh, radius, tmp)
        }
        for (i in 0 until n) {
            val d = maxOf(cw[i], 0.01f)
            cr[i] /= d; cg[i] /= d; cb[i] /= d
        }

        // 3) Composite at full resolution
        IntStream.range(0, h).parallel().forEach { y ->
            val my = (y + 0.5f) * mh / h - 0.5f
            val by = (y + 0.5f) * bh / h - 0.5f
            for (x in 0 until w) {
                val a = sample(m, mw, mh, (x + 0.5f) * mw / w - 0.5f, my)
                val i = y * w + x
                if (a >= 0.999f) continue
                val bx = (x + 0.5f) * bw / w - 0.5f
                val p = px[i]
                val r = ((p shr 16) and 255) * a + sample(cr, bw, bh, bx, by) * (1 - a)
                val g = ((p shr 8) and 255) * a + sample(cg, bw, bh, bx, by) * (1 - a)
                val b = (p and 255) * a + sample(cb, bw, bh, bx, by) * (1 - a)
                px[i] = (0xFF shl 24) or (r.toInt().coerceIn(0, 255) shl 16) or
                    (g.toInt().coerceIn(0, 255) shl 8) or b.toInt().coerceIn(0, 255)
            }
        }
        return true
    }

    private fun sample(a: FloatArray, w: Int, h: Int, fx: Float, fy: Float): Float {
        val x = fx.coerceIn(0f, (w - 1).toFloat())
        val y = fy.coerceIn(0f, (h - 1).toFloat())
        val x0 = x.toInt(); val y0 = y.toInt()
        val x1 = minOf(x0 + 1, w - 1); val y1 = minOf(y0 + 1, h - 1)
        val tx = x - x0; val ty = y - y0
        val top = a[y0 * w + x0] * (1 - tx) + a[y0 * w + x1] * tx
        val bot = a[y1 * w + x0] * (1 - tx) + a[y1 * w + x1] * tx
        return top * (1 - ty) + bot * ty
    }

    /** Separable box blur with edge clamping. [tmp] must be the same size as [a]. */
    private fun boxBlur(a: FloatArray, w: Int, h: Int, r: Int, tmp: FloatArray) {
        val inv = 1f / (2 * r + 1)
        for (y in 0 until h) {
            val row = y * w
            var acc = 0f
            for (i in -r..r) acc += a[row + i.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[row + x] = acc * inv
                acc += a[row + minOf(x + r + 1, w - 1)] - a[row + maxOf(x - r, 0)]
            }
        }
        for (x in 0 until w) {
            var acc = 0f
            for (i in -r..r) acc += tmp[i.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                a[y * w + x] = acc * inv
                acc += tmp[minOf(y + r + 1, h - 1) * w + x] - tmp[maxOf(y - r, 0) * w + x]
            }
        }
    }
}
