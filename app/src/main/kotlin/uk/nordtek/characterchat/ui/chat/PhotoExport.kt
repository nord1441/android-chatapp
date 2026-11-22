package uk.nordtek.characterchat.ui.chat

import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/** Folder under Pictures/ that exported photos land in. */
internal const val GALLERY_FOLDER = "CharacterChat"

/**
 * Copies [file] into the device gallery (Pictures/CharacterChat) so other apps can use it.
 * minSdk is 29, so MediaStore needs no storage permission. Returns false (never throws) on any failure.
 */
internal fun saveToGallery(context: Context, file: File): Boolean {
    if (!file.isFile || file.length() == 0L) return false
    val resolver = context.contentResolver
    val mime = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        .also { BitmapFactory.decodeFile(file.path, it) }.outMimeType ?: "image/jpeg"
    val ext = when (mime) { "image/png" -> "png"; "image/webp" -> "webp"; else -> "jpg" }
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, "CharacterChat_${System.currentTimeMillis()}.$ext")
        put(MediaStore.Images.Media.MIME_TYPE, mime)
        put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + GALLERY_FOLDER)
        put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
    return try {
        val out = resolver.openOutputStream(uri) ?: error("no output stream")
        out.use { o -> file.inputStream().use { it.copyTo(o) } }
        resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        true
    } catch (_: Exception) {
        runCatching { resolver.delete(uri, null, null) }
        false
    }
}
