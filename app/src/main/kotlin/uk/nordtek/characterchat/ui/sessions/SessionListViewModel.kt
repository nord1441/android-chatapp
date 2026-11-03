package uk.nordtek.characterchat.ui.sessions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** One list row. [title] is trimmed and may be blank (the UI shows 「（無題）」); [characterName] null = the character was deleted. */
data class SessionItem(
    val id: Long,
    val title: String,
    val characterName: String?,
    val startedAtText: String,
    val lastActivityText: String,
    val hasNotion: Boolean,
    val isCurrent: Boolean,
    val isBranch: Boolean = false,
) {
    val canResume: Boolean get() = characterName != null
}

data class SessionListState(
    val loaded: Boolean = false,
    val items: List<SessionItem> = emptyList(),
    /** The session the delete confirmation is about. */
    val confirmDeleteId: Long? = null,
    val resuming: Boolean = false,
)

/** One-shot results for the screen. */
enum class SessionListEvent { OpenChat, ResumeFailed }

/** Date and time in the device's locale and zone. */
object SessionDateFormat {
    fun format(at: Instant, zone: ZoneId, locale: Locale): String =
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(locale).withZone(zone).format(at)
}

class SessionListViewModel(
    private val port: SessionListPort,
    /** Read on every emission so a changed device zone / locale shows up without restarting the process. */
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val locale: () -> Locale = { Locale.getDefault() },
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : ViewModel() {
    private val _state = MutableStateFlow(SessionListState())
    val state: StateFlow<SessionListState> = _state.asStateFlow()

    private val _events = Channel<SessionListEvent>(Channel.BUFFERED)
    val events: Flow<SessionListEvent> = _events.receiveAsFlow()

    /** Increments on every entry/exit: results of an earlier visit's work are dropped. */
    private var visit = 0
    private var visible = false

    /** The list screen entered composition: starts a fresh visit (no stale dialog, no stale one-shot events). */
    fun onScreenEntered() {
        visit++
        visible = true
        while (_events.tryReceive().isSuccess) { /* drop events of an earlier visit */ }
        _state.update { it.copy(confirmDeleteId = null, resuming = false) }
    }

    /** The list screen left composition: later results are dropped. */
    fun onScreenLeft() {
        visit++
        visible = false
    }

    private fun emit(event: SessionListEvent, forVisit: Int) {
        if (visible && forVisit == visit) _events.trySend(event)
    }

    init {
        viewModelScope.launch(dispatcher) {
            combine(port.sessions, port.characters, port.currentSessionId) { rows, chars, current ->
                val names = chars.associate { it.id to it.displayName }
                val z = zone()
                val l = locale()
                rows.map { r ->
                    SessionItem(
                        id = r.id,
                        title = r.title.trim(),
                        characterName = names[r.characterId],
                        startedAtText = SessionDateFormat.format(r.startedAt, z, l),
                        lastActivityText = SessionDateFormat.format(r.lastActivityAt, z, l),
                        hasNotion = !r.notionPageId.isNullOrBlank(),
                        isCurrent = r.id == current,
                        isBranch = r.branchedFromSessionId != null,
                    )
                }
            }.catch { emit(emptyList()) }.collect { items -> _state.update { it.copy(loaded = true, items = items) } }
        }
    }

    fun resume(id: Long) {
        val item = _state.value.items.firstOrNull { it.id == id } ?: return
        if (!item.canResume || _state.value.resuming) return
        _state.update { it.copy(resuming = true) }
        val v = visit
        viewModelScope.launch(dispatcher) {
            val ok = try {
                port.resume(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false // never shown: only the fixed failure text is
            }
            if (v == visit) _state.update { it.copy(resuming = false) }
            emit(if (ok) SessionListEvent.OpenChat else SessionListEvent.ResumeFailed, v)
        }
    }

    fun requestDelete(id: Long) {
        if (_state.value.items.none { it.id == id }) return
        _state.update { it.copy(confirmDeleteId = id) }
    }

    fun dismissDelete() = _state.update { it.copy(confirmDeleteId = null) }

    fun confirmDelete() {
        val id = _state.value.confirmDeleteId ?: return
        _state.update { it.copy(confirmDeleteId = null) }
        port.delete(id)
    }

    fun newConversation() {
        port.newConversation()
        emit(SessionListEvent.OpenChat, visit)
    }
}

class SessionListViewModelFactory(private val port: SessionListPort) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(SessionListViewModel::class.java)) { "Unknown ViewModel $modelClass" }
        return SessionListViewModel(port) as T
    }
}
