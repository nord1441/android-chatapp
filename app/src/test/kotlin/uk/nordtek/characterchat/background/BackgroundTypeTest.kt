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

    @Test
    fun mimeLessFilesAreClassifiedByExtension() {
        listOf("a.mp4", "A.WEBM", "b.mkv", "c.mov", "d.3gp", "x.y.mp4").forEach {
            assertEquals(it, BackgroundType.VIDEO, BackgroundType.resolve(null, it))
        }
        listOf("a.png", "a.JPG", "a.jpeg", "a.webp", "a.gif", "a.heic").forEach {
            assertEquals(it, BackgroundType.IMAGE, BackgroundType.resolve(null, it))
        }
        assertEquals(BackgroundType.IMAGE, BackgroundType.resolve(null, "noext"))
        assertEquals(BackgroundType.IMAGE, BackgroundType.resolve(null, "a.xyz"))
        assertEquals(BackgroundType.IMAGE, BackgroundType.resolve(null, null))
    }

    @Test
    fun aKnownMimeTypeWinsOverTheExtension() {
        assertEquals(BackgroundType.IMAGE, BackgroundType.resolve("image/png", "x.mp4"))
        assertEquals(BackgroundType.VIDEO, BackgroundType.resolve("video/mp4", "x.png"))
    }
}
