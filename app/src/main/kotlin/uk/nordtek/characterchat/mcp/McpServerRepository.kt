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

class McpServerRepository(private val dao: McpServerDao, private val secrets: SecretStore) {
    fun observeAll(): Flow<List<McpServer>> = dao.observeAll().map { list -> list.map(::toServer) }

    /** Throws [IllegalArgumentException] for an invalid id, url or token. [bearerToken] null keeps the stored one. */
    suspend fun save(server: McpServer, bearerToken: String?) {
        require(ID_REGEX.matches(server.id)) { "サーバーIDは英小文字・数字・ハイフンの1〜32文字にしてください" }
        require(isAllowedUrl(server.url)) { "URLはhttps://で始まる必要があります" }
        require(bearerToken == null || bearerToken.all { it.code in 0x20..0x7e }) { "トークンに使えない文字が含まれています" }
        when {
            server.auth != McpAuth.BEARER -> secrets.remove(bearerSecretKey(server.id))
            !bearerToken.isNullOrEmpty() -> secrets.put(bearerSecretKey(server.id), bearerToken)
        }
        dao.upsert(
            McpServerEntity(
                server.id, server.name, server.url, server.auth.name, server.enabled, encodeTools(server.disabledTools),
            ),
        )
    }

    suspend fun delete(id: String) {
        dao.delete(id)
        secrets.remove(bearerSecretKey(id))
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
        private val ID_REGEX = Regex("[a-z0-9-]{1,32}")
        private val DEV_HOSTS = setOf("localhost", "127.0.0.1", "10.0.2.2")
        private val json = Json
        private val listSer = ListSerializer(String.serializer())

        fun isAllowedUrl(url: String): Boolean {
            val u = url.toHttpUrlOrNull() ?: return false
            return u.isHttps || u.host in DEV_HOSTS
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
        val token = secrets.get(bearerSecretKey(server.id))?.takeIf { it.isNotEmpty() } ?: return null
        return "Bearer $token"
    }

    override suspend fun onUnauthorized(server: McpServer) = Unit
}
