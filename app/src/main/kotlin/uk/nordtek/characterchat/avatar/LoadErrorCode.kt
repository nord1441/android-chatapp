package uk.nordtek.characterchat.avatar

/**
 * Maps the negative Int return codes from [NativeRenderer.nativeLoadModel] to
 * human-readable strings, and provides aggregate status helpers for
 * [NativeRenderer.nativeLoadMotions], for display in the UI.
 *
 * Error codes (from MmdRenderer.cpp):
 *   loadModel: -1 null path, -2 called before initGl, -3 PMX parse failed,
 *              -4 model has no vertices, -5 unexpected index element size.
 *
 * Code 0 means success. Any other positive value is treated as unknown.
 */
object LoadErrorCode {

    /** Render-thread failures, reported via onLoadResult as both model and motion code. */
    const val EGL_INIT_FAILED = -100
    const val NATIVE_INIT_FAILED = -101
    const val RENDER_FAILED = -102

    /** Returns a short human-readable description for a model load result code. */
    fun modelMessage(code: Int): String = when (code) {
        0    -> "Model loaded successfully"
        -1   -> "Model load failed: null path"
        -2   -> "Model load failed: renderer not initialised"
        -3   -> "Model load failed: could not parse PMX file"
        -4   -> "Model load failed: model has no vertices"
        -5   -> "Model load failed: unsupported index format"
        EGL_INIT_FAILED -> "Renderer failed: EGL initialisation failed"
        NATIVE_INIT_FAILED -> "Renderer failed: native renderer initialisation failed"
        RENDER_FAILED -> "Renderer stopped: repeated frame rendering failures"
        else -> "Model load failed: unknown error ($code)"
    }

    /** Returns true when the code indicates a successful load. */
    fun isOk(code: Int): Boolean = code == 0

    /**
     * Human-readable status for a multi-VMD load. [rc] is the result of
     * [NativeRenderer.nativeLoadMotions]: >=1 = number merged, -1 bad args,
     * -2 no model, -3 none could be applied, -4 could not create animation.
     * [requested] is how many paths were handed to native.
     */
    fun motionAggregateMessage(rc: Int, requested: Int): String = when {
        requested == 0 -> "No motion selected"
        rc == -2       -> "Motion load failed: no model loaded"
        rc == -4       -> "Motion load failed: could not create animation"
        rc <= 0        -> "Motion load failed: no VMD could be applied (0/$requested)"
        rc >= requested -> "Motion loaded: $rc/$requested file(s)"
        else           -> "Motion partially loaded: $rc/$requested file(s)"
    }

    /** True when every requested motion was merged successfully. */
    fun motionAllLoaded(rc: Int, requested: Int): Boolean = requested > 0 && rc >= requested
}
