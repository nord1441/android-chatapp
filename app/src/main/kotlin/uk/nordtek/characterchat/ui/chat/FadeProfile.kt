package uk.nordtek.characterchat.ui.chat

data class FadeStop(val position: Float, val alpha: Float)

/**
 * Vertical opacity profile of the chat history: position 0 = top edge of the overlay, 1 = bottom. Older messages
 * (higher up) are progressively more transparent. Pure data so it can be unit tested; the screen turns it into a
 * gradient mask.
 */
class FadeProfile(val stops: List<FadeStop>) {
    init {
        require(stops.size >= 2) { "need at least two stops" }
        require(stops.zipWithNext().all { (a, b) -> a.position < b.position }) { "stops must be sorted by position" }
    }

    /** Linear interpolation, clamped outside the first/last stop. */
    fun alphaAt(fraction: Float): Float {
        val f = fraction
        val first = stops.first()
        val last = stops.last()
        if (f <= first.position) return first.alpha
        if (f >= last.position) return last.alpha
        val i = stops.indexOfFirst { it.position >= f }
        val a = stops[i - 1]
        val b = stops[i]
        val t = (f - a.position) / (b.position - a.position)
        return a.alpha + (b.alpha - a.alpha) * t
    }

    /** [alphaAt] blended toward fully opaque by [opaque] (0 = this profile, 1 = no fade): used for the reading mode. */
    fun alphaAt(fraction: Float, opaque: Float): Float {
        val a = alphaAt(fraction)
        return a + (1f - a) * opaque.coerceIn(0f, 1f)
    }

    companion object {
        /** Layout B: top fully transparent, ~25% -> 25%, ~55% -> 70%, ~80% -> opaque. */
        val DEFAULT = FadeProfile(
            listOf(FadeStop(0f, 0f), FadeStop(0.25f, 0.25f), FadeStop(0.55f, 0.70f), FadeStop(0.80f, 1f), FadeStop(1f, 1f)),
        )
    }
}
