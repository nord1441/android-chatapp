package uk.nordtek.characterchat.memory

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import uk.nordtek.characterchat.llm.LlmClient
import uk.nordtek.characterchat.llm.LlmEvent
import uk.nordtek.characterchat.llm.LlmMessage
import uk.nordtek.characterchat.llm.LlmRequest

/** [title] is empty unless a title was requested. Both are raw LLM text: neutralize with [NotionText] before writing. */
data class Summary(val title: String, val text: String)

/**
 * Summarizes ONE exchange with a single tool-less LLM call. Never throws except [CancellationException] when the
 * CALLER is cancelled: no client, timeout, any error (including a foreign CancellationException) or blank output
 * -> null (the caller then uses its fallback).
 */
class Summarizer(private val client: () -> LlmClient?, private val model: () -> String) {

    suspend fun summarize(userText: String, assistantText: String, wantTitle: Boolean): Summary? = try {
        val c = client()
        if (c == null) {
            null
        } else {
            val request = LlmRequest(
                model = model(),
                system = if (wantTitle) SYSTEM_WITH_TITLE else SYSTEM,
                messages = listOf(LlmMessage.User(
                    "ユーザー:\n${userText.cut(MAX_INPUT_CHARS)}\n\nキャラクター:\n${assistantText.cut(MAX_INPUT_CHARS)}",
                )),
                tools = emptyList(),
            )
            val out = withTimeoutOrNull(TIMEOUT_MS) {
                val sb = StringBuilder()
                c.stream(request).collect { if (it is LlmEvent.TextDelta) sb.append(it.text) }
                sb.toString()
            }
            out?.let { parse(it, wantTitle) }
        }
    } catch (e: CancellationException) {
        // Only the caller's own cancellation propagates; a client-internal timeout/cancellation is just a failure.
        if (!currentCoroutineContext().isActive) throw e
        null
    } catch (_: Throwable) {
        null
    }

    private fun parse(raw: String, wantTitle: Boolean): Summary? {
        val lines = raw.lines().map(::cleanLine).filter { it.isNotBlank() }
        if (lines.isEmpty()) return null
        if (!wantTitle) return Summary("", lines.take(MAX_LINES).joinToString("\n"))
        val title = lines.first().cut(MAX_TITLE_CHARS)
        val body = lines.drop(1).take(MAX_LINES)
        return Summary(title, if (body.isEmpty()) lines.first() else body.joinToString("\n"))
    }

    private fun cleanLine(line: String): String = line.trim()
        .replace(BOLD, "")
        .replace(LEADING_MARKS, "")
        .replace(LABEL, "")
        .trim()

    companion object {
        const val MAX_INPUT_CHARS = 2000
        const val TIMEOUT_MS = 30_000L
        private const val MAX_TITLE_CHARS = 20
        private const val MAX_LINES = 3

        private val BOLD = Regex("\\*\\*|__")
        private val LEADING_MARKS = Regex("^(?:#+\\s*|[-*>]\\s+|[・•]\\s*|\\d{1,2}[.)]\\s+)")
        private val LABEL = Regex("^(?:タイトル|要約|題)\\s*[:：]\\s*")

        private const val RULES = "マークダウン、記号の装飾、リンク、URLは使わず、プレーンテキストだけで書いてください。"
        internal const val SYSTEM =
            "あなたは会話の記録係です。次のユーザーとキャラクターの1回のやり取りを、日本語で3行以内の短い要約にしてください。$RULES"
        internal const val SYSTEM_WITH_TITLE =
            "あなたは会話の記録係です。次のユーザーとキャラクターの1回のやり取りについて、" +
                "1行目に20文字以内のタイトル、2行目以降に日本語で3行以内の短い要約を書いてください。$RULES"

        /** First [max] code points. */
        private fun String.cut(max: Int): String =
            if (codePointCount(0, length) <= max) this else substring(0, offsetByCodePoints(0, max))
    }
}
