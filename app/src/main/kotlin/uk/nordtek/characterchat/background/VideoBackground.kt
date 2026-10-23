package uk.nordtek.characterchat.background

import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import uk.nordtek.characterchat.avatar.NativeRenderer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private const val TAG = "VideoBackground"

/**
 * Plays a local video file as the avatar background, muted and looping, by
 * feeding MediaPlayer frames into a GL external texture (GL_TEXTURE_EXTERNAL_OES)
 * that the native BackgroundQuad samples in VIDEO mode.
 *
 * Threading: [start], [updateFrame], [pause], [resume], and [release] are all
 * called on the render thread (where the EGL context is current). The external
 * texture is created by native on that thread; the SurfaceTexture is constructed
 * there too so it attaches to that GL context. The OnFrameAvailable callback runs
 * on the main looper and only flips an atomic flag.
 *
 * @param videoPath   Absolute path to a local video file.
 * @param nativeHandle The MmdRenderer handle from NativeRenderer.nativeInit().
 */
class VideoBackground(
    private val videoPath: String,
    private val nativeHandle: Long,
) {
    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null
    private var mediaPlayer: MediaPlayer? = null
    private val frameAvailable = AtomicBoolean(false)
    private val pendingVideoSize = AtomicReference<Pair<Int, Int>?>(null)
    private val stMatrix = FloatArray(16)

    /**
     * Creates the external texture + SurfaceTexture and starts muted, looping
     * playback. Returns false (and cleans up) on any failure so the caller can
     * fall back to a still-image background.
     */
    fun start(): Boolean {
        val texId = NativeRenderer.nativeCreateVideoTexture(nativeHandle)
        if (texId == 0) {
            Log.e(TAG, "nativeCreateVideoTexture returned 0; cannot play video")
            return false
        }
        var mp: MediaPlayer? = null
        try {
            val st = SurfaceTexture(texId)
            st.setOnFrameAvailableListener({ frameAvailable.set(true) }, Handler(Looper.getMainLooper()))
            surfaceTexture = st
            val sf = Surface(st)
            surface = sf

            mp = MediaPlayer()
            mp.setDataSource(videoPath)
            mp.setSurface(sf)
            mp.isLooping = true
            mp.setVolume(0f, 0f)
            mp.setOnVideoSizeChangedListener { _, w, h ->
                if (w > 0 && h > 0) pendingVideoSize.set(w to h)
            }
            mp.setOnErrorListener { _, what, extra ->
                Log.e(TAG, "MediaPlayer error what=$what extra=$extra")
                true
            }
            mp.prepare() // synchronous: local file
            mp.start()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start video '$videoPath'", e)
            mp?.release()
            release()
            return false
        }
        mediaPlayer = mp
        Log.d(TAG, "Video playback started: $videoPath (texId=$texId)")
        return true
    }

    /**
     * If a new decoded frame is available, latch it into the external texture and
     * push the updated transform matrix to native. Call once per frame on the
     * render thread before nativeRenderFrame.
     */
    fun updateFrame() {
        pendingVideoSize.getAndSet(null)?.let { (w, h) ->
            NativeRenderer.nativeSetVideoSize(nativeHandle, w, h)
        }
        if (frameAvailable.compareAndSet(true, false)) {
            val st = surfaceTexture ?: return
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
            NativeRenderer.nativeSetVideoMatrix(nativeHandle, stMatrix)
        }
    }

    fun pause() {
        try { mediaPlayer?.pause() } catch (e: IllegalStateException) { Log.w(TAG, "pause: $e") }
    }

    fun resume() {
        try { mediaPlayer?.start() } catch (e: IllegalStateException) { Log.w(TAG, "resume: $e") }
    }

    /** Release MediaPlayer + Surface + SurfaceTexture. Safe to call multiple times. */
    fun release() {
        mediaPlayer?.let {
            try { it.stop() } catch (_: IllegalStateException) {}
            it.release()
        }
        mediaPlayer = null
        surface?.release()
        surface = null
        surfaceTexture?.release()
        surfaceTexture = null
    }
}
