package uk.nordtek.characterchat.memory.backup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.BackoffPolicy
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.memory.FlushResult

@RunWith(RobolectricTestRunner::class)
class BackupSyncWorkerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @After
    fun tearDown() { BackupFlushHolder.runner = null }

    private fun run(): ListenableWorker.Result = runBlocking {
        TestListenableWorkerBuilder<BackupSyncWorker>(context).build().doWork()
    }

    @Test fun backupSyncWorker_doneIsSuccess() {
        BackupFlushHolder.runner = { FlushResult.DONE }
        assertEquals(ListenableWorker.Result.success(), run())
    }

    @Test fun backupSyncWorker_retriesWhenRunnerReturnsRetry() {
        BackupFlushHolder.runner = { FlushResult.RETRY }
        assertEquals(ListenableWorker.Result.retry(), run())
    }

    @Test fun backupSyncWorker_noRunnerIsRetry() {
        BackupFlushHolder.runner = null
        assertEquals(ListenableWorker.Result.retry(), run())
    }

    @Test fun backupSyncWorker_exceptionAndForeignCancellationAreRetry() {
        BackupFlushHolder.runner = { throw IllegalStateException("db closed") }
        assertEquals(ListenableWorker.Result.retry(), run())
        BackupFlushHolder.runner = { throw kotlinx.coroutines.CancellationException("timeout") }
        assertEquals(ListenableWorker.Result.retry(), run())
    }

    @Test fun backupSyncWorker_schedulerEnqueuesOneUniqueConstrainedWork() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context, Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
        val scheduler = WorkManagerBackupScheduler(context)
        scheduler.schedule()
        scheduler.schedule()
        val infos = WorkManager.getInstance(context).getWorkInfosForUniqueWork(WorkManagerBackupScheduler.UNIQUE_NAME).get()
        assertEquals(1, infos.size)
        assertEquals(WorkInfo.State.ENQUEUED, infos.single().state)
        assertEquals(NetworkType.CONNECTED, infos.single().constraints.requiredNetworkType)
        assertEquals("notion-backup-sync", WorkManagerBackupScheduler.UNIQUE_NAME)
        assertEquals(BackoffPolicy.EXPONENTIAL, WorkManagerBackupScheduler.BACKOFF_POLICY)
        assertEquals(30L, WorkManagerBackupScheduler.BACKOFF_SECONDS)
    }
}
