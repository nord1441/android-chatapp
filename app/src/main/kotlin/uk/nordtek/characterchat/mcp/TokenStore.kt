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
 * single `oauth.pending` list. Tokens and the client registration are bound to the server URL's origin
 * ([McpOrigin]): a read for another origin, or of a legacy entry without one, returns null (never sent elsewhere). All methods block (Keystore); call them off the main thread. A corrupted entry reads
 * as null/empty and is removed. Writes use the durable (synchronous commit) path; one write per token set, so
 * access and refresh token are replaced atomically and a rotated refresh token survives a crash right after.
 */
class TokenStore(private val secrets: SecretStore) {
    @Serializable
    private data class StoredTokens(
        val accessToken: String, val refreshToken: String? = null, val expiresAtMillis: Long, val origin: String? = null,
    )

    @Serializable
    private data class StoredClient(val clientId: String, val redirectUri: String, val issuer: String, val origin: String? = null)

    /** Tokens for [serverId] only if they were stored for [origin]. */
    fun load(serverId: String, origin: String): OAuthTokens? =
        read(tokensKey(serverId), StoredTokens.serializer())?.takeIf { it.accessToken.isNotEmpty() && it.origin == origin }
            ?.let { OAuthTokens(it.accessToken, it.refreshToken, Instant.ofEpochMilli(it.expiresAtMillis)) }

    /** Durable (on disk when it returns); throws if the write was not persisted. */
    fun save(serverId: String, origin: String, t: OAuthTokens) = secrets.putDurable(
        tokensKey(serverId),
        json.encodeToString(StoredTokens.serializer(), StoredTokens(t.accessToken, t.refreshToken, t.expiresAt.toEpochMilli(), origin)),
    )

    fun clear(serverId: String) = secrets.removeDurable(tokensKey(serverId))

    /** The registration for [serverId] only if it was made for [origin]. */
    fun loadClient(serverId: String, origin: String): OAuthClientInfo? =
        read(clientKey(serverId), StoredClient.serializer())?.takeIf { it.clientId.isNotEmpty() && it.origin == origin }
            ?.let { OAuthClientInfo(it.clientId, it.redirectUri, it.issuer) }

    fun saveClient(serverId: String, origin: String, c: OAuthClientInfo) = secrets.putDurable(
        clientKey(serverId),
        json.encodeToString(StoredClient.serializer(), StoredClient(c.clientId, c.redirectUri, c.issuer, origin)),
    )

    fun clearClient(serverId: String) = secrets.removeDurable(clientKey(serverId))

    /** True when anything (tokens, registration, pending login) is stored for [serverId], whatever its origin. */
    fun hasAny(serverId: String): Boolean =
        secrets.get(tokensKey(serverId)) != null || secrets.get(clientKey(serverId)) != null ||
            loadPending().any { it.serverId == serverId }

    /** Durably removes tokens, registration and pending logins of [serverId] (server edited to a new origin/auth, or deleted). */
    fun clearAll(serverId: String) {
        clear(serverId)
        clearClient(serverId)
        val pending = loadPending()
        if (pending.any { it.serverId == serverId }) savePending(pending.filter { it.serverId != serverId })
    }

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
