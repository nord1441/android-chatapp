package uk.nordtek.characterchat.llm

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import uk.nordtek.characterchat.data.Provider
import uk.nordtek.characterchat.data.SecretStore

/**
 * API keys per provider in the [SecretStore] (the names [ProviderRegistry] reads). Only keys accepted by
 * [ApiKeyValidator] are ever written. The key is never exposed except as [masked]. Calls may block on the
 * encrypted store (the key is written durably, so a process kill right after saving cannot lose it): call off the main thread. [set] can throw if the Keystore is unavailable.
 */
class LlmKeyStore(private val secrets: SecretStore) {
    private val _revision = MutableStateFlow(0)
    /** Changes whenever a key is set or cleared. */
    val revision: StateFlow<Int> = _revision.asStateFlow()

    fun has(provider: Provider): Boolean = !secrets.get(ProviderRegistry.secretKey(provider)).isNullOrBlank()

    /** `••••` + the last 4 characters (just `••••` for a short key), null when no key is stored. */
    fun masked(provider: Provider): String? {
        val key = secrets.get(ProviderRegistry.secretKey(provider))?.takeIf { it.isNotBlank() } ?: return null
        return MASK + if (key.length >= MIN_LENGTH_FOR_SUFFIX) key.takeLast(SUFFIX) else ""
    }

    /** Validates [raw]; stores it only when valid. */
    fun set(provider: Provider, raw: String): ApiKeyValidator.Result {
        val result = ApiKeyValidator.validate(raw)
        if (result is ApiKeyValidator.Result.Valid) {
            secrets.putDurable(ProviderRegistry.secretKey(provider), result.key)
            _revision.update { it + 1 }
        }
        return result
    }

    fun clear(provider: Provider) {
        secrets.remove(ProviderRegistry.secretKey(provider))
        _revision.update { it + 1 }
    }

    private companion object {
        const val MASK = "••••"
        const val SUFFIX = 4
        const val MIN_LENGTH_FOR_SUFFIX = 12
    }
}
