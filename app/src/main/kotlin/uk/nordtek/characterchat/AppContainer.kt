package uk.nordtek.characterchat

import android.content.Context
import android.net.Uri
import uk.nordtek.characterchat.mcp.McpAuth
import uk.nordtek.characterchat.avatar.AvatarSnapshot
import uk.nordtek.characterchat.card.CardDocuments
import uk.nordtek.characterchat.card.CardExporter
import uk.nordtek.characterchat.card.CardImporter
import uk.nordtek.characterchat.card.CardService
import uk.nordtek.characterchat.card.SnapshotCardPicture
import java.io.IOException
import android.util.Log
import androidx.room.Room
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import uk.nordtek.characterchat.avatar.PmxMorphNames
import uk.nordtek.characterchat.background.BackgroundManager
import uk.nordtek.characterchat.character.AssetImportException
import uk.nordtek.characterchat.character.AssetSweepGate
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.character.CharacterAssets
import uk.nordtek.characterchat.character.CharacterRepository
import uk.nordtek.characterchat.data.BackgroundSetting
import uk.nordtek.characterchat.importer.AssetImporter
import uk.nordtek.characterchat.importer.FileNode
import uk.nordtek.characterchat.ui.settings.BackgroundSettingsPort
import uk.nordtek.characterchat.ui.settings.CharacterEditorPort
import uk.nordtek.characterchat.ui.settings.CharacterListPort
import uk.nordtek.characterchat.ui.settings.LicensesPort
import java.io.File
import uk.nordtek.characterchat.chat.AttachmentFiles
import uk.nordtek.characterchat.chat.ChatRepository
import uk.nordtek.characterchat.chat.DirAttachmentFiles
import uk.nordtek.characterchat.chat.ChatEngine
import uk.nordtek.characterchat.chat.PhotoImporter
import uk.nordtek.characterchat.chat.ProactiveHolder
import uk.nordtek.characterchat.chat.ProactiveScheduler
import uk.nordtek.characterchat.chat.ProactiveTalker
import uk.nordtek.characterchat.chat.ReplyNotifier
import uk.nordtek.characterchat.chat.WorkManagerProactiveScheduler
import uk.nordtek.characterchat.ui.ChatTurnSource
import uk.nordtek.characterchat.data.AppDatabase
import uk.nordtek.characterchat.data.KeystoreSecretStore
import uk.nordtek.characterchat.data.LlmSelection
import uk.nordtek.characterchat.data.PendingOpDao
import uk.nordtek.characterchat.data.SecretStore
import uk.nordtek.characterchat.data.SettingsStore
import uk.nordtek.characterchat.llm.LlmKeyStore
import uk.nordtek.characterchat.llm.LlmSettingsService
import uk.nordtek.characterchat.llm.ProviderRegistry
import uk.nordtek.characterchat.mcp.BearerAuthProvider
import uk.nordtek.characterchat.mcp.McpAuthProvider
import uk.nordtek.characterchat.mcp.McpAuthRouter
import uk.nordtek.characterchat.mcp.McpClient
import uk.nordtek.characterchat.mcp.McpHub
import uk.nordtek.characterchat.mcp.McpOAuth
import uk.nordtek.characterchat.mcp.McpOAuthException
import uk.nordtek.characterchat.mcp.McpServer
import uk.nordtek.characterchat.mcp.McpToolInfo
import uk.nordtek.characterchat.mcp.McpToolListing
import uk.nordtek.characterchat.mcp.McpUnauthorizedException
import uk.nordtek.characterchat.mcp.McpServerRepository
import uk.nordtek.characterchat.mcp.SaveResult
import uk.nordtek.characterchat.mcp.TokenStore
import uk.nordtek.characterchat.mcp.ToolHost
import uk.nordtek.characterchat.memory.DatabaseInfoStore
import uk.nordtek.characterchat.memory.McpNotionWriter
import uk.nordtek.characterchat.memory.NotionDatabaseInfoProvider
import uk.nordtek.characterchat.ui.settings.DbStatus
import uk.nordtek.characterchat.memory.FlushResult
import uk.nordtek.characterchat.memory.FlushScheduler
import uk.nordtek.characterchat.memory.MemoryFlushHolder
import uk.nordtek.characterchat.memory.MemoryRecorder
import uk.nordtek.characterchat.memory.NotionAccess
import uk.nordtek.characterchat.memory.NotionRoutedToolHost
import uk.nordtek.characterchat.memory.NotionServers
import uk.nordtek.characterchat.memory.NotionWriteException
import uk.nordtek.characterchat.memory.NotionWriter
import uk.nordtek.characterchat.memory.SettingsDatabaseInfoStore
import uk.nordtek.characterchat.memory.Summarizer
import uk.nordtek.characterchat.memory.SwitchingToolHost
import uk.nordtek.characterchat.memory.WorkManagerFlushScheduler
import uk.nordtek.characterchat.memory.NotionIds
import uk.nordtek.characterchat.memory.backup.BackupCatchUp
import uk.nordtek.characterchat.memory.backup.BackupConfig
import uk.nordtek.characterchat.memory.backup.BackupFlushHolder
import uk.nordtek.characterchat.memory.backup.BackupListPage
import uk.nordtek.characterchat.memory.backup.BackupRestorer
import uk.nordtek.characterchat.memory.backup.RestoreCandidate
import uk.nordtek.characterchat.memory.backup.RestoreResult
import uk.nordtek.characterchat.memory.backup.BackupPoller
import uk.nordtek.characterchat.memory.backup.BackupSync
import uk.nordtek.characterchat.memory.backup.PullScheduler
import uk.nordtek.characterchat.memory.backup.WorkManagerPullScheduler
import uk.nordtek.characterchat.chat.TurnRegistry
import uk.nordtek.characterchat.memory.backup.BackupWriter
import uk.nordtek.characterchat.memory.backup.WorkManagerBackupScheduler
import uk.nordtek.characterchat.ui.ChatDeps
import uk.nordtek.characterchat.ui.TurnRecorder
import uk.nordtek.characterchat.ui.settings.McpSettingsPort
import uk.nordtek.characterchat.ui.settings.BackupRestorePort
import uk.nordtek.characterchat.ui.settings.BackupSettingsPort
import uk.nordtek.characterchat.ui.settings.NotionSettingsPort
import java.time.Clock
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class AppDispatchers(
    val main: CoroutineDispatcher = Dispatchers.Main,
    val io: CoroutineDispatcher = Dispatchers.IO,
    val default: CoroutineDispatcher = Dispatchers.Default,
)

