package uk.nordtek.characterchat.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppRootTest {
    @Test fun nothingIsShownUntilTheSettingsHaveBeenRead() {
        assertNull(startDestination(onboardingDone = false, loaded = false))
        assertNull(startDestination(onboardingDone = true, loaded = false))
    }

    @Test fun onboardingFirstWhenNotDone() {
        assertEquals(Screen.Onboarding, startDestination(onboardingDone = false, loaded = true))
    }

    @Test fun chatWhenDone() {
        assertEquals(Screen.Chat, startDestination(onboardingDone = true, loaded = true))
    }
}
