package uk.nordtek.characterchat.data

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Test-only AES-GCM cipher with an in-memory key (AndroidKeyStore is unavailable on the JVM). */
class TestAesGcmCipher(keyBytes: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }) : SecretCipher {
    private val key = SecretKeySpec(keyBytes, "AES")
    override fun encrypt(plain: ByteArray): ByteArray {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv)) }
        return iv + c.doFinal(plain)
    }
    override fun decrypt(blob: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob.copyOfRange(0, 12)))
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
}
