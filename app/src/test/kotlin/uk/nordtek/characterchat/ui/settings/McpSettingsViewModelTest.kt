package uk.nordtek.characterchat.ui.settings

import android.net.Uri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.mcp.McpAuth
import uk.nordtek.characterchat.mcp.McpServer
import uk.nordtek.characterchat.mcp.McpToolInfo
import uk.nordtek.characterchat.mcp.McpToolListing
import uk.nordtek.characterchat.mcp.SaveResult
import uk.nordtek.characterchat.memory.NotionServers

private class FakeMcpPort : McpSettingsPort {
    val list = MutableStateFlow<List<McpServer>>(emptyList())
    override val servers = list
    val log = mutableListOf<String>()
    val saved = mutableListOf<Pair<McpServer, String?>>()
    var cleared = false
    var saveError: Exception? = null
    var saveGate: CompletableDeferred<Unit>? = null
    var loggedIn = false
    var tokenStored = false
    var listing: McpToolListing = McpToolListing.Loaded(emptyList())
    var loginError: Exception? = null
    var toolError: Exception? = null
    var deleteError: Exception? = null

    override suspend fun save(server: McpServer, bearerToken: String?): SaveResult {
        saveGate?.await()
        saveError?.let { throw it }
        saved += server to bearerToken
        log += "save:${server.id}"
        list.value = list.value.filter { it.id != server.id } + server
        return SaveResult(cleared)
    }
    override suspend fun delete(serverId: String) {
        deleteError?.let { throw it }
        log += "delete:$serverId"; list.value = list.value.filter { it.id != serverId }
    }
    override suspend fun setEnabled(serverId: String, enabled: Boolean) {
        log += "enabled:$serverId:$enabled"
        list.value = list.value.map { if (it.id == serverId) it.copy(enabled = enabled) else it }
    }
    override suspend fun setToolEnabled(serverId: String, toolName: String, enabled: Boolean) {
        toolError?.let { throw it }
        log += "tool:$serverId:$toolName:$enabled"
        list.value = list.value.map {
            if (it.id == serverId) it.copy(disabledTools = if (enabled) it.disabledTools - toolName else it.disabledTools + toolName) else it
        }
    }
    override suspend fun listTools(server: McpServer): McpToolListing = listing
    override suspend fun beginLogin(server: McpServer): Uri {
        log += "login:${server.id}"
        loginError?.let { throw it }
        return Uri.parse("https://auth.example.com/authorize?x=1")
    }
    override suspend fun isLoggedIn(server: McpServer) = loggedIn
    override suspend fun hasBearerToken(server: McpServer) = tokenStored
    override suspend fun logout(serverId: String) { log += "logout:$serverId"; loggedIn = false }
    override fun isExcludedFromLlm(server: McpServer) = NotionServers.isExcludedFromLlm(server)
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class McpSettingsViewModelTest {
    private val port = FakeMcpPort()
    private lateinit var vm: McpSettingsViewModel

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        vm = McpSettingsViewModel(port, UnconfinedTestDispatcher())
    }

    @After fun tearDown() = Dispatchers.resetMain()

    private fun server(id: String, url: String = "https://example.com/mcp", auth: McpAuth = McpAuth.NONE, enabled: Boolean = true, disabled: Set<String> = emptySet()) =
        McpServer(id, id.uppercase(), url, auth, null, enabled, disabled)

    private val st get() = vm.state.value

    private fun fill(name: String, url: String, auth: McpAuth = McpAuth.NONE) {
        vm.openAdd(); vm.setName(name); vm.setUrl(url); vm.setAuth(auth)
    }

    // ---- list ----

    @Test fun listShowsHostAuthAndLoginStates() {
        port.loggedIn = true
        port.list.value = listOf(
            server("a", "https://api.example.com:8443/mcp", McpAuth.OAUTH),
            server("b", auth = McpAuth.BEARER),
            server("c"),
        )
        vm.refresh()
        val rows = st.rows.associateBy { it.id }
        assertTrue(st.loaded)
        assertEquals("api.example.com", rows.getValue("a").host)
        assertEquals(McpLoginState.LOGGED_IN, rows.getValue("a").login)
        assertEquals(McpLoginState.TOKEN_UNSET, rows.getValue("b").login)
        assertEquals(McpLoginState.NOT_NEEDED, rows.getValue("c").login)
        port.loggedIn = false; port.tokenStored = true
        vm.refresh() // ON_RESUME
        assertEquals(McpLoginState.LOGGED_OUT, st.rows.first { it.id == "a" }.login)
        assertEquals(McpLoginState.TOKEN_SET, st.rows.first { it.id == "b" }.login)
    }

