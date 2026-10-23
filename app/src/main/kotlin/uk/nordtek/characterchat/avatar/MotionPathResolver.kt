package uk.nordtek.characterchat.avatar

/**
 * Pure resolution of which motion files to actually load, extracted so it can be
 * unit-tested without a filesystem or Android framework. The caller
 * supplies real [exists] / [sample] callbacks.
 */
object MotionPathResolver {

    /**
     * Returns the user [candidates] that exist, in order. If none exist (or the
     * list is empty), returns the bundled [sample] as a single-element list, or
     * an empty list if there is no sample.
     */
    fun resolve(
        candidates: List<String>,
        exists: (String) -> Boolean,
        sample: () -> String?,
    ): List<String> {
        val present = candidates.filter(exists)
        if (present.isNotEmpty()) return present
        return sample()?.let { listOf(it) } ?: emptyList()
    }
}
