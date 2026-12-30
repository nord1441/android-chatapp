package uk.nordtek.characterchat.mcp

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.data.InMemorySecretStore
import uk.nordtek.characterchat.data.SecretStore
import java.net.URLDecoder
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class McpOAuthTest {
    private class MutableClock(var now: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
        override fun instant(): Instant = now
    }

    /**
     * SecretStore that records every write ("put:key", "putDurable:key", ...) and whose durable token writes can be
     * made to fail (simulated disk/Keystore failure).
     */
    private class FlakyStore(private val inner: SecretStore = InMemorySecretStore()) : SecretStore {
        @Volatile var failTokenWrites = false
        val calls = CopyOnWriteArrayList<String>()
        override fun get(key: String) = inner.get(key)
        override fun put(key: String, value: String) { calls += "put:$key"; inner.put(key, value) }
        override fun remove(key: String) { calls += "remove:$key"; inner.remove(key) }
        override fun putDurable(key: String, value: String) {
            calls += "putDurable:$key"
            if (failTokenWrites && key.startsWith("oauth.tokens.")) throw java.io.IOException("commit failed")
            inner.putDurable(key, value)
        }
        override fun removeDurable(key: String) {
            calls += "removeDurable:$key"
            if (failTokenWrites && key.startsWith("oauth.tokens.")) throw java.io.IOException("commit failed")
            inner.removeDurable(key)
        }
    }

    private class Req(val path: String, val method: String, val body: String) {
        val form: Map<String, String> by lazy { parseForm(body) }
    }

    private lateinit var web: MockWebServer
    /** Redirect target: must never be contacted. */
    private lateinit var evil: MockWebServer
    /** path → 3xx status; such paths answer with a redirect to [evil]. */
    @Volatile private var redirects: Map<String, Int> = emptyMap()
    private val http = OkHttpClient()
    private val secrets = FlakyStore()
    private val store = TokenStore(secrets)
    private val clock = MutableClock(Instant.parse("2026-10-23T00:00:00Z"))
    private val requests = CopyOnWriteArrayList<Req>()
    private val tokenCalls = AtomicInteger()
    private val messages = CopyOnWriteArrayList<String>()

    // Configurable server behaviour.
    @Volatile private var pathAwarePrm = false
    @Volatile private var asOverride: ((String) -> String)? = null
    @Volatile private var tokenHandler: (Req) -> MockResponse = { okToken("at-1", "rt-1") }

    private lateinit var base: String
    private lateinit var server: McpServer

    @Before fun setUp() {
        web = MockWebServer()
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val r = Req(request.path!!.substringBefore('?'), request.method!!, request.body.readUtf8())
                requests += r
                redirects[r.path]?.let { code ->
                    if (r.path == "/token") tokenCalls.incrementAndGet()
                    return MockResponse().setResponseCode(code).setHeader("Location", evil.url(r.path).toString())
                }
                return when (r.path) {
                    "/.well-known/oauth-protected-resource/mcp" ->
                        if (pathAwarePrm) json(prm()) else MockResponse().setResponseCode(404)
                    "/.well-known/oauth-protected-resource" -> json(prm())
                    "/.well-known/oauth-authorization-server" -> json(asOverride?.invoke(base) ?: asMeta(base))
                    "/register" -> json("""{"client_id":"cid-1","redirect_uris":["uk.nordtek.characterchat://oauth"]}""", 201)
                    "/token" -> { tokenCalls.incrementAndGet(); tokenHandler(r) }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        web.start()
        evil = MockWebServer()
        evil.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = json(prm(), 200)
        }
        evil.start()
        base = web.url("/").toString().trimEnd('/')
        server = McpServer("srv1", "Notion", "$base/mcp", McpAuth.OAUTH, null, true, emptySet())
    }

    @After fun tearDown() {
        try { web.shutdown() } catch (_: java.io.IOException) {}
        try { evil.shutdown() } catch (_: java.io.IOException) {}
    }

    private fun origin(): String = McpOrigin.of(server.url)!!

    private fun prm() = """{"resource":"$base","authorization_servers":["$base"],"scopes_supported":["default"]}"""
    private fun asMeta(issuer: String, s256: Boolean = true, registration: Boolean = true, token: String = "$issuer/token") = """
        {"issuer":"$issuer","authorization_endpoint":"$issuer/authorize","token_endpoint":"$token",
         ${if (registration) "\"registration_endpoint\":\"$issuer/register\"," else ""}
         "response_types_supported":["code"],"code_challenge_methods_supported":[${if (s256) "\"S256\"" else "\"plain\""}],
         "authorization_response_iss_parameter_supported":true}
    """.trimIndent()

    private fun json(body: String, code: Int = 200) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun okToken(access: String, refresh: String?, expiresIn: Int = 3600) = json(
        """{"access_token":"$access","token_type":"Bearer","expires_in":$expiresIn${if (refresh != null) ",\"refresh_token\":\"$refresh\"" else ""}}""",
    )

    private fun oauthError(code: String, status: Int = 400) = json("""{"error":"$code","error_description":"nope"}""", status)

    private fun oauth(allowInsecure: Boolean = true) =
        McpOAuth(http, store, clock, allowInsecureHost = { allowInsecure && (it == web.hostName || it == evil.hostName) })

    private fun paths() = requests.map { it.path }
    private fun tokenRequests() = requests.filter { it.path == "/token" }

    private fun redirect(uri: Uri, vararg extra: Pair<String, String>, state: String? = uri.getQueryParameter("state"), iss: String? = base): Uri {
        val b = Uri.parse(McpOAuth.REDIRECT_URI).buildUpon()
        if (state != null) b.appendQueryParameter("state", state)
        if (iss != null) b.appendQueryParameter("iss", iss)
        extra.forEach { b.appendQueryParameter(it.first, it.second) }
        return b.build()
    }

    private suspend inline fun expectOAuthFailure(block: () -> Unit): McpOAuthException {
        try {
            block()
        } catch (e: McpOAuthException) {
            val m = e.message.orEmpty()
            messages += m
            assertTrue("message too long: $m", m.length <= 200)
            return e
        }
        fail("expected McpOAuthException")
        throw AssertionError()
    }

    private fun seedLoggedIn(access: String = "at-old", refresh: String? = "rt-old", expiresIn: Duration = Duration.ofSeconds(10)) {
        store.saveClient(server.id, origin(), OAuthClientInfo("cid-1", McpOAuth.REDIRECT_URI, base))
        store.save(server.id, origin(), OAuthTokens(access, refresh, clock.now.plus(expiresIn)))
    }

    // (a)
    @Test fun beginDiscoversRegistersAndReturnsAuthorizationUrl() = runBlocking {
        val o = oauth()
        val uri = o.beginAuthorization(server)

        assertEquals(
            listOf(
                "/.well-known/oauth-protected-resource/mcp",
                "/.well-known/oauth-protected-resource",
                "/.well-known/oauth-authorization-server",
                "/register",
            ),
            paths(),
        )
        val reg = kotlinx.serialization.json.Json.parseToJsonElement(requests.last().body).toString()
        assertTrue(reg, reg.contains("\"client_name\":\"Character Chat\""))
        assertTrue(reg, reg.contains("\"redirect_uris\":[\"uk.nordtek.characterchat://oauth\"]"))
        assertTrue(reg, reg.contains("\"grant_types\":[\"authorization_code\",\"refresh_token\"]"))
        assertTrue(reg, reg.contains("\"response_types\":[\"code\"]"))
        assertTrue(reg, reg.contains("\"token_endpoint_auth_method\":\"none\""))
        assertEquals(OAuthClientInfo("cid-1", McpOAuth.REDIRECT_URI, base), store.loadClient(server.id, origin()))

        assertEquals("$base/authorize", uri.buildUpon().clearQuery().build().toString())
        assertEquals("code", uri.getQueryParameter("response_type"))
        assertEquals("cid-1", uri.getQueryParameter("client_id"))
        assertEquals(McpOAuth.REDIRECT_URI, uri.getQueryParameter("redirect_uri"))
        assertEquals("S256", uri.getQueryParameter("code_challenge_method"))
        assertEquals(43, uri.getQueryParameter("code_challenge")!!.length)
        assertTrue(uri.getQueryParameter("state")!!.length >= 22)
        assertEquals("default", uri.getQueryParameter("scope"))
        assertEquals(base, uri.getQueryParameter("resource"))

        val second = o.beginAuthorization(server)
        assertEquals("no re-registration, metadata cached", 4, requests.size)
        assertNotEquals(uri.getQueryParameter("state"), second.getQueryParameter("state"))
        assertNotEquals(uri.getQueryParameter("code_challenge"), second.getQueryParameter("code_challenge"))
    }

    @Test fun pathAwareProtectedResourceMetadataIsUsedFirst() = runBlocking {
        pathAwarePrm = true
        oauth().beginAuthorization(server)
        assertEquals("/.well-known/oauth-protected-resource/mcp", paths().first())
        assertFalse(paths().contains("/.well-known/oauth-protected-resource"))
    }

    @Test fun storedRegistrationIsReusedByANewInstance() = runBlocking {
        oauth().beginAuthorization(server)
        oauth().beginAuthorization(server)
        assertEquals(1, paths().count { it == "/register" })
    }

    @Test fun reRegistersWhenStoredClientBelongsToAnotherIssuer() = runBlocking {
        store.saveClient(server.id, origin(), OAuthClientInfo("old", McpOAuth.REDIRECT_URI, "https://other.example"))
        val uri = oauth().beginAuthorization(server)
        assertEquals(1, paths().count { it == "/register" })
        assertEquals("cid-1", uri.getQueryParameter("client_id"))
    }

    @Test fun metadataWithoutS256Fails() = runBlocking {
        asOverride = { asMeta(it, s256 = false) }
        val e = expectOAuthFailure { oauth().beginAuthorization(server) }
        assertTrue(e.message!!, e.message!!.contains("PKCE"))
        assertFalse(paths().contains("/register"))
    }

    @Test fun metadataWithoutRegistrationEndpointFails() = runBlocking {
        asOverride = { asMeta(it, registration = false) }
        expectOAuthFailure { oauth().beginAuthorization(server) }
        Unit
    }

    @Test fun issuerMismatchFails() = runBlocking {
        asOverride = { asMeta("https://evil.example") }
        expectOAuthFailure { oauth().beginAuthorization(server) }
        assertNull(store.loadClient(server.id, origin()))
    }

    @Test fun nonHttpsServerRejectedWithoutTestOverride() = runBlocking {
        expectOAuthFailure { oauth(allowInsecure = false).beginAuthorization(server) }
        assertTrue(requests.isEmpty())
    }

    @Test fun nonHttpsDiscoveredEndpointRejected() = runBlocking {
        asOverride = { asMeta(it, token = "http://evil.example/token") }
        expectOAuthFailure { oauth().beginAuthorization(server) }
        Unit
    }

    // (b)
    @Test fun completeRejectsWrongStateThenExchangesWithVerifier() = runBlocking {
        val o = oauth()
        val auth = o.beginAuthorization(server)
        expectOAuthFailure { o.completeAuthorization(redirect(auth, "code" to "the-code", state = "wrong-state")) }
        assertEquals(0, tokenCalls.get())

        assertEquals(server.id, o.completeAuthorization(redirect(auth, "code" to "the-code")))
        val form = tokenRequests().single().form
        assertEquals("authorization_code", form["grant_type"])
        assertEquals("the-code", form["code"])
        assertEquals(McpOAuth.REDIRECT_URI, form["redirect_uri"])
        assertEquals("cid-1", form["client_id"])
        assertEquals(base, form["resource"])
        val verifier = form["code_verifier"]!!
        assertTrue(verifier.length in 43..128)
        assertEquals(auth.getQueryParameter("code_challenge"), s256(verifier))

        val t = store.load(server.id, origin())!!
        assertEquals("at-1", t.accessToken)
        assertEquals("rt-1", t.refreshToken)
        assertEquals(clock.now.plusSeconds(3600), t.expiresAt)
        assertTrue(o.isLoggedIn(server))
        assertEquals("Bearer at-1", o.authorizationHeader(server))
    }

    @Test fun completeWithServerOverloadChecksServer() = runBlocking {
        val o = oauth()
        val auth = o.beginAuthorization(server)
        o.completeAuthorization(server, redirect(auth, "code" to "c"))
        assertNotNull(store.load(server.id, origin()))
    }

    @Test fun reusedStateFails() = runBlocking {
        val o = oauth()
        val auth = o.beginAuthorization(server)
        o.completeAuthorization(redirect(auth, "code" to "c1"))
        expectOAuthFailure { o.completeAuthorization(redirect(auth, "code" to "c1")) }
        assertEquals(1, tokenCalls.get())
    }

    @Test fun expiredPendingFailsAndIsRemoved() = runBlocking {
        val o = oauth()
        val auth = o.beginAuthorization(server)
        clock.now = clock.now.plus(Duration.ofMinutes(11))
        expectOAuthFailure { o.completeAuthorization(redirect(auth, "code" to "c")) }
        assertEquals(0, tokenCalls.get())
        assertNull(secrets.get("oauth.pending"))
    }

    @Test fun newBeginReplacesOlderPendingForSameServer() = runBlocking {
        val o = oauth()
        val first = o.beginAuthorization(server)
        val second = o.beginAuthorization(server)
        expectOAuthFailure { o.completeAuthorization(redirect(first, "code" to "c")) }
        o.completeAuthorization(redirect(second, "code" to "c"))
        assertEquals(1, tokenCalls.get())
    }

    @Test fun pendingSurvivesProcessDeath() = runBlocking {
        val auth = oauth().beginAuthorization(server)
        val fresh = oauth() // new instance, same SecretStore: no in-memory state
        assertEquals(server.id, fresh.completeAuthorization(redirect(auth, "code" to "c")))
        assertEquals(s256(tokenRequests().single().form["code_verifier"]!!), auth.getQueryParameter("code_challenge"))
    }

    @Test fun accessDeniedRedirectFailsWithoutEchoingDescription() = runBlocking {
        val o = oauth()
        val auth = o.beginAuthorization(server)
        val longText = "x".repeat(5000)
        val e = expectOAuthFailure {
            o.completeAuthorization(redirect(auth, "error" to "access_denied", "error_description" to longText))
        }
        assertTrue(e.message!!, e.message!!.contains("access_denied"))
        assertFalse(e.message!!.contains("xxxxxxxxxx"))
        assertEquals(0, tokenCalls.get())
        // The state was consumed.
        expectOAuthFailure { o.completeAuthorization(redirect(auth, "code" to "c")) }
        Unit
    }

    @Test fun wrongRedirectSchemeOrHostFails() = runBlocking {
        val o = oauth()
        val auth = o.beginAuthorization(server)
        val state = auth.getQueryParameter("state")!!
        expectOAuthFailure { o.completeAuthorization(Uri.parse("evil.app://oauth?state=$state&code=c&iss=$base")) }
        expectOAuthFailure { o.completeAuthorization(Uri.parse("uk.nordtek.characterchat://other?state=$state&code=c&iss=$base")) }
        assertEquals(0, tokenCalls.get())
        o.completeAuthorization(redirect(auth, "code" to "c")) // pending untouched by the bad redirects
        Unit
    }

    @Test fun issMismatchOrMissingFails() = runBlocking {
        val o = oauth()
        val a1 = o.beginAuthorization(server)
        expectOAuthFailure { o.completeAuthorization(redirect(a1, "code" to "c", iss = "https://evil.example")) }
        val a2 = o.beginAuthorization(server)
        expectOAuthFailure { o.completeAuthorization(redirect(a2, "code" to "c", iss = null)) }
        assertEquals(0, tokenCalls.get())
    }

    @Test fun missingCodeFails() = runBlocking {
        val o = oauth()
        val auth = o.beginAuthorization(server)
        expectOAuthFailure { o.completeAuthorization(redirect(auth)) }
        Unit
    }

    @Test fun invalidClientOnExchangeClearsClientOnceAndAsksToLogInAgain() = runBlocking {
        tokenHandler = { oauthError("invalid_client", 401) }
        val o = oauth()
        val auth = o.beginAuthorization(server)
        val e = expectOAuthFailure { o.completeAuthorization(redirect(auth, "code" to "c")) }
        assertTrue(e.message!!, e.message!!.contains("ログイン"))
        assertEquals(1, tokenCalls.get())
        assertNull(store.loadClient(server.id, origin()))
        assertNull(store.load(server.id, origin()))
        // Next login registers a fresh client.
        o.beginAuthorization(server)
        assertEquals(2, paths().count { it == "/register" })
    }

    // (c)
    @Test fun parallelCallersWithExpiringTokenRefreshOnce() = runBlocking {
        seedLoggedIn(expiresIn = Duration.ofSeconds(30)) // inside the 60 s window
        tokenHandler = { Thread.sleep(300); okToken("at-new", "rt-new") }
        val o = oauth()
        val headers = (1..5).map { async(Dispatchers.Default) { o.authorizationHeader(server) } }.awaitAll()
        assertEquals(List(5) { "Bearer at-new" }, headers)
        assertEquals(1, tokenCalls.get())
        val form = tokenRequests().single().form
        assertEquals("refresh_token", form["grant_type"])
        assertEquals("rt-old", form["refresh_token"])
        assertEquals("cid-1", form["client_id"])
        assertEquals(base, form["resource"])
        assertEquals("rt-new", store.load(server.id, origin())!!.refreshToken)
    }

    @Test fun validTokenIsNotRefreshed() = runTest {
        seedLoggedIn(expiresIn = Duration.ofMinutes(5))
        assertEquals("Bearer at-old", oauth().authorizationHeader(server))
        assertEquals(0, tokenCalls.get())
    }

    @Test fun notLoggedInReturnsNull() = runBlocking {
        assertNull(oauth().authorizationHeader(server))
        assertFalse(oauth().isLoggedIn(server))
    }

    // (d)
    @Test fun invalidGrantClearsTokens() = runBlocking {
        seedLoggedIn()
        tokenHandler = { oauthError("invalid_grant") }
        val o = oauth()
        assertNull(o.authorizationHeader(server))
        assertNull(store.load(server.id, origin()))
        assertNotNull("client registration kept", store.loadClient(server.id, origin()))
        assertNull(o.authorizationHeader(server))
        assertEquals(1, tokenCalls.get())
    }

    // (e)
    @Test fun oldRefreshTokenIsNeverResent() = runBlocking {
        seedLoggedIn()
        val o = oauth()
        tokenHandler = { okToken("at-2", "rt-2", expiresIn = 120) }
        assertEquals("Bearer at-2", o.authorizationHeader(server))
        clock.now = clock.now.plusSeconds(100)
        tokenHandler = { okToken("at-3", null, expiresIn = 120) } // no rotation this time: keep rt-2
        assertEquals("Bearer at-3", o.authorizationHeader(server))
        assertEquals("rt-2", store.load(server.id, origin())!!.refreshToken)
        assertEquals(listOf("rt-old", "rt-2"), tokenRequests().map { it.form["refresh_token"] })
    }

    @Test fun failedSaveDoesNotHandOutTokenNorResendSpentRefreshToken() = runBlocking {
        seedLoggedIn(expiresIn = Duration.ofSeconds(-1)) // expired: the old access token is unusable
        tokenHandler = { okToken("at-2", "rt-2") }
        val o = oauth()
        secrets.failTokenWrites = true // neither the new tokens can be saved nor the old ones removed
        assertNull(o.authorizationHeader(server))
        assertEquals("rt-old", store.load(server.id, origin())!!.refreshToken)
        secrets.failTokenWrites = false
        assertNull(o.authorizationHeader(server))
        assertNull(store.load(server.id, origin()))
        assertEquals("rt-old was spent; it must not be sent again", 1, tokenCalls.get())
    }

    @Test fun failedDurableSaveHandsOutNoTokenAndOldTokenStaysUsableUntilExpiry() = runBlocking {
        seedLoggedIn(expiresIn = Duration.ofSeconds(30)) // refresh due, old access token not yet expired
        tokenHandler = { okToken("at-2", "rt-2") }
        val o = oauth()
        secrets.failTokenWrites = true // durable save and the best-effort clear both fail
        assertNull("nothing is handed out when the rotated tokens could not be persisted", o.authorizationHeader(server))
        assertTrue(secrets.calls.contains("putDurable:oauth.tokens.srv1"))
        secrets.failTokenWrites = false
        // Old tokens are still stored: the access token is usable until it expires, rt-old is never resent.
        assertEquals("Bearer at-old", o.authorizationHeader(server))
        clock.now = clock.now.plusSeconds(31)
        assertNull(o.authorizationHeader(server))
        assertNull(store.load(server.id, origin()))
        assertEquals(1, tokenCalls.get())
    }

    @Test fun oauthStateIsWrittenOnlyThroughTheDurablePath() = runBlocking {
        val o = oauth()
        val auth = o.beginAuthorization(server) // client + pending
        o.completeAuthorization(redirect(auth, "code" to "c")) // pending removed, tokens saved
        clock.now = clock.now.plusSeconds(3600)
        tokenHandler = { okToken("at-2", "rt-2") }
        assertEquals("Bearer at-2", o.authorizationHeader(server)) // refresh saved
        o.logout(server.id) // tokens cleared
        o.beginAuthorization(server)
        tokenHandler = { oauthError("invalid_client", 401) }
        val a2 = o.beginAuthorization(server)
        expectOAuthFailure { o.completeAuthorization(redirect(a2, "code" to "c")) } // client + tokens cleared

        val oauthWrites = secrets.calls.filter { it.substringAfter(':').startsWith("oauth.") }
        assertTrue(oauthWrites.toString(), oauthWrites.none { it.startsWith("put:") || it.startsWith("remove:") })
        for (expected in listOf(
            "putDurable:oauth.client.srv1", "putDurable:oauth.pending", "putDurable:oauth.tokens.srv1",
            "removeDurable:oauth.tokens.srv1", "removeDurable:oauth.client.srv1",
        )) assertTrue("$expected in $oauthWrites", oauthWrites.contains(expected))
        // The pending list is emptied via removeDurable once the last login completes.
        assertTrue(oauthWrites.toString(), oauthWrites.contains("removeDurable:oauth.pending"))
    }

    @Test fun serverErrorKeepsTokens() = runBlocking {
        seedLoggedIn(expiresIn = Duration.ofSeconds(30))
        tokenHandler = { MockResponse().setResponseCode(503) }
        val o = oauth()
        assertEquals("not yet expired: still usable", "Bearer at-old", o.authorizationHeader(server))
        clock.now = clock.now.plusSeconds(31)
        assertNull("expired and refresh failed", o.authorizationHeader(server))
        assertEquals("rt-old", store.load(server.id, origin())!!.refreshToken)
        tokenHandler = { okToken("at-2", "rt-2") }
        assertEquals("Bearer at-2", o.authorizationHeader(server))
        assertEquals(listOf("rt-old", "rt-old", "rt-old"), tokenRequests().map { it.form["refresh_token"] })
    }

    @Test fun invalidClientOnRefreshClearsClientAndTokensOnce() = runBlocking {
        seedLoggedIn()
        tokenHandler = { oauthError("invalid_client", 401) }
        val o = oauth()
        assertNull(o.authorizationHeader(server))
        assertNull(o.authorizationHeader(server))
        assertEquals(1, tokenCalls.get())
        assertNull(store.loadClient(server.id, origin()))
        assertNull(store.load(server.id, origin()))
    }

    @Test fun onUnauthorizedRefreshesOnlyOnceForTheSameFailedToken() = runBlocking {
        seedLoggedIn(expiresIn = Duration.ofMinutes(30))
        val o = oauth()
        assertEquals("Bearer at-old", o.authorizationHeader(server)) // two requests were sent with at-old ...
        tokenHandler = { okToken("at-2", "rt-2") }
        o.onUnauthorized(server) // ... first 401 → refresh
        o.onUnauthorized(server) // second 401 for the same token → already refreshed
        assertEquals(1, tokenCalls.get())
        assertEquals("Bearer at-2", o.authorizationHeader(server))
        o.onUnauthorized(server) // at-2 rejected → refresh again with rt-2
        assertEquals(listOf("rt-old", "rt-2"), tokenRequests().map { it.form["refresh_token"] })
    }

    @Test fun needsLoginAfterLostTokensOrARefusedRequest() = runBlocking {
        val o = oauth()
        assertTrue(o.needsLogin(server))
        seedLoggedIn(expiresIn = Duration.ofMinutes(30))
        assertFalse(o.needsLogin(server))
        val before = o.changes.value
        o.onRejected(server) // tokens still stored, but the server answers 401
        assertTrue(o.needsLogin(server))
        assertTrue(o.changes.value > before)
        o.onAccepted(server)
        assertFalse(o.needsLogin(server))
    }

    @Test fun logoutClearsTokensButKeepsClient() = runBlocking {
        seedLoggedIn(expiresIn = Duration.ofMinutes(30))
        val o = oauth()
        assertTrue(o.isLoggedIn(server))
        o.logout(server.id)
        assertFalse(o.isLoggedIn(server))
        assertNull(o.authorizationHeader(server))
        assertNotNull(store.loadClient(server.id, origin()))
    }

    @Test fun nonOAuthServerGetsNoHeader() = runBlocking {
        seedLoggedIn(expiresIn = Duration.ofMinutes(30))
        assertNull(oauth().authorizationHeader(server.copy(auth = McpAuth.BEARER)))
    }

    @Test fun corruptedEntriesReadAsNullAndAreRemoved() {
        secrets.put("oauth.tokens.srv1", "{not json")
        secrets.put("oauth.client.srv1", "[]")
        assertNull(store.load("srv1", origin()))
        assertNull(store.loadClient("srv1", origin()))
        assertNull(secrets.get("oauth.tokens.srv1"))
        assertNull(secrets.get("oauth.client.srv1"))
    }

    @Test fun secretsNeverAppearInMessagesOrToString() = runBlocking {
        val t = OAuthTokens("at-SECRET", "rt-SECRET", Instant.EPOCH)
        assertFalse(t.toString().contains("SECRET"))

        tokenHandler = { r -> json("""{"error":"invalid_request","error_description":"bad ${r.form["code"]} ${r.form["code_verifier"]}"}""", 400) }
        val o = oauth()
        val auth = o.beginAuthorization(server)
        expectOAuthFailure { o.completeAuthorization(redirect(auth, "code" to "code-SECRET")) }
        val verifier = tokenRequests().single().form["code_verifier"]!!
        val state = auth.getQueryParameter("state")!!
        expectOAuthFailure { o.completeAuthorization(redirect(auth, "code" to "code-SECRET")) }
        val a2 = o.beginAuthorization(server)
        expectOAuthFailure { o.completeAuthorization(redirect(a2, "code" to "code-SECRET", iss = "https://evil.example/code-SECRET")) }
        assertTrue(messages.size >= 3)
        for (m in messages) {
            assertFalse(m, m.contains("SECRET"))
            assertFalse(m, m.contains(verifier))
            assertFalse(m, m.contains(state))
        }
    }

    // ---- redirects are never followed ----

    @Test fun redirectOnCodeExchangeIsNotFollowedAndAsksToLogInAgain() = runBlocking {
        val o = oauth()
        val auth = o.beginAuthorization(server)
        for (code in listOf(307, 308)) {
            redirects = mapOf("/token" to code)
            val a = if (code == 307) auth else o.beginAuthorization(server)
            val e = expectOAuthFailure { o.completeAuthorization(redirect(a, "code" to "code-x")) }
            assertTrue(e.message!!, e.message!!.contains("ログイン"))
        }
        assertEquals(0, evil.requestCount)
        assertNull(store.load(server.id, origin()))
    }

    @Test fun redirectOnRefreshIsTransientAndKeepsTokens() = runBlocking {
        seedLoggedIn(expiresIn = Duration.ofSeconds(30))
        redirects = mapOf("/token" to 307)
        val o = oauth()
        assertEquals("Bearer at-old", o.authorizationHeader(server))
        assertEquals(0, evil.requestCount)
        assertEquals("rt-old", store.load(server.id, origin())!!.refreshToken)
        redirects = emptyMap()
        tokenHandler = { okToken("at-2", "rt-2") }
        assertEquals("Bearer at-2", o.authorizationHeader(server))
        assertEquals(listOf("rt-old", "rt-old"), tokenRequests().map { it.form["refresh_token"] })
    }

    @Test fun redirectsDuringDiscoveryOrRegistrationFail() = runBlocking {
        val cases = listOf(
            "/.well-known/oauth-protected-resource" to 301,
            "/.well-known/oauth-protected-resource" to 302,
            "/.well-known/oauth-authorization-server" to 302,
            "/.well-known/oauth-authorization-server" to 307,
            "/register" to 307,
            "/register" to 301,
        )
        for ((path, code) in cases) {
            redirects = mapOf(path to code)
            expectOAuthFailure { oauth().beginAuthorization(server) }
            assertEquals("$path $code", 0, evil.requestCount)
        }
        assertNull(store.loadClient(server.id, origin()))
    }

    @Test fun redirectUriWithSlashPathIsAcceptedOtherPathsAreNot() = runBlocking {
        val o = oauth()
        val a1 = o.beginAuthorization(server)
        val s1 = a1.getQueryParameter("state")!!
        expectOAuthFailure { o.completeAuthorization(Uri.parse("uk.nordtek.characterchat://oauth/x?state=$s1&code=c&iss=$base")) }
        assertEquals(server.id, o.completeAuthorization(Uri.parse("uk.nordtek.characterchat://oauth/?state=$s1&code=c&iss=$base")))
        val a2 = o.beginAuthorization(server)
        val s2 = a2.getQueryParameter("state")!!
        assertEquals(server.id, o.completeAuthorization(Uri.parse("uk.nordtek.characterchat://oauth?state=$s2&code=c&iss=$base")))
    }

    private companion object {
        fun parseForm(body: String): Map<String, String> = body.split('&').filter { it.isNotEmpty() }.associate {
            val (k, v) = (it.split('=', limit = 2) + "").take(2)
            URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
        }

        fun s256(verifier: String): String = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
    }

    // ---- origin binding (Task 18A fix: tokens must never reach another host) ---------------------------------

    @Test fun originOfNormalizesSchemeHostAndPort() {
        assertEquals("https://mcp.notion.com:443", McpOrigin.of("https://MCP.Notion.com/mcp"))
        assertEquals("https://mcp.notion.com:443", McpOrigin.of("https://mcp.notion.com:443/x?y"))
        assertEquals("https://mcp.notion.com:8443", McpOrigin.of("https://mcp.notion.com:8443/mcp"))
        assertNull(McpOrigin.of("not a url"))
    }

    @Test fun tokensAreNotSentToAnotherOrigin() = runBlocking {
        seedLoggedIn(access = "at-secret", expiresIn = Duration.ofHours(1))
        val other = MockWebServer()
        other.start()
        try {
            other.enqueue(MockResponse().setResponseCode(401))
            other.enqueue(MockResponse().setResponseCode(401))
            val moved = server.copy(url = other.url("/mcp").toString())
            val o = oauth()
            assertNull(o.authorizationHeader(moved))
            assertFalse(o.isLoggedIn(moved))
            try { McpClient(moved, http, o).listTools() } catch (_: Exception) {}
            assertTrue(other.requestCount >= 1)
            repeat(other.requestCount) {
                val r = other.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS)!!
                assertNull("token sent to another origin", r.getHeader("Authorization"))
            }
            assertEquals(0, tokenCalls.get()) // no refresh attempted for the foreign origin
            // the original origin still works
            assertEquals("Bearer at-secret", o.authorizationHeader(server))
        } finally {
            other.shutdown()
        }
    }

    @Test fun samePathChangeKeepsLogin() = runBlocking {
        seedLoggedIn(access = "at-1", expiresIn = Duration.ofHours(1))
        val moved = server.copy(url = "$base/other/path")
        assertEquals("Bearer at-1", oauth().authorizationHeader(moved))
        assertTrue(oauth().isLoggedIn(moved))
    }

    @Test fun legacyEntriesWithoutOriginAreNotLoggedIn() = runBlocking {
        secrets.putDurable("oauth.tokens.srv1", """{"accessToken":"at-legacy","refreshToken":"rt","expiresAtMillis":${clock.now.plusSeconds(3600).toEpochMilli()}}""")
        secrets.putDurable("oauth.client.srv1", """{"clientId":"cid-1","redirectUri":"${McpOAuth.REDIRECT_URI}","issuer":"$base"}""")
        val o = oauth()
        assertFalse(o.isLoggedIn(server))
        assertNull(o.authorizationHeader(server))
        assertNull(store.loadClient(server.id, origin()))
        assertEquals(0, tokenCalls.get())
    }

    @Test fun clientRegistrationIsBoundToOrigin() = runBlocking {
        store.saveClient(server.id, origin(), OAuthClientInfo("cid-1", McpOAuth.REDIRECT_URI, base))
        assertEquals("cid-1", store.loadClient(server.id, origin())?.clientId)
        assertNull(store.loadClient(server.id, "https://elsewhere.example:443"))
    }

    @Test fun clearAllRemovesTokensClientAndPending() = runBlocking {
        val o = oauth()
        o.beginAuthorization(server)
        seedLoggedIn()
        assertTrue(store.hasAny(server.id))
        store.clearAll(server.id)
        assertFalse(store.hasAny(server.id))
        assertNull(store.load(server.id, origin()))
        assertNull(store.loadClient(server.id, origin()))
        assertTrue(store.loadPending().none { it.serverId == server.id })
    }
}
