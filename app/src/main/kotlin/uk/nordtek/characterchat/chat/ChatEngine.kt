package uk.nordtek.characterchat.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.time.ZonedDateTime
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.llm.LlmClient
import uk.nordtek.characterchat.llm.LlmErrorKind
import uk.nordtek.characterchat.llm.LlmEvent
import uk.nordtek.characterchat.llm.LlmException
import uk.nordtek.characterchat.llm.LlmImage
import uk.nordtek.characterchat.llm.LlmMessage
import uk.nordtek.characterchat.llm.LlmRequest
import uk.nordtek.characterchat.llm.ToolDef
import uk.nordtek.characterchat.mcp.ToolHost
import uk.nordtek.characterchat.mcp.ToolResult

sealed interface ChatEvent {
    data class EmotionDetected(val emotion: Emotion) : ChatEvent
    data class Text(val delta: String) : ChatEvent
    data class ToolRunning(val name: String) : ChatEvent
    data class ToolFinished(val name: String, val isError: Boolean) : ChatEvent
    data class TurnComplete(val assistantText: String, val emotion: Emotion) : ChatEvent
    data class Failed(val error: LlmException) : ChatEvent
}

/**
 * Runs one conversation turn: LLM streaming plus the tool-execution loop.
 *
 * Event contract: [ChatEvent.EmotionDetected] (at most once per turn) precedes the first
 * [ChatEvent.Text]; text never contains the emotion tag; the flow ends with exactly one of
 * [ChatEvent.TurnComplete] or [ChatEvent.Failed] and never throws (except cancellation).
 *
 * Emotion: every LLM round gets its own [EmotionTagStream], so a leading tag is stripped in
 * any round, but only the first emotion of the turn is reported (a confirmed tag, or NEUTRAL
 * when untagged text is shown first). Text written before a tool call is shown and is part of
 * the turn's assistant text.
 *
 * Round cap: at most [MAX_TOOL_ROUNDS] tool-execution rounds per turn. If the model still asks
 * for tools after that, one final LLM call is made with the same tools (strict providers such as
 * Anthropic reject tool history without tool definitions) and [FINAL_ANSWER_ADDENDUM] appended to
 * the system prompt; tool calls in that final response are ignored. If the whole turn then has no text,
 * [FALLBACK_REPLY] is shown (emotion TROUBLED unless one was already reported), so a capped
 * turn never completes with an empty reply.
 *
 * Nothing is persisted here; the caller persists from [ChatEvent.TurnComplete].
 */
