package uk.nordtek.characterchat.mcp

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import uk.nordtek.characterchat.data.McpServerDao
import uk.nordtek.characterchat.data.McpServerEntity
import uk.nordtek.characterchat.data.SecretStore

enum class McpAuth { NONE, BEARER, OAUTH }

/** In-memory shape. [bearerToken] is only used as input to save; objects from the repository leave it null. */
data class McpServer(
    val id: String,
    val name: String,
    val url: String,
    val auth: McpAuth,
    val bearerToken: String?,
    val enabled: Boolean,
    val disabledTools: Set<String>,
) {
    override fun toString() = "McpServer(id=$id, name=$name, url=$url, auth=$auth, enabled=$enabled)" // no token
}

internal fun bearerSecretKey(serverId: String) = "mcp.bearer.$serverId"
/** Origin ([McpOrigin]) the bearer token was entered for; the token is only sent there. */
internal fun bearerOriginKey(serverId: String) = "mcp.bearerOrigin.$serverId"

/**
 * Outcome of [McpServerRepository.save]. [credentialsCleared] = the server's URL origin or auth type changed and its
 * stored login (OAuth tokens / registration / pending login, bearer token) was deleted: the UI should tell the user
 * to log in (or enter the token) again.
 */
data class SaveResult(val credentialsCleared: Boolean)

class McpServerRepository(private val dao: McpServerDao, private val secrets: SecretStore) {
    fun observeAll(): Flow<List<McpServer>> = dao.observeAll().map { list -> list.map(::toServer) }

    /**
     * Throws [IllegalArgumentException] for an invalid id, url or token. [bearerToken] null keeps the stored one.
     *
     * When an existing server's URL ORIGIN (scheme, host, port) or auth type changes, all of its stored credentials
     * are durably deleted BEFORE the new configuration is written, so a token can never follow the server to another
     * host. A path-only change keeps the login. Blocks on the encrypted store: call off the main thread.
     */
    suspend fun save(input: McpServer, bearerToken: String?): SaveResult {
        val server = input.copy(url = input.url.trim()) // store exactly what was validated
        require(ID_REGEX.matches(server.id)) { "サーバーIDは英小文字で始まる英小文字・数字・ハイフンの1〜32文字にしてください" }
        require(isAllowedUrl(server.url)) { "URLはhttps://で始まる必要があります" }
        require(bearerToken == null || bearerToken.all { it.code in 0x20..0x7e }) { "トークンに使えない文字が含まれています" }
        val origin = requireNotNull(McpOrigin.of(server.url)) { "URLはhttps://で始まる必要があります" }
        val existing = dao.get(server.id)
        val changed = existing != null && (McpOrigin.of(existing.url) != origin || existing.auth != server.auth.name)
        var cleared = false
        if (changed) {
            cleared = hasCredentials(server.id)
            clearCredentials(server.id)
        }
        when {
            server.auth != McpAuth.BEARER -> { secrets.removeDurable(bearerSecretKey(server.id)); secrets.removeDurable(bearerOriginKey(server.id)) }
            !bearerToken.isNullOrEmpty() -> {
                secrets.putDurable(bearerOriginKey(server.id), origin) // origin first: a token without it is never sent
                secrets.putDurable(bearerSecretKey(server.id), bearerToken)
            }
        }
        dao.upsert(
            McpServerEntity(
                server.id, server.name, server.url, server.auth.name, server.enabled, encodeTools(server.disabledTools),
            ),
        )
        return SaveResult(cleared)
    }

    suspend fun delete(id: String) {
        dao.delete(id)
        clearCredentials(id)
    }

    private fun hasCredentials(id: String): Boolean = secrets.get(bearerSecretKey(id)) != null || tokens.hasAny(id)

    /** Bearer token and every OAuth artefact of [id], durably. */
    private fun clearCredentials(id: String) {
        secrets.removeDurable(bearerSecretKey(id))
        secrets.removeDurable(bearerOriginKey(id))
        tokens.clearAll(id)
    }

