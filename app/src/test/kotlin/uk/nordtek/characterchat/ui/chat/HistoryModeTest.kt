package uk.nordtek.characterchat.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test
import uk.nordtek.characterchat.ui.chat.HistoryMode.Mode.NORMAL
import uk.nordtek.characterchat.ui.chat.HistoryMode.Mode.READING

class HistoryModeTest {
    private fun next(cur: HistoryMode.Mode, idx: Int, off: Int, drag: Boolean) =
        HistoryMode.nextMode(cur, idx, off, drag, enterThresholdPx = 24, exitThresholdPx = 6)

    @Test fun atBottomStaysNormal() {
        assertEquals(NORMAL, next(NORMAL, 0, 0, false))
        assertEquals(NORMAL, next(NORMAL, 0, 0, true))
    }

    @Test fun smallDragDoesNotEnter() {
        assertEquals(NORMAL, next(NORMAL, 0, 24, true))
    }

    @Test fun dragPastThresholdEnters() {
        assertEquals(READING, next(NORMAL, 0, 25, true))
    }

    @Test fun olderItemVisibleEnters() {
        assertEquals(READING, next(NORMAL, 1, 0, false))
        assertEquals(READING, next(NORMAL, 3, 100, true))
    }

    @Test fun offsetWithoutScrollingDoesNotEnter() {
        // e.g. layout settling: only a user gesture can enter via the offset
        assertEquals(NORMAL, next(NORMAL, 0, 200, false))
    }

    @Test fun hysteresisKeepsReadingNearBottom() {
        assertEquals(READING, next(READING, 0, 20, true))
        assertEquals(READING, next(READING, 0, 7, true))
        assertEquals(READING, next(READING, 0, 7, false))
    }

    @Test fun leavesWhenBackAtNewest() {
        assertEquals(NORMAL, next(READING, 0, 6, true))
        assertEquals(NORMAL, next(READING, 0, 0, false))
    }

    @Test fun staysReadingWhileOlderItemsVisible() {
        assertEquals(READING, next(READING, 2, 0, false))
    }

    @Test fun noFlickerAroundThreshold() {
        var m = NORMAL
        val seq = listOf(0, 10, 25, 20, 12, 8, 25, 7, 3, 0)
        val out = seq.map { m = next(m, 0, it, true); m }
        assertEquals(listOf(NORMAL, NORMAL, READING, READING, READING, READING, READING, READING, NORMAL, NORMAL), out)
    }
}
