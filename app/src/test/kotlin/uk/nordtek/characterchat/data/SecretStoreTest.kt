package uk.nordtek.characterchat.data

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import java.io.File
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Test-only AES-GCM cipher with an in-memory key; the Cipher picks a random 12-byte IV, like the Keystore one. */
class TestAesGcmCipher(keyBytes: ByteArray = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }) : SecretCipher {
    private val key = SecretKeySpec(keyBytes, "AES")
    override fun encrypt(plain: ByteArray, aad: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key); updateAAD(aad) }
        check(c.iv.size == 12)
        return c.iv + c.doFinal(plain)
    }
    override fun decrypt(blob: ByteArray, aad: ByteArray): ByteArray {
        require(blob.size > 12)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob.copyOfRange(0, 12))); updateAAD(aad)
        }
        return c.doFinal(blob, 12, blob.size - 12)
    }
}

@RunWith(RobolectricTestRunner::class)
class SecretStoreTest {
    private lateinit var prefs: SharedPreferences
    private lateinit var store: EncryptedPrefsSecretStore
    private val secret = "sk-test-SECRET-1234567890"

    @Before fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        prefs = ctx.getSharedPreferences("secret-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        store = EncryptedPrefsSecretStore(prefs, TestAesGcmCipher())
    }

    @Test fun roundTrip() {
        store.put("llm.key.OPENAI", secret)
        assertEquals(secret, store.get("llm.key.OPENAI"))
    }

    @Test fun durableWritesAreOnDiskWhenTheyReturn() {
        store.putDurable("oauth.tokens.x", secret)
        assertEquals(secret, store.get("oauth.tokens.x"))
        val dir = File(ApplicationProvider.getApplicationContext<Context>().applicationInfo.dataDir, "shared_prefs")
        assertTrue(File(dir, "secret-test.xml").readText().contains("oauth.tokens.x"))
        store.removeDurable("oauth.tokens.x")
        assertNull(store.get("oauth.tokens.x"))
        assertFalse(File(dir, "secret-test.xml").readText().contains("oauth.tokens.x"))
    }

    @Test fun durableWriteThrowsWhenCommitFails() {
        val failing = EncryptedPrefsSecretStore(failingCommitPrefs(prefs), TestAesGcmCipher())
        assertThrows(java.io.IOException::class.java) { failing.putDurable("k", secret) }
        assertThrows(java.io.IOException::class.java) { failing.removeDurable("k") }
    }

