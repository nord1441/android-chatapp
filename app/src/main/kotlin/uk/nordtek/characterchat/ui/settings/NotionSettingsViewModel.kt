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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uk.nordtek.characterchat.mcp.McpAuth
import uk.nordtek.characterchat.mcp.McpServer
import uk.nordtek.characterchat.memory.NotionAccess
import uk.nordtek.characterchat.memory.NotionIds
import uk.nordtek.characterchat.memory.NotionSchemaParser
import uk.nordtek.characterchat.memory.NotionServers
import uk.nordtek.characterchat.memory.NotionWriteException

enum class NotionConnection { LOADING, NO_SERVER, LOGGED_OUT, LOGGED_IN }

/** Result of the last database check. Fixed categories only: exception texts are never shown. */
enum class DbStatus { NONE, CHECKING, READY, UNREADABLE, TRANSIENT, PERMANENT }

enum class NotionNotice { CONNECT_FAILED }

data class NotionSettingsState(
    val connection: NotionConnection = NotionConnection.LOADING,
    /** Dashless 32-hex id of the saved database, null = none. */
    val databaseId: String? = null,
    val dbInputError: Boolean = false,
    /** The input was the backup database (rejected, nothing saved). */
    val sameAsBackupDb: Boolean = false,
    val dbStatus: DbStatus = DbStatus.NONE,
    val pending: Int = 0,
    val failed: Int = 0,
    val connecting: Boolean = false,
    val confirmLogout: Boolean = false,
    val confirmClearDatabase: Boolean = false,
    val notice: NotionNotice? = null,
    /** Count from the last retry (shown once). */
    val retriedCount: Int? = null,
)

