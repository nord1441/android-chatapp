package uk.nordtek.characterchat.chat

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import java.util.concurrent.TimeUnit

/** Set by the app container to one [ProactiveTalker.run]; null until the container is up. */
object ProactiveHolder {
    @Volatile var runner: (suspend () -> Unit)? = null
}

/**
 * The periodic check (about every 15 minutes). Always succeeds: a failure is simply tried again at the next period,
 * and a retry/backoff would only wake the device more often.
 */
class ProactiveWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val runner = ProactiveHolder.runner ?: return Result.success()
        try {
            runner()
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e // the work itself was stopped
        } catch (_: Exception) {
        }
        return Result.success()
    }
}

interface ProactiveScheduler {
    fun enable()
    fun disable()
}

/** One unique periodic work (KEEP: enabling twice does not reset the period), only while online. */
class WorkManagerProactiveScheduler(private val context: Context) : ProactiveScheduler {
    override fun enable() {
        val request = PeriodicWorkRequestBuilder<ProactiveWorker>(PERIOD_MINUTES, TimeUnit.MINUTES)
            .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(UNIQUE_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    override fun disable() {
        WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_NAME)
    }

    companion object {
        const val UNIQUE_NAME = "proactive-chat"
        const val PERIOD_MINUTES = 15L
    }
}
