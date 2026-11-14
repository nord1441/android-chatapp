package uk.nordtek.characterchat.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class CardFileNameTest {
    @Test fun appendsPngToTheName() = assertEquals("理佐.png", cardFileName("理佐"))

    @Test fun replacesCharactersAFileNameCannotHold() = assertEquals("a_b_c_d.png", cardFileName("a/b:c*d"))

    @Test fun trimsAndFallsBackForABlankName() {
        assertEquals("Rin.png", cardFileName("  Rin \n"))
        assertEquals("character.png", cardFileName("   "))
    }

    @Test fun controlCharactersAreReplaced() = assertEquals("a_b.png", cardFileName("a\u0000b"))
}
