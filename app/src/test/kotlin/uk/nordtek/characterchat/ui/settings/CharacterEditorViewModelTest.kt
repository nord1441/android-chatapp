package uk.nordtek.characterchat.ui.settings

import android.net.Uri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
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
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.character.AssetError
import uk.nordtek.characterchat.character.AssetImportException
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.character.EmotionAction
import uk.nordtek.characterchat.character.MorphSpec
import uk.nordtek.characterchat.character.Transform
import uk.nordtek.characterchat.importer.FileNode
import java.io.IOException
import java.io.InputStream

internal class FakeEditorPort : CharacterEditorPort {
    val stored = HashMap<Long, Character>()
    val saved = mutableListOf<Character>()
    val released = mutableListOf<Collection<String>>()
    val log = mutableListOf<String>()
    var saveError: Exception? = null
    var modelResult: () -> String = { "/files/models/m1/a.pmx" }
    var modelGate: CompletableDeferred<Unit>? = null
    var motionError: Exception? = null
    var morphs: List<String> = listOf("まばたき", "笑い")
    private var n = 0

    override suspend fun load(id: Long) = stored[id]
    override suspend fun save(character: Character): Long {
        saveError?.let { throw it }
        val id = if (character.id == 0L) 100L + saved.size else character.id
        saved += character
        stored[id] = character.copy(id = id)
        return id
    }
    override suspend fun importModel(tree: FileNode): String { modelGate?.await(); log += "model"; return modelResult() }
    override suspend fun importMotion(uri: Uri, displayName: String): String {
        motionError?.let { throw it }
        log += "motion:$displayName"
        return "/files/motions/t${n++}-$displayName"
    }
    override suspend fun morphNames(pmxPath: String) = morphs
    override suspend fun releaseAssets(paths: Collection<String>) { released += paths }
    val exported = mutableListOf<Pair<Character, Uri>>()
    var exportError: Exception? = null
    var exportGate: CompletableDeferred<Unit>? = null
    override suspend fun exportCard(character: Character, dest: Uri) {
        exportGate?.await()
        exportError?.let { throw it }
        exported += character to dest
    }
}

internal object EmptyTree : FileNode {
    override val name = "root"
    override val isDir = true
    override fun children(): List<FileNode> = emptyList()
    override fun openStream(): InputStream = throw IllegalStateException()
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class CharacterEditorViewModelTest {
    private val port = FakeEditorPort()
    private val d = UnconfinedTestDispatcher()
    private val cleanup = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())

    @Before fun setUp() = Dispatchers.setMain(d)
    @After fun tearDown() = Dispatchers.resetMain()

    private fun newVm(id: Long = 0) = CharacterEditorViewModel(port, id, d, cleanup)
    private fun uri() = Uri.parse("content://x/1")
    private fun file(name: String) = PickedFile(uri(), name)

    private fun existing(id: Long = 7, model: String? = "/files/models/o/o.pmx", idle: List<String> = listOf("/files/motions/o-idle.vmd"), actionVmd: String? = "/files/motions/o-act.vmd") =
        Character(
            id, "Miku", model, "cheerful", idle,
            mapOf(Emotion.JOY to EmotionAction(listOf(MorphSpec("笑い", 0.8f)), actionVmd)),
            Transform(0.1f, -0.2f, 1.5f, 30f),
        ).also { port.stored[id] = it }

    // ---- validation / text -----------------------------------------------------------------------------------------

    @Test fun emptyOrBlankNameIsRejectedAndNothingIsSaved() {
        val vm = newVm()
        vm.save()
        assertTrue(vm.state.value.nameError); assertTrue(port.saved.isEmpty())
        vm.setName("   "); vm.save()
        assertTrue(vm.state.value.nameError); assertTrue(port.saved.isEmpty())
        vm.setName("Rin")
        assertFalse(vm.state.value.nameError)
    }

    @Test fun nameIsCutAtFortyAndTrimmedOnSave() {
        val vm = newVm()
        vm.setName("あ".repeat(60))
        assertEquals(40, vm.state.value.draft.name.length)
        vm.setName("  Rin\n ")
        vm.save()
        assertEquals("Rin", port.saved.single().displayName)
    }

    @Test fun personaIsSanitizedAndLimited() {
        val vm = newVm()
        vm.setPersona("a\u0000b\r\nc‮" + "x".repeat(3000))
        val p = vm.state.value.draft.persona
        assertTrue(p.startsWith("ab\nc"))
        assertEquals(CharacterInput.PERSONA_MAX, p.length)
        assertFalse(p.contains('\u0000') || p.contains('\r') || p.contains('‮'))
    }

