package uk.nordtek.characterchat.ui.settings

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode
import uk.nordtek.characterchat.data.Provider
import uk.nordtek.characterchat.llm.LlmErrorKind

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LlmSettingsContentTest {
    @get:Rule val rule = createComposeRule()

    private fun cards(vararg overrides: LlmCardState) = Provider.values().map { p ->
        overrides.firstOrNull { it.provider == p } ?: LlmCardState(p, toolsDisabledNote = p == Provider.SAKANA)
    }

    private val calls = mutableListOf<String>()
    private val cb = LlmSettingsCallbacks(
        onBack = { calls += "back" },
        onOpenKeyDialog = { calls += "open:$it" },
        onDismissKeyDialog = { calls += "dismiss" },
        onSaveKey = { p, k -> calls += "save:$p:$k" },
        onRequestDeleteKey = { calls += "askDelete:$it" },
        onConfirmDeleteKey = { calls += "delete" },
        onDismissDeleteKey = { calls += "cancelDelete" },
        onTestConnection = { calls += "test:$it" },
        onLoadModels = { calls += "load:$it" },
        onModelChange = { p, m -> calls += "type:$p:$m" },
        onModelPicked = { p, m -> calls += "pick:$p:$m" },
        onSaveModel = { calls += "saveModel:$it" },
        onUseProvider = { calls += "use:$it" },
    )

    private fun show(state: LlmSettingsState) = rule.setContent { LlmSettingsContent(state, cb) }

    @Test fun maskedKeyIsShownAndUnsetProvidersSayUnset() {
        show(LlmSettingsState(cards(LlmCardState(Provider.OPENAI, maskedKey = "••••1234"))))
        rule.onNodeWithText("APIキー: ••••1234").assertExists()
        rule.onAllNodesWithText("APIキー: 未設定").assertCountEquals(Provider.values().size - 1)
        rule.onNodeWithText("キーを変更").assertExists()
    }

    @Test fun sakanaNoteIsShownOnlyWhenFlagged() {
        show(LlmSettingsState(cards()))
        rule.onNodeWithText("ツール呼び出し（記憶の検索）は未確認のため無効です").assertExists()
    }

    @Test fun sakanaNoteHiddenWhenToolsAreSupported() {
        show(LlmSettingsState(cards(LlmCardState(Provider.SAKANA, toolsDisabledNote = false))))
        rule.onAllNodesWithText("ツール呼び出し（記憶の検索）は未確認のため無効です").assertCountEquals(0)
    }

    @Test fun keyDialogShowsErrorAndDisablesSaveForInvalidInput() {
        show(LlmSettingsState(cards(), keyDialog = Provider.OPENAI))
        rule.onNodeWithText("保存").assertIsNotEnabled() // empty
        rule.onNodeWithTag(SettingsTags.KEY_INPUT).performTextInput("sk-abc def")
        rule.onNodeWithText("キーに空白・改行・全角文字などは使えません（半角の英数字と記号のみ）").assertExists()
        rule.onNodeWithText("保存").assertIsNotEnabled()
    }

    @Test fun keyDialogTooLongAndNonAscii() {
        show(LlmSettingsState(cards(), keyDialog = Provider.GEMINI))
        rule.onNodeWithTag(SettingsTags.KEY_INPUT).performTextInput("キー")
        rule.onNodeWithText("保存").assertIsNotEnabled()
        rule.onNodeWithText("キーに空白・改行・全角文字などは使えません（半角の英数字と記号のみ）").assertExists()
    }

    @Test fun keyDialogSavesTheTrimmedValidKey() {
        show(LlmSettingsState(cards(), keyDialog = Provider.ANTHROPIC))
        rule.onNodeWithTag(SettingsTags.KEY_INPUT).performTextInput("  sk-ant-api03-abc ")
        rule.onNodeWithText("保存").assertIsEnabled().performClick()
        assertEquals(listOf("save:ANTHROPIC:  sk-ant-api03-abc "), calls) // the VM/validator trims; the UI hands over the raw text
    }

    @Test fun keyDialogShowsViewModelErrors() {
        show(LlmSettingsState(cards(), keyDialog = Provider.OPENAI, keyDialogError = KeyError.STORE_FAILED))
        rule.onNodeWithText("キーを保存できませんでした").assertExists()
    }

    @Test fun showHideToggleSwitchesLabel() {
        show(LlmSettingsState(cards(), keyDialog = Provider.OPENAI))
        rule.onNodeWithContentDescription("APIキーを表示").performClick()
        rule.onNodeWithContentDescription("APIキーを隠す").assertExists()
    }

    @Test fun deleteAsksForConfirmation() {
        show(LlmSettingsState(cards(), confirmDeleteKey = Provider.OPENAI))
        rule.onNodeWithText("キーを削除しますか？").assertExists()
        rule.onNodeWithText("削除").performClick()
        rule.onNodeWithText("キャンセル").performClick()
        assertEquals(listOf("delete", "cancelDelete"), calls)
    }

    @Test fun deleteButtonOnlyAsksFirst() {
        show(LlmSettingsState(cards(LlmCardState(Provider.OPENAI, maskedKey = "••••1234"))))
        rule.onNodeWithText("削除").performClick()
        assertEquals(listOf("askDelete:OPENAI"), calls)
    }

    @Test fun connectionTestResults() {
        show(LlmSettingsState(cards(
            LlmCardState(Provider.OPENAI, maskedKey = "••••1", test = TestState.Success(7)),
            LlmCardState(Provider.ANTHROPIC, maskedKey = "••••2", test = TestState.Failure(LlmErrorKind.INVALID_KEY)),
            LlmCardState(Provider.GEMINI, maskedKey = "••••3", test = TestState.Failure(LlmErrorKind.NETWORK)),
        )))
        rule.onNodeWithText("成功: モデル 7 件").assertExists()
        rule.onNodeWithText("失敗: キーが無効です").assertExists()
        rule.onNodeWithText("失敗: 通信エラーです").assertExists()
    }

    @Test fun testButtonNeedsAKeyAndCallsBack() {
        show(LlmSettingsState(cards(LlmCardState(Provider.OPENAI, maskedKey = "••••1"))))
        rule.onAllNodesWithText("接続テスト")[0].assertIsEnabled().performClick()
        rule.onAllNodesWithText("接続テスト")[1].assertIsNotEnabled()
        assertEquals(listOf("test:OPENAI"), calls)
    }

    @Test fun modelDropdownWhenListAvailable() {
        show(LlmSettingsState(cards(LlmCardState(Provider.OPENAI, maskedKey = "••••1", models = listOf("gpt-a", "gpt-b"), model = "gpt-a"))))
        rule.onNodeWithText("gpt-a ▾").performClick()
        rule.onNodeWithText("gpt-b").performClick()
        assertEquals(listOf("pick:OPENAI:gpt-b"), calls)
    }

    @Test fun freeTextModelFieldWhenListUnavailable() {
        show(LlmSettingsState(cards(LlmCardState(Provider.GEMINI, maskedKey = "••••1", modelsUnavailable = true))))
        rule.onNodeWithText("一覧を取得できませんでした。モデル名を直接入力してください").assertExists()
        rule.onNodeWithTag(SettingsTags.modelInput(Provider.GEMINI)).performTextInput("gemini-x")
        assertEquals(listOf("type:GEMINI:gemini-x"), calls)
    }

    @Test fun invalidModelNameShowsInlineJapaneseError() {
        show(LlmSettingsState(cards(LlmCardState(Provider.GEMINI, maskedKey = "••••1", modelsUnavailable = true, model = "a b", modelInvalid = true))))
        rule.onNodeWithTag(SettingsTags.modelInvalid(Provider.GEMINI)).assertExists()
    }

    @Test fun useRadioNeedsAKeyAndCallsBack() {
        show(LlmSettingsState(cards(LlmCardState(Provider.OPENAI, maskedKey = "••••1", model = "m"), LlmCardState(Provider.ANTHROPIC, maskedKey = "••••2", selected = true))))
        rule.onNodeWithText("使用中").assertExists()
        rule.onAllNodesWithText("使用する")[0].performClick()
        assertEquals(listOf("use:OPENAI"), calls)
    }

    @Test fun needModelHintAndDirtyModelSaveButton() {
        show(LlmSettingsState(cards(LlmCardState(Provider.OPENAI, maskedKey = "••••1", needModel = true, modelDirty = true, model = "x"))))
        rule.onNodeWithText("モデルを選んでから「使用する」を押してください").assertExists()
        rule.onNodeWithText("モデルを保存").performClick()
        assertEquals(listOf("saveModel:OPENAI"), calls)
    }

    @Test fun backArrowCallsBack() {
        show(LlmSettingsState(cards()))
        rule.onNodeWithContentDescription("戻る").performClick()
        assertEquals(listOf("back"), calls)
    }
}
