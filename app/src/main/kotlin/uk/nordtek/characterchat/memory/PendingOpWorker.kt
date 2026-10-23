package uk.nordtek.characterchat.memory

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/** Set by the app container (Task 18) to `MemoryRecorder::flush`; null until the container is up. */
object MemoryFlushHolder {
    @Volatile var runner: (suspend () -> FlushResult)? = null
}

/** Runs one flush of the pending Notion queue; anything left (or no runner yet) -> retry with backoff. */
class PendingOpWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val runner = MemoryFlushHolder.runner ?: return Result.retry()
        return try {
            when (runner()) {
                FlushResult.DONE -> Result.success()
                FlushResult.RETRY -> Result.retry()
            }
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e // the work itself was stopped
            Result.retry() // e.g. a timeout inside the writer that escaped flush()
        } catch (_: Exception) {
            Result.retry()
        }
    }
}
