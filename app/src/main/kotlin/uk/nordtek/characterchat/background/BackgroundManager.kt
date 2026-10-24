package uk.nordtek.characterchat.background

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uk.nordtek.characterchat.character.AssetError
import uk.nordtek.characterchat.character.AssetImportException
import uk.nordtek.characterchat.character.AssetSweepGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import uk.nordtek.characterchat.character.toAssetError
import uk.nordtek.characterchat.data.BackgroundSetting
import uk.nordtek.characterchat.data.SettingsStore
import uk.nordtek.characterchat.importer.AssetImporter
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Sets and resets the chat background. The native layer cannot clear a background, so "default" is a real, generated
 * gradient image (`backgrounds/default.png`). The previous file is deleted only after the new setting is stored.
 */
class BackgroundManager(
    context: Context,
    private val importer: AssetImporter,
    private val settings: SettingsStore,
    private val io: CoroutineDispatcher,
    private val gate: AssetSweepGate = AssetSweepGate(),
    private val nowMs: () -> Long = System::currentTimeMillis,
    /** Test hook: runs at the start of the commit phase (already non-cancellable). */
    private val beforeCommit: suspend () -> Unit = {},
    private val newToken: () -> String = { UUID.randomUUID().toString().replace("-", "").take(16) },
) {
    private val appContext = context.applicationContext
    private val dir get() = File(appContext.filesDir, "backgrounds")
    private val lock = Mutex()

    /** Imports the picked image or video and makes it the background. Throws [AssetImportException] with a fixed category. */
    suspend fun setFromUri(uri: Uri): BackgroundSetting = withContext(io) {
        gate.awaitIdle()
        val job = currentCoroutineContext()[Job]
        lock.withLock {
            val mime = try { appContext.contentResolver.getType(uri) } catch (_: Exception) { null }
            if (mime != null && !mime.startsWith("image/") && !mime.startsWith("video/")) throw AssetImportException(AssetError.UNSUPPORTED)
            val name = if (mime == null) displayName(uri) else null
            val type = BackgroundType.resolve(mime, name)
            val limit = if (type == BackgroundType.VIDEO) MAX_VIDEO_BYTES else MAX_IMAGE_BYTES
            val size = declaredSize(uri)
            if (size != null && size > limit) throw AssetImportException(AssetError.TOO_LARGE)
            val path = try {
                importer.importFile(uri, "backgrounds", "bg-${newToken()}.${extensionFor(mime, type, name)}", maxBytes = limit,
                    checkpoint = { if (job?.isActive == false) throw CancellationException("import cancelled") })
            } catch (t: Throwable) {
                throw t.toAssetError()
            }
            // The file is complete: store the setting even if the caller is cancelled now, so the setting and the file
            // never disagree (a pending DataStore write may commit after cancellation).
            withContext(NonCancellable) { commit(BackgroundSetting(path, type)) }
        }
    }

    /** Back to the generated default gradient. */
    suspend fun reset(): BackgroundSetting = withContext(io) {
        lock.withLock {
            val file = File(dir, DEFAULT_NAME)
            try {
                if (!file.isFile || file.length() == 0L) writeDefault(file)
            } catch (t: Throwable) {
                throw t.toAssetError()
            }
            withContext(NonCancellable) { commit(BackgroundSetting(file.absolutePath, BackgroundType.IMAGE)) }
        }
    }

    /**
     * Start-up cleanup (call while holding the gate): removes files in `backgrounds/` that are neither the current
     * background nor `default.png`, and stale `*.part` files; entries younger than the age limit are left alone.
     */
    suspend fun sweepOrphans() = withContext(io) {
        lock.withLock {
            if (dir.listFiles().isNullOrEmpty()) return@withLock
            val current = try { settings.background.first()?.path?.let { File(it).canonicalFile } } catch (e: CancellationException) { throw e } catch (_: Exception) { return@withLock }
            val cutoff = nowMs() - MIN_ORPHAN_AGE_MS
            var n = 0
            for (f in dir.listFiles().orEmpty()) {
                val keep = f.name == DEFAULT_NAME || (current != null && f.canonicalFile == current)
                if (!keep && f.isFile && f.lastModified() < cutoff && f.delete()) n++
            }
            Log.i(TAG, "background sweep: $n files removed")
        }
    }

    private suspend fun commit(next: BackgroundSetting): BackgroundSetting {
        beforeCommit()
        val old = settings.background.first()
        try {
            settings.setBackground(next)
        } catch (t: Throwable) {
            if (File(next.path).name != DEFAULT_NAME) File(next.path).delete()
            throw t.toAssetError()
        }
        if (old != null && old.path != next.path) deleteOwned(old.path)
        return next
    }

    /** Deletes [path] only when it is a file directly inside `backgrounds/` and not the generated `default.png`. */
    private fun deleteOwned(path: String) {
        try {
            val f = File(path).canonicalFile
            if (f.parentFile == dir.canonicalFile && f.name != DEFAULT_NAME) f.delete()
        } catch (e: Exception) {
            Log.w(TAG, "could not delete the previous background: ${e.javaClass.simpleName}")
        }
    }

    /** The provider's display name, or the last path segment; only used to guess the type when there is no MIME type. */
    private fun displayName(uri: Uri): String? {
        val fromProvider = try {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (i >= 0 && c.moveToFirst() && !c.isNull(i)) c.getString(i) else null
            }
        } catch (_: Exception) {
            null
        }
        return fromProvider ?: uri.lastPathSegment
    }

    private fun declaredSize(uri: Uri): Long? = try {
        appContext.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0).takeIf { it >= 0 } else null
        }
    } catch (_: Exception) {
        null
    }

    private fun writeDefault(target: File) {
        dir.mkdirs()
        val bmp = Bitmap.createBitmap(DEFAULT_W, DEFAULT_H, Bitmap.Config.ARGB_8888)
        val part = File(dir, "$DEFAULT_NAME.part")
        try {
            val paint = Paint().apply {
                shader = LinearGradient(0f, 0f, 0f, DEFAULT_H.toFloat(), Color.rgb(0x1B, 0x2A, 0x49), Color.rgb(0x6A, 0x4C, 0x93), Shader.TileMode.CLAMP)
            }
            Canvas(bmp).drawRect(0f, 0f, DEFAULT_W.toFloat(), DEFAULT_H.toFloat(), paint)
            part.outputStream().use { if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) throw IOException("PNG encode failed") }
            if (!part.renameTo(target)) { target.delete(); if (!part.renameTo(target)) throw IOException("Cannot move default background") }
        } finally {
            bmp.recycle()
            part.delete()
        }
    }

    companion object {
        private const val TAG = "BackgroundManager"
        const val MIN_ORPHAN_AGE_MS = 24L * 60 * 60 * 1000
        const val DEFAULT_NAME = "default.png"
        const val DEFAULT_W = 720
        const val DEFAULT_H = 1280
        const val MAX_IMAGE_BYTES = 30L * 1024 * 1024
        const val MAX_VIDEO_BYTES = 200L * 1024 * 1024

        internal fun extensionFor(mime: String?, type: BackgroundType, name: String? = null): String = when (mime?.lowercase()) {
            "image/jpeg", "image/jpg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/heic" -> "heic"
            "video/mp4" -> "mp4"
            "video/webm" -> "webm"
            "video/3gpp" -> "3gp"
            "video/x-matroska" -> "mkv"
            else -> BackgroundType.knownExtension(name)?.takeIf { mime == null }?.let { if (it == "jpeg") "jpg" else it }
                ?: if (type == BackgroundType.VIDEO) "mp4" else "img"
        }
    }
}
