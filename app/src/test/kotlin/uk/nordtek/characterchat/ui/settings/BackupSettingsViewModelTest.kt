package uk.nordtek.characterchat.ui.settings

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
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
import uk.nordtek.characterchat.memory.NotionWriteException

private class FakeBackupPort : BackupSettingsPort {
    val enabledFlow = MutableStateFlow(false)
    val db = MutableStateFlow<String?>(null)
    val memoryDb = MutableStateFlow<String?>(null)
    val pending = MutableStateFlow(0)
    val failed = MutableStateFlow(0)
    val pullFlow = MutableStateFlow(true)
    val statusFlow = MutableStateFlow(uk.nordtek.characterchat.memory.backup.PullStatus(null, 0))
    override val pullEnabled = pullFlow
    override val pullStatus = statusFlow
    var pullError: Exception? = null
    override suspend fun setPullEnabled(on: Boolean) { pullError?.let { throw it }; log += "pull:$on"; pullFlow.value = on }
    override val enabled = enabledFlow
    override val databaseId = db
    var memoryGate: CompletableDeferred<Unit>? = null
    override val memoryDatabaseId = flow { memoryGate?.await(); emit(memoryDb.value) }
    override val pendingCount = pending
    override val failedCount = failed

    val log = mutableListOf<String>()
    var ensureError: Exception? = null
    var retryResult = 0

    override suspend fun setDatabaseId(id: String?) { log += "db:$id"; db.value = id }
    override suspend fun ensureDatabaseProperties(databaseId: String) {
        log += "ensure:$databaseId"
        ensureError?.let { throw it }
    }
    override suspend fun setEnabled(on: Boolean, includePast: Boolean) { log += "enabled:$on:$includePast"; enabledFlow.value = on }
    override suspend fun retryFailed(): Int { log += "retry"; return retryResult }

