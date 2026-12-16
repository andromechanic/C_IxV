package com.lenscam.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Locale

/** Takes the raw JPEG from CameraX, applies portrait blur and/or the look, saves to the gallery. */
object PhotoPipeline {

    fun process(ctx: Context, file: File, portrait: Boolean, style: ImageLook.Style?): String {
        if (!portrait && style == null) {
            save(ctx) { out -> file.inputStream().use { it.copyTo(out) } }
            return "Saved to Pictures/LensCam"
        }
        return try {
            render(ctx, file, portrait, style)
        } catch (t: Throwable) {
            // Never lose the shot: fall back to the untouched original
            save(ctx) { out -> file.inputStream().use { it.copyTo(out) } }
            "Saved original (processing failed: ${t.javaClass.simpleName})"
        }
    }

    private fun render(ctx: Context, file: File, portrait: Boolean, style: ImageLook.Style?): String {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        var sample = 1
        while ((bounds.outWidth / sample).toLong() * (bounds.outHeight / sample) > 13_000_000L) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bmp = BitmapFactory.decodeFile(file.absolutePath, opts)
            ?: throw IllegalStateException("decode failed")

        val m = Matrix()
        when (ExifInterface(file.absolutePath)
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
        }
        if (!m.isIdentity) {
            val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            if (rotated !== bmp) bmp.recycle()
            bmp = rotated
        }

        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)

        var msg = "Saved to Pictures/LensCam"
        if (portrait) {
            val ok = Portrait.apply(bmp, px, w, h)
            if (!ok) msg = "No person found, saved as a normal photo"
        }
        bmp.recycle()
        if (style != null) ImageLook.apply(px, w, h, style)

        val out = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        save(ctx) { os -> out.compress(Bitmap.CompressFormat.JPEG, 95, os) }
        out.recycle()
        return msg
    }

    private fun save(ctx: Context, write: (OutputStream) -> Unit) {
        val name = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(System.currentTimeMillis())
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "LensCam_$name.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/LensCam")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("MediaStore insert failed")
        resolver.openOutputStream(uri)!!.use(write)
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
    }
}
