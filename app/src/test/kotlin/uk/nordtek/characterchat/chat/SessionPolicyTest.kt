package uk.nordtek.characterchat.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

class SessionPolicyTest {
    private val now = Instant.parse("2026-01-01T12:00:00Z")
    private val policy = SessionPolicy(Duration.ofMinutes(30))

    @Test fun nullLastActivityNeedsNewSession() = assertTrue(policy.needsNewSession(null, now))
    @Test fun justNowKeepsSession() = assertFalse(policy.needsNewSession(now, now))
    @Test fun exactlyThirtyMinutesKeepsSession() =
        assertFalse(policy.needsNewSession(now.minus(Duration.ofMinutes(30)), now))
    @Test fun thirtyMinutesPlusOneSecondNeedsNew() =
        assertTrue(policy.needsNewSession(now.minusSeconds(30 * 60 + 1), now))
    @Test fun customGapIsHonoured() {
        val p = SessionPolicy(Duration.ofMinutes(5))
        assertTrue(p.needsNewSession(now.minusSeconds(301), now))
        assertFalse(p.needsNewSession(now.minusSeconds(300), now))
    }
    @Test fun defaultNeverSplitsByIdleTime() {
        val p = SessionPolicy()
        assertFalse(p.needsNewSession(now.minus(Duration.ofDays(30)), now))
        assertTrue(p.needsNewSession(null, now))
    }
}
