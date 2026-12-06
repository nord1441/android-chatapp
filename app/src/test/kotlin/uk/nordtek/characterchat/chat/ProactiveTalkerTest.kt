package uk.nordtek.characterchat.chat

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.character.CharacterRepository
import uk.nordtek.characterchat.character.Transform
import uk.nordtek.characterchat.data.AppDatabase
import uk.nordtek.characterchat.data.LlmSelection
import uk.nordtek.characterchat.data.Provider
import uk.nordtek.characterchat.data.SettingsStore
import uk.nordtek.characterchat.data.settingsCorruptionHandler
import uk.nordtek.characterchat.llm.LlmErrorKind
import uk.nordtek.characterchat.llm.LlmException
import uk.nordtek.characterchat.llm.LlmImage
import uk.nordtek.characterchat.llm.LlmMessage
import uk.nordtek.characterchat.ui.ChatTurnSource
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
class ProactiveTalkerTest {
    @get:Rule val tmp = TemporaryFolder()
    private val zone = ZoneId.of("Asia/Tokyo")
    private fun jst(h: Int, m: Int = 0): Instant = LocalDateTime.of(2026, 12, 6, h, m).atZone(zone).toInstant()

    private lateinit var db: AppDatabase
    private lateinit var scope: CoroutineScope
    private lateinit var settings: SettingsStore
    private lateinit var chats: ChatRepository
    private lateinit var characters: CharacterRepository
    private val turns = TurnRegistry()

    private var now: Instant = jst(14)
    private var foreground = false
    private var engineAvailable = true
    private var notificationsOn = true
    private var reply: () -> Flow<ChatEvent> = {
        flow {
            emit(ChatEvent.EmotionDetected(Emotion.JOY))
            emit(ChatEvent.Text("元気？"))
            emit(ChatEvent.TurnComplete("元気？", Emotion.JOY))
        }
    }
    private val seenUserTexts = mutableListOf<String>()
    private val seenHistories = mutableListOf<List<LlmMessage>>()
    private val notified = mutableListOf<String>()
    private var sessionId = 0L
    private var characterId = 0L

    private lateinit var talker: ProactiveTalker

