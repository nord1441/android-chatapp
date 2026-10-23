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
import kotlinx.coroutines.launch

data class LicensesState(
    val loading: Boolean = true,
    val version: String? = null,
    /** null once loaded = the bundled file is missing. */
    val text: String? = null,
)

class LicensesViewModel(
    private val port: LicensesPort,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : ViewModel() {
    private val _state = MutableStateFlow(LicensesState())
    val state: StateFlow<LicensesState> = _state.asStateFlow()

    init {
        viewModelScope.launch(dispatcher) {
            val version = try { port.appVersion() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            val text = try { port.licenseText() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            _state.value = LicensesState(loading = false, version = version, text = text?.takeIf { it.isNotBlank() })
        }
    }
}

class LicensesViewModelFactory(private val port: LicensesPort) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(LicensesViewModel::class.java)) { "Unknown ViewModel $modelClass" }
        return LicensesViewModel(port) as T
    }
}
