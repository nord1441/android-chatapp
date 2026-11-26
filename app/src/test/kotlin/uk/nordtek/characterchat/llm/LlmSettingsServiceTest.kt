package uk.nordtek.characterchat.llm

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import uk.nordtek.characterchat.data.InMemorySecretStore
import uk.nordtek.characterchat.data.LlmSelection
import uk.nordtek.characterchat.data.Provider
import uk.nordtek.characterchat.data.SettingsStore
import uk.nordtek.characterchat.data.settingsCorruptionHandler
import java.io.File

class ScriptedModelsClient(private val result: () -> List<String>) : LlmClient {
    override val capabilities = LlmCapabilities(streaming = true, tools = true)
    override fun stream(request: LlmRequest): Flow<LlmEvent> = emptyFlow()
    override suspend fun listModels(): List<String> = runCatching(result).getOrDefault(emptyList())
    override suspend fun listModelsOrThrow(): List<String> = result()
}

class LlmSettingsServiceTest {
    private lateinit var scope: CoroutineScope
    private lateinit var file: File
    private lateinit var settings: SettingsStore
    private lateinit var ds: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>
    private val secrets = InMemorySecretStore()
    private val keys = LlmKeyStore(secrets)
    private var models: () -> List<String> = { listOf("m1", "m2") }
    private val requested = mutableListOf<Provider>()
    private lateinit var service: LlmSettingsService

    @Before fun setUp() {
        scope = CoroutineScope(Dispatchers.IO)
        file = File.createTempFile("settings", ".preferences_pb").also { it.delete() }
        ds = PreferenceDataStoreFactory.create(corruptionHandler = settingsCorruptionHandler, scope = scope, produceFile = { file })
        settings = SettingsStore(ds)
        service = LlmSettingsService(keys, settings, clientFor = { sel ->
            requested += sel.provider
            if (keys.has(sel.provider)) ScriptedModelsClient { models() } else null
        }, io = Dispatchers.Unconfined)
    }

    @After fun tearDown() { scope.cancel(); file.delete() }

    @Test fun saveKeyOutcomes() = runBlocking {
        assertEquals(SaveKeyOutcome.Saved("••••6789"), service.saveKey(Provider.OPENAI, " sk-12345-6789 "))
        assertEquals(SaveKeyOutcome.Invalid(ApiKeyValidator.Reason.ILLEGAL_CHARACTER), service.saveKey(Provider.OPENAI, "sk 1"))
        assertEquals("sk-12345-6789", secrets.get("llm.key.OPENAI"))
        assertEquals(SaveKeyOutcome.Invalid(ApiKeyValidator.Reason.EMPTY), service.saveKey(Provider.OPENAI, ""))
    }

    @Test fun storeFailureIsReportedWithoutLeakingTheKey() = runBlocking {
        val broken = object : uk.nordtek.characterchat.data.SecretStore by InMemorySecretStore() {
            override fun put(key: String, value: String) = throw java.security.GeneralSecurityException("boom $value")
            override fun putDurable(key: String, value: String) = put(key, value)
        }
        val s = LlmSettingsService(LlmKeyStore(broken), settings, { null }, Dispatchers.Unconfined)
        val out = s.saveKey(Provider.GEMINI, "AIzaSecretSecret1")
        assertEquals(SaveKeyOutcome.StoreFailed, out)
        assertFalse(out.toString().contains("Secret"))
    }

    @Test fun keyStatusesAreMaskedOnly() = runBlocking {
        service.saveKey(Provider.ANTHROPIC, "sk-ant-api03-abcdWXYZ")
        val st = service.keyStatuses()
        assertEquals(mapOf(Provider.OPENAI to null, Provider.SAKANA to null, Provider.ANTHROPIC to "••••WXYZ", Provider.GEMINI to null, Provider.FASTMETAL to null), st)
    }

