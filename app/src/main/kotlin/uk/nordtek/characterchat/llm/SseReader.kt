package uk.nordtek.characterchat.llm

import okio.BufferedSource

/**
 * Thrown by [SseReader.dataLines] when a line or the whole stream exceeds its byte limit.
 * Deliberately NOT an IOException so network-error mapping (NETWORK / "ネットワークエラー") does not swallow it:
 * the LLM path maps it to LlmException(OTHER, "応答が大きすぎます"), the MCP path to McpResponseTooLargeException.
 */
internal class SseLimitExceededException : RuntimeException("SSE limit exceeded")

/** Minimal Server-Sent Events reader: yields the payload of each `data:` line. */
internal object SseReader {
    const val DEFAULT_MAX_LINE_BYTES = 8L * 1024 * 1024

    /**
     * Lazily reads [source] line by line (handles `\n` and `\r\n`). Comment lines (`:`), blank lines and
     * non-`data` fields are skipped. Ends at end of stream; the caller decides what `[DONE]` means.
     * A line longer than [maxLineBytes], or more than [maxTotalBytes] consumed overall, throws
     * [SseLimitExceededException] before unbounded memory is buffered.
     */
    fun dataLines(
        source: BufferedSource,
        maxLineBytes: Long = DEFAULT_MAX_LINE_BYTES,
        maxTotalBytes: Long = Long.MAX_VALUE,
    ): Sequence<String> = sequence {
        var total = 0L
        while (true) {
            val line = readLine(source, maxLineBytes) ?: break
            total += line.length + 1
            if (total > maxTotalBytes) throw SseLimitExceededException()
            if (!line.startsWith("data:")) continue
            val payload = line.substring(5)
            yield(if (payload.startsWith(" ")) payload.substring(1) else payload)
        }
    }

    private fun readLine(source: BufferedSource, max: Long): String? {
        // Window of max+2 bytes leaves room for the "\r" of a "\r\n" terminator on a line of exactly max bytes.
        val nl = source.indexOf('\n'.code.toByte(), 0, max + 2)
        if (nl >= 0) {
            val raw = source.readUtf8(nl)
            source.skip(1)
            val line = raw.removeSuffix("\r")
            if (line.length > max) throw SseLimitExceededException()
            return line
        }
        if (source.request(max + 1)) throw SseLimitExceededException()
        if (source.exhausted()) return null
        return source.readUtf8().removeSuffix("\r")
    }
}
