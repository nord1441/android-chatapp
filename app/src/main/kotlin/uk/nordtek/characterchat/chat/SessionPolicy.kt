package uk.nordtek.characterchat.chat

import java.time.Duration
import java.time.Instant

/**
 * A new session starts when there is none, or the idle time since the last activity exceeds [gap].
 * A null [gap] (the default) never splits by idle time: only "new conversation" or a character switch does.
 */
class SessionPolicy(val gap: Duration? = null) {
    fun needsNewSession(lastActivityAt: Instant?, now: Instant): Boolean =
        lastActivityAt == null || (gap != null && Duration.between(lastActivityAt, now) > gap)
}
