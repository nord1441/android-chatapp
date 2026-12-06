package uk.nordtek.characterchat.chat

import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZonedDateTime

/** When the character may speak first: idle long enough, outside quiet hours, not already waiting for a reply, app not in front. */
object ProactivePolicy {
    val QUIET_START: LocalTime = LocalTime.of(22, 0)
    val QUIET_END: LocalTime = LocalTime.of(8, 0)

    /** True from [QUIET_START] (inclusive) to [QUIET_END] (exclusive), across midnight. */
    fun isQuietHour(now: ZonedDateTime): Boolean {
        val t = now.toLocalTime()
        return !t.isBefore(QUIET_START) || t.isBefore(QUIET_END)
    }

    fun shouldSpeak(now: ZonedDateTime, lastActivityAt: Instant, idle: Duration, awaitingReply: Boolean, appInForeground: Boolean): Boolean =
        !awaitingReply && !appInForeground && !isQuietHour(now) &&
            Duration.between(lastActivityAt, now.toInstant()) >= idle
}
