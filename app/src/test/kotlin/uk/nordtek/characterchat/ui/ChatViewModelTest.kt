package uk.nordtek.characterchat.ui

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.avatar.AvatarPort
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.character.CharacterRepository
import uk.nordtek.characterchat.character.EmotionAction
import uk.nordtek.characterchat.character.MorphSpec
import uk.nordtek.characterchat.character.Transform
import uk.nordtek.characterchat.chat.ChatEvent
import uk.nordtek.characterchat.chat.ChatRepository
import uk.nordtek.characterchat.chat.FakeLlmClient
import uk.nordtek.characterchat.chat.FakeToolHost
import uk.nordtek.characterchat.chat.SessionPolicy
import uk.nordtek.characterchat.chat.SessionRow
import uk.nordtek.characterchat.data.AppDatabase
import uk.nordtek.characterchat.data.LlmSelection
import uk.nordtek.characterchat.data.Provider
import uk.nordtek.characterchat.data.SettingsStore
import uk.nordtek.characterchat.data.settingsCorruptionHandler
import uk.nordtek.characterchat.llm.LlmErrorKind
import uk.nordtek.characterchat.llm.LlmException
import uk.nordtek.characterchat.llm.LlmMessage
import uk.nordtek.characterchat.memory.MutableClock
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.Collections

class FakeAvatarPort : AvatarPort {
    val ops: MutableList<String> = Collections.synchronizedList(mutableListOf())
    override fun setMorph(name: String, weight: Float, fade: Float) { ops += "morph:$name" }
    override fun clearMorphs(fade: Float) { ops += "clear" }
    override fun playAction(vmd: String, fade: Float) { ops += "action:$vmd" }
}

class FakeAvatarHost : AvatarHost {
    val applied: MutableList<Long> = Collections.synchronizedList(mutableListOf())
    override fun applyCharacter(c: Character) { applied += c.id }
}

/** Scripted stand-in for ChatEngine: records every request and answers from [script]. */
class ScriptedTurns : ChatTurnSource {
    data class Request(val characterId: Long, val history: List<LlmMessage>, val text: String, val model: String)

    val requests: MutableList<Request> = Collections.synchronizedList(mutableListOf())
    var script: (index: Int) -> Flow<ChatEvent> = { flowOf(ChatEvent.EmotionDetected(Emotion.JOY), ChatEvent.Text("はい"), ChatEvent.TurnComplete("はい", Emotion.JOY)) }

    override fun send(character: Character, history: List<LlmMessage>, userText: String, model: String): Flow<ChatEvent> {
        requests += Request(character.id, history, userText, model)
        return script(requests.size - 1)
    }
}

