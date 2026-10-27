package uk.nordtek.characterchat.voice

import android.media.AudioManager
import android.media.ToneGenerator

/** Short beeps: one for START, a two-tone ack for SENT, two beeps for END. Never throws (no tone = silent). */
class ToneCues : Cues {
    private val tones: ToneGenerator? = try {
        ToneGenerator(AudioManager.STREAM_MUSIC, 80)
    } catch (_: RuntimeException) {
        null
    }

    override fun play(cue: Cue) {
        val tone = when (cue) {
            Cue.START -> ToneGenerator.TONE_PROP_BEEP
            Cue.SENT -> ToneGenerator.TONE_PROP_ACK
            Cue.END -> ToneGenerator.TONE_PROP_BEEP2
        }
        try {
            tones?.startTone(tone, 200)
        } catch (_: RuntimeException) {
        }
    }

    fun release() {
        tones?.release()
    }
}
