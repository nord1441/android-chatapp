package uk.nordtek.characterchat.card

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.character.Transform
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

@RunWith(RobolectricTestRunner::class)
class CardDocumentsTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private val resolver get() = ApplicationProvider.getApplicationContext<Context>().contentResolver
    private val uri: Uri = Uri.parse("content://cards/1")

    /** Runs every dispatched block on a fresh thread and remembers that it was used. */
    private class ThreadDispatcher : CoroutineDispatcher() {
        val used = AtomicInteger()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            used.incrementAndGet(); Thread(block, "io-test").start()
        }
    }

    private val io = ThreadDispatcher()
    private var pictureThread: String? = null

    @Before
    fun setUp() {
        filesDir = tmp.newFolder("files"); cacheDir = tmp.newFolder("cache")
    }

    private fun service() = CardService(
        exporter = CardExporter(filesDir), importer = CardImporter(filesDir),
        picture = { pictureThread = Thread.currentThread().name; byteArrayOf(0x89.toByte(), 80, 78, 71) },
        save = { 1L }, releaseAssets = {}, awaitIdle = {}, io = io,
    )

    private fun docs(max: Long = CardLimits.CARD_MAX_BYTES) = CardDocuments(resolver, cacheDir, service(), io, max)

    private fun cardBytes(): ByteArray {
        val m = CardManifest(CardFormat.VERSION, "理佐", "p", 0f, 0f, 1f, 0f, null, emptyList(), emptyMap())
        return ByteArrayOutputStream().also { CardWriter.write(byteArrayOf(0x89.toByte(), 80, 78, 71, 1), m, emptyList(), it) }.toByteArray()
    }

    @Test
    fun aProviderWithoutDescriptorsIsCopiedToATempFileAndImported() = runBlocking {
        shadowOf(resolver).registerInputStream(uri, ByteArrayInputStream(cardBytes()))
        assertEquals(1L, docs().import(uri))
        assertTrue("the file work runs on the io dispatcher, not on the caller", io.used.get() > 0)
        assertEquals(emptyList<File>(), cacheDir.listFiles()!!.toList()) // the temp copy is gone
    }

    private class Endless(val reads: AtomicInteger = AtomicInteger()) : InputStream() {
        override fun read(): Int { reads.incrementAndGet(); return 0 }
        override fun read(b: ByteArray, off: Int, len: Int): Int { reads.incrementAndGet(); java.util.Arrays.fill(b, off, off + len, 0); return len }
    }

    @Test
    fun anEndlessStreamStopsAtTheLimitAndLeavesNoTempFile() = runBlocking {
        shadowOf(resolver).registerInputStream(uri, Endless())
        try { docs(max = 100_000).import(uri); fail() } catch (e: CardException) { assertEquals(CardError.TOO_LARGE, e.error) }
        assertEquals(emptyList<File>(), cacheDir.listFiles()!!.toList())
    }

    @Test
    fun cancellingTheImportStopsTheCopyAndLeavesNoTempFile() = runBlocking {
        val stream = Endless()
        shadowOf(resolver).registerInputStream(uri, stream)
        val job: Job = launch(Dispatchers.Default) { docs().import(uri) }
        while (stream.reads.get() < 5) yield()
        job.cancelAndJoin()
        val after = stream.reads.get()
        Thread.sleep(50)
        assertTrue("copy must stop soon after cancellation", stream.reads.get() - after < 100)
        assertEquals(emptyList<File>(), cacheDir.listFiles()!!.toList())
    }

    @Test
    fun exportRunsOnTheIoDispatcherAndReportsAnUnwritableTargetAsIo() = runBlocking {
        val c = Character(1, "x", null, "", emptyList(), emptyMap(), Transform(0f, 0f, 1f, 0f))
        try { docs().export(c, Uri.parse("content://cards/none")) } catch (e: CardException) { assertEquals(CardError.IO, e.error) }
        assertTrue(io.used.get() > 0)
    }
}
