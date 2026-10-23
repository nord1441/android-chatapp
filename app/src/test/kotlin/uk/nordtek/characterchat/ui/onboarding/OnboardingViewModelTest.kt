package uk.nordtek.characterchat.ui.onboarding

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import uk.nordtek.characterchat.memory.MutableClock
import java.io.IOException
import java.time.Instant

private class FakeOnboardingPort : OnboardingPort {
    val consent = MutableStateFlow<Long?>(null)
    var done = false
    var status = OnboardingStatus(character = false, llm = false, notion = false)
    var statusCalls = 0
    var failStatus = false
    var failWrite = false
    var gates = ArrayDeque<kotlinx.coroutines.CompletableDeferred<Unit>?>()
    override val consentAcceptedAt = consent
    override suspend fun acceptConsent(at: Instant) { if (failWrite) throw IOException("x"); consent.value = at.toEpochMilli() }
    override suspend fun markDone() { if (failWrite) throw IOException("x"); done = true }
    override suspend fun status(): OnboardingStatus {
        statusCalls++
        val snapshot = status
        gates.removeFirstOrNull()?.await()
        if (failStatus) throw IOException("x")
        return snapshot
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class OnboardingViewModelTest {
    private val port = FakeOnboardingPort()
    private val clock = MutableClock(Instant.parse("2026-02-03T04:05:06Z"))
    private lateinit var vm: OnboardingViewModel

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        vm = OnboardingViewModel(port, clock, UnconfinedTestDispatcher())
    }

    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun startsUnconsentedAndLoaded() {
        val s = vm.state.value
        assertTrue(s.loaded); assertFalse(s.consentAccepted); assertFalse(s.canStart)
    }

    @Test fun acceptingConsentStoresTheTimestampOnce() {
        vm.acceptConsent()
        assertEquals(clock.instant().toEpochMilli(), port.consent.value)
        assertTrue(vm.state.value.consentAccepted)
        clock.now = clock.now.plusSeconds(100)
        vm.acceptConsent()
        assertEquals(Instant.parse("2026-02-03T04:05:06Z").toEpochMilli(), port.consent.value)
    }

    @Test fun stepsAreIgnoredWithoutConsent() {
        port.status = OnboardingStatus(true, true, true)
        vm.refresh()
        assertFalse(vm.state.value.canStart)
        vm.start(); vm.later()
        assertFalse(port.done)
    }

    @Test fun statusesComeFromThePortAndRefreshOnResume() {
        vm.acceptConsent()
        assertFalse(vm.state.value.character); assertFalse(vm.state.value.llm)
        port.status = OnboardingStatus(character = true, llm = false, notion = true)
        vm.refresh()
        assertTrue(vm.state.value.character); assertFalse(vm.state.value.llm); assertTrue(vm.state.value.notion)
        assertFalse(vm.state.value.canStart)
        port.status = OnboardingStatus(true, true, false)
        vm.refresh()
        assertTrue(vm.state.value.canStart)
        assertFalse(vm.state.value.notion)
    }

    @Test fun notionIsNotRequired() {
        vm.acceptConsent()
        port.status = OnboardingStatus(true, true, false)
        vm.refresh()
        assertTrue(vm.state.value.canStart)
    }

    @Test fun statusFailureKeepsPreviousValuesAndStaysLoaded() {
        vm.acceptConsent()
        port.status = OnboardingStatus(true, false, false)
        vm.refresh()
        port.failStatus = true
        vm.refresh()
        assertTrue(vm.state.value.character); assertTrue(vm.state.value.loaded)
    }

    @Test fun startPersistsDoneAndEmitsFinished() = runTest(UnconfinedTestDispatcher()) {
        vm.acceptConsent()
        port.status = OnboardingStatus(true, true, false)
        vm.refresh()
        val got = mutableListOf<Unit>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { vm.finished.collect { got += it } }
        vm.start()
        assertTrue(port.done)
        assertEquals(1, got.size)
        job.cancel()
    }

    @Test fun startIsRefusedUntilRequiredItemsAreDone() {
        vm.acceptConsent()
        port.status = OnboardingStatus(true, false, true)
        vm.refresh()
        vm.start()
        assertFalse(port.done)
    }

    @Test fun laterNeedsConsentButNotTheItems() = runTest(UnconfinedTestDispatcher()) {
        vm.later()
        assertFalse(port.done)
        vm.acceptConsent()
        val got = mutableListOf<Unit>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { vm.finished.collect { got += it } }
        vm.later()
        assertTrue(port.done)
        assertEquals(1, got.size)
        job.cancel()
    }

    @Test fun writeFailureShowsAFixedFlagAndDoesNotFinish() {
        port.failWrite = true
        vm.acceptConsent()
        assertTrue(vm.state.value.saveFailed); assertFalse(vm.state.value.consentAccepted)
        port.failWrite = false
        vm.acceptConsent()
        assertFalse(vm.state.value.saveFailed); assertTrue(vm.state.value.consentAccepted)
    }

    @Test fun existingConsentIsRecognisedWithoutAsking() {
        port.consent.value = 5L
        assertTrue(vm.state.value.consentAccepted)
    }

    @Test fun staleSlowRefreshNeverOverwritesALaterOne() {
        vm.acceptConsent()
        val slow = kotlinx.coroutines.CompletableDeferred<Unit>()
        port.gates.addLast(slow); port.gates.addLast(null)
        port.status = OnboardingStatus(false, false, false)
        vm.refresh() // blocked, holds the OLD snapshot
        port.status = OnboardingStatus(true, true, true)
        vm.refresh() // completes at once with the NEW snapshot
        assertTrue(vm.state.value.canStart)
        slow.complete(Unit)
        assertTrue(vm.state.value.canStart); assertTrue(vm.state.value.notion)
    }
}
