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
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.memory.NotionWriteException
import uk.nordtek.characterchat.memory.backup.BackupTranscript
import uk.nordtek.characterchat.memory.backup.RestoreCandidate
import uk.nordtek.characterchat.memory.backup.RestoreResult

/** Why the listing failed. Fixed categories only: exception texts are never shown. */
enum class RestoreListError { TRANSIENT, PERMANENT }

/** The outcome of the last import, each with a fixed text. */
enum class RestoreMessage { IMPORTED, ALREADY_IMPORTED, REJECTED_VERSION, REJECTED_CORRUPT, REJECTED_TOO_LARGE, FAILED }

data class BackupRestoreState(
    /** Every loaded entry, newest [uk.nordtek.characterchat.memory.backup.BackupSessionSummary.lastUpdated] first. */
    val items: List<RestoreCandidate> = emptyList(),
    val nextCursor: String? = null,
    val loading: Boolean = false,
    val listError: RestoreListError? = null,
    val characters: List<Character> = emptyList(),
    /** The entry the character picker is open for (null = closed). */
    val pickFor: RestoreCandidate? = null,
    val importing: Boolean = false,
    val message: RestoreMessage? = null,
)

class BackupRestoreViewModel(
    private val port: BackupRestorePort,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : ViewModel() {
    private val _state = MutableStateFlow(BackupRestoreState())
    val state: StateFlow<BackupRestoreState> = _state.asStateFlow()

    private var loadJob: Job? = null

    private fun launch(block: suspend () -> Unit): Job = viewModelScope.launch(dispatcher) { block() }

    init {
        launch { port.characters.catch { }.collect { list -> _state.update { it.copy(characters = list) } } }
        reload()
    }

    /** Starts again from the first page. */
    fun reload() {
        loadJob?.cancel()
        _state.update { it.copy(items = emptyList(), nextCursor = null) }
        load(null)
    }

    fun loadMore() {
        val cursor = _state.value.nextCursor ?: return
        if (_state.value.loading) return
        load(cursor)
    }

    private fun load(cursor: String?) {
        _state.update { it.copy(loading = true, listError = null) }
        loadJob = launch {
            try {
                val (items, next) = port.list(cursor)
                _state.update { s ->
                    val known = s.items.map { it.summary.pageId }.toSet()
                    val all = (s.items + items.filter { it.summary.pageId !in known }).sortedByDescending { it.summary.lastUpdated }
                    s.copy(items = all, nextCursor = next, loading = false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: NotionWriteException) {
                val kind = if (e.kind == NotionWriteException.Kind.PERMANENT) RestoreListError.PERMANENT else RestoreListError.TRANSIENT
                _state.update { it.copy(loading = false, listError = kind) }
            } catch (_: Exception) {
                _state.update { it.copy(loading = false, listError = RestoreListError.TRANSIENT) }
            }
        }
    }

    /** An entry was tapped: one same-name character imports right away, otherwise the user picks one. */
    fun select(candidate: RestoreCandidate) {
        if (candidate.alreadyImported || _state.value.importing) return
        if (candidate.matchingCharacterIds.size == 1) restore(candidate, null) else _state.update { it.copy(pickFor = candidate, message = null) }
    }

    fun pickCharacter(id: Long) {
        val candidate = _state.value.pickFor ?: return
        _state.update { it.copy(pickFor = null) }
        restore(candidate, id)
    }

    fun cancelPick() = _state.update { it.copy(pickFor = null) }

    fun messageShown() = _state.update { it.copy(message = null) }

    private fun restore(candidate: RestoreCandidate, characterId: Long?) {
        if (_state.value.importing) return
        _state.update { it.copy(importing = true, message = null) }
        launch {
            val result = try {
                port.restore(candidate, characterId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                RestoreResult.Failed
            }
            _state.update { s ->
                val done = s.copy(importing = false)
                fun imported(m: RestoreMessage) = done.copy(
                    message = m,
                    items = done.items.map { if (it.summary.pageId == candidate.summary.pageId) it.copy(alreadyImported = true) else it },
                )
                when (result) {
                    is RestoreResult.Imported -> imported(RestoreMessage.IMPORTED)
                    RestoreResult.AlreadyImported -> imported(RestoreMessage.ALREADY_IMPORTED)
                    RestoreResult.CharacterRequired -> done.copy(pickFor = candidate)
                    RestoreResult.Failed -> done.copy(message = RestoreMessage.FAILED)
                    is RestoreResult.Rejected -> done.copy(
                        message = when (result.reason) {
                            BackupTranscript.Reject.UNKNOWN_VERSION -> RestoreMessage.REJECTED_VERSION
                            BackupTranscript.Reject.CORRUPT -> RestoreMessage.REJECTED_CORRUPT
                            BackupTranscript.Reject.TOO_LARGE -> RestoreMessage.REJECTED_TOO_LARGE
                        },
                    )
                }
            }
        }
    }
}

class BackupRestoreViewModelFactory(private val port: BackupRestorePort) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(BackupRestoreViewModel::class.java)) { "Unknown ViewModel $modelClass" }
        return BackupRestoreViewModel(port) as T
    }
}