    /** (backup, memory) pairs that share a database / data-source id (C1); [overlapError] makes the check fail. */
    val overlapping = mutableSetOf<Pair<String, String>>()
    var overlapError: Exception? = null
    override suspend fun sharesDataWithMemory(databaseId: String, memoryDatabaseId: String): Boolean {
        overlapError?.let { throw it }
        return (databaseId to memoryDatabaseId) in overlapping
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class BackupSettingsViewModelTest {
    private val port = FakeBackupPort()
    private lateinit var vm: BackupSettingsViewModel
    private val dbId = "0123456789abcdef0123456789abcdef"
    private val otherId = "fedcba9876543210fedcba9876543210"

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        vm = BackupSettingsViewModel(port, UnconfinedTestDispatcher())
    }

    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun submitDatabase_rejectsNonNotionId() = runBlocking {
        vm.submitDatabase("not a database")
        assertTrue(vm.state.value.dbInputError)
        vm.submitDatabase("https://evil.example/$dbId")
        assertTrue(vm.state.value.dbInputError)
        assertTrue(port.log.isEmpty())
        vm.clearDbInputError()
        assertFalse(vm.state.value.dbInputError)
    }

    @Test fun submitDatabase_rejectsSameIdAsMemoryDatabase() = runBlocking {
        port.memoryDb.value = dbId
        vm.submitDatabase("https://www.notion.so/ws/$dbId?v=1")
        assertTrue(vm.state.value.sameAsMemoryDb)
        assertFalse(vm.state.value.dbInputError)
        assertTrue(port.log.isEmpty())
        assertNull(port.db.value)
        vm.clearDbInputError()
        assertFalse(vm.state.value.sameAsMemoryDb)
    }

    @Test fun submitDatabase_rejectsADatabaseThatSharesADataSourceWithTheMemoryDatabase() = runBlocking {
        port.memoryDb.value = otherId
        port.overlapping += dbId to otherId // e.g. dbId is the memory database's data source (C1)
        vm.submitDatabase(dbId)
        assertTrue(vm.state.value.sameAsMemoryDb)
        assertTrue(port.log.isEmpty())
        assertNull(port.db.value)
        assertEquals(BackupDbStatus.NONE, vm.state.value.status)
    }

    @Test fun submitDatabase_whenTheOverlapCannotBeCheckedNothingIsSaved() = runBlocking {
        port.memoryDb.value = otherId
        port.overlapError = NotionWriteException(NotionWriteException.Kind.TRANSIENT, "offline")
        vm.submitDatabase(dbId)
        assertFalse(vm.state.value.sameAsMemoryDb)
        assertTrue(port.log.isEmpty())
        assertNull(port.db.value)
        assertEquals(BackupDbStatus.TRANSIENT, vm.state.value.status)
    }

    @Test fun submitDatabase_withoutAMemoryDatabaseSkipsTheOverlapCheck() = runBlocking {
        port.overlapError = IllegalStateException("must not be called")
        vm.submitDatabase(dbId)
        assertEquals(listOf("db:$dbId", "ensure:$dbId"), port.log)
    }

    @Test fun submitDatabase_savesNormalizedIdThenChecks() = runBlocking {
        vm.submitDatabase("https://www.notion.so/ws/Title-$dbId?v=1")
        assertEquals(listOf("db:$dbId", "ensure:$dbId"), port.log)
        assertEquals(BackupDbStatus.READY, vm.state.value.status)
        assertEquals(dbId, vm.state.value.databaseId)
    }

    @Test fun enable_requiresReadyDatabase_andShowsWhatIsSentFirst() = runBlocking {
        vm.requestEnable() // no database yet
        assertFalse(vm.state.value.confirmEnable)
        vm.submitDatabase(dbId)
        vm.requestEnable()
        assertTrue(vm.state.value.confirmEnable)
        assertFalse(port.log.any { it.startsWith("enabled") }) // nothing happens before the user confirms
        vm.dismissEnable()
        assertFalse(vm.state.value.confirmEnable)
        assertFalse(port.log.any { it.startsWith("enabled") })
    }

    @Test fun enable_withUnreadyDatabase_checksFirstAndStaysOffOnFailure() = runBlocking {
        port.db.value = dbId
        port.ensureError = NotionWriteException(NotionWriteException.Kind.PERMANENT, "secret")
        vm.requestEnable()
        assertFalse(vm.state.value.confirmEnable)
        assertEquals(BackupDbStatus.PERMANENT, vm.state.value.status)
        port.ensureError = null
        vm.requestEnable()
        assertTrue(vm.state.value.confirmEnable)
    }

    @Test fun enable_withPastTrue_passesIncludePastTrueToThePort() = runBlocking {
        vm.submitDatabase(dbId)
        vm.requestEnable()
        vm.confirmEnable(includePast = true)
        assertEquals("enabled:true:true", port.log.last())
        assertFalse(vm.state.value.confirmEnable)
        assertTrue(vm.state.value.enabled)
    }

    @Test fun enable_withPastFalse_passesIncludePastFalseToThePort() = runBlocking {
        vm.submitDatabase(dbId)
        vm.requestEnable()
        vm.confirmEnable(includePast = false)
        assertEquals("enabled:true:false", port.log.last())
    }

    @Test fun confirmWithoutARequest_doesNothing() = runBlocking {
        vm.confirmEnable(includePast = true)
        assertTrue(port.log.isEmpty())
    }

    @Test fun disable_stopsWithoutTouchingNotion() = runBlocking {
        port.enabledFlow.value = true
        port.db.value = dbId
        vm.disable()
        assertEquals(listOf("enabled:false:false"), port.log)
        assertFalse(vm.state.value.enabled)
    }

    @Test fun retryFailed_reportsCount() = runBlocking {
        port.retryResult = 3
        vm.retryFailed()
        assertEquals(3, vm.state.value.retriedCount)
        vm.noticeShown()
        assertNull(vm.state.value.retriedCount)
    }

    @Test fun countsFollowTheFlows() = runBlocking {
        port.pending.value = 2
        port.failed.value = 1
        assertEquals(2, vm.state.value.pending)
        assertEquals(1, vm.state.value.failed)
    }

    @Test fun status_neverShowsExceptionText() = runBlocking {
        port.ensureError = NotionWriteException(NotionWriteException.Kind.TRANSIENT, "TOKEN-123 leaked")
        vm.submitDatabase(dbId)
        assertEquals(BackupDbStatus.TRANSIENT, vm.state.value.status)
        assertFalse(vm.state.value.toString().contains("TOKEN-123"))
        port.ensureError = NotionWriteException(NotionWriteException.Kind.PERMANENT, "TOKEN-456")
        vm.recheckDatabase()
        assertEquals(BackupDbStatus.PERMANENT, vm.state.value.status)
        port.ensureError = RuntimeException("TOKEN-789")
        vm.recheckDatabase()
        assertEquals(BackupDbStatus.TRANSIENT, vm.state.value.status)
        assertFalse(vm.state.value.toString().contains("TOKEN"))
    }

    @Test fun submitNewId_thenImmediateRequestEnable_doesNothing() = runBlocking {
        vm.submitDatabase(dbId)
        assertEquals(BackupDbStatus.READY, vm.state.value.status)
        port.log.clear()
        port.memoryGate = CompletableDeferred() // the new submit suspends on the memory id read
        vm.submitDatabase(otherId)
        assertEquals(BackupDbStatus.CHECKING, vm.state.value.status) // synchronously, never the stale READY
        vm.requestEnable()
        assertFalse(vm.state.value.confirmEnable)
        assertTrue(port.log.isEmpty()) // the old id is not re-checked either
        port.memoryGate!!.complete(Unit)
        assertEquals(listOf("db:$otherId", "ensure:$otherId"), port.log)
        assertEquals(BackupDbStatus.READY, vm.state.value.status)
    }

    @Test fun databaseIdFlowEmittingADifferentId_resetsStatusAndIgnoresConfirm() = runBlocking {
        vm.submitDatabase(dbId)
        vm.requestEnable()
        assertTrue(vm.state.value.confirmEnable)
        port.log.clear()
        port.db.value = otherId
        assertEquals(BackupDbStatus.NONE, vm.state.value.status)
        assertFalse(vm.state.value.confirmEnable)
        vm.confirmEnable(includePast = true)
        assertTrue(port.log.isEmpty())
    }

    @Test fun confirmEnable_isIgnoredWhenStatusIsNotReady() = runBlocking {
        vm.submitDatabase(dbId)
        vm.requestEnable()
        port.ensureError = NotionWriteException(NotionWriteException.Kind.PERMANENT, "x")
        vm.recheckDatabase()
        assertEquals(BackupDbStatus.PERMANENT, vm.state.value.status)
        vm.confirmEnable(includePast = true)
        assertFalse(port.log.any { it.startsWith("enabled") })
    }

    @Test fun pullSwitchAndStatusFollowThePort() {
        assertTrue(vm.state.value.pullEnabled)
        assertNull(vm.state.value.lastCheckedAt)
        val at = java.time.Instant.parse("2026-03-01T12:00:00Z")
        port.statusFlow.value = uk.nordtek.characterchat.memory.backup.PullStatus(at, 3)
        assertEquals(at, vm.state.value.lastCheckedAt)
        assertEquals(3, vm.state.value.importableCount)
        port.pullFlow.value = false
        assertFalse(vm.state.value.pullEnabled)
        assertFalse(vm.state.value.pullFailed)
        port.statusFlow.value = uk.nordtek.characterchat.memory.backup.PullStatus(at, 3, failed = true)
        assertTrue(vm.state.value.pullFailed)
    }

    @Test fun togglingThePullSwitchCallsThePort_andAFailureIsSwallowed() {
        vm.setPullEnabled(false)
        assertEquals(listOf("pull:false"), port.log)
        port.pullError = IllegalStateException("datastore broke")
        vm.setPullEnabled(true) // must not crash
        assertEquals(listOf("pull:false"), port.log)
    }
}
