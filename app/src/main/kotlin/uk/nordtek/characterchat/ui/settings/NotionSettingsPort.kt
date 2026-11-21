package uk.nordtek.characterchat.ui.settings

import android.net.Uri
import kotlinx.coroutines.flow.Flow
import uk.nordtek.characterchat.mcp.McpServer

/**
 * What the Notion settings view model needs from the app (implemented by AppContainer; faked in tests).
 * Server changes and logins only go through the container operations that keep Notion caches in sync.
 */
interface NotionSettingsPort {
    val servers: Flow<List<McpServer>>
    val databaseId: Flow<String?>

    /** The chat-backup database id (the memory database must differ from it). */
    val backupDatabaseId: Flow<String?>
    val pendingCount: Flow<Int>
    val failedCount: Flow<Int>

    /** Saves [server] (no bearer token). */
    suspend fun saveServer(server: McpServer)

    /** Starts the OAuth login and returns the URL for a Custom Tab. Throws McpOAuthException (sanitized message). */
    suspend fun beginLogin(server: McpServer): Uri
    suspend fun isLoggedIn(server: McpServer): Boolean
    suspend fun logout(serverId: String)

    /**
     * True when [databaseId] (a candidate memory database) and the backup database [backupDatabaseId] share a database
     * or data-source id (C1). Throws (e.g. [uk.nordtek.characterchat.memory.NotionWriteException]) when that cannot
     * be determined: the caller then saves nothing.
     */
    suspend fun sharesDataWithBackup(databaseId: String, backupDatabaseId: String): Boolean

    /** Stores the (already normalized) database id, or clears it; returns once the app uses the new id. */
    suspend fun setDatabaseId(id: String?)

    /** Makes sure the database has the app's columns. Throws [uk.nordtek.characterchat.memory.NotionWriteException]. */
    suspend fun ensureDatabaseProperties(databaseId: String)

    /**
     * The database status derivable WITHOUT network: the last discovery failure kind, else READY when the cached
     * schema has all of the app's columns; null when unknown. Never throws.
     */
    suspend fun cachedDatabaseStatus(databaseId: String): DbStatus?

    /** Re-queues failed records and wakes the background flush; returns how many were re-queued. */
    suspend fun retryFailed(): Int
}
