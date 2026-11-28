package uk.nordtek.characterchat.voice

import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import androidx.test.core.app.ApplicationProvider
import java.time.Duration
import java.util.Locale
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowTextToSpeech
import uk.nordtek.characterchat.data.VoiceChoice

@RunWith(RobolectricTestRunner::class)
class VoiceCatalogTest {
    private fun voice(name: String, locale: Locale = Locale.JAPAN, network: Boolean = false, features: Set<String> = emptySet()) =
        Voice(name, locale, Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, network, features)

    @Test fun onlyInstalledOfflineJapaneseVoicesAreListedByName() {
        val voices = listOf(
            voice("b"), voice("a"), voice("en", Locale.US), voice("net", network = true),
            voice("missing", features = setOf(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)),
        )
        assertEquals(listOf("a", "b"), usableJapaneseVoices(voices).map { it.name })
    }

    @Test fun noVoiceListMeansNoVoices() {
        assertEquals(emptyList<Voice>(), usableJapaneseVoices(null))
    }

    @Test fun connectionFallsBackToTheDeviceDefault() {
        val saved = VoiceChoice("x.tts", "v")
        assertEquals(listOf(saved, VoiceChoice()), connectionAttempts(saved, setOf("x.tts")))
        assertEquals(listOf(VoiceChoice()), connectionAttempts(saved, emptySet()))
        assertEquals(listOf(VoiceChoice(null, "v")), connectionAttempts(VoiceChoice(null, "v"), emptySet()))
    }

    @Test fun anEngineThatFailsToStartIsReplacedByTheDefault() = runBlocking {
        ShadowTextToSpeech.addLanguageAvailability(Locale.JAPANESE)
        val output = AndroidSpeechOutput(
            ApplicationProvider.getApplicationContext(), choice = VoiceChoice("x.tts", "v"), installed = setOf("x.tts"),
        )
        fun answer(status: Int) {
            shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).onInitListener.onInit(status)
            shadowOf(Looper.getMainLooper()).idle()
        }
        answer(TextToSpeech.ERROR)
        answer(TextToSpeech.SUCCESS)
        assertTrue(output.awaitReady())
        assertNull(output.connectedEngine)
        output.shutdown()
    }

    @Test fun anEngineThatNeverAnswersIsReplacedByTheDefaultAndItsLateAnswerIsIgnored() = runBlocking {
        ShadowTextToSpeech.addLanguageAvailability(Locale.JAPANESE)
        val output = AndroidSpeechOutput(
            ApplicationProvider.getApplicationContext(), choice = VoiceChoice("x.tts", "v"), installed = setOf("x.tts"),
        )
        val silent = ShadowTextToSpeech.getLastTextToSpeechInstance()
        val lateAnswer = shadowOf(silent).onInitListener
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4))
        val fallback = ShadowTextToSpeech.getLastTextToSpeechInstance()
        assertNotSame(silent, fallback)

        var answered = false
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) { output.awaitReady(); answered = true }
        lateAnswer.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        yield()
        assertFalse(answered)

        shadowOf(fallback).onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        waiting.join()
        assertTrue(output.awaitReady())
        assertNull(output.connectedEngine)
        output.shutdown()
    }
}
