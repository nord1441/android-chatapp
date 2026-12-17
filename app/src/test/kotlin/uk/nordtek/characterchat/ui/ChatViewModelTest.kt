package uk.nordtek.characterchat.ui

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.SavedStateHandle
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
import uk.nordtek.characterchat.llm.LlmClient
import uk.nordtek.characterchat.llm.LlmImage
import uk.nordtek.characterchat.llm.LlmMessage
import uk.nordtek.characterchat.chat.NewAttachment
import uk.nordtek.characterchat.chat.PhotoSource
import android.net.Uri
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
    data class Request(val characterId: Long, val history: List<LlmMessage>, val text: String, val model: String, val images: List<LlmImage> = emptyList())

    val requests: MutableList<Request> = Collections.synchronizedList(mutableListOf())
    var script: (index: Int) -> Flow<ChatEvent> = { flowOf(ChatEvent.EmotionDetected(Emotion.JOY), ChatEvent.Text("はい"), ChatEvent.TurnComplete("はい", Emotion.JOY)) }

    override fun send(character: Character, history: List<LlmMessage>, userText: String, model: String, userImages: List<LlmImage>): Flow<ChatEvent> {
        requests += Request(character.id, history, userText, model, userImages)
        return script(requests.size - 1)
    }
}

/** Photo source over a temp attachments dir: every URI imports as a tiny JPEG unless listed in [unreadable]. */
class FakePhotoSource(private val dir: File) : PhotoSource {
    val imported: MutableList<Uri> = Collections.synchronizedList(mutableListOf())
    val discarded: MutableList<NewAttachment> = Collections.synchronizedList(mutableListOf())
    val unreadable: MutableSet<Uri> = Collections.synchronizedSet(mutableSetOf())
    private var n = 0

    override suspend fun import(uri: Uri): NewAttachment? {
        imported += uri
        if (uri in unreadable) return null
        val name = "p${n++}.jpg"
        File(dir, name).writeBytes(byteArrayOf(1, 2, n.toByte()))
        return NewAttachment(name, "image/jpeg", 10, 10)
    }

