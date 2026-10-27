package uk.nordtek.characterchat.voice

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.nordtek.characterchat.ui.VoiceReply

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceConversationTest {
    private class FakeInput : SpeechInput {
        var onEvent: ((SpeechEvent) -> Unit)? = null
        var starts = 0
        var stops = 0
        override fun start(onEvent: (SpeechEvent) -> Unit) { this.onEvent = onEvent; starts++ }
        override fun stop() { stops++ }
        fun say(text: String) = onEvent!!(SpeechEvent.Result(text))
        fun emit(e: SpeechEvent) = onEvent!!(e)
    }

    private class FakeOutput : SpeechOutput {
        val spoken = mutableListOf<String>()
        var stops = 0
        private var done: ((Boolean) -> Unit)? = null
        override fun speak(text: String, onDone: (Boolean) -> Unit) { spoken += text; done = onDone }
        override fun stop() { stops++ }
        fun finish(success: Boolean = true) { done!!.invoke(success) }
    }

    private class FakeChat : VoiceChatPort {
        val flow = MutableSharedFlow<VoiceReply>(extraBufferCapacity = 8)
        val sent = mutableListOf<String>()
        var accept = true
        override fun trySend(text: String): Boolean { if (accept) sent += text; return accept }
        override val replies: Flow<VoiceReply> = flow
    }

    private class Fixture(scope: TestScope) {
        val input = FakeInput()
        val output = FakeOutput()
        val chat = FakeChat()
        val cues = mutableListOf<Cue>()
        val ended = mutableListOf<VoiceEnd>()
        val conversation = VoiceConversation(scope.backgroundScope, input, output, { cues += it }, chat, { ended += it })
    }

    private fun run(block: suspend TestScope.(Fixture) -> Unit) = runTest(UnconfinedTestDispatcher()) {
        val f = Fixture(this)
        f.conversation.start()
        block(f)
    }

    @Test fun startPlaysTheStartCueAndBeginsListening() = run { f ->
        assertEquals(listOf(Cue.START), f.cues)
        assertEquals(1, f.input.starts)
    }

    @Test fun sendKeywordSendsTheBufferedTextAndStopsListening() = run { f ->
        f.input.say("今日は寒いね")
        f.input.say("どうぞ")
        assertEquals(listOf("今日は寒いね"), f.chat.sent)
        assertEquals(listOf(Cue.START, Cue.SENT), f.cues)
        assertEquals(1, f.input.stops)
    }

    @Test fun segmentsAreJoinedIntoOneMessage() = run { f ->
        f.input.say("今日は")
        f.input.say("寒いね、どうぞ")
        assertEquals(listOf("今日は寒いね"), f.chat.sent)
    }

    @Test fun sendKeywordWithEmptyBufferSendsNothingAndKeepsListening() = run { f ->
        f.input.say("どうぞ")
        assertTrue(f.chat.sent.isEmpty())
        assertEquals(listOf(Cue.START), f.cues)
        assertEquals(0, f.input.stops)
    }

    @Test fun busyChatKeepsTheBufferForTheNextSendKeyword() = run { f ->
        f.chat.accept = false
        f.input.say("こんにちは")
        f.input.say("どうぞ")
        assertTrue(f.chat.sent.isEmpty())
        assertEquals(0, f.input.stops)
        f.chat.accept = true
        f.input.say("どうぞ")
        assertEquals(listOf("こんにちは"), f.chat.sent)
    }

    @Test fun replyIsSpokenThenListeningResumesWithoutAStartCue() = run { f ->
        f.input.say("やあ、どうぞ")
        f.chat.flow.emit(VoiceReply.Reply("こんにちは"))
        assertEquals(listOf("こんにちは"), f.output.spoken)
        assertEquals(1, f.input.starts) // the mic stays off while speaking
        f.output.finish()
        assertEquals(2, f.input.starts)
        assertEquals(listOf(Cue.START, Cue.SENT), f.cues)
    }

    @Test fun aFailureWhileSpeakingEndsWithAnErrorCue() = run { f ->
        f.input.say("やあ、どうぞ")
        f.chat.flow.emit(VoiceReply.Reply("こんにちは"))
        f.output.finish(success = false)
        assertEquals(listOf(VoiceEnd.ERROR), f.ended)
        assertEquals(Cue.END, f.cues.last())
        assertEquals(1, f.input.starts) // never resumed listening
    }

    @Test fun conversationContinuesWithASecondMessage() = run { f ->
        f.input.say("一、どうぞ")
        f.chat.flow.emit(VoiceReply.Reply("はい"))
        f.output.finish()
        f.input.say("二、どうぞ")
        assertEquals(listOf("一", "二"), f.chat.sent)
    }

    @Test fun blankReplyIsNotSpokenAndListeningResumes() = run { f ->
        f.input.say("やあ、どうぞ")
        f.chat.flow.emit(VoiceReply.Reply(""))
        assertTrue(f.output.spoken.isEmpty())
        assertEquals(2, f.input.starts)
    }

    @Test fun failedTurnEndsWithAnErrorCue() = run { f ->
        f.input.say("やあ、どうぞ")
        f.chat.flow.emit(VoiceReply.Failed)
        assertEquals(Cue.END, f.cues.last())
        assertEquals(listOf(VoiceEnd.ERROR), f.ended)
    }

    @Test fun endKeywordEndsTheConversation() = run { f ->
        f.input.say("以上")
        assertEquals(Cue.END, f.cues.last())
        assertEquals(listOf(VoiceEnd.KEYWORD), f.ended)
        assertEquals(1, f.input.stops)
    }

    @Test fun endKeywordDiscardsUnsentText() = run { f ->
        f.input.say("お願いします以上")
        assertTrue(f.chat.sent.isEmpty())
        assertEquals(listOf(VoiceEnd.KEYWORD), f.ended)
    }

    @Test fun idleForOneMinuteEndsTheConversation() = run { f ->
        advanceTimeBy(59_999)
        assertTrue(f.ended.isEmpty())
        advanceTimeBy(2)
        assertEquals(listOf(VoiceEnd.IDLE), f.ended)
        assertEquals(Cue.END, f.cues.last())
    }

    @Test fun silenceAndBlankResultsDoNotResetTheIdleTimer() = run { f ->
        advanceTimeBy(50_000)
        f.input.emit(SpeechEvent.NoSpeech)
        f.input.say("  ")
        advanceTimeBy(10_001)
        assertEquals(listOf(VoiceEnd.IDLE), f.ended)
    }

    @Test fun speechResetsTheIdleTimer() = run { f ->
        advanceTimeBy(50_000)
        f.input.say("えっと")
        advanceTimeBy(50_000)
        assertTrue(f.ended.isEmpty())
        advanceTimeBy(10_001)
        assertEquals(listOf(VoiceEnd.IDLE), f.ended)
    }

    @Test fun idleTimerDoesNotRunWhileWaitingForTheReplyOrSpeaking() = run { f ->
        f.input.say("やあ、どうぞ")
        advanceTimeBy(300_000)
        assertTrue(f.ended.isEmpty())
        f.chat.flow.emit(VoiceReply.Reply("はい"))
        advanceTimeBy(300_000)
        assertTrue(f.ended.isEmpty())
        f.output.finish()
        advanceTimeBy(60_001)
        assertEquals(listOf(VoiceEnd.IDLE), f.ended)
    }

    @Test fun recognizerFailureEndsWithAnErrorCue() = run { f ->
        f.input.emit(SpeechEvent.Failed)
        assertEquals(listOf(VoiceEnd.ERROR), f.ended)
        assertEquals(Cue.END, f.cues.last())
    }

    @Test fun stopReleasesInputAndOutputWithoutCueOrCallback() = run { f ->
        f.conversation.stop()
        assertEquals(1, f.input.stops)
        assertEquals(1, f.output.stops)
        assertTrue(f.ended.isEmpty())
        assertEquals(listOf(Cue.START), f.cues)
    }

    @Test fun eventsAfterTheEndAreIgnored() = run { f ->
        f.input.say("以上")
        f.input.say("やあ、どうぞ")
        f.chat.flow.emit(VoiceReply.Reply("はい"))
        advanceTimeBy(120_000)
        assertTrue(f.chat.sent.isEmpty())
        assertTrue(f.output.spoken.isEmpty())
        assertEquals(listOf(VoiceEnd.KEYWORD), f.ended)
        assertFalse(f.cues.count { it == Cue.END } > 1)
    }
}
