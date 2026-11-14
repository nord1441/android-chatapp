package uk.nordtek.characterchat.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WideLayoutTest {
    @Test fun phonePortraitIsNotWide() {
        assertFalse(isWideLayout(1080, 2400))
        assertFalse(isWideLayout(1200, 2000))
    }

    @Test fun squareAndLandscapeAreWide() {
        assertTrue(isWideLayout(1600, 1600))
        assertTrue(isWideLayout(1500, 1600)) // nearly square
        assertTrue(isWideLayout(2560, 1600))
    }

    @Test fun zeroHeightIsNotWide() = assertFalse(isWideLayout(100, 0))

    @Test fun avatarPlacement() {
        // wide: the centre of the left pane (the thread takes 55%) = 22.5% of the width = -0.55 in NDC
        assertEquals(-0.55f, avatarShift(true), 1e-6f)
        // portrait: centred at the left third of the width = -1/3 in NDC
        assertEquals(-1f / 3f, avatarShift(false), 1e-6f)
    }
}
