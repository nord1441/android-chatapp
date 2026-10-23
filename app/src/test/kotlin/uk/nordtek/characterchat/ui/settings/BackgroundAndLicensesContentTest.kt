package uk.nordtek.characterchat.ui.settings

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode
import uk.nordtek.characterchat.background.BackgroundType
import uk.nordtek.characterchat.data.BackgroundSetting

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackgroundSettingsContentTest {
    @get:Rule val rule = createComposeRule()
    private val calls = mutableListOf<String>()
    private val cb = BackgroundSettingsCallbacks(onBack = { calls += "back" }, onPick = { calls += "pick" }, onReset = { calls += "reset" })
    private fun show(s: BackgroundSettingsState) = rule.setContent { BackgroundSettingsContent(s, cb) }

    @Test fun noBackground() {
        show(BackgroundSettingsState(loaded = true))
        rule.onNodeWithText("背景は設定されていません").assertExists()
    }

    @Test fun showsFileNameAndKind() {
        show(BackgroundSettingsState(loaded = true, current = BackgroundSetting("/files/backgrounds/bg-1.mp4", BackgroundType.VIDEO)))
        rule.onNodeWithText("bg-1.mp4").assertExists()
        rule.onNodeWithText("動画").assertExists()
    }

    @Test fun imageKind() {
        show(BackgroundSettingsState(loaded = true, current = BackgroundSetting("/files/backgrounds/default.png", BackgroundType.IMAGE)))
        rule.onNodeWithText("画像").assertExists()
    }

    @Test fun buttonsCallBack() {
        show(BackgroundSettingsState(loaded = true))
        rule.onNodeWithText("画像または動画を選ぶ").assertIsEnabled().performClick()
        rule.onNodeWithText("標準の背景に戻す").assertIsEnabled().performClick()
        assertEquals(listOf("pick", "reset"), calls)
    }

    @Test fun busyDisablesButtons() {
        show(BackgroundSettingsState(loaded = true, busy = true))
        rule.onNodeWithText("画像または動画を選ぶ").assertIsNotEnabled()
        rule.onNodeWithText("標準の背景に戻す").assertIsNotEnabled()
        rule.onNodeWithText("読み込み中…").assertExists()
    }

    @Test fun errorStringsAreFixed() {
        show(BackgroundSettingsState(loaded = true, problem = BackgroundProblem.TOO_LARGE))
        rule.onNodeWithText("ファイルが大きすぎます（画像30MB・動画200MBまで）").assertExists()
    }

    @Test fun unsupportedAndIoStrings() {
        show(BackgroundSettingsState(loaded = true, problem = BackgroundProblem.UNSUPPORTED))
        rule.onNodeWithText("対応していないファイルです").assertExists()
    }
}

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LicensesContentTest {
    @get:Rule val rule = createComposeRule()

    @Test fun showsVersionDependenciesAndText() {
        rule.setContent { LicensesContent(LicensesState(loading = false, version = "0.1", text = "Saba\nMIT License\n\nCopyright"), onBack = {}) }
        rule.onNodeWithText("Character Chat バージョン 0.1").assertExists()
        rule.onNodeWithText("このアプリが使用するオープンソース").assertExists()
        rule.onNodeWithText("OkHttp", substring = true).assertExists()
        rule.onNodeWithText("Apache License 2.0", substring = true).assertExists()
        rule.onNodeWithText("MIT License").assertExists()
        rule.onAllNodesWithText("ライセンス文書を読み込めませんでした").assertCountEquals(0)
    }

    @Test fun missingAssetShowsAMessageButStillTheRest() {
        rule.setContent { LicensesContent(LicensesState(loading = false, version = null, text = null), onBack = {}) }
        rule.onNodeWithText("ライセンス文書を読み込めませんでした").assertExists()
        rule.onNodeWithText("Character Chat バージョン -").assertExists()
        rule.onNodeWithText("Apache License 2.0", substring = true).assertExists()
    }

    @Test fun loadingState() {
        rule.setContent { LicensesContent(LicensesState(), onBack = {}) }
        rule.onNodeWithText("読み込み中…").assertExists()
    }

    @Test fun veryLongTextDoesNotComposeEverythingAtOnce() {
        val big = (1..20_000).joinToString("\n") { "line $it" }
        rule.setContent { LicensesContent(LicensesState(loading = false, version = "1", text = big), onBack = {}) }
        rule.onNodeWithText("line 1").assertExists()
        rule.onAllNodesWithText("line 20000").assertCountEquals(0)
    }
}
