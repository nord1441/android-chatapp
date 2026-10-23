package uk.nordtek.characterchat.mcp

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import uk.nordtek.characterchat.data.SecretStore
import java.time.Instant

/** OAuth tokens of one MCP server. [toString] never reveals token values. */
data class OAuthTokens(val accessToken: String, val refreshToken: String?, val expiresAt: Instant) {
    override fun toString() = "OAuthTokens(accessToken=***, refreshToken=${if (refreshToken == null) "null" else "***"}, expiresAt=$expiresAt)"
}

/** Result of dynamic client registration (public client: no secret). */
@Serializable
data class OAuthClientInfo(val clientId: String, val redirectUri: String, val issuer: String)

/** An authorization started in the browser and not yet completed. [toString] hides the verifier and state. */
@Serializable
internal data class PendingAuthorization(
    val state: String,
    val verifier: String,
    val serverId: String,
    val serverUrl: String,
    val issuer: String,
    val createdAtMillis: Long,
) {
    override fun toString() = "PendingAuthorization(serverId=$serverId, issuer=$issuer, createdAtMillis=$createdAtMillis)"
}

/**
 * OAuth state in the encrypted [SecretStore] as JSON: `oauth.tokens.<serverId>`, `oauth.client.<serverId>` and the
 * single `oauth.pending` list. All methods block (Keystore); call them off the main thread. A corrupted entry reads
 * as null/empty and is removed. Writes use the durable (synchronous commit) path; one write per token set, so
 * access and refresh token are replaced atomically and a rotated refresh token survives a crash right after.
 */
class TokenStore(private val secrets: SecretStore) {
    @Serializable
    private data class StoredTokens(val accessToken: String, val refreshToken: String? = null, val expiresAtMillis: Long)

    fun load(serverId: String): OAuthTokens? =
        read(tokensKey(serverId), StoredTokens.serializer())?.takeIf { it.accessToken.isNotEmpty() }
            ?.let { OAuthTokens(it.accessToken, it.refreshToken, Instant.ofEpochMilli(it.expiresAtMillis)) }

    /** Durable (on disk when it returns); throws if the write was not persisted. */
    fun save(serverId: String, t: OAuthTokens) = secrets.putDurable(
        tokensKey(serverId),
        json.encodeToString(StoredTokens.serializer(), StoredTokens(t.accessToken, t.refreshToken, t.expiresAt.toEpochMilli())),
    )

    fun clear(serverId: String) = secrets.removeDurable(tokensKey(serverId))

    fun loadClient(serverId: String): OAuthClientInfo? =
        read(clientKey(serverId), OAuthClientInfo.serializer())?.takeIf { it.clientId.isNotEmpty() }

    fun saveClient(serverId: String, c: OAuthClientInfo) =
        secrets.putDurable(clientKey(serverId), json.encodeToString(OAuthClientInfo.serializer(), c))

    fun clearClient(serverId: String) = secrets.removeDurable(clientKey(serverId))

    internal fun loadPending(): List<PendingAuthorization> =
        read(PENDING_KEY, ListSerializer(PendingAuthorization.serializer())).orEmpty()

    internal fun savePending(list: List<PendingAuthorization>) {
        if (list.isEmpty()) secrets.removeDurable(PENDING_KEY)
        else secrets.putDurable(PENDING_KEY, json.encodeToString(ListSerializer(PendingAuthorization.serializer()), list))
    }

    private fun <T> read(key: String, serializer: kotlinx.serialization.KSerializer<T>): T? {
        val raw = secrets.get(key) ?: return null
        return try {
            json.decodeFromString(serializer, raw)
        } catch (_: Exception) {
            secrets.remove(key)
            null
        }
    }

    private companion object {
        const val PENDING_KEY = "oauth.pending"
        fun tokensKey(id: String) = "oauth.tokens.$id"
        fun clientKey(id: String) = "oauth.client.$id"
        val json = Json { ignoreUnknownKeys = true }
    }
}
