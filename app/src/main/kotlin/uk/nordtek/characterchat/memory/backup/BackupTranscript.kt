package uk.nordtek.characterchat.memory.backup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Lossless text format for the chat backup page body. Pure Kotlin (no Android / Room).
 *
 * Notion Markdown-parses plain text, so everything is written inside fenced code blocks (fixed language
 * name; the language Notion returns is normalised and ignored). One JSON object per line:
 * `{"seq":0,"p":0,"n":1,"role":"user","text":"...","emotion":null,"at":123,"llm":null}`.
 * Backtick, `<`, `>`, `&` and every control char (incl. CR, LF, U+2028/9) are written as `\uXXXX`, so a line
 * never holds a raw newline or backtick and a fixed 3-backtick fence can never be closed by the content.
 * Text is split into parts (`p` of `n`) so that every emitted JSON line, measured AFTER escaping and including
 * emotion / llm, is at most [MAX_LINE_CHARS] characters. [header] is the first block (version + syncId);
 * every append is a separate block, and [decode] reads every code block in order, ignoring all other text.
 *
 * The page is UNTRUSTED (it can be edited in Notion): [decode] never throws and returns [Decoded.Rejected]
 * instead of any partial result.
 */
object BackupTranscript {
    const val VERSION = 1

    /** Max length of one emitted JSON line, escapes included (conservative; Notion showed no cap up to 5000). */
    const val MAX_LINE_CHARS = 1500
    const val MAX_EMOTION_CHARS = 64
    const val MAX_LLM_CHARS = 256

    /** Smallest escaped text budget a line must leave; guards pathological emotion / llm that eat the line. */
    private const val MIN_TEXT_BUDGET = 100
    private const val PART_CHARS = MAX_LINE_CHARS
    private const val LANG = "txt"
    private const val SEQ_FACTOR = 4

    /** Appended to a message that was cut to [Limits.maxMessageChars] by [fitText]. */
    const val TRUNCATION_MARKER = "…（長すぎるため省略）"

    /**
     * [text] unchanged when it is within [Limits.maxMessageChars] (default limits), otherwise cut (never splitting a
     * surrogate pair) and ended with [TRUNCATION_MARKER] so that the result is still within the limit.
     */
    fun fitText(text: String): String {
        val max = Limits().maxMessageChars
        if (text.length <= max) return text
        return cutUnits(text, max - TRUNCATION_MARKER.length) + TRUNCATION_MARKER
    }

    /**
     * Cuts [emotion] to [MAX_EMOTION_CHARS] and [llm] to [MAX_LLM_CHARS] UTF-16 units, then [llm] by its ESCAPED width
     * so that [encode] accepts the pair for any seq / createdAt (never splitting a surrogate pair).
     */
    fun fitLabels(emotion: String?, llm: String?): Pair<String?, String?> {
        val e = emotion?.let { cutUnits(it, MAX_EMOTION_CHARS) }
        val l = llm?.let { cutUnits(it, MAX_LLM_CHARS) } ?: return e to null
        val fixed = lineJson(Int.MAX_VALUE, WORST_INT, WORST_INT, "assistant", "\"\"", e, Long.MIN_VALUE, null, "0".repeat(HASH_CHARS)).length - "null".length
        val room = MAX_LINE_CHARS - MIN_TEXT_BUDGET - fixed - 2 // the llm's quotes
        return e to cutEscaped(l, maxOf(room, 0))
    }

    /** At most [max] UTF-16 units, never splitting a surrogate pair. */
    internal fun cutUnits(s: String, max: Int): String {
        if (s.length <= max) return s
        val end = if (max > 0 && s[max - 1].isHighSurrogate() && s[max].isLowSurrogate()) max - 1 else max
        return s.substring(0, end)
    }

    /** The longest prefix of [s] whose escaped width (as [quote] writes it, quotes excluded) is at most [max]. */
    private fun cutEscaped(s: String, max: Int): String {
        var size = 0
        var i = 0
        while (i < s.length) {
            val pair = s[i].isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate()
            val w = if (pair) 2 else escapedWidth(s[i])
            if (size + w > max) break
            size += w
            i += if (pair) 2 else 1
        }
        return s.substring(0, i)
    }