data class RecordedTurn(val session: SessionRow, val characterName: String, val llmLabel: String, val userText: String, val assistantText: String, val now: Instant)

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ChatViewModelTest {
    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)
    private val t0 = Instant.parse("2026-01-01T12:00:00Z")
    private val clock = MutableClock(t0)
    private val appScope = CoroutineScope(SupervisorJob() + dispatcher)
    private val turns = ScriptedTurns()
    private val recorded: MutableList<RecordedTurn> = Collections.synchronizedList(mutableListOf())
    private var recorderGate: CompletableDeferred<Unit>? = null
    @Volatile private var recorderFinished = false
    private val port = FakeAvatarPort()
    private val host = FakeAvatarHost()
    private val selection = LlmSelection(Provider.OPENAI, "gpt-test")

    private lateinit var db: AppDatabase
    private lateinit var chats: ChatRepository
    private lateinit var characters: CharacterRepository
    private lateinit var settings: SettingsStore
    private lateinit var dsScope: CoroutineScope
    private lateinit var dsFile: File
    private val store = ViewModelStore()

    private fun character(id: Long, name: String) = Character(
        id = id, displayName = name, modelPmx = null, persona = "p", idleVmds = emptyList(),
        emotionMap = mapOf(Emotion.JOY to EmotionAction(listOf(MorphSpec("笑い", 1f)), null)),
        transform = Transform(0f, 0f, 1f, 0f),
    )

    private val miku = character(1, "Miku")
    private val rin = character(2, "Rin")

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        chats = ChatRepository(db.chatDao(), uk.nordtek.characterchat.chat.DirAttachmentFiles(java.nio.file.Files.createTempDirectory("att").toFile()))
        characters = CharacterRepository(db.characterDao())
        dsScope = CoroutineScope(Dispatchers.IO + Job())
        dsFile = File.createTempFile("settings", ".preferences_pb").also { it.delete() }
        settings = SettingsStore(PreferenceDataStoreFactory.create(corruptionHandler = settingsCorruptionHandler, scope = dsScope, produceFile = { dsFile }))
        runBlocking { settings.setLlmSelection(selection) }
    }

    @After
    fun tearDown() {
        store.clear()
        appScope.cancel()
        db.close()
        dsScope.cancel()
        dsFile.delete()
    }

    private val thirtyMinutes = SessionPolicy(Duration.ofMinutes(30))

    private fun deps(policy: SessionPolicy = SessionPolicy()) = ChatDeps(
        characters = characters,
        chats = chats,
        settings = settings,
        clientFor = { null },
        tools = FakeToolHost(emptyList()),
        notionDatabaseId = { null },
        recorder = TurnRecorder { s, name, label, user, reply, now ->
            recorded += RecordedTurn(s, name, label, user, reply, now)
            recorderGate?.await()
            recorderFinished = true
        },
        appScope = appScope,
        ioDispatcher = dispatcher,
        engineFactory = { _, _, _ -> turns },
        sessionPolicy = policy,
    )

    private fun newVm(attach: Boolean = true, policy: SessionPolicy = SessionPolicy()): ChatViewModel {
        val vm = ViewModelProvider(store, ChatViewModelFactory(deps(policy), clock, dispatcher))[ChatViewModel::class.java]
        if (attach) vm.attachAvatar(port, host)
        awaitUntil { vm.uiState.value.ready }
        return vm
    }

    /** Runs queued work on the test dispatcher (virtual time does NOT advance) until [cond] holds. */
    private fun awaitUntil(timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (true) {
            scheduler.runCurrent()
            if (cond()) return
            if (System.currentTimeMillis() > end) throw AssertionError("condition not reached")
            Thread.sleep(2)
        }
    }

    /** Lets in-flight database work settle without advancing virtual time. */
    private fun settle(ms: Long = 150) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { scheduler.runCurrent(); Thread.sleep(2) }
    }

    private fun ChatViewModel.idle() = !uiState.value.busy
    private fun ChatViewModel.sendAndWait(text: String) {
        send(text)
        awaitUntil { idle() && uiState.value.streamingText.isEmpty() }
        settle()
    }

    private fun saveCharacters(vararg cs: Character) = runBlocking { cs.forEach { characters.save(it) } }
    private fun sessions() = runBlocking { chats.observeSessions().first() }
    private fun messagesOf(id: Long) = runBlocking { chats.observeMessages(id).first() }

    // ---- characters / startup -----------------------------------------------------------------------------

    @Test
    fun noCharacterMeansSendFails() {
        val vm = newVm()
        assertNull(vm.uiState.value.character)
        vm.send("こんにちは")
        awaitUntil { vm.uiState.value.error != null }
        assertEquals(ChatError(null, "キャラクターが未設定です", false), vm.uiState.value.error)
        assertFalse(vm.uiState.value.busy)
        assertTrue(turns.requests.isEmpty())
        assertTrue(sessions().isEmpty())
    }

    @Test
    fun startupUsesSelectedCharacterElseFirst() {
        saveCharacters(miku, rin)
        val vm = newVm()
        assertEquals(miku.id, vm.uiState.value.character?.id)
        assertEquals(listOf(miku.id, rin.id), vm.uiState.value.characters.map { it.id })
        assertEquals(selection, vm.uiState.value.llm)
        assertEquals(miku.id, host.applied.last())
        store.clear()

        runBlocking { settings.setSelectedCharacterId(rin.id) }
        val vm2 = newVm()
        awaitUntil { vm2.uiState.value.character?.id == rin.id }
    }

    // ---- send flow ------------------------------------------------------------------------------------------

    @Test
    fun sendStreamsThenStoresReply() {
        saveCharacters(miku)
        val gate = CompletableDeferred<Unit>()
        turns.script = {
            flow {
                emit(ChatEvent.EmotionDetected(Emotion.JOY))
                emit(ChatEvent.Text("こん"))
                gate.await()
                emit(ChatEvent.Text("にちは"))
                emit(ChatEvent.TurnComplete("こんにちは", Emotion.JOY))
            }
        }
        val vm = newVm()
        vm.send("やあ")
        awaitUntil { vm.uiState.value.streamingText == "こん" }
        assertTrue(vm.uiState.value.busy)
        assertTrue("morph:笑い" in port.ops)
        val sid = vm.uiState.value.sessionId!!
        awaitUntil { vm.uiState.value.messages.map { it.text } == listOf("やあ") }

        gate.complete(Unit)
        awaitUntil { vm.uiState.value.messages.map { it.text } == listOf("やあ", "こんにちは") }
        awaitUntil { vm.idle() }
        val s = vm.uiState.value
        assertEquals("", s.streamingText)
        assertNull(s.error)
        assertNull(s.toolStatus)
        assertEquals("joy", s.messages.last().emotion)
        assertEquals(listOf("user", "assistant"), messagesOf(sid).map { it.role })
        assertEquals(ScriptedTurns.Request(miku.id, emptyList(), "やあ", "gpt-test"), turns.requests.single())
    }

    @Test
    fun historyIsReadBeforeTheNewUserMessage() {
        saveCharacters(miku)
        val vm = newVm()
        vm.sendAndWait("一")
        vm.sendAndWait("二")
        assertEquals(listOf(LlmMessage.User("一"), LlmMessage.Assistant("[emotion:joy]はい", emptyList())), turns.requests[1].history)
        assertEquals("二", turns.requests[1].text)
    }

    @Test
    fun blankReplyIsNotStored() {
        saveCharacters(miku)
        turns.script = { flowOf(ChatEvent.TurnComplete("  ", Emotion.NEUTRAL)) }
        val vm = newVm()
        vm.sendAndWait("やあ")
        assertEquals(listOf("user"), messagesOf(vm.uiState.value.sessionId!!).map { it.role })
        assertTrue(recorded.isEmpty())
    }

    @Test
    fun toolStatusIsSanitizedAndCleared() {
        saveCharacters(miku)
        val gate = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val evil = "srv__<b>‮evil</b>" + "x".repeat(80)
        turns.script = {
            flow {
                emit(ChatEvent.ToolRunning(evil))
                gate.await()
                emit(ChatEvent.ToolFinished(evil, false))
                finished.await()
                emit(ChatEvent.TurnComplete("済み", Emotion.NEUTRAL))
            }
        }
        val vm = newVm()
        vm.send("調べて")
        awaitUntil { vm.uiState.value.toolStatus != null }
        val status = vm.uiState.value.toolStatus!!
        assertTrue(status.startsWith("ツールを実行中: "))
        val name = status.removePrefix("ツールを実行中: ")
        assertTrue(name.length <= 40)
        assertTrue(name.all { it.isLetterOrDigit() || it in "_-." })
        assertTrue(name.startsWith("srv__bevilb"))
        gate.complete(Unit)
        awaitUntil { vm.uiState.value.toolStatus == null }
        finished.complete(Unit)
        awaitUntil { vm.idle() }
    }

    // ---- failures -------------------------------------------------------------------------------------------

    @Test
    fun failureThenRetryDoesNotDuplicateUserMessage() {
        saveCharacters(miku)
        turns.script = { i ->
            if (i == 0) flowOf(ChatEvent.Failed(LlmException(LlmErrorKind.RATE_LIMIT, "リクエストが多すぎます (HTTP 429)")))
            else flowOf(ChatEvent.TurnComplete("今度は大丈夫", Emotion.NEUTRAL))
        }
        val vm = newVm()
        vm.sendAndWait("質問")
        assertEquals(ChatError(LlmErrorKind.RATE_LIMIT, "リクエストが多すぎます (HTTP 429)", true), vm.uiState.value.error)
        val sid = vm.uiState.value.sessionId!!
        assertEquals(listOf("質問"), messagesOf(sid).map { it.text })

        vm.retry()
        awaitUntil { vm.idle() && messagesOf(sid).size == 2 }
        assertNull(vm.uiState.value.error)
        assertEquals(listOf("質問", "今度は大丈夫"), messagesOf(sid).map { it.text })
        assertEquals(2, turns.requests.size)
        assertEquals(turns.requests[0], turns.requests[1])
        assertEquals(emptyList<LlmMessage>(), turns.requests[1].history)

        vm.retry() // nothing left to retry
        settle()
        assertEquals(2, turns.requests.size)
    }

    @Test
    fun flowEndingWithoutTerminalEventIsAFailure() {
        saveCharacters(miku)
        turns.script = { flowOf(ChatEvent.EmotionDetected(Emotion.JOY), ChatEvent.Text("途中")) }
        val vm = newVm()
        vm.sendAndWait("やあ")
        val s = vm.uiState.value
        assertEquals("応答が途中で終了しました", s.error?.message)
        assertTrue(s.error!!.canRetry)
        assertFalse(s.busy)
        assertEquals("", s.streamingText)
        assertTrue(recorded.isEmpty())
    }

    @Test
    fun genericThrowableIsNotLeaked() {
        saveCharacters(miku)
        turns.script = { flow { emit(ChatEvent.Text("a")); throw IllegalStateException("sk-secret") } }
        val vm = newVm()
        vm.sendAndWait("やあ")
        val s = vm.uiState.value
        assertEquals(ChatError(null, "応答が途中で終了しました", true), s.error)
        assertFalse(s.toString().contains("sk-secret"))
        assertFalse(s.busy)
    }

    @Test
    fun foreignCancellationIsAFailureNotAHang() {
        saveCharacters(miku)
        turns.script = { flow { emit(ChatEvent.Text("a")); throw CancellationException("timeout sk-secret") } }
        val vm = newVm()
        vm.sendAndWait("やあ")
        assertEquals("応答が途中で終了しました", vm.uiState.value.error?.message)
        assertFalse(vm.uiState.value.busy)
    }

    @Test
    fun realEngineSanitizesClientErrors() {
        saveCharacters(miku)
        val client = FakeLlmClient { _ -> flow { throw RuntimeException("sk-secret") } }
        val vm = ViewModelProvider(store, ChatViewModelFactory(deps().copy(clientFor = { client }, engineFactory = ChatDeps.DEFAULT_ENGINE), clock, dispatcher))[ChatViewModel::class.java]
        awaitUntil { vm.uiState.value.ready }
        vm.sendAndWait("やあ")
        val s = vm.uiState.value
        assertEquals(LlmErrorKind.OTHER, s.error?.kind)
        assertEquals("予期しないエラー", s.error?.message)
        assertFalse(s.toString().contains("sk-secret"))
    }

    // ---- sessions -------------------------------------------------------------------------------------------

    @Test
    fun recentSessionIsContinuedAtStartup() {
        saveCharacters(miku, rin)
        val recent = runBlocking {
            chats.startSession(miku.id, t0.minus(Duration.ofMinutes(10))).also { chats.append(it.id, "user", "前の話", null, t0.minus(Duration.ofMinutes(10))) }
        }
        runBlocking { chats.startSession(rin.id, t0.minus(Duration.ofMinutes(1))) } // other character's newer session
        val vm = newVm()
        awaitUntil { vm.uiState.value.sessionId == recent.id && vm.uiState.value.messages.size == 1 }
        vm.sendAndWait("続き")
        assertEquals(recent.id, vm.uiState.value.sessionId)
        assertEquals(listOf("前の話", "続き", "はい"), messagesOf(recent.id).map { it.text })
        assertEquals(listOf(LlmMessage.User("前の話")), turns.requests.single().history)
    }

    @Test
    fun byDefaultAnOldSessionIsContinued() {
        saveCharacters(miku)
        val old = runBlocking { chats.startSession(miku.id, t0.minus(Duration.ofDays(3))) }
        val vm = newVm()
        awaitUntil { vm.uiState.value.sessionId == old.id }
        vm.sendAndWait("一")
        clock.now = t0.plus(Duration.ofHours(5))
        vm.sendAndWait("二")
        assertEquals(old.id, vm.uiState.value.sessionId)
    }

    @Test
    fun staleSessionStartsANewOne() {
        saveCharacters(miku)
        val old = runBlocking { chats.startSession(miku.id, t0.minus(Duration.ofMinutes(31))) }
        val vm = newVm(policy = thirtyMinutes)
        settle()
        assertNull(vm.uiState.value.sessionId)
        vm.sendAndWait("やあ")
        assertNotEquals(old.id, vm.uiState.value.sessionId)
        assertEquals(emptyList<LlmMessage>(), turns.requests.single().history)
    }

    @Test
    fun thirtyMinuteGapDuringUseStartsNewSession() {
        saveCharacters(miku)
        val vm = newVm(policy = thirtyMinutes)
        vm.sendAndWait("一")
        val first = vm.uiState.value.sessionId
        clock.now = t0.plus(Duration.ofMinutes(30))
        vm.sendAndWait("二")
        assertEquals(first, vm.uiState.value.sessionId)
        clock.now = t0.plus(Duration.ofMinutes(61))
        vm.sendAndWait("三")
        assertNotEquals(first, vm.uiState.value.sessionId)
        assertEquals(emptyList<LlmMessage>(), turns.requests[2].history)
    }

    @Test
    fun newConversationStartsNewSession() {
        saveCharacters(miku)
        val vm = newVm()
        vm.sendAndWait("一")
        val first = vm.uiState.value.sessionId
        vm.newConversation()
        awaitUntil { vm.uiState.value.sessionId == null && vm.uiState.value.messages.isEmpty() }
        vm.sendAndWait("二")
        assertNotEquals(first, vm.uiState.value.sessionId)
    }

    @Test
    fun switchCharacterAlwaysStartsNewSessionAndPersists() {
        saveCharacters(miku, rin)
        val vm = newVm()
        vm.sendAndWait("一")
        val first = vm.uiState.value.sessionId
        vm.switchCharacter(rin.id)
        awaitUntil { vm.uiState.value.character?.id == rin.id && vm.uiState.value.sessionId == null }
        assertEquals(rin.id, host.applied.last())
        settle()
        assertEquals(rin.id, runBlocking { settings.selectedCharacterId.first() })
        vm.sendAndWait("二")
        val second = vm.uiState.value.sessionId!!
        assertNotEquals(first, second)
        assertEquals(rin.id, runBlocking { chats.get(second) }!!.characterId)
        assertEquals(rin.id, turns.requests[1].characterId)
    }

    @Test
    fun switchLlmKeepsSession() {
        saveCharacters(miku)
        val vm = newVm()
        vm.sendAndWait("一")
        val first = vm.uiState.value.sessionId
        val claude = LlmSelection(Provider.ANTHROPIC, "claude-x")
        vm.switchLlm(claude)
        awaitUntil { vm.uiState.value.llm == claude }
        vm.sendAndWait("二")
        assertEquals(first, vm.uiState.value.sessionId)
        assertEquals("claude-x", turns.requests[1].model)
        settle()
        assertEquals(claude, runBlocking { settings.llmSelection.first() })
    }

    @Test
    fun resumeLoadsSessionAndSkipsGapRuleOnce() {
        saveCharacters(miku, rin)
        val old = runBlocking {
            chats.startSession(rin.id, t0.minus(Duration.ofHours(5))).also { chats.append(it.id, "user", "昔の話", null, t0.minus(Duration.ofHours(5))) }
        }
        val vm = newVm(policy = thirtyMinutes)
        vm.resume(old.id)
        awaitUntil { vm.uiState.value.sessionId == old.id && vm.uiState.value.character?.id == rin.id && vm.uiState.value.messages.size == 1 }
        assertEquals(rin.id, host.applied.last())
        clock.now = t0.plus(Duration.ofMinutes(45)) // more than 30 minutes after the resume
        vm.sendAndWait("再開")
        assertEquals(old.id, vm.uiState.value.sessionId)
        clock.now = t0.plus(Duration.ofMinutes(90))
        vm.sendAndWait("また後で")
        assertNotEquals(old.id, vm.uiState.value.sessionId)
    }

    @Test
    fun resumeSessionReportsSuccess() {
        saveCharacters(miku, rin)
        val old = runBlocking { chats.startSession(rin.id, t0.minus(Duration.ofHours(5))) }
        val vm = newVm()
        var ok: Boolean? = null
        val job = CoroutineScope(dispatcher).launch { ok = vm.resumeSession(old.id) }
        awaitUntil { ok != null }
        job.cancel()
        assertEquals(true, ok)
        assertEquals(old.id, vm.uiState.value.sessionId)
    }

    @Test
    fun resumeSessionFailsForDeletedOrUnknownSessionsAndKeepsTheCurrentOne() {
        saveCharacters(miku)
        val vm = newVm()
        vm.sendAndWait("一")
        val current = vm.uiState.value.sessionId!!
        val gone = runBlocking { chats.startSession(miku.id, t0).also { chats.deleteLocal(it.id) } }
        val results = mutableListOf<Boolean>()
        val job = CoroutineScope(dispatcher).launch {
            results += vm.resumeSession(gone.id)
            results += vm.resumeSession(98765)
        }
        awaitUntil { results.size == 2 }
        job.cancel()
        assertEquals(listOf(false, false), results)
        assertEquals(current, vm.uiState.value.sessionId)
        assertEquals(1, messagesOf(current).count { it.role == "user" })
    }

    @Test
    fun resumeSessionFailsWhenItsCharacterIsGone() {
        saveCharacters(miku)
        val orphan = runBlocking { chats.startSession(77, t0.minus(Duration.ofHours(1))) }
        val vm = newVm()
        var ok: Boolean? = null
        val job = CoroutineScope(dispatcher).launch { ok = vm.resumeSession(orphan.id) }
        awaitUntil { ok != null }
        job.cancel()
        assertEquals(false, ok)
        assertNotEquals(orphan.id, vm.uiState.value.sessionId)
        assertEquals(t0.minus(Duration.ofHours(1)), runBlocking { chats.get(orphan.id) }!!.lastActivityAt)
    }

    @Test
    fun deletingCurrentSessionStartsNewConversation() {
        saveCharacters(miku)
        val vm = newVm()
        vm.sendAndWait("一")
        val first = vm.uiState.value.sessionId!!
        vm.deleteSession(first)
        awaitUntil { vm.uiState.value.sessionId == null && vm.uiState.value.messages.isEmpty() }
        assertTrue(sessions().none { it.id == first })
        vm.sendAndWait("二")
        assertNotEquals(first, vm.uiState.value.sessionId)
    }

    @Test
    fun sessionDeletedMidFlightIsNotAnimated() {
        saveCharacters(miku)
        val gate = CompletableDeferred<Unit>()
        turns.script = {
            flow {
                emit(ChatEvent.EmotionDetected(Emotion.JOY))
                emit(ChatEvent.Text("返事"))
                gate.await()
                emit(ChatEvent.TurnComplete("返事", Emotion.JOY))
            }
        }
        val vm = newVm()
        vm.send("やあ")
        awaitUntil { vm.uiState.value.streamingText == "返事" }
        val sid = vm.uiState.value.sessionId!!
        runBlocking { chats.deleteLocal(sid) } // e.g. from the history screen
        gate.complete(Unit)
        awaitUntil { vm.idle() }
        settle()
        val s = vm.uiState.value
        assertEquals("", s.streamingText)
        assertNull(s.sessionId)
        assertTrue(s.messages.isEmpty())
        assertTrue(recorded.isEmpty())
        assertEquals("clear", port.ops.last()) // face reset at once, no pending revert
        val ops = port.ops.size
        scheduler.advanceTimeBy(ChatViewModel.EMOTION_REVERT_MS * 2); scheduler.runCurrent()
        assertEquals(ops, port.ops.size)
    }

    // ---- concurrency ----------------------------------------------------------------------------------------

    @Test
    fun concurrentSendIsIgnored() {
        saveCharacters(miku)
        val gate = CompletableDeferred<Unit>()
        turns.script = { flow { gate.await(); emit(ChatEvent.TurnComplete("はい", Emotion.NEUTRAL)) } }
        val vm = newVm()
        vm.send("一")
        awaitUntil { turns.requests.size == 1 }
        vm.send("二")
        settle()
        assertEquals(1, turns.requests.size)
        gate.complete(Unit)
        awaitUntil { vm.idle() }
        settle()
        assertEquals(listOf("一", "はい"), messagesOf(vm.uiState.value.sessionId!!).map { it.text })
    }

    // ---- emotion revert -------------------------------------------------------------------------------------

    @Test
    fun emotionRevertsToNeutralAfterDelay() {
        saveCharacters(miku)
        val vm = newVm()
        vm.sendAndWait("やあ")
        assertEquals("morph:笑い", port.ops.last())
        val n = port.ops.size
        scheduler.advanceTimeBy(ChatViewModel.EMOTION_REVERT_MS - 1); scheduler.runCurrent()
        assertEquals(n, port.ops.size)
        scheduler.advanceTimeBy(1); scheduler.runCurrent()
        assertEquals(listOf("clear"), port.ops.drop(n))
    }

    @Test
    fun newSendCancelsPendingRevert() {
        saveCharacters(miku)
        val vm = newVm()
        vm.sendAndWait("一")
        val hang = CompletableDeferred<Unit>()
        turns.script = { flow { hang.await() } }
        vm.send("二")
        awaitUntil { turns.requests.size == 2 }
        val n = port.ops.size
        scheduler.advanceTimeBy(ChatViewModel.EMOTION_REVERT_MS * 2); scheduler.runCurrent()
        assertEquals(n, port.ops.size)
        hang.complete(Unit)
    }

    @Test
    fun newConversationCancelsPendingRevert() {
        saveCharacters(miku)
        val vm = newVm()
        vm.sendAndWait("一")
        vm.newConversation()
        awaitUntil { vm.uiState.value.sessionId == null }
        val n = port.ops.size
        scheduler.advanceTimeBy(ChatViewModel.EMOTION_REVERT_MS * 2); scheduler.runCurrent()
        assertEquals(n, port.ops.size)
    }

    @Test
    fun detachedAvatarReceivesNothingAndAttachReappliesCharacter() {
        saveCharacters(miku)
        val vm = newVm(attach = false)
        vm.sendAndWait("やあ")
        assertTrue(port.ops.isEmpty())
        vm.attachAvatar(port, host)
        awaitUntil { host.applied.isNotEmpty() }
        assertEquals(miku.id, host.applied.single())
        vm.detachAvatar()
        scheduler.advanceTimeBy(ChatViewModel.EMOTION_REVERT_MS * 2); scheduler.runCurrent()
        assertTrue(port.ops.none { it.startsWith("morph") })
    }

    // ---- memory recorder ------------------------------------------------------------------------------------

    @Test
    fun recorderRunsInAppScopeAndSurvivesViewModelClear() {
        saveCharacters(miku)
        recorderGate = CompletableDeferred()
        val vm = newVm()
        vm.sendAndWait("質問")
        awaitUntil { recorded.size == 1 }
        assertFalse(vm.uiState.value.busy) // the chat does not wait for the recorder
        val r = recorded.single()
        assertEquals(vm.uiState.value.sessionId, r.session.id)
        assertEquals("Miku", r.characterName)
        assertEquals("OPENAI:gpt-test", r.llmLabel)
        assertEquals("質問", r.userText)
        assertEquals("はい", r.assistantText)
        assertEquals(t0, r.now)

        store.clear() // viewModelScope cancelled (e.g. the Activity finished)
        recorderGate!!.complete(Unit)
        awaitUntil { recorderFinished }
        assertEquals(1, recorded.size)
    }

    // ---- report ---------------------------------------------------------------------------------------------

    @Test
    fun reportDraftCarriesProviderModelAndReply() {
        saveCharacters(miku)
        turns.script = { flowOf(ChatEvent.TurnComplete("問題のある返事", Emotion.NEUTRAL)) }
        val vm = newVm()
        vm.sendAndWait("質問")
        awaitUntil { vm.uiState.value.messages.size == 2 }
        val (user, reply) = vm.uiState.value.messages
        val draft = vm.report(reply.id)
        assertNotNull(draft)
        assertEquals(ReportConfig.RECIPIENT, draft!!.recipient)
        assertTrue(draft.subject.isNotBlank())
        assertTrue(draft.body.contains("OPENAI"))
        assertTrue(draft.body.contains("gpt-test"))
        assertTrue(draft.body.contains("問題のある返事"))
        assertTrue(draft.body.contains("Miku"))
        assertNull(vm.report(user.id))
        assertNull(vm.report(9_999))
    }

    @Test
    fun reportUsesPersistedLabelAfterRestartAndLlmSwitch() {
        saveCharacters(miku)
        turns.script = { flowOf(ChatEvent.TurnComplete("問題のある返事", Emotion.NEUTRAL)) }
        val vm = newVm()
        vm.sendAndWait("質問")
        val sid = vm.uiState.value.sessionId!!
        assertEquals("OPENAI:gpt-test", messagesOf(sid).last().llmLabel)
        assertNull(messagesOf(sid).first().llmLabel) // user messages carry none
        store.clear() // "process death": the next VM only has the database

        runBlocking { settings.setLlmSelection(LlmSelection(Provider.ANTHROPIC, "claude-x")) }
        val vm2 = newVm()
        awaitUntil { vm2.uiState.value.sessionId == sid && vm2.uiState.value.messages.size == 2 && vm2.uiState.value.llm?.model == "claude-x" }
        val body = vm2.report(vm2.uiState.value.messages.last().id)!!.body
        assertTrue(body, body.contains("OPENAI:gpt-test"))
        assertFalse(body, body.contains("claude-x"))
        assertFalse(body, body.contains("報告時の選択"))
    }

    @Test
    fun legacyReplyWithoutLabelFallsBackToMarkedCurrentSelection() {
        saveCharacters(miku)
        val legacy = runBlocking {
            chats.startSession(miku.id, t0).also {
                chats.append(it.id, "user", "質問", null, t0)
                chats.append(it.id, "assistant", "古い返事", Emotion.NEUTRAL, t0) // no label (pre-column data)
            }
        }
        val vm = newVm()
        awaitUntil { vm.uiState.value.sessionId == legacy.id && vm.uiState.value.messages.size == 2 }
        val body = vm.report(vm.uiState.value.messages.last().id)!!.body
        assertTrue(body, body.contains("OPENAI:gpt-test（報告時の選択）"))
    }

    // ---- voice replies ------------------------------------------------------------------------------------

    private fun collectVoice(vm: ChatViewModel): MutableList<VoiceReply> {
        val got = Collections.synchronizedList(mutableListOf<VoiceReply>())
        CoroutineScope(dispatcher).launch { vm.voiceReplies.collect { got += it } }
        scheduler.runCurrent()
        return got
    }

    @Test
    fun voiceRepliesEmitsTheFinalReply() {
        saveCharacters(miku)
        turns.script = { flowOf(ChatEvent.TurnComplete("こんにちは", Emotion.JOY)) }
        val vm = newVm()
        val got = collectVoice(vm)
        vm.sendAndWait("やあ")
        assertEquals(listOf<VoiceReply>(VoiceReply.Reply("こんにちは")), got.toList())
    }

    @Test
    fun voiceRepliesEmitsFailedWhenTheTurnFails() {
        saveCharacters(miku)
        turns.script = { flowOf(ChatEvent.Failed(LlmException(LlmErrorKind.RATE_LIMIT, "多すぎます"))) }
        val vm = newVm()
        val got = collectVoice(vm)
        vm.sendAndWait("やあ")
        assertEquals(listOf<VoiceReply>(VoiceReply.Failed), got.toList())
    }

    @Test
    fun voiceRepliesEmitsFailedWhenTheFlowEndsWithoutATerminalEvent() {
        saveCharacters(miku)
        turns.script = { flowOf(ChatEvent.Text("a")) }
        val vm = newVm()
        val got = collectVoice(vm)
        vm.sendAndWait("やあ")
        assertEquals(listOf<VoiceReply>(VoiceReply.Failed), got.toList())
    }

    @Test
    fun voiceRepliesEmitsFailedWhenSendCannotStartATurn() {
        val vm = newVm() // no character saved
        val got = collectVoice(vm)
        vm.send("やあ")
        awaitUntil { vm.uiState.value.error != null }
        assertEquals(listOf<VoiceReply>(VoiceReply.Failed), got.toList())
    }

    @Test
    fun voiceRepliesFailsOnceWhenTheTurnIsDetachedBySwitchingCharacterAndStaysSilentAfter() {
        saveCharacters(miku, rin)
        val gate = CompletableDeferred<Unit>()
        turns.script = { flow { gate.await(); emit(ChatEvent.TurnComplete("遅い返事", Emotion.NEUTRAL)) } }
        val vm = newVm()
        val got = collectVoice(vm)
        vm.send("やあ")
        awaitUntil { vm.uiState.value.busy && turns.requests.isNotEmpty() }
        vm.switchCharacter(rin.id)
        settle()
        assertEquals(listOf<VoiceReply>(VoiceReply.Failed), got.toList()) // voice mode must not wait forever
        gate.complete(Unit)
        settle(300)
        assertEquals(listOf<VoiceReply>(VoiceReply.Failed), got.toList()) // the late reply is not announced
    }

    @Test
    fun voiceRepliesFailsWhenNewConversationAbandonsARunningTurn() {
        saveCharacters(miku)
        val gate = CompletableDeferred<Unit>()
        turns.script = { flow { gate.await(); emit(ChatEvent.TurnComplete("遅い返事", Emotion.NEUTRAL)) } }
        val vm = newVm()
        val got = collectVoice(vm)
        vm.send("やあ")
        awaitUntil { vm.uiState.value.busy && turns.requests.isNotEmpty() }
        vm.newConversation()
        settle()
        assertEquals(listOf<VoiceReply>(VoiceReply.Failed), got.toList())
        gate.complete(Unit)
    }
}
