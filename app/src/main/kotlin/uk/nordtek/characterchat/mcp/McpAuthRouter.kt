package uk.nordtek.characterchat.mcp

/**
 * Picks the credential source by [McpServer.auth]: NONE sends no header, BEARER uses [bearer], OAUTH uses [oauth]
 * (resolved lazily so the OAuth machinery is only built when a server needs it).
 */
class McpAuthRouter(
    private val bearer: McpAuthProvider,
    private val oauth: () -> McpAuthProvider,
) : McpAuthProvider {
    override suspend fun authorizationHeader(server: McpServer): String? = when (server.auth) {
        McpAuth.NONE -> null
        McpAuth.BEARER -> bearer.authorizationHeader(server)
        McpAuth.OAUTH -> oauth().authorizationHeader(server)
    }

    override suspend fun onUnauthorized(server: McpServer) = when (server.auth) {
        McpAuth.NONE -> Unit
        McpAuth.BEARER -> bearer.onUnauthorized(server)
        McpAuth.OAUTH -> oauth().onUnauthorized(server)
    }

    override fun onRejected(server: McpServer) {
        if (server.auth == McpAuth.OAUTH) oauth().onRejected(server)
    }

    override fun onAccepted(server: McpServer) {
        if (server.auth == McpAuth.OAUTH) oauth().onAccepted(server)
    }
}
