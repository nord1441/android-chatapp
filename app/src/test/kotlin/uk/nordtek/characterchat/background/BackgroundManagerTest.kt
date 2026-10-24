package uk.nordtek.characterchat.background

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import org.robolectric.Shadows.shadowOf
import android.provider.OpenableColumns
import org.robolectric.Robolectric
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.character.AssetError
import uk.nordtek.characterchat.character.AssetImportException
import uk.nordtek.characterchat.data.BackgroundSetting
import uk.nordtek.characterchat.data.SettingsStore
import uk.nordtek.characterchat.data.settingsCorruptionHandler
import uk.nordtek.characterchat.importer.AssetImporter
import java.io.File

@RunWith(RobolectricTestRunner::class)
class BackgroundManagerTest {
    @get:Rule val tmp = TemporaryFolder()
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private lateinit var scope: CoroutineScope
    private lateinit var settings: SettingsStore
    private lateinit var mgr: BackgroundManager
    private var token = 0

    @Before fun setUp() {
        entries.clear()
        Robolectric.buildContentProvider(FakeDocs::class.java).create("bg.test")
        scope = CoroutineScope(Dispatchers.IO)
        settings = SettingsStore(PreferenceDataStoreFactory.create(corruptionHandler = settingsCorruptionHandler, scope = scope) { File(tmp.newFolder(), "s.preferences_pb") })
        mgr = BackgroundManager(ctx, AssetImporter(ctx), settings, Dispatchers.IO, newToken = { "k${token++}" })
    }

    @After fun tearDown() = scope.cancel()

