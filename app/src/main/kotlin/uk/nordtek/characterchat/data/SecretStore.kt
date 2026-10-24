package uk.nordtek.characterchat.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.security.KeyStore
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores small secrets (API keys, tokens). Keys are named e.g. `llm.key.<PROVIDER>`.
 * [get] never throws (null = absent or unreadable). [put] may throw (e.g. KeyStoreException, ProviderException,
 * GeneralSecurityException) if the Keystore is unavailable; callers (settings UI) must catch and report it.
 */
interface SecretStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)

    /**
     * Like [put], but the value is on disk when this returns (for values whose loss after a crash is harmful,
     * e.g. rotated OAuth refresh tokens). Blocks on disk I/O: call off the main thread.
     * Throws [java.io.IOException] if the write was not persisted (and like [put] on Keystore failures).
     */
    fun putDurable(key: String, value: String)

    /** Like [remove], but persisted when this returns. Blocks on disk I/O; throws [java.io.IOException] on failure. */
    fun removeDurable(key: String)
}

/** Encrypts/decrypts opaque blobs. The blob is self-contained (IV included); [aad] is authenticated but not stored. */
interface SecretCipher {
    fun encrypt(plain: ByteArray, aad: ByteArray): ByteArray
    /** Throws on tampered/invalid data, wrong [aad] or a missing key. */
    fun decrypt(blob: ByteArray, aad: ByteArray): ByteArray
}

/**
 * Storage logic: ciphertext (Base64) in [prefs]; the entry name is bound as AAD so blobs can't be moved between names.
 * An entry is deleted only when it is definitively unreadable (auth/format failure or lost key). Transient
 * Keystore errors make [get] return null but keep the entry so a retry can succeed.
 */
class EncryptedPrefsSecretStore(private val prefs: SharedPreferences, private val cipher: SecretCipher) : SecretStore {
    override fun get(key: String): String? {
        val stored = prefs.getString(key, null) ?: return null
        return try {
            String(cipher.decrypt(Base64.decode(stored, Base64.NO_WRAP), key.toByteArray(Charsets.UTF_8)), Charsets.UTF_8)
        } catch (_: BadPaddingException) { // includes AEADBadTagException
            drop(key)
        } catch (_: IllegalArgumentException) { // bad Base64 / malformed blob
            drop(key)
        } catch (_: KeyPermanentlyInvalidatedException) {
            drop(key)
        } catch (_: Exception) { // incl. UnrecoverableKeyException: possibly transient Keystore failure, keep the entry
            null
        }
    }

    private fun drop(key: String): String? { prefs.edit().remove(key).apply(); return null }

    override fun put(key: String, value: String) {
        val blob = cipher.encrypt(value.toByteArray(Charsets.UTF_8), key.toByteArray(Charsets.UTF_8))
        prefs.edit().putString(key, Base64.encodeToString(blob, Base64.NO_WRAP)).apply()
    }

    override fun remove(key: String) { prefs.edit().remove(key).apply() }

    override fun putDurable(key: String, value: String) {
        val blob = cipher.encrypt(value.toByteArray(Charsets.UTF_8), key.toByteArray(Charsets.UTF_8))
        if (!prefs.edit().putString(key, Base64.encodeToString(blob, Base64.NO_WRAP)).commit()) {
            throw IOException("secret store write was not persisted")
        }
    }

    override fun removeDurable(key: String) {
        if (!prefs.edit().remove(key).commit()) throw IOException("secret store write was not persisted")
    }
}

/** Process-wide lock serialising Keystore key creation/replacement (several store instances may exist). */
internal object KeyLock {
    fun <T> locked(block: () -> T): T = synchronized(this) { block() }
    /** Returns the existing key, or creates it exactly once even under concurrent callers. */
    fun <K : Any> getOrCreate(load: () -> K?, create: () -> K): K = locked { load() ?: create() }
}

/** The Keystore operations [KeystoreSecretCipher] needs; a seam so the recovery policy is unit-testable. */
internal interface KeystoreKeyAccess {
    /** The key, or null when the alias does not exist. May throw (UnrecoverableKeyException, KeyStoreException, ...). */
    fun load(): SecretKey?
    fun create(): SecretKey
    fun delete()
}

internal object AndroidKeystoreKeyAccess : KeystoreKeyAccess {
    private const val PROVIDER = "AndroidKeyStore"
    private const val ALIAS = "characterchat.secret.v1"

    private fun store(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    override fun load(): SecretKey? {
        val ks = store()
        if (!ks.containsAlias(ALIAS)) return null
        return ks.getKey(ALIAS, null) as? SecretKey
    }

    override fun create(): SecretKey {
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(false)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply { init(spec) }.generateKey()
    }

    override fun delete() { store().deleteEntry(ALIAS) }
}

/**
 * AES-256-GCM with a non-exportable Android Keystore key (no user authentication, randomized encryption required:
 * the Cipher picks the IV). Blob = 12-byte IV || ciphertext+tag.
 *
 * Recovery policy: the key is REGENERATED (destroying every stored secret) only when it is definitively gone:
 * [KeyPermanentlyInvalidatedException], or the alias does not exist. An [UnrecoverableKeyException] can be transient
 * (Keystore daemon hiccup), so it is just propagated: the store keeps its entries and [SecretStore.get] returns null.
 */
class KeystoreSecretCipher internal constructor(private val access: KeystoreKeyAccess) : SecretCipher {
    constructor() : this(AndroidKeystoreKeyAccess)

    override fun encrypt(plain: ByteArray, aad: ByteArray): ByteArray {
        val c = Cipher.getInstance(TRANSFORM)
        try {
            c.init(Cipher.ENCRYPT_MODE, key())
        } catch (_: KeyPermanentlyInvalidatedException) {
            c.init(Cipher.ENCRYPT_MODE, regenerate())
        }
        c.updateAAD(aad)
        val iv = c.iv
        check(iv != null && iv.size == IV_BYTES) { "unexpected IV" }
        return iv + c.doFinal(plain)
    }

    override fun decrypt(blob: ByteArray, aad: ByteArray): ByteArray {
        require(blob.size > IV_BYTES) { "blob too short" }
        val c = Cipher.getInstance(TRANSFORM)
        try {
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, blob.copyOfRange(0, IV_BYTES)))
        } catch (e: KeyPermanentlyInvalidatedException) {
            regenerate(); throw e
        }
        c.updateAAD(aad)
        return c.doFinal(blob, IV_BYTES, blob.size - IV_BYTES)
    }

    private fun key(): SecretKey = KeyLock.getOrCreate(load = access::load, create = access::create)

    private fun regenerate(): SecretKey = KeyLock.locked {
        access.delete()
        access.create()
    }

    private companion object {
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
