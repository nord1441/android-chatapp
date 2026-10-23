package uk.nordtek.characterchat.importer

/**
 * Disambiguates a desired file name against a set of already-taken names by
 * inserting "-N" before the extension until the result is unused. Used so that
 * multiple picked motion files that share a display name (e.g. both "motion.vmd")
 * are imported as distinct files instead of silently overwriting each other.
 */
object FileNameDisambiguator {
    fun uniqueName(desired: String, taken: Set<String>): String {
        if (desired !in taken) return desired
        val dot = desired.lastIndexOf('.')
        val base = if (dot > 0) desired.substring(0, dot) else desired
        val ext = if (dot > 0) desired.substring(dot) else ""
        var n = 1
        while (true) {
            val candidate = "$base-$n$ext"
            if (candidate !in taken) return candidate
            n++
        }
    }
}
