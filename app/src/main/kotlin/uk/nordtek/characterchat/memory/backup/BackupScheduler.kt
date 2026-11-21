package uk.nordtek.characterchat.memory.backup

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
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
