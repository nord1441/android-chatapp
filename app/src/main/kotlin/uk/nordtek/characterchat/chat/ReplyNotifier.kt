package uk.nordtek.characterchat.chat

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import uk.nordtek.characterchat.MainActivity
import uk.nordtek.characterchat.R

/** Tells the user that a chat turn finished while the app was out of sight; tapping it opens the app. */
class ReplyNotifier(context: Context) {
    private val app = context.applicationContext
    private val manager = app.getSystemService(NotificationManager::class.java)

    fun replyArrived(text: String) = post(app.getString(R.string.reply_notification_title), text.trim().take(PREVIEW_CHARS))

    fun replyFailed() = post(app.getString(R.string.reply_failed_notification_title), null)

    fun cancel() = manager.cancel(NOTIFICATION_ID)

    private fun post(title: String, body: String?) {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, app.getString(R.string.reply_channel_name), NotificationManager.IMPORTANCE_DEFAULT),
        )
        val open = PendingIntent.getActivity(
            app, 0, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = NotificationCompat.Builder(app, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        if (body != null) builder.setContentText(body)
        try {
            manager.notify(NOTIFICATION_ID, builder.build())
        } catch (_: SecurityException) {
            // notification permission denied: nothing to show
        }
    }

    companion object {
        const val CHANNEL_ID = "reply"
        const val NOTIFICATION_ID = 3
        const val PREVIEW_CHARS = 80
    }
}