    @Test fun saveBuildsTheCharacterAndConfirms() {
        val vm = newVm()
        vm.setName("Rin"); vm.setPersona("元気な口調")
        vm.setX(0.5f); vm.setY(-0.5f); vm.setScale(2f); vm.setRotY(90f)
        vm.save()
        val c = port.saved.single()
        assertEquals(listOf("Rin", "元気な口調", null, emptyList<String>()), listOf(c.displayName, c.persona, c.modelPmx, c.idleVmds))
        assertEquals(Transform(0.5f, -0.5f, 2f, 90f), c.transform)
        val s = vm.state.value
        assertTrue(s.justSaved); assertFalse(s.dirty); assertEquals(100L, s.id)
        vm.savedShown()
        assertFalse(vm.state.value.justSaved)
        vm.setName("Rin2"); vm.save() // now an update of id 100
        assertEquals(100L, port.saved.last().id)
    }

    @Test fun saveFailureShowsAFixedFlagAndKeepsTheDraft() {
        val vm = newVm()
        vm.setName("Rin")
        port.saveError = IOException("disk detail")
        vm.save()
        val s = vm.state.value
        assertTrue(s.saveFailed); assertFalse(s.justSaved); assertTrue(s.dirty); assertEquals(EditorBusy.NONE, s.busy)
        port.saveError = null
        vm.save()
        assertTrue(vm.state.value.justSaved)
    }

    // ---- model --------------------------------------------------------------------------------------------------------

    @Test fun importModelSetsPathLoadsMorphNamesAndIsBusyMeanwhile() {
        val vm = newVm()
        port.modelGate = CompletableDeferred()
        vm.importModel(EmptyTree)
        assertEquals(EditorBusy.MODEL, vm.state.value.busy)
        vm.importModel(EmptyTree) // ignored while busy
        vm.save() // ignored while busy
        port.modelGate!!.complete(Unit)
        val s = vm.state.value
        assertEquals(EditorBusy.NONE, s.busy)
        assertEquals("/files/models/m1/a.pmx", s.draft.modelPmx)
        assertEquals(listOf("まばたき", "笑い"), s.morphNames)
        assertEquals(1, port.log.count { it == "model" })
        assertTrue(s.dirty)
    }

    @Test fun importModelFailuresAreFixedCategories() {
        fun problem(e: Exception): ImportProblem? {
            val vm = newVm()
            port.modelResult = { throw e }
            vm.importModel(EmptyTree)
            assertNull(vm.state.value.draft.modelPmx)
            return vm.state.value.modelProblem
        }
        assertEquals(ImportProblem.NO_PMX, problem(AssetImportException(AssetError.NO_PMX)))
        assertEquals(ImportProblem.INVALID_PATH, problem(AssetImportException(AssetError.INVALID_PATH)))
        assertEquals(ImportProblem.TOO_LARGE, problem(AssetImportException(AssetError.TOO_LARGE)))
        assertEquals(ImportProblem.IO, problem(AssetImportException(AssetError.IO)))
        assertEquals(ImportProblem.IO, problem(RuntimeException("/secret/path leaked?")))
    }

    @Test fun replacingAnExistingModelReleasesTheOldOneOnlyBySafeRelease() {
        existing()
        val vm = newVm(7)
        vm.importModel(EmptyTree)
        assertEquals("/files/models/m1/a.pmx", vm.state.value.draft.modelPmx)
        assertEquals(listOf(listOf("/files/models/o/o.pmx")), port.released.map { it.toList() })
    }

    @Test fun savingAfterReplacingReleasesTheReplacedAssets() {
        existing()
        val vm = newVm(7)
        vm.importModel(EmptyTree)
        vm.removeIdleMotion("/files/motions/o-idle.vmd")
        port.released.clear()
        vm.save()
        val released = port.released.flatten().toSet()
        assertTrue("/files/models/o/o.pmx" in released)
        assertTrue("/files/motions/o-idle.vmd" in released)
        assertFalse("/files/models/m1/a.pmx" in released) // the new model is still owned
        assertFalse("/files/motions/o-act.vmd" in released)
    }

    // ---- motions ------------------------------------------------------------------------------------------------------

