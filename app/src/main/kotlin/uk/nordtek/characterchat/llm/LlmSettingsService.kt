package uk.nordtek.characterchat.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import uk.nordtek.characterchat.data.LlmSelection
import uk.nordtek.characterchat.data.Provider
import uk.nordtek.characterchat.data.SettingsStore

sealed interface SaveKeyOutcome {
    /** [masked] is the only thing that leaves this layer of the key. */
    data class Saved(val masked: String) : SaveKeyOutcome
    data class Invalid(val reason: ApiKeyValidator.Reason) : SaveKeyOutcome
    /** The encrypted store failed (details are deliberately dropped: they could carry the key). */
    data object StoreFailed : SaveKeyOutcome
}

sealed interface ModelsResult {
    data object NoKey : ModelsResult
    data class Success(val models: List<String>) : ModelsResult
    /** Only the failure KIND: server texts can echo (part of) the key and are never surfaced. */
    data class Failure(val kind: LlmErrorKind) : ModelsResult
}

/** Business logic of the LLM settings screen (keys, model lists, the selected LLM); no Android types. */
class LlmSettingsService(
    private val keys: LlmKeyStore,
    private val settings: SettingsStore,
    private val clientFor: (LlmSelection) -> LlmClient?,
    private val io: CoroutineDispatcher,
) {
    val selection: Flow<LlmSelection?> = settings.llmSelection

    /** The last selected model per provider. */
    val rememberedModels: Flow<Map<Provider, String>> = settings.llmModels

    /** Selectable LLMs for the chat's switcher: per provider with a key, its last selected model. */
    val choices: Flow<List<LlmSelection>> = combine(settings.llmSelection, settings.llmModels, keys.revision) { sel, models, _ ->
        Provider.values().mapNotNull { p ->
            if (!keys.has(p)) return@mapNotNull null
            val model = sel?.takeIf { it.provider == p }?.model ?: models[p]
            model?.let { LlmSelection(p, it) }
        }
    }.distinctUntilChanged().flowOn(io)

    /** Provider -> masked key (null = no key). */
    suspend fun keyStatuses(): Map<Provider, String?> = withContext(io) { Provider.values().associateWith { keys.masked(it) } }

    suspend fun saveKey(provider: Provider, raw: String): SaveKeyOutcome = withContext(io) {
        try {
            when (val r = keys.set(provider, raw)) {
                is ApiKeyValidator.Result.Invalid -> SaveKeyOutcome.Invalid(r.reason)
                is ApiKeyValidator.Result.Valid -> keys.masked(provider)?.let { SaveKeyOutcome.Saved(it) } ?: SaveKeyOutcome.StoreFailed
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            SaveKeyOutcome.StoreFailed
        }
    }

    suspend fun clearKey(provider: Provider) = withContext(io) { keys.clear(provider) }

    /** The provider's model ids (connection test and model picker). Never throws except for cancellation. */
    suspend fun fetchModels(provider: Provider): ModelsResult = withContext(io) {
        val client = clientFor(LlmSelection(provider, "")) ?: return@withContext ModelsResult.NoKey
        try {
            ModelsResult.Success(client.listModelsOrThrow().distinct().sortedWith(String.CASE_INSENSITIVE_ORDER))
        } catch (e: CancellationException) {
            throw e
        } catch (e: LlmException) {
            ModelsResult.Failure(e.kind)
        } catch (_: Exception) {
            ModelsResult.Failure(LlmErrorKind.OTHER)
        }
    }

    /** Persists the selection; false (nothing saved) when the model name is not `[A-Za-z0-9._:/-]{1,128}` after trimming. */
    suspend fun select(selection: LlmSelection): Boolean {
        val model = selection.model.trim()
        if (!isValidModelName(model)) return false
        settings.setLlmSelection(selection.copy(model = model))
        return true
    }

    companion object {
        const val MAX_MODEL_LENGTH = 128
        private val MODEL_NAME = Regex("[A-Za-z0-9._:/-]{1,$MAX_MODEL_LENGTH}")

        /** [model] must already be trimmed. */
        fun isValidModelName(model: String): Boolean = MODEL_NAME.matches(model)
    }
}
