package uk.nordtek.characterchat.importer

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.coroutines.cancellation.CancellationException

@RunWith(RobolectricTestRunner::class)
class AssetImporterCleanupTest {
    @get:Rule val tmp = TemporaryFolder()
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val importer get() = AssetImporter(ctx)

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
    private fun ok(name: String, text: String = "x") = Leaf(name) { text.byteInputStream() }
    private fun models(dest: String) = File(ctx.filesDir, "models/$dest")

    @Test fun failureMidCopyRemovesTheWholeModelDirectory() {
        val tree = Dir("r", listOf(ok("a.pmx"), Dir("tex", listOf(ok("t1.png"), Leaf("t2.png") { throw IOException("boom") }))))
        try { importer.importModelTree(tree, "partial1"); fail() } catch (_: IOException) { }
        assertFalse(models("partial1").exists())
    }

    @Test fun traversalNameMidCopyRemovesTheDirectory() {
        val tree = Dir("r", listOf(ok("a.pmx"), ok("../evil.png")))
        try { importer.importModelTree(tree, "partial2"); fail() } catch (_: IllegalArgumentException) { }
        assertFalse(models("partial2").exists())
    }

    @Test fun noPmxRemovesTheDirectoryAndThrowsTheSpecificType() {
        try { importer.importModelTree(Dir("r", listOf(ok("a.png"))), "partial3"); fail() } catch (_: NoPmxFoundException) { }
        assertFalse(models("partial3").exists())
    }

    @Test fun cancellationThroughTheCheckpointRemovesTheDirectory() {
        var calls = 0
        val tree = Dir("r", listOf(ok("a.pmx"), ok("b.png"), ok("c.png")))
        try {
            importer.importModelTree(tree, "partial4", checkpoint = { if (++calls > 4) throw CancellationException("cancelled") })
            fail()
        } catch (_: CancellationException) { }
        assertFalse(models("partial4").exists())
    }

    @Test fun anExistingDirectoryIsNotDeletedByAFailedReimport() {
        importer.importModelTree(Dir("r", listOf(ok("a.pmx"))), "keep")
        try { importer.importModelTree(Dir("r", listOf(Leaf("x.png") { throw IOException() })), "keep"); fail() } catch (_: IOException) { }
        assertTrue(File(models("keep"), "a.pmx").exists())
    }

    @Test fun tooManyFilesAndTooManyBytesAreRejectedAndCleaned() {
        val many = Dir("r", listOf(ok("a.pmx"), ok("b"), ok("c")))
        try { importer.importModelTree(many, "lim1", maxFiles = 2); fail() } catch (_: ImportTooLargeException) { }
        assertFalse(models("lim1").exists())
        val big = Dir("r", listOf(ok("a.pmx", "12345"), ok("b", "12345")))
        try { importer.importModelTree(big, "lim2", maxTotalBytes = 8); fail() } catch (_: ImportTooLargeException) { }
        assertFalse(models("lim2").exists())
    }

    @Test fun importFileFailureLeavesNoPartialAndKeepsTheOldFile() {
        val src = tmp.newFile("a.bin").also { it.writeText("0123456789") }
        val dest = File(importer.importFile(Uri.fromFile(src), "motions", "m.vmd"))
        assertEquals("0123456789", dest.readText())
        src.writeText("abcdefghijklmnop")
        try { importer.importFile(Uri.fromFile(src), "motions", "m.vmd", maxBytes = 5); fail() } catch (_: ImportTooLargeException) { }
        assertEquals("0123456789", dest.readText())
        assertEquals(listOf("m.vmd"), dest.parentFile!!.list()!!.toList())
        // success replaces
        src.writeText("new")
        importer.importFile(Uri.fromFile(src), "motions", "m.vmd")
        assertEquals("new", dest.readText())
    }

    @Test fun importFileFromAMissingSourceFailsCleanly() {
        try { importer.importFile(Uri.fromFile(File(tmp.root, "nope")), "motions", "n.vmd"); fail() } catch (_: Exception) { }
        assertFalse(File(ctx.filesDir, "motions/n.vmd.part").exists())
        assertFalse(File(ctx.filesDir, "motions/n.vmd").exists())
    }
}
