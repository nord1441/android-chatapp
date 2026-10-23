package uk.nordtek.characterchat.mcp

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test fun idValidation() {
        for (id in listOf("", "A", "a_b", "a b", "x".repeat(33), "a__b")) rejects { repo.save(s(id = id), null) }
    }

    @Test fun tokenWithControlCharsRejected() {
        rejects { repo.save(s(), "abc\nX: y") }
    }
}
