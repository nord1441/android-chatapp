package uk.nordtek.characterchat.memory.backup

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import uk.nordtek.characterchat.memory.FlushResult

/** Set by the app container to `BackupSync::syncAll`; null until the container is up. */
object BackupFlushHolder {
    @Volatile var runner: (suspend () -> FlushResult)? = null
}

/** Runs one backup pass; anything left (or no runner yet) -> retry with backoff. */
class BackupSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val runner = BackupFlushHolder.runner ?: return Result.retry()
        return try {
            when (runner()) {
                FlushResult.DONE -> Result.success()
                FlushResult.RETRY -> Result.retry()
            }
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e // the work itself was stopped
            Result.retry()
        } catch (_: Exception) {
            Result.retry()
        }
    }
}
