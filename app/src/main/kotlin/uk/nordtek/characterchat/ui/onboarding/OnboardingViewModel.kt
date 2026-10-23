package uk.nordtek.characterchat.ui.onboarding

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
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Clock

data class OnboardingState(
    /** False until the consent flag has been read and the first status snapshot is in. */
    val loaded: Boolean = false,
    val consentAccepted: Boolean = false,
    val character: Boolean = false,
    val llm: Boolean = false,
    val notion: Boolean = false,
    /** A fixed "could not save" flag (never an exception text). */
    val saveFailed: Boolean = false,
) {
    /** The two required items are done and the notice was accepted. */
    val canStart: Boolean get() = consentAccepted && character && llm
}

class OnboardingViewModel(
    private val port: OnboardingPort,
    private val clock: Clock,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : ViewModel() {
    private val _state = MutableStateFlow(OnboardingState())
    val state: StateFlow<OnboardingState> = _state.asStateFlow()

    private val _finished = Channel<Unit>(Channel.BUFFERED)
    /** Emits once when the checklist was finished (or postponed) and `onboardingDone` is stored. */
    val finished: Flow<Unit> = _finished.receiveAsFlow()

    private var consentRead = false
    private var statusRead = false
    private var refreshJob: Job? = null

    init {
        viewModelScope.launch(dispatcher) {
            port.consentAcceptedAt.catch { emit(null) }.collect { at ->
                consentRead = true
                _state.update { it.copy(consentAccepted = at != null, loaded = statusRead) }
            }
        }
        refresh()
    }

    /** Re-reads the item statuses (call on entering the screen and on ON_RESUME). */
    fun refresh() {
        refreshJob?.cancel() // only the latest read may apply its result
        refreshJob = viewModelScope.launch(dispatcher) {
            val st = try {
                port.status()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            statusRead = true
            _state.update {
                if (st == null) it.copy(loaded = consentRead)
                else it.copy(character = st.character, llm = st.llm, notion = st.notion, loaded = consentRead)
            }
        }
    }

    /** Stores the consent timestamp. An existing acceptance is never overwritten. */
    fun acceptConsent() {
        if (_state.value.consentAccepted) return
        viewModelScope.launch(dispatcher) {
            try {
                port.acceptConsent(clock.instant())
                _state.update { it.copy(consentAccepted = true, saveFailed = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(saveFailed = true) }
            }
        }
    }

    /** 「はじめる」: only when the notice is accepted and the character and LLM items are done. */
    fun start() {
        if (!_state.value.canStart) return
        complete()
    }

    /** 「あとで設定する」: available only after the notice was accepted. */
    fun later() {
        if (!_state.value.consentAccepted) return
        complete()
    }

    private fun complete() {
        viewModelScope.launch(dispatcher) {
            try {
                port.markDone()
                _state.update { it.copy(saveFailed = false) }
                _finished.send(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(saveFailed = true) }
            }
        }
    }
}

class OnboardingViewModelFactory(private val port: OnboardingPort, private val clock: Clock) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(OnboardingViewModel::class.java)) { "Unknown ViewModel $modelClass" }
        return OnboardingViewModel(port, clock) as T
    }
}
