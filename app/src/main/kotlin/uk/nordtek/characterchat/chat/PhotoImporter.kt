package uk.nordtek.characterchat.chat

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

object PhotoSizing {
    /** Scales (width, height) down so the long side is at most [maxLong]; never upscales. */
    fun target(width: Int, height: Int, maxLong: Int = 1568): Pair<Int, Int> {
        val long = max(width, height)
        if (long <= maxLong) return width to height
        val scale = maxLong.toDouble() / long
        return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
    }
}

interface PhotoSource {
    suspend fun import(uri: Uri): NewAttachment?
    fun discard(a: NewAttachment)
}

/** Imports a picked photo as a downscaled, rotation-corrected JPEG with no EXIF metadata. */
class PhotoImporter(
    private val resolver: ContentResolver,
    private val files: AttachmentFiles,
    private val encoder: (Bitmap, java.io.OutputStream) -> Boolean =
        { bmp, os -> bmp.compress(Bitmap.CompressFormat.JPEG, 85, os) },
) : PhotoSource {

    override suspend fun import(uri: Uri): NewAttachment? = withContext(Dispatchers.IO) {
        try {
            doImport(uri)
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    private fun doImport(uri: Uri): NewAttachment? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val (tw, th) = PhotoSizing.target(bounds.outWidth, bounds.outHeight)

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= tw && bounds.outHeight / (sample * 2) >= th) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null

        val scaled = if (decoded.width == tw && decoded.height == th) decoded
        else Bitmap.createScaledBitmap(decoded, tw, th, true)

        val orientation = resolver.openInputStream(uri)?.use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(270f); matrix.postScale(-1f, 1f) }
        }
        val oriented = if (matrix.isIdentity) scaled
        else Bitmap.createBitmap(scaled, 0, 0, scaled.width, scaled.height, matrix, true)

        files.root.mkdirs()
        val name = UUID.randomUUID().toString() + ".jpg"
        val out = File(files.root, name)
        var ok = false
        try {
            ok = out.outputStream().use { encoder(oriented, it) }
        } finally {
            if (!ok) out.delete()
        }
        if (!ok) return null
        return NewAttachment(name, "image/jpeg", oriented.width, oriented.height)
    }

    override fun discard(a: NewAttachment) = files.delete(a.path)
}
