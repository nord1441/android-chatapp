package uk.nordtek.characterchat.avatar

object NativeRenderer {
    external fun nativeInit(): Long
    external fun nativeResize(handle: Long, width: Int, height: Int)
    external fun nativeSetBackground(handle: Long, bitmap: android.graphics.Bitmap): Boolean
    external fun nativeCreateVideoTexture(handle: Long): Int
    external fun nativeSetVideoSize(handle: Long, width: Int, height: Int)
    external fun nativeSetVideoMatrix(handle: Long, matrix: FloatArray)
    external fun nativeLoadModel(handle: Long, pmxPath: String): Int
    external fun nativeLoadMotions(handle: Long, vmdPaths: Array<String>): Int
    external fun nativeSetMorphOverride(handle: Long, name: String, weight: Float, fadeSeconds: Float)
    external fun nativeClearMorphOverrides(handle: Long, fadeSeconds: Float)
    /** Plays [vmdPath] once over the idle loop, then returns to idle. 0 = ok, negative = error. */
    external fun nativePlayAction(handle: Long, vmdPath: String, fadeSeconds: Float): Int
    external fun nativeSetTransform(
        handle: Long, x: Float, y: Float, scale: Float, rotYDeg: Float,
        landscapeOffsetX: Float, landscapeOffsetY: Float,
    )
    external fun nativeSetSphereEnabled(handle: Long, enabled: Boolean)
    /** Backdrop mode: clear to (r,g,b,a), no background quad, meaningful alpha. Used for character snapshots. */
    external fun nativeSetBackdrop(handle: Long, enabled: Boolean, r: Float, g: Float, b: Float, a: Float)
    external fun nativeRenderFrame(handle: Long, elapsedSeconds: Double)
    external fun nativeResetFrameClock(handle: Long)
    external fun nativeDestroy(handle: Long)
    init { System.loadLibrary("mmdchat") }
}
