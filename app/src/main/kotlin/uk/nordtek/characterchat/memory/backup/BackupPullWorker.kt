package uk.nordtek.characterchat.memory.backup

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/**
 * The background check (periodic, about every 15 minutes): one catch-up + write pass through the same runner as the
 * foreground. Always succeeds: a failure is simply tried again at the next period, and a retry/backoff would only
 * wake the device more often.
 */
class BackupPullWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val runner = BackupFlushHolder.runner ?: return Result.success()
        try {
            runner()
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e // the work itself was stopped
        } catch (_: Exception) {
        }
        return Result.success()
    }
}
