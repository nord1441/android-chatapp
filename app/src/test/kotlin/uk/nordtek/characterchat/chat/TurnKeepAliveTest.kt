package uk.nordtek.characterchat.chat

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import uk.nordtek.characterchat.voice.KeepAlive

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class TurnKeepAliveTest {
    private class Fake : KeepAlive {
        var starts = 0
        var stops = 0
        override fun start(onStopRequested: () -> Unit) { starts++ }
        override fun stop() { stops++ }
    }

    private fun run(block: suspend (busy: MutableStateFlow<Boolean>, voice: MutableStateFlow<Boolean>, fake: Fake) -> Unit) =
        runTest(UnconfinedTestDispatcher()) {
            val busy = MutableStateFlow(false)
            val voice = MutableStateFlow(false)
            val fake = Fake()
            TurnKeepAliveController(backgroundScope, busy, voice, fake)
            block(busy, voice, fake)
        }

    @Test fun nothingHappensWhileIdle() = run { _, _, fake ->
        assertEquals(0, fake.starts)
        assertEquals(0, fake.stops)
    }

    @Test fun startsWhenATurnBeginsAndStopsWhenItEnds() = run { busy, _, fake ->
        busy.value = true
        assertEquals(1, fake.starts)
        busy.value = false
        assertEquals(1, fake.stops)
    }

    @Test fun doesNotStartTwiceForOneTurn() = run { busy, _, fake ->
        busy.value = true
        busy.value = true
        assertEquals(1, fake.starts)
    }

    @Test fun voiceModeKeepsItselfAliveSoNoSecondServiceIsStarted() = run { busy, voice, fake ->
        voice.value = true
        busy.value = true
        assertEquals(0, fake.starts)
    }

    @Test fun handsOverToVoiceModeWhenItStartsMidTurn() = run { busy, voice, fake ->
        busy.value = true
        voice.value = true
        assertEquals(1, fake.stops)
    }

    // ---- the service ---------------------------------------------------------------------------------------

    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test fun manifestDeclaresADataSyncForegroundService() {
        val info = context.packageManager.getServiceInfo(ComponentName(context, TurnService::class.java), 0)
        assertTrue(info.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC != 0)
        val granted = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions!!.toList()
        assertTrue("android.permission.FOREGROUND_SERVICE_DATA_SYNC" in granted)
        assertTrue(Manifest.permission.WAKE_LOCK in granted)
    }

    @Test fun serviceShowsANotificationAndHoldsAWakeLockUntilDestroyed() {
        val controller = Robolectric.buildService(TurnService::class.java, Intent(context, TurnService::class.java)).create().startCommand(0, 1)
        assertNotNull(shadowOf(controller.get()).lastForegroundNotification)
        val lock = org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock()
        assertNotNull(lock)
        assertTrue(lock.isHeld)
        controller.destroy()
        assertFalse(lock.isHeld)
    }
}
