package uk.nordtek.characterchat.character

import android.content.Context
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.data.AppDatabase
import uk.nordtek.characterchat.data.SettingsStore
import uk.nordtek.characterchat.data.settingsCorruptionHandler
import uk.nordtek.characterchat.importer.AssetImporter
import uk.nordtek.characterchat.importer.FileNode
import java.io.File
import java.io.IOException
import java.io.InputStream

@RunWith(RobolectricTestRunner::class)
class CharacterAssetsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: AppDatabase
    private lateinit var repo: CharacterRepository
    private lateinit var settings: SettingsStore
    private lateinit var scope: CoroutineScope
    private lateinit var assets: CharacterAssets
    private var token = 0

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).allowMainThreadQueries().build()
        repo = CharacterRepository(db.characterDao())
        scope = CoroutineScope(Dispatchers.IO)
        settings = SettingsStore(PreferenceDataStoreFactory.create(corruptionHandler = settingsCorruptionHandler, scope = scope) { File(tmp.newFolder(), "s.preferences_pb") })
        assets = CharacterAssets(ctx, AssetImporter(ctx), Dispatchers.IO, repo, settings, newToken = { "t${token++}" })
    }

    @After fun tearDown() { db.close(); scope.cancel() }

    private class Leaf(override val name: String, private val open: () -> InputStream) : FileNode {
        override val isDir = false
        override fun children(): List<FileNode> = emptyList()
        override fun openStream(): InputStream = open()
    }
    private class Dir(override val name: String, private val kids: List<FileNode>) : FileNode {
        override val isDir = true
        override fun children(): List<FileNode> = kids
        override fun openStream(): InputStream = throw IllegalStateException()
    }
    private fun ok(name: String) = Leaf(name) { "x".byteInputStream() }
    private fun models() = File(ctx.filesDir, "models")

    private suspend fun makeCharacter(model: String?, idle: List<String> = emptyList(), action: String? = null, name: String = "c"): Long =
        repo.save(
            Character(
                0, name, model, "p", idle,
                if (action == null) emptyMap() else mapOf(Emotion.JOY to EmotionAction(emptyList(), action)),
                Transform(0f, 0f, 1f, 0f),
            ),
        )

    private fun motion(name: String): String = File(ctx.filesDir, "motions").also { it.mkdirs() }.let { File(it, name).also { f -> f.writeText("v") }.absolutePath }

    @Test fun importModelUsesAGeneratedDestinationNotUserText() = runBlocking {
        val pmx = assets.importModel(Dir("../evil name", listOf(ok("a.pmx"))))
        assertEquals(File(models(), "mt0/a.pmx").absolutePath, pmx)
    }

    @Test fun importModelFailuresAreFixedCategoriesAndLeaveNothing() = runBlocking {
        suspend fun cat(tree: FileNode): AssetError = try { assets.importModel(tree); fail(); AssetError.IO } catch (e: AssetImportException) { e.error }
        assertEquals(AssetError.NO_PMX, cat(Dir("r", listOf(ok("a.png")))))
        assertEquals(AssetError.INVALID_PATH, cat(Dir("r", listOf(ok("a.pmx"), ok("../x")))))
        assertEquals(AssetError.IO, cat(Dir("r", listOf(ok("a.pmx"), Leaf("b.png") { throw IOException("secret detail") }))))
        assertTrue(models().list().orEmpty().isEmpty())
    }

    @Test fun importModelFailureMessageCarriesNoUserOrExceptionText() = runBlocking {
        try { assets.importModel(Dir("r", listOf(Leaf("a.pmx") { throw IOException("/secret/path") }))); fail() } catch (e: AssetImportException) {
            assertEquals("IO", e.message)
        }
    }

    @Test fun cancelledImportRemovesItsDirectory() = runBlocking {
        val started = java.util.concurrent.CountDownLatch(1)
        val tree = Dir("r", listOf(ok("a.pmx"), Leaf("slow.bin") { started.countDown(); Thread.sleep(300); "y".byteInputStream() }, ok("z.png")))
        val job = launch(Dispatchers.IO) { assets.importModel(tree) }
        started.await()
        job.cancelAndJoin()
        assertTrue(models().list().orEmpty().isEmpty())
    }

    @Test fun motionFileNamesAreSanitized() {
        assertEquals("t0-dance.vmd", assets.motionFileName("dance.vmd"))
        assertEquals("t1-motion.vmd", assets.motionFileName("../../.vmd"))
        assertEquals("t2-ダンス_1.vmd", assets.motionFileName("ダンス_1.VMD"))
        assertEquals("t3-" + "a".repeat(40) + ".vmd", assets.motionFileName("a".repeat(100)))
        assertFalse(assets.motionFileName("a/b\\c.vmd").contains("/"))
    }

    @Test fun importMotionCopiesIntoMotions() = runBlocking {
        val src = tmp.newFile("x.vmd").also { it.writeText("vmd") }
        val path = assets.importMotion(Uri.fromFile(src), "my dance.vmd")
        assertEquals(File(ctx.filesDir, "motions/t0-mydance.vmd").absolutePath, path)
        assertEquals("vmd", File(path).readText())
    }

    @Test fun deleteCharacterRemovesRowModelDirMotionsAndSelection() = runBlocking {
        val pmx = assets.importModel(Dir("r", listOf(ok("a.pmx"), Dir("tex", listOf(ok("t.png"))))))
        val idle = motion("i.vmd"); val act = motion("a.vmd")
        val id = makeCharacter(pmx, listOf(idle), act)
        settings.setSelectedCharacterId(id)
        assets.deleteCharacter(id)
        assertNull(repo.get(id))
        assertTrue(models().list().orEmpty().isEmpty())
        assertFalse(File(idle).exists()); assertFalse(File(act).exists())
        assertNull(settings.selectedCharacterId.first())
    }

    @Test fun deleteKeepsFilesStillReferencedByAnotherCharacterAndIgnoresForeignPaths() = runBlocking {
        val shared = motion("shared.vmd")
        val outside = tmp.newFile("outside.vmd").also { it.writeText("keep") }
        val a = makeCharacter(null, listOf(shared, outside.absolutePath))
        makeCharacter(null, listOf(shared))
        assets.deleteCharacter(a)
        assertTrue(File(shared).exists())
        assertTrue("paths outside models/motions are never deleted", outside.exists())
    }

    @Test fun releaseAssetsDeletesOnlyUnreferenced() = runBlocking {
        val used = motion("used.vmd"); val unused = motion("unused.vmd")
        makeCharacter(null, listOf(used))
        assets.releaseAssets(listOf(used, unused, "/etc/passwd", "../../etc/passwd", ""))
        assertTrue(File(used).exists()); assertFalse(File(unused).exists())
    }

    @Test fun releaseAssetsRefusesTraversalIntoOtherDirectories() = runBlocking {
        val sibling = File(ctx.filesDir, "backgrounds").also { it.mkdirs() }.let { File(it, "bg.png").also { f -> f.writeText("b") } }
        assets.releaseAssets(listOf(File(ctx.filesDir, "motions/../backgrounds/bg.png").path))
        assertTrue(sibling.exists())
    }

    @Test fun sweepOrphansRemovesUnreferencedModelDirsAndMotions() = runBlocking {
        val pmx = assets.importModel(Dir("r", listOf(ok("a.pmx"))))
        val orphanPmx = assets.importModel(Dir("r", listOf(ok("a.pmx"))))
        val kept = motion("kept.vmd"); val orphan = motion("orphan.vmd")
        makeCharacter(pmx, listOf(kept))
        val tOld = System.currentTimeMillis() - 48L * 3600_000
        File(orphanPmx).parentFile!!.setLastModified(tOld); File(orphan).setLastModified(tOld)
        assets.sweepOrphans()
        assertTrue(File(pmx).exists()); assertFalse(File(orphanPmx).exists())
        assertTrue(File(kept).exists()); assertFalse(File(orphan).exists())
    }

    @Test fun isInsideModelsOnlyForModelFiles() {
        val m = File(ctx.filesDir, "models/x/a.pmx").also { it.parentFile!!.mkdirs(); it.writeText("x") }
        assertTrue(assets.isInsideModels(m.path))
        assertFalse(assets.isInsideModels(motion("a.vmd")))
        assertFalse(assets.isInsideModels("/etc/passwd"))
        assertFalse(assets.isInsideModels(File(ctx.filesDir, "models/../motions/a.vmd").path))
    }
}