    /** A content provider stand-in for the SAF document provider: MIME type, optional declared size, file contents. */
    class FakeDocs : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri): String? = entries[uri.lastPathSegment]?.mime
        override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? {
            val e = entries[uri.lastPathSegment] ?: return null
            return MatrixCursor(arrayOf(OpenableColumns.SIZE)).also { it.addRow(arrayOf<Any?>(e.declaredSize ?: e.file.length())) }
        }
        override fun insert(uri: Uri, v: ContentValues?): Uri? = null
        override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
    }
    private class Entry(val file: File, val mime: String?, val declaredSize: Long?)

    private fun pick(name: String, mime: String?, content: String = "data", declaredSize: Long? = null): Uri {
        val f = tmp.newFile(name).also { it.writeText(content) }
        entries[name] = Entry(f, mime, declaredSize)
        val uri = Uri.parse("content://bg.test/doc/$name")
        shadowOf(ctx.contentResolver).registerInputStream(uri, f.inputStream()) // Robolectric cannot close a real ParcelFileDescriptor on this JDK
        return uri
    }

    private companion object { val entries = HashMap<String, Entry>() }

    private fun bgDir() = File(ctx.filesDir, "backgrounds")

    @Test fun typeFollowsTheMimeType() = runBlocking {
        val img = mgr.setFromUri(pick("a.jpg", "image/jpeg"))
        assertEquals(BackgroundType.IMAGE, img.type)
        assertTrue(img.path.endsWith("bg-k0.jpg"))
        val vid = mgr.setFromUri(pick("a.mp4", "video/mp4"))
        assertEquals(BackgroundType.VIDEO, vid.type)
        assertEquals(vid, settings.background.first())
    }

    @Test fun replacingDeletesTheOldFileOnlyAfterTheSettingIsStored() = runBlocking {
        val first = mgr.setFromUri(pick("a.png", "image/png"))
        assertTrue(File(first.path).exists())
        val second = mgr.setFromUri(pick("b.png", "image/png"))
        assertFalse(File(first.path).exists())
        assertTrue(File(second.path).exists())
        assertEquals(second, settings.background.first())
        assertEquals(1, bgDir().list()!!.size)
    }

    @Test fun anUnreadableSourceKeepsTheCurrentBackground() = runBlocking {
        val cur = mgr.setFromUri(pick("a.png", "image/png"))
        try { mgr.setFromUri(Uri.parse("content://bg.test/doc/missing.png")); fail() } catch (e: AssetImportException) { assertEquals(AssetError.IO, e.error) }
        assertEquals(cur, settings.background.first())
        assertTrue(File(cur.path).exists())
        assertEquals(1, bgDir().list()!!.size)
    }

    @Test fun nonMediaMimeIsUnsupported() = runBlocking {
        try { mgr.setFromUri(pick("a.pdf", "application/pdf")); fail() } catch (e: AssetImportException) { assertEquals(AssetError.UNSUPPORTED, e.error) }
        assertEquals(null, settings.background.first())
    }

    @Test fun unknownMimeIsTreatedAsImage() = runBlocking {
        assertEquals(BackgroundType.IMAGE, mgr.setFromUri(pick("a.dat", null)).type)
    }

    @Test fun declaredSizeOverTheLimitIsRejectedBeforeCopying() = runBlocking {
        val img = pick("big.png", "image/png", declaredSize = BackgroundManager.MAX_IMAGE_BYTES + 1)
        try { mgr.setFromUri(img); fail() } catch (e: AssetImportException) { assertEquals(AssetError.TOO_LARGE, e.error) }
        assertTrue(bgDir().list().orEmpty().isEmpty())
        assertEquals(null, settings.background.first())
    }

    @Test fun actualSizeOverTheLimitIsRejectedWhileCopyingEvenWhenTheDeclaredSizeLies() = runBlocking {
        val uri = pick("big.png", "image/png", declaredSize = 10)
        java.io.RandomAccessFile(entries.getValue("big.png").file, "rw").use { it.setLength(BackgroundManager.MAX_IMAGE_BYTES + 1) }
        try { mgr.setFromUri(uri); fail() } catch (e: AssetImportException) { assertEquals(AssetError.TOO_LARGE, e.error) }
        assertTrue(bgDir().list().orEmpty().isEmpty())
    }

    @Test fun videoMayBeLargerThanAnImage() = runBlocking {
        val uri = pick("v.mp4", "video/mp4", declaredSize = BackgroundManager.MAX_IMAGE_BYTES + 1)
        java.io.RandomAccessFile(entries.getValue("v.mp4").file, "rw").use { it.setLength(BackgroundManager.MAX_IMAGE_BYTES + 1) }
        assertEquals(BackgroundType.VIDEO, mgr.setFromUri(uri).type)
        val huge = pick("h.mp4", "video/mp4", declaredSize = BackgroundManager.MAX_VIDEO_BYTES + 1)
        try { mgr.setFromUri(huge); fail() } catch (e: AssetImportException) { assertEquals(AssetError.TOO_LARGE, e.error) }
    }

    @Test fun resetWritesAndSetsTheDefaultGradient() = runBlocking {
        val custom = mgr.setFromUri(pick("a.png", "image/png"))
        val d = mgr.reset()
        assertEquals(File(bgDir(), "default.png").absolutePath, d.path)
        assertEquals(BackgroundType.IMAGE, d.type)
        assertTrue(File(d.path).length() > 0)
        assertFalse(File(custom.path).exists())
        assertEquals(d, settings.background.first())
        // idempotent, and picking again later must NOT delete the default file
        assertEquals(d, mgr.reset())
        val again = mgr.setFromUri(pick("b.png", "image/png"))
        assertTrue(File(d.path).exists())
        assertNotNull(again)
    }

    @Test fun mimeLessVideoIsDetectedByFileName() = runBlocking {
        val v = mgr.setFromUri(pick("clip.MP4", null))
        assertEquals(BackgroundType.VIDEO, v.type)
        assertTrue(v.path.endsWith(".mp4"))
        val i = mgr.setFromUri(pick("pic.png", null))
        assertEquals(BackgroundType.IMAGE, i.type)
        assertTrue(i.path.endsWith(".png"))
        val u = mgr.setFromUri(pick("mystery", null))
        assertEquals(BackgroundType.IMAGE, u.type)
    }

    @Test fun foreignOldPathsAreNeverDeleted() = runBlocking {
        val foreign = tmp.newFile("foreign.png")
        settings.setBackground(BackgroundSetting(foreign.absolutePath, BackgroundType.IMAGE))
        mgr.setFromUri(pick("a.png", "image/png"))
        assertTrue(foreign.exists())
    }

    @Test fun extensions() {
        assertEquals("jpg", BackgroundManager.extensionFor("image/JPEG", BackgroundType.IMAGE))
        assertEquals("mp4", BackgroundManager.extensionFor("video/quicktime", BackgroundType.VIDEO))
        assertEquals("img", BackgroundManager.extensionFor("image/x-weird/../..", BackgroundType.IMAGE))
    }

    // ---- fix round 1: cancellation safety and sweep -------------------------------------------------------------

    private fun slowStream(started: java.util.concurrent.CountDownLatch) = object : java.io.InputStream() {
        override fun read(): Int = 0
        override fun read(b: ByteArray, off: Int, len: Int): Int { started.countDown(); Thread.sleep(40); return minOf(len, 1024) }
    }

    @Test fun cancelMidCopyRemovesThePartialFileAndLeavesTheSettingAlone() = runBlocking {
        val cur = mgr.setFromUri(pick("a.png", "image/png"))
        val uri = pick("slow.png", "image/png")
        val started = java.util.concurrent.CountDownLatch(1)
        shadowOf(ctx.contentResolver).registerInputStream(uri, slowStream(started))
        val job = scope.launch { mgr.setFromUri(uri) }
        started.await()
        job.cancelAndJoin()
        assertEquals(cur, settings.background.first())
        assertEquals(listOf(File(cur.path).name), bgDir().list()!!.toList()) // no .part, no new file
    }

    @Test fun cancelDuringCommitStillEndsConsistent() = runBlocking {
        val cur = mgr.setFromUri(pick("a.png", "image/png"))
        lateinit var job: kotlinx.coroutines.Job
        val m = BackgroundManager(ctx, AssetImporter(ctx), settings, Dispatchers.IO, newToken = { "c${token++}" }, beforeCommit = { job.cancel() })
        job = scope.launch { m.setFromUri(pick("b.png", "image/png")) }
        job.join()
        val now = settings.background.first()!!
        assertTrue("setting points at an existing file", File(now.path).exists())
        assertFalse("old file removed once the new setting is stored", File(cur.path).exists())
        assertEquals(1, bgDir().list()!!.size)
    }

    @Test fun backgroundSweepKeepsCurrentAndDefaultAndYoungFilesAndRemovesOldOrphansAndStaleParts() = runBlocking {
        val t = 1_800_000_000_000L; val oldT = t - 48L * 3600_000; val youngT = t - 3600_000L
        val m = BackgroundManager(ctx, AssetImporter(ctx), settings, Dispatchers.IO, nowMs = { t })
        fun f(n: String, mt: Long) = File(bgDir().also { it.mkdirs() }, n).also { it.writeText("x"); it.setLastModified(mt) }
        val current = f("bg-cur.png", oldT); val def = f("default.png", oldT)
        val orphan = f("bg-orphan.png", oldT); val youngOrphan = f("bg-young.png", youngT)
        val stale = f("bg-x.png.part", oldT); val youngPart = f("bg-y.png.part", youngT)
        settings.setBackground(BackgroundSetting(current.absolutePath, BackgroundType.IMAGE))
        m.sweepOrphans()
        assertTrue(current.exists() && def.exists() && youngOrphan.exists() && youngPart.exists())
        assertFalse(orphan.exists()); assertFalse(stale.exists())
    }
}
