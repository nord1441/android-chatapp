package uk.nordtek.characterchat.ui.settings

import android.net.Uri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.mcp.McpAuth
import uk.nordtek.characterchat.mcp.McpOAuthException
import uk.nordtek.characterchat.mcp.McpServer
import uk.nordtek.characterchat.memory.NotionSchemaParser
import uk.nordtek.characterchat.memory.NotionWriteException

private class FakePort : NotionSettingsPort {
    val serverList = MutableStateFlow<List<McpServer>>(emptyList())
    val db = MutableStateFlow<String?>(null)
    val pending = MutableStateFlow(0)
    val failed = MutableStateFlow(0)
    override val servers = serverList
    override val databaseId = db
    val backupDb = MutableStateFlow<String?>(null)
    override val backupDatabaseId = backupDb
    override val pendingCount = pending
    override val failedCount = failed

    val log = mutableListOf<String>()
    val saved = mutableListOf<McpServer>()
    var loggedIn = false
    var saveGate: CompletableDeferred<Unit>? = null
    var loginError: Exception? = null
    var ensureError: Exception? = null
    var retryResult = 0

    override suspend fun saveServer(server: McpServer) {
        saveGate?.await()
        saved += server
        log += "save:${server.id}"
        serverList.value = serverList.value.filter { it.id != server.id } + server
    }
    override suspend fun beginLogin(server: McpServer): Uri {
        log += "login:${server.id}"
        loginError?.let { throw it }
        return Uri.parse("https://mcp.notion.com/authorize?x=1")
    }
    override suspend fun isLoggedIn(server: McpServer) = loggedIn
    override suspend fun logout(serverId: String) { log += "logout:$serverId"; loggedIn = false }
    override suspend fun setDatabaseId(id: String?) { log += "db:$id"; db.value = id }
    override suspend fun ensureDatabaseProperties(databaseId: String) {
        log += "ensure:$databaseId"
        ensureError?.let { throw it }
    }
    var cachedStatus: DbStatus? = null
    override suspend fun cachedDatabaseStatus(databaseId: String): DbStatus? { log += "cached:$databaseId"; return cachedStatus }
    override suspend fun retryFailed(): Int { log += "retry"; return retryResult }

