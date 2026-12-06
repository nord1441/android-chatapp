package uk.nordtek.characterchat.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import uk.nordtek.characterchat.background.BackgroundType

class SettingsStoreTest {
    private lateinit var scope: CoroutineScope
    private lateinit var dsFile: File
    private lateinit var ds: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>
    private lateinit var store: SettingsStore

    @Before fun setUp() {
        scope = CoroutineScope(Dispatchers.IO)
        dsFile = File.createTempFile("settings", ".preferences_pb").also { it.delete() }
        ds = PreferenceDataStoreFactory.create(corruptionHandler = settingsCorruptionHandler, scope = scope, produceFile = { dsFile })
        store = SettingsStore(ds)
    }
    @Test fun corruptFileYieldsDefaults() = runBlocking {
        dsFile.writeBytes(ByteArray(64) { (it * 7 + 3).toByte() })
        assertNull(store.llmSelection.first()); assertNull(store.background.first())
        store.setNotionDatabaseId("x")
        assertEquals("x", store.notionDatabaseId.first())
    }

    @After fun tearDown() { scope.cancel(); dsFile.delete() }

    @Test fun defaultsAreNull() = runBlocking {
        assertNull(store.llmSelection.first()); assertNull(store.notionDatabaseId.first()); assertNull(store.background.first())
    }

    @Test fun llmSelectionRoundTrip() = runBlocking {
        store.setLlmSelection(LlmSelection(Provider.SAKANA, "fugu"))
        assertEquals(LlmSelection(Provider.SAKANA, "fugu"), store.llmSelection.first())
    }

    @Test fun lastModelIsRememberedPerProvider() = runBlocking {
        assertEquals(emptyMap<Provider, String>(), store.llmModels.first())
        store.setLlmSelection(LlmSelection(Provider.OPENAI, "gpt-a"))
        store.setLlmSelection(LlmSelection(Provider.ANTHROPIC, "claude-b"))
        store.setLlmSelection(LlmSelection(Provider.OPENAI, "gpt-c"))
        assertEquals(mapOf(Provider.OPENAI to "gpt-c", Provider.ANTHROPIC to "claude-b"), store.llmModels.first())
        assertEquals(LlmSelection(Provider.OPENAI, "gpt-c"), store.llmSelection.first())
    }

    @Test fun unknownProviderGivesNullSelection() = runBlocking {
        ds.edit { it[stringPreferencesKey("llm.provider")] = "BOGUS"; it[stringPreferencesKey("llm.model")] = "m" }
        assertNull(store.llmSelection.first())
    }

    @Test fun notionDatabaseIdSetAndClear() = runBlocking {
        store.setNotionDatabaseId("abc")
        assertEquals("abc", store.notionDatabaseId.first())
        store.setNotionDatabaseId(null)
        assertNull(store.notionDatabaseId.first())
    }

    @Test fun backupSettingsDefaultsAndRoundTrip() = runBlocking {
        assertFalse(store.backupEnabled.first()); assertNull(store.backupDatabaseId.first()); assertEquals(0L, store.backupNotBefore.first())
        store.setBackupEnabled(true); store.setBackupDatabaseId("db1"); store.setBackupNotBefore(1234L)
        assertTrue(store.backupEnabled.first()); assertEquals("db1", store.backupDatabaseId.first()); assertEquals(1234L, store.backupNotBefore.first())
        store.setBackupDatabaseId(null); store.setBackupEnabled(false)
        assertNull(store.backupDatabaseId.first()); assertFalse(store.backupEnabled.first())
    }

    @Test fun backupPullEnabledDefaultsToOn_roundTrips_andSurvivesAWrongType() = runBlocking {
        assertTrue(store.backupPullEnabled.first())
        store.setBackupPullEnabled(false)
        assertFalse(store.backupPullEnabled.first())
        store.setBackupPullEnabled(true)
        assertTrue(store.backupPullEnabled.first())
        ds.edit { it[stringPreferencesKey("backup.pullEnabled")] = "no" }
        assertTrue(store.backupPullEnabled.first())
    }

    @Test fun wronglyTypedBackupValuesFallBackToDefaults() = runBlocking {
        ds.edit {
            it[stringPreferencesKey("backup.enabled")] = "yes"
            it[stringPreferencesKey("backup.notBefore")] = "x"
        }
        assertFalse(store.backupEnabled.first()); assertEquals(0L, store.backupNotBefore.first())
    }

    @Test fun backgroundRoundTripAndClear() = runBlocking {
        store.setBackground(BackgroundSetting("content://x/y", BackgroundType.VIDEO))
        assertEquals(BackgroundSetting("content://x/y", BackgroundType.VIDEO), store.background.first())
        store.setBackground(null)
        assertNull(store.background.first())
    }

    @Test fun unknownBackgroundTypeFallsBackToImage() = runBlocking {
        ds.edit { it[stringPreferencesKey("background.path")] = "p"; it[stringPreferencesKey("background.type")] = "GIF" }
        assertEquals(BackgroundSetting("p", BackgroundType.IMAGE), store.background.first())
    }

    @Test fun missingBackgroundTypeFallsBackToImage() = runBlocking {
        ds.edit { it[stringPreferencesKey("background.path")] = "p" }
        assertEquals(BackgroundSetting("p", BackgroundType.IMAGE), store.background.first())
    }

