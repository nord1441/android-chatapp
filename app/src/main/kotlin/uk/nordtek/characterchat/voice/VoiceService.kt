package uk.nordtek.characterchat.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.ContextCompat
import uk.nordtek.characterchat.MainActivity
import uk.nordtek.characterchat.R

/** Keeps the process alive (and the CPU awake) while a voice conversation runs with the screen off or the app in the background. */
interface KeepAlive {
    /** [onStopRequested] runs on the main thread when the user taps Stop in the notification. */
    fun start(onStopRequested: () -> Unit)
    fun stop()

    object None : KeepAlive {
        override fun start(onStopRequested: () -> Unit) = Unit
        override fun stop() = Unit
    }
}

class ServiceKeepAlive(context: Context) : KeepAlive {
    private val app = context.applicationContext

    override fun start(onStopRequested: () -> Unit) {
        VoiceService.stopRequested = onStopRequested
        try {
            ContextCompat.startForegroundService(app, Intent(app, VoiceService::class.java))
        } catch (_: RuntimeException) {
            // Not allowed to start a microphone service now (app not visible): the session still runs while the app is shown.
        }
    }

    override fun stop() {
        VoiceService.stopRequested = null
        app.stopService(Intent(app, VoiceService::class.java))
    }
}

class VoiceService : Service() {
    companion object {
        const val ACTION_STOP = "uk.nordtek.characterchat.voice.STOP"
        private const val CHANNEL_ID = "voice"
        private const val NOTIFICATION_ID = 1
        private const val WAKE_LOCK_TIMEOUT_MS = 2 * 60 * 60 * 1000L

        /** Set by the owner of the running session; process-local (the service lives in the same process). */
        @Volatile var stopRequested: (() -> Unit)? = null
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Handler(Looper.getMainLooper()).post { stopRequested?.invoke() }
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "characterchat:voice").apply { acquire(WAKE_LOCK_TIMEOUT_MS) }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.voice_channel_name), NotificationManager.IMPORTANCE_LOW),
        )
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), flags)
        val stop = PendingIntent.getService(this, 1, Intent(this, VoiceService::class.java).setAction(ACTION_STOP), flags)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.voice_notification_title))
            .setContentText(getString(R.string.voice_notification_text))
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.voice_notification_stop), stop).build())
            .build()
    }
}
