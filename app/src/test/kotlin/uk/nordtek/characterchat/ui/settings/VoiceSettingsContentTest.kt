package uk.nordtek.characterchat.ui.settings

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoiceSettingsContentTest {
    @get:Rule val rule = createComposeRule()

    @Test fun pitchSliderReportsTheNewValue() {
        val got = mutableListOf<Float>()
        rule.setContent { VoiceSettingsContent(1f, 1f, onPitch = { got += it }, onRate = {}, onPreview = {}, onBack = {}) }
        rule.onNodeWithContentDescription("声の高さ").performSemanticsAction(SemanticsActions.SetProgress) { it(1.5f) }
        assertEquals(listOf(1.5f), got)
    }

    @Test fun rateSliderReportsTheNewValue() {
        val got = mutableListOf<Float>()
        rule.setContent { VoiceSettingsContent(1f, 1f, onPitch = {}, onRate = { got += it }, onPreview = {}, onBack = {}) }
        rule.onNodeWithContentDescription("声の速さ").performSemanticsAction(SemanticsActions.SetProgress) { it(0.7f) }
        assertEquals(listOf(0.7f), got)
    }

    @Test fun previewButtonSpeaksASample() {
        var previews = 0
        rule.setContent { VoiceSettingsContent(1f, 1f, onPitch = {}, onRate = {}, onPreview = { previews++ }, onBack = {}) }
        rule.onNodeWithText("試し聞き").performClick()
        assertEquals(1, previews)
    }

    @Test fun backArrowLeaves() {
        var back = 0
        rule.setContent { VoiceSettingsContent(1f, 1f, onPitch = {}, onRate = {}, onPreview = {}, onBack = { back++ }) }
        rule.onNodeWithContentDescription("戻る").performClick()
        assertEquals(1, back)
    }
}
