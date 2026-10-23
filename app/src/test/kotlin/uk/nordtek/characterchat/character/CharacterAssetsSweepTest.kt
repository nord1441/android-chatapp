package uk.nordtek.characterchat.character

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.data.AppDatabase
import uk.nordtek.characterchat.data.CharacterEntity
import uk.nordtek.characterchat.data.SettingsStore
import uk.nordtek.characterchat.data.settingsCorruptionHandler
import uk.nordtek.characterchat.importer.AssetImporter
import uk.nordtek.characterchat.importer.FileNode
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
class CharacterAssetsSweepTest {
    @get:Rule val tmp = TemporaryFolder()
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: AppDatabase
    private lateinit var repo: CharacterRepository
    private lateinit var scope: CoroutineScope
    private lateinit var settings: SettingsStore
    private val now = 1_800_000_000_000L
    private val old = now - 48L * 3600_000
    private val young = now - 3600_000L
    private var hook: suspend () -> Unit = {}

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).allowMainThreadQueries().build()
        repo = CharacterRepository(db.characterDao())
        scope = CoroutineScope(Dispatchers.IO)
        settings = SettingsStore(PreferenceDataStoreFactory.create(corruptionHandler = settingsCorruptionHandler, scope = scope) { File(tmp.newFolder(), "s.preferences_pb") })
    }

    @After fun tearDown() { db.close(); scope.cancel() }

    private fun assets() = CharacterAssets(ctx, AssetImporter(ctx), Dispatchers.IO, repo, settings, nowMs = { now }, sweepHook = { hook() })

    private fun file(rel: String, mtime: Long): File = File(ctx.filesDir, rel).also {
        it.parentFile!!.mkdirs(); it.writeText("x"); it.setLastModified(mtime)
        if (rel.startsWith("models/")) File(ctx.filesDir, rel.substringBeforeLast('/')).setLastModified(mtime)
    }

    private suspend fun row(model: String?, idleJson: String, emotionJson: String) {
        db.characterDao().upsert(CharacterEntity(0, "c", model, "p", idleJson, emotionJson, 0f, 0f, 1f, 0f))
    }

    @Test fun trueOldOrphansAreDeletedButReferencedAndYoungEntriesStay() = runBlocking {
        val model = file("models/ref/a.pmx", old); val idle = file("motions/idle.vmd", old); val act = file("motions/act.vmd", old)
        val orphanM = file("models/orph/a.pmx", old); val orphanV = file("motions/orph.vmd", old)
        val youngM = file("models/new/a.pmx", young); val youngV = file("motions/young.vmd", young)
        row(model.absolutePath, """["${idle.absolutePath}"]""", """{"joy":{"morphs":[],"actionVmd":"${act.absolutePath}"}}""")
        assets().sweepOrphans()
        assertTrue(model.exists() && idle.exists() && act.exists())
        assertFalse(orphanM.parentFile!!.exists()); assertFalse(orphanV.exists())
        assertTrue(youngM.exists() && youngV.exists())
    }

    @Test fun undecodableIdleJsonAbortsTheSweep() = runBlocking {
        val victim = file("motions/precious.vmd", old); val orphan = file("motions/orph.vmd", old)
        row(null, "{not json", "{}")
        assets().sweepOrphans()
        assertTrue(victim.exists()); assertTrue(orphan.exists())
    }

    @Test fun unknownEmotionTagAbortsTheSweep() = runBlocking {
        val act = file("motions/act.vmd", old)
        row(null, "[]", """{"renamed_tag":{"morphs":[],"actionVmd":"${act.absolutePath}"}}""")
        assets().sweepOrphans()
        assertTrue(act.exists())
    }

    @Test fun noCharactersButFilesSkipsTheSweep() = runBlocking {
        val f = file("motions/a.vmd", old); val m = file("models/x/a.pmx", old)
        assets().sweepOrphans()
        assertTrue(f.exists() && m.exists())
    }

    @Test fun releaseAssetsAlsoDeletesNothingWhenARowIsUndecodable() = runBlocking {
        val f = file("motions/a.vmd", old)
        row(null, "garbage", "{}")
        assets().releaseAssets(listOf(f.absolutePath))
        assertTrue(f.exists())
    }

    @Test fun anImportStartedDuringTheSweepWaitsAndItsDirectorySurvives() = runBlocking {
        file("motions/ref.vmd", old).let { row(null, """["${it.absolutePath}"]""", "{}") }
        val orphan = file("models/orph/a.pmx", old)
        val inSweep = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        hook = { inSweep.complete(Unit); release.await() }
        val a = assets()
        val sweep = scope.launch { a.sweepOrphans() }
        inSweep.await()
        val touched = AtomicBoolean(false)
        val tree = object : FileNode {
            override val name = "r"; override val isDir = true
            override fun children(): List<FileNode> {
                touched.set(true)
                return listOf(object : FileNode {
                    override val name = "m.pmx"; override val isDir = false
                    override fun children() = emptyList<FileNode>()
                    override fun openStream(): InputStream = "x".byteInputStream()
                })
            }
            override fun openStream(): InputStream = throw IllegalStateException()
        }
        val imp = scope.launch { a.importModel(tree) }
        delay(300)
        assertFalse("import must wait for the sweep", touched.get())
        release.complete(Unit)
        withTimeout(10_000) { sweep.join(); imp.join() }
        assertTrue(touched.get())
        assertFalse(orphan.parentFile!!.exists())
        val dirs = File(ctx.filesDir, "models").list()!!.toList()
        assertEquals(1, dirs.size)
        assertTrue(File(ctx.filesDir, "models/${dirs[0]}/m.pmx").exists())
    }
}
