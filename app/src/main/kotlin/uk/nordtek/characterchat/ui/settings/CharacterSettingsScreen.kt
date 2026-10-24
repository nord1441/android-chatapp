package uk.nordtek.characterchat.ui.settings

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.nordtek.characterchat.AppContainer
import uk.nordtek.characterchat.R
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.importer.DocumentFileNode

/**
 * Holds the editor's own ViewModelStore so that leaving the editor (save, discard, back) really drops its state: a
 * ViewModel keyed in the activity's store would otherwise bring the old draft back the next time "new" is opened.
 * Rotation keeps this holder (it is an activity-scoped ViewModel), so the draft survives rotation.
 */
class EditorStoreHolder : ViewModel() {
    var store = ViewModelStore()
        private set

    fun reset() {
        store.clear()
        store = ViewModelStore()
    }

    override fun onCleared() = store.clear()
}

/** Character list and, one level deeper, the editor. The position is saved with rememberSaveable. */
@Composable
fun CharacterSettingsScreen(
    container: AppContainer,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** Tells the chat screen's view model to switch (it also persists the choice). */
    onCharacterSelected: (Long) -> Unit = {},
    /** Opens the editor for a new character first; closing it then leaves this screen ([onBack]) instead of showing the list. */
    startWithNew: Boolean = false,
) {
    // null = list, 0 = new character, otherwise the id being edited
    var editing by rememberSaveable { mutableStateOf<Long?>(if (startWithNew) 0L else null) }
    val holder: EditorStoreHolder = viewModel()
    val close = { holder.reset(); if (startWithNew) onBack() else editing = null }
    val id = editing
    if (id == null) {
        CharacterListScreen(container, onBack, onCharacterSelected, onNew = { editing = 0L }, onEdit = { editing = it }, modifier = modifier)
    } else {
        val owner = remember(holder.store) {
            object : ViewModelStoreOwner { override val viewModelStore: ViewModelStore = holder.store }
        }
        CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
            CharacterEditorScreen(container, id, onClose = close, modifier = modifier)
        }
    }
}

@Composable
private fun CharacterListScreen(
    container: AppContainer,
    onBack: () -> Unit,
    onCharacterSelected: (Long) -> Unit,
    onNew: () -> Unit,
    onEdit: (Long) -> Unit,
    modifier: Modifier,
) {
    val vm: CharacterListViewModel = viewModel(factory = CharacterListViewModelFactory(container.characterListPort()))
    val state by vm.state.collectAsStateWithLifecycle()
    val cb = remember(vm, onBack, onNew, onEdit, onCharacterSelected) {
        CharacterListCallbacks(
            onBack = onBack,
            onNew = onNew,
            onEdit = onEdit,
            onSelect = { vm.select(it); onCharacterSelected(it) },
            onRequestDelete = vm::requestDelete,
            onConfirmDelete = vm::confirmDelete,
            onDismissDelete = vm::dismissDelete,
        )
    }
    CharacterListContent(state, cb, modifier)
}

@Composable
private fun CharacterEditorScreen(container: AppContainer, id: Long, onClose: () -> Unit, modifier: Modifier) {
    val vm: CharacterEditorViewModel = viewModel(factory = CharacterEditorViewModelFactory(container.characterEditorPort(), id))
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    BackHandler { if (vm.onBackRequested()) onClose() }
    LaunchedEffect(state.justSaved) {
        if (state.justSaved) {
            Toast.makeText(context, R.string.editor_saved, Toast.LENGTH_SHORT).show()
            vm.savedShown()
            onClose()
        }
    }

    val pickModel = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val doc = DocumentFile.fromTreeUri(context, uri)
            if (doc != null) vm.importModel(DocumentFileNode(doc, context))
        }
    }
    val pickMotions = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) scope.launch { vm.addIdleMotions(resolveNames(context, uris)) }
    }
    var actionFor by rememberSaveable { mutableStateOf<String?>(null) }
    val pickAction = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val e = actionFor?.let { n -> Emotion.entries.firstOrNull { it.name == n } }
        if (uri != null && e != null) scope.launch { resolveNames(context, listOf(uri)).firstOrNull()?.let { vm.setEmotionAction(e, it) } }
    }

    val cb = remember(vm) {
        CharacterEditorCallbacks(
            onBack = { if (vm.onBackRequested()) onClose() },
            onName = vm::setName,
            onPersona = vm::setPersona,
            onPickModel = { pickModel.launch(null) },
            onClearModel = vm::clearModel,
            onPickMotions = { pickMotions.launch(arrayOf("*/*")) },
            onRemoveIdle = vm::removeIdleMotion,
            onSuggestMorphs = vm::suggestMorphs,
            onAddMorph = { vm.addMorph(it) },
            onMorphName = vm::setMorphName,
            onMorphWeight = vm::setMorphWeight,
            onRemoveMorph = vm::removeMorph,
            onPickAction = { actionFor = it.name; pickAction.launch(arrayOf("*/*")) },
            onClearAction = vm::clearEmotionAction,
            onX = vm::setX,
            onY = vm::setY,
            onScale = vm::setScale,
            onRotY = vm::setRotY,
            onResetTransform = vm::resetTransform,
            onSave = vm::save,
            onConfirmDiscard = { vm.discard(); onClose() },
            onDismissDiscard = vm::dismissDiscard,
        )
    }
    CharacterEditorContent(state, cb, modifier)
}

/** Display names come from the document provider (off the main thread); an unknown name is empty and thus rejected as not .vmd. */
private suspend fun resolveNames(context: Context, uris: List<Uri>): List<PickedFile> = withContext(Dispatchers.IO) {
    uris.map { uri ->
        val name = try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
        PickedFile(uri, name.orEmpty())
    }
}
