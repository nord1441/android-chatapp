package uk.nordtek.characterchat.llm

import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import uk.nordtek.characterchat.data.InMemorySecretStore
import uk.nordtek.characterchat.data.LlmSelection
import uk.nordtek.characterchat.data.Provider

class ProviderRegistryTest {
    private val secrets = InMemorySecretStore()
    private val registry = ProviderRegistry(secrets, OkHttpClient())

    @Test fun missingKeyReturnsNull() {
        Provider.values().forEach { assertNull(registry.client(LlmSelection(it, "m"))) }
    }

    @Test fun blankKeyReturnsNull() {
        secrets.put("llm.key.OPENAI", "   ")
        assertNull(registry.client(LlmSelection(Provider.OPENAI, "m")))
    }

    @Test fun openAi() {
        secrets.put("llm.key.OPENAI", "k")
        val c = registry.client(LlmSelection(Provider.OPENAI, "gpt")) as OpenAiCompatClient
        assertEquals("https://api.openai.com", c.base)
        assertEquals(LlmCapabilities(true, true, true), c.capabilities)
    }

    @Test fun fastmetal() {
        secrets.put("llm.key.FASTMETAL", "k")
        val c = registry.client(LlmSelection(Provider.FASTMETAL, "any-model")) as OpenAiCompatClient
        assertEquals("https://api.fastmetal.ai", c.base)
        assertEquals(FASTMETAL_CAPABILITIES, c.capabilities)
    }

    @Test fun fastmetalCapabilitiesAreOptimisticUntilDeviceCheck() {
        // Not yet verified on a device. After the manual check, update this test and the design doc together.
        assertEquals(LlmCapabilities(streaming = true, tools = true, images = true), FASTMETAL_CAPABILITIES)
    }

    @Test fun sakana() {
        secrets.put("llm.key.SAKANA", "k")
        val c = registry.client(LlmSelection(Provider.SAKANA, "fugu")) as OpenAiCompatClient
        assertEquals("https://api.sakana.ai", c.base)
        assertEquals(SAKANA_CAPABILITIES, c.capabilities)
    }

    @Test fun sakanaCapabilitiesMatchSpikeRecord() {
        // Verified on a device (2026-10-24, sakana-namazu): a Notion search tool call round-tripped, so tools=true.
        // If you flip SAKANA_CAPABILITIES after the manual check, update this test and the spike doc together.
        assertEquals(LlmCapabilities(streaming = true, tools = true, images = true), SAKANA_CAPABILITIES)
    }

    @Test fun imageCapabilities() {
        Provider.values().forEach { secrets.put("llm.key.${it.name}", "k") }
        Provider.values().forEach {
            assertTrue("$it", registry.client(LlmSelection(it, "m"))!!.capabilities.images)
        }
    }

    @Test fun anthropic() {
        secrets.put("llm.key.ANTHROPIC", "k")
        assertTrue(registry.client(LlmSelection(Provider.ANTHROPIC, "m")) is AnthropicClient)
    }

    @Test fun gemini() {
        secrets.put("llm.key.GEMINI", "k")
        assertTrue(registry.client(LlmSelection(Provider.GEMINI, "m")) is GeminiClient)
    }
}
