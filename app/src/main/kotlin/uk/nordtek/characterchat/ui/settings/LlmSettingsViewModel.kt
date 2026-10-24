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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uk.nordtek.characterchat.data.LlmSelection
import uk.nordtek.characterchat.data.Provider
import uk.nordtek.characterchat.llm.ApiKeyValidator
import uk.nordtek.characterchat.llm.LlmErrorKind
import uk.nordtek.characterchat.llm.LlmSettingsService
import uk.nordtek.characterchat.llm.ModelsResult
import uk.nordtek.characterchat.llm.SAKANA_CAPABILITIES
import uk.nordtek.characterchat.llm.SaveKeyOutcome

sealed interface TestState {
    data object Idle : TestState
    data object Running : TestState
    data object NoKey : TestState
    data class Success(val modelCount: Int) : TestState
    data class Failure(val kind: LlmErrorKind) : TestState
}

enum class KeyError { EMPTY, ILLEGAL_CHARACTER, TOO_LONG, STORE_FAILED }

/** One provider's card. Holds only the MASKED key; the key text never enters any state object. */
data class LlmCardState(
    val provider: Provider,
    val maskedKey: String? = null,
    val test: TestState = TestState.Idle,
    val models: List<String> = emptyList(),
    val modelsLoading: Boolean = false,
    /** A model-list fetch finished with nothing usable: show the free-text field. */
    val modelsUnavailable: Boolean = false,
    val model: String = "",
    /** The active provider's model differs from the saved selection. */
    val modelDirty: Boolean = false,
    val selected: Boolean = false,
    /** 「使用する」 was pressed without a model. */
    val needModel: Boolean = false,
    /** The typed model name contains characters outside `[A-Za-z0-9._:/-]` (or is too long). */
    val modelInvalid: Boolean = false,
    /** Tool calls (memory search) are disabled for this provider; driven by SAKANA_CAPABILITIES.tools. */
    val toolsDisabledNote: Boolean = false,
) {
    val hasKey: Boolean get() = maskedKey != null
}

data class LlmSettingsState(
    val cards: List<LlmCardState>,
    val keyDialog: Provider? = null,
    val keyDialogError: KeyError? = null,
    val savingKey: Boolean = false,
    val confirmDeleteKey: Provider? = null,
)

