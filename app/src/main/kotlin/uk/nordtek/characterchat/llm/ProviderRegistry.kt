package uk.nordtek.characterchat.llm

import okhttp3.OkHttpClient
import uk.nordtek.characterchat.data.LlmSelection
import uk.nordtek.characterchat.data.Provider
import uk.nordtek.characterchat.data.SecretStore

/**
 * Sakana capabilities. Verified on a device (sakana-namazu and fugu, 2026-10-24): streaming=true, tools=true (a Notion search tool call round-tripped).
 * See docs/superpowers/spikes/2026-10-23-sakana-notion.md and docs/superpowers/manual-checks.md.
 * Change ONLY here after the manual check (and update the pinning test in ProviderRegistryTest).
 */
internal val SAKANA_CAPABILITIES = LlmCapabilities(streaming = true, tools = true, images = true)

/**
 * FastMetal (https://fastmetal.jp, OpenAI-compatible at https://api.fastmetal.ai/v1). The docs do not state tool/image support,
 * so both are enabled optimistically and still need a device check (see docs/superpowers/specs/2026-11-26-fastmetal-provider-design.md).
 * Change ONLY here after the manual check (and update the pinning test in ProviderRegistryTest).
 */
internal val FASTMETAL_CAPABILITIES = LlmCapabilities(streaming = true, tools = true, images = true)

class ProviderRegistry(private val secrets: SecretStore, private val http: OkHttpClient) {
    /** Returns null when no (non-blank) API key is stored for the provider. */
    fun client(selection: LlmSelection): LlmClient? {
        val key = secrets.get(secretKey(selection.provider))?.takeIf { it.isNotBlank() } ?: return null
        return when (selection.provider) {
            Provider.OPENAI -> OpenAiCompatClient("https://api.openai.com", key, http, LlmCapabilities(streaming = true, tools = true, images = true))
            Provider.SAKANA -> OpenAiCompatClient("https://api.sakana.ai", key, http, SAKANA_CAPABILITIES)
            Provider.FASTMETAL -> OpenAiCompatClient("https://api.fastmetal.ai", key, http, FASTMETAL_CAPABILITIES)
            Provider.ANTHROPIC -> AnthropicClient(key, http)
            Provider.GEMINI -> GeminiClient(key, http)
        }
    }

    companion object {
        /** Secret-store name of a provider's API key. */
        fun secretKey(provider: Provider) = "llm.key.${provider.name}"
    }
}
