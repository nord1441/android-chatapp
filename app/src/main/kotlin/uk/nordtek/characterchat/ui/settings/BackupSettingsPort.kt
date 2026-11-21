package uk.nordtek.characterchat.ui.settings

import kotlinx.coroutines.flow.Flow

/** What the backup settings view model needs from the app (implemented by AppContainer; faked in tests). */
interface BackupSettingsPort {
    val enabled: Flow<Boolean>
    val databaseId: Flow<String?>

    /** The memory database id (a backup must never go into it). */
    val memoryDatabaseId: Flow<String?>
    val pendingCount: Flow<Int>
    val failedCount: Flow<Int>

    /**
     * True when [databaseId] (a candidate backup database) and the memory database [memoryDatabaseId] share a database
     * or data-source id (C1). Throws (e.g. [uk.nordtek.characterchat.memory.NotionWriteException]) when that cannot
     * be determined: the caller then saves nothing.
     */
    suspend fun sharesDataWithMemory(databaseId: String, memoryDatabaseId: String): Boolean

    /** Stores the (already normalized) backup database id, or clears it. */
    suspend fun setDatabaseId(id: String?)

    /** Makes sure the database has the backup columns. Throws [uk.nordtek.characterchat.memory.NotionWriteException]. */
    suspend fun ensureDatabaseProperties(databaseId: String)

    /** Turning on sets notBefore to 0 ([includePast]) or to now and wakes the sync; turning off only switches it off. */
    suspend fun setEnabled(on: Boolean, includePast: Boolean)

    /** Re-queues failed sessions and wakes the sync; returns how many. */
    suspend fun retryFailed(): Int
}
