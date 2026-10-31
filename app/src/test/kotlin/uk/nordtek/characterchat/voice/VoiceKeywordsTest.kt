package uk.nordtek.characterchat.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceKeywordsTest {
    @Test fun `bare どうぞ is SEND with empty text`() {
        assertEquals(ParsedUtterance("", VoiceKeyword.SEND), parseUtterance("どうぞ"))
    }

    @Test fun `どうぞ with punctuation, spaces or katakana is SEND`() {
        assertEquals(ParsedUtterance("", VoiceKeyword.SEND), parseUtterance("どうぞ。"))
        assertEquals(ParsedUtterance("", VoiceKeyword.SEND), parseUtterance(" どうぞ "))
        assertEquals(ParsedUtterance("", VoiceKeyword.SEND), parseUtterance("ドウゾ"))
    }

    @Test fun `trailing どうぞ is stripped from the text`() {
        assertEquals(ParsedUtterance("お願いします", VoiceKeyword.SEND), parseUtterance("お願いします、どうぞ"))
    }

    @Test fun `bare 以上 is END with empty text`() {
        assertEquals(ParsedUtterance("", VoiceKeyword.END), parseUtterance("以上"))
    }

    @Test fun `trailing 以上 is stripped from the text`() {
        assertEquals(ParsedUtterance("お願いします", VoiceKeyword.END), parseUtterance("お願いします以上"))
    }

    @Test fun `keywords not at the end are ordinary words`() {
        assertEquals(ParsedUtterance("どうぞよろしく", null), parseUtterance("どうぞよろしく"))
        assertEquals(ParsedUtterance("以上です", null), parseUtterance("以上です"))
    }

    @Test fun `blank input has no keyword`() {
        assertEquals(ParsedUtterance("", null), parseUtterance(""))
        assertEquals(ParsedUtterance("", null), parseUtterance("   "))
    }
}
