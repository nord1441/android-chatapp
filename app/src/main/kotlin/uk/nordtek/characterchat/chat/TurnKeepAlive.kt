package uk.nordtek.characterchat.chat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import uk.nordtek.characterchat.MainActivity
import uk.nordtek.characterchat.R
import uk.nordtek.characterchat.voice.KeepAlive

/**
 * Keeps the process alive and the CPU awake while a chat turn waits for the model, so a reply is not lost when the
 * screen turns off or the app is left. Not needed during voice mode (its own service already does this).
 */
class TurnKeepAliveController(
    scope: CoroutineScope,
    busy: Flow<Boolean>,
    voiceActive: Flow<Boolean>,
    private val keepAlive: KeepAlive,
) {
    private var running = false

    init {
        scope.launch {
            combine(busy, voiceActive) { b, v -> b && !v }.distinctUntilChanged().collect { wanted ->
                if (wanted && !running) { running = true; keepAlive.start {} }
                else if (!wanted && running) { running = false; keepAlive.stop() }
            }
        }
    }

    /** For the owner going away: the service must not outlive the turn it was started for. */
    fun release() {
        if (running) { running = false; keepAlive.stop() }
    }
}

class ServiceTurnKeepAlive(context: Context) : KeepAlive {
    private val app = context.applicationContext

    override fun start(onStopRequested: () -> Unit) {
        try {
            ContextCompat.startForegroundService(app, Intent(app, TurnService::class.java))
        } catch (_: RuntimeException) {
            // Not allowed to start a foreground service now (app not visible): the turn still runs while the process lives.
        }
    }

    override fun stop() {
        app.stopService(Intent(app, TurnService::class.java))
    }
}

class TurnService : Service() {
    private companion object {
        const val CHANNEL_ID = "turn"
        const val NOTIFICATION_ID = 2
        /** A turn gives up after 5 minutes and a delayed reply waits at most 2 (ChatViewModel); the lock never outlives that by much. */
        const val WAKE_LOCK_TIMEOUT_MS = 8 * 60 * 1000L
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "characterchat:turn").apply { acquire(WAKE_LOCK_TIMEOUT_MS) }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.turn_channel_name), NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(getString(R.string.turn_notification_title))
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }
}
