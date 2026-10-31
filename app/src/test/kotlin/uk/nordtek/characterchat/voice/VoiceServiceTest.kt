package uk.nordtek.characterchat.voice

import android.Manifest
import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class VoiceServiceTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @After fun tearDown() { VoiceService.stopRequested = null }

    @Test fun manifestDeclaresTheMicrophoneForegroundService() {
        val info = context.packageManager.getServiceInfo(ComponentName(context, VoiceService::class.java), 0)
        assertTrue(info.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0)
        val granted = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions!!.toList()
        listOf(
            Manifest.permission.FOREGROUND_SERVICE, "android.permission.FOREGROUND_SERVICE_MICROPHONE",
            Manifest.permission.WAKE_LOCK, Manifest.permission.POST_NOTIFICATIONS,
        ).forEach { assertTrue("$it missing", it in granted) }
    }

    @Test fun startingShowsAForegroundNotificationWithAStopAction() {
        val controller = Robolectric.buildService(VoiceService::class.java, Intent(context, VoiceService::class.java)).create().startCommand(0, 1)
        val notification = shadowOf(controller.get()).lastForegroundNotification
        assertNotNull(notification)
        assertEquals(listOf("停止"), notification!!.actions.map { it.title.toString() })
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
    }

    @Test fun stopActionAsksTheSessionToEndAndStopsTheService() {
        var asked = 0
        VoiceService.stopRequested = { asked++ }
        val stop = Intent(context, VoiceService::class.java).setAction(VoiceService.ACTION_STOP)
        val controller = Robolectric.buildService(VoiceService::class.java, stop).create().startCommand(0, 1)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(1, asked)
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
    }
}
