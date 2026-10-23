package uk.nordtek.characterchat.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.nordtek.characterchat.mcp.McpAuth
import uk.nordtek.characterchat.mcp.McpServer

class McpFormValidatorTest {
    private fun server(id: String, url: String, auth: McpAuth = McpAuth.NONE) =
        McpServer(id, id, url, auth, null, true, emptySet())

    @Test fun nameRules() {
        assertEquals(McpFormValidator.NameError.EMPTY, McpFormValidator.name(""))
        assertEquals(McpFormValidator.NameError.EMPTY, McpFormValidator.name("   "))
        assertNull(McpFormValidator.name("a"))
        assertNull(McpFormValidator.name("あ".repeat(40)))
        assertNull(McpFormValidator.name("  " + "a".repeat(40) + "  "))
        assertEquals(McpFormValidator.NameError.TOO_LONG, McpFormValidator.name("a".repeat(41)))
        assertEquals(McpFormValidator.NameError.INVALID_CHARACTER, McpFormValidator.name("a\nb"))
    }

    @Test fun urlRules() {
        val none = emptyList<McpServer>()
        assertEquals(McpFormValidator.UrlError.EMPTY, McpFormValidator.url("", null, none))
        assertEquals(McpFormValidator.UrlError.INVALID, McpFormValidator.url("not a url", null, none))
        assertEquals(McpFormValidator.UrlError.INVALID, McpFormValidator.url("http://example.com/mcp", null, none))
        assertEquals(McpFormValidator.UrlError.INVALID, McpFormValidator.url("ftp://example.com", null, none))
        assertNull(McpFormValidator.url("https://example.com/mcp", null, none))
        assertNull(McpFormValidator.url("  https://example.com/mcp  ", null, none))
        assertNull(McpFormValidator.url("http://localhost:8080/mcp", null, none))
        assertNull(McpFormValidator.url("http://127.0.0.1/mcp", null, none))
        assertNull(McpFormValidator.url("http://10.0.2.2:3000/mcp", null, none))
        assertEquals(McpFormValidator.UrlError.INVALID, McpFormValidator.url("http://192.168.0.5/mcp", null, none))
    }

    @Test fun credentialsInUrlGetTheirOwnError() {
        for (u in listOf("https://user:pw@example.com/mcp", "https://user@example.com/mcp", "https://:pw@example.com/mcp")) {
            assertEquals(u, McpFormValidator.UrlError.HAS_CREDENTIALS, McpFormValidator.url(u, null, emptyList()))
        }
    }

    @Test fun querySecretWarning() {
        for (u in listOf("https://a.example/mcp?token=abc", "https://a.example/mcp?API_KEY=1", "https://a.example/mcp?x=1&Access_Token=z",
            "https://a.example/mcp?apikey=1", "https://a.example/mcp?secret=1", "https://a.example/mcp?password=1", "https://a.example/mcp?auth=1", "https://a.example/mcp?key=1")) {
            assertTrue(u, McpFormValidator.urlLooksSecret(u))
        }
        for (u in listOf("https://a.example/mcp?page=2", "https://a.example/mcp", "https://a.example/token", "not a url")) {
            assertFalse(u, McpFormValidator.urlLooksSecret(u))
        }
    }

    @Test fun secondNotionServerIsRefused() {
        val existing = listOf(server("notion", "https://mcp.notion.com/mcp"))
        assertEquals(McpFormValidator.UrlError.NOTION_DUPLICATE, McpFormValidator.url("https://mcp.notion.com/mcp", null, existing))
        assertEquals(McpFormValidator.UrlError.NOTION_DUPLICATE, McpFormValidator.url("https://MCP.notion.com:443/sse", null, existing))
        // editing the existing Notion server itself is fine
        assertNull(McpFormValidator.url("https://mcp.notion.com/mcp", "notion", existing))
        // editing ANOTHER server into a Notion server is refused
        val two = existing + server("other", "https://example.com/mcp")
        assertEquals(McpFormValidator.UrlError.NOTION_DUPLICATE, McpFormValidator.url("https://mcp.notion.com/mcp", "other", two))
        // first Notion server is allowed
        assertNull(McpFormValidator.url("https://mcp.notion.com/mcp", null, listOf(server("other", "https://example.com/mcp"))))
        // look-alikes are not "the Notion server": they are warned about, not refused
        assertNull(McpFormValidator.url("https://notion.evil.com/mcp", null, existing))
    }