    override fun discard(a: NewAttachment) {
        discarded += a
        File(dir, a.path).delete()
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
    private val turnRegistry = uk.nordtek.characterchat.chat.TurnRegistry()
    private val recorded: MutableList<RecordedTurn> = Collections.synchronizedList(mutableListOf())
    private var recorderGate: CompletableDeferred<Unit>? = null
    @Volatile private var recorderFinished = false
    private val port = FakeAvatarPort()
    private val host = FakeAvatarHost()
    private val selection = LlmSelection(Provider.OPENAI, "gpt-test")
    private var replyDelay = 0L

    private lateinit var db: AppDatabase
    private lateinit var chats: ChatRepository
    private lateinit var attDir: File
    private lateinit var photos: FakePhotoSource
    /** The client the VM sees for capability checks (the scripted engine ignores it). */
    private var client: LlmClient? = null
    private lateinit var characters: CharacterRepository
    private lateinit var settings: SettingsStore
    private lateinit var dsScope: CoroutineScope
    private lateinit var dsFile: File
    private val store = ViewModelStore()

    /** When set, deps get [trackingIo] as ioDispatcher, and each photo-file copy records whether it ran there. */
    private var trackIo = false
    private val onIo = ThreadLocal<Boolean>()
    private val copiesOnIo: MutableList<Boolean> = Collections.synchronizedList(mutableListOf())
    private val trackingIo = object : kotlinx.coroutines.CoroutineDispatcher() {
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) =
            dispatcher.dispatch(context, Runnable { onIo.set(true); try { block.run() } finally { onIo.set(false) } })
    }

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
        attDir = java.nio.file.Files.createTempDirectory("att").toFile()
        val realFiles = uk.nordtek.characterchat.chat.DirAttachmentFiles(attDir)
        val files = object : uk.nordtek.characterchat.chat.AttachmentFiles by realFiles {
            override fun copy(path: String): String {
                copiesOnIo += onIo.get() == true
                return realFiles.copy(path)
            }
        }
        chats = ChatRepository(db.chatDao(), files)
        photos = FakePhotoSource(attDir)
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
        clientFor = { client },
        tools = FakeToolHost(emptyList()),
        notionDatabaseId = { null },
        recorder = TurnRecorder { s, name, label, user, reply, now ->
            recorded += RecordedTurn(s, name, label, user, reply, now)
            recorderGate?.await()
            recorderFinished = true
        },
        appScope = appScope,
        ioDispatcher = if (trackIo) trackingIo else dispatcher,
        engineFactory = { _, _, _ -> turns },
        sessionPolicy = policy,
        photos = photos,
        replyDelayMillis = { replyDelay },
        turns = turnRegistry,
    )

    private fun newVm(attach: Boolean = true, policy: SessionPolicy = SessionPolicy(), saved: SavedStateHandle? = null): ChatViewModel {
        val factory = if (saved == null) ChatViewModelFactory(deps(policy), clock, dispatcher) else object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = ChatViewModel(deps(policy), clock, dispatcher, saved) as T
        }
        val vm = ViewModelProvider(store, factory)[ChatViewModel::class.java]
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
    fun startConversationWithSameCharacterStartsNewSession() {
        saveCharacters(miku, rin)
        val vm = newVm()
        vm.sendAndWait("一")
        val first = vm.uiState.value.sessionId
        val current = vm.uiState.value.character?.id
        vm.startConversationWith(current)
        awaitUntil { vm.uiState.value.sessionId == null && vm.uiState.value.messages.isEmpty() }
        assertEquals(current, vm.uiState.value.character?.id)
        vm.sendAndWait("二")
        assertNotEquals(first, vm.uiState.value.sessionId)
    }

    @Test
    fun startConversationWithOtherCharacterSwitchesAndStartsNewSession() {
        saveCharacters(miku, rin)
        val vm = newVm()
        vm.sendAndWait("一")
        val first = vm.uiState.value.sessionId
        val other = listOf(miku, rin).first { it.id != vm.uiState.value.character?.id }
        vm.startConversationWith(other.id)
        awaitUntil { vm.uiState.value.character?.id == other.id && vm.uiState.value.sessionId == null }
        vm.sendAndWait("二")
        assertNotEquals(first, vm.uiState.value.sessionId)
    }

    @Test
    fun startConversationWithNullKeepsCharacter() {
        saveCharacters(miku, rin)
        val vm = newVm()
        vm.sendAndWait("一")
        val current = vm.uiState.value.character?.id
        vm.startConversationWith(null)
        awaitUntil { vm.uiState.value.sessionId == null && vm.uiState.value.messages.isEmpty() }
        assertEquals(current, vm.uiState.value.character?.id)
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

    // ---- photos ---------------------------------------------------------------------------------------------

    private fun uris(n: Int, from: Int = 1) = (from until from + n).map { Uri.parse("content://photos/$it") }

    /** A VM whose selected model accepts images. */
    private fun photoVm(): ChatViewModel {
        saveCharacters(miku)
        client = FakeLlmClient(images = true) { _ -> flowOf() }
        val vm = newVm()
        awaitUntil { vm.uiState.value.photosSupported }
        return vm
    }

    private fun ChatViewModel.addAndWait(n: Int) {
        val before = uiState.value.draftPhotos.size
        addPhotos(uris(n, from = before + 1))
        awaitUntil { uiState.value.draftPhotos.size == before + n }
    }

    private fun ChatViewModel.sendDraftAndWait() {
        send()
        awaitUntil { idle() && uiState.value.streamingText.isEmpty() }
        settle()
    }

    @Test
    fun sendWithPhotosStoresAttachmentsAndSendsImages() {
        val vm = photoVm()
        vm.addAndWait(2)
        vm.setDraftText("見て")
        vm.sendDraftAndWait()
        val sid = vm.uiState.value.sessionId!!
        val user = messagesOf(sid).first { it.role == "user" }
        assertEquals(2, user.attachments.size)
        assertEquals("見て", user.text)
        assertEquals(2, turns.requests[0].images.size)
        assertEquals("見て", turns.requests[0].text)
        assertTrue(vm.uiState.value.draftPhotos.isEmpty())
        assertEquals("", vm.uiState.value.draftText)
    }

    @Test
    fun photoOnlySendIsAllowed() {
        val vm = photoVm()
        vm.addAndWait(1)
        vm.sendDraftAndWait()
        assertEquals(1, turns.requests.size)
        assertEquals("", turns.requests[0].text)
        assertEquals(1, turns.requests[0].images.size)
    }

    @Test
    fun emptyDraftDoesNothing() {
        val vm = photoVm()
        vm.setDraftText("   ")
        vm.send()
        settle()
        assertTrue(turns.requests.isEmpty())
        assertFalse(vm.uiState.value.busy)
    }

    @Test
    fun addPhotosOverLimitKeepsFirstFourAndNotices() {
        val vm = photoVm()
        val six = uris(6)
        vm.addPhotos(six)
        awaitUntil { vm.uiState.value.notice != null && vm.uiState.value.draftPhotos.size == 4 }
        settle()
        assertEquals(4, vm.uiState.value.draftPhotos.size)
        assertEquals(ChatNotice.PHOTOS_LIMIT, vm.uiState.value.notice)
        assertEquals(six.take(4), photos.imported.toList())
        vm.dismissNotice()
        assertNull(vm.uiState.value.notice)
    }

    @Test
    fun unreadablePhotoIsSkippedWithNotice() {
        val vm = photoVm()
        val u = uris(1)
        photos.unreadable += u
        vm.addPhotos(u)
        awaitUntil { vm.uiState.value.notice != null }
        assertEquals(ChatNotice.PHOTO_UNREADABLE, vm.uiState.value.notice)
        assertTrue(vm.uiState.value.draftPhotos.isEmpty())
    }

    @Test
    fun removePhotoDiscardsItsFile() {
        val vm = photoVm()
        vm.addAndWait(2)
        val first = vm.uiState.value.draftPhotos[0]
        vm.removePhoto(0)
        assertEquals(listOf(first), photos.discarded.toList())
        assertEquals(1, vm.uiState.value.draftPhotos.size)
        assertFalse(File(attDir, first.path).exists())
    }

    @Test
    fun newConversationDiscardsUnsentPhotos() {
        val vm = photoVm()
        vm.addAndWait(1)
        val p = vm.uiState.value.draftPhotos.single()
        vm.newConversation()
        assertTrue(vm.uiState.value.draftPhotos.isEmpty())
        assertEquals(listOf(p), photos.discarded.toList())
    }

    @Test
    fun unsupportedModelBlocksPhotoSend() {
        saveCharacters(miku)
        client = FakeLlmClient(images = false) { _ -> flowOf() }
        val vm = newVm()
        settle()
        assertFalse(vm.uiState.value.photosSupported)
        vm.addPhotos(uris(1)) // e.g. picked before the model was switched
        awaitUntil { vm.uiState.value.draftPhotos.size == 1 }
        vm.setDraftText("見て")
        vm.send()
        settle()
        assertTrue(turns.requests.isEmpty())
        assertEquals(ChatNotice.PHOTOS_UNSUPPORTED, vm.uiState.value.notice)
        assertEquals(1, vm.uiState.value.draftPhotos.size)
        assertEquals("見て", vm.uiState.value.draftText)
        assertFalse(vm.uiState.value.busy)
        vm.dismissNotice()
        var opened = false
        vm.onAttachPressed { opened = true }
        awaitUntil { vm.uiState.value.notice != null }
        assertFalse(opened)
        assertEquals(ChatNotice.PHOTOS_UNSUPPORTED, vm.uiState.value.notice)
    }

    @Test
    fun attachIsAllowedForImageModels() {
        val vm = photoVm()
        var opened = false
        vm.onAttachPressed { opened = true }
        awaitUntil { opened }
        assertNull(vm.uiState.value.notice)
    }

    @Test
    fun keyAddedAfterSelectionAllowsAttach() {
        saveCharacters(miku)
        client = null // no key for the selected provider yet
        val vm = newVm()
        settle()
        assertFalse(vm.uiState.value.photosSupported)
        client = FakeLlmClient(images = true) { _ -> flowOf() } // the key is saved; the selection is unchanged
        var opened = false
        vm.onAttachPressed { opened = true }
        awaitUntil { opened }
        assertNull(vm.uiState.value.notice)
        assertTrue(vm.uiState.value.photosSupported)
    }

    @Test
    fun recheckPhotoSupportPicksUpANewKey() {
        saveCharacters(miku)
        client = null
        val vm = newVm()
        settle()
        assertFalse(vm.uiState.value.photosSupported)
        client = FakeLlmClient(images = true) { _ -> flowOf() }
        vm.recheckPhotoSupport()
        awaitUntil { vm.uiState.value.photosSupported }
        client = null
        vm.recheckPhotoSupport()
        awaitUntil { !vm.uiState.value.photosSupported }
    }

    @Test
    fun staleSupportedFlagDoesNotSendPhotosAsPlaceholders() {
        val vm = photoVm()
        vm.addAndWait(1)
        val p = vm.uiState.value.draftPhotos.single()
        vm.setDraftText("見て")
        client = FakeLlmClient(images = false) { _ -> flowOf() } // e.g. the key was replaced behind the cached flag
        assertTrue(vm.uiState.value.photosSupported)
        vm.send()
        awaitUntil { vm.idle() && vm.uiState.value.notice != null }
        settle()
        assertTrue(turns.requests.isEmpty())
        assertEquals(ChatNotice.PHOTOS_UNSUPPORTED, vm.uiState.value.notice)
        assertEquals(listOf(p), vm.uiState.value.draftPhotos)
        assertEquals("見て", vm.uiState.value.draftText)
        assertTrue(File(attDir, p.path).exists())
        assertTrue(photos.discarded.isEmpty())
        assertNull(vm.uiState.value.error)
        assertTrue(sessions().all { messagesOf(it.id).isEmpty() })
        assertFalse(vm.uiState.value.photosSupported)
    }

    @Test
    fun historyUsesImagesAllowedFromCapability() {
        saveCharacters(miku)
        File(attDir, "old.jpg").writeBytes(byteArrayOf(9, 9))
        val recent = runBlocking {
            chats.startSession(miku.id, t0.minus(Duration.ofMinutes(1))).also {
                chats.append(it.id, "user", "前", null, t0.minus(Duration.ofMinutes(1)), attachments = listOf(NewAttachment("old.jpg", "image/jpeg", 2, 2)))
                chats.append(it.id, "assistant", "うん", Emotion.NEUTRAL, t0.minus(Duration.ofMinutes(1)))
            }
        }
        client = FakeLlmClient(images = false) { _ -> flowOf() }
        val vm = newVm()
        awaitUntil { vm.uiState.value.sessionId == recent.id }
        vm.sendAndWait("続き")
        assertEquals(LlmMessage.User("[写真1枚] 前"), turns.requests[0].history.first())

        client = FakeLlmClient(images = true) { _ -> flowOf() }
        vm.switchLlm(LlmSelection(Provider.ANTHROPIC, "claude-test"))
        awaitUntil { vm.uiState.value.photosSupported }
        vm.sendAndWait("もう一回")
        val first = turns.requests[1].history.first() as LlmMessage.User
        assertEquals("前", first.text)
        assertEquals(1, first.images.size)
    }

    @Test
    fun retryResendsSamePhotosWithoutDuplicating() {
        turns.script = { i ->
            if (i == 0) flowOf(ChatEvent.Failed(LlmException(LlmErrorKind.NETWORK, "通信に失敗しました")))
            else flowOf(ChatEvent.TurnComplete("見えたよ", Emotion.NEUTRAL))
        }
        val vm = photoVm()
        vm.addAndWait(1)
        vm.setDraftText("見て")
        vm.sendDraftAndWait()
        assertTrue(vm.uiState.value.error!!.canRetry)
        assertFalse(vm.uiState.value.error!!.canRetryWithoutPhotos)
        vm.retry()
        awaitUntil { vm.idle() && turns.requests.size == 2 }
        settle()
        assertEquals(1, turns.requests[1].images.size)
        assertEquals(turns.requests[0], turns.requests[1])
        val sid = vm.uiState.value.sessionId!!
        val atts = runBlocking { db.chatDao().allAttachmentPaths() }
        assertEquals(1, atts.size)
        assertEquals(listOf("user", "assistant"), messagesOf(sid).map { it.role })
    }

    private fun failWith(code: Int?, kind: LlmErrorKind = LlmErrorKind.OTHER) {
        turns.script = { i ->
            if (i == 0) flowOf(ChatEvent.Failed(LlmException(kind, "x", httpCode = code)))
            else flowOf(ChatEvent.TurnComplete("ok", Emotion.NEUTRAL))
        }
    }

    @Test
    fun badRequestWithPhotosOffersRetryWithoutPhotos() {
        failWith(400)
        val vm = photoVm()
        vm.addAndWait(1)
        vm.sendDraftAndWait()
        val e = vm.uiState.value.error!!
        assertTrue(e.canRetryWithoutPhotos)
        assertTrue(e.canRetry)
        assertEquals("いまのモデルは画像に対応していないかもしれません", e.message)
    }

    @Test
    fun payloadErrorsWithPhotosOfferRetryWithoutPhotos() {
        for (code in listOf(400, 413, 422)) {
            turns.requests.clear()
            failWith(code)
            val vm = photoVm()
            vm.addAndWait(1)
            vm.sendDraftAndWait()
            val e = vm.uiState.value.error!!
            assertTrue("HTTP $code", e.canRetryWithoutPhotos)
            assertEquals("いまのモデルは画像に対応していないかもしれません", e.message)
            store.clear()
        }
    }

    @Test
    fun badRequestWithoutPhotosDoesNotOfferRetryWithoutPhotos() {
        failWith(400)
        val vm = photoVm()
        vm.sendAndWait("やあ")
        val e = vm.uiState.value.error!!
        assertFalse(e.canRetryWithoutPhotos)
        assertEquals("x", e.message)
    }

    @Test
    fun authAndRateLimitErrorsWithPhotosDoNotOfferRetryWithoutPhotos() {
        for ((code, kind) in listOf(400 to LlmErrorKind.INVALID_KEY, 401 to LlmErrorKind.INVALID_KEY, 403 to LlmErrorKind.INVALID_KEY, 429 to LlmErrorKind.RATE_LIMIT, 500 to LlmErrorKind.OTHER)) {
            turns.requests.clear()
            failWith(code, kind)
            val vm = photoVm()
            vm.addAndWait(1)
            vm.sendDraftAndWait()
            val e = vm.uiState.value.error!!
            assertFalse("HTTP $code", e.canRetryWithoutPhotos)
            assertEquals("x", e.message)
            store.clear()
        }
    }

    @Test
    fun retryWithoutPhotosStripsAllImages() {
        val vm = photoVm()
        vm.sendAndWait("前") // an earlier turn
        turns.requests.clear()
        turns.script = { i ->
            if (i == 0) flowOf(ChatEvent.Failed(LlmException(LlmErrorKind.OTHER, "x", httpCode = 400)))
            else flowOf(ChatEvent.TurnComplete("ok", Emotion.NEUTRAL))
        }
        vm.addAndWait(1)
        vm.setDraftText("見て")
        vm.sendDraftAndWait()
        assertTrue(vm.uiState.value.error!!.canRetryWithoutPhotos)
        vm.retryWithoutPhotos()
        awaitUntil { vm.idle() && turns.requests.size == 2 }
        settle()
        val r = turns.requests[1]
        assertTrue(r.images.isEmpty())
        assertEquals("[写真1枚] 見て", r.text)
        assertTrue(r.history.filterIsInstance<LlmMessage.User>().all { it.images.isEmpty() })
        assertNull(vm.uiState.value.error)
        assertEquals(1, runBlocking { db.chatDao().allAttachmentPaths() }.size)
    }

    @Test
    fun retryWithoutPhotosStripsHistoryImagesToo() {
        val vm = photoVm()
        vm.addAndWait(1)
        vm.sendDraftAndWait() // earlier photo turn, sent fine
        turns.script = { i ->
            if (i == 1) flowOf(ChatEvent.Failed(LlmException(LlmErrorKind.OTHER, "x", httpCode = 400)))
            else flowOf(ChatEvent.TurnComplete("ok", Emotion.NEUTRAL))
        }
        vm.addAndWait(1)
        vm.sendDraftAndWait()
        assertEquals(1, (turns.requests[1].history.first() as LlmMessage.User).images.size)
        vm.retryWithoutPhotos()
        awaitUntil { vm.idle() && turns.requests.size == 3 }
        assertEquals(LlmMessage.User("[写真1枚]"), turns.requests[2].history.first())
        assertEquals("[写真1枚]", turns.requests[2].text)
    }

    @Test
    fun memoryGetsPlaceholderText() {
        val vm = photoVm()
        vm.addAndWait(2)
        vm.setDraftText("見て")
        vm.sendDraftAndWait()
        awaitUntil { recorded.isNotEmpty() }
        assertEquals("[写真2枚] 見て", recorded[0].userText)
    }

    @Test
    fun sendTextWhileBusyLeavesTheDraftAlone() {
        val gate = CompletableDeferred<Unit>()
        turns.script = { flow { gate.await(); emit(ChatEvent.TurnComplete("ok", Emotion.NEUTRAL)) } }
        val vm = photoVm()
        vm.send("一")
        awaitUntil { vm.uiState.value.busy && turns.requests.size == 1 }
        vm.setDraftText("abc")
        vm.addAndWait(1)
        vm.send("x")
        settle()
        assertEquals(1, turns.requests.size)
        assertEquals("abc", vm.uiState.value.draftText)
        assertEquals(1, vm.uiState.value.draftPhotos.size)
        gate.complete(Unit)
        awaitUntil { vm.idle() }
    }

    @Test
    fun sendTextSendsOnlyThatTextAndKeepsTheDraft() {
        val vm = photoVm()
        vm.setDraftText("abc")
        vm.addAndWait(1)
        val photo = vm.uiState.value.draftPhotos.single()
        vm.sendAndWait("x")
        val r = turns.requests.single()
        assertEquals("x", r.text)
        assertTrue(r.images.isEmpty())
        assertEquals("abc", vm.uiState.value.draftText)
        assertEquals(listOf(photo), vm.uiState.value.draftPhotos)
        val user = messagesOf(vm.uiState.value.sessionId!!).first { it.role == "user" }
        assertEquals("x", user.text)
        assertTrue(user.attachments.isEmpty())
        assertTrue(photos.discarded.isEmpty())
    }

    @Test
    fun sendTextWithUnsupportedDraftPhotosStillSendsTheText() {
        saveCharacters(miku)
        client = FakeLlmClient(images = false) { _ -> flowOf() }
        val vm = newVm()
        vm.addPhotos(uris(1))
        awaitUntil { vm.uiState.value.draftPhotos.size == 1 }
        vm.setDraftText("abc")
        vm.sendAndWait("x")
        assertEquals("x", turns.requests.single().text)
        assertNull(vm.uiState.value.notice)
        assertEquals("abc", vm.uiState.value.draftText)
        assertEquals(1, vm.uiState.value.draftPhotos.size)
    }

    @Test
    fun sendTextWrapperStillWorks() {
        saveCharacters(miku)
        val vm = newVm()
        vm.sendAndWait("やあ")
        assertEquals("やあ", turns.requests.single().text)
        assertEquals("", vm.uiState.value.draftText)
    }

    // ---- edit and branch ------------------------------------------------------------------------------------

    private fun ChatViewModel.userMessage(text: String) = uiState.value.messages.first { it.role == "user" && it.text == text }

    private fun ChatViewModel.branchAndWait(messageId: Long) {
        startBranchEdit(messageId)
        awaitUntil { uiState.value.branchFromMessageId == messageId }
    }

    @Test
    fun branchEditPrefillsDraft() {
        val vm = photoVm()
        vm.addAndWait(1)
        vm.setDraftText("パスタにした")
        vm.sendDraftAndWait()
        val u1 = vm.userMessage("パスタにした")
        vm.branchAndWait(u1.id)
        val s = vm.uiState.value
        assertEquals("パスタにした", s.draftText)
        assertEquals(1, s.draftPhotos.size)
        assertNotEquals(u1.attachments.single().path, s.draftPhotos.single().path)
        assertTrue(File(attDir, s.draftPhotos.single().path).exists())
        assertEquals(u1.id, s.branchFromMessageId)
    }

    @Test
    fun branchEditOfPhotoOnlyMessage() {
        val vm = photoVm()
        vm.addAndWait(1)
        vm.sendDraftAndWait()
        val u1 = vm.uiState.value.messages.first { it.role == "user" }
        val original = vm.uiState.value.sessionId!!
        vm.branchAndWait(u1.id)
        assertEquals("", vm.uiState.value.draftText)
        val copy = vm.uiState.value.draftPhotos.single()
        vm.sendDraftAndWait()
        assertEquals(2, turns.requests.size)
        assertEquals("", turns.requests.last().text)
        assertEquals(1, turns.requests.last().images.size)
        val branch = vm.uiState.value.sessionId!!
        assertNotEquals(original, branch)
        val sent = messagesOf(branch).single { it.role == "user" }
        assertEquals(copy.path, sent.attachments.single().path)
        assertTrue("sent photo kept", File(attDir, copy.path).exists())
        assertTrue(photos.discarded.isEmpty())
    }

    @Test
    fun branchSendCreatesNewSessionAndKeepsOriginal() {
        saveCharacters(miku)
        val vm = newVm()
        vm.sendAndWait("一")
        vm.sendAndWait("二")
        val original = vm.uiState.value.sessionId!!
        vm.branchAndWait(vm.userMessage("二").id)
        assertEquals("二", vm.uiState.value.draftText)
        vm.setDraftText("オムライスにした")
        vm.sendDraftAndWait()
        val branch = vm.uiState.value.sessionId!!
        assertNotEquals(original, branch)
        assertNull(vm.uiState.value.branchFromMessageId)
        assertEquals(listOf("一", "はい", "オムライスにした", "はい"), messagesOf(branch).map { it.text })
        assertEquals(listOf("一", "はい", "二", "はい"), messagesOf(original).map { it.text })
        assertEquals(listOf("一", "はい", "オムライスにした", "はい"), vm.uiState.value.messages.map { it.text })
        assertEquals(listOf(LlmMessage.User("一"), LlmMessage.Assistant("[emotion:joy]はい", emptyList())), turns.requests.last().history)
        assertEquals("オムライスにした", turns.requests.last().text)
        assertEquals(original, sessions().first { it.id == branch }.branchedFromSessionId)
        awaitUntil { recorded.size == 3 }
        assertEquals(branch, recorded.last().session.id)
        assertNull(recorded.last().session.notionPageId) // a brand-new session for long-term memory
        // the next send continues the branch
        vm.sendAndWait("三")
        assertEquals(branch, vm.uiState.value.sessionId)
    }

    @Test
    fun branchOfABranchIsAllowed() {
        saveCharacters(miku)
        val vm = newVm()
        vm.sendAndWait("一")
        vm.sendAndWait("二")
        vm.branchAndWait(vm.userMessage("二").id)
        vm.setDraftText("二b")
        vm.sendDraftAndWait()
        val first = vm.uiState.value.sessionId!!
        vm.branchAndWait(vm.userMessage("二b").id)
        vm.setDraftText("二c")
        vm.sendDraftAndWait()
        val second = vm.uiState.value.sessionId!!
        assertNotEquals(first, second)
        assertEquals(listOf("一", "はい", "二c", "はい"), messagesOf(second).map { it.text })
        assertEquals(listOf("一", "はい", "二b", "はい"), messagesOf(first).map { it.text })
    }

    @Test
    fun branchEditIgnoredWhileBusy() {
        saveCharacters(miku)
        val gate = CompletableDeferred<Unit>()
        turns.script = { flow { gate.await(); emit(ChatEvent.TurnComplete("はい", Emotion.NEUTRAL)) } }
        val vm = newVm()
        vm.send("一")
        awaitUntil { vm.uiState.value.busy && vm.uiState.value.messages.isNotEmpty() }
        vm.startBranchEdit(vm.userMessage("一").id)
        settle()
        assertNull(vm.uiState.value.branchFromMessageId)
        assertEquals("", vm.uiState.value.draftText)
        gate.complete(Unit)
        awaitUntil { vm.idle() }
    }

    @Test
    fun branchEditIgnoresAssistantMessages() {
        saveCharacters(miku)
        val vm = newVm()
        vm.sendAndWait("一")
        vm.startBranchEdit(vm.uiState.value.messages.first { it.role == "assistant" }.id)
        settle()
        assertNull(vm.uiState.value.branchFromMessageId)
        assertEquals("", vm.uiState.value.draftText)
    }

    @Test
    fun branchEditReplacesUnsentPhotos() {
        val vm = photoVm()
        vm.setDraftText("一")
        vm.sendDraftAndWait()
        vm.addAndWait(1)
        val unsent = vm.uiState.value.draftPhotos.single()
        vm.branchAndWait(vm.userMessage("一").id)
        assertEquals("一", vm.uiState.value.draftText)
        assertTrue(vm.uiState.value.draftPhotos.isEmpty())
        assertEquals(listOf(unsent), photos.discarded.toList())
    }

    @Test
    fun cancelBranchEditClearsDraftAndDiscardsCopies() {
        val vm = photoVm()
        vm.addAndWait(1)
        vm.setDraftText("パスタにした")
        vm.sendDraftAndWait()
        val u1 = vm.userMessage("パスタにした")
        vm.branchAndWait(u1.id)
        val copy = vm.uiState.value.draftPhotos.single()
        vm.cancelBranchEdit()
        val s = vm.uiState.value
        assertNull(s.branchFromMessageId)
        assertEquals("", s.draftText)
        assertTrue(s.draftPhotos.isEmpty())
        assertFalse(File(attDir, copy.path).exists())
        assertTrue("original photo untouched", File(attDir, u1.attachments.single().path).exists())
    }

    @Test
    fun newConversationLeavesBranchEditAndDiscardsCopies() {
        val vm = photoVm()
        vm.addAndWait(1)
        vm.setDraftText("パスタにした")
        vm.sendDraftAndWait()
        vm.branchAndWait(vm.userMessage("パスタにした").id)
        val copy = vm.uiState.value.draftPhotos.single()
        vm.newConversation()
        val s = vm.uiState.value
        assertNull(s.branchFromMessageId)
        assertEquals("", s.draftText)
        assertTrue(s.draftPhotos.isEmpty())
        assertFalse(File(attDir, copy.path).exists())
    }

    @Test
    fun switchCharacterLeavesBranchEdit() {
        saveCharacters(miku, rin)
        val vm = newVm()
        vm.sendAndWait("一")
        vm.branchAndWait(vm.userMessage("一").id)
        vm.switchCharacter(rin.id)
        awaitUntil { vm.uiState.value.character?.id == rin.id }
        assertNull(vm.uiState.value.branchFromMessageId)
        assertEquals("", vm.uiState.value.draftText)
    }

    @Test
    fun failedBranchKeepsDraftAndBranchMode() {
        val vm = photoVm()
        vm.addAndWait(1)
        vm.setDraftText("パスタにした")
        vm.sendDraftAndWait()
        val original = vm.uiState.value.sessionId!!
        val u1 = vm.userMessage("パスタにした")
        vm.branchAndWait(u1.id)
        val copy = vm.uiState.value.draftPhotos.single()
        runBlocking { chats.deleteLocal(original) } // deleted behind the screen's back: branch() throws
        vm.setDraftText("オムライスにした")
        vm.sendDraftAndWait()
        val s = vm.uiState.value
        assertEquals(ChatError(null, ChatViewModel.SAVE_FAILED, false), s.error)
        assertEquals("オムライスにした", s.draftText)
        assertEquals(listOf(copy), s.draftPhotos)
        assertTrue(File(attDir, copy.path).exists())
        assertEquals(u1.id, s.branchFromMessageId)
        assertEquals(1, turns.requests.size)
    }

    @Test
    fun branchCopiesPhotosOffTheMainThread() {
        trackIo = true
        val vm = photoVm()
        vm.addAndWait(1)
        vm.setDraftText("一")
        vm.sendDraftAndWait()
        vm.sendAndWait("二")
        vm.branchAndWait(vm.userMessage("二").id) // "二" has no photos: nothing copied for the draft
        assertTrue(copiesOnIo.isEmpty())
        vm.setDraftText("二b")
        vm.sendDraftAndWait()
        assertEquals(listOf("一", "はい", "二b", "はい"), messagesOf(vm.uiState.value.sessionId!!).map { it.text })
        assertEquals(listOf(true), copiesOnIo.toList()) // the photo of "一", copied by branch() on the io dispatcher
    }

    // ---- saved state (process death) ------------------------------------------------------------------------

    /** What survives process death: the handle's values, as a Bundle would carry them. */
    private fun afterProcessDeath(h: SavedStateHandle): SavedStateHandle {
        settle()
        store.clear()
        return SavedStateHandle(h.keys().associateWith { h.get<Any?>(it) })
    }

    @Test
    fun draftTextSurvivesProcessDeath() {
        saveCharacters(miku)
        val h = SavedStateHandle()
        val vm = newVm(saved = h)
        vm.setDraftText("書きかけ")
        val vm2 = newVm(saved = afterProcessDeath(h))
        assertEquals("書きかけ", vm2.uiState.value.draftText)
        assertNull(vm2.uiState.value.branchFromMessageId)
    }

    @Test
    fun branchEditSurvivesProcessDeathWithoutItsPhotos() {
        val h = SavedStateHandle()
        saveCharacters(miku)
        client = FakeLlmClient(images = true) { _ -> flowOf() }
        val vm = newVm(saved = h)
        awaitUntil { vm.uiState.value.photosSupported }
        vm.addAndWait(1)
        vm.setDraftText("一")
        vm.sendDraftAndWait()
        vm.sendAndWait("二")
        val original = vm.uiState.value.sessionId!!
        val u2 = vm.userMessage("二")
        vm.branchAndWait(u2.id)
        vm.setDraftText("二b")
        val vm2 = newVm(saved = afterProcessDeath(h))
        awaitUntil { vm2.uiState.value.messages.isNotEmpty() }
        val s = vm2.uiState.value
        assertEquals(original, s.sessionId)
        assertEquals("二b", s.draftText)
        assertEquals(u2.id, s.branchFromMessageId)
        assertTrue(s.draftPhotos.isEmpty())
        vm2.sendDraftAndWait()
        val branch = vm2.uiState.value.sessionId!!
        assertNotEquals(original, branch)
        assertEquals(listOf("一", "はい", "二b", "はい"), messagesOf(branch).map { it.text })
    }

    @Test
    fun restoredBranchEditIsDroppedWhenItsMessageIsGone() {
        saveCharacters(miku)
        val h = SavedStateHandle()
        val vm = newVm(saved = h)
        vm.sendAndWait("一")
        val sid = vm.uiState.value.sessionId!!
        vm.branchAndWait(vm.userMessage("一").id)
        vm.setDraftText("一b")
        val restored = afterProcessDeath(h)
        runBlocking { chats.deleteLocal(sid) }
        val vm2 = newVm(saved = restored)
        val s = vm2.uiState.value
        assertNull(s.sessionId)
        assertNull(s.branchFromMessageId)
        assertEquals("一b", s.draftText) // the text is kept as an ordinary draft
    }

    // ---- delayed replies ----------------------------------------------------------------------------------

    private fun enableDelay(ms: Long) { replyDelay = ms; runBlocking { settings.setDelayedReplyEnabled(true) } }

    @Test
    fun delayedReplyWaitsThenAnswersWithOnlineAndTyping() {
        saveCharacters(miku)
        enableDelay(60_000)
        val vm = newVm()
        vm.send("やあ")
        awaitUntil { vm.uiState.value.waiting }
        assertTrue(vm.uiState.value.busy)
        assertFalse(vm.uiState.value.typing)
        assertFalse(vm.uiState.value.online)
        assertEquals(0, turns.requests.size)
        assertEquals(1, runBlocking { settings.pendingReplies() }.size)

        scheduler.advanceTimeBy(59_000); settle(50)
        assertEquals(0, turns.requests.size)
        assertTrue(vm.uiState.value.waiting)

        scheduler.advanceTimeBy(1_001)
        awaitUntil { vm.idle() }
        settle()
        assertEquals(1, turns.requests.size)
        assertFalse(vm.uiState.value.waiting)
        assertFalse(vm.uiState.value.typing)
        assertTrue(vm.uiState.value.online)
        assertTrue(runBlocking { settings.pendingReplies() }.isEmpty())
        assertEquals(listOf("user", "assistant"), messagesOf(vm.uiState.value.sessionId!!).map { it.role })

        scheduler.advanceTimeBy(ChatViewModel.ONLINE_AFTER_REPLY_MS + 1); settle(50)
        assertFalse(vm.uiState.value.online)
    }

    @Test
    fun messagesSentWhileAwayAreAnsweredTogether() {
        saveCharacters(miku)
        enableDelay(60_000)
        val vm = newVm()
        vm.send("one")
        awaitUntil { vm.uiState.value.waiting }
        vm.send("two")
        settle()
        assertEquals(listOf("one", "two"), messagesOf(vm.uiState.value.sessionId!!).map { it.text })

        scheduler.advanceTimeBy(60_001)
        awaitUntil { vm.idle() }
        settle()
        assertEquals(1, turns.requests.size) // the second message did not start another wait or another turn
        assertEquals("one\ntwo", turns.requests[0].text)
    }

    @Test
    fun delayIsOffByDefault() {
        saveCharacters(miku)
        replyDelay = 60_000
        val vm = newVm()
        assertFalse(vm.uiState.value.online)
        vm.sendAndWait("hi")
        assertEquals(1, turns.requests.size)
        assertFalse(vm.uiState.value.waiting)
        assertTrue(vm.uiState.value.online) // she answered at once: online until 30 s after the reply
        scheduler.advanceTimeBy(ChatViewModel.ONLINE_AFTER_REPLY_MS + 1); settle(50)
        assertFalse(vm.uiState.value.online)
    }

    @Test
    fun leavingTheConversationDuringTheWaitStillGetsTheReply() {
        saveCharacters(miku, rin)
        enableDelay(60_000)
        val vm = newVm()
        vm.send("hi")
        awaitUntil { vm.uiState.value.waiting }
        val first = vm.uiState.value.sessionId!!
        assertTrue(vm.uiState.value.working)

        vm.newConversation() // or a character switch: the wait goes on
        settle()
        assertFalse(vm.uiState.value.waiting)
        assertFalse(vm.uiState.value.busy)
        assertTrue(vm.uiState.value.working) // the process must be kept alive for the left-behind wait
        assertEquals(0, turns.requests.size)

        val background = mutableListOf<VoiceReply>()
        val collector = CoroutineScope(dispatcher).launch { vm.backgroundReplies.collect { background += it } }
        scheduler.advanceTimeBy(60_001)
        awaitUntil { turns.requests.size == 1 && !vm.uiState.value.working }
        settle()
        collector.cancel()
        assertEquals(listOf("user", "assistant"), messagesOf(first).map { it.role }) // answered in its own session
        assertEquals(listOf<VoiceReply>(VoiceReply.Reply("はい")), background)
        assertFalse(vm.uiState.value.online) // the shown (new) conversation is not touched
        assertFalse(vm.uiState.value.typing)
        assertNull(vm.uiState.value.sessionId)
        assertTrue(runBlocking { settings.pendingReplies() }.isEmpty())
    }

    @Test
    fun turnRegistry_marksTheSessionWhileAReplyIsInFlight() {
        saveCharacters(miku)
        val gate = CompletableDeferred<Unit>()
        turns.script = { kotlinx.coroutines.flow.flow { gate.await(); emit(ChatEvent.Text("はい")); emit(ChatEvent.TurnComplete("はい", Emotion.JOY)) } }
        val vm = newVm()
        vm.send("hi")
        awaitUntil { turns.requests.size == 1 }
        val s = vm.uiState.value.sessionId!!
        assertTrue(turnRegistry.isBusy(s))
        gate.complete(Unit)
        awaitUntil { !vm.uiState.value.working }
        assertFalse(turnRegistry.isBusy(s))
    }

    @Test
    fun turnRegistry_isClearedWhenTheTurnFails() {
        saveCharacters(miku)
        turns.script = { kotlinx.coroutines.flow.flow { throw IllegalStateException("engine down") } }
        val vm = newVm()
        vm.send("hi")
        awaitUntil { turns.requests.size == 1 && !vm.uiState.value.working }
        assertFalse(turnRegistry.isBusy(vm.uiState.value.sessionId!!))
    }

    @Test
    fun turnRegistry_coversTheWaitAndALeftBehindConversation() {
        saveCharacters(miku, rin)
        enableDelay(60_000)
        val vm = newVm()
        vm.send("hi")
        awaitUntil { vm.uiState.value.waiting }
        val first = vm.uiState.value.sessionId!!
        assertTrue(turnRegistry.isBusy(first)) // waiting for the delayed reply
        vm.newConversation()
        settle()
        assertTrue(turnRegistry.isBusy(first)) // left behind but still answering
        scheduler.advanceTimeBy(60_001)
        awaitUntil { turns.requests.size == 1 && !vm.uiState.value.working }
        assertFalse(turnRegistry.isBusy(first))
    }

    @Test
    fun switchingCharacterDuringTheWaitStillGetsTheReply() {
        saveCharacters(miku, rin)
        enableDelay(60_000)
        val vm = newVm()
        vm.send("hi")
        awaitUntil { vm.uiState.value.waiting }
        val first = vm.uiState.value.sessionId!!
        vm.switchCharacter(rin.id)
        settle()
        assertFalse(vm.uiState.value.waiting)
        scheduler.advanceTimeBy(60_001)
        awaitUntil { turns.requests.size == 1 && !vm.uiState.value.working }
        settle()
        assertEquals(miku.id, turns.requests[0].characterId)
        assertEquals(listOf("user", "assistant"), messagesOf(first).map { it.role })
        assertEquals(rin.id, vm.uiState.value.character?.id)
    }

    @Test
    fun restartKeepsTheRemainingWait() {
        saveCharacters(miku)
        val row = runBlocking { chats.startSession(miku.id, clock.instant()) }
        runBlocking {
            chats.append(row.id, "user", "前の話", null, clock.instant())
            chats.append(row.id, "assistant", "うん", Emotion.NEUTRAL, clock.instant())
            chats.append(row.id, "user", "まだ？", null, clock.instant())
            settings.putPendingReply(uk.nordtek.characterchat.data.PendingReply(row.id, clock.millis() + 30_000))
        }
        val vm = newVm()
        awaitUntil { vm.uiState.value.waiting }
        assertEquals(0, turns.requests.size)
        scheduler.advanceTimeBy(30_001)
        awaitUntil { vm.idle() }
        settle()
        assertEquals(1, turns.requests.size)
        assertEquals("まだ？", turns.requests[0].text)
        assertEquals(2, turns.requests[0].history.size)
    }
}
