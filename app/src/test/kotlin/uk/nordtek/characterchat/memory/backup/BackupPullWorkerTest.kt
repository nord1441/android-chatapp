package uk.nordtek.characterchat.memory.backup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class BackupPullWorkerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @After
    fun tearDown() { BackupFlushHolder.runner = null }

    private fun run(): ListenableWorker.Result = runBlocking {
        androidx.work.testing.TestListenableWorkerBuilder.from(context, BackupPullWorker::class.java).build().doWork()
    }

    @Test fun runsTheRunnerOnce_andAlwaysSucceeds() {
        var calls = 0
        BackupFlushHolder.runner = { calls++; FlushResult.RETRY }
        assertEquals(ListenableWorker.Result.success(), run())
        assertEquals(1, calls)
    }

    @Test fun noRunnerExceptionAndForeignCancellationAreStillSuccess() {
        BackupFlushHolder.runner = null
        assertEquals(ListenableWorker.Result.success(), run())
        BackupFlushHolder.runner = { throw IllegalStateException("db closed") }
        assertEquals(ListenableWorker.Result.success(), run())
        BackupFlushHolder.runner = { throw kotlinx.coroutines.CancellationException("timeout") }
        assertEquals(ListenableWorker.Result.success(), run())
    }

    @Test fun scheduler_enqueuesOneUniquePeriodicWork_andDisableCancelsIt() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val scheduler = WorkManagerPullScheduler(context)
        scheduler.enable()
        scheduler.enable()
        val wm = WorkManager.getInstance(context)
        val infos = wm.getWorkInfosForUniqueWork("notion-backup-pull").get()
        assertEquals(1, infos.size)
        assertEquals(WorkInfo.State.ENQUEUED, infos.single().state)
        assertEquals(NetworkType.CONNECTED, infos.single().constraints.requiredNetworkType)
        assertEquals(TimeUnit.MINUTES.toMillis(15), infos.single().periodicityInfo!!.repeatIntervalMillis)
        scheduler.disable()
        assertEquals(WorkInfo.State.CANCELLED, wm.getWorkInfosForUniqueWork("notion-backup-pull").get().single().state)
    }
}
