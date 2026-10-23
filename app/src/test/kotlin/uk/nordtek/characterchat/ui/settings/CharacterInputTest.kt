package uk.nordtek.characterchat.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class CharacterInputTest {
    @Test fun personaKeepsNewlinesAndJapaneseButDropsControlCharacters() {
        assertEquals("こんにちは\n元気？", CharacterInput.sanitizePersona("こんにちは\n元気？"))
        assertEquals("ab", CharacterInput.sanitizePersona("a\u0000\u0007\u001b\tb"))
        assertEquals("a\nb\nc\nd", CharacterInput.sanitizePersona("a\r\nb\rc\nd"))
    }

    @Test fun personaDropsLineSeparatorsAndBidiOverrides() {
        assertEquals("abc", CharacterInput.sanitizePersona("a b ‮c⁦​﻿\u0085"))
    }

    @Test fun personaIsCutAtTheLimit() {
        assertEquals(CharacterInput.PERSONA_MAX, CharacterInput.sanitizePersona("あ".repeat(5000)).length)
        // control characters do not count against the limit
        assertEquals(CharacterInput.PERSONA_MAX, CharacterInput.sanitizePersona("\u0001" + "a".repeat(3000)).length)
    }

    @Test fun lineTextHasNoNewlinesAndIsCut() {
        assertEquals("ab", CharacterInput.sanitizeLine("a\nb\r", 40))
        assertEquals("abc", CharacterInput.sanitizeLine("abcdef", 3))
    }

    @Test fun weightIsClamped() {
        assertEquals(0f, CharacterInput.clampWeight(-1f), 0f)
        assertEquals(1f, CharacterInput.clampWeight(7f), 0f)
        assertEquals(0f, CharacterInput.clampWeight(Float.NaN), 0f)
        assertEquals(0.4f, CharacterInput.clampWeight(0.4f), 0f)
    }
}
