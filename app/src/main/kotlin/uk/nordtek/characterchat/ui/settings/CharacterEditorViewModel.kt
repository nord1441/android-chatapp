package uk.nordtek.characterchat.ui.settings

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.avatar.EmotionMorphSuggester
import uk.nordtek.characterchat.character.AssetError
import uk.nordtek.characterchat.character.AssetImportException
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.character.EmotionAction
import uk.nordtek.characterchat.character.MorphSpec
import uk.nordtek.characterchat.character.Transform
import uk.nordtek.characterchat.character.assetPaths
import uk.nordtek.characterchat.importer.FileNode

/** A file the user picked: its URI and the display name the document provider reported. */
data class PickedFile(val uri: Uri, val name: String)

data class MorphRow(val key: Int, val name: String, val weight: Float)

data class EmotionDraft(val morphs: List<MorphRow> = emptyList(), val actionVmd: String? = null)

/** Everything the form edits. Compared with the saved baseline to find unsaved changes. */
data class CharacterDraft(
    val name: String = "",
    val persona: String = "",
    val modelPmx: String? = null,
    val idleVmds: List<String> = emptyList(),
    val emotions: Map<Emotion, EmotionDraft> = emptyMap(),
    val x: Float = 0f,
    val y: Float = 0f,
    val scale: Float = 1f,
    val rotYDeg: Float = 0f,
)

/** Fixed failure categories shown as fixed strings; exception texts never reach the UI. */
enum class ImportProblem { NO_PMX, INVALID_PATH, IO, TOO_LARGE, NOT_VMD }

enum class EditorBusy { NONE, MODEL, MOTION, SAVING, EXPORTING }

data class CharacterEditorState(
    val loading: Boolean = true,
    /** Editing an id that no longer exists / could not be read. */
    val loadFailed: Boolean = false,
    val id: Long = 0,
    val draft: CharacterDraft = CharacterDraft(),
    /** Morph names read from the imported model (suggestions for the mapping editor). */
    val morphNames: List<String> = emptyList(),
    val busy: EditorBusy = EditorBusy.NONE,
    val nameError: Boolean = false,
    val modelProblem: ImportProblem? = null,
    val motionProblem: ImportProblem? = null,
    val saveFailed: Boolean = false,
    val dirty: Boolean = false,
    val confirmDiscard: Boolean = false,
    /** One-shot: set after a successful save; the screen shows the confirmation and calls [CharacterEditorViewModel.savedShown]. */
    val justSaved: Boolean = false,
    /** The terms reminder before a card export is open. */
    val confirmExport: Boolean = false,
    val exportProblem: CardProblem? = null,
    /** One-shot: set after a successful export; the screen shows the confirmation and calls [CharacterEditorViewModel.exportShown]. */
    val justExported: Boolean = false,
) {
    val isNew: Boolean get() = id == 0L

    /** A card export is running: the files and the form must not change, and the screen cannot be left. */
    val exporting: Boolean get() = busy == EditorBusy.EXPORTING
}

/**
 * New / edit form for one character. Files imported during the session are tracked so that discarding (or replacing /
 * removing them, then saving) deletes the ones no stored character references; the port's release is reference-safe.
 */
