package uk.nordtek.characterchat.mcp

import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** OAuth failure shown to the user. Messages are fixed texts plus sanitized OAuth error codes; never secrets. */
class McpOAuthException(message: String) : McpException(message)

/**
 * MCP authorization (OAuth 2.1 public client): discovery (RFC 9728 + RFC 8414), dynamic client registration
 * (RFC 7591), authorization code + PKCE S256, RFC 8707 `resource`, RFC 9207 `iss` check, and refresh serialized per
 * server. All secrets live in [tokens] (encrypted SecretStore); nothing here logs.
 *
 * Refresh rules (refresh tokens rotate and reuse may revoke the grant):
 * - one refresh at a time per server; stored tokens are re-read under the lock before deciding;
 * - new tokens are saved (one durable, synchronously committed write) before the access token is returned; a
 *   failed save hands nothing out;
 * - a refresh token that the server has accepted is never sent again (tracked in memory for this process);
 * - `invalid_grant` / `invalid_client` / `unauthorized_client` are terminal (tokens cleared; client too for
 *   `invalid_client`); network errors and other failures keep the tokens and the current access token is returned
 *   only while it has not actually expired, so the next call retries.
 *
 * `resource` = the protected-resource metadata `resource` value when it covers the server URL (same origin, path
 * prefix), else the server URL itself. `scope` = the metadata `scopes_supported` joined by spaces, else "default".
 */