    private val tokens = TokenStore(secrets)

    /** True when a bearer token is stored AND bound to this server's current URL origin (the only case it is ever sent). */
    fun hasBearerToken(server: McpServer): Boolean {
        if (server.auth != McpAuth.BEARER) return false
        val origin = McpOrigin.of(server.url) ?: return false
        return secrets.get(bearerOriginKey(server.id)) == origin && !secrets.get(bearerSecretKey(server.id)).isNullOrEmpty()
    }

    suspend fun setEnabled(id: String, enabled: Boolean) = dao.setEnabled(id, enabled)

    suspend fun setToolEnabled(serverId: String, toolName: String, enabled: Boolean) =
        dao.setToolEnabled(serverId, toolName, enabled)

    private fun toServer(e: McpServerEntity) = McpServer(
        e.id, e.name, e.url,
        McpAuth.entries.firstOrNull { it.name == e.auth } ?: McpAuth.NONE,
        null, e.enabled, decodeTools(e.disabledToolsJson),
    )

    companion object {
        private val ID_REGEX = Regex("[a-z][a-z0-9-]{0,31}") // leading letter: Gemini function names must start with a letter or underscore
        private val DEV_HOSTS = setOf("localhost", "127.0.0.1", "10.0.2.2")
        private val json = Json
        private val listSer = ListSerializer(String.serializer())

        /**
         * Strict shape check (odd shapes are rejected, not interpreted): after trim the raw string must start with
         * `https://` (or `http://` for the dev hosts) with exactly two slashes; the raw authority (up to the first
         * `/ ? #`) must be non-empty without `@`, backslash, whitespace or control characters; OkHttp must parse it
         * with empty userinfo and the same host as the raw authority.
         */
        fun isAllowedUrl(url: String): Boolean {
            val s = url.trim()
            val https = s.startsWith("https://", ignoreCase = true)
            if (!https && !s.startsWith("http://", ignoreCase = true)) return false
            val authority = s.substring(if (https) 8 else 7).takeWhile { it != '/' && it != '?' && it != '#' }
            if (authority.isEmpty() || authority.any { it == '@' || it == '\\' || it.isWhitespace() || it.isISOControl() }) return false
            val rawHost = rawHostOf(authority).lowercase()
            if (rawHost.isEmpty()) return false
            val u = s.toHttpUrlOrNull() ?: return false
            if (u.username.isNotEmpty() || u.password.isNotEmpty() || u.host != rawHost) return false
            return https || rawHost in DEV_HOSTS
        }

        private fun rawHostOf(authority: String): String =
            if (authority.startsWith("[")) authority.substringAfter('[').substringBefore(']') else authority.substringBefore(':')

        /** A userinfo component in whatever shape the lenient parser might read it (`u@h`, `u:p@h`, `:p@h`, `@h`, `https:u@h`). */
        fun hasUserInfo(url: String): Boolean {
            val authority = url.trim().substringAfter(':', "").trimStart('/', '\\').takeWhile { it != '/' && it != '?' && it != '#' }
            return '@' in authority
        }

        fun encodeTools(set: Set<String>): String = json.encodeToString(listSer, set.sorted())
        fun decodeTools(s: String): Set<String> =
            try { json.decodeFromString(listSer, s).toSet() } catch (_: Exception) { emptySet() }
    }
}

/** Supplies `Authorization` for bearer servers from the SecretStore (token read lazily, never held in Room). */
class BearerAuthProvider(private val secrets: SecretStore) : McpAuthProvider {
    override suspend fun authorizationHeader(server: McpServer): String? {
        if (server.auth != McpAuth.BEARER) return null
        val origin = McpOrigin.of(server.url) ?: return null
        if (secrets.get(bearerOriginKey(server.id)) != origin) return null // legacy (no origin) or another host: never send
        val token = secrets.get(bearerSecretKey(server.id))?.takeIf { it.isNotEmpty() } ?: return null
        return "Bearer $token"
    }

    override suspend fun onUnauthorized(server: McpServer) = Unit
}
