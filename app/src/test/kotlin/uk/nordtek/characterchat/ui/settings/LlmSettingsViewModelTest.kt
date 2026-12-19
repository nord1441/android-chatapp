package uk.nordtek.characterchat.ui.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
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
import uk.nordtek.characterchat.data.SecretStore
import uk.nordtek.characterchat.data.SettingsStore
import uk.nordtek.characterchat.data.settingsCorruptionHandler
import uk.nordtek.characterchat.llm.LlmErrorKind
import uk.nordtek.characterchat.llm.LlmException
import uk.nordtek.characterchat.llm.LlmKeyStore
import uk.nordtek.characterchat.llm.LlmSettingsService
import uk.nordtek.characterchat.llm.SAKANA_CAPABILITIES
import uk.nordtek.characterchat.llm.ScriptedModelsClient
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class LlmSettingsViewModelTest {
    private lateinit var scope: CoroutineScope
    private lateinit var file: File
    private lateinit var settings: SettingsStore
    private val puts = mutableListOf<Pair<String, String>>()
    private val secrets: SecretStore = object : SecretStore by InMemorySecretStore() {
        private val inner = InMemorySecretStore()
        override fun get(key: String) = inner.get(key)
        override fun put(key: String, value: String) { puts += key to value; inner.put(key, value) }
        override fun putDurable(key: String, value: String) = put(key, value)
        override fun remove(key: String) = inner.remove(key)
        override fun removeDurable(key: String) = inner.remove(key)
    }
    private var models: () -> List<String> = { listOf("m1", "m2") }
    private lateinit var vm: LlmSettingsViewModel

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        scope = CoroutineScope(Dispatchers.IO)
        file = File.createTempFile("settings", ".preferences_pb").also { it.delete() }
        settings = SettingsStore(PreferenceDataStoreFactory.create(corruptionHandler = settingsCorruptionHandler, scope = scope, produceFile = { file }))
        val keys = LlmKeyStore(secrets)
        val service = LlmSettingsService(keys, settings, { if (keys.has(it.provider)) ScriptedModelsClient { models() } else null }, Dispatchers.Unconfined)
        vm = LlmSettingsViewModel(service, UnconfinedTestDispatcher())
    }

    @After fun tearDown() { Dispatchers.resetMain(); scope.cancel(); file.delete() }

    private suspend fun eventually(check: suspend () -> Boolean) = withTimeout(5_000) { while (!check()) delay(10) }
    private fun card(p: Provider) = vm.state.value.cards.first { it.provider == p }

    @Test fun invalidKeyIsNotSavedAndShowsAnError() = runBlocking {
        vm.openKeyDialog(Provider.OPENAI)
        vm.saveKey(Provider.OPENAI, "sk-abc\r\nX-Evil: 1")
        eventually { vm.state.value.keyDialogError != null }
        assertEquals(KeyError.ILLEGAL_CHARACTER, vm.state.value.keyDialogError)
        assertEquals(Provider.OPENAI, vm.state.value.keyDialog) // dialog stays open
        assertTrue("the secret store must never see an invalid key", puts.isEmpty())
        assertNull(card(Provider.OPENAI).maskedKey)
        vm.saveKey(Provider.OPENAI, "   ")
        eventually { vm.state.value.keyDialogError == KeyError.EMPTY }
        vm.saveKey(Provider.OPENAI, "a".repeat(513))
        eventually { vm.state.value.keyDialogError == KeyError.TOO_LONG }
        assertTrue(puts.isEmpty())
    }

    @Test fun validKeyIsStoredTrimmedMaskedAndNeverInState() = runBlocking {
        val secret = "sk-proj-SECRETSECRET-9876"
        vm.openKeyDialog(Provider.OPENAI)
        vm.saveKey(Provider.OPENAI, " $secret\n")
        eventually { card(Provider.OPENAI).maskedKey != null }
        assertEquals("••••9876", card(Provider.OPENAI).maskedKey)
        assertNull(vm.state.value.keyDialog)
        assertEquals(listOf("llm.key.OPENAI" to secret), puts)
        val all = vm.state.value.toString() + vm.state.value.cards.joinToString { it.toString() }
        assertFalse(all, all.contains("SECRETSECRET"))
        assertFalse(all.contains(secret))
    }

    @Test fun deleteNeedsConfirmation() = runBlocking {
        vm.saveKey(Provider.GEMINI, "AIzaSyA-abcdefgh1234")
        eventually { card(Provider.GEMINI).maskedKey != null }
        vm.requestDeleteKey(Provider.GEMINI)
        assertEquals(Provider.GEMINI, vm.state.value.confirmDeleteKey)
        assertNotNull(card(Provider.GEMINI).maskedKey) // nothing happened yet
        vm.dismissDeleteKey()
        assertNotNull(card(Provider.GEMINI).maskedKey)
        vm.requestDeleteKey(Provider.GEMINI)
        vm.confirmDeleteKey()
        eventually { card(Provider.GEMINI).maskedKey == null }
        assertNull(vm.state.value.confirmDeleteKey)
        assertNull(secrets.get("llm.key.GEMINI"))
    }

    private fun assertNotNull(x: Any?) = org.junit.Assert.assertNotNull(x)

    @Test fun connectionTestSuccessFillsTheModelList() = runBlocking {
        vm.saveKey(Provider.ANTHROPIC, "sk-ant-api03-abcdefgh")
        eventually { card(Provider.ANTHROPIC).hasKey }
        vm.testConnection(Provider.ANTHROPIC)
        eventually { card(Provider.ANTHROPIC).test is TestState.Success }
        assertEquals(TestState.Success(2), card(Provider.ANTHROPIC).test)
        assertEquals(listOf("m1", "m2"), card(Provider.ANTHROPIC).models)
        assertFalse(card(Provider.ANTHROPIC).modelsUnavailable)
    }

    @Test fun modelListIsSortedAlphabeticallyIgnoringCase() = runBlocking {
        models = { listOf("openai/gpt-b", "Qwen/q1", "google/gemma", "openai/GPT-a") }
        vm.saveKey(Provider.FASTMETAL, "sk-abcdefghij")
        eventually { card(Provider.FASTMETAL).hasKey }
        vm.loadModels(Provider.FASTMETAL)
        eventually { card(Provider.FASTMETAL).models.isNotEmpty() }
        assertEquals(listOf("google/gemma", "openai/GPT-a", "openai/gpt-b", "Qwen/q1"), card(Provider.FASTMETAL).models)
    }

    @Test fun connectionTestFailureIsAFixedKind() = runBlocking {
        vm.saveKey(Provider.OPENAI, "sk-abcdefghij")
        eventually { card(Provider.OPENAI).hasKey }
        models = { throw LlmException(LlmErrorKind.INVALID_KEY, "Incorrect API key provided: sk-abcdefghij") }
        vm.testConnection(Provider.OPENAI)
        eventually { card(Provider.OPENAI).test is TestState.Failure }
        assertEquals(TestState.Failure(LlmErrorKind.INVALID_KEY), card(Provider.OPENAI).test)
        assertTrue(card(Provider.OPENAI).modelsUnavailable) // free-text fallback
    }

    @Test fun testWithoutKeyReportsNoKey() = runBlocking {
        vm.testConnection(Provider.SAKANA)
        eventually { card(Provider.SAKANA).test == TestState.NoKey }
    }

    @Test fun emptyModelListFallsBackToFreeText() = runBlocking {
        vm.saveKey(Provider.GEMINI, "AIzaSyA-abcdefgh1234")
        eventually { card(Provider.GEMINI).hasKey }
        models = { emptyList() }
        vm.loadModels(Provider.GEMINI)
        eventually { card(Provider.GEMINI).modelsUnavailable }
        assertTrue(card(Provider.GEMINI).models.isEmpty())
        assertFalse(card(Provider.GEMINI).modelsLoading)
        vm.onModelChange(Provider.GEMINI, "gemini-typed")
        assertEquals("gemini-typed", card(Provider.GEMINI).model)
    }

    @Test fun usingAProviderPersistsTheSelection() = runBlocking {
        vm.saveKey(Provider.OPENAI, "sk-abcdefghij")
        eventually { card(Provider.OPENAI).hasKey }
        vm.onModelChange(Provider.OPENAI, " gpt-x ")
        vm.useProvider(Provider.OPENAI)
        eventually { settings.llmSelection.first() != null }
        assertEquals(LlmSelection(Provider.OPENAI, "gpt-x"), settings.llmSelection.first())
        eventually { card(Provider.OPENAI).selected }
        assertEquals("gpt-x", card(Provider.OPENAI).model)
        assertFalse(card(Provider.OPENAI).modelDirty)
        assertFalse(card(Provider.ANTHROPIC).selected)
    }

    @Test fun usingAProviderWithoutAModelSavesNothing() = runBlocking {
        vm.useProvider(Provider.GEMINI)
        assertTrue(card(Provider.GEMINI).needModel)
        delay(100)
        assertNull(settings.llmSelection.first())
        vm.onModelChange(Provider.GEMINI, "g")
        assertFalse(card(Provider.GEMINI).needModel)
    }

    @Test fun aModelNameWithBadCharactersShowsTheInlineErrorAndSavesNothing() = runBlocking {
        vm.onModelChange(Provider.GEMINI, "my model?")
        vm.useProvider(Provider.GEMINI)
        eventually { card(Provider.GEMINI).modelInvalid }
        assertFalse(card(Provider.GEMINI).needModel)
        assertNull(settings.llmSelection.first())
        vm.onModelChange(Provider.GEMINI, "gemini-ok")
        assertFalse(card(Provider.GEMINI).modelInvalid)
    }

    @Test fun editingTheActiveModelMarksItDirtyAndSavesOnRequest() = runBlocking {
        settings.setLlmSelection(LlmSelection(Provider.ANTHROPIC, "claude-a"))
        eventually { card(Provider.ANTHROPIC).selected }
        vm.onModelChange(Provider.ANTHROPIC, "claude-b")
        assertTrue(card(Provider.ANTHROPIC).modelDirty)
        assertEquals(LlmSelection(Provider.ANTHROPIC, "claude-a"), settings.llmSelection.first())
        vm.saveModel(Provider.ANTHROPIC)
        eventually { settings.llmSelection.first()?.model == "claude-b" }
        assertFalse(card(Provider.ANTHROPIC).modelDirty)
    }

    @Test fun pickingFromTheListOnTheActiveProviderPersistsAtOnce() = runBlocking {
        settings.setLlmSelection(LlmSelection(Provider.OPENAI, "gpt-a"))
        eventually { card(Provider.OPENAI).selected }
        vm.onModelPicked(Provider.OPENAI, "gpt-b")
        eventually { settings.llmSelection.first()?.model == "gpt-b" }
        // another provider: only a draft
        vm.onModelPicked(Provider.GEMINI, "gem")
        delay(100)
        assertEquals(LlmSelection(Provider.OPENAI, "gpt-b"), settings.llmSelection.first())
        assertEquals("gem", card(Provider.GEMINI).model)
    }

    @Test fun sakanaToolNoteFollowsTheCapabilityConstant() {
        assertEquals(!SAKANA_CAPABILITIES.tools, card(Provider.SAKANA).toolsDisabledNote)
        assertFalse(card(Provider.OPENAI).toolsDisabledNote)
        assertFalse(card(Provider.ANTHROPIC).toolsDisabledNote)
        assertFalse(card(Provider.GEMINI).toolsDisabledNote)
    }
}
