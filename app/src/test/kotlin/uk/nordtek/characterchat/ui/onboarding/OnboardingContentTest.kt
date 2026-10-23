package uk.nordtek.characterchat.ui.onboarding

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OnboardingContentTest {
    @get:Rule val rule = createComposeRule()

    private fun show(state: OnboardingState, cb: OnboardingCallbacks = OnboardingCallbacks()) =
        rule.setContent { OnboardingContent(state, cb) }

    @Test fun noticeAndConsentButtonShownBeforeConsent() {
        show(OnboardingState(loaded = true))
        rule.onNodeWithText("会話の内容は", substring = true).assertExists()
        rule.onNodeWithText("同意して始める").assertIsEnabled()
        rule.onNodeWithText("あとで設定する").assertDoesNotExist()
        rule.onNodeWithText("はじめる").assertIsNotEnabled()
    }

    @Test fun itemsAreDisabledUntilConsent() {
        val opened = mutableListOf<OnboardingStep>()
        show(OnboardingState(loaded = true), OnboardingCallbacks(onOpenStep = { opened += it }))
        rule.onNodeWithText("キャラクターを取り込む").assertIsNotEnabled().performClick()
        rule.onNodeWithText("LLMのAPIキーを設定する").performScrollTo().performClick()
        assertEquals(emptyList<OnboardingStep>(), opened)
    }

    @Test fun consentButtonInvokesCallback() {
        var n = 0
        show(OnboardingState(loaded = true), OnboardingCallbacks(onAcceptConsent = { n++ }))
        rule.onNodeWithText("同意して始める").performClick()
        assertEquals(1, n)
    }

    @Test fun rowsOpenTheirStepsAfterConsent() {
        val opened = mutableListOf<OnboardingStep>()
        show(OnboardingState(loaded = true, consentAccepted = true), OnboardingCallbacks(onOpenStep = { opened += it }))
        rule.onNodeWithText("同意して始める").assertDoesNotExist()
        rule.onNodeWithText("キャラクターを取り込む").performClick()
        rule.onNodeWithText("LLMのAPIキーを設定する").performScrollTo().performClick()
        rule.onNodeWithText("Notionに接続する（任意）").performScrollTo().performClick()
        assertEquals(listOf(OnboardingStep.Characters, OnboardingStep.Llm, OnboardingStep.Notion), opened)
    }

    @Test fun statusMarksFollowTheState() {
        show(OnboardingState(loaded = true, consentAccepted = true, character = true, llm = false, notion = false))
        rule.onAllNodesWithTextCount("✓ 完了", 1)
        rule.onAllNodesWithTextCount("未完了", 2)
    }

    @Test fun startNeedsBothRequiredItemsAndLaterIsAvailableAfterConsent() {
        var started = 0; var later = 0
        val cb = OnboardingCallbacks(onStart = { started++ }, onLater = { later++ })
        show(OnboardingState(loaded = true, consentAccepted = true, character = true, llm = false), cb)
        rule.onNodeWithText("はじめる").assertIsNotEnabled()
        rule.onNodeWithText("あとで設定する").performScrollTo().performClick()
        assertEquals(1, later)
    }

    @Test fun startEnabledWhenReady() {
        var started = 0
        show(OnboardingState(loaded = true, consentAccepted = true, character = true, llm = true), OnboardingCallbacks(onStart = { started++ }))
        rule.onNodeWithText("はじめる").performScrollTo().assertIsEnabled().performClick()
        assertEquals(1, started)
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTextCount(text: String, n: Int) =
        assertEquals(n, onAllNodes(androidx.compose.ui.test.hasText(text)).fetchSemanticsNodes().size)
}
