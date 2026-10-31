package uk.nordtek.characterchat.ui

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.character.Transform
import uk.nordtek.characterchat.chat.MessageRow
import uk.nordtek.characterchat.data.LlmSelection
import uk.nordtek.characterchat.data.Provider
import uk.nordtek.characterchat.llm.LlmErrorKind
import uk.nordtek.characterchat.ui.chat.ChatTags
import java.time.Instant

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatScreenContentTest {
    @get:Rule val rule = createComposeRule()

    private fun ch(id: Long, name: String) = Character(
        id, name, null, "", emptyList(), emptyMap(), Transform(0f, 0f, 1f, 0f),
    )

    private val alice = ch(1, "アリス")
    private val bob = ch(2, "ボブ")
    private fun msg(id: Long, role: String, text: String) = MessageRow(id, 1, role, text, null, Instant.EPOCH)
    private val base = ChatUiState(
        character = alice, characters = listOf(alice, bob), llm = LlmSelection(Provider.ANTHROPIC, "claude-x"), ready = true,
    )

    private val calls = mutableListOf<String>()
    private val callbacks = ChatCallbacks(
        onSend = { calls += "send:$it" },
        onRetry = { calls += "retry" },
        onOpenSessions = { calls += "sessions" },
        onOpenSettings = { calls += "settings" },
        onNewConversation = { calls += "new" },
        onSwitchCharacter = { calls += "char:$it" },
        onSwitchLlm = { calls += "llm:${it.model}" },
        onCopy = { calls += "copy:$it" },
        onReport = { calls += "report:$it" },
        onVoiceToggle = { calls += "voice" },
    )

    private fun show(state: ChatUiState, choices: List<LlmSelection> = emptyList(), voiceActive: Boolean = false) = rule.setContent {
        ChatScreenContent(state, callbacks, llmChoices = choices, voiceActive = voiceActive, avatarLayer = {})
    }

    @Test fun messagesAppearInOrderOldestFirstTopToBottom() {
        show(base.copy(messages = listOf(msg(1, "user", "one"), msg(2, "assistant", "two"), msg(3, "user", "three"))))
        val y = listOf("one", "two", "three").map { rule.onNodeWithText(it).getBoundsInRoot().top }
        assertTrue("order $y", y[0] < y[1] && y[1] < y[2])
    }

    @Test fun streamingTextIsLastBubble() {
        show(base.copy(messages = listOf(msg(1, "user", "hi")), streamingText = "ストリーム中", busy = true))
        val a = rule.onNodeWithText("hi").getBoundsInRoot().top
        val b = rule.onNodeWithText("ストリーム中").getBoundsInRoot().top
        assertTrue(a < b)
    }

    @Test fun sendDisabledWhenBlankOrBusy() {
        show(base)
        rule.onNodeWithContentDescription("送信").assertIsNotEnabled()
        rule.onNodeWithTag(ChatTags.INPUT).performTextInput("   ")
        rule.onNodeWithContentDescription("送信").assertIsNotEnabled()
        rule.onNodeWithTag(ChatTags.INPUT).performTextClearance()
        rule.onNodeWithTag(ChatTags.INPUT).performTextInput("こんにちは")
        rule.onNodeWithContentDescription("送信").assertIsEnabled()
    }

    @Test fun sendDisabledWhileBusy() {
        show(base.copy(busy = true))
        rule.onNodeWithTag(ChatTags.INPUT).performTextInput("x")
        rule.onNodeWithContentDescription("送信").assertIsNotEnabled()
    }

    @Test fun typingAndSendInvokesCallbackAndClears() {
        show(base)
        rule.onNodeWithTag(ChatTags.INPUT).performTextInput("こんにちは")
        rule.onNodeWithContentDescription("送信").performClick()
        assertEquals(listOf("send:こんにちは"), calls)
        rule.onNodeWithText("こんにちは").assertDoesNotExist() // the field is empty again
        rule.onNodeWithContentDescription("送信").assertIsNotEnabled()
    }

    @Test fun micButtonTogglesVoiceMode() {
        show(base)
        rule.onNodeWithContentDescription("音声会話を始める").assertIsEnabled().performClick()
        assertEquals(listOf("voice"), calls)
    }

    @Test fun micButtonIsStillUsableWhileBusy() {
        show(base.copy(busy = true))
        rule.onNodeWithContentDescription("音声会話を始める").assertIsEnabled()
    }

    @Test fun micButtonOffersToStopWhileVoiceModeIsActive() {
        show(base, voiceActive = true)
        rule.onNodeWithContentDescription("音声会話を始める").assertDoesNotExist()
        rule.onNodeWithContentDescription("音声会話を止める").performClick()
        assertEquals(listOf("voice"), calls)
    }

    @Test fun errorBannerWithRetry() {
        show(base.copy(error = ChatError(LlmErrorKind.NETWORK, "通信に失敗しました", canRetry = true)))
        rule.onNodeWithText("通信に失敗しました").assertIsDisplayed()
        rule.onNodeWithText("再試行").performClick()
        rule.onNodeWithText("設定を開く").assertDoesNotExist()
        assertEquals(listOf("retry"), calls)
    }

    @Test fun invalidKeyOffersSettingsNotRetry() {
        show(base.copy(error = ChatError(LlmErrorKind.INVALID_KEY, "キーが無効です", canRetry = false)))
        rule.onNodeWithText("再試行").assertDoesNotExist()
        rule.onNodeWithText("設定を開く").performClick()
        assertEquals(listOf("settings"), calls)
    }

    @Test fun errorCanBeDismissed() {
        show(base.copy(error = ChatError(null, "失敗", canRetry = false)))
        rule.onNodeWithContentDescription("エラーを閉じる").performClick()
        rule.onNodeWithText("失敗").assertDoesNotExist()
    }

    @Test fun toolChipVisibleOnlyWithStatus() {
        show(base.copy(toolStatus = "notion-search"))
        rule.onNodeWithText("ツールを実行中: notion-search").assertIsDisplayed()
    }

    @Test fun noToolChipWithoutStatus() {
        show(base)
        assertEquals(0, rule.onAllNodesWithText("ツールを実行中", substring = true).fetchSemanticsNodes().size)
    }

    @Test fun longPressAssistantShowsCopyAndReport() {
        show(base.copy(messages = listOf(msg(7, "assistant", "返事です"))))
        rule.onNodeWithText("返事です").performTouchInput { longClick() }
        rule.onNodeWithText("コピー").performClick()
        assertEquals(listOf("copy:返事です"), calls)
    }

    @Test fun reportFromLongPress() {
        show(base.copy(messages = listOf(msg(7, "assistant", "返事です"))))
        rule.onNodeWithText("返事です").performTouchInput { longClick() }
        rule.onNodeWithText("報告").performClick()
        assertEquals(listOf("report:7"), calls)
    }

    @Test fun userBubbleHasNoReportMenu() {
        show(base.copy(messages = listOf(msg(1, "user", "自分"))))
        rule.onNodeWithText("自分").performTouchInput { longClick() }
        rule.onNodeWithText("報告").assertDoesNotExist()
    }

    @Test fun topBarCallbacks() {
        show(base)
        rule.onNodeWithContentDescription("会話履歴を開く").performClick()
        rule.onNodeWithContentDescription("設定").performClick()
        rule.onNodeWithContentDescription("新しい会話").performClick()
        assertEquals(listOf("sessions", "settings", "new"), calls)
    }

    @Test fun llmSwitcherShowsProviderAndSwitches() {
        val other = LlmSelection(Provider.OPENAI, "gpt-x")
        show(base, choices = listOf(base.llm!!, other))
        rule.onNodeWithText("Anthropic ▾").performClick()
        rule.onNodeWithText("OpenAI: gpt-x").performClick()
        assertEquals(listOf("llm:gpt-x"), calls)
    }

    @Test fun llmSwitcherSettingsEntry() {
        show(base)
        rule.onNodeWithText("Anthropic ▾").performClick()
        rule.onNodeWithText("設定で変更").performClick()
        assertEquals(listOf("settings"), calls)
    }

    @Test fun characterSwitcher() {
        show(base)
        rule.onNodeWithText("アリス ▾").performClick()
        rule.onNodeWithText("ボブ").performClick()
        assertEquals(listOf("char:2"), calls)
    }

    @Test fun noCharacterShowsHint() {
        show(base.copy(character = null, characters = emptyList()))
        rule.onNodeWithText("キャラクターを追加してください").assertIsDisplayed()
    }

    @Test fun notReadyShowsNoHintAndEmptyListIsFine() {
        show(ChatUiState())
        rule.onNodeWithText("キャラクターを追加してください").assertDoesNotExist()
        rule.onNodeWithTag(ChatTags.INPUT).assertIsDisplayed()
    }

    @Test fun avatarNoticeShown() {
        rule.setContent { ChatScreenContent(base, callbacks, avatarNotice = "モデルを読み込めませんでした", avatarLayer = {}) }
        rule.onNodeWithText("モデルを読み込めませんでした").assertIsDisplayed()
    }
}
