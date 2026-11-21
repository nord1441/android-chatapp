package uk.nordtek.characterchat.memory.backup

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.nordtek.characterchat.memory.FlushResult

@OptIn(ExperimentalCoroutinesApi::class)
class BackupPollerTest {
    private val fg = MutableStateFlow(false)
    private val active = MutableStateFlow(false)
    private val times = mutableListOf<Long>()
    private var results: (Int) -> Any = { FlushResult.DONE }

    private fun TestScope.poller() = BackupPoller(backgroundScope, fg, active, {
        times += testScheduler.currentTime
        when (val r = results(times.size - 1)) {
            is Throwable -> throw r
            else -> r as FlushResult
        }
    })

    private fun TestScope.advance(seconds: Long) { advanceTimeBy(seconds * 1000); runCurrent() }
    private fun gapsSeconds() = times.zipWithNext { a, b -> (b - a) / 1000 }

    @Test
    fun runsRightAwayWhenForegroundAndActive_thenEveryTwentySeconds() = runTest {
        poller()
        runCurrent()
        assertEquals(emptyList<Long>(), times)
        fg.value = true; runCurrent()
        assertEquals(emptyList<Long>(), times) // active is still off
        active.value = true; runCurrent()
        assertEquals(listOf(0L), times)
        advance(65)
        assertEquals(listOf(0L, 20_000L, 40_000L, 60_000L), times)
    }

    @Test
    fun stopsInTheBackground_andChecksAtOnceOnReturn() = runTest {
        poller()
        fg.value = true; active.value = true; runCurrent()
        advance(30)
        assertEquals(2, times.size)
        fg.value = false; runCurrent()
        advance(600)
        assertEquals(2, times.size)
        fg.value = true; runCurrent()
        assertEquals(3, times.size)
        assertEquals(630_000L, times.last())
    }

    @Test
    fun stopsWhenInactive() = runTest {
        poller()
        fg.value = true; active.value = true; runCurrent()
        active.value = false; runCurrent()
        advance(300)
        assertEquals(1, times.size)
    }

    @Test
    fun retryDoublesTheIntervalUpToFiveMinutes_andDoneResetsIt() = runTest {
        results = { n -> if (n < 6) FlushResult.RETRY else FlushResult.DONE }
        poller()
        fg.value = true; active.value = true; runCurrent()
        advance(3000)
        // 20s -> RETRY: 40, 80, 160, 300, 300 (cap), then DONE brings it back to 20
        assertEquals(listOf(40L, 80L, 160L, 300L, 300L, 300L, 20L, 20L), gapsSeconds().take(8))
    }

    @Test
    fun anExceptionCountsAsARetry() = runTest {
        results = { n -> if (n < 2) IllegalStateException("boom") else FlushResult.DONE }
        poller()
        fg.value = true; active.value = true; runCurrent()
        advance(400)
        assertEquals(listOf(40L, 80L, 20L), gapsSeconds().take(3))
    }

    @Test
    fun aRunOfRetriesCallsFarLessThanTheFixedInterval() = runTest {
        results = { FlushResult.RETRY }
        poller()
        fg.value = true; active.value = true; runCurrent()
        advance(600)
        assertTrue("calls in 10 min: ${times.size}", times.size <= 6)
    }
}