    /**
     * [prevHash] chains a line to the one before it: null = a line written before chains existed (not checked), "" = the
     * first message, otherwise [chainHash] of the previous message. A reader drops lines whose chain does not fit what it
     * already accepted, so a stale writer's continuation never joins another writer's history.
     */
    data class Line(
        val seq: Int, val role: String, val text: String, val emotion: String?, val createdAt: Long, val llmLabel: String?,
        val prevHash: String? = null,
    )

    /** Short fingerprint of a message (seq, role, time, text) for the next line's [Line.prevHash]; labels are not part of it. */
    fun chainHash(line: Line): String {
        val d = java.security.MessageDigest.getInstance("SHA-256")
            .digest("${line.seq}\n${line.role}\n${line.createdAt}\n${line.text}".toByteArray(Charsets.UTF_8))
        return d.take(HASH_BYTES).joinToString("") { "%02x".format(it) }
    }

    private const val HASH_BYTES = 6
    private const val HASH_CHARS = HASH_BYTES * 2

    data class Limits(val maxMessages: Int = 20_000, val maxMessageChars: Int = 200_000, val maxTotalChars: Int = 8_000_000)

    enum class Reject { UNKNOWN_VERSION, CORRUPT, TOO_LARGE }

    sealed interface Decoded {
        /** [lines] are in ascending seq order with duplicate seqs removed (first complete copy wins). */
        data class Ok(val syncId: String, val lines: List<Line>) : Decoded
        data class Rejected(val reason: Reject) : Decoded
    }

    private val roles = setOf("user", "assistant")

    /** First block of the page body: format version and syncId. */
    fun header(syncId: String): String = block(listOf("{\"v\":$VERSION,\"sync\":${quote(syncId)}}"))

    /** Body to append: one code block holding one JSON line per message part; "" for no lines. */
    fun encode(lines: List<Line>): String {
        val out = ArrayList<String>()
        val limits = Limits()
        for (l in lines) {
            require(l.role in roles) { "role must be user or assistant" }
            require(l.seq >= 0) { "seq must not be negative" }
            require(l.text.length <= limits.maxMessageChars) { "text too long" }
            require((l.emotion?.length ?: 0) <= MAX_EMOTION_CHARS) { "emotion too long" }
            require((l.llmLabel?.length ?: 0) <= MAX_LLM_CHARS) { "llm label too long" }
            require((l.prevHash?.length ?: 0) <= HASH_CHARS) { "prev hash too long" }
            fun format(p: String, n: String, text: String) = lineJson(l.seq, p, n, l.role, text, l.emotion, l.createdAt, l.llmLabel, l.prevHash)
            // worst-case digits for p / n so the budget holds for any part count
            val budget = MAX_LINE_CHARS - format(WORST_INT, WORST_INT, "\"\"").length
            require(budget >= MIN_TEXT_BUDGET) { "emotion / llm label leave no room in the line" }
            val parts = split(l.text, budget)
            parts.forEachIndexed { p, t -> out += format(p.toString(), parts.size.toString(), quote(t)) }
        }
        return if (out.isEmpty()) "" else block(out)
    }

    private const val WORST_INT = "2147483647"

    private fun lineJson(seq: Int, p: String, n: String, role: String, textJson: String, emotion: String?, at: Long, llm: String?, prevHash: String?) =
        "{\"seq\":$seq,\"p\":$p,\"n\":$n,\"role\":${quote(role)},\"text\":$textJson," +
            "\"emotion\":${quoteOrNull(emotion)},\"at\":$at,\"llm\":${quoteOrNull(llm)}" +
            (if (prevHash != null) ",\"h\":${quote(prevHash)}" else "") + "}"

    fun decode(pageContent: String, limits: Limits = Limits()): Decoded =
        try {
            decodeUnsafe(pageContent, limits)
        } catch (e: Rejection) {
            Decoded.Rejected(e.reason)
        } catch (e: Exception) {
            Decoded.Rejected(Reject.CORRUPT)
        } catch (e: StackOverflowError) {
            Decoded.Rejected(Reject.CORRUPT)
        }

    private class Rejection(val reason: Reject) : RuntimeException(null, null, false, false)

    private fun reject(reason: Reject): Nothing = throw Rejection(reason)

    private class Group(val n: Int, val role: String, val emotion: String?, val at: Long, val llm: String?, val prevHash: String?) {
        val parts = HashMap<Int, String>()
    }