    @Test fun emptyListIsLoadedAndEmpty() {
        assertTrue(st.loaded); assertTrue(st.rows.isEmpty())
    }

    @Test fun notionBadgesAndExclusionBadge() {
        port.list.value = listOf(
            server("notion", "https://mcp.notion.com/mcp", McpAuth.OAUTH),
            server("evil", "https://notion.evil.com/mcp"),
            server("plain"),
        )
        vm.refresh()
        val rows = st.rows.associateBy { it.id }
        assertTrue(rows.getValue("notion").isNotion); assertFalse(rows.getValue("notion").excludedFromLlm)
        assertTrue(rows.getValue("evil").excludedFromLlm); assertFalse(rows.getValue("evil").isNotion)
        assertFalse(rows.getValue("plain").excludedFromLlm)
    }

    @Test fun enabledSwitchGoesThroughThePort() {
        port.list.value = listOf(server("a"))
        vm.setEnabled("a", false)
        assertEquals(listOf("enabled:a:false"), port.log)
        assertFalse(st.rows.single().enabled)
    }

    // ---- add form ----

    @Test fun addGeneratesIdFromNameAndSavesTrimmed() {
        port.list.value = listOf(server("my-server"))
        fill("  My Server ", "  https://example.org/mcp  ")
        assertEquals("my-server-2", st.form!!.id)
        vm.save("")
        val (s, token) = port.saved.single()
        assertEquals(listOf("my-server-2", "My Server", "https://example.org/mcp", McpAuth.NONE), listOf(s.id, s.name, s.url, s.auth))
        assertNull(token); assertNull(s.bearerToken)
        assertNull(st.form)
        assertFalse(st.credentialsClearedDialog)
    }

    @Test fun japaneseNameFallsBackToServerId() {
        fill("天気", "https://example.org/mcp")
        assertEquals("server", st.form!!.id)
        vm.save("")
        assertEquals("server", port.saved.single().first.id)
    }

    @Test fun validationErrorsShownInlineAndNothingSaved() {
        fill("", "http://example.com")
        vm.save("")
        assertEquals(McpFormValidator.NameError.EMPTY, st.form!!.nameError)
        assertEquals(McpFormValidator.UrlError.INVALID, st.form!!.urlError)
        assertTrue(port.saved.isEmpty())
        vm.setName("x"); assertNull(st.form!!.nameError)
        vm.setUrl("https://ok.example"); assertNull(st.form!!.urlError)
    }

    @Test fun bearerTokenRequiredAndValidated() {
        fill("a", "https://example.com/mcp", McpAuth.BEARER)
        assertTrue(st.form!!.tokenRequired)
        vm.save("")
        assertEquals(McpFormValidator.TokenError.REQUIRED, st.form!!.tokenError)
        vm.save("bad token")
        assertEquals(McpFormValidator.TokenError.ILLEGAL_CHARACTER, st.form!!.tokenError)
        assertTrue(port.saved.isEmpty())
        vm.tokenEdited(); assertNull(st.form!!.tokenError)
        vm.save("  tok123 ")
        assertEquals("tok123", port.saved.single().second)
    }

    @Test fun tokenNeverAppearsInStateOrItsToString() {
        fill("a", "https://example.com/mcp", McpAuth.BEARER)
        vm.save("sup3r-s3cret")
        fill("b", "https://example.com/mcp", McpAuth.BEARER)
        vm.save("bad secret")
        assertFalse(st.toString().contains("sup3r-s3cret"))
        assertFalse(st.toString().contains("bad secret"))
        assertFalse(st.form.toString().contains("secret"))
    }

    @Test fun tokenIsIgnoredWhenAuthIsNotBearer() {
        fill("a", "https://example.com/mcp", McpAuth.OAUTH)
        vm.save("leftover")
        assertNull(port.saved.single().second)
    }

    @Test fun saveFailureShowsFixedErrorAndKeepsForm() {
        port.saveError = IllegalStateException("secret-in-message")
        fill("a", "https://example.com/mcp")
        vm.save("")
        assertTrue(st.form!!.saveFailed); assertFalse(st.form!!.saving)
        assertFalse(st.toString().contains("secret-in-message"))
    }

