package uk.nordtek.characterchat.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class VoiceAdaptersTest {
    @Test fun manifestRequestsRecordAudio() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        assertTrue(info.requestedPermissions!!.contains(Manifest.permission.RECORD_AUDIO))
    }

    @Test fun shortTextIsOneChunk() {
        assertEquals(listOf("こんにちは"), splitForSpeech("こんにちは", 100))
    }

    @Test fun longTextIsSplitAfterSentenceEndsAndLosesNothing() {
        val text = "あいうえお。かきくけこ。さしすせそ。"
        val chunks = splitForSpeech(text, 8)
        assertEquals(listOf("あいうえお。", "かきくけこ。", "さしすせそ。"), chunks)
        assertEquals(text, chunks.joinToString(""))
    }

    @Test fun textWithoutSentenceEndsIsCutAtTheLimit() {
        val text = "あ".repeat(25)
        val chunks = splitForSpeech(text, 10)
        assertTrue(chunks.all { it.length <= 10 })
        assertEquals(text, chunks.joinToString(""))
    }

    @Test fun blankTextHasNoChunks() {
        assertEquals(emptyList<String>(), splitForSpeech("  \n ", 10))
    }
}
