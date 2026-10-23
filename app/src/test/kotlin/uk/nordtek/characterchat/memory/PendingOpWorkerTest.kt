package uk.nordtek.characterchat.memory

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

@RunWith(RobolectricTestRunner::class)
class PendingOpWorkerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @After
    fun tearDown() { MemoryFlushHolder.runner = null }

    private fun run(): ListenableWorker.Result = runBlocking {
        TestListenableWorkerBuilder<PendingOpWorker>(context).build().doWork()
    }

    @Test
    fun doneIsSuccess() {
        MemoryFlushHolder.runner = { FlushResult.DONE }
        assertEquals(ListenableWorker.Result.success(), run())
    }

    @Test
    fun retryIsRetry() {
        MemoryFlushHolder.runner = { FlushResult.RETRY }
        assertEquals(ListenableWorker.Result.retry(), run())
    }

    @Test
    fun noRunnerIsRetry() {
        MemoryFlushHolder.runner = null
        assertEquals(ListenableWorker.Result.retry(), run())
    }

    @Test
    fun exceptionIsRetry() {
        MemoryFlushHolder.runner = { throw IllegalStateException("db closed") }
        assertEquals(ListenableWorker.Result.retry(), run())
    }

    @Test
    fun foreignCancellationIsRetry() {
        MemoryFlushHolder.runner = { throw kotlinx.coroutines.CancellationException("timeout inside the writer") }
        assertEquals(ListenableWorker.Result.retry(), run())
    }

    @Test
    fun schedulerEnqueuesOneUniqueConstrainedWork() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context, Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
        val scheduler = WorkManagerFlushScheduler(context)
        scheduler.schedule()
        scheduler.schedule() // KEEP: still one
        val infos = WorkManager.getInstance(context).getWorkInfosForUniqueWork(WorkManagerFlushScheduler.UNIQUE_NAME).get()
        assertEquals(1, infos.size)
        val info = infos.single()
        assertEquals(WorkInfo.State.ENQUEUED, info.state) // network constraint not met in the test
        assertEquals(NetworkType.CONNECTED, info.constraints.requiredNetworkType)
        assertEquals("notion-flush", WorkManagerFlushScheduler.UNIQUE_NAME)
        assertEquals(BackoffPolicy.EXPONENTIAL, WorkManagerFlushScheduler.BACKOFF_POLICY)
    }
}
