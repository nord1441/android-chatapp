package uk.nordtek.characterchat.ui.settings

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import uk.nordtek.characterchat.mcp.McpAuth
import uk.nordtek.characterchat.mcp.McpOrigin
import uk.nordtek.characterchat.mcp.McpServer
import uk.nordtek.characterchat.mcp.McpToolListing
import uk.nordtek.characterchat.memory.NotionAccess

/** What the list shows about a server's login. */
enum class McpLoginState { NOT_NEEDED, LOGGED_IN, LOGGED_OUT, TOKEN_SET, TOKEN_UNSET }

/** One list row. Holds no credentials. */
data class McpServerRow(
    val id: String,
    val name: String,
    val host: String,
    val auth: McpAuth,
    val enabled: Boolean,
    val login: McpLoginState,
    /** The LLM can never reach this server (host contains "notion" but is not the exact Notion MCP URL). */
    val excludedFromLlm: Boolean,
    /** The (single) policy-wrapped Notion server. */
    val isNotion: Boolean,
)

/**
 * The add/edit form. The bearer token is NOT part of this state: it lives in the composable's non-saveable
 * `remember` and is handed to [McpSettingsViewModel.save] once.
 */
data class McpFormState(
    /** Id of the server being edited, null when adding. Immutable. */
    val editingId: String?,
    /** Shown read-only: the real id when editing, the preview of the generated one when adding. */
    val id: String,
    val name: String = "",
    val url: String = "",
    val auth: McpAuth = McpAuth.NONE,
    val enabled: Boolean = true,
    val nameError: McpFormValidator.NameError? = null,
    val urlError: McpFormValidator.UrlError? = null,
    val tokenError: McpFormValidator.TokenError? = null,
    /** A (new) token must be typed: there is none to keep. */
    val tokenRequired: Boolean = false,
    /** Editing a bearer server: its origin or auth type changed, so the stored token will be dropped. */
    val tokenReset: Boolean = false,
    val saving: Boolean = false,
    /** The URL host contains "notion" but is not the Notion MCP URL: ask before saving. */
    val showNotionWarning: Boolean = false,
    val saveFailed: Boolean = false,
    /** Edit mode: the URL currently being typed would be excluded from the LLM (persistent hint). */
    val excludedFromLlm: Boolean = false,
    /** The URL's query string has a secret-looking key (non-blocking warning). */
    val urlSecretWarning: Boolean = false,
)

enum class McpToolsStatus { LOADING, UNAUTHORIZED, TIMEOUT, ERROR, EMPTY, LOADED, FIXED }

/** [name] is the real tool name (used for the toggle); [displayName] / [description] are sanitized plain text. */
data class McpToolRow(val name: String, val displayName: String, val description: String, val enabled: Boolean)

data class McpToolsState(
    val serverId: String,
    val serverName: String,
    val status: McpToolsStatus = McpToolsStatus.LOADING,
    val tools: List<McpToolRow> = emptyList(),
)

data class McpPendingServer(val id: String, val name: String)

enum class McpNotice { LOGIN_FAILED, ACTION_FAILED }

data class McpSettingsState(
    val loaded: Boolean = false,
    val rows: List<McpServerRow> = emptyList(),
    val form: McpFormState? = null,
    val tools: McpToolsState? = null,
    val confirmDelete: McpPendingServer? = null,
    val confirmLogout: McpPendingServer? = null,
    /** Show 「保存済みの認証情報を削除しました」. */
    val credentialsClearedDialog: Boolean = false,
    val notice: McpNotice? = null,
)