class CharacterEditorViewModel(
    private val port: CharacterEditorPort,
    private val characterId: Long,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val cleanupScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : ViewModel() {
    private val _state = MutableStateFlow(CharacterEditorState(id = characterId))
    val state: StateFlow<CharacterEditorState> = _state.asStateFlow()

    private var baseline = CharacterDraft()
    private val sessionImports = LinkedHashSet<String>()
    private var originalAssets: Set<String> = emptySet()
    private var nextKey = 1
    private var importJob: Job? = null
    private var saveJob: Job? = null
    private var morphJob: Job? = null

    private fun launch(block: suspend () -> Unit): Job = viewModelScope.launch(dispatcher) { block() }

    init {
        if (characterId == 0L) {
            _state.update { it.copy(loading = false) }
        } else {
            launch {
                val c = try { port.load(characterId) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                if (c == null) {
                    _state.update { it.copy(loading = false, loadFailed = true) }
                } else {
                    val d = draftOf(c)
                    baseline = d
                    originalAssets = c.assetPaths().toSet()
                    _state.update { it.copy(loading = false, draft = d, dirty = false) }
                    loadMorphNames(d.modelPmx)
                }
            }
        }
    }

    private fun draftOf(c: Character) = CharacterDraft(
        name = c.displayName,
        persona = CharacterInput.sanitizePersona(c.persona),
        modelPmx = c.modelPmx,
        idleVmds = c.idleVmds,
        emotions = c.emotionMap.mapValues { (_, a) ->
            EmotionDraft(a.morphs.take(CharacterInput.MAX_MORPH_ROWS).map { MorphRow(nextKey++, it.name, CharacterInput.clampWeight(it.weight)) }, a.actionVmd)
        },
        x = c.transform.x.coerceIn(CharacterInput.X_MIN, CharacterInput.X_MAX),
        y = c.transform.y.coerceIn(CharacterInput.Y_MIN, CharacterInput.Y_MAX),
        scale = c.transform.scale.coerceIn(CharacterInput.SCALE_MIN, CharacterInput.SCALE_MAX),
        rotYDeg = c.transform.rotYDeg.coerceIn(CharacterInput.ROT_MIN, CharacterInput.ROT_MAX),
    )

    private fun edit(block: (CharacterDraft) -> CharacterDraft) = _state.update {
        val d = block(it.draft)
        it.copy(draft = d, dirty = d != baseline, saveFailed = false)
    }

    private fun loadMorphNames(pmx: String?) {
        morphJob?.cancel()
        if (pmx == null) { _state.update { it.copy(morphNames = emptyList()) }; return }
        morphJob = launch {
            val names = try { port.morphNames(pmx) } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
            _state.update { it.copy(morphNames = names) }
        }
    }

    // ---- text ---------------------------------------------------------------------------------------------------

    fun setName(v: String) {
        edit { it.copy(name = CharacterInput.sanitizeLine(v, CharacterInput.NAME_MAX)) }
        _state.update { it.copy(nameError = false) }
    }

    fun setPersona(v: String) = edit { it.copy(persona = CharacterInput.sanitizePersona(v)) }

    // ---- model --------------------------------------------------------------------------------------------------

    /** [tree] wraps the picked folder (DocumentFileNode in production). The copy runs off the main thread. */
    fun importModel(tree: FileNode) {
        if (_state.value.busy != EditorBusy.NONE) return
        _state.update { it.copy(busy = EditorBusy.MODEL, modelProblem = null) }
        importJob = launch {
            try {
                val path = port.importModel(tree)
                val old = _state.value.draft.modelPmx
                sessionImports += path
                edit { it.copy(modelPmx = path) }
                loadMorphNames(path)
                if (old != null && old != path) releaseLater(listOf(old))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(modelProblem = problemOf(e)) }
            } finally {
                _state.update { it.copy(busy = EditorBusy.NONE) }
            }
        }
    }

    fun clearModel() {
        val old = _state.value.draft.modelPmx ?: return
        edit { it.copy(modelPmx = null) }
        loadMorphNames(null)
        releaseLater(listOf(old))
    }

    // ---- idle motions -------------------------------------------------------------------------------------------

    fun addIdleMotions(files: List<PickedFile>) {
        if (_state.value.busy != EditorBusy.NONE || files.isEmpty()) return
        _state.update { it.copy(busy = EditorBusy.MOTION, motionProblem = null) }
        importJob = launch {
            try {
                val (vmd, other) = files.partition { isVmd(it.name) }
                var problem: ImportProblem? = if (other.isNotEmpty()) ImportProblem.NOT_VMD else null
                for (f in vmd) {
                    if (_state.value.draft.idleVmds.size >= CharacterInput.MAX_IDLE_MOTIONS) break
                    try {
                        val path = port.importMotion(f.uri, f.name)
                        sessionImports += path
                        edit { it.copy(idleVmds = it.idleVmds + path) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        problem = problemOf(e)
                        break
                    }
                }
                _state.update { it.copy(motionProblem = problem) }
            } finally {
                _state.update { it.copy(busy = EditorBusy.NONE) }
            }
        }
    }

    fun removeIdleMotion(path: String) {
        edit { it.copy(idleVmds = it.idleVmds - path) }
        releaseLater(listOf(path))
    }

    // ---- emotion mapping ----------------------------------------------------------------------------------------

    private fun editEmotion(e: Emotion, block: (EmotionDraft) -> EmotionDraft) = edit {
        val next = block(it.emotions[e] ?: EmotionDraft())
        it.copy(emotions = if (next.morphs.isEmpty() && next.actionVmd == null) it.emotions - e else it.emotions + (e to next))
    }

    fun addMorph(e: Emotion, name: String = "") {
        if ((_state.value.draft.emotions[e]?.morphs?.size ?: 0) >= CharacterInput.MAX_MORPH_ROWS) return
        val key = nextKey++
        // An empty row must survive editEmotion's "empty emotion is dropped" rule, so it is added directly.
        edit {
            val cur = it.emotions[e] ?: EmotionDraft()
            it.copy(emotions = it.emotions + (e to cur.copy(morphs = cur.morphs + MorphRow(key, CharacterInput.sanitizeLine(name, CharacterInput.MORPH_NAME_MAX), 1f))))
        }
    }

    /** Fills every emotion that has no morph rows yet from the model's morph names; rows the user made are kept. */
    fun suggestMorphs() {
        val suggestions = EmotionMorphSuggester.suggest(_state.value.morphNames)
        if (suggestions.isEmpty()) return
        edit { d ->
            var next = d.emotions
            for ((e, specs) in suggestions) {
                val cur = next[e] ?: EmotionDraft()
                if (cur.morphs.isNotEmpty()) continue
                val rows = specs.take(CharacterInput.MAX_MORPH_ROWS).map { MorphRow(nextKey++, it.name, it.weight) }
                next = next + (e to cur.copy(morphs = rows))
            }
            d.copy(emotions = next)
        }
    }

    fun setMorphName(e: Emotion, key: Int, name: String) = editRow(e, key) { it.copy(name = CharacterInput.sanitizeLine(name, CharacterInput.MORPH_NAME_MAX)) }

    fun setMorphWeight(e: Emotion, key: Int, w: Float) = editRow(e, key) { it.copy(weight = CharacterInput.clampWeight(w)) }

    private fun editRow(e: Emotion, key: Int, f: (MorphRow) -> MorphRow) = edit {
        val cur = it.emotions[e] ?: return@edit it
        it.copy(emotions = it.emotions + (e to cur.copy(morphs = cur.morphs.map { r -> if (r.key == key) f(r) else r })))
    }

    fun removeMorph(e: Emotion, key: Int) = edit {
        val cur = it.emotions[e] ?: return@edit it
        val next = cur.copy(morphs = cur.morphs.filterNot { r -> r.key == key })
        it.copy(emotions = if (next.morphs.isEmpty() && next.actionVmd == null) it.emotions - e else it.emotions + (e to next))
    }

    fun setEmotionAction(e: Emotion, file: PickedFile) {
        if (_state.value.busy != EditorBusy.NONE) return
        if (!isVmd(file.name)) { _state.update { it.copy(motionProblem = ImportProblem.NOT_VMD) }; return }
        _state.update { it.copy(busy = EditorBusy.MOTION, motionProblem = null) }
        importJob = launch {
            try {
                val path = port.importMotion(file.uri, file.name)
                sessionImports += path
                val old = _state.value.draft.emotions[e]?.actionVmd
                editEmotion(e) { it.copy(actionVmd = path) }
                if (old != null) releaseLater(listOf(old))
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                _state.update { it.copy(motionProblem = problemOf(ex)) }
            } finally {
                _state.update { it.copy(busy = EditorBusy.NONE) }
            }
        }
    }

    fun clearEmotionAction(e: Emotion) {
        val old = _state.value.draft.emotions[e]?.actionVmd ?: return
        editEmotion(e) { it.copy(actionVmd = null) }
        releaseLater(listOf(old))
    }

    // ---- transform ----------------------------------------------------------------------------------------------

    fun setX(v: Float) = edit { it.copy(x = v.coerceIn(CharacterInput.X_MIN, CharacterInput.X_MAX)) }
    fun setY(v: Float) = edit { it.copy(y = v.coerceIn(CharacterInput.Y_MIN, CharacterInput.Y_MAX)) }
    fun setScale(v: Float) = edit { it.copy(scale = v.coerceIn(CharacterInput.SCALE_MIN, CharacterInput.SCALE_MAX)) }
    fun setRotY(v: Float) = edit { it.copy(rotYDeg = v.coerceIn(CharacterInput.ROT_MIN, CharacterInput.ROT_MAX)) }
    fun resetTransform() = edit { it.copy(x = 0f, y = 0f, scale = 1f, rotYDeg = 0f) }

    // ---- save / leave -------------------------------------------------------------------------------------------

    fun save() {
        val s = _state.value
        if (s.busy != EditorBusy.NONE || s.loading || s.loadFailed) return
        val d = s.draft
        val name = d.name.trim()
        if (name.isEmpty() || name.length > CharacterInput.NAME_MAX) {
            _state.update { it.copy(nameError = true) }
            return
        }
        val persona = CharacterInput.sanitizePersona(d.persona)
        _state.update { it.copy(busy = EditorBusy.SAVING, saveFailed = false, nameError = false) }
        saveJob = launch {
            try {
                val character = draftCharacter(s.id, d, name, persona)
                val id = port.save(character)
                val saved = d.copy(name = name, persona = persona)
                baseline = saved
                val stillOwned = character.assetPaths().toSet()
                val candidates = originalAssets + sessionImports
                originalAssets = stillOwned
                sessionImports.clear()
                _state.update { it.copy(id = id, draft = saved, dirty = false, justSaved = true, busy = EditorBusy.NONE) }
                releaseLater(candidates - stillOwned)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(saveFailed = true, busy = EditorBusy.NONE) }
            }
        }
    }

    private fun draftCharacter(id: Long, d: CharacterDraft, name: String, persona: String) = Character(
        id = id,
        displayName = name,
        modelPmx = d.modelPmx,
        persona = persona,
        idleVmds = d.idleVmds.distinct(),
        emotionMap = emotionMapOf(d),
        transform = Transform(d.x, d.y, d.scale, d.rotYDeg),
    )

    // ---- card export ---------------------------------------------------------------------------------------------

    /** Opens the terms reminder. Needs a valid name (like saving); not while loading, busy or already exporting. */
    fun requestExport() {
        val s = _state.value
        if (s.busy != EditorBusy.NONE || s.loading || s.loadFailed) return
        val name = s.draft.name.trim()
        if (name.isEmpty() || name.length > CharacterInput.NAME_MAX) {
            _state.update { it.copy(nameError = true) }
            return
        }
        _state.update { it.copy(confirmExport = true, exportProblem = null, nameError = false) }
    }

    fun dismissExport() = _state.update { it.copy(confirmExport = false) }

    /** Writes what the form shows right now (unsaved changes included, nothing is saved) to [dest]. */
    fun exportCard(dest: Uri) {
        val s = _state.value
        if (s.busy != EditorBusy.NONE || s.loading || s.loadFailed) return
        val d = s.draft
        val name = d.name.trim()
        if (name.isEmpty() || name.length > CharacterInput.NAME_MAX) {
            _state.update { it.copy(nameError = true, confirmExport = false) }
            return
        }
        val character = draftCharacter(s.id, d, name, CharacterInput.sanitizePersona(d.persona))
        _state.update { it.copy(confirmExport = false, busy = EditorBusy.EXPORTING, exportProblem = null, justExported = false) }
        launch {
            try {
                port.exportCard(character, dest)
                _state.update { it.copy(justExported = true) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(exportProblem = e.toCardProblem()) }
            } finally {
                _state.update { it.copy(busy = EditorBusy.NONE) }
            }
        }
    }

    fun exportShown() = _state.update { it.copy(justExported = false, exportProblem = null) }

    private fun emotionMapOf(d: CharacterDraft): Map<Emotion, EmotionAction> =
        d.emotions.mapNotNull { (e, draft) ->
            val rows = LinkedHashMap<String, Float>()
            draft.morphs.forEach { r -> r.name.trim().takeIf { n -> n.isNotEmpty() }?.let { n -> rows[n] = CharacterInput.clampWeight(r.weight) } }
            if (rows.isEmpty() && draft.actionVmd == null) null
            else e to EmotionAction(rows.map { (n, w) -> MorphSpec(n, w) }, draft.actionVmd)
        }.toMap()

    fun savedShown() = _state.update { it.copy(justSaved = false) }

    /** Back pressed: true = leave now; false = unsaved changes, the confirm dialog is shown. */
    fun onBackRequested(): Boolean {
        val s = _state.value
        if (s.exporting) return false // wait: leaving now would delete the files being written into the card
        if (!s.dirty) { cleanupSession(); return true }
        _state.update { it.copy(confirmDiscard = true) }
        return false
    }

    fun dismissDiscard() = _state.update { it.copy(confirmDiscard = false) }

    /** 「破棄」: drops the changes and deletes the files imported during this session. */
    fun discard() {
        if (_state.value.exporting) return
        _state.update { it.copy(confirmDiscard = false) }
        cleanupSession()
    }

    private fun cleanupSession() {
        importJob?.cancel()
        val paths = sessionImports.toList()
        sessionImports.clear()
        releaseLater(paths)
    }

    override fun onCleared() {
        // Left without saving (screen gone): do not leave the session's files behind.
        val paths = sessionImports.toList()
        sessionImports.clear()
        if (paths.isNotEmpty()) cleanupScope.launch { withContext(NonCancellable) { try { port.releaseAssets(paths) } catch (_: Exception) { } } }
    }

    /** Deletion of unreferenced files must also finish when the screen is left right away. */
    private fun releaseLater(paths: Collection<String>) {
        if (paths.isEmpty()) return
        cleanupScope.launch { withContext(NonCancellable) { try { port.releaseAssets(paths) } catch (_: Exception) { } } }
    }

    private fun isVmd(name: String) = name.endsWith(".vmd", ignoreCase = true)

    private fun problemOf(e: Exception): ImportProblem = when ((e as? AssetImportException)?.error) {
        AssetError.NO_PMX -> ImportProblem.NO_PMX
        AssetError.INVALID_PATH -> ImportProblem.INVALID_PATH
        AssetError.TOO_LARGE -> ImportProblem.TOO_LARGE
        else -> ImportProblem.IO
    }
}

class CharacterEditorViewModelFactory(private val port: CharacterEditorPort, private val characterId: Long) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(CharacterEditorViewModel::class.java)) { "Unknown ViewModel $modelClass" }
        return CharacterEditorViewModel(port, characterId) as T
    }
}
