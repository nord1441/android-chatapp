package uk.nordtek.characterchat.background

import org.junit.Assert.assertEquals
import org.junit.Test

class BackgroundTypeTest {

    @Test
    fun videoMimeMapsToVideo() {
        assertEquals(BackgroundType.VIDEO, BackgroundType.fromMimeType("video/mp4"))
        assertEquals(BackgroundType.VIDEO, BackgroundType.fromMimeType("video/webm"))
    }

    @Test
    fun imageMimeMapsToImage() {
        assertEquals(BackgroundType.IMAGE, BackgroundType.fromMimeType("image/png"))
        assertEquals(BackgroundType.IMAGE, BackgroundType.fromMimeType("image/jpeg"))
    }

    @Test
    fun nullOrUnknownMimeMapsToImage() {
        assertEquals(BackgroundType.IMAGE, BackgroundType.fromMimeType(null))
        assertEquals(BackgroundType.IMAGE, BackgroundType.fromMimeType("application/octet-stream"))
    }
}
