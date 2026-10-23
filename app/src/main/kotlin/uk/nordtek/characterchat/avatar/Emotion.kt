package uk.nordtek.characterchat.avatar

enum class Emotion {
    NEUTRAL, JOY, SAD, ANGRY, SURPRISED, TROUBLED, SHY;

    /** Lowercase tag as used in LLM output and persisted JSON. */
    val tag: String get() = name.lowercase()

    companion object {
        /** Case-insensitive lookup; unknown tags yield null. */
        fun fromTag(s: String): Emotion? = entries.firstOrNull { it.tag == s.lowercase() }
    }
}
