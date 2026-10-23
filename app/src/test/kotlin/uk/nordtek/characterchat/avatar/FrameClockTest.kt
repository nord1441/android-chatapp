package uk.nordtek.characterchat.avatar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameClockTest {
    private var now = 0L

    @Test
    fun advancesWithTime() {
        val c = FrameClock { now }
        now = 500_000_000L
        assertEquals(0.5, c.elapsed(), 1e-9)
    }

    @Test
    fun neverGoesBackwards() {
        val c = FrameClock { now }
        now = 2_000_000_000L
        val a = c.elapsed()
        now = 1_000_000_000L
        assertTrue(c.elapsed() >= a)
    }

    @Test
    fun resetSkipsPausedTimeButStaysMonotonic() {
        val c = FrameClock { now }
        now = 1_000_000_000L
        val before = c.elapsed()
        now = 100_000_000_000L // long pause
        c.reset()
        assertEquals(before, c.elapsed(), 1e-9)
        now += 250_000_000L
        assertEquals(before + 0.25, c.elapsed(), 1e-9)
    }
}
