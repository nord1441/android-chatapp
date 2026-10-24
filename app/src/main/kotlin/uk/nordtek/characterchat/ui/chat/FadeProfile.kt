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
        /** Layout B: the overlay spans the bottom ~2/3 of the screen; fully transparent at its top (the face area), opaque from its 25% down, i.e. the lower half of the screen is not faded. */
        val DEFAULT = FadeProfile(
            listOf(FadeStop(0f, 0f), FadeStop(0.10f, 0.30f), FadeStop(0.25f, 1f), FadeStop(1f, 1f)),
        )
    }
}
