package uk.nordtek.characterchat.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Stores small secrets (API keys, tokens). Keys are named e.g. `llm.key.<PROVIDER>`. */
interface SecretStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)
}

/** Encrypts/decrypts opaque blobs. The blob is self-contained (IV included). */
interface SecretCipher {
    fun encrypt(plain: ByteArray): ByteArray
    /** Throws on tampered/invalid data or a missing key. */
    fun decrypt(blob: ByteArray): ByteArray
}

/** Storage logic: ciphertext (Base64) in [prefs]. Any decrypt failure yields null and drops the entry. */
class EncryptedPrefsSecretStore(private val prefs: SharedPreferences, private val cipher: SecretCipher) : SecretStore {
    override fun get(key: String): String? {
        val stored = prefs.getString(key, null) ?: return null
        return try {
            String(cipher.decrypt(Base64.decode(stored, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Exception) {
            prefs.edit().remove(key).apply()
            null
        }
    }

    override fun put(key: String, value: String) {
        val blob = cipher.encrypt(value.toByteArray(Charsets.UTF_8))
        prefs.edit().putString(key, Base64.encodeToString(blob, Base64.NO_WRAP)).apply()
    }

    override fun remove(key: String) { prefs.edit().remove(key).apply() }
}

/**
 * AES-256-GCM with a non-exportable Android Keystore key (no user authentication). Blob = 12-byte IV || ciphertext+tag.
 * If the key is permanently invalidated/unrecoverable it is regenerated; old ciphertext then fails to decrypt
 * (the store reports that as "no key stored").
 */
class KeystoreSecretCipher : SecretCipher {
    override fun encrypt(plain: ByteArray): ByteArray {
        val iv = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance(TRANSFORM)
        try {
            c.init(Cipher.ENCRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv))
        } catch (_: KeyPermanentlyInvalidatedException) {
            c.init(Cipher.ENCRYPT_MODE, regenerate(), GCMParameterSpec(TAG_BITS, iv))
        } catch (_: UnrecoverableKeyException) {
            c.init(Cipher.ENCRYPT_MODE, regenerate(), GCMParameterSpec(TAG_BITS, iv))
        }
        return iv + c.doFinal(plain)
    }

    override fun decrypt(blob: ByteArray): ByteArray {
        require(blob.size > IV_BYTES)
        val c = Cipher.getInstance(TRANSFORM)
        try {
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, blob.copyOfRange(0, IV_BYTES)))
        } catch (e: KeyPermanentlyInvalidatedException) {
            regenerate(); throw e
        } catch (e: UnrecoverableKeyException) {
            regenerate(); throw e
        }
        return c.doFinal(blob, IV_BYTES, blob.size - IV_BYTES)
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        return (ks.getKey(ALIAS, null) as? SecretKey) ?: generate()
    }

    private fun regenerate(): SecretKey {
        KeyStore.getInstance(PROVIDER).apply { load(null) }.deleteEntry(ALIAS)
        return generate()
    }

    private fun generate(): SecretKey {
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(false)
            .setRandomizedEncryptionRequired(false) // we supply our own random IV
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply { init(spec) }.generateKey()
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "characterchat.secret.v1"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}

/** Production [SecretStore]: Keystore-backed AES-GCM over a private SharedPreferences file. */
class KeystoreSecretStore(context: Context) : SecretStore by EncryptedPrefsSecretStore(
    context.applicationContext.getSharedPreferences("secrets", Context.MODE_PRIVATE),
    KeystoreSecretCipher(),
)
