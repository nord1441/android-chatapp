package uk.nordtek.characterchat.voice

enum class VoiceKeyword { SEND, END }

/** [text] is the utterance without its trailing keyword (and without surrounding spaces/punctuation). */
data class ParsedUtterance(val text: String, val keyword: VoiceKeyword?)

private val SEND_WORDS = listOf("どうぞ", "ドウゾ")
private val END_WORDS = listOf("以上")
private const val TRIM_CHARS = " \t　。、．，！？!?.,"

private fun String.trimNoise(): String = trim { it in TRIM_CHARS }

/** A keyword counts only at the end of the recognition result; anywhere else it is an ordinary word. */
fun parseUtterance(raw: String): ParsedUtterance {
    val s = raw.trimNoise()
    SEND_WORDS.firstOrNull { s.endsWith(it) }?.let { return ParsedUtterance(s.removeSuffix(it).trimNoise(), VoiceKeyword.SEND) }
    END_WORDS.firstOrNull { s.endsWith(it) }?.let { return ParsedUtterance(s.removeSuffix(it).trimNoise(), VoiceKeyword.END) }
    return ParsedUtterance(s, null)
}
