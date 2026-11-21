package uk.nordtek.characterchat.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import uk.nordtek.characterchat.chat.AttachmentRow
import uk.nordtek.characterchat.chat.NewAttachment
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
    private fun msg(id: Long, role: String, text: String) = MessageRow(id, 1, role, text, null, Instant.EPOCH, 0)
    private val base = ChatUiState(
        character = alice, characters = listOf(alice, bob), llm = LlmSelection(Provider.ANTHROPIC, "claude-x"), ready = true,
    )

    private val calls = mutableListOf<String>()
    private val callbacks = ChatCallbacks(
        onSend = { calls += "send" },
        onDraftChange = { calls += "draft:$it"; draftSink(it) },
        onAttachPressed = { open -> if (attachResult) open() },
        onRemovePhoto = { calls += "remove:$it" },
        onRetryWithoutPhotos = { calls += "retryNoPhotos" },
        onDismissNotice = { calls += "dismissNotice" },
        onRetry = { calls += "retry" },
        onOpenSessions = { calls += "sessions" },
        onOpenSettings = { calls += "settings" },
        onNewConversation = { calls += "new" },
        onSwitchCharacter = { calls += "char:$it" },
        onSwitchLlm = { calls += "llm:${it.model}" },
        onCopy = { calls += "copy:$it" },
        onReport = { calls += "report:$it" },
        onVoiceToggle = { calls += "voice" },
        onBranchEdit = { calls += "branch:$it" },
        onCancelBranch = { calls += "cancelBranch" },
    )

    private var draftSink: (String) -> Unit = {}
    private var attachResult = true

    /** Like the view model: the draft lives in the state and onDraftChange / onSend update it. */
    private fun show(initial: ChatUiState, choices: List<LlmSelection> = emptyList(), voiceActive: Boolean = false) = rule.setContent {
        var state by remember { mutableStateOf(initial) }
        draftSink = { state = state.copy(draftText = it) }
        val cb = remember { callbacks.copy(onSend = { calls += "send:${state.draftText}"; state = state.copy(draftText = "") }) }
        ChatScreenContent(state, cb, llmChoices = choices, voiceActive = voiceActive, avatarLayer = {})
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
        assertEquals("send:こんにちは", calls.last())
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

    // ---- photos ----

    private fun na(i: Int) = NewAttachment("p$i.jpg", "image/jpeg", 10, 10)

    @Test fun attachOpensCameraAndGalleryChoices() {
        show(base.copy(photosSupported = true))
        rule.onNodeWithText("カメラで撮る").assertDoesNotExist()
        rule.onNodeWithTag(ChatTags.ATTACH).performClick()
        rule.onNodeWithText("カメラで撮る").assertIsDisplayed()
        rule.onNodeWithText("ギャラリーから選ぶ").assertIsDisplayed()
    }

    @Test fun attachDisabledLooksDimmedAndShowsNotice() {
        attachResult = false
        show(base.copy(llm = LlmSelection(Provider.GEMINI, "g"), photosSupported = false, notice = ChatNotice.PHOTOS_UNSUPPORTED))
        rule.onNodeWithTag(ChatTags.ATTACH).performClick()
        rule.onNodeWithText("カメラで撮る").assertDoesNotExist()
        rule.onNodeWithText("いまのモデル（Gemini）は画像に対応していません").assertIsDisplayed()
    }

    @Test fun noticeTextsAndDismiss() {
        show(base.copy(notice = ChatNotice.PHOTOS_LIMIT))
        rule.onNodeWithText("写真は1回に4枚までです（最初の4枚を使います）").assertIsDisplayed()
        rule.onNodeWithContentDescription("エラーを閉じる").performClick()
        assertEquals(listOf("dismissNotice"), calls)
    }

    @Test fun draftPhotoRemoveCallsBack() {
        show(base.copy(draftPhotos = listOf(na(0), na(1))))
        rule.onNodeWithTag(ChatTags.draftPhoto(1)).assertIsDisplayed()
        rule.onNode(hasContentDescription("写真を外す") and hasAnyAncestor(hasTestTag(ChatTags.draftPhoto(1)))).performClick()
        assertEquals(listOf("remove:1"), calls)
    }

    @Test fun sendEnabledWithPhotoOnly() {
        show(base.copy(draftPhotos = listOf(na(0))))
        rule.onNodeWithContentDescription("送信").assertIsEnabled().performClick()
        assertEquals(listOf("send:"), calls)
    }

    @Test fun userBubbleShowsPhotos() {
        val atts = (0 until 3).map { AttachmentRow(it.toLong(), "p$it.jpg", "image/jpeg", 10, 10) }
        show(base.copy(messages = listOf(msg(1, "user", "見て").copy(attachments = atts))))
        rule.onAllNodesWithTag(ChatTags.BUBBLE_PHOTO).assertCountEquals(3)
        rule.onNodeWithTag(ChatTags.PHOTO_VIEWER).assertDoesNotExist()
        rule.onAllNodesWithTag(ChatTags.BUBBLE_PHOTO)[0].performClick()
        rule.onNodeWithTag(ChatTags.PHOTO_VIEWER).assertIsDisplayed()
    }

    @Test fun retryWithoutPhotosButtonShownWhenOffered() {
        show(base.copy(error = ChatError(LlmErrorKind.OTHER, "いまのモデルは画像に対応していないかもしれません", canRetry = true, canRetryWithoutPhotos = true)))
        rule.onNodeWithTag(ChatTags.RETRY_WITHOUT_PHOTOS).assertIsDisplayed()
        rule.onNodeWithText("写真なしで送り直す").performClick()
        assertEquals(listOf("retryNoPhotos"), calls)
    }

    @Test fun retryWithoutPhotosHiddenOtherwise() {
        show(base.copy(error = ChatError(null, "失敗", canRetry = true)))
        rule.onNodeWithTag(ChatTags.RETRY_WITHOUT_PHOTOS).assertDoesNotExist()
    }

    // ---- edit and branch ----

    @Test fun userBubbleMenuHasBranchEdit() {
        show(base.copy(messages = listOf(msg(1, "user", "自分"), msg(2, "assistant", "返事"))))
        rule.onNodeWithText("自分").performTouchInput { longClick() }
        rule.onNodeWithTag(ChatTags.BRANCH_EDIT).assertIsEnabled()
        rule.onNodeWithText("編集して分岐").performClick()
        assertEquals(listOf("branch:1"), calls)
        rule.onNodeWithText("返事").performTouchInput { longClick() }
        rule.onNodeWithText("コピー").assertIsDisplayed()
        rule.onNodeWithText("編集して分岐").assertDoesNotExist()
    }

    @Test fun branchEditDisabledWhileBusy() {
        show(base.copy(messages = listOf(msg(1, "user", "自分")), busy = true))
        rule.onNodeWithText("自分").performTouchInput { longClick() }
        rule.onNodeWithTag(ChatTags.BRANCH_EDIT).assertIsNotEnabled()
    }

    @Test fun branchBannerShownAndCancellable() {
        show(base)
        rule.onNodeWithTag(ChatTags.BRANCH_BANNER).assertDoesNotExist()
        rule.onNodeWithText("✎ 分岐して送信（元の会話は残ります）").assertDoesNotExist()
    }

    @Test fun branchBannerCancelCallsBack() {
        show(base.copy(messages = listOf(msg(1, "user", "自分")), draftText = "自分", branchFromMessageId = 1))
        rule.onNodeWithTag(ChatTags.BRANCH_BANNER).assertIsDisplayed()
        rule.onNodeWithText("✎ 分岐して送信（元の会話は残ります）").assertIsDisplayed()
        rule.onNodeWithTag(ChatTags.BRANCH_CANCEL).assertIsDisplayed()
        rule.onNodeWithContentDescription("分岐をやめる").performClick()
        assertEquals(listOf("cancelBranch"), calls)
    }
}
