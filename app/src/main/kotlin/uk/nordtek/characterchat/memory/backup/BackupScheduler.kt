package uk.nordtek.characterchat.memory.backup

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import uk.nordtek.characterchat.memory.FlushScheduler
import java.util.concurrent.TimeUnit

/** Unique one-time backup work, KEEP policy, only when online, exponential backoff (same shape as the memory flush). */
class WorkManagerBackupScheduler(private val context: Context) : FlushScheduler {
    override fun schedule() {
        val request = OneTimeWorkRequestBuilder<BackupSyncWorker>()
            .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
            .setBackoffCriteria(BACKOFF_POLICY, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(UNIQUE_NAME, ExistingWorkPolicy.KEEP, request)
    }

    companion object {
        const val UNIQUE_NAME = "notion-backup-sync"
        const val BACKOFF_SECONDS = 30L
        val BACKOFF_POLICY = BackoffPolicy.EXPONENTIAL
    }
}

/** The background check of the other devices' pages: on (backup and auto import both on) or off. */
interface PullScheduler {
    fun enable()
    fun disable()
}

/** One periodic work (about every 15 minutes, the shortest WorkManager allows), only when online; no notification. */
class WorkManagerPullScheduler(private val context: Context) : PullScheduler {
    override fun enable() {
        val request = PeriodicWorkRequestBuilder<BackupPullWorker>(PERIOD_MINUTES, TimeUnit.MINUTES)
            .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(UNIQUE_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    override fun disable() {
        WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_NAME)
    }

    companion object {
        const val UNIQUE_NAME = "notion-backup-pull"
        const val PERIOD_MINUTES = 15L
    }
}