class NotionSettingsViewModel(
    private val port: NotionSettingsPort,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : ViewModel() {
    private val _state = MutableStateFlow(NotionSettingsState())
    val state: StateFlow<NotionSettingsState> = _state.asStateFlow()

    private val _openLogin = Channel<Uri>(Channel.BUFFERED)
    /** Authorization URLs to open in a Custom Tab (collected by the screen). */
    val openLogin: Flow<Uri> = _openLogin.receiveAsFlow()

    private var connectJob: Job? = null
    private var checkJob: Job? = null

    private fun launch(block: suspend () -> Unit): Job = viewModelScope.launch(dispatcher) { block() }

    init {
        launch { port.databaseId.collect { id -> _state.update { it.copy(databaseId = id?.takeIf(String::isNotBlank)) } } }
        launch { port.pendingCount.collect { n -> _state.update { it.copy(pending = n) } } }
        launch { port.failedCount.collect { n -> _state.update { it.copy(failed = n) } } }
        launch { port.servers.collect { refreshConnection(it) } }
    }

    /** Re-reads the login state (call when the screen resumes: the OAuth redirect lands in another activity launch). */
    fun refresh() {
        launch {
            refreshConnection(port.servers.first())
            refreshDatabaseStatus()
        }
    }

    /**
     * Re-reads the database status from the app's cache (no network): shows the last discovery failure (e.g. UNREADABLE)
     * persistently and READY when the cached schema is complete. Never overrides an in-progress check.
     */
    private suspend fun refreshDatabaseStatus() {
        val id = port.databaseId.first()?.takeIf(String::isNotBlank) ?: return
        val status = try {
            port.cachedDatabaseStatus(id)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return
        _state.update { if (it.dbStatus == DbStatus.CHECKING) it else it.copy(dbStatus = status) }
    }

    private suspend fun refreshConnection(servers: List<McpServer>) {
        val server = currentServer(servers)
        val connection = when {
            server == null -> NotionConnection.NO_SERVER
            safeLoggedIn(server) -> NotionConnection.LOGGED_IN
            else -> NotionConnection.LOGGED_OUT
        }
        _state.update { it.copy(connection = connection) }
    }

    private suspend fun safeLoggedIn(server: McpServer): Boolean = try {
        port.isLoggedIn(server)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    /** The server the app uses for Notion (the same choice the container makes). */
    private fun currentServer(servers: List<McpServer>): McpServer? = NotionServers.chooseNotionServer(servers)

    // ---- connect / logout -------------------------------------------------------------------------------------------

    /**
     * 「Notionに接続」: creates the Notion MCP server once if none exists (an existing one is reused, or re-enabled /
     * switched to OAuth when needed), then starts the login. Taps while a connect is running are ignored.
     */
    fun connect() {
        if (connectJob?.isActive == true) return
        _state.update { it.copy(connecting = true, notice = null) }
        connectJob = launch {
            try {
                val servers = port.servers.first()
                var server = currentServer(servers)
                if (server == null) {
                    val existing = servers.firstOrNull { NotionAccess.isNotionMcpUrl(it.url) }
                    server = (existing?.copy(enabled = true, auth = McpAuth.OAUTH) ?: newServer(servers)).also { port.saveServer(it) }
                } else if (server.auth != McpAuth.OAUTH) {
                    server = server.copy(auth = McpAuth.OAUTH).also { port.saveServer(it) }
                }
                if (safeLoggedIn(server)) {
                    _state.update { it.copy(connection = NotionConnection.LOGGED_IN) }
                } else {
                    _openLogin.send(port.beginLogin(server))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(notice = NotionNotice.CONNECT_FAILED) }
            } finally {
                _state.update { it.copy(connecting = false) }
            }
        }
    }

    private fun newServer(existing: List<McpServer>): McpServer {
        val taken = existing.map { it.id }.toSet()
        val id = listOf(SERVER_ID, "$SERVER_ID-mcp", "$SERVER_ID-app").firstOrNull { it !in taken } ?: "$SERVER_ID-${taken.size + 1}"
        return McpServer(id, SERVER_NAME, SERVER_URL, McpAuth.OAUTH, null, true, emptySet())
    }

    fun requestLogout() = _state.update { it.copy(confirmLogout = true) }

    fun dismissLogout() = _state.update { it.copy(confirmLogout = false) }

    fun confirmLogout() {
        _state.update { it.copy(confirmLogout = false) }
        launch {
            val server = currentServer(port.servers.first()) ?: return@launch
            try {
                port.logout(server.id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // the login state shown below is re-read from the store either way
            }
            refreshConnection(port.servers.first())
        }
    }

    // ---- dedicated database -----------------------------------------------------------------------------------------

    /** [raw] is a Notion database URL or id; invalid input is reported inline and nothing is saved. */
    fun submitDatabase(raw: String) {
        val id = NotionIds.normalize(raw)
        if (id == null) {
            _state.update { it.copy(dbInputError = true, sameAsBackupDb = false) }
            return
        }
        _state.update { it.copy(dbInputError = false, sameAsBackupDb = false) }
        checkJob?.cancel()
        checkJob = launch {
            val backup = try { port.backupDatabaseId.first() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            if (backup != null && (NotionIds.normalize(backup) ?: backup.trim()) == id) {
                _state.update { it.copy(sameAsBackupDb = true) }
                return@launch
            }
            val before = _state.value.dbStatus
            setStatus(DbStatus.CHECKING)
            // C1: also never a database that shares a data source with the backup database (fail closed: unknown = not saved)
            if (backup != null) {
                val shares = try {
                    port.sharesDataWithBackup(id, backup)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    setStatus(DbStatus.TRANSIENT)
                    return@launch
                }
                if (shares) {
                    _state.update { it.copy(sameAsBackupDb = true) }
                    setStatus(before) // the saved database is unchanged
                    return@launch
                }
            }
            try {
                port.setDatabaseId(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                setStatus(DbStatus.TRANSIENT)
                return@launch
            }
            runEnsure(id)
        }
    }

    fun clearDbInputError() = _state.update { it.copy(dbInputError = false, sameAsBackupDb = false) }

    /** Runs the schema check again for the saved database. */
    fun recheckDatabase() {
        val id = _state.value.databaseId ?: return
        checkJob?.cancel()
        checkJob = launch { setStatus(DbStatus.CHECKING); runEnsure(id) }
    }

    private suspend fun runEnsure(id: String) {
        val status = try {
            port.ensureDatabaseProperties(id)
            DbStatus.READY
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotionWriteException) {
            when {
                e.kind == NotionWriteException.Kind.PERMANENT && e.message == NotionSchemaParser.UNREADABLE -> DbStatus.UNREADABLE
                e.kind == NotionWriteException.Kind.PERMANENT -> DbStatus.PERMANENT
                else -> DbStatus.TRANSIENT
            }
        } catch (_: Exception) {
            DbStatus.TRANSIENT
        }
        setStatus(status)
    }

    private fun setStatus(s: DbStatus) = _state.update { it.copy(dbStatus = s) }

    fun requestClearDatabase() = _state.update { it.copy(confirmClearDatabase = true) }

    fun dismissClearDatabase() = _state.update { it.copy(confirmClearDatabase = false) }

    fun confirmClearDatabase() {
        _state.update { it.copy(confirmClearDatabase = false, dbStatus = DbStatus.NONE) }
        checkJob?.cancel()
        launch {
            try { port.setDatabaseId(null) } catch (e: CancellationException) { throw e } catch (_: Exception) { }
        }
    }

    // ---- failed records -----------------------------------------------------------------------------------------------

    fun retryFailed() {
        launch {
            val n = try { port.retryFailed() } catch (e: CancellationException) { throw e } catch (_: Exception) { return@launch }
            _state.update { it.copy(retriedCount = n) }
        }
    }

    fun noticeShown() = _state.update { it.copy(notice = null, retriedCount = null) }

    companion object {
        const val SERVER_ID = "notion"
        const val SERVER_NAME = "Notion"
        const val SERVER_URL = "https://mcp.notion.com/mcp"
    }
}

class NotionSettingsViewModelFactory(private val port: NotionSettingsPort) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(NotionSettingsViewModel::class.java)) { "Unknown ViewModel $modelClass" }
        return NotionSettingsViewModel(port) as T
    }
}
