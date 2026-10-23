package uk.nordtek.characterchat.ui.settings

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode
import uk.nordtek.characterchat.mcp.McpAuth

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class McpSettingsContentTest {
    @get:Rule val rule = createComposeRule()

    private val calls = mutableListOf<String>()
    private val cb = McpSettingsCallbacks(
        onBack = { calls += "back" },
        onAdd = { calls += "add" },
        onEdit = { calls += "edit:$it" },
        onSetEnabled = { id, v -> calls += "enabled:$id:$v" },
        onViewTools = { calls += "tools:$it" },
        onLogin = { calls += "login:$it" },
        onRequestLogout = { calls += "askLogout:$it" },
        onConfirmLogout = { calls += "logout" },
        onDismissLogout = { calls += "cancelLogout" },
        onRequestDelete = { calls += "askDelete:$it" },
        onConfirmDelete = { calls += "delete" },
        onDismissDelete = { calls += "cancelDelete" },
        onDismissCredentialsCleared = { calls += "clearedOk" },
        onCloseForm = { calls += "closeForm" },
        onNameChange = { calls += "name:$it" },
        onUrlChange = { calls += "url:$it" },
        onAuthChange = { calls += "auth:$it" },
        onSave = { t, w -> calls += "save:$t:$w" },
        onDismissNotionWarning = { calls += "cancelWarning" },
        onTokenEdited = { calls += "tokenEdited" },
        onToolToggle = { n, v -> calls += "tool:$n:$v" },
        onCloseTools = { calls += "closeTools" },
    )

    private fun show(state: McpSettingsState) = rule.setContent { McpSettingsContent(state, cb) }

    private fun row(
        id: String, name: String = id, auth: McpAuth = McpAuth.NONE, login: McpLoginState = McpLoginState.NOT_NEEDED,
        enabled: Boolean = true, excluded: Boolean = false, notion: Boolean = false,
    ) = McpServerRow(id, name, "$id.example.com", auth, enabled, login, excluded, notion)

    // ---- list ----

    @Test fun emptyStateAndFab() {
        show(McpSettingsState(loaded = true))
        rule.onNodeWithText("MCPサーバーが登録されていません。「サーバーを追加」から登録できます。").assertExists()
        rule.onNodeWithText("サーバーを追加").assertIsEnabled().performClick()
        assertEquals(listOf("add"), calls)
    }

    @Test fun notYetLoadedShowsNoEmptyText() {
        show(McpSettingsState(loaded = false))
        rule.onAllNodesWithText("MCPサーバーが登録されていません。「サーバーを追加」から登録できます。").assertCountEquals(0)
    }

    @Test fun rowsShowHostAuthAndLoginStates() {
        show(McpSettingsState(loaded = true, rows = listOf(
            row("a", auth = McpAuth.OAUTH, login = McpLoginState.LOGGED_IN),
            row("b", auth = McpAuth.OAUTH, login = McpLoginState.LOGGED_OUT),
            row("c", auth = McpAuth.BEARER, login = McpLoginState.TOKEN_SET),
            row("d", auth = McpAuth.BEARER, login = McpLoginState.TOKEN_UNSET),
        )))
        rule.onNodeWithText("a.example.com · OAuth").assertExists()
        rule.onNodeWithText("ログイン済み").assertExists()
        rule.onNodeWithText("未ログイン").assertExists()
        rule.onNodeWithText("トークン設定済み").assertExists()
        rule.onNodeWithText("トークン未設定").assertExists()
    }

    @Test fun noAuthRowShowsNoLoginLine() {
        show(McpSettingsState(loaded = true, rows = listOf(row("e"))))
        rule.onNodeWithText("e.example.com · なし").assertExists()
        rule.onAllNodesWithText("未ログイン").assertCountEquals(0)
    }

    @Test fun badgesForExcludedAndNotionServers() {
        show(McpSettingsState(loaded = true, rows = listOf(row("evil", excluded = true), row("notion", auth = McpAuth.OAUTH, login = McpLoginState.LOGGED_IN, notion = true))))
        rule.onNodeWithText("AIから使えない").assertExists()
        rule.onNodeWithText("Notion").assertExists()
    }

    @Test fun enabledSwitchReportsToggle() {
        show(McpSettingsState(loaded = true, rows = listOf(row("a", enabled = true))))
        rule.onNodeWithTag(McpTags.rowSwitch("a")).performClick()
        assertEquals(listOf("enabled:a:false"), calls)
        rule.onNodeWithContentDescription("aを有効にする").assertExists()
    }

    @Test fun overflowMenuForOAuthLoggedOutOffersLogin() {
        show(McpSettingsState(loaded = true, rows = listOf(row("a", auth = McpAuth.OAUTH, login = McpLoginState.LOGGED_OUT))))
        rule.onNodeWithContentDescription("aの操作メニュー").performClick()
        rule.onNodeWithText("編集").assertExists()
        rule.onNodeWithText("ツールを見る").assertExists()
        rule.onAllNodesWithText("ログアウト").assertCountEquals(0)
        rule.onNodeWithText("削除").assertExists()
        rule.onNodeWithText("ログイン").performClick()
        assertEquals(listOf("login:a"), calls)
    }

    @Test fun overflowMenuForLoggedInOffersLogoutThatAsks() {
        show(McpSettingsState(loaded = true, rows = listOf(row("a", auth = McpAuth.OAUTH, login = McpLoginState.LOGGED_IN))))
        rule.onNodeWithContentDescription("aの操作メニュー").performClick()
        rule.onNodeWithText("ログアウト").performClick()
        assertEquals(listOf("askLogout:a"), calls)
    }

    @Test fun overflowMenuOfNonOAuthHasNoLoginOrLogout() {
        show(McpSettingsState(loaded = true, rows = listOf(row("a", auth = McpAuth.BEARER, login = McpLoginState.TOKEN_SET))))
        rule.onNodeWithContentDescription("aの操作メニュー").performClick()
        rule.onAllNodesWithText("ログイン").assertCountEquals(0)
        rule.onAllNodesWithText("ログアウト").assertCountEquals(0)
        rule.onNodeWithText("編集").performClick()
        assertEquals(listOf("edit:a"), calls)
    }

    @Test fun deleteAndToolsFromMenu() {
        show(McpSettingsState(loaded = true, rows = listOf(row("a"))))
        rule.onNodeWithContentDescription("aの操作メニュー").performClick()
        rule.onNodeWithText("ツールを見る").performClick()
        rule.onNodeWithContentDescription("aの操作メニュー").performClick()
        rule.onNodeWithText("削除").performClick()
        assertEquals(listOf("tools:a", "askDelete:a"), calls)
    }

    @Test fun deleteConfirmDialog() {
        show(McpSettingsState(loaded = true, rows = listOf(row("a")), confirmDelete = McpPendingServer("a", "My Server")))
        rule.onNodeWithText("「My Server」を削除しますか？").assertExists()
        rule.onNodeWithText("保存済みの認証情報も一緒に削除されます。").assertExists()
        rule.onNodeWithText("キャンセル").performClick()
        rule.onNodeWithText("削除").performClick()
        assertEquals(listOf("cancelDelete", "delete"), calls)
    }

    @Test fun logoutConfirmDialog() {
        show(McpSettingsState(loaded = true, rows = listOf(row("a")), confirmLogout = McpPendingServer("a", "S")))
        rule.onNodeWithText("「S」からログアウトしますか？").assertExists()
        rule.onNodeWithText("ログアウト").performClick()
        assertEquals(listOf("logout"), calls)
    }

    @Test fun credentialsClearedDialog() {
        show(McpSettingsState(loaded = true, credentialsClearedDialog = true))
        rule.onNodeWithText("接続先またはログイン方式が変わったため、保存済みの認証情報を削除しました。もう一度ログインしてください。").assertExists()
        rule.onNodeWithText("OK").performClick()
        assertEquals(listOf("clearedOk"), calls)
    }

    // ---- form ----

    private fun form(f: McpFormState = McpFormState(editingId = null, id = "server")) = McpSettingsState(loaded = true, form = f)

    @Test fun addFormShowsGeneratedIdAndNoTokenFieldForNone() {
        show(form(McpFormState(editingId = null, id = "my-server", name = "My Server")))
        rule.onNodeWithText("サーバーを追加").assertExists()
        rule.onNodeWithText("サーバーID: my-server").assertExists()
        rule.onAllNodesWithText("（作成後は変更できません）", substring = true).assertCountEquals(0)
        rule.onAllNodesWithText("Bearerトークン").assertCountEquals(1) // only the auth radio
        rule.onAllNodesWithTag(McpTags.TOKEN).assertCountEquals(0)
    }

    @Test fun editFormShowsIdAsImmutable() {
        show(form(McpFormState(editingId = "abc", id = "abc", name = "n")))
        rule.onNodeWithText("サーバーを編集").assertExists()
        rule.onNodeWithText("サーバーID: abc（作成後は変更できません）").assertExists()
    }

    @Test fun inlineErrorsInJapanese() {
        show(form(McpFormState(
            editingId = null, id = "server",
            nameError = McpFormValidator.NameError.TOO_LONG, urlError = McpFormValidator.UrlError.INVALID,
        )))
        rule.onNodeWithText("名前は40文字以内にしてください").assertExists()
        rule.onNodeWithText("URLはhttps://で始まる必要があります（localhost・127.0.0.1・10.0.2.2のみhttpも可）").assertExists()
    }

    @Test fun credentialsInUrlErrorAndQuerySecretWarningTexts() {
        show(form(McpFormState(editingId = null, id = "server", urlError = McpFormValidator.UrlError.HAS_CREDENTIALS, urlSecretWarning = true)))
        rule.onNodeWithText("URLにユーザー名やパスワードを含めないでください").assertExists()
        rule.onNodeWithText("URLに認証情報が含まれているようです。Bearerトークン欄を使う方が安全です").assertExists()
    }

    @Test fun notionDuplicateErrorText() {
        show(form(McpFormState(editingId = null, id = "server", urlError = McpFormValidator.UrlError.NOTION_DUPLICATE)))
        rule.onNodeWithText("Notionは1つだけ登録できます（Notion設定から接続してください）").assertExists()
    }

    @Test fun excludedHostHintIsPersistent() {
        show(form(McpFormState(editingId = null, id = "server", excludedFromLlm = true)))
        rule.onNodeWithText("このサーバーはホスト名にnotionを含むため、AIからは使えません").assertExists()
    }

    @Test fun formCallbacks() {
        show(form())
        rule.onNodeWithTag(McpTags.NAME).performTextInput("x")
        rule.onNodeWithTag(McpTags.URL).performTextInput("h")
        rule.onNodeWithText("OAuth").performClick()
        rule.onNodeWithText("保存").performScrollTo().performClick()
        assertTrue(calls.toString(), calls.containsAll(listOf("name:x", "url:h", "auth:OAUTH", "save::false")))
    }

    @Test fun bearerTokenIsMaskedWithShowHide() {
        show(form(McpFormState(editingId = null, id = "server", auth = McpAuth.BEARER, tokenRequired = true)))
        rule.onNodeWithTag(McpTags.TOKEN).performTextInput("s3cret")
        // masked: the plain text is not in the semantics Text; only bullets are
        rule.onAllNodesWithText("s3cret").assertCountEquals(0)
        assertTrue(calls.contains("tokenEdited"))
        rule.onNodeWithContentDescription("トークンを表示する").performScrollTo().performClick()
        rule.onNodeWithContentDescription("トークンを隠す").assertExists()
        rule.onNodeWithText("保存").performScrollTo().performClick()
        assertEquals("save:s3cret:false", calls.last())
    }

    @Test fun tokenErrorShown() {
        show(form(McpFormState(editingId = null, id = "server", auth = McpAuth.BEARER, tokenRequired = true, tokenError = McpFormValidator.TokenError.REQUIRED)))
        rule.onNodeWithText("トークンを入力してください").assertExists()
    }

    @Test fun editBearerKeepHintAndResetHint() {
        show(form(McpFormState(editingId = "s", id = "s", auth = McpAuth.BEARER)))
        rule.onNodeWithText("空欄のままにすると、保存済みのトークンをそのまま使います").assertExists()
    }

    @Test fun editBearerAfterOriginChangeShowsResetHintNotKeepHint() {
        show(form(McpFormState(editingId = "s", id = "s", auth = McpAuth.BEARER, tokenRequired = true, tokenReset = true)))
        rule.onNodeWithText("接続先またはログイン方式を変更したため、トークンの再入力が必要です").assertExists()
        rule.onAllNodesWithText("空欄のままにすると、保存済みのトークンをそのまま使います").assertCountEquals(0)
    }

    @Test fun saveDisabledWhileSavingAndFailureShown() {
        show(form(McpFormState(editingId = null, id = "server", saving = true, saveFailed = true)))
        rule.onNodeWithText("保存").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("保存できませんでした。もう一度お試しください。").assertExists()
    }

    @Test fun notionWarningDialogSavesWithAcceptance() {
        show(form(McpFormState(editingId = null, id = "server", auth = McpAuth.BEARER, showNotionWarning = true)))
        rule.onNodeWithText("AIから使えないサーバーです").assertExists()
        rule.onNodeWithText("このまま保存").performClick()
        assertEquals("save::true", calls.last())
    }

    @Test fun notionWarningDialogCancel() {
        show(form(McpFormState(editingId = null, id = "server", showNotionWarning = true)))
        rule.onNodeWithText("キャンセル").performClick()
        assertEquals(listOf("cancelWarning"), calls)
    }

    // ---- tools ----

    private fun tools(t: McpToolsState) = McpSettingsState(loaded = true, tools = t)

    @Test fun toolsLoading() {
        show(tools(McpToolsState("a", "Srv")))
        rule.onNodeWithText("Srvのツール").assertExists()
        rule.onNodeWithText("ツールを読み込み中…").assertExists()
    }

    @Test fun toolsErrorTextsAreFixed() {
        show(tools(McpToolsState("a", "Srv", McpToolsStatus.ERROR)))
        rule.onNodeWithText("サーバーからツールを取得できませんでした。").assertExists()
    }

    @Test fun toolsUnauthorized() {
        show(tools(McpToolsState("a", "S", McpToolsStatus.UNAUTHORIZED)))
        rule.onNodeWithText("ログインが必要です。ログインしてからもう一度お試しください。").assertExists()
    }

    @Test fun toolsTimeout() {
        show(tools(McpToolsState("a", "S", McpToolsStatus.TIMEOUT)))
        rule.onNodeWithText("サーバーから応答がありませんでした。").assertExists()
    }

    @Test fun toolsEmpty() {
        show(tools(McpToolsState("a", "S", McpToolsStatus.EMPTY)))
        rule.onNodeWithText("このサーバーにはツールがありません。").assertExists()
    }

    @Test fun toolListShowsNameDescriptionAndToggles() {
        show(tools(McpToolsState("a", "Srv", McpToolsStatus.LOADED, listOf(
            McpToolRow("search", "search", "Searches things", true),
            McpToolRow("danger", "danger", "", false),
        ))))
        rule.onNodeWithText("search").assertExists()
        rule.onNodeWithText("Searches things").assertExists()
        rule.onNodeWithTag(McpTags.toolSwitch("danger")).performClick()
        assertEquals(listOf("tool:danger:true"), calls)
        rule.onNodeWithContentDescription("searchを有効にする").assertExists()
    }

    @Test fun markupInDescriptionIsShownLiterally() {
        show(tools(McpToolsState("a", "Srv", McpToolsStatus.LOADED, listOf(McpToolRow("t", "t", "<b>bold</b> [x](http://evil)", true)))))
        rule.onNodeWithText("<b>bold</b> [x](http://evil)").assertExists()
    }

    @Test fun notionToolsAreReadOnlyWithNote() {
        show(tools(McpToolsState("n", "Notion", McpToolsStatus.FIXED, listOf(McpToolRow("notion-search", "notion-search", "", true), McpToolRow("notion-fetch", "notion-fetch", "", true)))))
        rule.onNodeWithText("Notionのツールは安全のため固定されています").assertExists()
        rule.onNodeWithText("notion-search").assertExists()
        rule.onNodeWithTag(McpTags.toolSwitch("notion-search")).assertDoesNotExist()
    }

    @Test fun backFromToolsAndForm() {
        show(tools(McpToolsState("a", "S", McpToolsStatus.EMPTY)))
        rule.onNodeWithContentDescription("戻る").performClick()
        assertEquals(listOf("closeTools"), calls)
    }

    @Test fun backFromForm() {
        show(form())
        rule.onNodeWithContentDescription("戻る").performClick()
        assertEquals(listOf("closeForm"), calls)
    }
}
