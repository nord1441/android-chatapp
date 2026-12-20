package uk.nordtek.characterchat.chat

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.character.Transform
import uk.nordtek.characterchat.llm.LlmCapabilities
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
import java.time.ZoneId
import java.time.ZonedDateTime

class FakeLlmClient(
    tools: Boolean = true,
    images: Boolean = false,
    private val script: (callIndex: Int) -> Flow<LlmEvent>,
) : LlmClient {
    constructor(tools: Boolean = true, responses: List<List<LlmEvent>>, images: Boolean = false) :
        this(tools, images, { i -> flow { responses[i].forEach { emit(it) } } })

    override val capabilities = LlmCapabilities(streaming = true, tools = tools, images = images)
    val requests = mutableListOf<LlmRequest>()
    override fun stream(request: LlmRequest): Flow<LlmEvent> {
        requests += request
        return script(requests.size - 1)
    }
    override suspend fun listModels(): List<String> = emptyList()
}

class FakeToolHost(
    private val defs: List<ToolDef> = listOf(ToolDef("notion_search", "検索", "{}")),
    private val handler: suspend (String, String) -> ToolResult = { _, _ -> ToolResult("result", false) },
) : ToolHost {
    var listCalls = 0
    var listError: Throwable? = null
    val calls = mutableListOf<Pair<String, String>>()
    override suspend fun listTools(): List<ToolDef> {
        listCalls++
        listError?.let { throw it }
        return defs
    }
    override suspend fun call(name: String, argsJson: String): ToolResult {
        calls += name to argsJson
        return handler(name, argsJson)
    }
}

class ChatEngineTest {
    private val fixedNow = ZonedDateTime.of(2026, 11, 14, 14, 5, 0, 0, ZoneId.of("Asia/Tokyo"))

    /** What the engine sends for this turn's user message. */
    private fun sent(text: String, images: List<LlmImage> = emptyList()) =
        LlmMessage.User(PromptBuilder.timeNote(fixedNow) + "\n" + text, images)

    private val character = Character(
        id = 1, displayName = "ミク", modelPmx = null, persona = "明るい",
        idleVmds = emptyList(), emotionMap = emptyMap(), transform = Transform(0f, 0f, 1f, 0f),
    )

    private fun text(s: String) = LlmEvent.TextDelta(s)
    private fun call(id: String, name: String = "notion_search", args: String = "{\"q\":\"x\"}") = LlmEvent.ToolCall(id, name, args)
    private val done = LlmEvent.Done("end")

    private suspend fun ChatEngine.run(history: List<LlmMessage> = emptyList(), user: String = "こんにちは") =
        send(character, history, user, "m").toList()

    @Test fun plainReplyWithChunkedTag() = runTest {
        val client = FakeLlmClient(responses = listOf(listOf(text("[emotion:"), text("joy]やあ"), done)))
        val events = ChatEngine({ client }, FakeToolHost(), now = { fixedNow }).run()
        assertEquals(
            listOf(ChatEvent.EmotionDetected(Emotion.JOY), ChatEvent.Text("やあ"), ChatEvent.TurnComplete("やあ", Emotion.JOY)),
            events,
        )
        val req = client.requests.single()
        assertEquals("m", req.model)
        assertEquals(listOf(sent("こんにちは")), req.messages)
        assertTrue(req.system.contains("明るい"))
    }

    @Test fun userImagesGoToLastUserMessage() = runTest {
        val img = LlmImage("image/jpeg", "QUJD")
        val client = FakeLlmClient(responses = listOf(listOf(text("[emotion:joy]いいね"), done)))
        val history = listOf(LlmMessage.User("前"), LlmMessage.Assistant("[emotion:joy]うん", emptyList()))
        ChatEngine({ client }, FakeToolHost(), now = { fixedNow }).send(character, history, "見て", "m", userImages = listOf(img)).toList()
        val msgs = client.requests.single().messages
        assertEquals(sent("見て", listOf(img)), msgs.last())
        assertEquals(LlmMessage.User("前"), msgs.first())
    }

    @Test fun noTagYieldsNeutralBeforeFirstText() = runTest {
        val client = FakeLlmClient(responses = listOf(listOf(text("やあ"), text("!"), done)))
        val events = ChatEngine({ client }, FakeToolHost(), now = { fixedNow }).run()
        assertEquals(
            listOf(
                ChatEvent.EmotionDetected(Emotion.NEUTRAL), ChatEvent.Text("やあ"), ChatEvent.Text("!"),
                ChatEvent.TurnComplete("やあ!", Emotion.NEUTRAL),
            ),
            events,
        )
    }

