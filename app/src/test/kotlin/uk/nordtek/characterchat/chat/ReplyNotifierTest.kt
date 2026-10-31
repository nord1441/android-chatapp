package uk.nordtek.characterchat.chat

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class ReplyNotifierTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val notifier = ReplyNotifier(context)

    private fun posted() = shadowOf(manager).getNotification(ReplyNotifier.NOTIFICATION_ID)

    @Test fun arrivedShowsTheStartOfTheReply() {
        notifier.replyArrived("  " + "あ".repeat(200))
        assertEquals("あ".repeat(ReplyNotifier.PREVIEW_CHARS), posted().extras.getString("android.text"))
    }

    @Test fun failedHasNoBody() {
        notifier.replyFailed()
        assertNull(posted().extras.getString("android.text"))
    }

    @Test fun cancelRemovesIt() {
        notifier.replyArrived("hi")
        notifier.cancel()
        assertNull(posted())
    }
}
