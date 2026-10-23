package uk.nordtek.characterchat.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import uk.nordtek.characterchat.data.Provider

class ChatPresentationTest {
    @Test fun alignment() {
        assertEquals(BubbleSide.END, bubbleAlignment("user"))
        assertEquals(BubbleSide.START, bubbleAlignment("assistant"))
        assertEquals(BubbleSide.START, bubbleAlignment("anything"))
    }

    @Test fun statusText() {
        assertNull(statusText(null))
        assertNull(statusText("   "))
        assertEquals("notion-search", statusText("  notion-search "))
    }

    @Test fun providerLabels() {
        Provider.values().forEach { assertEquals(false, providerLabel(it).isBlank()) }
    }
}