    @Test fun toolCallSignatureIsReplayedUnchanged() = runTest {
        val c = LlmEvent.ToolCall("c1", "notion_search", "{\"q\":\"x\"}", "SIG")
        val client = FakeLlmClient(responses = listOf(listOf(c, done), listOf(text("[emotion:joy]ok"), done)))
        ChatEngine({ client }, FakeToolHost(), now = { fixedNow }).run()
        val replayed = (client.requests[1].messages[1] as LlmMessage.Assistant).toolCalls.single()
        assertEquals("SIG", replayed.signature)
        assertEquals(c, replayed)
    }

    @Test fun textOfSeparateRoundsIsJoinedWithANewline() = runTest {
        val client = FakeLlmClient(responses = listOf(listOf(text("[emotion:joy]調べるね"), call("c1"), done), listOf(text("見つけた"), done)))
        val events = ChatEngine({ client }, FakeToolHost(), now = { fixedNow }).run()
        assertEquals(ChatEvent.TurnComplete("調べるね\n見つけた", Emotion.JOY), events.last())
        assertEquals(listOf("調べるね", "\n見つけた"), events.filterIsInstance<ChatEvent.Text>().map { it.delta })
    }

    @Test fun toolCallRoundTrip() = runTest {
        val c = call("c1")
        val client = FakeLlmClient(responses = listOf(listOf(c, done), listOf(text("[emotion:joy]見つけた"), done)))
        val host = FakeToolHost()
        val events = ChatEngine({ client }, host, now = { fixedNow }).run()
        assertEquals(
            listOf(
                ChatEvent.ToolRunning("notion_search"), ChatEvent.ToolFinished("notion_search", false),
                ChatEvent.EmotionDetected(Emotion.JOY), ChatEvent.Text("見つけた"),
                ChatEvent.TurnComplete("見つけた", Emotion.JOY),
            ),
            events,
        )
        assertEquals(listOf("notion_search" to "{\"q\":\"x\"}"), host.calls)
        assertEquals(1, host.listCalls)
        assertEquals(2, client.requests.size)
        assertEquals(host.listTools(), client.requests[0].tools)
        assertEquals(
            listOf(
                sent("こんにちは"),
                LlmMessage.Assistant("", listOf(c)),
                LlmMessage.ToolResult("c1", "notion_search", "result", false),
            ),
            client.requests[1].messages,
        )
    }

    @Test fun multipleCallsInOneRoundExecutedInOrder() = runTest {
        val a = call("a", args = "{\"q\":\"1\"}")
        val b = call("b", args = "{\"q\":\"2\"}")
        val client = FakeLlmClient(responses = listOf(listOf(a, b, done), listOf(text("ok"), done)))
        val host = FakeToolHost(handler = { _, args -> ToolResult("r$args", false) })
        ChatEngine({ client }, host, now = { fixedNow }).run()
        assertEquals(listOf("notion_search" to "{\"q\":\"1\"}", "notion_search" to "{\"q\":\"2\"}"), host.calls)
        val msgs = client.requests[1].messages
        assertEquals(LlmMessage.Assistant("", listOf(a, b)), msgs[1])
        assertEquals(LlmMessage.ToolResult("a", "notion_search", "r{\"q\":\"1\"}", false), msgs[2])
        assertEquals(LlmMessage.ToolResult("b", "notion_search", "r{\"q\":\"2\"}", false), msgs[3])
    }

    @Test fun repeatedCallIdsAcrossRoundsAreKeptPerCall() = runTest {
        val first = call("notion_search_0", args = "{\"q\":\"1\"}")
        val second = call("notion_search_0", args = "{\"q\":\"2\"}")
        val client = FakeLlmClient(responses = listOf(listOf(first, done), listOf(second, done), listOf(text("ok"), done)))
        val host = FakeToolHost(handler = { _, args -> ToolResult("r$args", false) })
        ChatEngine({ client }, host, now = { fixedNow }).run()
        val results = client.requests[2].messages.filterIsInstance<LlmMessage.ToolResult>()
        assertEquals(
            listOf(
                LlmMessage.ToolResult("notion_search_0", "notion_search", "r{\"q\":\"1\"}", false),
                LlmMessage.ToolResult("notion_search_0", "notion_search", "r{\"q\":\"2\"}", false),
            ),
            results,
        )
    }

