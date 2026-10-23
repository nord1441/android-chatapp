package uk.nordtek.characterchat.avatar

/**
 * Produces the `elapsedSeconds` handed to nativeRenderFrame. Guarantees the value is
 * monotonically non-decreasing within one native handle's lifetime and that time spent
 * paused (invisible) is not counted, so native fade timing never sees a jump or a
 * backwards step.
 *
 * Usage: create one per native handle. Call [reset] (together with nativeResetFrameClock)
 * whenever rendering resumes after a pause, then [elapsed] per frame.
 */
class FrameClock(private val nowNs: () -> Long = System::nanoTime) {
    private var originNs = nowNs()
    private var offsetSeconds = 0.0
    private var last = 0.0

    /** Seconds since creation, excluding paused spans; never decreases. */
    fun elapsed(): Double {
        val t = offsetSeconds + (nowNs() - originNs) / 1_000_000_000.0
        if (t > last) last = t
        return last
    }

    /** Call when resuming after a pause: continue from the last value without counting the pause. */
    fun reset() {
        offsetSeconds = last
        originNs = nowNs()
    }
}
