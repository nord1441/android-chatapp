package uk.nordtek.characterchat.ui.sessions

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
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
import uk.nordtek.characterchat.chat.SessionRow
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

private fun ch(id: Long, name: String) = Character(id, name, "/m.pmx", "p", emptyList(), emptyMap(), Transform(0f, 0f, 1f, 0f))

private fun row(id: Long, characterId: Long, last: String, title: String = "t$id", notion: String? = null) =
    SessionRow(id, characterId, Instant.parse("2026-01-01T00:00:00Z"), Instant.parse(last), notion, title, "sync-$id")

private class FakeSessionPort : SessionListPort {
    val rows = MutableStateFlow<List<SessionRow>>(emptyList())
    val chars = MutableStateFlow<List<Character>>(emptyList())
    val current = MutableStateFlow<Long?>(null)
    override val sessions = rows
    override val characters = chars
    override val currentSessionId = current
    val calls = mutableListOf<String>()
    var resumeResult = true
    var resumeThrows = false
    var resumeGate: kotlinx.coroutines.CompletableDeferred<Boolean>? = null
    override suspend fun resume(id: Long): Boolean { calls += "resume:$id"; resumeGate?.let { return it.await() }; if (resumeThrows) throw java.io.IOException("secret"); return resumeResult }
    override fun delete(id: Long) { calls += "delete:$id"; rows.value = rows.value.filter { it.id != id }; if (current.value == id) current.value = null }
    override fun newConversation(characterId: Long?) { calls += "new:$characterId"; current.value = null }
}