    @Test fun fetchModelsResults() = runBlocking {
        assertEquals(ModelsResult.NoKey, service.fetchModels(Provider.OPENAI))
        service.saveKey(Provider.OPENAI, "sk-abcdefgh")
        assertEquals(ModelsResult.Success(listOf("m1", "m2")), service.fetchModels(Provider.OPENAI))
        models = { throw LlmException(LlmErrorKind.INVALID_KEY, "APIキーが無効です (HTTP 401): Incorrect API key provided: sk-abc") }
        assertEquals(ModelsResult.Failure(LlmErrorKind.INVALID_KEY), service.fetchModels(Provider.OPENAI))
        models = { throw IllegalStateException("secret sk-abcdefgh") }
        assertEquals(ModelsResult.Failure(LlmErrorKind.OTHER), service.fetchModels(Provider.OPENAI))
        models = { emptyList() }
        assertEquals(ModelsResult.Success(emptyList<String>()), service.fetchModels(Provider.OPENAI))
    }

    @Test fun selectPersistsAndRejectsBlankOrBadModelNames() = runBlocking {
        assertTrue(service.select(LlmSelection(Provider.GEMINI, "  gemini-x ")))
        assertEquals(LlmSelection(Provider.GEMINI, "gemini-x"), settings.llmSelection.first())
        assertFalse(service.select(LlmSelection(Provider.GEMINI, "  ")))
        assertFalse(service.select(LlmSelection(Provider.GEMINI, "a\nb")))
        assertFalse(service.select(LlmSelection(Provider.GEMINI, "x".repeat(129))))
        assertEquals(LlmSelection(Provider.GEMINI, "gemini-x"), settings.llmSelection.first())
    }

    @Test fun modelNamesOutsideTheAllowedCharsetAreRejected() = runBlocking {
        service.select(LlmSelection(Provider.GEMINI, "ok-model"))
        listOf("my model", "a?b", "a#b", "モデル", "gpt\u3000x", "x".repeat(129), "a b/c", "a%20b", "a;b", "a\\b").forEach {
            assertFalse("should reject '$it'", service.select(LlmSelection(Provider.OPENAI, it)))
        }
        assertEquals(LlmSelection(Provider.GEMINI, "ok-model"), settings.llmSelection.first())
        listOf("gpt-4o", "models/gemini-2.5-pro", "claude-3.5:beta", "x".repeat(128), "a.b_c-d:e/f").forEach {
            assertTrue("should accept '$it'", service.select(LlmSelection(Provider.OPENAI, " $it ")))
        }
    }

    @Test fun choicesListConfiguredProvidersWithTheirLastModel() = runBlocking {
        assertEquals(emptyList<LlmSelection>(), service.choices.first())
        service.saveKey(Provider.OPENAI, "sk-abcdefgh")
        service.saveKey(Provider.ANTHROPIC, "sk-ant-abcdefgh")
        service.saveKey(Provider.GEMINI, "AIzaabcdefgh") // key but no model chosen yet: not selectable
        settings.setLlmSelection(LlmSelection(Provider.OPENAI, "gpt-a"))
        settings.setLlmSelection(LlmSelection(Provider.ANTHROPIC, "claude-b"))
        settings.setLlmSelection(LlmSelection(Provider.SAKANA, "fugu")) // no key: excluded
        assertEquals(
            listOf(LlmSelection(Provider.OPENAI, "gpt-a"), LlmSelection(Provider.ANTHROPIC, "claude-b")),
            service.choices.first(),
        )
        service.clearKey(Provider.OPENAI)
        assertEquals(listOf(LlmSelection(Provider.ANTHROPIC, "claude-b")), service.choices.first())
    }

    @Test fun choicesIncludeTheCurrentSelectionEvenWithoutRememberedModels() = runBlocking {
        service.saveKey(Provider.GEMINI, "AIzaabcdefgh")
        // an installation that predates per-provider memory: only the global selection exists
        ds.edit {
            it[androidx.datastore.preferences.core.stringPreferencesKey("llm.provider")] = "GEMINI"
            it[androidx.datastore.preferences.core.stringPreferencesKey("llm.model")] = "gemini-old"
        }
        assertEquals(listOf(LlmSelection(Provider.GEMINI, "gemini-old")), service.choices.first())
    }
}