    private fun decodeUnsafe(pageContent: String, limits: Limits): Decoded {
        if (pageContent.length.toLong() > limits.maxTotalChars.toLong() * 8 + 1_000_000) reject(Reject.TOO_LARGE)
        val blocks = codeBlocks(pageContent)
        if (blocks.isEmpty()) reject(Reject.CORRUPT)

        val headerLines = blocks[0]
        if (headerLines.isEmpty()) reject(Reject.CORRUPT)
        val h = parseObject(headerLines[0])
        // version first: a future header may have any other shape
        val v = h.primitive("v")?.takeIf { !it.isString }?.content ?: reject(Reject.CORRUPT)
        if (!VERSION_DIGITS.matches(v)) reject(Reject.CORRUPT)
        if (v.startsWith('-')) reject(Reject.CORRUPT)
        val digits = v.trimStart('0')
        if (digits.length > 1 || (digits.length == 1 && digits[0].digitToInt() > VERSION)) reject(Reject.UNKNOWN_VERSION)
        if (digits.isEmpty()) reject(Reject.CORRUPT)
        if (headerLines.size != 1) reject(Reject.CORRUPT)
        val sync = h.string("sync") ?: reject(Reject.CORRUPT)

        val maxLines = 2L * (limits.maxMessages.toLong() + limits.maxTotalChars / PART_CHARS + 1)
        var lineCount = 0L
        var total = 0L
        val done = HashMap<Int, Line>()
        val pending = HashMap<Int, Group>()

        for (b in 1 until blocks.size) for (raw in blocks[b]) {
            if (++lineCount > maxLines) reject(Reject.TOO_LARGE)
            val o = parseObject(raw)
            val seq = o.int("seq")
            val p = o.int("p")
            val n = o.int("n")
            val role = o.string("role") ?: reject(Reject.CORRUPT)
            val text = o.string("text") ?: reject(Reject.CORRUPT)
            val emotion = o.stringOrNull("emotion")
            val at = o.long("at")
            val llm = o.stringOrNull("llm")
            val prevHash = if ("h" in o) (o.string("h") ?: reject(Reject.CORRUPT)) else null
            if (role !in roles) reject(Reject.CORRUPT)
            if (seq < 0 || seq.toLong() > limits.maxMessages.toLong() * SEQ_FACTOR) reject(Reject.CORRUPT)
            if (n < 1 || p < 0 || p >= n) reject(Reject.CORRUPT)
            if (n > maxOf(limits.maxMessageChars, 1)) reject(Reject.TOO_LARGE)
            if (text.length > limits.maxMessageChars) reject(Reject.TOO_LARGE)
            if ((emotion?.length ?: 0) > MAX_EMOTION_CHARS || (llm?.length ?: 0) > MAX_LLM_CHARS) reject(Reject.TOO_LARGE)
            if (seq in done) continue // retry wrote this message again: first complete copy wins
            if (prevHash != null && prevHash.length > HASH_CHARS) reject(Reject.CORRUPT)
            // a chained line that does not continue what was accepted so far belongs to a stale writer: never read it
            if (prevHash != null && !chainFits(seq, prevHash, done)) continue

            val g = pending.getOrPut(seq) { Group(n, role, emotion, at, llm, prevHash) }
            if (g.n != n || g.role != role || g.emotion != emotion || g.at != at || g.llm != llm) reject(Reject.CORRUPT)
            g.parts.putIfAbsent(p, text)
            if (g.parts.size == n) {
                val sb = StringBuilder()
                for (i in 0 until n) sb.append(g.parts.getValue(i))
                if (sb.length > limits.maxMessageChars) reject(Reject.TOO_LARGE)
                total += sb.length + (emotion?.length ?: 0) + (llm?.length ?: 0)
                if (total > limits.maxTotalChars) reject(Reject.TOO_LARGE)
                pending.remove(seq)
                done[seq] = Line(seq, role, sb.toString(), emotion, at, llm, g.prevHash)
                if (done.size > limits.maxMessages) reject(Reject.TOO_LARGE)
            }
        }
        if (pending.isNotEmpty()) reject(Reject.CORRUPT)
        return Decoded.Ok(sync, done.values.sortedBy { it.seq })
    }

