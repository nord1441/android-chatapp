package uk.nordtek.characterchat.avatar

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.util.Log
import android.view.Surface
import uk.nordtek.characterchat.background.BackgroundType
import uk.nordtek.characterchat.background.VideoBackground
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private const val TAG = "AvatarRenderThread"
private const val TARGET_FRAME_MS = 16L
private const val MAX_FAILED_FRAMES = 5

/** Immutable snapshot of everything the avatar shows; used to (re)initialise a render thread. */
data class AvatarState(
    val modelPath: String? = null,
    val idleVmds: List<String> = emptyList(),
    val backgroundPath: String? = null,
    val backgroundType: BackgroundType = BackgroundType.IMAGE,
    val x: Float = 0f,
    val y: Float = 0f,
    val scale: Float = 1f,
    val rotYDeg: Float = 0f,
    /** Layout-driven extra x offset (wide screens), added to [x] when rendering. */
    val shiftX: Float = 0f,
)

/**
 * Owns the EGL context for one Surface and drives the native renderer. Every JNI call
 * and every GL call happens on this thread; other threads only [post] commands.
 *
 * One native handle lives exactly as long as one thread instance. When the surface is
 * destroyed the owner calls [shutdown] + join, and a new instance is created for the next
 * surface (the native handle is therefore never shared across EGL contexts).
 *
 * Visibility ([setVisible]): while false the loop blocks, so no GL, physics or video
 * decoding happens. On the invisible-to-visible transition the native frame clock is reset.
 *
 * @param onLoadResult invoked on this thread after each model/motion load with
 *   (modelCode, motionCode): 0 = ok, negative = failure (see [LoadErrorCode]); a positive
 *   motionCode means only that many of the requested VMDs were applied.
 */
