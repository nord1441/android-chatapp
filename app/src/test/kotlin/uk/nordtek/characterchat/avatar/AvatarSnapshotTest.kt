package uk.nordtek.characterchat.avatar

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class AvatarSnapshotTest {
    @Test
    fun flipRowsSwapsTopAndBottomAndKeepsTheMiddle() {
        // 2 x 3 RGBA: rows are [1..8], [9..16], [17..24]
        val px = ByteArray(24) { (it + 1).toByte() }
        SnapshotMath.flipRowsInPlace(px, 2, 3)
        val expected = ByteArray(24) { i ->
            val row = i / 8; val col = i % 8
            ((2 - row) * 8 + col + 1).toByte()
        }
        assertArrayEquals(expected, px)
        assertEquals(9.toByte(), px[8]) // the middle row is unchanged
    }

    @Test
    fun flipRowsOnASingleRowDoesNothing() {
        val px = byteArrayOf(1, 2, 3, 4)
        SnapshotMath.flipRowsInPlace(px, 1, 1)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), px)
    }

    @Test
    fun backdropIsTransparentOrAPlainColour() {
        assertArrayEquals(floatArrayOf(0f, 0f, 0f, 0f), SnapshotMath.backdrop(true), 0f)
        val plain = SnapshotMath.backdrop(false)
        assertEquals(4, plain.size)
        assertEquals(1f, plain[3], 0f)
    }

    @Test
    fun plainBitmapPixelsAreOneOpaqueColour() {
        val px = SnapshotMath.plainPixels(2, 2)
        assertEquals(16, px.size)
        for (i in 0 until 4) assertEquals(0xFF.toByte(), px[i * 4 + 3])
        assertEquals(px[0], px[4]) // every pixel the same
    }
}
