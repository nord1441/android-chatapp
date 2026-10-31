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

    @Test fun avatarMovesIntoTheLeftPaneOnlyWhenWide() {
        assertEquals(0f, wideAvatarShift(false), 0f)
        // the left pane (45% of the width) is centred at 22.5% of the width = -0.55 in NDC
        assertEquals(-0.55f, wideAvatarShift(true), 1e-6f)
    }
}