    private fun chainFits(seq: Int, prevHash: String, done: Map<Int, Line>): Boolean =
        if (seq == 0) prevHash.isEmpty() else done[seq - 1]?.let { chainHash(it) == prevHash } ?: false

    /** Bodies (non-blank lines) of every fenced code block after `<content>` (or of the whole text). */
    private fun codeBlocks(page: String): List<List<String>> {
        val start = page.lastIndexOf("<content>")
        var text = if (start >= 0) page.substring(start + "<content>".length) else page
        // our own content never holds '<', so the first closing marker ends the body; what follows is untrusted
        // Notion output (e.g. the schema section) that must not be scanned for fences
        if (start >= 0) text = text.substringBefore("</content>")
        val blocks = ArrayList<List<String>>()
        var current: ArrayList<String>? = null
        var fenceLen = 0
        for (raw in text.split('\n')) {
            val line = raw.trimEnd('\r')
            val cur = current
            if (cur == null) {
                val open = OPEN_FENCE.matchEntire(line) ?: continue
                fenceLen = open.groupValues[1].length
                current = ArrayList()
            } else {
                val close = CLOSE_FENCE.matchEntire(line)
                if (close != null && close.groupValues[1].length >= fenceLen) {
                    blocks += cur
                    current = null
                } else if (line.isNotBlank()) {
                    cur += line.trim()
                }
            }
        }
        if (current != null) reject(Reject.CORRUPT) // unterminated fence: truncated page
        return blocks
    }

    private val VERSION_DIGITS = Regex("-?[0-9]+")
    private val OPEN_FENCE = Regex(" {0,3}(`{3,})[^`]*")
    private val CLOSE_FENCE = Regex(" {0,3}(`{3,})[ \t]*")

    private fun parseObject(s: String): JsonObject =
        Json.parseToJsonElement(s) as? JsonObject ?: reject(Reject.CORRUPT)

    private fun JsonObject.primitive(key: String): JsonPrimitive? = this[key] as? JsonPrimitive

    private fun JsonObject.int(key: String): Int =
        primitive(key)?.takeIf { !it.isString }?.content?.toIntOrNull() ?: reject(Reject.CORRUPT)

    private fun JsonObject.long(key: String): Long =
        primitive(key)?.takeIf { !it.isString }?.content?.toLongOrNull() ?: reject(Reject.CORRUPT)

    private fun JsonObject.string(key: String): String? = primitive(key)?.takeIf { it.isString }?.content

    private fun JsonObject.stringOrNull(key: String): String? {
        val v = this[key] ?: reject(Reject.CORRUPT)
        if (v is JsonNull) return null
        return string(key) ?: reject(Reject.CORRUPT)
    }

    private fun block(bodyLines: List<String>): String = "```$LANG\n${bodyLines.joinToString("\n")}\n```"

    /**
     * Splits [text] into parts whose ESCAPED length is at most [budget]; never cuts a surrogate pair.
     * "" is one empty part.
     */
    private fun split(text: String, budget: Int): List<String> {
        if (text.isEmpty()) return listOf("")
        val parts = ArrayList<String>()
        var start = 0
        var size = 0
        var i = 0
        while (i < text.length) {
            val pair = text[i].isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()
            val unit = if (pair) 2 else 1
            val w = if (pair) 2 else escapedWidth(text[i])
            if (size + w > budget) {
                parts += text.substring(start, i)
                start = i
                size = 0
            }
            size += w
            i += unit
        }
        parts += text.substring(start)
        return parts
    }

    private fun needsEscape(c: Char) =
        c < ' ' || c == '\u007f' || c == '\u2028' || c == '\u2029' || c == '`' || c == '<' || c == '>' || c == '&' || c.isSurrogate()

    private fun escapedWidth(c: Char) = if (c == '"' || c == '\\') 2 else if (needsEscape(c)) 6 else 1

    private fun quoteOrNull(s: String?): String = if (s == null) "null" else quote(s)

    private fun quote(s: String): String {
        val sb = StringBuilder(s.length + 2).append('"')
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate()) {
                sb.append(c).append(s[i + 1])
                i += 2
                continue
            }
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                needsEscape(c) -> sb.append("\\u").append(String.format("%04x", c.code))
                else -> sb.append(c)
            }
            i++
        }
        return sb.append('"').toString()
    }
}