    /** (memory, backup) pairs that share a database / data-source id (C1); [overlapError] makes the check fail. */
    val overlapping = mutableSetOf<Pair<String, String>>()
    var overlapError: Exception? = null
    override suspend fun sharesDataWithBackup(databaseId: String, backupDatabaseId: String): Boolean {
        overlapError?.let { throw it }
        return (databaseId to backupDatabaseId) in overlapping
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class NotionSettingsViewModelTest {
    private val port = FakePort()
    private lateinit var vm: NotionSettingsViewModel
    private val dbId = "0123456789abcdef0123456789abcdef"

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        vm = NotionSettingsViewModel(port, UnconfinedTestDispatcher())
    }

    @After fun tearDown() = Dispatchers.resetMain()

    private fun server(id: String = "notion", url: String = "https://mcp.notion.com/mcp", auth: McpAuth = McpAuth.OAUTH, enabled: Boolean = true) =
        McpServer(id, "Notion", url, auth, null, enabled, emptySet())

    @Test fun withoutAServerConnectCreatesItOnceAndStartsLogin() = runBlocking {
        assertEquals(NotionConnection.NO_SERVER, vm.state.value.connection)
        vm.connect()
        assertEquals(1, port.saved.size)
        val s = port.saved.single()
        assertEquals(listOf("notion", "Notion", "https://mcp.notion.com/mcp", McpAuth.OAUTH, true), listOf(s.id, s.name, s.url, s.auth, s.enabled))
        assertNull(s.bearerToken)
        assertEquals(listOf("save:notion", "login:notion"), port.log)
        assertEquals("https://mcp.notion.com/authorize?x=1", vm.openLogin.first().toString())
        assertFalse(vm.state.value.connecting)
    }

    @Test fun resumeShowsTheCachedDatabaseStatusWithoutNetwork() = runBlocking {
        port.db.value = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        port.cachedStatus = DbStatus.UNREADABLE
        vm.refresh()
        assertEquals(DbStatus.UNREADABLE, vm.state.value.dbStatus)
        assertTrue(port.log.contains("cached:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"))
        assertTrue(port.log.none { it.startsWith("ensure:") }) // no network check
        port.cachedStatus = DbStatus.READY
        vm.refresh()
        assertEquals(DbStatus.READY, vm.state.value.dbStatus)
        port.cachedStatus = null // unknown: leaves the status alone
        vm.refresh()
        assertEquals(DbStatus.READY, vm.state.value.dbStatus)
    }

    @Test fun withoutADatabaseResumeDoesNotQueryTheStatus() = runBlocking {
        port.cachedStatus = DbStatus.UNREADABLE
        vm.refresh()
        assertEquals(DbStatus.NONE, vm.state.value.dbStatus)
        assertTrue(port.log.none { it.startsWith("cached:") })
    }

    @Test fun secondTapDoesNotCreateADuplicate() = runBlocking {
        vm.connect()
        vm.connect()
        assertEquals(1, port.saved.size)
        assertEquals(listOf("save:notion", "login:notion", "login:notion"), port.log) // an existing logged-out server only logs in
        assertEquals(1, port.serverList.value.size)
    }

    @Test fun tapWhileConnectingIsIgnored() = runBlocking {
        port.saveGate = CompletableDeferred()
        vm.connect()
        assertTrue(vm.state.value.connecting)
        vm.connect()
        port.saveGate!!.complete(Unit)
        assertEquals(1, port.saved.size)
        assertEquals(listOf("save:notion", "login:notion"), port.log)
    }

    @Test fun existingLoggedOutServerJustLogsIn() = runBlocking {
        port.serverList.value = listOf(server())
        assertEquals(NotionConnection.LOGGED_OUT, vm.state.value.connection)
        vm.connect()
        assertEquals(listOf("login:notion"), port.log)
    }

    @Test fun existingDisabledNotionServerIsReEnabledNotDuplicated() = runBlocking {
        port.serverList.value = listOf(server(enabled = false))
        vm.connect()
        assertEquals(1, port.serverList.value.size)
        assertTrue(port.serverList.value.single().enabled)
        assertEquals(listOf("save:notion", "login:notion"), port.log)
    }

    @Test fun takenIdWithAnotherUrlGetsADifferentId() = runBlocking {
        port.serverList.value = listOf(server(id = "notion", url = "https://example.com/mcp"))
        vm.connect()
        assertEquals("notion-mcp", port.saved.single().id)
        assertEquals(2, port.serverList.value.size)
    }

    @Test fun nonOauthNotionServerIsSwitchedToOauth() = runBlocking {
        port.serverList.value = listOf(server(auth = McpAuth.BEARER))
        vm.connect()
        assertEquals(McpAuth.OAUTH, port.saved.single().auth)
    }

    @Test fun loggedInShowsConnectedAndConnectDoesNotLoginAgain() = runBlocking {
        port.loggedIn = true
        port.serverList.value = listOf(server())
        assertEquals(NotionConnection.LOGGED_IN, vm.state.value.connection)
        vm.connect()
        assertTrue(port.log.none { it.startsWith("login") })
    }

    @Test fun refreshRereadsTheLoginState() = runBlocking {
        port.serverList.value = listOf(server())
        assertEquals(NotionConnection.LOGGED_OUT, vm.state.value.connection)
        port.loggedIn = true
        vm.refresh()
        assertEquals(NotionConnection.LOGGED_IN, vm.state.value.connection)
    }

    @Test fun logoutNeedsConfirmation() = runBlocking {
        port.loggedIn = true
        port.serverList.value = listOf(server())
        vm.requestLogout()
        assertTrue(vm.state.value.confirmLogout)
        assertTrue(port.log.isEmpty())
        vm.dismissLogout()
        assertFalse(vm.state.value.confirmLogout)
        assertTrue(port.log.isEmpty())
        vm.requestLogout()
        vm.confirmLogout()
        assertEquals(listOf("logout:notion"), port.log)
        assertEquals(NotionConnection.LOGGED_OUT, vm.state.value.connection)
        assertFalse(vm.state.value.confirmLogout)
    }

    @Test fun loginStartFailureShowsAFixedNotice() = runBlocking {
        port.loginError = McpOAuthException("internal detail https://secret.example/?token=abc")
        vm.connect()
        assertEquals(NotionNotice.CONNECT_FAILED, vm.state.value.notice)
        assertFalse(vm.state.value.connecting)
        assertFalse(vm.state.value.toString().contains("secret"))
    }

    // ---- dedicated database -----------------------------------------------------------------------------------------

    @Test fun notionSettings_submitDatabase_rejectsSameIdAsBackupDatabase() = runBlocking {
        port.backupDb.value = dbId
        vm.submitDatabase("https://www.notion.so/ws/$dbId?v=1")
        assertTrue(vm.state.value.sameAsBackupDb)
        assertFalse(vm.state.value.dbInputError)
        assertTrue(port.log.isEmpty())
        assertNull(port.db.value)
        vm.clearDbInputError()
        assertFalse(vm.state.value.sameAsBackupDb)
    }

    @Test fun notionSettings_submitDatabase_rejectsADatabaseThatSharesADataSourceWithTheBackupDatabase() = runBlocking {
        val backup = "fedcba9876543210fedcba9876543210"
        port.backupDb.value = backup
        port.overlapping += dbId to backup // e.g. dbId is the backup database's data source (C1)
        vm.submitDatabase(dbId)
        assertTrue(vm.state.value.sameAsBackupDb)
        assertTrue(port.log.isEmpty())
        assertNull(port.db.value)
        assertEquals(DbStatus.NONE, vm.state.value.dbStatus)
    }

    @Test fun notionSettings_submitDatabase_whenTheOverlapCannotBeCheckedNothingIsSaved() = runBlocking {
        port.backupDb.value = "fedcba9876543210fedcba9876543210"
        port.overlapError = NotionWriteException(NotionWriteException.Kind.TRANSIENT, "offline")
        vm.submitDatabase(dbId)
        assertFalse(vm.state.value.sameAsBackupDb)
        assertTrue(port.log.isEmpty())
        assertNull(port.db.value)
        assertEquals(DbStatus.TRANSIENT, vm.state.value.dbStatus)
    }

    @Test fun invalidDatabaseInputIsRejectedInline() = runBlocking {
        vm.submitDatabase("not a database")
        assertTrue(vm.state.value.dbInputError)
        assertTrue(port.log.isEmpty())
        vm.submitDatabase("https://evil.example/0123456789abcdef0123456789abcdef")
        assertTrue(vm.state.value.dbInputError)
        assertTrue(port.log.isEmpty())
        vm.clearDbInputError()
        assertFalse(vm.state.value.dbInputError)
    }

    @Test fun validUrlIsNormalizedSavedThenChecked() = runBlocking {
        vm.submitDatabase("https://www.notion.so/workspace/My-DB-$dbId?v=abc")
        assertEquals(listOf("db:$dbId", "ensure:$dbId"), port.log)
        assertEquals(dbId, vm.state.value.databaseId)
        assertEquals(DbStatus.READY, vm.state.value.dbStatus)
        assertFalse(vm.state.value.dbInputError)
    }

    @Test fun dashedIdIsAccepted() = runBlocking {
        vm.submitDatabase("01234567-89ab-cdef-0123-456789abcdef")
        assertEquals(listOf("db:$dbId", "ensure:$dbId"), port.log)
    }

    @Test fun unreadableSchemaShowsTheBannerStatus() = runBlocking {
        port.ensureError = NotionWriteException(NotionWriteException.Kind.PERMANENT, NotionSchemaParser.UNREADABLE)
        vm.submitDatabase(dbId)
        assertEquals(DbStatus.UNREADABLE, vm.state.value.dbStatus)
    }

    @Test fun otherPermanentAndTransientFailuresAreFixedCategories() = runBlocking {
        port.ensureError = NotionWriteException(NotionWriteException.Kind.PERMANENT, "https://secret/internal")
        vm.submitDatabase(dbId)
        assertEquals(DbStatus.PERMANENT, vm.state.value.dbStatus)
        port.ensureError = NotionWriteException(NotionWriteException.Kind.TRANSIENT, "offline")
        vm.recheckDatabase()
        assertEquals(DbStatus.TRANSIENT, vm.state.value.dbStatus)
        port.ensureError = IllegalStateException("boom")
        vm.recheckDatabase()
        assertEquals(DbStatus.TRANSIENT, vm.state.value.dbStatus)
        port.ensureError = null
        vm.recheckDatabase()
        assertEquals(DbStatus.READY, vm.state.value.dbStatus)
    }

    @Test fun recheckWithoutADatabaseDoesNothing() = runBlocking {
        vm.recheckDatabase()
        assertTrue(port.log.isEmpty())
    }

    @Test fun clearingTheDatabaseNeedsConfirmation() = runBlocking {
        port.db.value = dbId
        vm.requestClearDatabase()
        assertTrue(vm.state.value.confirmClearDatabase)
        assertEquals(dbId, port.db.value)
        vm.dismissClearDatabase()
        assertEquals(dbId, port.db.value)
        vm.requestClearDatabase()
        vm.confirmClearDatabase()
        assertNull(port.db.value)
        assertNull(vm.state.value.databaseId)
        assertEquals(DbStatus.NONE, vm.state.value.dbStatus)
    }

    // ---- failed records ----------------------------------------------------------------------------------------------

    @Test fun countsFollowTheFlows() = runBlocking {
        port.pending.value = 4
        port.failed.value = 2
        assertEquals(4, vm.state.value.pending)
        assertEquals(2, vm.state.value.failed)
    }

    @Test fun retryFailedCallsThePortAndReportsTheCount() = runBlocking {
        port.retryResult = 3
        vm.retryFailed()
        assertEquals(listOf("retry"), port.log)
        assertEquals(3, vm.state.value.retriedCount)
        vm.noticeShown()
        assertNull(vm.state.value.retriedCount)
    }
}