    @Test fun doubleSaveWhileSavingIsIgnored() {
        port.saveGate = CompletableDeferred()
        fill("a", "https://example.com/mcp")
        vm.save(""); vm.save("")
        port.saveGate!!.complete(Unit)
        assertEquals(1, port.saved.size)
    }

    // ---- Notion rules ----

    @Test fun secondNotionServerIsRefusedInline() {
        port.list.value = listOf(server("notion", "https://mcp.notion.com/mcp", McpAuth.OAUTH))
        fill("Notion 2", "https://mcp.notion.com/mcp", McpAuth.OAUTH)
        vm.save("")
        assertEquals(McpFormValidator.UrlError.NOTION_DUPLICATE, st.form!!.urlError)
        assertTrue(port.saved.isEmpty())
    }

    @Test fun editingAnotherServerIntoNotionIsRefused() {
        port.list.value = listOf(server("notion", "https://mcp.notion.com/mcp", McpAuth.OAUTH), server("other"))
        vm.openEdit("other")
        vm.setUrl("https://mcp.notion.com/mcp")
        vm.save("")
        assertEquals(McpFormValidator.UrlError.NOTION_DUPLICATE, st.form!!.urlError)
        assertTrue(port.saved.isEmpty())
    }

    @Test fun editingTheNotionServerItselfIsAllowed() {
        port.list.value = listOf(server("notion", "https://mcp.notion.com/mcp", McpAuth.OAUTH))
        vm.openEdit("notion")
        vm.setName("Mein Notion")
        vm.save("")
        assertEquals("Mein Notion", port.saved.single().first.name)
    }

    @Test fun hostContainingNotionAsksFirstThenSaves() {
        fill("n", "https://notion.evil.com/mcp")
        assertTrue(st.form!!.excludedFromLlm) // live hint while typing
        vm.save("")
        assertTrue(st.form!!.showNotionWarning)
        assertTrue(port.saved.isEmpty())
        vm.dismissNotionWarning()
        assertFalse(st.form!!.showNotionWarning)
        vm.save("", warningAccepted = true)
        assertEquals("n", port.saved.single().first.id)
        assertNull(st.form)
    }

    @Test fun notionHostDialogOnlyWhenNewOrOriginChanged() {
        port.list.value = listOf(server("n", "https://notion.evil.com/mcp"))
        vm.openEdit("n")
        vm.setName("Renamed")
        vm.save("")
        assertEquals("Renamed", port.saved.single().first.name) // already excluded, same origin: no dialog
        vm.openEdit("n")
        vm.setUrl("https://notion.other.com/mcp")
        vm.save("")
        assertTrue(st.form!!.showNotionWarning) // origin changed
    }

    @Test fun credentialsInUrlRefusedInlineAndQuerySecretWarnsWithoutBlocking() {
        fill("a", "https://u:p@example.com/mcp")
        vm.save("")
        assertEquals(McpFormValidator.UrlError.HAS_CREDENTIALS, st.form!!.urlError)
        assertTrue(port.saved.isEmpty())
        vm.setUrl("https://example.com/mcp?token=abc")
        assertTrue(st.form!!.urlSecretWarning)
        vm.save("")
        assertEquals(1, port.saved.size) // non-blocking
        vm.openAdd(); vm.setName("b"); vm.setUrl("https://example.com/mcp?page=2")
        assertFalse(st.form!!.urlSecretWarning)
    }

    @Test fun exactNotionUrlDoesNotWarn() {
        fill("n", "https://mcp.notion.com/mcp", McpAuth.OAUTH)
        vm.save("")
        assertEquals(1, port.saved.size)
    }

    // ---- edit / credentials ----

    @Test fun editKeepsIdAndDisabledToolsAndEmptyTokenKeepsExisting() {
        port.tokenStored = true
        port.list.value = listOf(server("s", auth = McpAuth.BEARER, disabled = setOf("t1")))
        vm.openEdit("s")
        assertEquals("s", st.form!!.id); assertEquals("s", st.form!!.editingId)
        assertFalse(st.form!!.tokenRequired)
        vm.setName("Renamed Server") // id must not follow the name
        assertEquals("s", st.form!!.id)
        vm.setUrl("https://example.com/other/path") // same origin
        assertFalse(st.form!!.tokenRequired)
        vm.save("")
        val (saved, token) = port.saved.single()
        assertEquals("s", saved.id); assertEquals(setOf("t1"), saved.disabledTools); assertNull(token)
    }