    @Before fun setUp() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        scope = CoroutineScope(Dispatchers.IO)
        val dsFile = File(tmp.newFolder("ds"), "settings.preferences_pb")
        settings = SettingsStore(PreferenceDataStoreFactory.create(corruptionHandler = settingsCorruptionHandler, scope = scope, produceFile = { dsFile }))
        chats = ChatRepository(db.chatDao(), DirAttachmentFiles(tmp.newFolder("attachments")))
        characters = CharacterRepository(db.characterDao())
        characterId = characters.save(Character(0, "ミク", null, "明るい子", emptyList(), emptyMap(), Transform(0f, 0f, 1f, 0f)))
        val s = chats.startSession(characterId, jst(9))
        sessionId = s.id
        chats.append(sessionId, "user", "おはよう", null, jst(9, 30))
        chats.append(sessionId, "assistant", "おはよう！", Emotion.JOY, jst(10))
        settings.setLlmSelection(LlmSelection(Provider.OPENAI, "m1"))
        settings.setProactiveEnabled(true)
        talker = ProactiveTalker(
            settings, chats, characters, turns,
            engine = { if (engineAvailable) ChatTurnSource { _, history, userText, _, _: List<LlmImage> ->
                seenHistories += history; seenUserTexts += userText; reply()
            } else null },
            appInForeground = { foreground },
            notify = { notified += it },
            notificationsEnabled = { notificationsOn },
            clock = object : Clock() {
                override fun getZone() = ZoneOffset.UTC
                override fun withZone(zone: ZoneId?) = this
                override fun instant(): Instant = now
            },
            zone = { zone },
        )
    }

    @After fun tearDown() { scope.cancel(); db.close() }

    private suspend fun messageCount() = chats.messagesOf(sessionId).size
    private suspend fun assertSilent() {
        assertEquals(2, messageCount())
        assertTrue(notified.isEmpty())
        assertNull(settings.proactiveMessageId.first())
    }

    @Test fun speaksAfterIdle() = runBlocking {
        assertTrue(talker.run())
        val msgs = chats.messagesOf(sessionId)
        val last = msgs.last()
        assertEquals(3, msgs.size)
        assertEquals("assistant", last.role)
        assertEquals("元気？", last.text)
        assertEquals("joy", last.emotion)
        assertEquals("OPENAI:m1", last.llmLabel)
        assertEquals(last.id, settings.proactiveMessageId.first())
        assertEquals(listOf("元気？"), notified)
        assertEquals(listOf(ProactiveTalker.INSTRUCTION), seenUserTexts)
        assertEquals(2, seenHistories.single().size)
        assertTrue(msgs.none { it.text == ProactiveTalker.INSTRUCTION })
    }

    @Test fun doesNotSpeakTwiceUntilUserReplies() = runBlocking {
        assertTrue(talker.run())
        now = jst(20)
        assertFalse(talker.run())
        assertEquals(1, notified.size)
        chats.append(sessionId, "user", "元気だよ", null, jst(20, 10))
        chats.append(sessionId, "assistant", "よかった！", Emotion.JOY, jst(20, 11)) // the character answers the reply
        now = jst(21) // 50 minutes later: still not idle long enough
        assertFalse(talker.run())
        now = jst(8, 59).plusSeconds(24 * 3600) // next morning, outside quiet hours
        assertTrue(talker.run())
        assertEquals(2, notified.size)
    }

    @Test fun doesNotSpeakWhenDisabled() = runBlocking {
        settings.setProactiveEnabled(false)
        assertFalse(talker.run()); assertSilent()
    }

    @Test fun doesNotSpeakWhenForeground() = runBlocking {
        foreground = true
        assertFalse(talker.run()); assertSilent()
    }

    @Test fun doesNotSpeakWhenIdleTooShort() = runBlocking {
        now = jst(11)
        assertFalse(talker.run()); assertSilent()
    }

    @Test fun doesNotSpeakInQuietHours() = runBlocking {
        now = jst(23, 30)
        assertFalse(talker.run()); assertSilent()
    }

    @Test fun doesNotSpeakWhenSessionBusy() = runBlocking {
        turns.begin(sessionId)
        assertFalse(talker.run()); assertSilent()
    }

    @Test fun doesNotSpeakWithoutSession() = runBlocking {
        chats.deleteLocal(sessionId)
        assertFalse(talker.run())
        assertTrue(notified.isEmpty())
        assertNull(settings.proactiveMessageId.first())
    }

    @Test fun doesNotSpeakWhenCharacterMissing() = runBlocking {
        characters.delete(characterId)
        assertFalse(talker.run()); assertSilent()
    }

    @Test fun doesNotSpeakWithoutEngine() = runBlocking {
        engineAvailable = false
        assertFalse(talker.run()); assertSilent()
    }

    @Test fun failureSavesNothing() = runBlocking {
        reply = { flow { emit(ChatEvent.Failed(LlmException(LlmErrorKind.OTHER, "x"))) } }
        assertFalse(talker.run()); assertSilent()
    }

    @Test fun blankReplySavesNothing() = runBlocking {
        reply = { flow { emit(ChatEvent.TurnComplete("  ", Emotion.NEUTRAL)) } }
        assertFalse(talker.run()); assertSilent()
    }

    @Test fun doesNotSpeakWithoutNotificationPermission() = runBlocking {
        notificationsOn = false
        assertFalse(talker.run()); assertSilent()
        assertTrue(seenUserTexts.isEmpty())
    }

    @Test fun doesNotSpeakWhenTheUserSpokeLast() = runBlocking {
        chats.append(sessionId, "user", "ねえ", null, jst(10, 30))
        assertFalse(talker.run())
        assertTrue(seenUserTexts.isEmpty())
        assertTrue(notified.isEmpty())
    }

    @Test fun doesNotSpeakWhileADelayedReplyIsPending() = runBlocking {
        settings.putPendingReply(uk.nordtek.characterchat.data.PendingReply(sessionId, jst(15).toEpochMilli()))
        assertFalse(talker.run()); assertSilent()
        assertTrue(seenUserTexts.isEmpty())
    }

    @Test fun backsOffAfterAFailure() = runBlocking {
        reply = { flow { emit(ChatEvent.Failed(LlmException(LlmErrorKind.OTHER, "x"))) } }
        assertFalse(talker.run())
        assertEquals(1, seenUserTexts.size)
        now = jst(14, 15)
        assertFalse(talker.run())
        assertEquals(1, seenUserTexts.size) // not asked again within the idle time
        now = jst(17, 5)
        reply = { flow { emit(ChatEvent.TurnComplete("やっほー", Emotion.JOY)) } }
        assertTrue(talker.run())
        assertEquals(2, seenUserTexts.size)
    }

    @Test fun discardsTheReplyWhenTheAppComesToTheFrontMeanwhile() = runBlocking {
        reply = { flow { foreground = true; emit(ChatEvent.TurnComplete("元気？", Emotion.JOY)) } }
        assertFalse(talker.run()); assertSilent()
    }

    @Test fun discardsTheReplyWhenTheUserWritesMeanwhile() = runBlocking {
        reply = { flow { chats.append(sessionId, "user", "いま来たよ", null, jst(14, 1)); emit(ChatEvent.TurnComplete("元気？", Emotion.JOY)) } }
        assertFalse(talker.run())
        assertEquals(listOf("user"), chats.messagesOf(sessionId).drop(2).map { it.role })
        assertTrue(notified.isEmpty())
        assertNull(settings.proactiveMessageId.first())
    }

    @Test fun marksTheSessionBusyWhileGenerating() = runBlocking {
        var busyDuring = false
        reply = { flow { busyDuring = turns.isBusy(sessionId); emit(ChatEvent.TurnComplete("元気？", Emotion.JOY)) } }
        assertTrue(talker.run())
        assertTrue(busyDuring)
        assertFalse(turns.isBusy(sessionId))
    }

    @Test fun speaksInTheSelectedCharactersSession() = runBlocking {
        val other = characters.save(Character(0, "リン", null, "元気", emptyList(), emptyMap(), Transform(0f, 0f, 1f, 0f)))
        val s2 = chats.startSession(other, jst(10, 30))
        chats.append(s2.id, "assistant", "やあ", Emotion.JOY, jst(11))
        settings.setSelectedCharacterId(characterId)
        assertTrue(talker.run())
        assertEquals("元気？", chats.messagesOf(sessionId).last().text)
        assertEquals(1, chats.messagesOf(s2.id).size)
    }
}
