package uk.nordtek.characterchat.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class PhotoTextTest {
    @Test
    fun placeholders() {
        assertEquals("x", PhotoText.placeholder(0, "x"))
        assertEquals("[写真2枚]", PhotoText.placeholder(2, ""))
        assertEquals("[写真1枚] 見て", PhotoText.placeholder(1, "見て"))
    }
}