    @Test fun originChangeOnBearerRequiresNewToken() {
        port.tokenStored = true
        port.list.value = listOf(server("s", auth = McpAuth.BEARER))
        vm.openEdit("s")
        vm.setUrl("https://evil.example.net/mcp")
        assertTrue(st.form!!.tokenRequired); assertTrue(st.form!!.tokenReset)
        vm.save("")
        assertEquals(McpFormValidator.TokenError.REQUIRED, st.form!!.tokenError)
        assertTrue(port.saved.isEmpty())
        vm.save("newtoken")
        assertEquals("newtoken", port.saved.single().second)
    }

    @Test fun switchingToBearerRequiresToken() {
        port.list.value = listOf(server("s"))
        vm.openEdit("s")
        vm.setAuth(McpAuth.BEARER)
        assertTrue(st.form!!.tokenRequired)
        vm.save("")
        assertEquals(McpFormValidator.TokenError.REQUIRED, st.form!!.tokenError)
        vm.setAuth(McpAuth.NONE)
        assertFalse(st.form!!.tokenRequired)
    }

    @Test fun credentialsClearedShowsDialog() {
        port.cleared = true
        port.list.value = listOf(server("s", auth = McpAuth.OAUTH))
        vm.openEdit("s")
        vm.setUrl("https://other.example.org/mcp")
        vm.save("")
        assertTrue(st.credentialsClearedDialog)
        vm.dismissCredentialsCleared()
        assertFalse(st.credentialsClearedDialog)
    }

    @Test fun closeFormDiscards() {
        fill("a", "https://example.com/mcp")
        vm.closeForm()
        assertNull(st.form)
    }

    // ---- login / logout / delete ----

    @Test fun loginOpensCustomTabUrlOnlyForOAuth() = runBlocking {
        port.list.value = listOf(server("o", auth = McpAuth.OAUTH), server("n"))
        vm.login("n")
        assertTrue(port.log.isEmpty())
        vm.login("o")
        assertEquals("https://auth.example.com/authorize?x=1", vm.openLogin.first().toString())
    }

    @Test fun loginFailureIsAFixedNotice() {
        port.loginError = IllegalStateException("token=abc")
        port.list.value = listOf(server("o", auth = McpAuth.OAUTH))
        vm.login("o")
        assertEquals(McpNotice.LOGIN_FAILED, st.notice)
        assertFalse(st.toString().contains("abc"))
        vm.noticeShown(); assertNull(st.notice)
    }

    @Test fun logoutAsksFirst() {
        port.loggedIn = true
        port.list.value = listOf(server("o", auth = McpAuth.OAUTH))
        vm.refresh()
        vm.requestLogout("o")
        assertEquals("o", st.confirmLogout?.id); assertTrue(port.log.isEmpty())
        vm.dismissLogout(); assertNull(st.confirmLogout)
        vm.requestLogout("o"); vm.confirmLogout()
        assertEquals(listOf("logout:o"), port.log)
        assertEquals(McpLoginState.LOGGED_OUT, st.rows.single().login)
    }

    @Test fun deleteAsksFirst() {
        port.list.value = listOf(server("a"), server("b"))
        vm.requestDelete("a")
        assertEquals("A", st.confirmDelete?.name); assertTrue(port.log.isEmpty())
        vm.dismissDelete(); assertTrue(port.log.isEmpty())
        vm.requestDelete("a"); vm.confirmDelete()
        assertEquals(listOf("delete:a"), port.log)
        assertEquals(listOf("b"), st.rows.map { it.id })
        assertNull(st.confirmDelete)
    }

    @Test fun deleteFailureIsAFixedNotice() {
        port.deleteError = RuntimeException("db path /x")
        port.list.value = listOf(server("a"))
        vm.requestDelete("a"); vm.confirmDelete()
        assertEquals(McpNotice.ACTION_FAILED, st.notice)
        assertEquals(1, st.rows.size)
    }

    @Test fun deletingTheServerBeingToolsViewedClosesIt() {
        port.list.value = listOf(server("a"))
        port.listing = McpToolListing.Loaded(listOf(McpToolInfo("t", "d")))
        vm.openTools("a")
        vm.requestDelete("a"); vm.confirmDelete()
        assertNull(st.tools)
    }

