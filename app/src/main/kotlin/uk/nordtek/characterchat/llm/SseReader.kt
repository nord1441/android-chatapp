package uk.nordtek.characterchat.llm

import okio.BufferedSource

/** Minimal Server-Sent Events reader: yields the payload of each `data:` line. */
internal object SseReader {
    /**
     * Lazily reads [source] line by line (handles `\n` and `\r\n`). Comment lines (`:`), blank lines and
     * non-`data` fields are skipped. Ends at end of stream; the caller decides what `[DONE]` means.
     */
    fun dataLines(source: BufferedSource): Sequence<String> = sequence {
        while (true) {
            val line = source.readUtf8Line() ?: break
            if (!line.startsWith("data:")) continue
            val payload = line.substring(5)
            yield(if (payload.startsWith(" ")) payload.substring(1) else payload)
        }
    }
}
