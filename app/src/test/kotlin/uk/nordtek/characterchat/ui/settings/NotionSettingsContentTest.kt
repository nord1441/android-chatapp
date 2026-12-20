package uk.nordtek.characterchat.ui.settings

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NotionSettingsContentTest {
    @get:Rule val rule = createComposeRule()

    private val calls = mutableListOf<String>()
    private val cb = NotionSettingsCallbacks(
        onConnect = { calls += "connect" },
        onRequestLogout = { calls += "askLogout" },
        onConfirmLogout = { calls += "logout" },
        onDismissLogout = { calls += "cancelLogout" },
        onSubmitDatabase = { calls += "db:$it" },
        onRecheckDatabase = { calls += "recheck" },
        onRequestClearDatabase = { calls += "askClear" },
        onConfirmClearDatabase = { calls += "clear" },
        onDismissClearDatabase = { calls += "cancelClear" },
        onRetryFailed = { calls += "retry" },
    )

    private fun show(state: NotionSettingsState) = rule.setContent { NotionSettingsContent(state, cb) }

    @Test fun notConnectedOffersConnect() {
        show(NotionSettingsState(connection = NotionConnection.NO_SERVER))
        rule.onNodeWithText("未接続").assertExists()
        rule.onNodeWithText("Notionに接続").assertIsEnabled().performClick()
        assertEquals(listOf("connect"), calls)
    }

    @Test fun loggedOutServerAlsoOffersConnect() {
        show(NotionSettingsState(connection = NotionConnection.LOGGED_OUT))
        rule.onNodeWithText("Notionに接続").assertIsEnabled()
    }

    @Test fun connectIsDisabledWhileConnecting() {
        show(NotionSettingsState(connection = NotionConnection.NO_SERVER, connecting = true))
        rule.onNodeWithText("Notionに接続").assertIsNotEnabled()
    }

    @Test fun connectedShowsStatusAndLogoutAsksFirst() {
        show(NotionSettingsState(connection = NotionConnection.LOGGED_IN))
        rule.onNodeWithText("接続済み").assertExists()
        rule.onAllNodesWithText("Notionに接続").assertCountEquals(0)
        rule.onNodeWithText("ログアウト").performClick()
        assertEquals(listOf("askLogout"), calls)
    }

    @Test fun logoutConfirmDialog() {
        show(NotionSettingsState(connection = NotionConnection.LOGGED_IN, confirmLogout = true))
        rule.onNodeWithText("Notionからログアウトしますか？").assertExists()
        rule.onNodeWithText("キャンセル").performClick()
        assertEquals(listOf("cancelLogout"), calls)
    }

    @Test fun connectFailureNoticeIsFixedText() {
        show(NotionSettingsState(connection = NotionConnection.NO_SERVER, notice = NotionNotice.CONNECT_FAILED))
        rule.onNodeWithText("ログインを開始できませんでした").assertExists()
    }

    @Test fun permissionsAndProtectedColumnsAreExplained() {
        show(NotionSettingsState())
        rule.onNodeWithText("キャラクターは専用データベースの中だけで、検索と閲覧ができます。ページの作成・更新・移動・削除・構造の変更・コメントはできません。会話の記録はアプリが書き込みます。").assertExists()
        rule.onNodeWithText("データベースに「関連／担当者／ファイル／集計」型の列があっても、その列はAIから書き込めないよう保護されます。").assertExists()
    }

    @Test fun databaseInputErrorIsInline() {
        show(NotionSettingsState(dbInputError = true))
        rule.onNodeWithText("NotionのデータベースURLまたはIDを入力してください").assertExists()
    }

    @Test fun databaseInputIsHandedOverOnSave() {
        show(NotionSettingsState())
        rule.onNodeWithText("データベースのURLまたはID").performTextInput("https://www.notion.so/x-0123456789abcdef0123456789abcdef")
        rule.onNodeWithText("保存して確認").performScrollTo().performClick()
        assertEquals(listOf("db:https://www.notion.so/x-0123456789abcdef0123456789abcdef"), calls)
    }

    @Test fun savedDatabaseOffersRecheckAndConfirmedClear() {
        show(NotionSettingsState(databaseId = "0123456789abcdef0123456789abcdef", confirmClearDatabase = true))
        rule.onNodeWithText("現在のデータベース: 0123456789abcdef0123456789abcdef").assertExists()
        rule.onNodeWithText("データベースの設定を解除しますか？").assertExists()
        rule.onNodeWithText("もう一度確認").performScrollTo().performClick()
        rule.onNodeWithText("キャンセル").performClick()
        assertEquals(listOf("recheck", "cancelClear"), calls)
    }

    @Test fun unreadableBannerWithHint() {
        show(NotionSettingsState(dbStatus = DbStatus.UNREADABLE))
        rule.onNodeWithText("データベースの構造を読み取れませんでした").assertExists()
        rule.onNodeWithText("データベースがNotionの接続に共有されているか、アプリのバージョンが最新かを確認してください。").assertExists()
    }

    @Test fun otherStatuses() {
        show(NotionSettingsState(dbStatus = DbStatus.READY))
        rule.onNodeWithText("データベースを確認しました").assertExists()
    }

    @Test fun recordCountsAndRetry() {
        show(NotionSettingsState(pending = 3, failed = 2, retriedCount = 2))
        rule.onNodeWithText("送信待ち: 3 件").assertExists()
        rule.onNodeWithText("失敗: 2 件").assertExists()
        rule.onNodeWithText("2 件を再試行に回しました").assertExists()
        rule.onNodeWithText("失敗した記録を再試行").performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("retry"), calls)
    }

    @Test fun retryDisabledWithoutFailures() {
        show(NotionSettingsState(pending = 1, failed = 0))
        rule.onNodeWithText("失敗した記録を再試行").assertIsNotEnabled()
    }

    @Test fun sameAsBackupDatabaseShowsAFixedMessage() {
        show(NotionSettingsState(sameAsBackupDb = true))
        rule.onNodeWithText("このデータベースはバックアップ用に使われています。記憶用には別のデータベースを指定してください").performScrollTo().assertExists()
    }
}