    @Test fun onlyVmdFilesAreAcceptedCaseInsensitively() {
        val vm = newVm()
        vm.addIdleMotions(listOf(file("a.vmd"), file("b.VMD"), file("c.txt"), file("noext"), file("")))
        assertEquals(listOf("a.vmd", "b.VMD"), port.log.filter { it.startsWith("motion:") }.map { it.removePrefix("motion:") })
        assertEquals(2, vm.state.value.draft.idleVmds.size)
        assertEquals(ImportProblem.NOT_VMD, vm.state.value.motionProblem)
    }

    @Test fun motionImportFailureStopsWithAFixedCategory() {
        val vm = newVm()
        port.motionError = IOException("secret")
        vm.addIdleMotions(listOf(file("a.vmd"), file("b.vmd")))
        assertEquals(ImportProblem.IO, vm.state.value.motionProblem)
        assertTrue(vm.state.value.draft.idleVmds.isEmpty())
        port.motionError = AssetImportException(AssetError.TOO_LARGE)
        vm.addIdleMotions(listOf(file("a.vmd")))
        assertEquals(ImportProblem.TOO_LARGE, vm.state.value.motionProblem)
    }

    @Test fun idleMotionCountIsCapped() {
        val vm = newVm()
        vm.addIdleMotions((1..30).map { file("m$it.vmd") })
        assertEquals(CharacterInput.MAX_IDLE_MOTIONS, vm.state.value.draft.idleVmds.size)
    }

    @Test fun removingAnIdleMotionIsReflectedAndZeroIsAllowed() {
        val vm = newVm()
        vm.setName("Rin")
        vm.addIdleMotions(listOf(file("a.vmd")))
        vm.removeIdleMotion(vm.state.value.draft.idleVmds.single())
        assertTrue(vm.state.value.draft.idleVmds.isEmpty())
        vm.save()
        assertTrue(port.saved.single().idleVmds.isEmpty())
    }

    // ---- emotion mapping ----------------------------------------------------------------------------------------------

    @Test fun morphRowsAreCappedAtEightPerEmotion() {
        val vm = newVm()
        repeat(12) { vm.addMorph(Emotion.JOY, "m$it") }
        assertEquals(8, vm.state.value.draft.emotions.getValue(Emotion.JOY).morphs.size)
        vm.addMorph(Emotion.SAD, "x")
        assertEquals(1, vm.state.value.draft.emotions.getValue(Emotion.SAD).morphs.size)
    }

    @Test fun suggestMorphsFillsOnlyEmptyEmotions() {
        val vm = newVm()
        port.morphs = listOf("まばたき", "笑い", "困る")
        vm.importModel(EmptyTree)
        vm.addMorph(Emotion.TROUBLED, "mine")
        vm.suggestMorphs()
        val e = vm.state.value.draft.emotions
        assertEquals(listOf("笑い"), e.getValue(Emotion.JOY).morphs.map { it.name })
        assertEquals(listOf("mine"), e.getValue(Emotion.TROUBLED).morphs.map { it.name })
        assertNull(e[Emotion.NEUTRAL])
    }

    @Test fun morphNameAndWeightEditing() {
        val vm = newVm()
        vm.addMorph(Emotion.JOY)
        val key = vm.state.value.draft.emotions.getValue(Emotion.JOY).morphs.single().key
        vm.setMorphName(Emotion.JOY, key, "笑い\n")
        vm.setMorphWeight(Emotion.JOY, key, 5f)
        val row = vm.state.value.draft.emotions.getValue(Emotion.JOY).morphs.single()
        assertEquals(listOf("笑い", 1f), listOf(row.name, row.weight))
        vm.setMorphWeight(Emotion.JOY, key, -2f)
        assertEquals(0f, vm.state.value.draft.emotions.getValue(Emotion.JOY).morphs.single().weight, 0f)
        vm.removeMorph(Emotion.JOY, key)
        assertNull(vm.state.value.draft.emotions[Emotion.JOY])
    }

