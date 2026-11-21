package uk.nordtek.characterchat.memory.backup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import uk.nordtek.characterchat.memory.FlushResult
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Runs [cycle] while the app is in the foreground and the sync is [active]: at once when that becomes true, then every
 * [interval]. A [FlushResult.RETRY] (rate limit, offline, any failure) doubles the wait up to [maxInterval]; a
 * [FlushResult.DONE] brings it back to [interval]. Nothing runs in the background: that is [BackupPullWorker]'s job.
 */
class BackupPoller(
    scope: CoroutineScope,
    foreground: Flow<Boolean>,
    active: Flow<Boolean>,
    private val cycle: suspend () -> FlushResult,
    private val interval: Duration = DEFAULT_INTERVAL,
    private val maxInterval: Duration = DEFAULT_MAX_INTERVAL,
) {
    init {
        scope.launch {
            combine(foreground, active) { f, a -> f && a }.distinctUntilChanged().collectLatest { on -> if (on) loop() }
        }
    }

    private suspend fun loop() {
        var wait = interval
        while (true) {
            val result = try {
                cycle()
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive() // our own cancellation ends the loop; a foreign one is a failed cycle
                FlushResult.RETRY
            } catch (_: Exception) {
                FlushResult.RETRY
            }
            wait = if (result == FlushResult.RETRY) minOf(wait * 2, maxInterval) else interval
            delay(wait)
        }
    }

    companion object {
        val DEFAULT_INTERVAL = 20.seconds
        val DEFAULT_MAX_INTERVAL = 5.minutes
    }
}