    @Test fun tokenRequiredOnNewBearerServer() {
        assertTrue(McpFormValidator.tokenRequired(null, true, "https://a.example/mcp", McpAuth.BEARER))
        assertFalse(McpFormValidator.tokenRequired(null, false, "https://a.example/mcp", McpAuth.NONE))
        assertFalse(McpFormValidator.tokenRequired(null, false, "https://a.example/mcp", McpAuth.OAUTH))
    }

    @Test fun tokenKeptOnlyWhenOriginAndAuthUnchangedAndStored() {
        val orig = server("s", "https://a.example/mcp", McpAuth.BEARER)
        assertFalse(McpFormValidator.tokenRequired(orig, true, "https://a.example/other/path", McpAuth.BEARER))
        assertFalse(McpFormValidator.tokenRequired(orig, true, "https://A.example:443/mcp", McpAuth.BEARER))
        assertTrue(McpFormValidator.tokenRequired(orig, false, "https://a.example/mcp", McpAuth.BEARER)) // none stored
        assertTrue(McpFormValidator.tokenRequired(orig, true, "https://b.example/mcp", McpAuth.BEARER)) // host changed
        assertTrue(McpFormValidator.tokenRequired(orig, true, "https://a.example:8443/mcp", McpAuth.BEARER)) // port changed
        assertTrue(McpFormValidator.tokenRequired(orig, true, "http://localhost/mcp", McpAuth.BEARER)) // scheme+host
        val none = server("s", "https://a.example/mcp", McpAuth.NONE)
        assertTrue(McpFormValidator.tokenRequired(none, false, "https://a.example/mcp", McpAuth.BEARER)) // auth changed
        val oauth = server("s", "https://a.example/mcp", McpAuth.OAUTH)
        assertTrue(McpFormValidator.tokenRequired(oauth, false, "https://a.example/mcp", McpAuth.BEARER))
        assertFalse(McpFormValidator.tokenRequired(orig, true, "https://a.example/mcp", McpAuth.NONE)) // not bearer
    }

    @Test fun tokenChecks() {
        assertEquals(McpFormValidator.TokenResult.Error(McpFormValidator.TokenError.REQUIRED), McpFormValidator.token("  ", McpAuth.BEARER, required = true))
        assertEquals(McpFormValidator.TokenResult.Keep, McpFormValidator.token("", McpAuth.BEARER, required = false))
        assertEquals(McpFormValidator.TokenResult.Keep, McpFormValidator.token("secret", McpAuth.NONE, required = false))
        assertEquals(McpFormValidator.TokenResult.Keep, McpFormValidator.token("secret", McpAuth.OAUTH, required = true))
        val ok = McpFormValidator.token("  abc123  ", McpAuth.BEARER, required = true) as McpFormValidator.TokenResult.Use
        assertEquals("abc123", ok.token)
        assertFalse(ok.toString().contains("abc123"))
        assertEquals(McpFormValidator.TokenResult.Error(McpFormValidator.TokenError.ILLEGAL_CHARACTER), McpFormValidator.token("abc def", McpAuth.BEARER, true))
        assertEquals(McpFormValidator.TokenResult.Error(McpFormValidator.TokenError.ILLEGAL_CHARACTER), McpFormValidator.token("abc\r\nX: 1", McpAuth.BEARER, true))
        assertEquals(McpFormValidator.TokenResult.Error(McpFormValidator.TokenError.ILLEGAL_CHARACTER), McpFormValidator.token("トークン", McpAuth.BEARER, false))
        assertEquals(McpFormValidator.TokenResult.Error(McpFormValidator.TokenError.TOO_LONG), McpFormValidator.token("a".repeat(513), McpAuth.BEARER, false))
    }

    @Test fun errorResultsDoNotHoldTheToken() {
        val e = McpFormValidator.token("bad token", McpAuth.BEARER, true)
        assertFalse(e.toString().contains("bad"))
    }
}
