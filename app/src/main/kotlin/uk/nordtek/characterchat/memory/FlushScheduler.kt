package uk.nordtek.characterchat.memory

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/** Wakes the background flush of the pending Notion queue. */
interface FlushScheduler {
    fun schedule()
}

/** Unique one-time work, KEEP policy (a queued/running flush is not duplicated), only when online, exponential backoff. */
class WorkManagerFlushScheduler(private val context: Context) : FlushScheduler {
    override fun schedule() {
        val request = OneTimeWorkRequestBuilder<PendingOpWorker>()
            .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
            .setBackoffCriteria(BACKOFF_POLICY, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(UNIQUE_NAME, ExistingWorkPolicy.KEEP, request)
    }

    companion object {
        const val UNIQUE_NAME = "notion-flush"
        const val BACKOFF_SECONDS = 30L
        val BACKOFF_POLICY = BackoffPolicy.EXPONENTIAL
    }
}
