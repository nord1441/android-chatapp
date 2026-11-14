package uk.nordtek.characterchat.avatar

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer

/** Pixel helpers of the snapshot, kept free of Android so they can be unit tested. */
object SnapshotMath {
    /** The backdrop colour: fully transparent, or (when transparency is not available) one plain dark colour. */
    fun backdrop(transparent: Boolean): FloatArray =
        if (transparent) floatArrayOf(0f, 0f, 0f, 0f) else floatArrayOf(PLAIN_R, PLAIN_G, PLAIN_B, 1f)

    /** `glReadPixels` returns the bottom row first: put the top row first. */
    fun flipRowsInPlace(rgba: ByteArray, width: Int, height: Int) {
        val row = width * 4
        val tmp = ByteArray(row)
        for (y in 0 until height / 2) {
            val a = y * row
            val b = (height - 1 - y) * row
            System.arraycopy(rgba, a, tmp, 0, row)
            System.arraycopy(rgba, b, rgba, a, row)
            System.arraycopy(tmp, 0, rgba, b, row)
        }
    }

    /** One opaque plain colour for a picture without a model. */
    fun plainPixels(width: Int, height: Int): ByteArray {
        val c = backdrop(false)
        val px = ByteArray(width * height * 4)
        for (i in 0 until width * height) {
            px[i * 4] = (c[0] * 255).toInt().toByte(); px[i * 4 + 1] = (c[1] * 255).toInt().toByte()
            px[i * 4 + 2] = (c[2] * 255).toInt().toByte(); px[i * 4 + 3] = 0xFF.toByte()
        }
        return px
    }

    private const val PLAIN_R = 0.17f
    private const val PLAIN_G = 0.18f
    private const val PLAIN_B = 0.19f
}

/**
 * Draws the character offscreen (an EGL pbuffer with the app's native renderer) on its own thread and returns the
 * picture, WITHOUT any background: transparent when the device allows an alpha pbuffer, otherwise on one plain colour.
 * Nothing needs to be on screen. Returns null on any GL/native failure; never throws (except cancellation).
 */
class AvatarSnapshot(private val io: CoroutineDispatcher = Dispatchers.Default) {

    suspend fun capture(
        modelPmx: String?, idleVmds: List<String>, x: Float, y: Float, scale: Float, rotYDeg: Float,
        width: Int = DEFAULT_WIDTH, height: Int = DEFAULT_HEIGHT,
    ): Bitmap? = withContext(io) {
        if (modelPmx == null) return@withContext bitmapOf(SnapshotMath.plainPixels(width, height), width, height)
        for (transparent in listOf(true, false)) {
            val result = CompletableDeferred<Bitmap?>()
            Thread({
                result.complete(
                    try {
                        renderOnce(modelPmx, idleVmds, x, y, scale, rotYDeg, width, height, transparent)
                    } catch (t: Throwable) {
                        Log.e(TAG, "snapshot failed (transparent=$transparent)", t); null
                    },
                )
            }, "AvatarSnapshot").start()
            result.await()?.let { return@withContext it }
        }
        null
    }

    private fun bitmapOf(rgba: ByteArray, width: Int, height: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { it.copyPixelsFromBuffer(ByteBuffer.wrap(rgba)) }

    private fun renderOnce(
        modelPmx: String, idleVmds: List<String>, x: Float, y: Float, scale: Float, rotYDeg: Float,
        width: Int, height: Int, transparent: Boolean,
    ): Bitmap? {
        var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var context: EGLContext = EGL14.EGL_NO_CONTEXT
        var surface: EGLSurface = EGL14.EGL_NO_SURFACE
        var handle = 0L
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return null
            val v = IntArray(2)
            if (!EGL14.eglInitialize(display, v, 0, v, 1)) { display = EGL14.EGL_NO_DISPLAY; return null }
            val config = chooseConfig(display, transparent) ?: return null
            context = EGL14.eglCreateContext(
                display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0,
            )
            if (context == EGL14.EGL_NO_CONTEXT) return null
            surface = EGL14.eglCreatePbufferSurface(
                display, config, intArrayOf(EGL14.EGL_WIDTH, width, EGL14.EGL_HEIGHT, height, EGL14.EGL_NONE), 0,
            )
            if (surface == EGL14.EGL_NO_SURFACE) return null
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) return null

            handle = NativeRenderer.nativeInit()
            if (handle == 0L) return null
            NativeRenderer.nativeResize(handle, width, height)
            NativeRenderer.nativeSetSphereEnabled(handle, false)
            val c = SnapshotMath.backdrop(transparent)
            NativeRenderer.nativeSetBackdrop(handle, true, c[0], c[1], c[2], c[3])
            if (!File(modelPmx).isFile || !LoadErrorCode.isOk(NativeRenderer.nativeLoadModel(handle, modelPmx))) return null
            val vmds = MotionPathResolver.resolve(idleVmds, { File(it).isFile }, { null })
            if (vmds.isNotEmpty()) NativeRenderer.nativeLoadMotions(handle, vmds.toTypedArray())
            NativeRenderer.nativeSetTransform(handle, x, y, scale, rotYDeg, 0f, 0f)
            NativeRenderer.nativeResetFrameClock(handle)
            for (i in 0 until FRAMES) NativeRenderer.nativeRenderFrame(handle, i / FPS) // lets the idle pose settle
            GLES20.glFinish()

            val px = ByteArray(width * height * 4)
            GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, ByteBuffer.wrap(px))
            if (GLES20.glGetError() != GLES20.GL_NO_ERROR) return null
            SnapshotMath.flipRowsInPlace(px, width, height)
            return bitmapOf(px, width, height)
        } finally {
            if (handle != 0L) runCatching { NativeRenderer.nativeDestroy(handle) }
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
        }
    }

    private fun chooseConfig(display: EGLDisplay, alpha: Boolean): EGLConfig? {
        val attribs = intArrayOf(
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, if (alpha) 8 else 0,
            EGL14.EGL_DEPTH_SIZE, 16,
            EGL14.EGL_RENDERABLE_TYPE, 0x40, // EGL_OPENGL_ES3_BIT_KHR
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) || num[0] <= 0) return null
        return configs[0]
    }

    companion object {
        private const val TAG = "AvatarSnapshot"
        const val DEFAULT_WIDTH = 768
        const val DEFAULT_HEIGHT = 1024
        private const val FRAMES = 30
        private const val FPS = 30.0
    }
}
