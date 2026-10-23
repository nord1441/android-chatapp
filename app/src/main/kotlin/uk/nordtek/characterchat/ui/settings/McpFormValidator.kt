package uk.nordtek.characterchat.ui.settings

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import uk.nordtek.characterchat.llm.ApiKeyValidator
import uk.nordtek.characterchat.mcp.McpAuth
import uk.nordtek.characterchat.mcp.McpOrigin
import uk.nordtek.characterchat.mcp.McpServer
import uk.nordtek.characterchat.mcp.McpServerRepository
import uk.nordtek.characterchat.memory.NotionAccess

/** Pure client-side validation of the add/edit form. The repository re-validates everything on save. */
object McpFormValidator {
    const val NAME_MAX = 40

    enum class NameError { EMPTY, TOO_LONG, INVALID_CHARACTER }
    enum class UrlError { EMPTY, INVALID, HAS_CREDENTIALS, NOTION_DUPLICATE }
    enum class TokenError { REQUIRED, ILLEGAL_CHARACTER, TOO_LONG }

    /** Outcome of the token check. Neither [Keep] nor [Error] holds the token; [Use.toString] is redacted. */
    sealed interface TokenResult {
        /** Send no token: the stored one (if any) stays. */
        data object Keep : TokenResult
        class Use(val token: String) : TokenResult { override fun toString() = "Use(token=***)" }
        data class Error(val error: TokenError) : TokenResult
    }

    fun name(raw: String): NameError? {
        val n = raw.trim()
        return when {
            n.isEmpty() -> NameError.EMPTY
            n.length > NAME_MAX -> NameError.TOO_LONG
            n.any { it.isISOControl() } -> NameError.INVALID_CHARACTER
            else -> null
        }
    }

    /**
     * [selfId] is the id of the server being edited (null when adding). A URL that is the exact Notion MCP URL is
     * refused when a different server already has one (the app supports a single Notion server).
     */
    fun url(raw: String, selfId: String?, existing: List<McpServer>): UrlError? {
        val u = raw.trim()
        if (u.isEmpty()) return UrlError.EMPTY
        if (McpServerRepository.hasUserInfo(u)) return UrlError.HAS_CREDENTIALS
        if (!McpServerRepository.isAllowedUrl(u)) return UrlError.INVALID
        if (NotionAccess.isNotionMcpUrl(u) && existing.any { it.id != selfId && NotionAccess.isNotionMcpUrl(it.url) }) {
            return UrlError.NOTION_DUPLICATE
        }
        return null
    }

    private val SECRET_KEYS = setOf("token", "key", "secret", "password", "auth", "api_key", "apikey", "access_token")

    /** The URL has a query parameter whose name looks like a secret (non-blocking warning). */
    fun urlLooksSecret(raw: String): Boolean {
        val u = raw.trim().toHttpUrlOrNull() ?: return false
        return u.queryParameterNames.any { it.lowercase() in SECRET_KEYS }
    }

    /**
     * A bearer token must be typed again when there is none to keep: new server, the auth type changed to BEARER,
     * the URL origin changed (the repository clears credentials then), or no token is stored.
     */
    fun tokenRequired(original: McpServer?, hasStoredToken: Boolean, newUrl: String, newAuth: McpAuth): Boolean {
        if (newAuth != McpAuth.BEARER) return false
        if (original == null || original.auth != McpAuth.BEARER) return true
        if (McpOrigin.of(original.url) != McpOrigin.of(newUrl)) return true
        return !hasStoredToken
    }

    fun token(raw: String, auth: McpAuth, required: Boolean): TokenResult {
        if (auth != McpAuth.BEARER) return TokenResult.Keep
        if (raw.isBlank()) return if (required) TokenResult.Error(TokenError.REQUIRED) else TokenResult.Keep
        return when (val r = ApiKeyValidator.validate(raw)) {
            is ApiKeyValidator.Result.Valid -> TokenResult.Use(r.key)
            is ApiKeyValidator.Result.Invalid -> TokenResult.Error(
                if (r.reason == ApiKeyValidator.Reason.TOO_LONG) TokenError.TOO_LONG else TokenError.ILLEGAL_CHARACTER,
            )
        }
    }
}