/** Builds the [NotionAccess] for one Notion server (a seam for wiring tests). */
fun interface NotionAccessFactory {
    fun create(
        rawHub: ToolHost, serverId: String, databaseId: () -> String?, backupDatabaseId: () -> String?,
        chats: ChatRepository, infoStore: DatabaseInfoStore, clock: Clock,
    ): NotionAccess
}

/**
 * Manual dependency container (one per process, owned by [CharacterChatApp]). Construction is cheap and does no I/O;
 * heavy members are lazy and [start] launches the background work.
 *
 * Security wiring (B2): the only [ToolHost] given to the chat is [llmToolHost]. It resolves the current server list on
 * every call: the single Notion server ([NotionServers.chooseNotionServer]) is reachable only through
 * [NotionAccess.llmToolHost] (policy-wrapped, own hub that contains only that server), every other Notion-like server
 * is excluded, and the remaining servers go through a hub that by construction never contains a Notion-like server.
 */
class AppContainer(
    context: Context,
    secretStoreFactory: (Context) -> SecretStore = { KeystoreSecretStore(it) },
    val dispatchers: AppDispatchers = AppDispatchers(),
    val clock: Clock = Clock.systemUTC(),
    httpClient: OkHttpClient? = null,
    private val inMemoryDatabase: Boolean = false,
    settingsFactory: (Context) -> SettingsStore = { SettingsStore(it) },
    flushSchedulerFactory: (Context) -> FlushScheduler = { WorkManagerFlushScheduler(it) },
    backupSchedulerFactory: (Context) -> FlushScheduler = { WorkManagerBackupScheduler(it) },
    pullSchedulerFactory: (Context) -> PullScheduler = { WorkManagerPullScheduler(it) },
    proactiveSchedulerFactory: (Context) -> ProactiveScheduler = { WorkManagerProactiveScheduler(it) },
    /** True while the app is in the foreground (tests inject their own); default: the process lifecycle. */
    foregroundFlow: Flow<Boolean>? = null,
    mcpClientFactory: ((McpServer) -> McpClient)? = null,
    notionAccessFactory: NotionAccessFactory? = null,
    oauthCompleter: (suspend (Uri) -> String)? = null,
    private val dbIdRetryDelayMs: Long = DB_ID_RETRY_DELAY_MS,
) {
    private val appContext: Context = context.applicationContext ?: context

    /** Application-lifetime scope: work that must survive rotation and screen changes (memory recording, OAuth). */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + dispatchers.default)

    /** The one HTTP client for LLM and MCP. No interceptors of any kind: OkHttp logging does not mask API-key headers. */
    private val baseHttp: OkHttpClient = httpClient ?: OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT_S, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_S, TimeUnit.SECONDS)
        .writeTimeout(WRITE_TIMEOUT_S, TimeUnit.SECONDS)
        .build() // no callTimeout: streaming replies may legitimately take long

    /**
     * Client for MCP: never follows redirects (a redirect would re-send POST bodies and credentials to another place).
     * Derived from the shared base via newBuilder, so it still has no interceptors.
     */
    val http: OkHttpClient = noRedirects(baseHttp)

    /** Client for the LLM providers: no redirects (API-key headers), 180 s read timeout (reasoning models stay silent). */
    val llmHttp: OkHttpClient = noRedirects(baseHttp).newBuilder().readTimeout(LLM_READ_TIMEOUT_S, TimeUnit.SECONDS).build()

    val secrets: SecretStore by lazy { secretStoreFactory(appContext) }

    private val databaseLazy = lazy {
        if (inMemoryDatabase) Room.inMemoryDatabaseBuilder(appContext, AppDatabase::class.java).build()
        else AppDatabase.getInstance(appContext)
    }
    val database: AppDatabase by databaseLazy

    val settings: SettingsStore = settingsFactory(appContext)
    val characters: CharacterRepository by lazy { CharacterRepository(database.characterDao()) }
    /** Photo files of chat messages; shared by [chats] and the chat screen's photo importer. */
    val attachmentFiles: AttachmentFiles by lazy { DirAttachmentFiles(File(appContext.filesDir, "attachments")) }
    val chats: ChatRepository by lazy { ChatRepository(database.chatDao(), attachmentFiles) }
    val mcpServers: McpServerRepository by lazy { McpServerRepository(database.mcpServerDao(), secrets) }
    val pendingOps: PendingOpDao by lazy { database.pendingOpDao() }
    val registry: ProviderRegistry by lazy { ProviderRegistry(secrets, llmHttp) }
    val databaseInfoStore: DatabaseInfoStore by lazy { SettingsDatabaseInfoStore(settings) }
    /** Private: screens use [beginMcpLogin] / [completeOAuth] / [logoutMcp] / [isMcpLoggedIn], which keep Notion caches in sync. */
    private val oauth: McpOAuth by lazy { McpOAuth(baseHttp, TokenStore(secrets), clock) }
    val mcpAuth: McpAuthProvider by lazy { McpAuthRouter(BearerAuthProvider(secrets)) { oauth } }
    val flushScheduler: FlushScheduler by lazy { flushSchedulerFactory(appContext) }
    private val backupScheduler: FlushScheduler by lazy { backupSchedulerFactory(appContext) }
    private val pullScheduler: PullScheduler by lazy { pullSchedulerFactory(appContext) }
    private val proactiveScheduler: ProactiveScheduler by lazy { proactiveSchedulerFactory(appContext) }
    private val foreground: Flow<Boolean> by lazy {
        foregroundFlow ?: androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.currentStateFlow
            .map { it.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) }.distinctUntilChanged()
    }
    private var backupPoller: BackupPoller? = null

    private val clientFactory: (McpServer) -> McpClient = mcpClientFactory ?: { s -> McpClient(s, http, mcpAuth) }
    private val notionFactory: NotionAccessFactory = notionAccessFactory
        ?: NotionAccessFactory { raw, id, db, backupDb, chats, info, clk -> NotionAccess(raw, id, db, chats, info, clk, backupDatabaseId = backupDb) }
    private val completeAuthorization: suspend (Uri) -> String = oauthCompleter ?: { oauth.completeAuthorization(it) }

    // ---- live state (filled by start()) -------------------------------------------------------------------------

    private val servers: Flow<List<McpServer>> get() = mcpServers.observeAll()

    private val _llmSelection = MutableStateFlow<LlmSelection?>(null)
    /** Last persisted LLM selection (used by the summarizer). */
    val llmSelection: StateFlow<LlmSelection?> = _llmSelection.asStateFlow()

    private val _notionDatabaseId = MutableStateFlow<String?>(null)
    val notionDatabaseId: StateFlow<String?> = _notionDatabaseId.asStateFlow()

    private val _notionServerId = MutableStateFlow<String?>(null)
    /** Id of the single policy-wrapped Notion server, null when none is configured. */
    val notionServerId: StateFlow<String?> = _notionServerId.asStateFlow()

    private val _notionAccess = MutableStateFlow<NotionAccess?>(null)
    /** Access for the current Notion server (UI: schema status via [NotionAccess.infoProvider]). */
    val notionAccess: StateFlow<NotionAccess?> = _notionAccess.asStateFlow()

    // Fail-closed mirrors of the backup settings (R20 style): null / false until loaded and whenever the stream breaks.
    private val _backupEnabled = MutableStateFlow(false)
    private val _backupDatabaseId = MutableStateFlow<String?>(null)
    private val _backupNotBefore = MutableStateFlow(Long.MAX_VALUE) // closed: nothing is eligible until the real value is known
    private val backupEnabledLoaded = CompletableDeferred<Unit>()
    private val backupDatabaseIdLoaded = CompletableDeferred<Unit>()
    private val backupNotBeforeLoaded = CompletableDeferred<Unit>()
    private val _backupPullEnabled = MutableStateFlow(false) // closed until the real value is known
    private val backupPullEnabledLoaded = CompletableDeferred<Unit>()

    private val databaseIdLoaded = CompletableDeferred<Unit>()
    private val serversLoaded = CompletableDeferred<Unit>()
    private val started = AtomicBoolean(false)

    /** Start-up flush check (exposed for tests). */
    @Volatile internal var startupWork: Job? = null
        private set

    // ---- MCP / Notion wiring ------------------------------------------------------------------------------------

    /** Hub over the servers the LLM may reach without the Notion policy (never a Notion-like server). */
    private val othersHub: McpHub by lazy { McpHub(servers.map(NotionServers::unwrappedServers), clientFactory) }

    private class Route(val serverId: String, val access: NotionAccess)

    private val routeLock = Any()
    private var route: Route? = null

    /** Returns the access for [serverId] (rebuilt when the id changes; the replaced one's caches are dropped). */
    private fun routeFor(serverId: String?): Route? {
        val stale: NotionAccess?
        val result: Route?
        synchronized(routeLock) {
            val current = route
            if (current?.serverId == serverId) return current
            result = serverId?.let { Route(it, createAccess(it)) }
            stale = current?.access
            route = result
            _notionAccess.value = result?.access
        }
        stale?.invalidateCaches()
        return result
    }

    private fun createAccess(serverId: String): NotionAccess {
        // Its own hub containing only this server, and only while its URL is still the exact Notion MCP URL.
        val notionHub = McpHub(
            servers.map { list -> list.filter { it.id == serverId && NotionAccess.isNotionMcpUrl(it.url) } },
            clientFactory,
        )
        return notionFactory.create(notionHub, serverId, { _notionDatabaseId.value }, { backupConfig.databaseId() }, chats, databaseInfoStore, clock)
    }

    /** The current Notion access, resolved from the server list right now (null = no Notion server). */
    suspend fun currentNotionAccess(): NotionAccess? = currentRoute()?.access

    private suspend fun currentRoute(): Route? = routeFor(NotionServers.chooseNotionServer(servers.first())?.id)

    /** The ONLY tool host handed to the chat engine (see class doc). */
    val llmToolHost: ToolHost = SwitchingToolHost {
        val r = currentRoute()
        if (r == null) othersHub else NotionRoutedToolHost(r.serverId, r.access.llmToolHost, othersHub)
    }

    /** Notion database id for memory and the system prompt: null unless a Notion server is configured. */
    fun memoryDatabaseId(): String? {
        if (_notionServerId.value == null) return null
        return _notionDatabaseId.value?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** Resolves the current Notion writer at call time; no Notion server = TRANSIENT (ops stay queued). */
    val notionWriter: NotionWriter = object : NotionWriter {
        private suspend fun current(): NotionWriter {
            awaitLoaded()
            return currentNotionAccess()?.writer
                ?: throw NotionWriteException(NotionWriteException.Kind.TRANSIENT, "Notionが未接続です")
        }

        override suspend fun createSessionPage(
            databaseId: String, title: String, characterName: String, llmLabel: String, startedAt: Instant,
        ): String = current().createSessionPage(databaseId, title, characterName, llmLabel, startedAt)

        override suspend fun appendSummary(pageId: String, text: String, at: Instant) = current().appendSummary(pageId, text, at)

        override suspend fun ensureDatabaseProperties(databaseId: String) = current().ensureDatabaseProperties(databaseId)
    }

    val summarizer: Summarizer by lazy {
        Summarizer({ _llmSelection.value?.let { registry.client(it) } }, { _llmSelection.value?.model.orEmpty() })
    }

    val recorder: MemoryRecorder by lazy {
        MemoryRecorder(notionWriter, summarizer, chats, pendingOps, ::memoryDatabaseId, flushScheduler, clock)
    }

    /** Resolves the current backup writer at call time; no Notion server = TRANSIENT (the session stays pending). */
    val backupWriter: BackupWriter = object : BackupWriter {
        private suspend fun current(): BackupWriter {
            awaitLoaded()
            return currentNotionAccess()?.backupWriter
                ?: throw NotionWriteException(NotionWriteException.Kind.TRANSIENT, "Notionが未接続です")
        }

        override suspend fun createSessionPage(
            databaseId: String, title: String, characterName: String, llmLabel: String, startedAt: Instant, header: String,
        ): String = current().createSessionPage(databaseId, title, characterName, llmLabel, startedAt, header)

        override suspend fun appendTranscript(databaseId: String, pageId: String, markdown: String, messageCount: Int, at: Instant) =
            current().appendTranscript(databaseId, pageId, markdown, messageCount, at)

        override suspend fun listSessions(databaseId: String, cursor: String?): BackupListPage = current().listSessions(databaseId, cursor)

        override suspend fun readPage(databaseId: String, pageId: String): String = current().readPage(databaseId, pageId)

        override suspend fun ensureDatabaseProperties(databaseId: String) = current().ensureDatabaseProperties(databaseId)
    }

    /** Backup is on only with a Notion server, and never into the memory database (McpBackupWriter rejects that too). */
    val backupConfig: BackupConfig = object : BackupConfig {
        override fun enabled(): Boolean = _backupEnabled.value && _notionServerId.value != null

        override fun databaseId(): String? {
            val id = _backupDatabaseId.value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val memory = _notionDatabaseId.value?.trim()?.takeIf { it.isNotEmpty() }
            if (memory != null && (NotionIds.normalize(memory) ?: memory) == (NotionIds.normalize(id) ?: id)) return null
            // C1, best effort from cached info (no network here); McpBackupWriter's own check fails closed
            if (memory != null && _notionAccess.value?.databasesOverlapCached(memory, id) == true) return null
            return id
        }

        override fun notBefore(): Long = _backupNotBefore.value

        override fun pullEnabled(): Boolean = _backupPullEnabled.value
    }

    /** Which conversations have a reply on the way; shared with the chat screen so the catch-up leaves them alone. */
    val turnRegistry = TurnRegistry()

    val backupCatchUp: BackupCatchUp by lazy {
        BackupCatchUp(backupWriter, chats, database.backupStateDao(), characters, turnRegistry::isBusy, clock = clock)
    }

    val backup: BackupSync by lazy {
        BackupSync(chats, database.backupStateDao(), backupWriter, { characters.get(it)?.displayName }, backupConfig, backupScheduler, clock, catchUp = backupCatchUp)
    }

    // ---- settings support (Task 19A) ----------------------------------------------------------------------------

    val llmKeys: LlmKeyStore by lazy { LlmKeyStore(secrets) }
    val llmSettings: LlmSettingsService by lazy { LlmSettingsService(llmKeys, settings, { registry.client(it) }, dispatchers.io) }

    /** LLMs the chat's switcher offers: per provider with a key, its last selected model. */
    val llmChoices: Flow<List<LlmSelection>> get() = llmSettings.choices

    /** Pending / failed Notion records (settings screen). */
    val notionPendingCount: Flow<Int> get() = recorder.pendingCount()
    val notionFailedCount: Flow<Int> get() = recorder.failedOps().map { it.size }

    /** The MCP server list as a stream (screens read it; changes go through [saveMcpServer] / [deleteMcpServer]). */
    fun observeMcpServers(): Flow<List<McpServer>> = servers

    /**
     * Re-queues every FAILED Notion record and wakes the background flush (also when nothing failed: it picks up
     * stuck PENDING ones). Returns how many records were re-queued.
     */
    suspend fun retryFailedNotionRecords(): Int {
        val n = withContext(dispatchers.io) { recorder.retryFailed() }
        try {
            flushScheduler.schedule()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "flush scheduling failed: ${e.javaClass.simpleName}")
        }
        return n
    }

    /**
     * Persists the dedicated database id (null clears it) and returns once the container itself uses it, i.e. its
     * policy allows the new database and the caches were dropped (the id collector does that, B3). Best effort: gives
     * up waiting after [DB_ID_PROPAGATION_TIMEOUT_MS].
     */
    suspend fun setNotionDatabase(id: String?) {
        settings.setNotionDatabaseId(id)
        withTimeoutOrNull(DB_ID_PROPAGATION_TIMEOUT_MS) { notionDatabaseId.first { it == id } }
    }

    /** C1 overlap check through the current Notion access; fails closed (TRANSIENT) without a Notion server. */
    private suspend fun databasesOverlap(memoryId: String, backupId: String): Boolean {
        val access = currentNotionAccess() ?: throw NotionWriteException(NotionWriteException.Kind.TRANSIENT, "Notionが未接続です")
        return access.databasesOverlap(memoryId, backupId)
    }

    /** The Notion settings screen's view of the app. */
    fun notionSettingsPort(): NotionSettingsPort = object : NotionSettingsPort {
        override val servers: Flow<List<McpServer>> get() = observeMcpServers()
        override val databaseId: Flow<String?> get() = settings.notionDatabaseId
        override val pendingCount: Flow<Int> get() = notionPendingCount
        override val failedCount: Flow<Int> get() = notionFailedCount
        override val backupDatabaseId: Flow<String?> get() = settings.backupDatabaseId
        override suspend fun saveServer(server: McpServer) { saveMcpServer(server, null) }
        override suspend fun beginLogin(server: McpServer): Uri = beginMcpLogin(server)
        override suspend fun isLoggedIn(server: McpServer): Boolean = isMcpLoggedIn(server)
        override suspend fun logout(serverId: String) = logoutMcp(serverId)
        override suspend fun sharesDataWithBackup(databaseId: String, backupDatabaseId: String): Boolean =
            databasesOverlap(memoryId = databaseId, backupId = backupDatabaseId)
        override suspend fun setDatabaseId(id: String?) = setNotionDatabase(id)
        override suspend fun ensureDatabaseProperties(databaseId: String) = notionWriter.ensureDatabaseProperties(databaseId)
        override suspend fun cachedDatabaseStatus(databaseId: String): DbStatus? {
            val provider = notionAccess.value?.infoProvider ?: return null
            return when (provider.lastFailure(databaseId)) {
                NotionDatabaseInfoProvider.Failure.UNREADABLE -> DbStatus.UNREADABLE
                NotionDatabaseInfoProvider.Failure.PERMANENT -> DbStatus.PERMANENT
                NotionDatabaseInfoProvider.Failure.TRANSIENT -> DbStatus.TRANSIENT
                null -> provider.cached(databaseId)
                    ?.takeIf { McpNotionWriter.hasRequiredColumns(it) }?.let { DbStatus.READY }
            }
        }
        override suspend fun retryFailed(): Int = retryFailedNotionRecords()
    }

    /** The backup settings screen's view of the app. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun backupSettingsPort(): BackupSettingsPort = object : BackupSettingsPort {
        override val enabled: Flow<Boolean> get() = settings.backupEnabled
        override val databaseId: Flow<String?> get() = settings.backupDatabaseId
        override val memoryDatabaseId: Flow<String?> get() = notionSettingsPort().databaseId
        override val pendingCount: Flow<Int> get() = combine(settings.backupNotBefore, settings.backupDatabaseId) { notBefore, db ->
            // the same key BackupSync compares with ('' = no backup database)
            notBefore to (db?.trim()?.takeIf { it.isNotEmpty() }?.let { NotionIds.normalize(it) ?: it } ?: "")
        }.distinctUntilChanged().flatMapLatest { (notBefore, db) -> database.backupStateDao().observePendingCount(notBefore, db) }
        override val failedCount: Flow<Int> get() = database.backupStateDao().observeFailedCount()
        override val pullEnabled: Flow<Boolean> get() = settings.backupPullEnabled
        override val pullStatus: Flow<uk.nordtek.characterchat.memory.backup.PullStatus> get() = backupCatchUp.status
        override suspend fun setPullEnabled(on: Boolean) = settings.setBackupPullEnabled(on)
        override suspend fun sharesDataWithMemory(databaseId: String, memoryDatabaseId: String): Boolean =
            databasesOverlap(memoryId = memoryDatabaseId, backupId = databaseId)
        override suspend fun setDatabaseId(id: String?) = settings.setBackupDatabaseId(id)
        override suspend fun ensureDatabaseProperties(databaseId: String) = backupWriter.ensureDatabaseProperties(databaseId)
        override suspend fun setEnabled(on: Boolean, includePast: Boolean) {
            if (on) {
                settings.setBackupNotBefore(if (includePast) 0L else clock.millis())
                settings.setBackupEnabled(true)
                backup.requestSync()
            } else {
                settings.setBackupEnabled(false)
            }
        }
        override suspend fun retryFailed(): Int = backup.retryFailed().also { backup.requestSync() }
    }

    /** The restore screen's view of the app; fails closed (listing throws PERMANENT) while no backup database is configured. */
    fun backupRestorePort(): BackupRestorePort {
        val restorer = BackupRestorer(
            writer = backupWriter, chats = chats, characters = characters,
            databaseId = { backupConfig.databaseId() }, onImported = backup::requestSync, clock = clock,
        )
        return object : BackupRestorePort {
            override val characters: Flow<List<uk.nordtek.characterchat.character.Character>> get() = this@AppContainer.characters.observeAll()
            override suspend fun list(cursor: String?): Pair<List<RestoreCandidate>, String?> = restorer.list(cursor)
            override suspend fun restore(candidate: RestoreCandidate, characterId: Long?): RestoreResult = restorer.restore(candidate, characterId)
        }
    }

    /** Dependencies for the chat screen's view model. */
    /** Lets the character speak first from the background; see [ProactiveTalker]. */
    private val proactiveTalker: ProactiveTalker by lazy {
        ProactiveTalker(
            settings, chats, characters, turnRegistry,
            engine = { sel ->
                registry.client(sel)?.let { client -> ChatTurnSource(ChatEngine({ client }, llmToolHost, ChatDeps.HISTORY_TURNS, ::memoryDatabaseId)::send) }
            },
            appInForeground = { foreground.first() },
            notify = ReplyNotifier(appContext)::replyArrived,
            notificationsEnabled = { androidx.core.app.NotificationManagerCompat.from(appContext).areNotificationsEnabled() },
            clock = clock,
        )
    }

    fun chatDeps(): ChatDeps = ChatDeps(
        characters = characters,
        chats = chats,
        settings = settings,
        clientFor = { registry.client(it) },
        tools = llmToolHost,
        notionDatabaseId = ::memoryDatabaseId,
        recorder = TurnRecorder { s, name, label, user, reply, now ->
            // The backup is state based and has its own job: it neither waits for nor is affected by the memory summarizer.
            appScope.launch {
                try {
                    if (backup.syncAll() == FlushResult.RETRY) backup.requestSync() // the worker resends when online
                } catch (e: CancellationException) {
                    if (!currentCoroutineContext().isActive) throw e
                } catch (_: Throwable) {
                    // best effort: the worker / the next turn retries
                }
            }
            recorder.onTurnComplete(s, name, label, user, reply, now)
        },
        appScope = appScope,
        photos = PhotoImporter(appContext.contentResolver, attachmentFiles),
        ioDispatcher = dispatchers.io,
        turns = turnRegistry,
    )

    // ---- lifecycle ----------------------------------------------------------------------------------------------

    /**
     * Called once from Application.onCreate. Installs the background flush runner synchronously (before WorkManager
     * can run a worker for this process), then loads settings / servers and schedules a flush when ops are pending
     * (the KEEP policy could otherwise strand an op queued while the previous worker was finishing).
     */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        MemoryFlushHolder.runner = { awaitLoaded(); recorder.flush() }
        BackupFlushHolder.runner = { awaitLoaded(); awaitBackupLoaded(); backup.syncAll() }
        ProactiveHolder.runner = { awaitLoaded(); proactiveTalker.run() }
        appScope.launch { quietly { settings.proactiveEnabled.collect { on -> if (on) proactiveScheduler.enable() else proactiveScheduler.disable() } } }
        appScope.launch {
            quietly { settings.llmSelection.collect { _llmSelection.value = it } }
        }
        appScope.launch { collectDatabaseId() }
        appScope.launch {
            collectFailClosed(settings.backupEnabled, backupEnabledLoaded, { _backupEnabled.value = false }) { on ->
                val was = _backupEnabled.value
                _backupEnabled.value = on
                if (on && !was) backup.requestSync() // app start with backup on, or just switched on
            }
        }
        appScope.launch { collectFailClosed(settings.backupDatabaseId, backupDatabaseIdLoaded, { _backupDatabaseId.value = null }) { _backupDatabaseId.value = it } }
        appScope.launch { collectFailClosed(settings.backupNotBefore, backupNotBeforeLoaded, { _backupNotBefore.value = Long.MAX_VALUE }) { _backupNotBefore.value = it } }
        appScope.launch { collectFailClosed(settings.backupPullEnabled, backupPullEnabledLoaded, { _backupPullEnabled.value = false }) { _backupPullEnabled.value = it } }
        // Catching up with the other devices: while the app is in front about every 20 s, in the background every ~15 min.
        // Both need the backup on, a Notion server and the auto-import switch on; every mirror is fail closed.
        val pullActive = combine(_backupEnabled, _backupPullEnabled, _notionServerId) { on, pull, server -> on && pull && server != null }
            .distinctUntilChanged()
        backupPoller = BackupPoller(appScope, foreground, pullActive, { awaitLoaded(); awaitBackupLoaded(); backup.syncAll() })
        appScope.launch {
            awaitLoaded(); awaitBackupLoaded() // never touch the periodic work on a guess made before the settings are known
            pullActive.collect { on -> quietly { if (on) pullScheduler.enable() else pullScheduler.disable() } }
        }
        appScope.launch {
            try { quietly {
                servers.map { NotionServers.chooseNotionServer(it)?.id }.distinctUntilChanged().collect { id ->
                    routeFor(id)
                    _notionServerId.value = id
                    serversLoaded.complete(Unit)
                }
            } } finally { serversLoaded.complete(Unit) }
        }
        appScope.launch { quietly { characterAssets.sweepOrphans(); backgroundManager.sweepOrphans() } }
        val startedAt = clock.instant()
        appScope.launch(dispatchers.io) { quietly { chats.sweepOrphanAttachments(olderThan = startedAt) } }
        startupWork = appScope.launch(dispatchers.io) {
            quietly {
                awaitLoaded()
                if (pendingOps.countPending() > 0) flushScheduler.schedule()
            }
        }
    }

    /**
     * R20: fails closed. Whenever the settings stream fails or ends, the in-memory id becomes null (a stale id would
     * keep the old database allowed) and the stream is resubscribed at most [DB_ID_MAX_RETRIES] times.
     */
    private suspend fun collectDatabaseId() {
        var attempt = 0
        while (true) {
            try {
                settings.notionDatabaseId.collect { id ->
                    val previous = _notionDatabaseId.value
                    _notionDatabaseId.value = id
                    databaseIdLoaded.complete(Unit)
                    if (previous != id) currentAccessOrNull()?.invalidateCaches() // B3
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "database id stream failed: ${e.javaClass.simpleName}")
            }
            if (_notionDatabaseId.value != null) {
                _notionDatabaseId.value = null
                currentAccessOrNull()?.invalidateCaches()
            }
            databaseIdLoaded.complete(Unit) // a failed load must not block writers forever
            if (++attempt > DB_ID_MAX_RETRIES) return
            delay(dbIdRetryDelayMs * attempt)
        }
    }

    /** R20 for the backup settings: like [collectDatabaseId], a failed or ended stream resets the mirror via [reset]. */
    private suspend fun <T> collectFailClosed(flow: Flow<T>, loaded: CompletableDeferred<Unit>, reset: () -> Unit, apply: (T) -> Unit) {
        var attempt = 0
        while (true) {
            try {
                flow.collect { apply(it); loaded.complete(Unit) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "backup settings stream failed: ${e.javaClass.simpleName}")
            }
            reset()
            loaded.complete(Unit) // a failed load must not block the worker forever
            if (++attempt > DB_ID_MAX_RETRIES) return
            delay(dbIdRetryDelayMs * attempt)
        }
    }

    private suspend fun awaitBackupLoaded() {
        backupEnabledLoaded.await()
        backupDatabaseIdLoaded.await()
        backupNotBeforeLoaded.await()
        backupPullEnabledLoaded.await()
    }

    private suspend fun awaitLoaded() {
        databaseIdLoaded.await()
        serversLoaded.await()
    }

    private fun currentAccessOrNull(): NotionAccess? = synchronized(routeLock) { route?.access }

    /** B3: call after OAuth login/logout of the Notion server. */
    fun onNotionAuthChanged() {
        currentAccessOrNull()?.invalidateCaches()
    }

    /**
     * Completes an OAuth redirect in [appScope] (survives the Activity being recreated mid-exchange). The result is a
     * fixed user-facing message; nothing from the exception is shown except [McpOAuthException]'s sanitized text.
     */
    fun completeOAuth(redirect: Uri): Deferred<String> = appScope.async {
        try {
            completeAuthorization(redirect)
            onNotionAuthChanged()
            "ログインしました"
        } catch (e: CancellationException) {
            throw e
        } catch (e: McpOAuthException) {
            e.message ?: LOGIN_FAILED
        } catch (e: Exception) {
            Log.w(TAG, "OAuth completion failed: ${e.javaClass.simpleName}")
            LOGIN_FAILED
        }
    }

    /** Starts an OAuth login: returns the authorization URL to open in a Custom Tab. Throws [McpOAuthException]. */
    suspend fun beginMcpLogin(server: McpServer): Uri = oauth.beginAuthorization(server)

    /** Logged in for the server's current URL origin. */
    suspend fun isMcpLoggedIn(server: McpServer): Boolean = !oauth.needsLogin(server)

    /** True while Notion is in use (memory or backup set up) but the user has to log in again. */
    val notionLoginRequired: Flow<Boolean> by lazy {
        combine(observeMcpServers(), oauth.changes, settings.notionDatabaseId, settings.backupEnabled) { list, _, db, backup ->
            val server = NotionServers.chooseNotionServer(list)
            server != null && server.auth == McpAuth.OAUTH && (!db.isNullOrBlank() || backup) && oauth.needsLogin(server)
        }.distinctUntilChanged()
    }

    /** Logs out of an OAuth MCP server and drops Notion caches. */
    suspend fun logoutMcp(serverId: String) {
        oauth.logout(serverId)
        onNotionAuthChanged()
    }

    /**
     * Saves an MCP server (see [McpServerRepository.save]): credentials are cleared when its origin or auth type
     * changes ([SaveResult.credentialsCleared] = tell the user to log in again), and Notion caches are dropped then.
     */
    suspend fun saveMcpServer(server: McpServer, bearerToken: String?): SaveResult {
        val result = withContext(dispatchers.io) { mcpServers.save(server, bearerToken) }
        if (result.credentialsCleared) onNotionAuthChanged()
        return result
    }

    /** Deletes an MCP server and all of its credentials. */
    suspend fun deleteMcpServer(serverId: String) {
        withContext(dispatchers.io) { mcpServers.delete(serverId) }
        onNotionAuthChanged()
    }

    // ---- MCP settings screen --------------------------------------------------------------------------------------

    /** Whether the LLM can never reach [server] (Notion-like URL that is not the exact Notion MCP URL); same rule as routing. */
    fun isExcludedFromLlm(server: McpServer): Boolean = NotionServers.isExcludedFromLlm(server)

    /** A bearer token is stored for [server] and bound to its current origin. Never returns the token. */
    suspend fun hasMcpBearerToken(server: McpServer): Boolean = withContext(dispatchers.io) { mcpServers.hasBearerToken(server) }

    /** Enables / disables a whole server. The routing flows pick the change up; Notion caches follow the route. */
    suspend fun setMcpServerEnabled(serverId: String, enabled: Boolean) {
        mcpServers.setEnabled(serverId, enabled)
    }

    /** Enables / disables one tool of a (non-Notion) server for the LLM. */
    suspend fun setMcpToolEnabled(serverId: String, toolName: String, enabled: Boolean) {
        val server = servers.first().firstOrNull { it.id == serverId } ?: return
        if (NotionAccess.isNotionMcpUrl(server.url)) return // the Notion tool set is fixed by the policy
        mcpServers.setToolEnabled(serverId, toolName, enabled)
    }

    /**
     * Lists the tools [server] offers, through the same [McpClient] path as the hub. Fail-soft: never throws (except
     * cancellation) and never carries exception text. The Notion server is not contacted: its 4 tools are fixed.
     */
    suspend fun listMcpTools(server: McpServer): McpToolListing {
        if (NotionAccess.isNotionMcpUrl(server.url)) return McpToolListing.Fixed(NotionRoutedToolHost.CHAT_NOTION_TOOL_NAMES.sorted())
        return try {
            val tools = withTimeoutOrNull(TOOL_LIST_TIMEOUT_MS) { clientFactory(server).listToolsOrThrow() }
                ?: return McpToolListing.Failed(McpToolListing.Kind.TIMEOUT)
            McpToolListing.Loaded(tools.map { McpToolInfo(it.name, it.description) })
        } catch (e: CancellationException) {
            throw e
        } catch (e: McpUnauthorizedException) {
            McpToolListing.Failed(McpToolListing.Kind.UNAUTHORIZED)
        } catch (e: Exception) {
            Log.w(TAG, "tool listing failed: ${e.javaClass.simpleName}")
            McpToolListing.Failed(McpToolListing.Kind.FAILED)
        }
    }

    /** The MCP settings screen's view of the app. */
    fun mcpSettingsPort(): McpSettingsPort = object : McpSettingsPort {
        override val servers: Flow<List<McpServer>> get() = observeMcpServers()
        override suspend fun save(server: McpServer, bearerToken: String?): SaveResult = saveMcpServer(server, bearerToken)
        override suspend fun delete(serverId: String) = deleteMcpServer(serverId)
        override suspend fun setEnabled(serverId: String, enabled: Boolean) = setMcpServerEnabled(serverId, enabled)
        override suspend fun setToolEnabled(serverId: String, toolName: String, enabled: Boolean) =
            setMcpToolEnabled(serverId, toolName, enabled)
        override suspend fun listTools(server: McpServer): McpToolListing = listMcpTools(server)
        override suspend fun beginLogin(server: McpServer): Uri = beginMcpLogin(server)
        override suspend fun isLoggedIn(server: McpServer): Boolean = isMcpLoggedIn(server)
        override suspend fun hasBearerToken(server: McpServer): Boolean = hasMcpBearerToken(server)
        override suspend fun logout(serverId: String) = logoutMcp(serverId)
        override fun isExcludedFromLlm(server: McpServer): Boolean = this@AppContainer.isExcludedFromLlm(server)
    }

    // ---- characters, background, licenses (Task 19C-1) ----------------------------------------------------------------

    private val sweepGate = AssetSweepGate()
    val characterAssets: CharacterAssets by lazy { CharacterAssets(appContext, AssetImporter(appContext), dispatchers.io, characters, settings, sweepGate) }
    val backgroundManager: BackgroundManager by lazy { BackgroundManager(appContext, AssetImporter(appContext), settings, dispatchers.io, sweepGate) }

    /** Copies a picked PMX folder into app storage; returns the .pmx path. Throws [AssetImportException]; cleans up after itself. */
    suspend fun importModel(tree: FileNode): String = characterAssets.importModel(tree)

    /** Copies a picked VMD into app storage; returns its path. Throws [AssetImportException]. */
    suspend fun importMotion(uri: Uri, displayName: String): String = characterAssets.importMotion(uri, displayName)

    /** Deletes the character and its imported files; chat sessions of the character stay. */
    suspend fun deleteCharacter(id: Long) = characterAssets.deleteCharacter(id)

    /** Makes [id] the chat's character (the chat screen is told separately by the UI, which owns its view model). */
    suspend fun selectCharacter(id: Long) = settings.setSelectedCharacterId(id)

    suspend fun setBackgroundFromUri(uri: Uri) { backgroundManager.setFromUri(uri) }
    suspend fun resetBackground() { backgroundManager.reset() }

    /** Character cards: export (offscreen picture + files) and import (as a new character). */
    val cardService: CardService by lazy {
        CardService(
            exporter = CardExporter(appContext.filesDir),
            importer = CardImporter(appContext.filesDir),
            picture = SnapshotCardPicture(
                capture = { model, c ->
                    AvatarSnapshot().capture(model, c.idleVmds, c.transform.x, c.transform.y, c.transform.scale, c.transform.rotYDeg)
                },
                io = dispatchers.io,
            ),
            save = { characters.save(it) },
            releaseAssets = { characterAssets.releaseAssets(it) },
            awaitIdle = { characterAssets.awaitIdle() },
            io = dispatchers.io,
        )
    }

    private val cardDocuments: CardDocuments by lazy { CardDocuments(appContext.contentResolver, appContext.cacheDir, cardService, dispatchers.io) }

    fun characterListPort(): CharacterListPort = object : CharacterListPort {
        override val characters: Flow<List<Character>> get() = this@AppContainer.characters.observeAll()
        override val selectedId: Flow<Long?> get() = settings.selectedCharacterId
        override suspend fun select(id: Long) = selectCharacter(id)
        override suspend fun delete(id: Long) = deleteCharacter(id)
        override suspend fun importCard(source: Uri): Long = cardDocuments.import(source)
    }

    fun characterEditorPort(): CharacterEditorPort = object : CharacterEditorPort {
        override suspend fun load(id: Long): Character? = characters.get(id)
        override suspend fun save(character: Character): Long = characters.save(character)
        override suspend fun importModel(tree: FileNode): String = this@AppContainer.importModel(tree)
        override suspend fun importMotion(uri: Uri, displayName: String): String = this@AppContainer.importMotion(uri, displayName)
        override suspend fun morphNames(pmxPath: String): List<String> = withContext(dispatchers.io) {
            if (characterAssets.isInsideModels(pmxPath)) PmxMorphNames.readCached(File(pmxPath)) else emptyList()
        }
        override suspend fun releaseAssets(paths: Collection<String>) = characterAssets.releaseAssets(paths)
        override suspend fun exportCard(character: Character, dest: Uri) = cardDocuments.export(character, dest)
    }

    fun backgroundSettingsPort(): BackgroundSettingsPort = object : BackgroundSettingsPort {
        override val background: Flow<BackgroundSetting?> get() = settings.background
        override suspend fun setFromUri(uri: Uri) = setBackgroundFromUri(uri)
        override suspend fun reset() = resetBackground()
    }

    /** First-run checklist: consent / done flags in the settings, and the live status of each step. */
    fun onboardingPort(): uk.nordtek.characterchat.ui.onboarding.OnboardingPort = object : uk.nordtek.characterchat.ui.onboarding.OnboardingPort {
        override val consentAcceptedAt: Flow<Long?> get() = settings.consentAcceptedAt
        override suspend fun acceptConsent(at: Instant) = settings.setConsentAcceptedAt(at.toEpochMilli())
        override suspend fun markDone() = settings.setOnboardingDone(true)
        override suspend fun status(): uk.nordtek.characterchat.ui.onboarding.OnboardingStatus {
            val character = try { characters.observeAll().first().any { !it.modelPmx.isNullOrBlank() } } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
            val llm = try { llmChoices.first().isNotEmpty() } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
            val notion = try {
                val server = NotionServers.chooseNotionServer(servers.first())
                server != null && !settings.notionDatabaseId.first().isNullOrBlank() && isMcpLoggedIn(server)
            } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
            return uk.nordtek.characterchat.ui.onboarding.OnboardingStatus(character, llm, notion)
        }
    }

    fun licensesPort(): LicensesPort = object : LicensesPort {
        override suspend fun appVersion(): String? = withContext(dispatchers.io) {
            try { appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName } catch (_: Exception) { null }
        }
        override suspend fun licenseText(): String? = withContext(dispatchers.io) {
            try {
                appContext.assets.open(LICENSES_ASSET).use { it.readBytes().toString(Charsets.UTF_8) }.take(MAX_LICENSE_CHARS)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    /** Tests only: stops background work and closes an in-memory database. */
    fun close() {
        appScope.cancel()
        BackupFlushHolder.runner = null
        ProactiveHolder.runner = null
        if (inMemoryDatabase && databaseLazy.isInitialized()) database.close()
    }

    private suspend fun quietly(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "background task failed: ${e.javaClass.simpleName}")
        }
    }

    companion object {
        private const val TAG = "AppContainer"
        private const val LOGIN_FAILED = "ログインに失敗しました"
        const val LICENSES_ASSET = "THIRD_PARTY_LICENSES.txt"
        const val MAX_LICENSE_CHARS = 500_000
        const val DB_ID_MAX_RETRIES = 3
        const val DB_ID_RETRY_DELAY_MS = 1_000L
        const val DB_ID_PROPAGATION_TIMEOUT_MS = 5_000L
        const val TOOL_LIST_TIMEOUT_MS = 20_000L
        const val CONNECT_TIMEOUT_S = 20L
        const val READ_TIMEOUT_S = 60L
        const val LLM_READ_TIMEOUT_S = 180L

        internal fun noRedirects(c: OkHttpClient): OkHttpClient =
            c.newBuilder().followRedirects(false).followSslRedirects(false).build()
        const val WRITE_TIMEOUT_S = 60L

        /** See [NotionServers.isNotionLike]. */
        fun isNotionLike(url: String): Boolean = NotionServers.isNotionLike(url)
    }
}
