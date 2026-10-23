package uk.nordtek.characterchat.ui.settings

import android.net.Uri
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
import uk.nordtek.characterchat.character.AssetError
import uk.nordtek.characterchat.character.AssetImportException
import uk.nordtek.characterchat.data.BackgroundSetting

enum class BackgroundProblem { UNSUPPORTED, TOO_LARGE, IO }

data class BackgroundSettingsState(
    val loaded: Boolean = false,
    val current: BackgroundSetting? = null,
    val busy: Boolean = false,
    val problem: BackgroundProblem? = null,
)

/** The chat screen observes the same setting, so a successful change shows up there without any further call. */
class BackgroundSettingsViewModel(
    private val port: BackgroundSettingsPort,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : ViewModel() {
    private val _state = MutableStateFlow(BackgroundSettingsState())
    val state: StateFlow<BackgroundSettingsState> = _state.asStateFlow()

    init {
        viewModelScope.launch(dispatcher) {
            port.background.catch { }.collect { b -> _state.update { it.copy(loaded = true, current = b) } }
        }
    }

    /** [uri] from the document picker; the file is copied immediately (no persisted permission needed). */
    fun pick(uri: Uri) = run { port.setFromUri(uri) }

    fun reset() = run { port.reset() }

    private fun run(block: suspend () -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, problem = null) }
        viewModelScope.launch(dispatcher) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val p = when ((e as? AssetImportException)?.error) {
                    AssetError.UNSUPPORTED -> BackgroundProblem.UNSUPPORTED
                    AssetError.TOO_LARGE -> BackgroundProblem.TOO_LARGE
                    else -> BackgroundProblem.IO
                }
                _state.update { it.copy(problem = p) }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }
}

class BackgroundSettingsViewModelFactory(private val port: BackgroundSettingsPort) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(BackgroundSettingsViewModel::class.java)) { "Unknown ViewModel $modelClass" }
        return BackgroundSettingsViewModel(port) as T
    }
}