@OptIn(ExperimentalCoroutinesApi::class)
class SessionListViewModelTest {
    private val port = FakeSessionPort()
    private lateinit var vm: SessionListViewModel
    private var zone: ZoneId = ZoneId.of("Asia/Tokyo")
    private var locale: Locale = Locale.JAPAN

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        port.chars.value = listOf(ch(1, "Miku"), ch(2, "Rin"))
        port.rows.value = listOf(
            row(10, 2, "2026-01-03T12:00:00Z", title = "  相談  ", notion = "abc"),
            row(11, 1, "2026-01-02T12:00:00Z", title = ""),
            row(12, 99, "2026-01-01T12:00:00Z"),
        )
        vm = SessionListViewModel(port, { zone }, { locale }, UnconfinedTestDispatcher())
        vm.onScreenEntered()
    }

    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun keepsPortOrderAndJoinsCharacterNames() {
        val items = vm.state.value.items
        assertTrue(vm.state.value.loaded)
        assertEquals(listOf(10L, 11L, 12L), items.map { it.id })
        assertEquals(listOf("Rin", "Miku", null), items.map { it.characterName })
        assertEquals(listOf(true, true, false), items.map { it.canResume })
    }

    @Test fun branchItemIsMarked() {
        port.rows.value = listOf(row(10, 1, "2026-01-03T12:00:00Z").copy(branchedFromSessionId = 5), row(11, 1, "2026-01-02T12:00:00Z"))
        assertEquals(listOf(true, false), vm.state.value.items.map { it.isBranch })
    }

    @Test fun titleIsTrimmedAndBlankStaysBlankForTheUiToLabel() {
        val items = vm.state.value.items
        assertEquals("相談", items[0].title); assertEquals("", items[1].title)
    }

    @Test fun notionMarkerFollowsThePageId() {
        assertEquals(listOf(true, false, false), vm.state.value.items.map { it.hasNotion })
    }

    @Test fun currentMarkerFollowsTheActiveSession() {
        assertEquals(listOf(false, false, false), vm.state.value.items.map { it.isCurrent })
        port.current.value = 11
        assertEquals(listOf(false, true, false), vm.state.value.items.map { it.isCurrent })
    }

    @Test fun datesUseTheInjectedZoneAndLocale() {
        val i = vm.state.value.items[0]
        assertTrue(i.lastActivityText, i.lastActivityText.contains("2026") && i.lastActivityText.contains("21:00"))
        val utc = SessionListViewModel(port, { ZoneId.of("UTC") }, { Locale.JAPAN }, UnconfinedTestDispatcher()).state.value.items[0]
        assertTrue(utc.lastActivityText, utc.lastActivityText.contains("12:00"))
        assertTrue(i.startedAtText, i.startedAtText.contains("9:00"))
    }

    @Test fun listUpdatesWhenTheRowsChange() {
        port.rows.value = port.rows.value + row(13, 1, "2026-01-05T00:00:00Z")
        assertEquals(4, vm.state.value.items.size)
    }

    @Test fun resumeSuccessOpensChat() = runTest(UnconfinedTestDispatcher()) {
        val got = mutableListOf<SessionListEvent>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { got += it } }
        vm.resume(10)
        assertEquals(listOf("resume:10"), port.calls)
        assertEquals(listOf(SessionListEvent.OpenChat), got)
        job.cancel()
    }

    @Test fun resumeFailureEmitsAFixedEventNotAnException() = runTest(UnconfinedTestDispatcher()) {
        val got = mutableListOf<SessionListEvent>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { got += it } }
        port.resumeResult = false
        vm.resume(10)
        port.resumeThrows = true
        vm.resume(11)
        assertEquals(listOf(SessionListEvent.ResumeFailed, SessionListEvent.ResumeFailed), got)
        assertFalse(vm.state.value.resuming)
        job.cancel()
    }

    @Test fun deletedCharacterRowCannotBeResumed() {
        vm.resume(12)
        assertTrue(port.calls.isEmpty())
    }

    @Test fun deleteAsksFirst() {
        vm.requestDelete(10)
        assertEquals(10L, vm.state.value.confirmDeleteId)
        vm.dismissDelete()
        assertNull(vm.state.value.confirmDeleteId)
        assertTrue(port.calls.isEmpty())
        vm.requestDelete(10); vm.confirmDelete()
        assertEquals(listOf("delete:10"), port.calls)
        assertNull(vm.state.value.confirmDeleteId)
        assertEquals(listOf(11L, 12L), vm.state.value.items.map { it.id })
    }

    @Test fun deletingTheCurrentSessionClearsTheMarker() {
        port.current.value = 10
        vm.requestDelete(10); vm.confirmDelete()
        assertTrue(vm.state.value.items.none { it.isCurrent })
    }

    @Test fun requestDeleteOfUnknownIdIsIgnored() {
        vm.requestDelete(777)
        assertNull(vm.state.value.confirmDeleteId)
    }

    @Test fun newConversationCallsThePortAndOpensChat() = runTest(UnconfinedTestDispatcher()) {
        val got = mutableListOf<SessionListEvent>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { got += it } }
        vm.newConversation()
        assertEquals(listOf("new:null"), port.calls)
        assertEquals(listOf(SessionListEvent.OpenChat), got)
        job.cancel()
    }

    @Test fun groupsAreSortedByLatestActivityAndCounted() {
        val g = vm.state.value.groups
        assertEquals(listOf(GroupKey(2), GroupKey(1), GroupKey(null)), g.map { it.key })
        assertEquals(listOf("Rin", "Miku", null), g.map { it.name })
        assertEquals(listOf(1, 1, 1), g.map { it.count })
        port.rows.value = port.rows.value + row(13, 1, "2026-01-01T06:00:00Z")
        assertEquals(2, vm.state.value.groups.first { it.key == GroupKey(1) }.count)
        assertTrue(vm.state.value.groups[0].lastActivityText.contains("21:00"))
    }

    @Test fun charactersWithoutSessionsAreHidden() {
        port.chars.value = port.chars.value + ch(3, "Len")
        assertTrue(vm.state.value.groups.none { it.key == GroupKey(3) })
    }

    @Test fun visibleItemsAreEmptyUntilAGroupIsSelected() {
        assertNull(vm.state.value.selected)
        assertTrue(vm.state.value.visibleItems.isEmpty())
    }

    @Test fun selectGroupShowsOnlyThatCharactersSessions() {
        vm.selectGroup(GroupKey(2))
        assertEquals(listOf(10L), vm.state.value.visibleItems.map { it.id })
    }

    @Test fun deletedCharacterGroupShowsItsSessionsAsNotResumable() {
        vm.selectGroup(GroupKey(null))
        assertEquals(listOf(12L), vm.state.value.visibleItems.map { it.id })
        assertFalse(vm.state.value.visibleItems[0].canResume)
    }

    @Test fun selectingAnUnknownGroupIsIgnored() {
        vm.selectGroup(GroupKey(55))
        assertNull(vm.state.value.selected)
    }

    @Test fun backReturnsToGroupsThenReportsFalse() {
        vm.selectGroup(GroupKey(1))
        assertTrue(vm.back())
        assertNull(vm.state.value.selected)
        assertFalse(vm.back())
    }

    @Test fun deletingTheLastSessionOfTheSelectedGroupReturnsToGroups() {
        vm.selectGroup(GroupKey(2))
        vm.requestDelete(10); vm.confirmDelete()
        assertNull(vm.state.value.selected)
    }

    @Test fun selectionSurvivesListUpdates() {
        vm.selectGroup(GroupKey(1))
        port.rows.value = port.rows.value + row(13, 2, "2026-01-06T00:00:00Z")
        assertEquals(GroupKey(1), vm.state.value.selected)
        assertEquals(listOf(11L), vm.state.value.visibleItems.map { it.id })
    }

    @Test fun onScreenEnteredClearsSelection() {
        vm.selectGroup(GroupKey(1))
        vm.onScreenEntered()
        assertNull(vm.state.value.selected)
    }

    @Test fun newConversationPassesSelectedCharacterId() = runTest(UnconfinedTestDispatcher()) {
        vm.selectGroup(GroupKey(2)); vm.newConversation()
        vm.selectGroup(GroupKey(null)); vm.newConversation()
        assertEquals(listOf("new:2", "new:null"), port.calls)
    }

    @Test fun emptyListIsLoadedAndEmpty() {
        port.rows.value = emptyList()
        assertTrue(vm.state.value.loaded); assertTrue(vm.state.value.items.isEmpty())
    }

    @Test fun zoneAndLocaleAreReadFreshOnEachEmission() {
        assertTrue(vm.state.value.items[0].lastActivityText.contains("21:00"))
        zone = ZoneId.of("UTC")
        port.rows.value = port.rows.value.toList() + row(20, 1, "2026-01-04T00:00:00Z")
        assertTrue(vm.state.value.items.first { it.id == 10L }.lastActivityText.contains("12:00"))
        locale = Locale.US
        port.rows.value = port.rows.value.toList() + row(21, 1, "2026-01-04T00:00:00Z")
        assertTrue(vm.state.value.items.first { it.id == 10L }.lastActivityText, vm.state.value.items.first { it.id == 10L }.lastActivityText.contains("PM"))
    }

    @Test fun reEnteringClearsConfirmDialogAndStaleEvents() = runTest(UnconfinedTestDispatcher()) {
        vm.requestDelete(10)
        vm.resume(10) // OpenChat buffered, nobody collects
        vm.onScreenLeft()
        vm.onScreenEntered()
        assertNull(vm.state.value.confirmDeleteId)
        val got = mutableListOf<SessionListEvent>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { got += it } }
        assertTrue(got.toString(), got.isEmpty())
        job.cancel()
    }

    @Test fun resultArrivingAfterTheScreenWasLeftIsDropped() = runTest(UnconfinedTestDispatcher()) {
        val gate = kotlinx.coroutines.CompletableDeferred<Boolean>()
        port.resumeGate = gate
        vm.resume(10)
        vm.onScreenLeft()
        gate.complete(true)
        vm.onScreenEntered()
        val got = mutableListOf<SessionListEvent>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { got += it } }
        assertTrue(got.toString(), got.isEmpty())
        assertFalse(vm.state.value.resuming)
        job.cancel()
    }

    @Test fun eventsAreIgnoredBeforeTheScreenIsEntered() = runTest(UnconfinedTestDispatcher()) {
        val fresh = SessionListViewModel(port, { zone }, { locale }, UnconfinedTestDispatcher())
        val got = mutableListOf<SessionListEvent>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { fresh.events.collect { got += it } }
        fresh.newConversation()
        assertTrue(got.isEmpty())
        job.cancel()
    }

    @Test fun eventHandlerNavigatesWhileAFailureSnackbarIsStillShowing() = runTest(UnconfinedTestDispatcher()) {
        val snackbar = androidx.compose.material3.SnackbarHostState()
        val ch = kotlinx.coroutines.channels.Channel<SessionListEvent>(kotlinx.coroutines.channels.Channel.BUFFERED)
        var opened = 0
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            handleSessionEvents(ch.receiveAsFlow(), snackbar, "失敗") { opened++ }
        }
        ch.send(SessionListEvent.ResumeFailed)
        assertEquals("失敗", snackbar.currentSnackbarData?.visuals?.message)
        ch.send(SessionListEvent.OpenChat)
        assertEquals(1, opened)
        job.cancel()
    }
}