class McpOAuth(
    http: OkHttpClient,
    private val tokens: TokenStore,
    private val clock: Clock,
    /** Hosts allowed over plain http (tests only); production allows https only. */
    private val allowInsecureHost: (String) -> Boolean = { false },
    private val random: SecureRandom = SecureRandom(),
) : McpAuthProvider {

    private class AuthMeta(
        val issuer: String,
        val authorizationEndpoint: HttpUrl,
        val tokenEndpoint: HttpUrl,
        val registrationEndpoint: HttpUrl,
        val issParameterSupported: Boolean,
        val resource: String,
        val scope: String,
    )

    private sealed interface TokenResult {
        class Success(val tokens: OAuthTokens) : TokenResult
        class OAuthError(val code: String) : TokenResult
        data object Transient : TokenResult
    }

    private class NetworkException : IOException()

    /**
     * Never follows redirects: OkHttp would re-POST form bodies (code, verifier, refresh token) on 307/308 and
     * could downgrade to http, and a redirected metadata fetch would let the redirect target choose the
     * authorization server. A 3xx is a failure in discovery/registration and transient on the token endpoint.
     */
    private val http: OkHttpClient = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    private val metaCache = ConcurrentHashMap<String, AuthMeta>()
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val pendingLock = Mutex()
    /** Access token most recently handed out per server; compared in [onUnauthorized]. */
    private val lastIssued = ConcurrentHashMap<String, String>()
    /** SHA-256 of refresh tokens the server accepted (rotated away); never sent again. */
    private val spentRefresh = ConcurrentHashMap.newKeySet<String>()

    /** Servers that refused us even after a token refresh. */
    private val rejected = ConcurrentHashMap.newKeySet<String>()
    private val _changes = MutableStateFlow(0)
    /** Changes whenever a login state may have changed; re-read [needsLogin] then. */
    val changes: StateFlow<Int> = _changes.asStateFlow()

    private fun changed() = _changes.update { it + 1 }

    override fun onRejected(server: McpServer) {
        if (rejected.add(server.id)) changed()
    }

    override fun onAccepted(server: McpServer) {
        if (rejected.remove(server.id)) changed()
    }

    /** No stored login, or the server refuses the one we have. */
    suspend fun needsLogin(server: McpServer): Boolean = server.id in rejected || !isLoggedIn(server)

    private fun lock(serverId: String) = locks.getOrPut(serverId) { Mutex() }

    // ---- authorization -------------------------------------------------------------------------------------

    /** Returns the authorization URL to open in a Custom Tab. Replaces any earlier pending login of this server. */
    suspend fun beginAuthorization(server: McpServer): Uri {
        val origin = McpOrigin.of(server.url) ?: throw McpOAuthException("サーバーのURLが正しくありません")
        val meta = discover(server.url)
        val client = lock(server.id).withLock { ensureClient(server.id, meta, origin) }
        val verifier = randomToken(64)
        val state = randomToken(32)
        val pending = PendingAuthorization(state, verifier, server.id, server.url, meta.issuer, clock.millis())
        pendingLock.withLock {
            io {
                val now = clock.millis()
                tokens.savePending(tokens.loadPending().filter { it.serverId != server.id && !expired(it, now) } + pending)
            }
        }
        val url = meta.authorizationEndpoint.newBuilder()
            .addQueryParameter("response_type", "code")
            .addQueryParameter("client_id", client.clientId)
            .addQueryParameter("redirect_uri", REDIRECT_URI)
            .addQueryParameter("code_challenge", s256(verifier))
            .addQueryParameter("code_challenge_method", "S256")
            .addQueryParameter("state", state)
            .addQueryParameter("scope", meta.scope)
            .addQueryParameter("resource", meta.resource)
            .build()
        return Uri.parse(url.toString())
    }

    /** Completes the login from the browser redirect; returns the id of the server that is now logged in. */
    suspend fun completeAuthorization(redirect: Uri): String {
        if (redirect.scheme != REDIRECT_SCHEME || redirect.host != REDIRECT_HOST || redirect.port != -1 ||
            redirect.userInfo != null || redirect.path !in ALLOWED_REDIRECT_PATHS
        ) {
            throw McpOAuthException("不正なリダイレクトです")
        }
        val state = single(redirect, "state") ?: throw McpOAuthException("ログイン要求が見つかりません")
        val pending = pendingLock.withLock {
            io {
                val now = clock.millis()
                val all = tokens.loadPending()
                val match = all.firstOrNull { it.state == state }
                val keep = all.filter { it !== match && !expired(it, now) }
                if (keep.size != all.size) tokens.savePending(keep) // consume on use, drop expired
                match?.takeIf { !expired(it, now) }
            }
        } ?: throw McpOAuthException("ログイン要求が見つからないか期限切れです。もう一度ログインしてください")

        single(redirect, "error")?.let { throw McpOAuthException("認可されませんでした (${errorCode(it)})") }
        val meta = discover(pending.serverUrl)
        if (meta.issuer != pending.issuer) throw McpOAuthException("認可サーバーが変わりました。もう一度ログインしてください")
        val iss = single(redirect, "iss")
        if (iss != null && stripSlash(iss) != meta.issuer) throw McpOAuthException("認可サーバーの応答が一致しません")
        if (iss == null && meta.issParameterSupported) throw McpOAuthException("認可サーバーの応答が不完全です")
        val code = single(redirect, "code")?.takeIf { it.isNotEmpty() } ?: throw McpOAuthException("認可コードがありません")
        val origin = McpOrigin.of(pending.serverUrl) ?: throw McpOAuthException("サーバーのURLが正しくありません")

        lock(pending.serverId).withLock {
            val client = io { tokens.loadClient(pending.serverId, origin) }
                ?.takeIf { it.issuer == meta.issuer && it.redirectUri == REDIRECT_URI }
                ?: throw McpOAuthException("クライアント登録がありません。もう一度ログインしてください")
            val form = FormBody.Builder()
                .add("grant_type", "authorization_code")
                .add("code", code)
                .add("redirect_uri", REDIRECT_URI)
                .add("client_id", client.clientId)
                .add("code_verifier", pending.verifier)
                .add("resource", meta.resource)
                .build()
            when (val r = tokenRequest(meta, form, previousRefresh = null)) {
                is TokenResult.Success -> {
                    try {
                        io { tokens.save(pending.serverId, origin, r.tokens) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        throw McpOAuthException("ログイン情報を保存できませんでした")
                    }
                    lastIssued.remove(pending.serverId)
                    rejected.remove(pending.serverId)
                    changed()
                }
                is TokenResult.OAuthError -> {
                    if (r.code == "invalid_client") {
                        io { tokens.clearClient(pending.serverId); tokens.clear(pending.serverId) }
                        throw McpOAuthException("クライアント登録が無効になりました。もう一度ログインしてください")
                    }
                    throw McpOAuthException("トークンを取得できませんでした (${r.code})")
                }
                TokenResult.Transient ->
                    throw McpOAuthException("トークンを取得できませんでした（通信エラー）。もう一度ログインしてください")
            }
        }
        return pending.serverId
    }

    /** Like [completeAuthorization] but fails if the redirect belonged to another server. */
    suspend fun completeAuthorization(server: McpServer, redirect: Uri) {
        if (completeAuthorization(redirect) != server.id) throw McpOAuthException("別のサーバーのログイン応答です")
    }

    /** Forgets the tokens; the client registration is kept so a later login reuses it. */
    suspend fun logout(serverId: String) = lock(serverId).withLock {
        io { tokens.clear(serverId) }
        lastIssued.remove(serverId)
        rejected.remove(serverId)
        changed()
    }

    /** Logged in for [server]'s CURRENT origin (tokens stored for another origin do not count). */
    suspend fun isLoggedIn(server: McpServer): Boolean {
        val origin = McpOrigin.of(server.url) ?: return false
        return io { tokens.load(server.id, origin) } != null
    }

    // ---- McpAuthProvider -----------------------------------------------------------------------------------

    override suspend fun authorizationHeader(server: McpServer): String? {
        if (server.auth != McpAuth.OAUTH) return null
        val origin = McpOrigin.of(server.url) ?: return null // tokens are only ever sent to the origin they were issued for
        val current = io { tokens.load(server.id, origin) } ?: return null
        if (!needsRefresh(current)) return issue(server.id, current.accessToken)
        val access = lock(server.id).withLock {
            val fresh = io { tokens.load(server.id, origin) } ?: return@withLock null
            if (!needsRefresh(fresh)) fresh.accessToken else refreshLocked(server, origin, fresh)
        } ?: return null
        return issue(server.id, access)
    }

    /**
     * The server rejected our token: refresh once. If the stored token already differs from the one last handed
     * out, another caller has refreshed in the meantime and nothing is done.
     */
    override suspend fun onUnauthorized(server: McpServer) {
        if (server.auth != McpAuth.OAUTH) return
        val origin = McpOrigin.of(server.url) ?: return
        lock(server.id).withLock {
            val stored = io { tokens.load(server.id, origin) } ?: return
            val failed = lastIssued[server.id]
            if (failed != null && failed != stored.accessToken) return
            refreshLocked(server, origin, stored, rejected = true)
        }
    }

    private fun issue(serverId: String, access: String): String {
        lastIssued[serverId] = access
        return "Bearer $access"
    }

    private fun needsRefresh(t: OAuthTokens) = !t.expiresAt.isAfter(clock.instant().plus(REFRESH_MARGIN))

    /** Must hold the server's lock. Returns the access token to use, or null (not logged in / unusable now). */
    private suspend fun refreshLocked(server: McpServer, origin: String, current: OAuthTokens, rejected: Boolean = false): String? {
        val stillValid = if (!rejected && current.expiresAt.isAfter(clock.instant())) current.accessToken else null
        val refresh = current.refreshToken
        if (refresh == null || hash(refresh) in spentRefresh) {
            if (stillValid == null) io { tokens.clear(server.id) }
            return stillValid
        }
        val result = try {
            val meta = discover(server.url)
            val client = io { tokens.loadClient(server.id, origin) }
                ?.takeIf { it.issuer == meta.issuer }
                ?: run { io { tokens.clear(server.id) }; return null }
            val form = FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("refresh_token", refresh)
                .add("client_id", client.clientId)
                .add("resource", meta.resource)
                .build()
            tokenRequest(meta, form, previousRefresh = refresh)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { // discovery failure: treat like a network error
            TokenResult.Transient
        }
        return when (result) {
            is TokenResult.Success -> {
                spentRefresh += hash(refresh)
                try {
                    io { tokens.save(server.id, origin, result.tokens) }
                    result.tokens.accessToken
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Could not persist the rotated token: hand nothing out (the old refresh token is spent).
                    try { io { tokens.clear(server.id) } } catch (e: CancellationException) { throw e } catch (_: Exception) {}
                    null
                }
            }
            is TokenResult.OAuthError -> when (result.code) {
                "invalid_grant", "unauthorized_client" -> { io { tokens.clear(server.id) }; null }
                "invalid_client" -> { io { tokens.clearClient(server.id); tokens.clear(server.id) }; null }
                else -> stillValid
            }
            TokenResult.Transient -> stillValid
        }
    }

    // ---- token endpoint ------------------------------------------------------------------------------------

    private suspend fun tokenRequest(meta: AuthMeta, form: FormBody, previousRefresh: String?): TokenResult {
        val request = Request.Builder().url(meta.tokenEndpoint).post(form).header("Accept", "application/json").build()
        val (code, body) = try { fetch(request) } catch (_: NetworkException) { return TokenResult.Transient }
        val obj = parseObject(body)
        if (code == 400 || code == 401) {
            val err = (obj?.get("error") as? JsonPrimitive)?.contentOrNull ?: return TokenResult.Transient
            return TokenResult.OAuthError(errorCode(err))
        }
        if (code !in 200..299 || obj == null) return TokenResult.Transient // incl. 3xx (never followed)
        val access = (obj["access_token"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.isNotEmpty() && it.all { c -> c.code in 0x21..0x7e } } ?: return TokenResult.Transient
        val type = (obj["token_type"] as? JsonPrimitive)?.contentOrNull
        if (type != null && !type.equals("bearer", ignoreCase = true)) return TokenResult.Transient
        val newRefresh = (obj["refresh_token"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
        val expiresIn = (obj["expires_in"] as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() }
            ?.coerceIn(0, MAX_EXPIRES_IN) ?: DEFAULT_EXPIRES_IN
        return TokenResult.Success(OAuthTokens(access, newRefresh ?: previousRefresh, clock.instant().plusSeconds(expiresIn)))
    }

    // ---- discovery and registration ------------------------------------------------------------------------

    private suspend fun discover(serverUrl: String): AuthMeta {
        metaCache[serverUrl]?.let { return it }
        val mcpUrl = serverUrl.toHttpUrlOrNull() ?: throw McpOAuthException("サーバーURLが不正です")
        requireSecure(mcpUrl)
        val origin = mcpUrl.newBuilder().encodedPath("/").query(null).fragment(null).build()
        val path = mcpUrl.encodedPath.trimEnd('/')
        val prmCandidates = buildList {
            if (path.isNotEmpty()) add(origin.resolve("/.well-known/oauth-protected-resource$path"))
            add(origin.resolve("/.well-known/oauth-protected-resource"))
        }.filterNotNull()
        val prm = firstJson(prmCandidates) ?: throw McpOAuthException("認可情報（protected resource metadata）を取得できません")

        val asUrlText = ((prm["authorization_servers"] as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.contentOrNull
            ?: throw McpOAuthException("認可サーバーが指定されていません")
        val asUrl = asUrlText.toHttpUrlOrNull() ?: throw McpOAuthException("認可サーバーのURLが不正です")
        requireSecure(asUrl)
        val issuerExpected = stripSlash(asUrl.toString())
        val asOrigin = asUrl.newBuilder().encodedPath("/").query(null).fragment(null).build()
        val asPath = asUrl.encodedPath.trimEnd('/')
        val asCandidates = buildList {
            add(asOrigin.resolve("/.well-known/oauth-authorization-server$asPath"))
            add(asOrigin.resolve("/.well-known/openid-configuration$asPath"))
            if (asPath.isNotEmpty()) add(asOrigin.resolve("$asPath/.well-known/openid-configuration"))
        }.filterNotNull()
        val asm = firstJson(asCandidates) ?: throw McpOAuthException("認可サーバーの情報を取得できません")

        val issuer = (asm["issuer"] as? JsonPrimitive)?.contentOrNull?.let(::stripSlash)
        if (issuer != issuerExpected) throw McpOAuthException("認可サーバーの issuer が一致しません")
        val methods = (asm["code_challenge_methods_supported"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        if ("S256" !in methods) throw McpOAuthException("認可サーバーが PKCE (S256) に対応していません")
        fun endpoint(name: String, missing: String): HttpUrl {
            val u = (asm[name] as? JsonPrimitive)?.contentOrNull?.toHttpUrlOrNull() ?: throw McpOAuthException(missing)
            requireSecure(u)
            return u
        }
        val meta = AuthMeta(
            issuer = issuer,
            authorizationEndpoint = endpoint("authorization_endpoint", "認可エンドポイントがありません"),
            tokenEndpoint = endpoint("token_endpoint", "トークンエンドポイントがありません"),
            registrationEndpoint = endpoint("registration_endpoint", "認可サーバーが動的クライアント登録に対応していません"),
            issParameterSupported = (asm["authorization_response_iss_parameter_supported"] as? JsonPrimitive)
                ?.contentOrNull == "true",
            resource = resourceFor(mcpUrl, (prm["resource"] as? JsonPrimitive)?.contentOrNull),
            scope = (prm["scopes_supported"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?.filter { it.isNotBlank() }?.joinToString(" ")?.takeIf { it.isNotEmpty() } ?: DEFAULT_SCOPE,
        )
        metaCache[serverUrl] = meta
        return meta
    }

    /** The advertised resource if it covers [mcpUrl] (same origin, path prefix); otherwise the server URL itself. */
    private fun resourceFor(mcpUrl: HttpUrl, advertised: String?): String {
        val self = stripSlash(mcpUrl.newBuilder().query(null).fragment(null).build().toString())
        val r = advertised?.toHttpUrlOrNull() ?: return self
        val sameOrigin = r.scheme == mcpUrl.scheme && r.host == mcpUrl.host && r.port == mcpUrl.port
        val rPath = r.encodedPath.trimEnd('/')
        val covers = mcpUrl.encodedPath == rPath || mcpUrl.encodedPath.startsWith("$rPath/")
        return if (sameOrigin && covers && r.query == null) stripSlash(advertised) else self
    }

    /** Must hold the server's lock. Reuses a stored registration for the same issuer and redirect URI. */
    private suspend fun ensureClient(serverId: String, meta: AuthMeta, origin: String): OAuthClientInfo {
        io { tokens.loadClient(serverId, origin) }
            ?.takeIf { it.issuer == meta.issuer && it.redirectUri == REDIRECT_URI }
            ?.let { return it }
        val body = buildJsonObject {
            put("client_name", CLIENT_NAME)
            putJsonArray("redirect_uris") { add(REDIRECT_URI) }
            putJsonArray("grant_types") { add("authorization_code"); add("refresh_token") }
            putJsonArray("response_types") { add("code") }
            put("token_endpoint_auth_method", "none")
        }.toString()
        val request = Request.Builder().url(meta.registrationEndpoint)
            .post(body.toRequestBody(JSON)).header("Accept", "application/json").build()
        val (code, text) = try { fetch(request) } catch (_: NetworkException) {
            throw McpOAuthException("クライアント登録に失敗しました（通信エラー）")
        }
        if (code !in 200..299) throw McpOAuthException("クライアント登録に失敗しました (HTTP $code)") // incl. 3xx
        val clientId = (parseObject(text)?.get("client_id") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
            ?: throw McpOAuthException("クライアント登録の応答が不正です")
        val info = OAuthClientInfo(clientId, REDIRECT_URI, meta.issuer)
        io { tokens.saveClient(serverId, origin, info) }
        return info
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private fun requireSecure(url: HttpUrl) {
        if (!url.isHttps && !allowInsecureHost(url.host)) throw McpOAuthException("https 以外の認可URLは使えません")
    }

    /** First candidate answering 2xx with a JSON object, or null. Network errors fail discovery. */
    private suspend fun firstJson(candidates: List<HttpUrl>): JsonObject? {
        for (u in candidates) {
            val req = Request.Builder().url(u).get().header("Accept", "application/json").build()
            val (code, body) = try { fetch(req) } catch (_: NetworkException) {
                throw McpOAuthException("認可情報を取得できません（通信エラー）")
            }
            if (code in 300..399) throw McpOAuthException("認可情報の取得でリダイレクトされました（拒否しました）")
            if (code in 200..299) parseObject(body)?.let { return it }
        }
        return null
    }

    /** Executes [request] on OkHttp's threads; returns status and (capped) body. Closes the response. */
    private suspend fun fetch(request: Request): Pair<Int, String> {
        val call = http.newCall(request)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    cont.resumeWith(Result.failure(NetworkException()))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use { r ->
                            val src = r.body?.source()
                            val text = if (src == null) "" else {
                                src.request(MAX_BODY_BYTES + 1)
                                if (src.buffer.size > MAX_BODY_BYTES) "" else src.readUtf8()
                            }
                            Result.success(r.code to text)
                        }
                    } catch (_: IOException) {
                        Result.failure(NetworkException())
                    }
                    cont.resumeWith(result)
                }
            })
        }
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    private fun expired(p: PendingAuthorization, nowMillis: Long) =
        nowMillis - p.createdAtMillis !in 0..PENDING_TTL.toMillis()

    private fun randomToken(bytes: Int): String =
        B64URL.encodeToString(ByteArray(bytes).also(random::nextBytes))

    companion object {
        private val B64URL: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
        private val REFRESH_MARGIN: Duration = Duration.ofSeconds(60)
        private val PENDING_TTL: Duration = Duration.ofMinutes(10)
        private const val DEFAULT_EXPIRES_IN = 3600L
        private const val MAX_EXPIRES_IN = 365L * 24 * 3600
        private const val MAX_BODY_BYTES = 1L * 1024 * 1024
        private const val DEFAULT_SCOPE = "default"
        private const val CLIENT_NAME = "Character Chat"
        private const val REDIRECT_SCHEME = "uk.nordtek.characterchat"
        private const val REDIRECT_HOST = "oauth"
        private val ALLOWED_REDIRECT_PATHS = setOf(null, "", "/")
        private const val CALL_TIMEOUT_SECONDS = 30L
        private val JSON = "application/json".toMediaType()

        private fun s256(verifier: String): String =
            B64URL.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

        private fun hash(s: String): String = s256(s)

        private fun stripSlash(s: String) = s.trimEnd('/')

        /** OAuth error codes are short ASCII identifiers; anything else is replaced. */
        private fun errorCode(raw: String): String =
            raw.takeIf { it.length <= 40 && it.all { c -> c.isLetterOrDigit() && c.code < 128 || c == '_' } } ?: "unknown_error"

        private fun parseObject(s: String): JsonObject? = try { Json.parseToJsonElement(s) as? JsonObject } catch (_: Exception) { null }

        /** A parameter that appears exactly once (RFC 6749 §3.1), else null. */
        private fun single(uri: Uri, name: String): String? = uri.getQueryParameters(name).singleOrNull()

        const val REDIRECT_URI = "uk.nordtek.characterchat://oauth"
    }
}