    @Test fun saveKeepsOnlyUsableMappings() {
        val vm = newVm()
        vm.setName("Rin")
        vm.addMorph(Emotion.JOY, "笑い"); vm.addMorph(Emotion.JOY, "  "); vm.addMorph(Emotion.JOY, "笑い")
        val rows = vm.state.value.draft.emotions.getValue(Emotion.JOY).morphs
        vm.setMorphWeight(Emotion.JOY, rows[0].key, 0.25f); vm.setMorphWeight(Emotion.JOY, rows[2].key, 0.75f)
        vm.addMorph(Emotion.SAD, "") // only a blank row: dropped
        vm.setEmotionAction(Emotion.SHY, file("shy.vmd")) // action only: kept
        vm.save()
        val map = port.saved.single().emotionMap
        assertEquals(setOf(Emotion.JOY, Emotion.SHY), map.keys)
        assertEquals(listOf(MorphSpec("笑い", 0.75f)), map.getValue(Emotion.JOY).morphs) // duplicate name: last wins, blank dropped
        assertNull(map.getValue(Emotion.JOY).actionVmd)
        assertEquals(emptyList<MorphSpec>(), map.getValue(Emotion.SHY).morphs)
        assertTrue(map.getValue(Emotion.SHY).actionVmd!!.endsWith("shy.vmd"))
    }

    @Test fun emotionActionMustBeVmdAndCanBeCleared() {
        val vm = newVm()
        vm.setEmotionAction(Emotion.JOY, file("x.png"))
        assertEquals(ImportProblem.NOT_VMD, vm.state.value.motionProblem)
        assertNull(vm.state.value.draft.emotions[Emotion.JOY])
        vm.setEmotionAction(Emotion.JOY, file("x.vmd"))
        assertTrue(vm.state.value.draft.emotions.getValue(Emotion.JOY).actionVmd!!.endsWith("x.vmd"))
        vm.clearEmotionAction(Emotion.JOY)
        assertNull(vm.state.value.draft.emotions[Emotion.JOY])
    }

    // ---- transform ----------------------------------------------------------------------------------------------------

    @Test fun transformValuesAreClampedAndResettable() {
        val vm = newVm()
        vm.setX(5f); vm.setY(-5f); vm.setScale(0.01f); vm.setRotY(999f)
        val d = vm.state.value.draft
        assertEquals(listOf(1f, -1f, 0.2f, 180f), listOf(d.x, d.y, d.scale, d.rotYDeg))
        vm.setScale(10f)
        assertEquals(3f, vm.state.value.draft.scale, 0f)
        vm.resetTransform()
        val r = vm.state.value.draft
        assertEquals(listOf(0f, 0f, 1f, 0f), listOf(r.x, r.y, r.scale, r.rotYDeg))
        assertFalse(vm.state.value.dirty)
    }

    // ---- editing existing / leaving ----------------------------------------------------------------------------------

    @Test fun editLoadsTheCharacterAndIsNotDirty() {
        existing()
        val vm = newVm(7)
        val s = vm.state.value
        assertFalse(s.loading); assertFalse(s.dirty); assertFalse(s.isNew)
        assertEquals("Miku", s.draft.name)
        assertEquals(listOf(MorphSpec("笑い", 0.8f)), s.draft.emotions.getValue(Emotion.JOY).morphs.map { MorphSpec(it.name, it.weight) })
        assertEquals(listOf("まばたき", "笑い"), s.morphNames)
    }

    @Test fun unknownIdFailsToLoad() {
        val vm = newVm(999)
        assertTrue(vm.state.value.loadFailed)
        vm.save()
        assertTrue(port.saved.isEmpty())
    }

    @Test fun backWithoutChangesLeavesImmediately() {
        assertTrue(newVm().onBackRequested())
        existing()
        assertTrue(newVm(7).onBackRequested())
    }

    @Test fun backWithChangesAsksAndDiscardDeletesOnlyThisSessionsImports() {
        existing()
        val vm = newVm(7)
        vm.importModel(EmptyTree)
        vm.addIdleMotions(listOf(file("n.vmd")))
        port.released.clear()
        assertFalse(vm.onBackRequested())
        assertTrue(vm.state.value.confirmDiscard)
        vm.dismissDiscard()
        assertFalse(vm.state.value.confirmDiscard)
        assertFalse(vm.onBackRequested())
        vm.discard()
        val released = port.released.flatten().toSet()
        assertEquals(setOf("/files/models/m1/a.pmx", "/files/motions/t0-n.vmd"), released)
        assertFalse("/files/models/o/o.pmx" in released)
    }

    @Test fun clearedViewModelReleasesUnsavedImports() {
        val vm = newVm()
        vm.addIdleMotions(listOf(file("n.vmd")))
        port.released.clear()
        vm.javaClass.getDeclaredMethod("onCleared").apply { isAccessible = true }.invoke(vm)
        assertEquals(listOf("/files/motions/t0-n.vmd"), port.released.flatten())
    }

