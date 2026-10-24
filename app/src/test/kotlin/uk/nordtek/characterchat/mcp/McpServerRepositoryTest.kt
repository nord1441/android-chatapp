package uk.nordtek.characterchat.mcp

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.data.AppDatabase
import uk.nordtek.characterchat.data.InMemorySecretStore

@RunWith(RobolectricTestRunner::class)
class McpServerRepositoryTest {
    private lateinit var db: AppDatabase
    private lateinit var secrets: InMemorySecretStore
    private lateinit var repo: McpServerRepository

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        secrets = InMemorySecretStore()
        repo = McpServerRepository(db.mcpServerDao(), secrets)
    }

    @After fun tearDown() = db.close()

    private fun s(id: String = "gh", url: String = "https://x.example/mcp", auth: McpAuth = McpAuth.BEARER) =
        McpServer(id, "GH", url, auth, null, true, emptySet())

    private fun rejects(block: suspend () -> Unit) = runBlocking {
        try { block(); fail("expected IllegalArgumentException") } catch (_: IllegalArgumentException) {}
    }

    @Test fun tokenGoesToSecretStoreNotRoom() = runBlocking {
        repo.save(s(), "TOK-123")
        assertEquals("TOK-123", secrets.get("mcp.bearer.gh"))
        val row = db.mcpServerDao().get("gh")!!
        assertFalse(row.toString().contains("TOK-123"))
        assertEquals("BEARER", row.auth)
        assertNull(repo.observeAll().first().single().bearerToken)
        assertEquals("Bearer TOK-123", BearerAuthProvider(secrets).authorizationHeader(s()))
        assertNull(BearerAuthProvider(secrets).authorizationHeader(s(auth = McpAuth.NONE)))
    }

    @Test fun paddedUrlIsStoredTrimmed() = runBlocking {
        repo.save(s(url = "  https://x.example/mcp \n"), "TOK")
        assertEquals("https://x.example/mcp", db.mcpServerDao().get("gh")!!.url)
        assertEquals("https://x.example/mcp", repo.observeAll().first().single().url)
    }

    @Test fun nullTokenKeepsExistingAndNonBearerClearsIt() = runBlocking {
        repo.save(s(), "TOK")
        repo.save(s(), null)
        assertEquals("TOK", secrets.get("mcp.bearer.gh"))
        repo.save(s(auth = McpAuth.NONE), null)
        assertNull(secrets.get("mcp.bearer.gh"))
    }

    @Test fun deleteRemovesSecretAndRow() = runBlocking {
        repo.save(s(), "TOK")
        repo.delete("gh")
        assertNull(secrets.get("mcp.bearer.gh"))
        assertTrue(repo.observeAll().first().isEmpty())
    }

    @Test fun enableAndToolToggles() = runBlocking {
        repo.save(s(), null)
        repo.setEnabled("gh", false)
        repo.setToolEnabled("gh", "t1", false)
        repo.setToolEnabled("gh", "t2", false)
        repo.setToolEnabled("gh", "t1", true)
        val got = repo.observeAll().first().single()
        assertFalse(got.enabled)
        assertEquals(setOf("t2"), got.disabledTools)
    }

    @Test fun saveUpdatesExisting() = runBlocking {
        repo.save(s(), null)
        repo.save(s(url = "https://y.example/mcp"), null)
        assertEquals("https://y.example/mcp", repo.observeAll().first().single().url)
    }

    @Test fun urlValidation() {
        for (u in listOf("http://evil.example/mcp", "ftp://x/y", "not a url", "")) rejects { repo.save(s(url = u), null) }
        runBlocking {
            for (u in listOf("http://localhost:8080/mcp", "http://127.0.0.1/mcp", "http://10.0.2.2:3000/mcp", "https://a.example/mcp")) {
                repo.save(s(id = "ok", url = u), null)
            }
        }
    }

    @Test fun urlWithEmbeddedCredentialsIsRejected() {
        for (u in listOf("https://user:pw@host.example/mcp", "https://user@host.example/mcp", "https://:pw@host.example/mcp",
            "https://@host.example/mcp", "http://user:pw@localhost/mcp")) {
            assertFalse(u, McpServerRepository.isAllowedUrl(u))
            rejects { repo.save(s(url = u), "tok") }
        }
        for (u in listOf("https://host.example/mcp", "https://host.example:8443/a?b=c", "http://localhost:8080/mcp",
            "http://127.0.0.1/mcp", "http://10.0.2.2:3000/mcp", "https://host.example/a@b")) {
            assertTrue(u, McpServerRepository.isAllowedUrl(u))
        }
    }

    @Test fun strictUrlShape() {
        val rejected = listOf(
            "https:\\\\user:pw@host.example/mcp", "https:/\\user@host.example/mcp", "https:user:pw@host.example/mcp",
            "https://good.com\\@evil.com/mcp", "https:///x", "https:\\\\x", "https:/\\x", "https:x", "https://\\x",
            "https://user@host/mcp", "https://user:pw@host/mcp", "https://:pw@host/mcp", "https://@host/mcp", "https://host@/x",
            "HTTPS://U@HOST/x", "https://good.com%2f@evil.com/", "https://host\\evil.com/mcp", "https://host .com/mcp",
            "http://example.com/mcp", "ftp://host/x", "//host/x", "https://",
        )
        for (u in rejected) assertFalse(u, McpServerRepository.isAllowedUrl(u))
        val accepted = listOf(
            "https://host/mcp", "https://host:8443/mcp?x=1", "https://host/a@b", "https://host/?email=a@b",
            "http://localhost:8080/mcp", "http://127.0.0.1/mcp", "http://10.0.2.2/mcp", "https://[2001:db8::1]/mcp",
            "  https://host/mcp  ", "HTTPS://Host.Example/mcp", "https://host/mcp#frag",
        )
        for (u in accepted) assertTrue(u, McpServerRepository.isAllowedUrl(u))
        assertTrue(McpServerRepository.hasUserInfo("https:user:pw@host.example/mcp"))
        assertTrue(McpServerRepository.hasUserInfo("https://u@h/x"))
        assertFalse(McpServerRepository.hasUserInfo("https://h/a@b"))
    }

    @Test fun idValidation() {
        for (id in listOf("", "A", "a_b", "a b", "x".repeat(33), "a__b", "1a", "-a", "9")) rejects { repo.save(s(id = id), null) }
    }

    @Test fun tokenWithControlCharsRejected() {
        rejects { repo.save(s(), "abc\nX: y") }
    }

    // ---- credentials are cleared when a server's origin or auth type changes (Task 18A fix) ------------------

    private val tokens get() = TokenStore(secrets)
    private fun seedOAuth(id: String, url: String) {
        val o = McpOrigin.of(url)!!
        tokens.save(id, o, OAuthTokens("at", "rt", java.time.Instant.parse("2030-01-01T00:00:00Z")))
        tokens.saveClient(id, o, OAuthClientInfo("cid", McpOAuth.REDIRECT_URI, "https://issuer.example"))
        tokens.savePending(listOf(PendingAuthorization("st", "ver", id, url, "https://issuer.example", 0)))
    }

    @Test fun oauthOriginChangeClearsTokensClientAndPending() = runBlocking {
        val a = s(id = "nt", url = "https://mcp.notion.com/mcp", auth = McpAuth.OAUTH)
        assertFalse(repo.save(a, null).credentialsCleared)
        seedOAuth("nt", a.url)
        val r = repo.save(a.copy(url = "https://evil.example/mcp"), null)
        assertTrue(r.credentialsCleared)
        assertFalse(tokens.hasAny("nt"))
        assertTrue(tokens.loadPending().isEmpty())
        assertNull(tokens.load("nt", McpOrigin.of(a.url)!!))
    }

    @Test fun samePathEditKeepsOAuthLogin() = runBlocking {
        val a = s(id = "nt", url = "https://mcp.notion.com/mcp", auth = McpAuth.OAUTH)
        repo.save(a, null)
        seedOAuth("nt", a.url)
        val r = repo.save(a.copy(url = "https://mcp.notion.com/other", name = "renamed"), null)
        assertFalse(r.credentialsCleared)
        assertNotNull(tokens.load("nt", McpOrigin.of(a.url)!!))
    }

    @Test fun authTypeChangeClearsOAuth() = runBlocking {
        val a = s(id = "nt", url = "https://mcp.notion.com/mcp", auth = McpAuth.OAUTH)
        repo.save(a, null)
        seedOAuth("nt", a.url)
        assertTrue(repo.save(a.copy(auth = McpAuth.BEARER), "TOK").credentialsCleared)
        assertFalse(tokens.hasAny("nt"))
        assertEquals("Bearer TOK", BearerAuthProvider(secrets).authorizationHeader(a.copy(auth = McpAuth.BEARER)))
    }

    @Test fun bearerOriginChangeClearsTokenAndNoHeaderIsSent() = runBlocking {
        repo.save(s(), "TOK")
        val moved = s(url = "https://other.example/mcp")
        val r = repo.save(moved, null)
        assertTrue(r.credentialsCleared)
        assertNull(secrets.get("mcp.bearer.gh"))
        assertNull(BearerAuthProvider(secrets).authorizationHeader(moved))
    }

    @Test fun bearerIsBoundToOriginEvenWithoutSave() = runBlocking {
        repo.save(s(), "TOK")
        assertEquals("Bearer TOK", BearerAuthProvider(secrets).authorizationHeader(s(url = "https://x.example/elsewhere")))
        assertNull(BearerAuthProvider(secrets).authorizationHeader(s(url = "https://other.example/mcp")))
    }

    @Test fun legacyBearerWithoutOriginSendsNothing() = runBlocking {
        repo.save(s(), null)
        secrets.put("mcp.bearer.gh", "LEGACY")
        assertNull(BearerAuthProvider(secrets).authorizationHeader(s()))
    }

    @Test fun bearerEditToNewOriginWithNewTokenWorks() = runBlocking {
        repo.save(s(), "TOK")
        val moved = s(url = "https://other.example/mcp")
        repo.save(moved, "NEW")
        assertEquals("Bearer NEW", BearerAuthProvider(secrets).authorizationHeader(moved))
        assertNull(BearerAuthProvider(secrets).authorizationHeader(s()))
    }

    @Test fun deleteClearsOAuthToo() = runBlocking {
        val a = s(id = "nt", url = "https://mcp.notion.com/mcp", auth = McpAuth.OAUTH)
        repo.save(a, null)
        seedOAuth("nt", a.url)
        repo.delete("nt")
        assertFalse(tokens.hasAny("nt"))
    }
}