class McpSettingsViewModel(
    private val port: McpSettingsPort,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : ViewModel() {
    private val _state = MutableStateFlow(McpSettingsState())
    val state: StateFlow<McpSettingsState> = _state.asStateFlow()

    private val _openLogin = Channel<Uri>(Channel.BUFFERED)
    /** Authorization URLs to open in a Custom Tab (collected by the screen). */
    val openLogin: Flow<Uri> = _openLogin.receiveAsFlow()

    @Volatile private var servers: List<McpServer> = emptyList()
    private var toolsJob: Job? = null
    private var saveJob: Job? = null
    /** The server the open form edits, as it was when the form opened. */
    private var original: McpServer? = null
    private var originalHasToken = false

    private fun launch(block: suspend () -> Unit): Job = viewModelScope.launch(dispatcher) { block() }

    init {
        launch {
            port.servers.collectLatest { list ->
                servers = list
                rebuild(list)
            }
        }
    }

    /** Re-reads login states (screen resumed: the OAuth redirect lands in another activity launch). */
    fun refresh() {
        launch { rebuild(port.servers.first().also { servers = it }) }
    }

    private suspend fun rebuild(list: List<McpServer>) {
        val rows = list.map { s -> row(s) }
        _state.update { st ->
            st.copy(loaded = true, rows = rows, tools = st.tools?.let { syncToolToggles(it, list) })
        }
    }

    private suspend fun row(s: McpServer): McpServerRow {
        val login = when (s.auth) {
            McpAuth.NONE -> McpLoginState.NOT_NEEDED
            McpAuth.OAUTH -> if (safe { port.isLoggedIn(s) }) McpLoginState.LOGGED_IN else McpLoginState.LOGGED_OUT
            McpAuth.BEARER -> if (safe { port.hasBearerToken(s) }) McpLoginState.TOKEN_SET else McpLoginState.TOKEN_UNSET
        }
        return McpServerRow(
            id = s.id, name = s.name, host = hostOf(s.url), auth = s.auth, enabled = s.enabled, login = login,
            excludedFromLlm = port.isExcludedFromLlm(s), isNotion = NotionAccess.isNotionMcpUrl(s.url),
        )
    }

    private suspend fun safe(block: suspend () -> Boolean): Boolean = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    // ---- list actions ---------------------------------------------------------------------------------------------

    fun setEnabled(id: String, enabled: Boolean) {
        launch { guarded { port.setEnabled(id, enabled) } }
    }

    fun login(id: String) {
        val server = servers.firstOrNull { it.id == id && it.auth == McpAuth.OAUTH } ?: return
        launch {
            try {
                _openLogin.send(port.beginLogin(server))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(notice = McpNotice.LOGIN_FAILED) }
            }
        }
    }

    fun requestLogout(id: String) {
        val s = servers.firstOrNull { it.id == id } ?: return
        _state.update { it.copy(confirmLogout = McpPendingServer(s.id, s.name)) }
    }

    fun dismissLogout() = _state.update { it.copy(confirmLogout = null) }

    fun confirmLogout() {
        val pending = _state.value.confirmLogout ?: return
        _state.update { it.copy(confirmLogout = null) }
        launch {
            guarded { port.logout(pending.id) }
            rebuild(port.servers.first().also { servers = it })
        }
    }

    fun requestDelete(id: String) {
        val s = servers.firstOrNull { it.id == id } ?: return
        _state.update { it.copy(confirmDelete = McpPendingServer(s.id, s.name)) }
    }

    fun dismissDelete() = _state.update { it.copy(confirmDelete = null) }

    fun confirmDelete() {
        val pending = _state.value.confirmDelete ?: return
        _state.update { it.copy(confirmDelete = null) }
        launch {
            if (guarded { port.delete(pending.id) }) {
                _state.update { st ->
                    st.copy(
                        form = st.form?.takeUnless { it.editingId == pending.id },
                        tools = st.tools?.takeUnless { it.serverId == pending.id },
                    )
                }
            }
        }
    }

    fun noticeShown() = _state.update { it.copy(notice = null) }

    fun dismissCredentialsCleared() = _state.update { it.copy(credentialsClearedDialog = false) }

    private suspend fun guarded(block: suspend () -> Unit): Boolean = try {
        block()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        _state.update { it.copy(notice = McpNotice.ACTION_FAILED) }
        false
    }

    // ---- form -----------------------------------------------------------------------------------------------------

    fun openAdd() {
        original = null
        originalHasToken = false
        _state.update { it.copy(form = McpFormState(editingId = null, id = McpServerSlug.generate("", servers.map(McpServer::id)))) }
    }

    fun openEdit(id: String) {
        val s = servers.firstOrNull { it.id == id } ?: return
        launch {
            val hasToken = safe { port.hasBearerToken(s) }
            original = s
            originalHasToken = hasToken
            _state.update {
                it.copy(
                    form = McpFormState(
                        editingId = s.id, id = s.id, name = s.name, url = s.url, auth = s.auth, enabled = s.enabled,
                        tokenRequired = McpFormValidator.tokenRequired(s, hasToken, s.url, s.auth),
                        excludedFromLlm = port.isExcludedFromLlm(s),
                    ),
                )
            }
        }
    }

    fun closeForm() {
        saveJob?.cancel()
        _state.update { it.copy(form = null) }
    }

    fun setName(name: String) = editForm {
        copy(
            name = name, nameError = null, saveFailed = false,
            id = if (editingId == null) McpServerSlug.generate(name, servers.map(McpServer::id)) else id,
        )
    }

    fun setUrl(url: String) = editForm {
        val s = copy(url = url, urlError = null, saveFailed = false)
        s.recomputeToken()
    }

    fun setAuth(auth: McpAuth) = editForm { copy(auth = auth, tokenError = null, saveFailed = false).recomputeToken() }

    fun setFormEnabled(enabled: Boolean) = editForm { copy(enabled = enabled) }

    /** The token field was edited: drop its error. */
    fun tokenEdited() = editForm { if (tokenError == null) this else copy(tokenError = null) }

    fun dismissNotionWarning() = editForm { copy(showNotionWarning = false) }

    private fun editForm(block: McpFormState.() -> McpFormState) = _state.update { st ->
        st.form?.let { f -> st.copy(form = f.block()) } ?: st
    }

    private fun McpFormState.recomputeToken(): McpFormState {
        val orig = original
        val required = McpFormValidator.tokenRequired(orig, originalHasToken, url, auth)
        val reset = editingId != null && required && orig != null && (orig.auth != McpAuth.BEARER || originalHasToken)
        val probe = McpServer(id, name.trim(), url.trim(), auth, null, enabled, emptySet())
        val excluded = McpFormValidator.url(url, editingId, servers) == null && port.isExcludedFromLlm(probe)
        return copy(tokenRequired = required, tokenReset = reset, excludedFromLlm = excluded, urlSecretWarning = McpFormValidator.urlLooksSecret(url))
    }

    /**
     * Validates and saves. [token] is the text of the (masked) token field: it is only read here, never stored in
     * state or logged. [warningAccepted] = the user confirmed the "host contains notion" dialog.
     */
    fun save(token: String, warningAccepted: Boolean = false) {
        val form = _state.value.form ?: return
        if (form.saving) return
        launch {
            val list = port.servers.first().also { servers = it }
            val nameError = McpFormValidator.name(form.name)
            val urlError = McpFormValidator.url(form.url, form.editingId, list)
            val required = McpFormValidator.tokenRequired(original, originalHasToken, form.url, form.auth)
            val tokenResult = McpFormValidator.token(token, form.auth, required)
            val tokenError = (tokenResult as? McpFormValidator.TokenResult.Error)?.error
            if (nameError != null || urlError != null || tokenError != null) {
                editForm { copy(nameError = nameError, urlError = urlError, tokenError = tokenError, tokenRequired = required) }
                return@launch
            }
            val id = form.editingId ?: McpServerSlug.generate(form.name, list.map(McpServer::id))
            val candidate = McpServer(
                id = id, name = form.name.trim(), url = form.url.trim(), auth = form.auth, bearerToken = null,
                enabled = form.enabled,
                disabledTools = list.firstOrNull { it.id == form.editingId }?.disabledTools ?: emptySet(),
            )
            val orig = original
            val originChanged = orig == null || McpOrigin.of(orig.url) != McpOrigin.of(candidate.url)
            if (!warningAccepted && originChanged && port.isExcludedFromLlm(candidate)) {
                editForm { copy(showNotionWarning = true) }
                return@launch
            }
            editForm { copy(saving = true, showNotionWarning = false, saveFailed = false, tokenRequired = required) }
            val bearer = (tokenResult as? McpFormValidator.TokenResult.Use)?.token
            try {
                val result = port.save(candidate, bearer)
                _state.update { it.copy(form = null, credentialsClearedDialog = result.credentialsCleared) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                editForm { copy(saving = false, saveFailed = true) }
            }
        }
    }

    // ---- tools ----------------------------------------------------------------------------------------------------

    fun openTools(id: String) {
        val server = servers.firstOrNull { it.id == id } ?: return
        toolsJob?.cancel()
        _state.update { it.copy(tools = McpToolsState(server.id, server.name)) }
        toolsJob = launch {
            val listing = port.listTools(server)
            val latest = servers.firstOrNull { it.id == id } ?: server
            val next = when (listing) {
                is McpToolListing.Failed -> McpToolsState(
                    id, server.name,
                    when (listing.kind) {
                        McpToolListing.Kind.UNAUTHORIZED -> McpToolsStatus.UNAUTHORIZED
                        McpToolListing.Kind.TIMEOUT -> McpToolsStatus.TIMEOUT
                        McpToolListing.Kind.FAILED -> McpToolsStatus.ERROR
                    },
                )
                is McpToolListing.Fixed -> McpToolsState(
                    id, server.name, McpToolsStatus.FIXED,
                    listing.toolNames.map { McpToolRow(it, McpToolText.name(it), "", true) },
                )
                is McpToolListing.Loaded -> McpToolsState(
                    id, server.name,
                    if (listing.tools.isEmpty()) McpToolsStatus.EMPTY else McpToolsStatus.LOADED,
                    listing.tools.distinctBy { it.name }.map {
                        McpToolRow(it.name, McpToolText.name(it.name), McpToolText.description(it.description), it.name !in latest.disabledTools)
                    },
                )
            }
            _state.update { st -> if (st.tools?.serverId == id) st.copy(tools = next) else st }
        }
    }

    fun closeTools() {
        toolsJob?.cancel()
        _state.update { it.copy(tools = null) }
    }

    fun setToolEnabled(toolName: String, enabled: Boolean) {
        val tools = _state.value.tools ?: return
        if (tools.status != McpToolsStatus.LOADED) return
        launch {
            if (guarded { port.setToolEnabled(tools.serverId, toolName, enabled) }) {
                _state.update { st ->
                    val t = st.tools ?: return@update st
                    if (t.serverId != tools.serverId) st
                    else st.copy(tools = t.copy(tools = t.tools.map { if (it.name == toolName) it.copy(enabled = enabled) else it }))
                }
            }
        }
    }

    private fun syncToolToggles(t: McpToolsState, list: List<McpServer>): McpToolsState {
        if (t.status != McpToolsStatus.LOADED) return t
        val server = list.firstOrNull { it.id == t.serverId } ?: return t
        return t.copy(tools = t.tools.map { it.copy(enabled = it.name !in server.disabledTools) })
    }

    private fun hostOf(url: String): String = url.trim().toHttpUrlOrNull()?.host ?: url.trim().take(60)
}

/** Sanitizing for text that comes from a server: shown as PLAIN text only, never interpreted. */
object McpToolText {
    const val DESCRIPTION_MAX = 120
    const val NAME_MAX = 80

    fun description(raw: String): String = clean(raw, DESCRIPTION_MAX)
    fun name(raw: String): String = clean(raw, NAME_MAX)

    /** Control and bidi-override characters become spaces, whitespace collapses, then truncate (no split surrogate pair). */
    private fun clean(raw: String, max: Int): String {
        val sb = StringBuilder()
        var lastSpace = true
        for (ch in raw) {
            val blank = ch.isISOControl() || ch.isWhitespace() || ch.code in 0x200B..0x200F || ch.code in 0x202A..0x202E ||
                ch.code in 0x2066..0x2069 || ch.code == 0xFEFF
            if (blank) {
                if (!lastSpace) sb.append(' ')
                lastSpace = true
            } else {
                sb.append(ch)
                lastSpace = false
            }
        }
        val s = sb.toString().trimEnd()
        if (s.length <= max) return s
        var end = max
        if (s[end - 1].isHighSurrogate()) end--
        return s.substring(0, end) + "…"
    }
}

class McpSettingsViewModelFactory(private val port: McpSettingsPort) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(McpSettingsViewModel::class.java)) { "Unknown ViewModel $modelClass" }
        return McpSettingsViewModel(port) as T
    }
}