    @Test fun savedImportsAreNotReleasedWhenTheViewModelIsCleared() {
        val vm = newVm()
        vm.setName("Rin")
        vm.addIdleMotions(listOf(file("n.vmd")))
        vm.save()
        port.released.clear()
        vm.javaClass.getDeclaredMethod("onCleared").apply { isAccessible = true }.invoke(vm)
        assertTrue(port.released.isEmpty())
    }

    // ---- card export ---------------------------------------------------------------------------------------------

    @Test fun exportUsesTheCurrentUnsavedDraft() {
        val vm = newVm(); existing(7)
        val edited = CharacterEditorViewModel(port, 7, d, cleanup)
        edited.setName("Edited")
        edited.requestExport()
        assertTrue(edited.state.value.confirmExport)
        edited.exportCard(uri())
        val (c, dest) = port.exported.single()
        assertEquals("Edited", c.displayName)
        assertEquals(uri(), dest)
        assertTrue(port.saved.isEmpty()) // exporting does not save
        assertTrue(edited.state.value.justExported)
        assertFalse(edited.state.value.confirmExport)
        assertFalse(edited.state.value.exporting)
        assertTrue(vm.state.value.draft.name.isEmpty())
    }

    @Test fun exportIsBlockedWhileBusyOrLoading() {
        port.modelGate = CompletableDeferred()
        val vm = newVm()
        vm.importModel(EmptyTree)
        assertEquals(EditorBusy.MODEL, vm.state.value.busy)
        vm.requestExport()
        assertFalse(vm.state.value.confirmExport)
        port.modelGate!!.complete(Unit)
        // not found = load failed: nothing to export either
        val missing = newVm(99)
        missing.requestExport()
        assertFalse(missing.state.value.confirmExport)
    }

    @Test fun exportFailureShowsAProblemAndKeepsTheForm() {
        val vm = newVm()
        vm.setName("Rin")
        port.exportError = uk.nordtek.characterchat.card.CardException(uk.nordtek.characterchat.card.CardError.TOO_LARGE)
        vm.requestExport(); vm.exportCard(uri())
        assertEquals(CardProblem.TOO_LARGE, vm.state.value.exportProblem)
        assertEquals("Rin", vm.state.value.draft.name)
        assertFalse(vm.state.value.exporting)
        assertFalse(vm.state.value.justExported)
        vm.exportShown()
        assertNull(vm.state.value.exportProblem)
    }

    @Test fun anUnexpectedExportErrorIsShownAsAnIoProblem() {
        val vm = newVm()
        vm.setName("Rin")
        port.exportError = IOException("x")
        vm.exportCard(uri())
        assertEquals(CardProblem.IO, vm.state.value.exportProblem)
    }

    @Test fun dismissExportClearsTheDialogWithoutExporting() {
        val vm = newVm()
        vm.setName("Rin")
        vm.requestExport()
        vm.dismissExport()
        assertFalse(vm.state.value.confirmExport)
        assertTrue(port.exported.isEmpty())
    }

    @Test fun leavingAndDiscardingAreIgnoredWhileExporting() {
        val vm = newVm()
        vm.importModel(EmptyTree) // a session import that a discard would delete
        vm.setName("Rin")
        port.exportGate = CompletableDeferred()
        vm.exportCard(uri())
        assertEquals(EditorBusy.EXPORTING, vm.state.value.busy)
        assertTrue(vm.state.value.exporting)
        assertFalse(vm.onBackRequested())
        assertFalse(vm.state.value.confirmDiscard) // no dialog either: just wait
        vm.discard()
        assertTrue(port.released.isEmpty()) // the files being exported are still there
        port.exportGate!!.complete(Unit)
        assertEquals(1, port.exported.size)
        assertEquals(EditorBusy.NONE, vm.state.value.busy)
    }

    @Test fun importsAndSaveAreBlockedWhileExporting() {
        val vm = newVm()
        vm.setName("Rin")
        port.exportGate = CompletableDeferred()
        vm.exportCard(uri())
        vm.importModel(EmptyTree)
        vm.save()
        assertTrue(port.log.isEmpty())
        assertTrue(port.saved.isEmpty())
        port.exportGate!!.complete(Unit)
    }

    @Test fun aBlankNameCannotBeExportedAndShowsTheNameError() {
        val vm = newVm()
        vm.requestExport()
        assertFalse(vm.state.value.confirmExport)
        assertTrue(vm.state.value.nameError)
    }
}