    @Test fun eightToolRoundsThenForcedTextAnswer() = runTest {
        val client = FakeLlmClient(script = { i ->
            flow { if (i < 8) emit(call("c$i")) else emit(text("[emotion:sad]ごめん、見つからなかった")); emit(done) }
        })
        val host = FakeToolHost()
        val events = ChatEngine({ client }, host, now = { fixedNow }).run()
        assertEquals(9, client.requests.size)
        assertEquals(8, host.calls.size)
        assertEquals(8, events.count { it is ChatEvent.ToolRunning })
        assertEquals(8, events.count { it is ChatEvent.ToolFinished })
        val offered = host.listTools()
        for (i in 0 until 9) assertEquals(offered, client.requests[i].tools)
        for (i in 0 until 8) assertFalse(client.requests[i].system.contains(ChatEngine.FINAL_ANSWER_ADDENDUM))
        assertTrue(client.requests[8].system.endsWith("\n\n" + ChatEngine.FINAL_ANSWER_ADDENDUM))
        assertTrue(client.requests[8].system.startsWith(client.requests[0].system))
        assertEquals(8, client.requests[8].messages.count { it is LlmMessage.ToolResult })
        assertEquals(ChatEvent.TurnComplete("ごめん、見つからなかった", Emotion.SAD), events.last())
        assertFalse(events.any { it is ChatEvent.Failed })
    }

    @Test fun emptyAnswerAfterToolResultIsRetriedOnceWithTheFinalAnswerPrompt() = runTest {
        val client = FakeLlmClient(responses = listOf(
            listOf(call("c1"), done), listOf(done), listOf(text("[emotion:joy]見つけたよ"), done),
        ))
        val events = ChatEngine({ client }, FakeToolHost(), now = { fixedNow }).run()
        assertEquals(3, client.requests.size)
        assertTrue(client.requests[2].system.endsWith(ChatEngine.FINAL_ANSWER_ADDENDUM))
        assertEquals(ChatEvent.TurnComplete("見つけたよ", Emotion.JOY), events.last())
    }

    @Test fun stillEmptyAfterTheRetryFallsBackInsteadOfShowingNothing() = runTest {
        val client = FakeLlmClient(responses = listOf(listOf(call("c1"), done), listOf(done), listOf(done)))
        val events = ChatEngine({ client }, FakeToolHost(), now = { fixedNow }).run()
        assertEquals(3, client.requests.size)
        assertEquals(ChatEvent.TurnComplete(ChatEngine.FALLBACK_REPLY, Emotion.TROUBLED), events.last())
    }

    @Test fun emptyReplyWithoutAnyToolFallsBack() = runTest {
        val client = FakeLlmClient(responses = listOf(listOf(done)))
        val events = ChatEngine({ client }, FakeToolHost(), now = { fixedNow }).run()
        assertEquals(1, client.requests.size)
        assertEquals(ChatEvent.TurnComplete(ChatEngine.FALLBACK_REPLY, Emotion.TROUBLED), events.last())
    }

    @Test fun forcedFinalCallIgnoresToolCallsAndFallsBack() = runTest {
        val client = FakeLlmClient(script = { i -> flow { emit(call("c$i")); emit(done) } })
        val host = FakeToolHost()
        val events = ChatEngine({ client }, host, now = { fixedNow }).run()
        assertEquals(9, client.requests.size)
        assertEquals(8, host.calls.size)
        assertEquals(8, events.count { it is ChatEvent.ToolRunning })
        assertEquals(client.requests[0].tools, client.requests[8].tools)
        assertTrue(client.requests[8].system.endsWith(ChatEngine.FINAL_ANSWER_ADDENDUM))
        val fallback = ChatEngine.FALLBACK_REPLY
        assertTrue(fallback.isNotEmpty())
        assertEquals(
            listOf(
                ChatEvent.EmotionDetected(Emotion.TROUBLED), ChatEvent.Text(fallback),
                ChatEvent.TurnComplete(fallback, Emotion.TROUBLED),
            ),
            events.takeLast(3),
        )
    }

    @Test fun forcedFinalCallKeepsEarlierTextWithoutFallback() = runTest {
        val client = FakeLlmClient(script = { i ->
            flow { if (i == 0) emit(text("[emotion:troubled]えっと")); emit(call("c$i")); emit(done) }
        })
        val events = ChatEngine({ client }, FakeToolHost(), now = { fixedNow }).run()
        assertEquals(9, client.requests.size)
        assertEquals(ChatEvent.TurnComplete("えっと", Emotion.TROUBLED), events.last())
    }

