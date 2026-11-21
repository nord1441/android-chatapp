package uk.nordtek.characterchat.chat

import java.util.concurrent.ConcurrentHashMap

/**
 * The conversations that have a reply on the way (waiting out the reply delay or generating, also one left behind by a
 * conversation switch). The backup catch-up leaves those alone so another device's messages never slip into the history
 * of a turn that is being answered. Thread-safe; nested [begin]s of one session are counted.
 */
class TurnRegistry {
    private val counts = ConcurrentHashMap<Long, Int>()

    fun begin(sessionId: Long) {
        counts.merge(sessionId, 1) { a, b -> a + b }
    }

    fun end(sessionId: Long) {
        counts.compute(sessionId) { _, c -> if (c == null || c <= 1) null else c - 1 }
    }

    fun isBusy(sessionId: Long): Boolean = counts.containsKey(sessionId)
}
