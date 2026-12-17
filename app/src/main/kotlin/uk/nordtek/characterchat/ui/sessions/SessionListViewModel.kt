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

/** Identifies a character group in the list; [characterId] null = the group of sessions whose character was deleted. */
data class GroupKey(val characterId: Long?)

/** One character row of the first level. [name] null = the deleted-characters group; [lastActivityText] is the newest session's. */
data class CharacterGroup(val key: GroupKey, val name: String?, val count: Int, val lastActivityText: String)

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
    val groupKey: GroupKey = GroupKey(null),
) {
    val canResume: Boolean get() = characterName != null
}

data class SessionListState(
    val loaded: Boolean = false,
    /** Every non-deleted session, most recently active first. */
    val items: List<SessionItem> = emptyList(),
    /** The first level: one row per character that has sessions, most recently active first. */
    val groups: List<CharacterGroup> = emptyList(),
    /** The character group whose sessions are shown; null = the group list. */
    val selected: GroupKey? = null,
    /** The session the delete confirmation is about. */
    val confirmDeleteId: Long? = null,
    val resuming: Boolean = false,
) {
    /** The sessions of the [selected] group (empty while the group list is shown). */
    val visibleItems: List<SessionItem> get() = if (selected == null) emptyList() else items.filter { it.groupKey == selected }
}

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
        _state.update { it.copy(confirmDeleteId = null, resuming = false, selected = null) }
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
                val items = rows.map { r ->
                    SessionItem(
                        id = r.id,
                        title = r.title.trim(),
                        characterName = names[r.characterId],
                        startedAtText = SessionDateFormat.format(r.startedAt, z, l),
                        lastActivityText = SessionDateFormat.format(r.lastActivityAt, z, l),
                        hasNotion = !r.notionPageId.isNullOrBlank(),
                        isCurrent = r.id == current,
                        isBranch = r.branchedFromSessionId != null,
                        groupKey = GroupKey(r.characterId.takeIf { it in names }),
                    )
                }
                // Rows are newest first, so the first row of a group carries its latest activity.
                val groups = items.groupBy { it.groupKey }.map { (key, g) ->
                    CharacterGroup(key, g.first().characterName, g.size, g.first().lastActivityText)
                }
                items to groups
            }.catch { emit(emptyList<SessionItem>() to emptyList()) }.collect { (items, groups) ->
                _state.update { st ->
                    // A selected group that no longer has sessions (all deleted) sends the screen back to the group list.
                    st.copy(loaded = true, items = items, groups = groups, selected = st.selected?.takeIf { sel -> groups.any { it.key == sel } })
                }
            }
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

    fun selectGroup(key: GroupKey) {
        if (_state.value.groups.none { it.key == key }) return
        _state.update { it.copy(selected = key) }
    }

    /** Leaves a selected group for the group list; false (nothing done) when the group list is already showing. */
    fun back(): Boolean {
        if (_state.value.selected == null) return false
        _state.update { it.copy(selected = null) }
        return true
    }

    fun newConversation() {
        port.newConversation(_state.value.selected?.characterId)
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
