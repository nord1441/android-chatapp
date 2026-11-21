package uk.nordtek.characterchat.ui.settings

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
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
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.character.Transform
import uk.nordtek.characterchat.memory.NotionWriteException
import uk.nordtek.characterchat.memory.backup.BackupSessionSummary
import uk.nordtek.characterchat.memory.backup.BackupTranscript
import uk.nordtek.characterchat.memory.backup.RestoreCandidate
import uk.nordtek.characterchat.memory.backup.RestoreResult
import java.time.Instant

private class FakeRestorePort : BackupRestorePort {
    val chars = MutableStateFlow<List<Character>>(emptyList())
    override val characters = chars
    var pages: Map<String?, Pair<List<RestoreCandidate>, String?>> = emptyMap()
    var listError: Exception? = null
    var result: suspend (RestoreCandidate, Long?) -> RestoreResult = { _, _ -> RestoreResult.Imported(1) }
    val restoreCalls = mutableListOf<Pair<String, Long?>>()
    val listCalls = mutableListOf<String?>()

    override suspend fun list(cursor: String?): Pair<List<RestoreCandidate>, String?> {
        listCalls += cursor
        listError?.let { throw it }
        return pages.getValue(cursor)
    }

    override suspend fun restore(candidate: RestoreCandidate, characterId: Long?): RestoreResult {
        restoreCalls += candidate.summary.syncId to characterId
        return result(candidate, characterId)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class BackupRestoreViewModelTest {
    private val port = FakeRestorePort()

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun tearDown() = Dispatchers.resetMain()

    private fun cand(sync: String, day: Int, imported: Boolean = false, matches: List<Long> = emptyList()) = RestoreCandidate(
        BackupSessionSummary(sync.padEnd(32, '0'), sync, "t-$sync", "Miku", Instant.parse("2026-01-%02dT00:00:00Z".format(day)), 3), imported, matches,
    )

    private fun character(id: Long) = Character(id, "C$id", null, "p", emptyList(), emptyMap(), Transform(0f, 0f, 1f, 0f))

    private fun vm() = BackupRestoreViewModel(port, UnconfinedTestDispatcher())

    @Test fun loadsFirstPage_sortedNewestFirst_andLoadMoreAccumulatesAndResorts() = runBlocking {
        port.pages = mapOf(null to (listOf(cand("a", 2), cand("b", 9)) to "n1"), "n1" to (listOf(cand("c", 5), cand("d", 20)) to null))
        val vm = vm()
        assertEquals(listOf("b", "a"), vm.state.value.items.map { it.summary.syncId })
        assertEquals("n1", vm.state.value.nextCursor)
        vm.loadMore()
        assertEquals(listOf("d", "b", "c", "a"), vm.state.value.items.map { it.summary.syncId })
        assertNull(vm.state.value.nextCursor)
        vm.loadMore() // no cursor: nothing
        assertEquals(listOf(null, "n1"), port.listCalls)
    }

    @Test fun listFailure_mapsToFixedCategory_neverTheExceptionText() = runBlocking {
        port.listError = NotionWriteException(NotionWriteException.Kind.PERMANENT, "secret db detail")
        val vm = vm()
        assertEquals(RestoreListError.PERMANENT, vm.state.value.listError)
        port.listError = NotionWriteException(NotionWriteException.Kind.TRANSIENT, "x")
        vm.reload()
        assertEquals(RestoreListError.TRANSIENT, vm.state.value.listError)
        port.listError = IllegalStateException("boom")
        vm.reload()
        assertEquals(RestoreListError.TRANSIENT, vm.state.value.listError)
    }

    @Test fun alreadyImportedEntryIsNotSelectable() = runBlocking {
        port.pages = mapOf(null to (listOf(cand("a", 1, imported = true)) to null))
        val vm = vm()
        vm.select(vm.state.value.items.single())
        assertTrue(port.restoreCalls.isEmpty())
        assertNull(vm.state.value.pickFor)
    }

    @Test fun uniqueMatchRestoresDirectly_andMarksImported_withFixedSuccessMessage() = runBlocking {
        port.pages = mapOf(null to (listOf(cand("a", 1, matches = listOf(7))) to null))
        val vm = vm()
        vm.select(vm.state.value.items.single())
        assertEquals(listOf("a" to null), port.restoreCalls)
        assertEquals(RestoreMessage.IMPORTED, vm.state.value.message)
        assertTrue(vm.state.value.items.single().alreadyImported)
    }

    @Test fun noOrManyMatches_opensPicker_pickRestoresWithCharacter_cancelImportsNothing() = runBlocking {
        port.chars.value = listOf(character(1), character(2))
        port.pages = mapOf(null to (listOf(cand("a", 1), cand("b", 2, matches = listOf(1, 2))) to null))
        val vm = vm()
        vm.select(vm.state.value.items.first { it.summary.syncId == "a" })
        assertEquals("a", vm.state.value.pickFor?.summary?.syncId)
        assertEquals(listOf(1L, 2L), vm.state.value.characters.map { it.id })
        vm.cancelPick()
        assertNull(vm.state.value.pickFor)
        assertTrue(port.restoreCalls.isEmpty())
        vm.select(vm.state.value.items.first { it.summary.syncId == "b" })
        vm.pickCharacter(2)
        assertEquals(listOf("b" to 2L), port.restoreCalls)
        assertNull(vm.state.value.pickFor)
        assertEquals(RestoreMessage.IMPORTED, vm.state.value.message)
    }

    @Test fun characterRequiredFromRestoreOpensPicker() = runBlocking {
        port.result = { _, _ -> RestoreResult.CharacterRequired }
        port.pages = mapOf(null to (listOf(cand("a", 1, matches = listOf(7))) to null))
        val vm = vm()
        vm.select(vm.state.value.items.single())
        assertEquals("a", vm.state.value.pickFor?.summary?.syncId)
        assertNull(vm.state.value.message)
    }

    @Test fun viewModel_showsFixedMessageForEachRejectReason() = runBlocking {
        port.pages = mapOf(null to (listOf(cand("a", 1, matches = listOf(7))) to null))
        val expected = mapOf(
            BackupTranscript.Reject.UNKNOWN_VERSION to RestoreMessage.REJECTED_VERSION,
            BackupTranscript.Reject.CORRUPT to RestoreMessage.REJECTED_CORRUPT,
            BackupTranscript.Reject.TOO_LARGE to RestoreMessage.REJECTED_TOO_LARGE,
        )
        assertEquals(BackupTranscript.Reject.entries.toSet(), expected.keys)
        for ((reason, msg) in expected) {
            port.result = { _, _ -> RestoreResult.Rejected(reason) }
            val vm = vm()
            vm.select(vm.state.value.items.single())
            assertEquals(msg, vm.state.value.message)
            assertFalse(vm.state.value.items.single().alreadyImported)
        }
        port.result = { _, _ -> RestoreResult.Failed }
        vm().also { it.select(it.state.value.items.single()) }.let { assertEquals(RestoreMessage.FAILED, it.state.value.message) }
        port.result = { _, _ -> throw IllegalStateException("secret") }
        vm().also { it.select(it.state.value.items.single()) }.let { assertEquals(RestoreMessage.FAILED, it.state.value.message) }
        port.result = { _, _ -> RestoreResult.AlreadyImported }
        val vm = vm()
        vm.select(vm.state.value.items.single())
        assertEquals(RestoreMessage.ALREADY_IMPORTED, vm.state.value.message)
        assertTrue(vm.state.value.items.single().alreadyImported)
        vm.messageShown()
        assertNull(vm.state.value.message)
    }
}
