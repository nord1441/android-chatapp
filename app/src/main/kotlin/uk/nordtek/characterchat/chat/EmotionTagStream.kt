package uk.nordtek.characterchat.chat

import uk.nordtek.characterchat.avatar.Emotion

/**
 * Strips a leading `[emotion:xxx]` tag from streamed LLM text.
 *
 * Buffers only while the stream start could still become a valid tag; once it cannot,
 * everything buffered is released unchanged. The tag is valid only at the very start
 * (leading whitespace is dropped together with a valid tag, kept otherwise).
 * [Output.emotion] is non-null only once: when the tag is confirmed, or (no tag / unknown
 * start) when the first text is released or the stream finishes, as NEUTRAL.
 */
class EmotionTagStream {
    data class Output(val text: String, val emotion: Emotion?)

    private val buffer = StringBuilder()
    private var decided = false
    private var emotionEmitted = false

    fun push(chunk: String): Output {
        if (decided) return Output(chunk, takeEmotion(chunk.isNotEmpty()))
        buffer.append(chunk)
        return tryDecide() ?: Output("", null)
    }

    fun finish(): Output {
        if (!decided) {
            decided = true
            val text = buffer.toString()
            buffer.clear()
            return Output(text, takeEmotion(true))
        }
        return Output("", null)
    }

    private fun takeEmotion(emit: Boolean): Emotion? {
        if (!emit || emotionEmitted) return null
        emotionEmitted = true
        return Emotion.NEUTRAL
    }

    private fun release(): Output {
        decided = true
        val text = buffer.toString()
        buffer.clear()
        return Output(text, takeEmotion(text.isNotEmpty()))
    }

    private fun tryDecide(): Output? {
        val s = buffer.toString()
        val start = s.indexOfFirst { !it.isWhitespace() }
        if (start < 0) return null // only whitespace so far
        val rest = s.substring(start)
        if (rest.length < PREFIX.length) {
            return if (PREFIX.startsWith(rest, ignoreCase = true)) null else release()
        }
        if (!rest.startsWith(PREFIX, ignoreCase = true)) return release()
        val close = rest.indexOf(']', PREFIX.length)
        if (close < 0) {
            return if (rest.length - PREFIX.length > MAX_VALUE_LENGTH) release() else null
        }
        if (close - PREFIX.length > MAX_VALUE_LENGTH) return release()
        val emotion = Emotion.fromTag(rest.substring(PREFIX.length, close)) ?: Emotion.NEUTRAL
        decided = true
        emotionEmitted = true
        buffer.clear()
        return Output(rest.substring(close + 1), emotion)
    }

    private companion object {
        const val PREFIX = "[emotion:"
        const val MAX_VALUE_LENGTH = 32
    }
}