    // ---- tools ----

    @Test fun toolsLoadedWithToggleState() {
        port.list.value = listOf(server("a", disabled = setOf("off")))
        port.listing = McpToolListing.Loaded(listOf(McpToolInfo("on", "does things"), McpToolInfo("off", "x")))
        vm.openTools("a")
        assertEquals(McpToolsStatus.LOADED, st.tools!!.status)
        assertEquals(listOf(true, false), st.tools!!.tools.map { it.enabled })
        vm.setToolEnabled("off", true)
        assertEquals(listOf("tool:a:off:true"), port.log)
        assertEquals(listOf(true, true), st.tools!!.tools.map { it.enabled })
    }

    @Test fun toolsEmptyAndErrorKinds() {
        port.list.value = listOf(server("a"))
        vm.openTools("a")
        assertEquals(McpToolsStatus.EMPTY, st.tools!!.status)
        port.listing = McpToolListing.Failed(McpToolListing.Kind.UNAUTHORIZED)
        vm.openTools("a"); assertEquals(McpToolsStatus.UNAUTHORIZED, st.tools!!.status)
        port.listing = McpToolListing.Failed(McpToolListing.Kind.TIMEOUT)
        vm.openTools("a"); assertEquals(McpToolsStatus.TIMEOUT, st.tools!!.status)
        port.listing = McpToolListing.Failed(McpToolListing.Kind.FAILED)
        vm.openTools("a"); assertEquals(McpToolsStatus.ERROR, st.tools!!.status)
        vm.closeTools(); assertNull(st.tools)
    }

    @Test fun loadingStateWhileListing() {
        // a listing that never completes
        val gate = CompletableDeferred<McpToolListing>()
        val slow = object : McpSettingsPort by port {
            override suspend fun listTools(server: McpServer) = gate.await()
        }
        val v = McpSettingsViewModel(slow, UnconfinedTestDispatcher())
        port.list.value = listOf(server("a"))
        v.openTools("a")
        assertEquals(McpToolsStatus.LOADING, v.state.value.tools!!.status)
        gate.complete(McpToolListing.Loaded(listOf(McpToolInfo("t", ""))))
        assertEquals(McpToolsStatus.LOADED, v.state.value.tools!!.status)
    }

    @Test fun notionToolsAreFixedAndReadOnly() {
        port.list.value = listOf(server("notion", "https://mcp.notion.com/mcp", McpAuth.OAUTH))
        port.listing = McpToolListing.Fixed(listOf("notion-fetch", "notion-search"))
        vm.openTools("notion")
        assertEquals(McpToolsStatus.FIXED, st.tools!!.status)
        vm.setToolEnabled("notion-fetch", false) // ignored
        assertTrue(port.log.isEmpty())
    }

    @Test fun toolTextIsSanitizedAndTruncated() {
        port.list.value = listOf(server("a"))
        val nasty = "<b>bold</b> [link](http://x) ‮\n\t" + "あ".repeat(200)
        port.listing = McpToolListing.Loaded(listOf(McpToolInfo("t‮name", nasty)))
        vm.openTools("a")
        val row = st.tools!!.tools.single()
        assertEquals("t name", row.displayName)
        assertEquals("t‮name", row.name)
        assertTrue(row.description.startsWith("<b>bold</b> [link](http://x) あ")) // markup kept as literal text
        assertFalse(row.description.contains('‮')); assertFalse(row.description.contains('\n'))
        assertTrue(row.description.length <= McpToolText.DESCRIPTION_MAX + 1)
        assertTrue(row.description.endsWith("…"))
    }

    @Test fun truncationDoesNotSplitSurrogatePairs() {
        val s = "a".repeat(119) + "😀😀"
        val out = McpToolText.description(s)
        assertEquals("a".repeat(119) + "…", out)
        assertNotNull(out)
    }

    @Test fun toolToggleFailureIsAFixedNotice() {
        port.list.value = listOf(server("a"))
        port.listing = McpToolListing.Loaded(listOf(McpToolInfo("t", "")))
        vm.openTools("a")
        port.toolError = RuntimeException("boom")
        vm.setToolEnabled("t", false)
        assertEquals(McpNotice.ACTION_FAILED, st.notice)
        assertTrue(st.tools!!.tools.single().enabled)
    }
}