    @Test fun malformedArgsAreRejectedWithoutCallingHost() = runTest {
        val bad = call("c1", args = "not json")
        val notObject = call("c2", args = "[1,2]")
        val client = FakeLlmClient(responses = listOf(listOf(bad, notObject, done), listOf(text("ok"), done)))
        val host = FakeToolHost()
        val events = ChatEngine({ client }, host, now = { fixedNow }).run()
        assertTrue(host.calls.isEmpty())
        val results = client.requests[1].messages.filterIsInstance<LlmMessage.ToolResult>()
        assertEquals(
            listOf(
                LlmMessage.ToolResult("c1", "notion_search", "引数が不正です", true),
                LlmMessage.ToolResult("c2", "notion_search", "引数が不正です", true),
            ),
            results,
        )
        assertEquals(2, events.count { it == ChatEvent.ToolFinished("notion_search", true) })
        assertEquals(ChatEvent.TurnComplete("ok", Emotion.NEUTRAL), events.last())
    }

    @Test fun unknownToolIsRejectedWithoutCallingHost() = runTest {
        val c = call("c1", name = "evil_delete")
        val client = FakeLlmClient(responses = listOf(listOf(c, done), listOf(text("ok"), done)))
        val host = FakeToolHost()
        ChatEngine({ client }, host, now = { fixedNow }).run()
        assertTrue(host.calls.isEmpty())
        assertEquals(
            LlmMessage.ToolResult("c1", "evil_delete", "未知のツールです", true),
            client.requests[1].messages.last(),
        )
    }

    @Test fun hostExceptionBecomesSanitizedErrorResult() = runTest {
        val client = FakeLlmClient(responses = listOf(listOf(call("c1"), done), listOf(text("ok"), done)))
        val host = FakeToolHost(handler = { _, _ -> throw IllegalStateException("token=secret-xyz") })
        val events = ChatEngine({ client }, host, now = { fixedNow }).run()
        val result = client.requests[1].messages.last() as LlmMessage.ToolResult
        assertTrue(result.isError)
        assertFalse(result.content.contains("secret-xyz"))
        assertTrue(events.contains(ChatEvent.ToolFinished("notion_search", true)))
        assertEquals(ChatEvent.TurnComplete("ok", Emotion.NEUTRAL), events.last())
    }

    @Test fun hostErrorResultIsPassedThrough() = runTest {
        val client = FakeLlmClient(responses = listOf(listOf(call("c1"), done), listOf(text("ok"), done)))
        val host = FakeToolHost(handler = { _, _ -> ToolResult("この操作は許可されていません", true) })
        ChatEngine({ client }, host, now = { fixedNow }).run()
        assertEquals(
            LlmMessage.ToolResult("c1", "notion_search", "この操作は許可されていません", true),
            client.requests[1].messages.last(),
        )
    }

    @Test fun toolLessClientOffersNoTools() = runTest {
        val client = FakeLlmClient(tools = false, responses = listOf(listOf(text("やあ"), done)))
        val host = FakeToolHost()
        val events = ChatEngine({ client }, host, now = { fixedNow }).run()
        assertTrue(client.requests.single().tools.isEmpty())
        assertEquals(0, host.listCalls)
        assertEquals(ChatEvent.TurnComplete("やあ", Emotion.NEUTRAL), events.last())
    }

    @Test fun toolLessClientNeverRunsToolLoop() = runTest {
        val client = FakeLlmClient(tools = false, responses = listOf(listOf(text("やあ"), call("c1"), done)))
        val host = FakeToolHost()
        val events = ChatEngine({ client }, host, now = { fixedNow }).run()
        assertEquals(1, client.requests.size)
        assertTrue(host.calls.isEmpty())
        assertFalse(events.any { it is ChatEvent.ToolRunning })
        assertEquals(ChatEvent.TurnComplete("やあ", Emotion.NEUTRAL), events.last())
    }

    @Test fun listToolsFailureFallsBackToNoTools() = runTest {
        val client = FakeLlmClient(responses = listOf(listOf(text("やあ"), done)))
        val host = FakeToolHost().apply { listError = IllegalStateException("mcp down") }
        val events = ChatEngine({ client }, host, now = { fixedNow }).run()
        assertTrue(client.requests.single().tools.isEmpty())
        assertEquals(ChatEvent.TurnComplete("やあ", Emotion.NEUTRAL), events.last())
    }