class LlmSettingsViewModel(
    private val service: LlmSettingsService,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : ViewModel() {
    // Model texts typed or picked but not yet persisted, per provider (a model name is not a secret).
    private var drafts = mapOf<Provider, String>()
    private var selection: LlmSelection? = null
    private var remembered = mapOf<Provider, String>()
    private var cards: Map<Provider, LlmCardState> = Provider.values().associateWith { initialCard(it) }

    private val _state = MutableStateFlow(LlmSettingsState(cards = cards.values.toList()))
    val state: StateFlow<LlmSettingsState> = _state.asStateFlow()

    private fun launch(block: suspend () -> Unit): Job = viewModelScope.launch(dispatcher) { block() }

    init {
        launch { service.selection.collect { selection = it; publish() } }
        launch { service.rememberedModels.collect { remembered = it; publish() } }
        launch { refreshKeys() }
    }

    private fun initialCard(p: Provider) = LlmCardState(
        provider = p,
        toolsDisabledNote = p == Provider.SAKANA && !SAKANA_CAPABILITIES.tools,
    )

    private suspend fun refreshKeys() {
        val masked = service.keyStatuses()
        cards = cards.mapValues { (p, c) -> c.copy(maskedKey = masked[p]) }
        publish()
    }

    /** Rebuilds the visible state from the pieces. */
    private fun publish() {
        val sel = selection
        val list = Provider.values().map { p ->
            val c = cards.getValue(p)
            val saved = sel?.takeIf { it.provider == p }?.model ?: remembered[p].orEmpty()
            val draft = drafts[p]
            c.copy(
                model = draft ?: saved,
                modelDirty = sel?.provider == p && draft != null && draft.trim() != sel.model,
                selected = sel?.provider == p,
            )
        }
        _state.update { it.copy(cards = list) }
    }

    private fun updateCard(p: Provider, f: (LlmCardState) -> LlmCardState) {
        cards = cards + (p to f(cards.getValue(p)))
        publish()
    }

    // ---- key dialog ---------------------------------------------------------------------------------------------

    fun openKeyDialog(p: Provider) = _state.update { it.copy(keyDialog = p, keyDialogError = null, savingKey = false) }

    fun dismissKeyDialog() = _state.update { it.copy(keyDialog = null, keyDialogError = null, savingKey = false) }

    /** [raw] is validated and stored by the service; it is not kept here. */
    fun saveKey(p: Provider, raw: String) {
        if (_state.value.savingKey) return
        _state.update { it.copy(savingKey = true, keyDialogError = null) }
        launch {
            when (val out = service.saveKey(p, raw)) {
                is SaveKeyOutcome.Saved -> {
                    updateCard(p) { it.copy(maskedKey = out.masked, test = TestState.Idle, models = emptyList(), modelsUnavailable = false) }
                    dismissKeyDialog()
                }
                is SaveKeyOutcome.Invalid -> _state.update { it.copy(savingKey = false, keyDialogError = out.reason.toError()) }
                SaveKeyOutcome.StoreFailed -> _state.update { it.copy(savingKey = false, keyDialogError = KeyError.STORE_FAILED) }
            }
        }
    }

    private fun ApiKeyValidator.Reason.toError() = when (this) {
        ApiKeyValidator.Reason.EMPTY -> KeyError.EMPTY
        ApiKeyValidator.Reason.TOO_LONG -> KeyError.TOO_LONG
        ApiKeyValidator.Reason.ILLEGAL_CHARACTER -> KeyError.ILLEGAL_CHARACTER
    }

    fun requestDeleteKey(p: Provider) = _state.update { it.copy(confirmDeleteKey = p) }

    fun dismissDeleteKey() = _state.update { it.copy(confirmDeleteKey = null) }

    fun confirmDeleteKey() {
        val p = _state.value.confirmDeleteKey ?: return
        _state.update { it.copy(confirmDeleteKey = null) }
        launch {
            service.clearKey(p)
            updateCard(p) { it.copy(maskedKey = null, test = TestState.Idle, models = emptyList(), modelsUnavailable = false, needModel = false) }
        }
    }

    // ---- connection test / model list --------------------------------------------------------------------------------

    fun testConnection(p: Provider) {
        if (cards.getValue(p).test == TestState.Running) return
        updateCard(p) { it.copy(test = TestState.Running) }
        launch { applyModels(p, service.fetchModels(p), reportTest = true) }
    }

    fun loadModels(p: Provider) {
        if (cards.getValue(p).modelsLoading) return
        updateCard(p) { it.copy(modelsLoading = true) }
        launch { applyModels(p, service.fetchModels(p), reportTest = false) }
    }

    private fun applyModels(p: Provider, r: ModelsResult, reportTest: Boolean) = updateCard(p) { c ->
        val models = (r as? ModelsResult.Success)?.models.orEmpty()
        val test = when (r) {
            ModelsResult.NoKey -> TestState.NoKey
            is ModelsResult.Success -> TestState.Success(r.models.size)
            is ModelsResult.Failure -> TestState.Failure(r.kind)
        }
        c.copy(
            test = if (reportTest) test else c.test.takeIf { it != TestState.Running } ?: TestState.Idle,
            models = models, modelsLoading = false, modelsUnavailable = models.isEmpty(),
        )
    }

    // ---- model choice / active LLM ---------------------------------------------------------------------------------

    /** Typing: only the draft changes (saved by [saveModel] / [useProvider]). */
    fun onModelChange(p: Provider, text: String) {
        drafts = drafts + (p to text)
        updateCard(p) { it.copy(needModel = false, modelInvalid = false) }
    }

    /** Picking from the list: persisted at once when [p] is the active provider. */
    fun onModelPicked(p: Provider, model: String) {
        drafts = drafts + (p to model)
        updateCard(p) { it.copy(needModel = false, modelInvalid = false) }
        if (selection?.provider == p) saveModel(p)
    }

    fun saveModel(p: Provider) = persistSelection(p)

    /** The 「使用する」 radio. */
    fun useProvider(p: Provider) = persistSelection(p)

    private fun persistSelection(p: Provider) {
        val model = _state.value.cards.first { it.provider == p }.model.trim()
        if (model.isEmpty()) {
            updateCard(p) { it.copy(needModel = true) }
            return
        }
        launch {
            if (service.select(LlmSelection(p, model))) {
                selection = LlmSelection(p, model) // optimistic: the settings stream confirms it a moment later
                remembered = remembered + (p to model)
                drafts = drafts - p
                updateCard(p) { it.copy(needModel = false, modelInvalid = false) }
            } else {
                updateCard(p) { it.copy(needModel = false, modelInvalid = true) }
            }
        }
    }
}

class LlmSettingsViewModelFactory(private val service: LlmSettingsService) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(LlmSettingsViewModel::class.java)) { "Unknown ViewModel $modelClass" }
        return LlmSettingsViewModel(service) as T
    }
}
