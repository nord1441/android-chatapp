package uk.nordtek.characterchat.chat

import java.time.Duration
import java.time.Instant

/** A new session starts when there is none, or the idle time since the last activity exceeds [gap]. */
class SessionPolicy(val gap: Duration = Duration.ofMinutes(30)) {
    fun needsNewSession(lastActivityAt: Instant?, now: Instant): Boolean =
        lastActivityAt == null || Duration.between(lastActivityAt, now) > gap
}