class ChatEngine(
    private val client: () -> LlmClient?,
    private val tools: ToolHost,
    private val historyTurns: Int = 20,
    private val notionDatabaseId: () -> String? = { null },
    /** The device's current date and time; read once per turn for the system prompt (tests pass a fixed one). */
    private val now: () -> ZonedDateTime = { ZonedDateTime.now() },
) {
    init {
        require(historyTurns >= 0) { "historyTurns must be >= 0" }
    }

    /** [userImages] are this turn's photos; they go into the final user message (images before text). */
    fun send(
        character: Character, history: List<LlmMessage>, userText: String, model: String,
        userImages: List<LlmImage> = emptyList(),
    ): Flow<ChatEvent> = flow {
        val llm = client() ?: throw LlmException(LlmErrorKind.INVALID_KEY, "APIキーが設定されていません")
        diag("turn start: model=$model")
        val offered = if (llm.capabilities.tools) listToolsSafely() else emptyList()
        diag("tools listed: ${offered.size}")
        val system = PromptBuilder.system(character, notionDatabaseId(), toolsAvailable = offered.isNotEmpty())
        val stamped = PromptBuilder.timeNote(now()) + "\n" + userText
        val messages = (trimHistory(history) + LlmMessage.User(stamped, userImages)).toMutableList()
        val turn = TurnState(this)

        var toolRounds = 0
        var emptyAfterTools = false // the model answered a tool result with nothing: ask once more for a text answer
        while (true) {
            val forced = toolRounds == MAX_TOOL_ROUNDS || emptyAfterTools // final call: tools kept, told to answer in text
            val tagStream = EmotionTagStream()
            val roundText = StringBuilder()
            val calls = mutableListOf<LlmEvent.ToolCall>()
            val roundSystem = if (forced) system + "\n\n" + FINAL_ANSWER_ADDENDUM else system
            diag("round ${toolRounds + 1}: request (forced=$forced)")
            llm.stream(LlmRequest(model, roundSystem, messages.toList(), offered)).collect { event ->
                when (event) {
                    is LlmEvent.TextDelta -> turn.show(tagStream.push(event.text), roundText, fromFinish = false)
                    is LlmEvent.ToolCall -> calls += event
                    is LlmEvent.Done -> Unit
                }
            }
            turn.show(tagStream.finish(), roundText, fromFinish = true)

            if (forced) {
                if (turn.text.isEmpty()) turn.fallback()
                break
            }
            if (calls.isEmpty() || offered.isEmpty()) {
                if (turn.text.isEmpty() && toolRounds > 0) { emptyAfterTools = true; continue }
                if (turn.text.isEmpty()) turn.fallback()
                break
            }
            toolRounds++
            messages += LlmMessage.Assistant(roundText.toString(), calls.toList())
            for (call in calls) { // ids may repeat across rounds: results are paired per call, never via a map
                emit(ChatEvent.ToolRunning(call.name))
                val result = execute(call, offered)
                emit(ChatEvent.ToolFinished(call.name, result.isError))
                messages += LlmMessage.ToolResult(call.id, call.name, result.content, result.isError)
            }
        }
        emit(ChatEvent.TurnComplete(turn.text.toString(), turn.emotion ?: Emotion.NEUTRAL))
    }.catch { e ->
        if (e is CancellationException) throw e
        emit(ChatEvent.Failed(sanitize(e)))
    }

    private class TurnState(private val out: FlowCollector<ChatEvent>) {
        val text = StringBuilder()
        var emotion: Emotion? = null

        suspend fun show(o: EmotionTagStream.Output, roundText: StringBuilder, fromFinish: Boolean) {
            // finish() reports NEUTRAL even for an empty round; only count it when text comes with it
            val candidate = o.emotion?.takeIf { !fromFinish || o.text.isNotEmpty() }
            if (emotion == null && (candidate != null || o.text.isNotEmpty())) {
                val e = candidate ?: Emotion.NEUTRAL
                emotion = e
                out.emit(ChatEvent.EmotionDetected(e))
            }
            if (o.text.isNotEmpty()) {
                // text of a later round is separated from the earlier rounds' text by a newline
                val sep = if (roundText.isEmpty() && text.isNotEmpty()) "\n" else ""
                out.emit(ChatEvent.Text(sep + o.text))
                roundText.append(o.text)
                text.append(sep + o.text)
            }
        }

        suspend fun fallback() {
            if (emotion == null) {
                emotion = Emotion.TROUBLED
                out.emit(ChatEvent.EmotionDetected(Emotion.TROUBLED))
            }
            out.emit(ChatEvent.Text(FALLBACK_REPLY))
            text.append(FALLBACK_REPLY)
        }
    }

    private suspend fun listToolsSafely(): List<ToolDef> = try {
        tools.listTools()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        emptyList() // MCP trouble must not stop the chat: continue without tools
    }

    private suspend fun execute(call: LlmEvent.ToolCall, offered: List<ToolDef>): ToolResult {
        if (offered.none { it.name == call.name }) return ToolResult("未知のツールです", isError = true)
        if (!isJsonObject(call.argsJson)) return ToolResult("引数が不正です", isError = true)
        return try {
            tools.call(call.name, call.argsJson).also { diag("tool ${call.name}: args=${call.argsJson.length}B result=${it.content.length}B error=${it.isError}") }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            ToolResult("ツールの実行に失敗しました", isError = true) // exception text may carry secrets
        }
    }

    private fun diag(message: String) {
        try { android.util.Log.i("ChatEngine", message) } catch (_: Throwable) { }
    }

    private fun isJsonObject(s: String): Boolean =
        try { Json.parseToJsonElement(s) is JsonObject } catch (_: Exception) { false }

    /** Keeps the last [historyTurns] turns; a turn starts at a User message, so orphans before the first User are dropped. */
    private fun trimHistory(history: List<LlmMessage>): List<LlmMessage> {
        val starts = history.indices.filter { history[it] is LlmMessage.User }
        val from = starts.takeLast(historyTurns).firstOrNull() ?: return emptyList()
        return history.subList(from, history.size)
    }

    private fun sanitize(e: Throwable): LlmException =
        e as? LlmException ?: LlmException(LlmErrorKind.OTHER, "予期しないエラー") // never the original message/cause

    companion object {
        /** Maximum tool-execution rounds per turn (LLM calls: up to this + 1). */
        const val MAX_TOOL_ROUNDS = 8
        /** Appended to the system prompt of the final post-cap call only. */
        const val FINAL_ANSWER_ADDENDUM = "これ以上ツールは使えません。ここまでの結果だけで、キャラクターとして返事を文章で答えてください。"
        /** Shown when a tool-capped turn produced no text at all. */
        const val FALLBACK_REPLY = "うまく答えを出せなかったよ。もう一度聞いてくれる？"
    }
}
