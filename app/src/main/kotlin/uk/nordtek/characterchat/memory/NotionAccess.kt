package uk.nordtek.characterchat.memory

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import uk.nordtek.characterchat.chat.ChatRepository
import uk.nordtek.characterchat.mcp.ToolHost
import uk.nordtek.characterchat.memory.backup.BackupWriter
import uk.nordtek.characterchat.memory.backup.McpBackupWriter
import uk.nordtek.characterchat.memory.backup.MemoryInfoStore
import java.time.Clock
import java.time.ZoneId

/**
 * Wires the Notion security policy (Task 15) and the app's writer (Task 16B) for one Notion MCP server.
 *
 * - [llmToolHost] is what ChatEngine must be given: every `<serverId>__…` call is audited by [policy].
 * - [writer] (for MemoryRecorder) sends page creation / appends through that same [llmToolHost]; only its
 *   app-initiated schema change and the schema / parent lookups use [rawHub] directly.
 * - [databaseId] is read on every call (the user can change or clear it): blank/unset denies every Notion call.
 *   Call [invalidateCaches] when it changes and on logout (B3).
 *
 * Open only so the app container's wiring tests can observe [invalidateCaches] and replace [backupWriter]; nothing else overrides it.
 */
open class NotionAccess(
    rawHub: ToolHost,
    serverId: String,
    private val databaseId: () -> String?,
    chats: ChatRepository,
    infoStore: DatabaseInfoStore,
    clock: Clock,
    zone: ZoneId = ZoneId.systemDefault(),
    /** The CURRENT backup database (null = none); read on every backup call. */
    private val backupDatabaseId: () -> String? = { null },
) {
    val parentResolver: FetchParentResolver = FetchParentResolver(rawHub, "${serverId}__")
    val infoProvider: NotionDatabaseInfoProvider =
        NotionDatabaseInfoProvider(rawHub, serverId, infoStore, clock = clock, currentDatabaseId = databaseId)

    val policy: NotionScopePolicy = NotionScopePolicy(
        databaseIdProvider = { databaseId() },
        parentOf = parentResolver::parentOf,
        dataSourceIds = { infoProvider.get(currentDb()).dataSourceIds.toSet() },
        isKnownInScope = { id -> isKnownInScope(chats, id) },
        deniedPropertyNames = { infoProvider.get(currentDb()).deniedForLlm },
    )

    val llmToolHost: ToolHost = PolicyToolHost(rawHub, policy, serverId)

    val writer: NotionWriter = McpNotionWriter(
        llmToolHost, rawHub, serverId, infoProvider, clock, zone = zone,
        currentDatabaseId = databaseId, pageDatabaseOf = { chats.notionDatabaseOf(it) },
    )

    /** The backup database's schema cache (in memory only; never persisted). */
    val backupInfoProvider: NotionDatabaseInfoProvider =
        NotionDatabaseInfoProvider(rawHub, serverId, MemoryInfoStore(), clock = clock, currentDatabaseId = backupDatabaseId)

    /** Backup writes use the raw hub on purpose (no LLM policy); McpBackupWriter enforces its own scope. */
    open val backupWriter: BackupWriter by lazy {
        McpBackupWriter(
            rawHub, serverId, parentResolver, backupInfoProvider, memoryInfo = infoProvider,
            backupDatabaseId = backupDatabaseId, memoryDatabaseId = databaseId, zone = zone,
        )
    }

    /**
     * C1: true when the memory database [memoryId] and the backup database [backupId] share the database id or any
     * data-source id (in either role; a data-source id is accepted where a database id is expected). Fetches both
     * (cached info is used per the providers' rules) and fails closed: throws [NotionWriteException] when either
     * cannot be determined, or when an id is not a Notion id.
     */
    open suspend fun databasesOverlap(memoryId: String, backupId: String): Boolean {
        val m = NotionIds.normalize(memoryId) ?: throw NotionWriteException(NotionWriteException.Kind.PERMANENT, "データベースIDが正しくありません")
        val b = NotionIds.normalize(backupId) ?: throw NotionWriteException(NotionWriteException.Kind.PERMANENT, "データベースIDが正しくありません")
        if (m == b) return true
        return McpBackupWriter.sharesIds(infoProvider.get(m), backupInfoProvider.get(b))
    }

    /**
     * [databasesOverlap] from in-memory cached info only (either provider), never the network: a best-effort guard
     * for synchronous callers. It cannot fail closed (unknown = only the ids themselves are compared), so
     * [McpBackupWriter]'s own check stays the gate.
     */
    open fun databasesOverlapCached(memoryId: String, backupId: String): Boolean {
        val m = NotionIds.normalize(memoryId) ?: memoryId.trim()
        val b = NotionIds.normalize(backupId) ?: backupId.trim()
        if (m == b) return true
        fun known(id: String) = infoProvider.peek(id) ?: backupInfoProvider.peek(id) ?: DatabaseInfo(id, emptyList(), "", emptyMap())
        return McpBackupWriter.sharesIds(known(m), known(b))
    }

    /**
     * Fast path for pages the app created: known only when recorded as created in the CURRENT database (read once
     * here), and not when its parent now resolves OUTSIDE that database (page moved away). An unresolvable parent
     * keeps the fast path (fetch flakiness must not block the app's own appends).
     */
    private suspend fun isKnownInScope(chats: ChatRepository, id: String): Boolean {
        val db = databaseId()?.let { NotionIds.normalize(it) } ?: return false
        if (!chats.hasNotionPageIn(id, db)) return false
        val parent = parentResolver.parentOf(id) ?: return true
        if (parent == db) return true
        return parent in infoProvider.get(db).dataSourceIds
    }

    /** B3: forget resolved parents and the in-memory schema (database changed, logout). */
    open fun invalidateCaches() {
        parentResolver.clear()
        infoProvider.invalidate()
    }

    private fun currentDb(): String =
        databaseId()?.takeIf { it.isNotBlank() } ?: throw IllegalStateException("database not configured")

    companion object {
        private const val HOST = "mcp.notion.com"

        /** True only for `https://mcp.notion.com[:443]/…` (exact host, case-insensitive, no userinfo). Task 18 (B2). */
        fun isNotionMcpUrl(url: String): Boolean {
            val s = url.trim()
            if (s.isEmpty() || s.any { it == '\\' || it.isWhitespace() || it.isISOControl() }) return false
            if (!s.startsWith("https://", ignoreCase = true)) return false
            val authority = s.substring("https://".length).takeWhile { it != '/' && it != '?' && it != '#' }
            if ('@' in authority) return false
            val u = s.toHttpUrlOrNull() ?: return false
            return u.scheme == "https" && u.host == HOST && u.port == 443 && u.username.isEmpty() && u.password.isEmpty()
        }
    }
}
