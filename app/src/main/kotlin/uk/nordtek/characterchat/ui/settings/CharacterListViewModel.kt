package uk.nordtek.characterchat.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uk.nordtek.characterchat.character.Character

data class CharacterListState(
    val loaded: Boolean = false,
    val characters: List<Character> = emptyList(),
    val selectedId: Long? = null,
    /** The character the delete dialog is about (id + name, kept in the state so rotation keeps the dialog). */
    val confirmDelete: Pair<Long, String>? = null,
    val deleting: Boolean = false,
    val actionFailed: Boolean = false,
    val importing: Boolean = false,
    val importProblem: CardProblem? = null,
)

class CharacterListViewModel(
    private val port: CharacterListPort,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : ViewModel() {
    private val _state = MutableStateFlow(CharacterListState())
    val state: StateFlow<CharacterListState> = _state.asStateFlow()

    init {
        viewModelScope.launch(dispatcher) {
            port.characters.catch { _state.update { s -> s.copy(loaded = true, actionFailed = true) } }
                .collect { list -> _state.update { it.copy(loaded = true, characters = list) } }
        }
        viewModelScope.launch(dispatcher) {
            port.selectedId.catch { }.collect { id -> _state.update { it.copy(selectedId = id) } }
        }
    }

    fun select(id: Long) {
        viewModelScope.launch(dispatcher) {
            try { port.select(id) } catch (e: CancellationException) { throw e } catch (_: Exception) { _state.update { it.copy(actionFailed = true) } }
        }
    }

    fun requestDelete(id: Long) {
        val c = _state.value.characters.firstOrNull { it.id == id } ?: return
        _state.update { it.copy(confirmDelete = id to c.displayName) }
    }

    fun dismissDelete() = _state.update { it.copy(confirmDelete = null) }

    fun confirmDelete() {
        val (id, _) = _state.value.confirmDelete ?: return
        if (_state.value.deleting) return
        _state.update { it.copy(confirmDelete = null, deleting = true) }
        viewModelScope.launch(dispatcher) {
            try {
                port.delete(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(actionFailed = true) }
            } finally {
                _state.update { it.copy(deleting = false) }
            }
        }
    }

    fun noticeShown() = _state.update { it.copy(actionFailed = false) }

    /** Imports the picked card as a new character; the list updates through the characters flow. A second call while one runs is ignored. */
    fun importCard(source: android.net.Uri) {
        if (_state.value.importing) return
        _state.update { it.copy(importing = true, importProblem = null) }
        viewModelScope.launch(dispatcher) {
            try {
                port.importCard(source)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(importProblem = e.toCardProblem()) }
            } finally {
                _state.update { it.copy(importing = false) }
            }
        }
    }

    fun importShown() = _state.update { it.copy(importProblem = null) }
}

class CharacterListViewModelFactory(private val port: CharacterListPort) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(CharacterListViewModel::class.java)) { "Unknown ViewModel $modelClass" }
        return CharacterListViewModel(port) as T
    }
}