    /** Delegates to [real] except that `Editor.commit()` reports failure without writing. */
    private fun failingCommitPrefs(real: SharedPreferences): SharedPreferences {
        fun editor(): SharedPreferences.Editor {
            val inner = real.edit()
            return java.lang.reflect.Proxy.newProxyInstance(
                javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java),
            ) { proxy, m, args ->
                when (m.name) {
                    "commit" -> false
                    "apply" -> Unit
                    else -> { m.invoke(inner, *(args ?: emptyArray())); proxy }
                }
            } as SharedPreferences.Editor
        }
        return java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(SharedPreferences::class.java),
        ) { _, m, args -> if (m.name == "edit") editor() else m.invoke(real, *(args ?: emptyArray())) } as SharedPreferences
    }

    @Test fun unknownKeyIsNull() { assertNull(store.get("nope")) }

    @Test fun removeWorks() {
        store.put("k", secret); store.remove("k")
        assertNull(store.get("k"))
        assertFalse(prefs.contains("k"))
    }

    @Test fun storedValuesContainNeitherPlaintextNorBase64() {
        store.put("k", secret)
        val b64 = java.util.Base64.getEncoder().encodeToString(secret.toByteArray())
        val b64NoPad = b64.trimEnd('=')
        val values = prefs.all.values.joinToString("|")
        assertFalse(values.contains(secret)); assertFalse(values.contains(b64NoPad))
        val dir = File(ApplicationProvider.getApplicationContext<Context>().applicationInfo.dataDir, "shared_prefs")
        val xml = File(dir, "secret-test.xml").readText()
        assertFalse(xml.contains(secret)); assertFalse(xml.contains(b64NoPad))
    }

    @Test fun samePlaintextYieldsDifferentCiphertext() {
        store.put("a", secret); store.put("b", secret)
        assertNotEquals(prefs.getString("a", null), prefs.getString("b", null))
    }

    @Test fun tamperedBlobReturnsNullAndRemovesEntry() {
        store.put("k", secret)
        val raw = java.util.Base64.getDecoder().decode(prefs.getString("k", null))
        raw[raw.size - 1] = (raw[raw.size - 1].toInt() xor 1).toByte()
        prefs.edit().putString("k", java.util.Base64.getEncoder().encodeToString(raw)).commit()
        assertNull(store.get("k"))
        assertFalse(prefs.contains("k"))
    }

    @Test fun garbageBlobReturnsNull() {
        prefs.edit().putString("k", "!!not base64!!").commit()
        assertNull(store.get("k"))
        assertFalse(prefs.contains("k"))
    }

    @Test fun differentKeyCannotDecrypt() {
        store.put("k", secret)
        val other = EncryptedPrefsSecretStore(prefs, TestAesGcmCipher())
        assertNull(other.get("k"))
    }

    @Test fun movingCiphertextToAnotherNameFails() {
        store.put("a", secret)
        prefs.edit().putString("b", prefs.getString("a", null)).commit()
        assertNull(store.get("b"))
        assertEquals(secret, store.get("a"))
    }

    private fun storeWith(decrypt: (ByteArray) -> ByteArray): EncryptedPrefsSecretStore {
        val real = TestAesGcmCipher()
        return EncryptedPrefsSecretStore(prefs, object : SecretCipher {
            override fun encrypt(plain: ByteArray, aad: ByteArray) = real.encrypt(plain, aad)
            override fun decrypt(blob: ByteArray, aad: ByteArray) = decrypt(blob).let { real.decrypt(blob, aad) }
        })
    }

    @Test fun authFailureRemovesEntry() {
        val s = storeWith { throw javax.crypto.AEADBadTagException("bad") }
        s.put("k", secret)
        assertNull(s.get("k")); assertFalse(prefs.contains("k"))
    }

    @Test fun malformedBlobRemovesEntry() {
        val s = storeWith { throw IllegalArgumentException("short") }
        s.put("k", secret)
        assertNull(s.get("k")); assertFalse(prefs.contains("k"))
    }

    @Test fun shortBlobRemovesEntry() {
        prefs.edit().putString("k", java.util.Base64.getEncoder().encodeToString(ByteArray(5))).commit()
        assertNull(store.get("k")); assertFalse(prefs.contains("k"))
    }

    @Test fun transientKeystoreFailureKeepsEntryAndRetrySucceeds() {
        var fail = true
        val s = storeWith { if (fail) throw java.security.ProviderException("Keystore operation failed") else it }
        s.put("k", secret)
        assertNull(s.get("k")); assertTrue(prefs.contains("k"))
        fail = false
        assertEquals(secret, s.get("k"))
        fail = true
        val s2 = storeWith { throw java.security.KeyStoreException("x") }
        assertNull(s2.get("k")); assertTrue(prefs.contains("k"))
    }

    @Test fun unrecoverableKeyIsTransientAndKeepsEntry() {
        val s = storeWith { throw java.security.UnrecoverableKeyException("flaky") }
        s.put("k", secret)
        assertNull(s.get("k")); assertTrue(prefs.contains("k"))
    }

    /** Fake Keystore access recording regeneration. */
    private class FakeAccess(var onLoad: () -> SecretKey? = { null }) : KeystoreKeyAccess {
        var created = 0; var deleted = 0
        val aes = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        override fun load(): SecretKey? = onLoad()
        override fun create(): SecretKey { created++; return aes }
        override fun delete() { deleted++ }
    }

    @Test fun cipherUnrecoverableKeyPropagatesWithoutRegenerating() {
        val a = FakeAccess { throw java.security.UnrecoverableKeyException("x") }
        val c = KeystoreSecretCipher(a)
        assertThrows(java.security.UnrecoverableKeyException::class.java) { c.encrypt(byteArrayOf(1), byteArrayOf()) }
        assertThrows(java.security.UnrecoverableKeyException::class.java) { c.decrypt(ByteArray(40), byteArrayOf()) }
        assertEquals(0, a.created); assertEquals(0, a.deleted)
    }

    @Test fun cipherPermanentlyInvalidatedKeyIsRegenerated() {
        var first = true
        val a = FakeAccess { if (first) { first = false; throw android.security.keystore.KeyPermanentlyInvalidatedException() } else null }
        val c = KeystoreSecretCipher(a)
        val blob = c.encrypt("hi".toByteArray(), byteArrayOf(1))
        assertEquals(1, a.deleted)
        assertTrue(a.created >= 1)
        assertEquals("hi", String(c.decrypt(blob, byteArrayOf(1))))
    }

    @Test fun cipherDecryptWithInvalidatedKeyRegeneratesAndRethrows() {
        val a = FakeAccess { throw android.security.keystore.KeyPermanentlyInvalidatedException() }
        val c = KeystoreSecretCipher(a)
        assertThrows(android.security.keystore.KeyPermanentlyInvalidatedException::class.java) { c.decrypt(ByteArray(40), byteArrayOf()) }
        assertEquals(1, a.deleted); assertEquals(1, a.created)
    }

    @Test fun cipherMissingAliasCreatesKey() {
        val a = FakeAccess { null }
        val c = KeystoreSecretCipher(a)
        c.encrypt(byteArrayOf(1), byteArrayOf())
        assertEquals(1, a.created); assertEquals(0, a.deleted)
    }

    @Test fun keyLockCreatesKeyOnceUnderRace() {
        val created = java.util.concurrent.atomic.AtomicInteger()
        val stored = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val start = java.util.concurrent.CountDownLatch(1)
        val results = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val threads = (1..8).map {
            Thread {
                start.await()
                results += KeyLock.getOrCreate({ stored.get() }, { Thread.sleep(20); created.incrementAndGet(); "key".also { k -> stored.set(k) } })
            }.also { it.start() }
        }
        start.countDown(); threads.forEach { it.join() }
        assertEquals(1, created.get()); assertEquals(8, results.size)
    }
}
