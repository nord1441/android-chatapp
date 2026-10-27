package uk.nordtek.characterchat.voice

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.CoroutineScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.R
import uk.nordtek.characterchat.ui.VoiceReply

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class VoiceViewModelTest {
    private class Input : SpeechInput {
        var onEvent: ((SpeechEvent) -> Unit)? = null
        override fun start(onEvent: (SpeechEvent) -> Unit) { this.onEvent = onEvent }
        override fun stop() = Unit
    }

    private class Output : SpeechOutput {
        override fun speak(text: String, onDone: (Boolean) -> Unit) = onDone(true)
        override fun stop() = Unit
    }

    private class Chat : VoiceChatPort {
        override fun trySend(text: String) = true
        override val replies: Flow<VoiceReply> = MutableSharedFlow()
    }

    private class FakeKeepAlive : KeepAlive {
        var starts = 0
        var stops = 0
        var onStopRequested: (() -> Unit)? = null
        override fun start(onStopRequested: () -> Unit) { starts++; this.onStopRequested = onStopRequested }
        override fun stop() { stops++ }
    }

    private class Made(val input: Input = Input(), var released: Boolean = false, val cues: MutableList<Cue> = mutableListOf())

    private val store = ViewModelStore()
    private val dispatcher = UnconfinedTestDispatcher()
    private val made = mutableListOf<Made>()
    private val keepAlive = FakeKeepAlive()
    private var available = true
    private var enabled = true

    @After fun tearDown() = store.clear()

    private fun newVm(): VoiceViewModel = ViewModelProvider(store, object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = VoiceViewModel(
            isEnabled = { enabled },
            chat = Chat(),
            partsFactory = {
                if (!available) null else {
                    val m = Made().also { made += it }
                    VoiceParts(m.input, Output(), { m.cues += it }, release = { m.released = true })
                }
            },
            keepAlive = keepAlive,
            dispatcher = dispatcher,
        ) as T
    })[VoiceViewModel::class.java]

    @Test fun disabledSwitchStartsNothing() {
        enabled = false
        val vm = newVm()
        vm.begin()
        assertTrue(made.isEmpty())
        assertFalse(vm.active.value)
    }

    @Test fun ignoreSettingStartsEvenWhenTheSwitchIsOff() {
        enabled = false
        val vm = newVm()
        vm.begin(ignoreSetting = true)
        assertTrue(vm.active.value)
        assertEquals(1, made.size)
    }

    @Test fun unavailableEnginesPostANoticeAndStartNothing() {
        available = false
        val vm = newVm()
        val notices = mutableListOf<Int>()
        CoroutineScope(dispatcher).launch { vm.notice.collect { notices += it } }
        vm.begin()
        assertEquals(listOf(R.string.voice_unavailable), notices)
        assertFalse(vm.active.value)
    }

    @Test fun beginStartsListening() {
        val vm = newVm()
        vm.begin()
        assertTrue(vm.active.value)
        assertEquals(listOf(Cue.START), made.single().cues)
        assertTrue(made.single().input.onEvent != null)
    }

    @Test fun beginAgainRestartsFromScratchAndReleasesTheOldParts() {
        val vm = newVm()
        vm.begin()
        vm.begin()
        assertEquals(2, made.size)
        assertTrue(made[0].released)
        assertFalse(made[1].released)
        assertTrue(vm.active.value)
    }

    @Test fun endKeywordFinishesAndReleases() {
        val vm = newVm()
        vm.begin()
        made.single().input.onEvent!!(SpeechEvent.Result("以上"))
        assertFalse(vm.active.value)
        assertTrue(made.single().released)
        assertEquals(Cue.END, made.single().cues.last())
    }

    @Test fun endReleasesWithoutAnEndCue() {
        val vm = newVm()
        vm.begin()
        vm.end()
        assertFalse(vm.active.value)
        assertTrue(made.single().released)
        assertEquals(listOf(Cue.START), made.single().cues)
    }

    @Test fun clearingTheViewModelReleasesTheMic() {
        val vm = newVm()
        vm.begin()
        store.clear()
        assertTrue(made.single().released)
    }

    @Test fun keepAliveStartsWithTheSessionAndStopsWhenItEnds() {
        val vm = newVm()
        vm.begin()
        assertEquals(1, keepAlive.starts)
        val stopsWhileRunning = keepAlive.stops // begin() first clears any previous session
        vm.end()
        assertTrue(keepAlive.stops > stopsWhileRunning)
    }

    @Test fun keepAliveStopsWhenTheConversationEndsByItself() {
        val vm = newVm()
        vm.begin()
        made.single().input.onEvent!!(SpeechEvent.Result("以上"))
        assertTrue(keepAlive.stops >= 1)
    }

    @Test fun keepAliveStopsWhenTheViewModelIsCleared() {
        val vm = newVm()
        vm.begin()
        store.clear()
        assertTrue(keepAlive.stops >= 1)
    }

    @Test fun keepAliveIsNotStartedWhenVoiceModeCannotStart() {
        available = false
        val vm = newVm()
        vm.begin()
        assertEquals(0, keepAlive.starts)
    }

    @Test fun stopRequestFromTheNotificationEndsTheSession() {
        val vm = newVm()
        vm.begin()
        keepAlive.onStopRequested!!.invoke()
        assertFalse(vm.active.value)
        assertTrue(made.single().released)
    }
}