class AvatarRenderThread(
    private val surface: Surface,
    @Volatile private var width: Int,
    @Volatile private var height: Int,
    initial: AvatarState,
    private val onLoadResult: (model: Int, motion: Int) -> Unit,
    private val onTerminated: () -> Unit = {},
) : Thread("AvatarRenderThread") {

    private val commands = ConcurrentLinkedQueue<() -> Unit>()
    private val lock = ReentrantLock()
    private val wake = lock.newCondition()
    @Volatile private var running = true
    @Volatile private var visible = false

    private val startState = initial

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    // Render-thread-only state below.
    private var handle = 0L
    private var video: VideoBackground? = null
    private val clock = FrameClock()
    private var wasVisible = false
    private var loadedModel = false
    private var failedFrames = 0

    // ---- API callable from any thread -------------------------------------------------

    /** Queues [block] to run on the render thread (with the EGL context current). */
    fun post(block: () -> Unit) {
        commands.add(block)
        lock.withLock { wake.signalAll() }
    }

    fun setVisible(v: Boolean) {
        visible = v
        lock.withLock { wake.signalAll() }
    }

    fun resize(w: Int, h: Int) {
        width = w
        height = h
        post { if (handle != 0L) NativeRenderer.nativeResize(handle, w, h) }
    }

    fun loadAssets(modelPath: String?, idleVmds: List<String>) = post { doLoadAssets(modelPath, idleVmds) }

    fun setBackground(path: String?, type: BackgroundType) = post { doSetBackground(path, type) }

    fun setTransform(x: Float, y: Float, scale: Float, rotYDeg: Float) = post {
        if (handle != 0L) NativeRenderer.nativeSetTransform(handle, x, y, scale, rotYDeg, 0f, 0f)
    }

    fun setMorph(name: String, weight: Float, fade: Float) = post {
        if (handle != 0L) NativeRenderer.nativeSetMorphOverride(handle, name, weight, fade)
    }

    fun clearMorphs(fade: Float) = post {
        if (handle != 0L) NativeRenderer.nativeClearMorphOverrides(handle, fade)
    }

    fun playAction(vmdPath: String, fade: Float) = post {
        if (handle != 0L && loadedModel) {
            val rc = NativeRenderer.nativePlayAction(handle, vmdPath, fade)
            if (rc != 0) Log.w(TAG, "nativePlayAction($vmdPath) -> $rc")
        }
    }

    fun shutdown() {
        running = false
        lock.withLock { wake.signalAll() }
    }

    // ---- Thread body -------------------------------------------------------------------

    override fun run() {
        try {
            if (!initEgl()) { reportFatal(LoadErrorCode.EGL_INIT_FAILED); return }
            handle = NativeRenderer.nativeInit()
            if (handle == 0L) {
                Log.e(TAG, "nativeInit returned 0; rendering disabled")
                reportFatal(LoadErrorCode.NATIVE_INIT_FAILED)
                return
            }
            val ew = IntArray(1)
            val eh = IntArray(1)
            EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_WIDTH, ew, 0)
            EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_HEIGHT, eh, 0)
            if (ew[0] > 0 && eh[0] > 0) { width = ew[0]; height = eh[0] }
            NativeRenderer.nativeResize(handle, width, height)
            NativeRenderer.nativeSetSphereEnabled(handle, false)

            val s = startState
            guarded("initial background") { doSetBackground(s.backgroundPath, s.backgroundType) }
            // Big PMX textures take seconds to decode: show the background first instead of a black surface.
            guarded("first frame") {
                NativeRenderer.nativeRenderFrame(handle, 0.0)
                EGL14.eglSwapBuffers(display, eglSurface)
            }
            guarded("initial assets") { doLoadAssets(s.modelPath, s.idleVmds) }
            guarded("initial transform") {
                NativeRenderer.nativeSetTransform(handle, s.x + s.shiftX, s.y, s.scale, s.rotYDeg, 0f, 0f)
            }

            loop()
        } catch (t: Throwable) {
            Log.e(TAG, "render thread crashed", t)
            reportFatal(LoadErrorCode.RENDER_FAILED)
        } finally {
            cleanup()
            guarded("onTerminated") { onTerminated() }
        }
    }

    private var fatalReported = false

    /** Reports a terminal failure exactly once (both codes carry the same value). */
    private fun reportFatal(code: Int) {
        if (fatalReported) return
        fatalReported = true
        guarded("onLoadResult") { onLoadResult(code, code) }
    }

    private fun loop() {
        while (running) {
            lock.withLock {
                while (running && !visible) {
                    video?.pause()
                    wasVisible = false
                    wake.await()
                }
            }
            if (!running) break
            if (!wasVisible) {
                wasVisible = true
                video?.resume()
                // Native physics dt and fade timing restart cleanly; our clock skips the pause.
                NativeRenderer.nativeResetFrameClock(handle)
                clock.reset()
            }

            while (true) {
                val cmd = commands.poll() ?: break
                guarded("command", cmd)
            }

            val frameStartNs = System.nanoTime()
            guarded("updateFrame") { video?.updateFrame() }
            try {
                NativeRenderer.nativeRenderFrame(handle, clock.elapsed())
                if (!EGL14.eglSwapBuffers(display, eglSurface)) {
                    Log.w(TAG, "eglSwapBuffers failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
                    break // surface lost; owner will recreate the thread on the next surfaceCreated
                }
                failedFrames = 0
            } catch (t: Throwable) {
                if (failedFrames == 0) Log.e(TAG, "frame render failed", t) // log the first only
                if (++failedFrames >= MAX_FAILED_FRAMES) {
                    Log.e(TAG, "giving up after $failedFrames consecutive frame failures")
                    reportFatal(LoadErrorCode.RENDER_FAILED)
                    break
                }
            }

            val sleepMs = TARGET_FRAME_MS - (System.nanoTime() - frameStartNs) / 1_000_000L
            if (sleepMs > 1L) {
                try { sleep(sleepMs) } catch (_: InterruptedException) { /* shutdown */ }
            }
        }
    }

    private inline fun guarded(what: String, block: () -> Unit) {
        try { block() } catch (t: Throwable) { Log.e(TAG, "$what failed", t) }
    }

    // ---- Render-thread operations ------------------------------------------------------

    private fun doLoadAssets(modelPath: String?, idleVmds: List<String>) {
        if (handle == 0L) return
        if (modelPath == null) {
            loadedModel = false
            return
        }
        val modelRc = if (File(modelPath).isFile) NativeRenderer.nativeLoadModel(handle, modelPath) else -3
        loadedModel = LoadErrorCode.isOk(modelRc)
        var motionRc = 0
        if (loadedModel) {
            val vmds = MotionPathResolver.resolve(idleVmds, { File(it).isFile }, { null })
            if (vmds.isNotEmpty()) {
                val rc = NativeRenderer.nativeLoadMotions(handle, vmds.toTypedArray())
                motionRc = if (LoadErrorCode.motionAllLoaded(rc, vmds.size)) 0 else rc
                if (motionRc != 0) {
                    Log.e(TAG, "nativeLoadMotions -> $rc: " + LoadErrorCode.motionAggregateMessage(rc, vmds.size))
                }
            } else if (idleVmds.isNotEmpty()) {
                motionRc = -1 // asked for motions but none of the files exist
            }
            // Native reset its physics reference time on load; resync.
            NativeRenderer.nativeResetFrameClock(handle)
        } else {
            Log.e(TAG, "nativeLoadModel($modelPath) -> $modelRc: " + LoadErrorCode.modelMessage(modelRc))
            motionRc = -2
        }
        guarded("onLoadResult") { onLoadResult(modelRc, motionRc) }
    }

    private fun doSetBackground(path: String?, type: BackgroundType) {
        if (handle == 0L) return
        video?.release()
        video = null
        if (path == null || !File(path).isFile) {
            if (path != null) Log.w(TAG, "background not found: $path")
            return
        }
        if (type == BackgroundType.VIDEO) {
            val vb = VideoBackground(path, handle)
            if (vb.start()) {
                video = vb
                if (!visible) vb.pause()
                return
            }
            Log.w(TAG, "video background failed; keeping previous background")
            return
        }
        val bitmap = decodeBitmap(path) ?: return
        try {
            NativeRenderer.nativeSetBackground(handle, bitmap)
        } finally {
            bitmap.recycle() // native copies the pixels
        }
    }

    private fun decodeBitmap(path: String): Bitmap? = try {
        BitmapFactory.decodeFile(path)
    } catch (e: Exception) {
        Log.e(TAG, "decode failed: $path", e); null
    } catch (e: OutOfMemoryError) {
        Log.e(TAG, "decode OOM: $path"); null
    }

    // ---- EGL ---------------------------------------------------------------------------

    private fun initEgl(): Boolean {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) return false
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) { display = EGL14.EGL_NO_DISPLAY; return false }
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_DEPTH_SIZE, 16,
            EGL14.EGL_RENDERABLE_TYPE, 0x40, // EGL_OPENGL_ES3_BIT_KHR
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        var ok = EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) && num[0] > 0
        if (!ok) {
            attribs[attribs.indexOf(0x40)] = EGL14.EGL_OPENGL_ES2_BIT
            ok = EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) && num[0] > 0
        }
        if (!ok) { Log.e(TAG, "no EGL config"); return false }
        eglContext = EGL14.eglCreateContext(
            display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0,
        )
        if (eglContext == EGL14.EGL_NO_CONTEXT) { Log.e(TAG, "eglCreateContext failed"); return false }
        eglSurface = EGL14.eglCreateWindowSurface(display, configs[0], surface, intArrayOf(EGL14.EGL_NONE), 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) { Log.e(TAG, "eglCreateWindowSurface failed"); return false }
        if (!EGL14.eglMakeCurrent(display, eglSurface, eglSurface, eglContext)) {
            Log.e(TAG, "eglMakeCurrent failed"); return false
        }
        return true
    }

    /** Runs on every exit path; releases video, native handle and EGL objects that exist. */
    private fun cleanup() {
        guarded("video release") { video?.release() }
        video = null
        if (handle != 0L) {
            guarded("nativeDestroy") { NativeRenderer.nativeDestroy(handle) }
            handle = 0L
        }
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, eglContext)
            EGL14.eglTerminate(display)
        }
        eglSurface = EGL14.EGL_NO_SURFACE
        eglContext = EGL14.EGL_NO_CONTEXT
        display = EGL14.EGL_NO_DISPLAY
        Log.d(TAG, "released")
    }
}
