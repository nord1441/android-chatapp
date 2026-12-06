package uk.nordtek.characterchat.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

class ProactivePolicyTest {
    private val zone = ZoneId.of("Asia/Tokyo")
    private fun at(h: Int, m: Int = 0): ZonedDateTime = LocalDateTime.of(2026, 12, 6, h, m).atZone(zone)
    private val idle = Duration.ofHours(3)

    private fun speak(now: ZonedDateTime, last: ZonedDateTime, awaiting: Boolean = false, foreground: Boolean = false) =
        ProactivePolicy.shouldSpeak(now, last.toInstant(), idle, awaiting, foreground)

    @Test fun speaksWhenIdleLongEnough() = assertTrue(speak(at(14), at(10)))

    @Test fun silentBeforeIdleTime() {
        assertFalse(speak(at(14), at(12)))
        assertTrue(speak(at(15), at(12)))
    }

    @Test fun silentWhileAwaitingReply() = assertFalse(speak(at(14), at(10), awaiting = true))

    @Test fun silentInForeground() = assertFalse(speak(at(14), at(10), foreground = true))

    @Test fun quietHoursWrapMidnight() {
        for ((h, m) in listOf(23 to 30, 3 to 0, 22 to 0, 7 to 59)) assertTrue("$h:$m", ProactivePolicy.isQuietHour(at(h, m)))
        for ((h, m) in listOf(8 to 0, 21 to 59, 12 to 0)) assertFalse("$h:$m", ProactivePolicy.isQuietHour(at(h, m)))
    }

    @Test fun silentInQuietHours() = assertFalse(speak(at(23, 30), at(10)))
}
