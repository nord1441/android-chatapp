package uk.nordtek.characterchat.ui.settings

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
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
import java.io.IOException

internal fun sampleCharacter(id: Long, name: String = "C$id", model: String? = "/m/$id.pmx", persona: String = "p") =
    Character(id, name, model, persona, emptyList(), emptyMap(), Transform(0f, 0f, 1f, 0f))

private class FakeListPort : CharacterListPort {
    val list = MutableStateFlow(listOf(sampleCharacter(1), sampleCharacter(2)))
    val selected = MutableStateFlow<Long?>(null)
    override val characters = list
    override val selectedId = selected
    val calls = mutableListOf<String>()
    var gate: CompletableDeferred<Unit>? = null
    var failDelete = false
    override suspend fun select(id: Long) { calls += "select:$id"; selected.value = id }
    val imported = mutableListOf<android.net.Uri>()
    var importResult = 50L
    var importError: Exception? = null
    var importGate: CompletableDeferred<Unit>? = null
    override suspend fun importCard(source: android.net.Uri): Long {
        importGate?.await()
        importError?.let { throw it }
        imported += source
        return importResult
    }
    override suspend fun delete(id: Long) {
        gate?.await()
        calls += "delete:$id"
        if (failDelete) throw IOException("x")
        list.value = list.value.filter { it.id != id }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
class CharacterListViewModelTest {
    private val port = FakeListPort()
    private lateinit var vm: CharacterListViewModel

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        vm = CharacterListViewModel(port, UnconfinedTestDispatcher())
    }

    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun showsCharactersAndSelection() {
        assertTrue(vm.state.value.loaded)
        assertEquals(listOf(1L, 2L), vm.state.value.characters.map { it.id })
        port.selected.value = 2
        assertEquals(2L, vm.state.value.selectedId)
    }

    @Test fun selectGoesThroughThePort() {
        vm.select(2)
        assertEquals(listOf("select:2"), port.calls)
        assertEquals(2L, vm.state.value.selectedId)
    }

    @Test fun deleteAsksFirstAndCancelDeletesNothing() {
        vm.requestDelete(1)
        assertEquals(1L to "C1", vm.state.value.confirmDelete)
        vm.dismissDelete()
        assertNull(vm.state.value.confirmDelete)
        assertTrue(port.calls.isEmpty())
    }

    @Test fun confirmedDeleteCallsThePortOnceEvenOnDoubleTap() {
        port.gate = CompletableDeferred()
        vm.requestDelete(1)
        vm.confirmDelete()
        assertTrue(vm.state.value.deleting)
        vm.requestDelete(1); vm.confirmDelete()
        port.gate!!.complete(Unit)
        assertEquals(listOf("delete:1"), port.calls)
        assertEquals(listOf(2L), vm.state.value.characters.map { it.id })
        assertFalse(vm.state.value.deleting)
    }

    @Test fun deleteFailureIsAFixedFlag() {
        port.failDelete = true
        vm.requestDelete(1); vm.confirmDelete()
        assertTrue(vm.state.value.actionFailed)
        vm.noticeShown()
        assertFalse(vm.state.value.actionFailed)
    }

    @Test fun requestDeleteOfAnUnknownIdIsIgnored() {
        vm.requestDelete(99)
        assertNull(vm.state.value.confirmDelete)
    }

    @Test fun importCardCallsThePortAndShowsNoProblemOnSuccess() {
        val uri = android.net.Uri.parse("content://x/card")
        vm.importCard(uri)
        assertEquals(listOf(uri), port.imported)
        assertNull(vm.state.value.importProblem)
        assertFalse(vm.state.value.importing)
    }

    @Test fun importFailureSetsAProblemThatCanBeDismissed() {
        port.importError = uk.nordtek.characterchat.card.CardException(uk.nordtek.characterchat.card.CardError.NOT_A_CARD)
        vm.importCard(android.net.Uri.parse("content://x/card"))
        assertEquals(CardProblem.NOT_A_CARD, vm.state.value.importProblem)
        vm.importShown()
        assertNull(vm.state.value.importProblem)
    }

    @Test fun anUnexpectedImportErrorIsAnIoProblem() {
        port.importError = IOException("x")
        vm.importCard(android.net.Uri.parse("content://x/card"))
        assertEquals(CardProblem.IO, vm.state.value.importProblem)
    }

    @Test fun aSecondImportWhileOneRunsIsIgnored() {
        port.importGate = CompletableDeferred()
        vm.importCard(android.net.Uri.parse("content://x/1"))
        assertTrue(vm.state.value.importing)
        vm.importCard(android.net.Uri.parse("content://x/2"))
        port.importGate!!.complete(Unit)
        assertEquals(1, port.imported.size)
        assertFalse(vm.state.value.importing)
    }
}
