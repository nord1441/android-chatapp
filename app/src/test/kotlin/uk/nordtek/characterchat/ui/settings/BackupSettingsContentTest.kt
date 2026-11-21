package uk.nordtek.characterchat.ui.settings

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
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
class BackupSettingsContentTest {
    @get:Rule val rule = createComposeRule()

    private val calls = mutableListOf<String>()
    private val cb = BackupSettingsCallbacks(
        onRequestEnable = { calls += "askEnable" },
        onConfirmEnable = { calls += "enable:$it" },
        onDismissEnable = { calls += "cancelEnable" },
        onDisable = { calls += "disable" },
        onSubmitDatabase = { calls += "db:$it" },
        onRecheckDatabase = { calls += "recheck" },
        onRetryFailed = { calls += "retry" },
        onOpenRestore = { calls += "restore" },
        onPullEnabledChange = { calls += "pull:$it" },
    )

    private fun show(state: BackupSettingsState) = rule.setContent { BackupSettingsContent(state, cb) }

    @Test fun switchIsDisabledWithoutADatabase() {
        show(BackupSettingsState())
        rule.onNodeWithText("会話をNotionにバックアップする").assertIsNotEnabled()
    }

    @Test fun switchIsDisabledWhileChecking() {
        show(BackupSettingsState(databaseId = "0123456789abcdef0123456789abcdef", status = BackupDbStatus.CHECKING))
        rule.onNodeWithText("会話をNotionにバックアップする").assertIsNotEnabled()
    }

    @Test fun switchOnlyAsksForConfirmation() {
        show(BackupSettingsState(databaseId = "0123456789abcdef0123456789abcdef"))
        rule.onNodeWithText("会話をNotionにバックアップする").assertIsEnabled().performClick()
        assertEquals(listOf("askEnable"), calls)
    }

    @Test fun switchOffIsImmediate() {
        show(BackupSettingsState(enabled = true, databaseId = "0123456789abcdef0123456789abcdef"))
        rule.onNodeWithText("会話をNotionにバックアップする").performClick()
        assertEquals(listOf("disable"), calls)
    }

    @Test fun dialogShowsTheFixedTextAndDefaultsToIncludingThePast() {
        show(BackupSettingsState(databaseId = "0123456789abcdef0123456789abcdef", confirmEnable = true))
        rule.onNodeWithText("会話の全文が、あなたの Notion のバックアップ用データベースに保存されます。AIはこのデータベースを読めません。").assertExists()
        rule.onNodeWithText("始める").performClick()
        assertEquals(listOf("enable:true"), calls)
    }

    @Test fun dialogChoiceCanExcludeThePast_andCancelChangesNothing() {
        show(BackupSettingsState(databaseId = "0123456789abcdef0123456789abcdef", confirmEnable = true))
        rule.onNodeWithText("過去の会話もバックアップする").performClick()
        rule.onNodeWithText("始める").performClick()
        rule.onNodeWithText("キャンセル").performClick()
        assertEquals(listOf("enable:false", "cancelEnable"), calls)
    }

    @Test fun sameAsMemoryDatabaseShowsAFixedMessage() {
        show(BackupSettingsState(sameAsMemoryDb = true))
        rule.onNodeWithText("このデータベースは記憶用に使われています。バックアップ用には別のデータベースを指定してください").performScrollTo().assertExists()
    }

    @Test fun submitAndRetryAreWired() {
        show(BackupSettingsState(databaseId = "0123456789abcdef0123456789abcdef", failed = 2))
        rule.onNodeWithText("データベースのURLまたはID").performScrollTo().performTextInput("abc")
        rule.onNodeWithText("保存して確認").performScrollTo().performClick()
        rule.onNodeWithText("失敗した会話を再試行").performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("db:abc", "retry"), calls)
    }

    @Test fun restoreButtonNeedsAReadyDatabase() {
        val id = "0123456789abcdef0123456789abcdef"
        show(BackupSettingsState(databaseId = id, status = BackupDbStatus.READY))
        rule.onNodeWithText("バックアップから復元").performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("restore"), calls)
    }

    @Test fun restoreButtonIsDisabledWithoutReadyStatusOrDatabase() {
        show(BackupSettingsState(databaseId = "0123456789abcdef0123456789abcdef", status = BackupDbStatus.TRANSIENT))
        rule.onNodeWithText("バックアップから復元").performScrollTo().assertIsNotEnabled()
    }

    private val dbId = "0123456789abcdef0123456789abcdef"

    @Test fun pullSwitchIsDisabledWhileBackupIsOff() {
        show(BackupSettingsState(enabled = false, databaseId = dbId, pullEnabled = true))
        rule.onNodeWithText("他の端末の会話を自動で取り込む").performScrollTo().assertIsNotEnabled()
    }

    @Test fun pullSwitchReportsTheNewValue() {
        show(BackupSettingsState(enabled = true, databaseId = dbId, pullEnabled = true))
        rule.onNodeWithText("他の端末の会話を自動で取り込む").performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("pull:false"), calls)
    }

    @Test fun pullStatusShowsNeverCheckedOrTheTime_andTheManualCount() {
        show(BackupSettingsState(enabled = true, databaseId = dbId))
        rule.onNodeWithText("まだ確認していません").performScrollTo().assertExists()
        rule.onNodeWithText("取り込める会話", substring = true).assertDoesNotExist()
    }

    @Test fun pullFailureIsShownAsAFixedMessage() {
        show(BackupSettingsState(enabled = true, databaseId = dbId, pullFailed = true))
        rule.onNodeWithText("他の端末の確認に失敗しました。次の確認でやり直します", substring = true).performScrollTo().assertExists()
    }

    @Test fun pullStatusWithTimeAndImportableCount() {
        show(BackupSettingsState(enabled = true, databaseId = dbId, lastCheckedAt = java.time.Instant.parse("2026-03-01T12:00:00Z"), importableCount = 2))
        rule.onNodeWithText("最後に確認: ", substring = true).performScrollTo().assertExists()
        rule.onNodeWithText("取り込める会話: 2 件", substring = true).performScrollTo().assertExists()
    }
}