    @Test fun historyTrimmedToLastTurnsAtTurnBoundaries() = runTest {
        val tc = call("t")
        val history = listOf(
            LlmMessage.User("u1"), LlmMessage.Assistant("a1", emptyList()),
            LlmMessage.User("u2"), LlmMessage.Assistant("", listOf(tc)),
            LlmMessage.ToolResult("t", "notion_search", "r", false), LlmMessage.Assistant("a2", emptyList()),
            LlmMessage.User("u3"), LlmMessage.Assistant("a3", emptyList()),
        )
        val client = FakeLlmClient(responses = listOf(listOf(text("ok"), done)))
        ChatEngine({ client }, FakeToolHost(), historyTurns = 2, now = { fixedNow }).run(history, "u4")
        assertEquals(history.drop(2) + sent("u4"), client.requests.single().messages)
    }

    @Test fun historyStartingMidTurnDropsOrphans() = runTest {
        val history = listOf(
            LlmMessage.ToolResult("t", "notion_search", "r", false), LlmMessage.Assistant("a0", emptyList()),
            LlmMessage.User("u1"), LlmMessage.Assistant("a1", emptyList()),
        )
        val client = FakeLlmClient(responses = listOf(listOf(text("ok"), done)))
        ChatEngine({ client }, FakeToolHost(), now = { fixedNow }).run(history, "u2")
        assertEquals(
            listOf(LlmMessage.User("u1"), LlmMessage.Assistant("a1", emptyList()), sent("u2")),
            client.requests.single().messages,
        )
    }

    @Test fun emotionEmittedOnceAcrossToolRounds() = runTest {
        val c = call("c1")
        val client = FakeLlmClient(responses = listOf(
            listOf(text("[emotion:troubled]調べて"), text("みるね"), c, done),
            listOf(text("[emotion:joy]あったよ"), done),
        ))
        val events = ChatEngine({ client }, FakeToolHost(), now = { fixedNow }).run()
        assertEquals(
            listOf(
                ChatEvent.EmotionDetected(Emotion.TROUBLED), ChatEvent.Text("調べて"), ChatEvent.Text("みるね"),
                ChatEvent.ToolRunning("notion_search"), ChatEvent.ToolFinished("notion_search", false),
                ChatEvent.Text("\nあったよ"), ChatEvent.TurnComplete("調べてみるね\nあったよ", Emotion.TROUBLED),
            ),
            events,
        )
        assertEquals(LlmMessage.Assistant("調べてみるね", listOf(c)), client.requests[1].messages[1])
    }

    @Test fun tagInFinalRoundUsedWhenFirstRoundHadNoText() = runTest {
        val client = FakeLlmClient(responses = listOf(
            listOf(call("c1"), done),
            listOf(text("[emotion:shy]えへへ"), done),
        ))
        val events = ChatEngine({ client }, FakeToolHost(), now = { fixedNow }).run()
        assertEquals(listOf(ChatEvent.EmotionDetected(Emotion.SHY)), events.filterIsInstance<ChatEvent.EmotionDetected>())
        assertEquals(ChatEvent.TurnComplete("えへへ", Emotion.SHY), events.last())
    }

    @Test fun llmExceptionBecomesFailedAndFlowCompletes() = runTest {
        val err = LlmException(LlmErrorKind.RATE_LIMIT, "リクエストが多すぎます (HTTP 429)")
        val client = FakeLlmClient(script = { flow { throw err } })
        val events = ChatEngine({ client }, FakeToolHost(), now = { fixedNow }).run()
        assertEquals(listOf(ChatEvent.Failed(err)), events)
    }

    @Test fun midStreamFailureEndsWithFailed() = runTest {
        val err = LlmException(LlmErrorKind.NETWORK, "ネットワークエラー: IOException")
        val client = FakeLlmClient(script = { flow { emit(text("やあ")); throw err } })
        val events = ChatEngine({ client }, FakeToolHost(), now = { fixedNow }).run()
        assertEquals(
            listOf(ChatEvent.EmotionDetected(Emotion.NEUTRAL), ChatEvent.Text("やあ"), ChatEvent.Failed(err)),
            events,
        )
    }

