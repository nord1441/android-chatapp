package uk.nordtek.characterchat.llm

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import uk.nordtek.characterchat.AppContainer
import uk.nordtek.characterchat.mcp.McpAuth
import uk.nordtek.characterchat.mcp.McpAuthProvider
import uk.nordtek.characterchat.mcp.McpClient
import uk.nordtek.characterchat.mcp.McpException
import uk.nordtek.characterchat.mcp.McpServer
import java.util.concurrent.TimeUnit

/** A 3xx is never followed: the redirect target must not see any request or credential header. */
class RedirectPolicyTest {
    private lateinit var origin: MockWebServer
    private lateinit var target: MockWebServer
    private val http: OkHttpClient = AppContainer.noRedirects(OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build())

    @Before fun setUp() { origin = MockWebServer().also { it.start() }; target = MockWebServer().also { it.start() } }
    @After fun tearDown() { runCatching { origin.shutdown() }; runCatching { target.shutdown() } }

    private fun redirect(code: Int) = MockResponse().setResponseCode(code).setHeader("Location", target.url("/stolen").toString())

    @Test fun clientFlagsAreOff() {
        assertFalse(http.followRedirects); assertFalse(http.followSslRedirects); assertTrue(http.interceptors.isEmpty())
    }

    @Test fun llmStreamRedirectIsAFixedErrorAndNeverFollowed() {
        for (code in listOf(301, 302, 307, 308)) {
            origin.enqueue(redirect(code))
            val client = GeminiClient("SECRET-KEY", http, origin.url("/").toString().trimEnd('/'))
            try {
                runBlocking { client.stream(LlmRequest("m", "s", listOf(LlmMessage.User("hi")), emptyList())).toList() }
                fail("expected LlmException")
            } catch (e: LlmException) {
                assertEquals(LlmErrorKind.OTHER, e.kind)
                assertEquals("サーバーがリダイレクトを返しました（対応していません）", e.message)
            }
        }
        assertEquals(0, target.requestCount)
    }

    @Test fun llmModelListRedirectIsAFixedError() {
        origin.enqueue(redirect(307))
        val client = GeminiClient("SECRET-KEY", http, origin.url("/").toString().trimEnd('/'))
        try { runBlocking { client.listModelsOrThrow() }; fail() } catch (e: LlmException) {
            assertEquals("サーバーがリダイレクトを返しました（対応していません）", e.message)
        }
        assertEquals(0, target.requestCount)
    }

    @Test fun mcpRedirectIsAFixedToolErrorAndTheBodyIsNotReposted() {
        origin.enqueue(redirect(307))
        val server = McpServer("s1", "S", origin.url("/mcp").toString(), McpAuth.NONE, null, true, emptySet())
        val auth = object : McpAuthProvider {
            override suspend fun authorizationHeader(server: McpServer) = "Bearer TOKEN"
            override suspend fun onUnauthorized(server: McpServer) {}
        }
        try { runBlocking { McpClient(server, http, auth).initialize() }; fail() } catch (e: McpException) {
            assertEquals("サーバーがリダイレクトを返しました（対応していません）", e.message)
        }
        assertEquals(0, target.requestCount)
        assertNull(target.takeRequest(100, TimeUnit.MILLISECONDS))
    }
}