    @Test fun selectedCharacterIdDefaultsToNullAndRoundTrips() = runBlocking {
        assertNull(store.selectedCharacterId.first())
        store.setSelectedCharacterId(42L)
        assertEquals(42L, store.selectedCharacterId.first())
        store.setSelectedCharacterId(null)
        assertNull(store.selectedCharacterId.first())
    }

    @Test fun selectedCharacterIdIsIndependentOfOtherSettings() = runBlocking {
        store.setSelectedCharacterId(7L)
        store.setLlmSelection(LlmSelection(Provider.OPENAI, "gpt"))
        store.setNotionDatabaseId("db")
        assertEquals(7L, store.selectedCharacterId.first())
    }

    @Test fun onboardingFlagsDefaultToFalseAndNull() = runBlocking {
        assertFalse(store.onboardingDone.first()); assertNull(store.consentAcceptedAt.first())
    }

    @Test fun voiceChoiceDefaultsToDeviceDefaultAndPersists() = runBlocking {
        assertEquals(VoiceChoice(), store.voiceChoice.first())
        store.setVoiceChoice(VoiceChoice("com.example.tts", "ja-voice-1"))
        assertEquals(VoiceChoice("com.example.tts", "ja-voice-1"), store.voiceChoice.first())
        store.setVoiceChoice(VoiceChoice("com.example.other"))
        assertEquals(VoiceChoice("com.example.other", null), store.voiceChoice.first())
        store.setVoiceChoice(VoiceChoice())
        assertEquals(VoiceChoice(), store.voiceChoice.first())
    }

    @Test fun wronglyTypedVoiceChoiceReadsAsDefault() = runBlocking {
        ds.edit { it[intPreferencesKey("voice.engine")] = 1; it[intPreferencesKey("voice.name")] = 2 }
        assertEquals(VoiceChoice(), store.voiceChoice.first())
    }

    @Test fun voiceModeDefaultsToFalseAndPersists() = runBlocking {
        assertFalse(store.voiceModeEnabled.first())
        store.setVoiceModeEnabled(true)
        assertTrue(store.voiceModeEnabled.first())
        store.setVoiceModeEnabled(false)
        assertFalse(store.voiceModeEnabled.first())
    }

    @Test fun voicePitchAndRateDefaultToOneAndPersist() = runBlocking {
        assertEquals(1f, store.voicePitch.first(), 0f)
        assertEquals(1f, store.voiceRate.first(), 0f)
        store.setVoicePitch(0.8f); store.setVoiceRate(1.5f)
        assertEquals(0.8f, store.voicePitch.first(), 0f)
        assertEquals(1.5f, store.voiceRate.first(), 0f)
    }

    @Test fun voicePitchAndRateAreClampedToTheSupportedRange() = runBlocking {
        store.setVoicePitch(9f); store.setVoiceRate(0.01f)
        assertEquals(2f, store.voicePitch.first(), 0f)
        assertEquals(0.5f, store.voiceRate.first(), 0f)
        store.setVoicePitch(0.1f)
        assertEquals(0.5f, store.voicePitch.first(), 0f)
    }

    @Test fun onboardingFlagsPersist() = runBlocking {
        store.setConsentAcceptedAt(1_700_000_000_000L); store.setOnboardingDone(true)
        assertEquals(1_700_000_000_000L, store.consentAcceptedAt.first()); assertTrue(store.onboardingDone.first())
        val reopened = SettingsStore(ds)
        assertTrue(reopened.onboardingDone.first())
        store.setOnboardingDone(false)
        assertFalse(store.onboardingDone.first())
    }

    @Test fun corruptFileMeansOnboardingNotDone() = runBlocking {
        dsFile.writeBytes(ByteArray(64) { (it * 5 + 1).toByte() })
        assertFalse(store.onboardingDone.first()); assertNull(store.consentAcceptedAt.first())
    }

    @Test fun wrongTypedValuesFallBackToDefaults() = runBlocking {
        ds.edit { it[stringPreferencesKey("onboarding.done")] = "yes"; it[stringPreferencesKey("consent.acceptedAt")] = "x" }
        assertFalse(store.onboardingDone.first()); assertNull(store.consentAcceptedAt.first())
    }

    @Test fun proactiveDefaults() = runBlocking {
        assertFalse(store.proactiveEnabled.first())
        assertEquals(180, store.proactiveIdleMinutes.first())
        assertNull(store.proactiveMessageId.first())
    }

    @Test fun proactiveRoundTrip() = runBlocking {
        store.setProactiveEnabled(true); store.setProactiveIdleMinutes(90); store.setProactiveMessageId(42L)
        assertTrue(store.proactiveEnabled.first())
        assertEquals(90, store.proactiveIdleMinutes.first())
        assertEquals(42L, store.proactiveMessageId.first())
    }

    @Test fun proactiveIdleIsClamped() = runBlocking {
        store.setProactiveIdleMinutes(10)
        assertEquals(30, store.proactiveIdleMinutes.first())
        store.setProactiveIdleMinutes(5000)
        assertEquals(1440, store.proactiveIdleMinutes.first())
    }

    @Test fun proactiveMessageIdCanBeCleared() = runBlocking {
        store.setProactiveMessageId(7L)
        store.setProactiveMessageId(null)
        assertNull(store.proactiveMessageId.first())
    }
}