    @Test fun unexpectedThrowableIsSanitized() = runTest {
        val client = FakeLlmClient(script = { flow { throw IllegalArgumentException("Unexpected char in header: sk-secret") } })
        val events = ChatEngine({ client }, FakeToolHost(), now = { fixedNow }).run()
        val failed = events.single() as ChatEvent.Failed
        assertEquals(LlmErrorKind.OTHER, failed.error.kind)
        assertFalse(failed.error.message.orEmpty().contains("sk-secret"))
        assertNull(failed.error.cause)
    }

    @Test fun throwingStreamCallIsSanitized() = runTest {
        val client = object : LlmClient by FakeLlmClient(responses = emptyList()) {
            override fun stream(request: LlmRequest): Flow<LlmEvent> = throw IllegalArgumentException("sk-secret")
        }
        val events = ChatEngine({ client }, FakeToolHost(), now = { fixedNow }).run()
        val failed = events.single() as ChatEvent.Failed
        assertFalse(failed.error.message.orEmpty().contains("sk-secret"))
    }

    @Test fun missingClientFailsWithInvalidKey() = runTest {
        val events = ChatEngine({ null }, FakeToolHost()).run()
        val failed = events.single() as ChatEvent.Failed
        assertEquals(LlmErrorKind.INVALID_KEY, failed.error.kind)
        assertEquals("APIキーが設定されていません", failed.error.message)
    }

    @Test fun collectorCancellationPropagates() = runTest {
        val client = FakeLlmClient(script = { flow { emit(text("やあ")); awaitCancellation() } })
        val events = mutableListOf<ChatEvent>()
        val job = launch { ChatEngine({ client }, FakeToolHost(), now = { fixedNow }).send(character, emptyList(), "u", "m").collect { events += it } }
        advanceUntilIdle()
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf(ChatEvent.EmotionDetected(Emotion.NEUTRAL), ChatEvent.Text("やあ")), events)
    }

    @Test fun cancellationDuringToolCallPropagates() = runTest {
        val client = FakeLlmClient(responses = listOf(listOf(call("c1"), done)))
        val host = FakeToolHost(handler = { _, _ -> awaitCancellation() })
        val events = mutableListOf<ChatEvent>()
        val job = launch { ChatEngine({ client }, host, now = { fixedNow }).send(character, emptyList(), "u", "m").collect { events += it } }
        advanceUntilIdle()
        job.cancel()
        job.join()
        assertEquals(listOf(ChatEvent.ToolRunning("notion_search")), events)
    }

    @Test fun systemPromptMentionsNotionOnlyWhenToolsOffered() = runTest {
        val withTools = FakeLlmClient(responses = listOf(listOf(text("ok"), done)))
        ChatEngine({ withTools }, FakeToolHost(), notionDatabaseId = { "db-42" }).run()
        assertTrue(withTools.requests.single().system.contains("db-42"))
        val noTools = FakeLlmClient(tools = false, responses = listOf(listOf(text("ok"), done)))
        ChatEngine({ noTools }, FakeToolHost(), notionDatabaseId = { "db-42" }).run()
        assertFalse(noTools.requests.single().system.contains("db-42"))
    }

    @Test fun theCurrentDateTravelsWithTheLastUserMessageNotTheSystemPrompt() = runTest {
        val client = FakeLlmClient(responses = listOf(listOf(text("[emotion:joy]やあ"), done)))
        ChatEngine({ client }, FakeToolHost(), now = { fixedNow }).run()
        val req = client.requests.single()
        assertFalse(req.system, req.system.contains("2026年11月14日"))
        val last = req.messages.last() as LlmMessage.User
        assertTrue(last.text, last.text.startsWith("[現在の日時: 2026年11月14日") && last.text.endsWith("\nこんにちは"))
    }

    @Test fun theSystemPromptStaysIdenticalAcrossTurnsSoItCanBeCached() = runTest {
        val client = FakeLlmClient(responses = listOf(listOf(text("[emotion:joy]a"), done), listOf(text("[emotion:joy]b"), done)))
        var t = ZonedDateTime.of(2026, 11, 14, 23, 59, 0, 0, ZoneId.of("Asia/Tokyo"))
        val engine = ChatEngine({ client }, FakeToolHost(), now = { t })
        engine.run()
        t = t.plusMinutes(2)
        engine.run()
        assertEquals(client.requests[0].system, client.requests[1].system)
        assertTrue((client.requests[0].messages.last() as LlmMessage.User).text.contains("14日"))
        assertTrue((client.requests[1].messages.last() as LlmMessage.User).text.contains("15日"))
    }
}
