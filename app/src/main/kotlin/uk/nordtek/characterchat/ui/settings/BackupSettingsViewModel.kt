package uk.nordtek.characterchat.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uk.nordtek.characterchat.memory.NotionIds
import uk.nordtek.characterchat.memory.NotionWriteException

/** Result of the last backup database check. Fixed categories only: exception texts are never shown. */
enum class BackupDbStatus { NONE, CHECKING, READY, TRANSIENT, PERMANENT }

data class BackupSettingsState(
    val enabled: Boolean = false,
    /** Dashless 32-hex id of the saved backup database, null = none. */
    val databaseId: String? = null,
    val dbInputError: Boolean = false,
    /** The input was the memory database (rejected, nothing saved). */
    val sameAsMemoryDb: Boolean = false,
    val status: BackupDbStatus = BackupDbStatus.NONE,
    val pending: Int = 0,
    val failed: Int = 0,
    /** The "what will be sent" dialog is showing. */
    val confirmEnable: Boolean = false,
    /** Count from the last retry (shown once). */
    val retriedCount: Int? = null,
)

class BackupSettingsViewModel(
    private val port: BackupSettingsPort,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : ViewModel() {
    private val _state = MutableStateFlow(BackupSettingsState())
    val state: StateFlow<BackupSettingsState> = _state.asStateFlow()

    private var checkJob: Job? = null

    private fun launch(block: suspend () -> Unit): Job = viewModelScope.launch(dispatcher) { block() }

    init {
        launch { port.enabled.collect { on -> _state.update { it.copy(enabled = on) } } }
        launch { port.databaseId.collect { id -> _state.update { it.copy(databaseId = id?.takeIf(String::isNotBlank)) } } }
        launch { port.pendingCount.collect { n -> _state.update { it.copy(pending = n) } } }
        launch { port.failedCount.collect { n -> _state.update { it.copy(failed = n) } } }
    }

    /** [raw] is a Notion database URL or id; invalid input and the memory database are reported inline, nothing is saved. */
    fun submitDatabase(raw: String) {
        val id = NotionIds.normalize(raw)
        if (id == null) {
            _state.update { it.copy(dbInputError = true, sameAsMemoryDb = false) }
            return
        }
        _state.update { it.copy(dbInputError = false, sameAsMemoryDb = false) }
        checkJob?.cancel()
        checkJob = launch {
            val memory = try { port.memoryDatabaseId.first() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            if (memory != null && (NotionIds.normalize(memory) ?: memory.trim()) == id) {
                _state.update { it.copy(sameAsMemoryDb = true) }
                return@launch
            }
            setStatus(BackupDbStatus.CHECKING)
            try {
                port.setDatabaseId(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                setStatus(BackupDbStatus.TRANSIENT)
                return@launch
            }
            runEnsure(id)
        }
    }

    fun clearDbInputError() = _state.update { it.copy(dbInputError = false, sameAsMemoryDb = false) }

    /** Runs the schema check again for the saved database. */
    fun recheckDatabase() {
        val id = _state.value.databaseId ?: return
        checkJob?.cancel()
        checkJob = launch { setStatus(BackupDbStatus.CHECKING); runEnsure(id) }
    }

    private suspend fun runEnsure(id: String) {
        val status = try {
            port.ensureDatabaseProperties(id)
            BackupDbStatus.READY
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotionWriteException) {
            if (e.kind == NotionWriteException.Kind.PERMANENT) BackupDbStatus.PERMANENT else BackupDbStatus.TRANSIENT
        } catch (_: Exception) {
            BackupDbStatus.TRANSIENT
        }
        setStatus(status)
    }

    private fun setStatus(s: BackupDbStatus) = _state.update { it.copy(status = s) }

    // ---- switch -----------------------------------------------------------------------------------------------------

    /** First tap on the switch: needs a READY database (checked now when unknown), then only shows the dialog. */
    fun requestEnable() {
        val id = _state.value.databaseId ?: return
        if (_state.value.status == BackupDbStatus.READY) {
            _state.update { it.copy(confirmEnable = true) }
            return
        }
        checkJob?.cancel()
        checkJob = launch {
            setStatus(BackupDbStatus.CHECKING)
            runEnsure(id)
            if (_state.value.status == BackupDbStatus.READY) _state.update { it.copy(confirmEnable = true) }
        }
    }

    fun dismissEnable() = _state.update { it.copy(confirmEnable = false) }

    /** The user confirmed the dialog and chose whether past conversations are backed up too. */
    fun confirmEnable(includePast: Boolean) {
        if (!_state.value.confirmEnable) return
        _state.update { it.copy(confirmEnable = false) }
        launch { safely { port.setEnabled(true, includePast) } }
    }

    /** Switching off is immediate and leaves Notion untouched. */
    fun disable() {
        launch { safely { port.setEnabled(false, false) } }
    }

    private suspend fun safely(block: suspend () -> Unit) {
        try { block() } catch (e: CancellationException) { throw e } catch (_: Exception) { }
    }

    // ---- failed sessions ----------------------------------------------------------------------------------------------

    fun retryFailed() {
        launch {
            val n = try { port.retryFailed() } catch (e: CancellationException) { throw e } catch (_: Exception) { return@launch }
            _state.update { it.copy(retriedCount = n) }
        }
    }

    fun noticeShown() = _state.update { it.copy(retriedCount = null) }
}

class BackupSettingsViewModelFactory(private val port: BackupSettingsPort) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(BackupSettingsViewModel::class.java)) { "Unknown ViewModel $modelClass" }
        return BackupSettingsViewModel(port) as T
    }
}
