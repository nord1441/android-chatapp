package uk.nordtek.characterchat.llm

import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.nordtek.characterchat.data.InMemorySecretStore
import uk.nordtek.characterchat.data.Provider
import uk.nordtek.characterchat.data.SecretStore

class LlmKeyStoreTest {
    private val secrets = InMemorySecretStore()
    private val keys = LlmKeyStore(secrets)

    @Test fun validKeyIsStoredUnderTheRegistryNameAndMasked() {
        val r = keys.set(Provider.OPENAI, "  sk-proj-abcdefgh1234\n")
        assertTrue(r is ApiKeyValidator.Result.Valid)
        assertEquals("sk-proj-abcdefgh1234", secrets.get("llm.key.OPENAI"))
        assertTrue(keys.has(Provider.OPENAI))
        assertEquals("••••1234", keys.masked(Provider.OPENAI))
        assertFalse(keys.has(Provider.GEMINI))
        assertNull(keys.masked(Provider.GEMINI))
    }

    @Test fun invalidKeysNeverReachTheSecretStore() {
        val seen = mutableListOf<String>()
        val spy = object : SecretStore by InMemorySecretStore() {
            override fun put(key: String, value: String) { seen += value }
            override fun putDurable(key: String, value: String) { seen += value }
        }
        val k = LlmKeyStore(spy)
        listOf("", "  ", "sk a", "abc\r\nX-Evil: 1", "キー", "a".repeat(513)).forEach {
            assertTrue(k.set(Provider.ANTHROPIC, it) is ApiKeyValidator.Result.Invalid)
        }
        assertTrue(seen.isEmpty())
        assertFalse(k.has(Provider.ANTHROPIC))
    }

    @Test fun invalidReplacementKeepsTheOldKey() {
        keys.set(Provider.SAKANA, "sak-good-key-0001")
        keys.set(Provider.SAKANA, "bad key")
        assertEquals("sak-good-key-0001", secrets.get("llm.key.SAKANA"))
    }

    @Test fun shortKeysAreFullyMasked() {
        keys.set(Provider.GEMINI, "abcd")
        assertEquals("••••", keys.masked(Provider.GEMINI))
    }

    @Test fun keysUnderTwelveCharactersAreFullyMasked() {
        keys.set(Provider.GEMINI, "abcdefghijk") // 11
        assertEquals("••••", keys.masked(Provider.GEMINI))
        keys.set(Provider.GEMINI, "abcdefghijkl") // 12
        assertEquals("••••ijkl", keys.masked(Provider.GEMINI))
    }

    @Test fun apiKeysAreWrittenDurably() {
        val durable = mutableListOf<String>(); val plain = mutableListOf<String>()
        val rec = object : SecretStore by InMemorySecretStore() {
            override fun put(key: String, value: String) { plain += key }
            override fun putDurable(key: String, value: String) { durable += key }
        }
        LlmKeyStore(rec).set(Provider.OPENAI, "sk-proj-abcdefgh1234")
        assertEquals(listOf("llm.key.OPENAI"), durable)
        assertTrue(plain.isEmpty())
    }

    @Test fun clearRemovesTheKey() {
        keys.set(Provider.GEMINI, "AIzaSyA-1234567890")
        keys.clear(Provider.GEMINI)
        assertFalse(keys.has(Provider.GEMINI))
        assertNull(secrets.get("llm.key.GEMINI"))
    }

    @Test fun revisionChangesOnSetAndClear() = kotlinx.coroutines.runBlocking {
        val r0 = keys.revision.first()
        keys.set(Provider.OPENAI, "sk-abcdefgh")
        val r1 = keys.revision.first()
        keys.clear(Provider.OPENAI)
        assertTrue(r1 > r0 && keys.revision.first() > r1)
    }

    @Test fun blankStoredKeyCountsAsMissing() {
        secrets.put("llm.key.OPENAI", "   ")
        assertFalse(keys.has(Provider.OPENAI))
    }
}
