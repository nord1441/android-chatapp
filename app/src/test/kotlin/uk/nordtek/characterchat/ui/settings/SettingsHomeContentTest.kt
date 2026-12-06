package uk.nordtek.characterchat.ui.settings

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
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
class SettingsHomeContentTest {
    @get:Rule val rule = createComposeRule()

    @Test fun listsEverySectionAndNavigates() {
        val opened = mutableListOf<SettingsRoute>()
        rule.setContent { SettingsHomeContent(onOpen = { opened += it }, onBack = {}) }
        val expected = listOf(
            "LLM（APIキー・モデル）" to SettingsRoute.Llm, "Notion（長期記憶）" to SettingsRoute.Notion,
            "会話のバックアップ（Notion）" to SettingsRoute.Backup,
            "MCPサーバー" to SettingsRoute.Mcp, "キャラクター" to SettingsRoute.Characters,
            "声" to SettingsRoute.Voice, "背景" to SettingsRoute.Background, "ライセンス" to SettingsRoute.Licenses,
        )
        expected.forEach { (label, _) -> rule.onNodeWithText(label).performScrollTo().performClick() }
        assertEquals(expected.map { it.second }, opened)
    }

    @Test fun voiceModeSwitchReportsTheNewValue() {
        val changes = mutableListOf<Boolean>()
        rule.setContent { SettingsHomeContent(onOpen = {}, onBack = {}, voiceModeEnabled = false, onVoiceModeChange = { changes += it }) }
        rule.onNodeWithText("起動時に音声会話モードで始める").performClick()
        assertEquals(listOf(true), changes)
    }

    @Test fun backArrowLeavesSettings() {
        var back = 0
        rule.setContent { SettingsHomeContent(onOpen = {}, onBack = { back++ }) }
        rule.onNodeWithContentDescription("戻る").performClick()
        assertEquals(1, back)
    }

    @Test fun proactiveSwitchReportsTheNewValue_andHidesTheIdleTimeWhileOff() {
        val changes = mutableListOf<Boolean>()
        rule.setContent { SettingsHomeContent(onOpen = {}, onBack = {}, proactiveEnabled = false, onProactiveChange = { changes += it }) }
        rule.onNodeWithText("無操作の時間", substring = true).assertDoesNotExist()
        rule.onNodeWithText("しばらく会話がないとき、キャラクターから話しかける").performScrollTo().performClick()
        assertEquals(listOf(true), changes)
    }

    @Test fun proactiveShowsTheIdleTimeAndNoteWhileOn() {
        rule.setContent { SettingsHomeContent(onOpen = {}, onBack = {}, proactiveEnabled = true, proactiveIdleMinutes = 90) }
        rule.onNodeWithText("無操作の時間: 1時間30分").performScrollTo().assertExists()
        rule.onNodeWithText("会話の履歴をLLMに送って話題を作ります。22時から8時は送りません。").performScrollTo().assertExists()
    }
}
