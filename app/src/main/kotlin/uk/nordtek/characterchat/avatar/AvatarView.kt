package uk.nordtek.characterchat.avatar

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import uk.nordtek.characterchat.background.BackgroundType

/**
 * SurfaceView that shows the MMD character over a background. All public methods are
 * main-thread entry points that only record state and enqueue commands for the
 * [AvatarRenderThread]; no JNI or GL happens on the calling thread.
 *
 * Lifecycle: a render thread (and native handle) exists exactly while the surface does.
 * The host Activity/Fragment should call [onHostStart]/[onHostStop] so nothing renders
 * (and physics/video are paused) while the UI is not visible. Rendering is considered
 * "started" until [onHostStop] is called, so a host that never calls either still renders.
 */
class AvatarView(context: Context) : SurfaceView(context), SurfaceHolder.Callback, AvatarPort {

    /** Called on the main thread after each model/motion load. 0 = ok, negative = failure code. */
    var onLoadResult: ((model: Int, motion: Int) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private var state = AvatarState()
    private var thread: AvatarRenderThread? = null
    private var hostStarted = true
    private var windowVisible = true

    init {
        holder.addCallback(this)
    }

    fun setCharacterAssets(modelPmx: String?, idleVmds: List<String>) {
        state = state.copy(modelPath = modelPmx, idleVmds = idleVmds.toList())
        thread?.loadAssets(modelPmx, idleVmds.toList())
    }

    fun setBackground(path: String?, type: BackgroundType) {
        state = state.copy(backgroundPath = path, backgroundType = type)
        thread?.setBackground(path, type)
    }

    fun setTransform(x: Float, y: Float, scale: Float, rotYDeg: Float) {
        state = state.copy(x = x, y = y, scale = scale, rotYDeg = rotYDeg)
        pushTransform()
    }

    /** Extra x offset from the screen layout, on top of the character's own position. */
    fun setShiftX(dx: Float) {
        if (state.shiftX == dx) return
        state = state.copy(shiftX = dx)
        pushTransform()
    }

    private fun pushTransform() = thread?.setTransform(state.x + state.shiftX, state.y, state.scale, state.rotYDeg)

    // Morph/action commands are transient: dropped (not replayed) if there is no surface yet.
    override fun setMorph(name: String, weight: Float, fade: Float) {
        thread?.setMorph(name, weight, fade)
    }

    override fun clearMorphs(fade: Float) {
        thread?.clearMorphs(fade)
    }

    override fun playAction(vmd: String, fade: Float) {
        thread?.playAction(vmd, fade)
    }

    fun onHostStart() {
        hostStarted = true
        updateVisibility()
    }

    fun onHostStop() {
        hostStarted = false
        updateVisibility()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        windowVisible = visibility == View.VISIBLE
        updateVisibility()
    }

    private fun updateVisibility() {
        thread?.setVisible(hostStarted && windowVisible)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        stopThread()
        val frame = holder.surfaceFrame
        var created: AvatarRenderThread? = null
        created = AvatarRenderThread(
            holder.surface, frame.width(), frame.height(), state,
            { model, motion -> main.post { onLoadResult?.invoke(model, motion) } },
            // A dead thread must not stay referenced: drop it so commands are not queued
            // forever; the next surfaceCreated starts a fresh one. No automatic retry.
            { main.post { if (thread === created) thread = null } },
        )
        thread = created.also {
            it.setVisible(hostStarted && windowVisible)
            it.start()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        thread?.resize(width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        stopThread()
    }

    /** Blocks until the render thread has released EGL, so the Surface is free to go away. */
    private fun stopThread() {
        val t = thread ?: return
        thread = null
        t.shutdown()
        var interrupted = false
        while (t.isAlive) {
            try { t.join() } catch (_: InterruptedException) { interrupted = true }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }
}
