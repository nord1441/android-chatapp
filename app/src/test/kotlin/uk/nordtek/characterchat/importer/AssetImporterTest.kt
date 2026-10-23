package uk.nordtek.characterchat.importer

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.io.InputStream

@RunWith(RobolectricTestRunner::class)
class AssetImporterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ---------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------

    /** Build a temp dir tree from relative path strings and return a FileNode root. */
    private fun fakeTree(vararg paths: String): FileNode {
        val root = tmp.newFolder("src_tree")
        for (path in paths) {
            val f = File(root, path)
            f.parentFile?.mkdirs()
            f.writeText("data:$path")
        }
        return fileNodeOf(root)
    }

    private fun fileNodeOf(f: File): FileNode = object : FileNode {
        override val name: String get() = f.name
        override val isDir: Boolean get() = f.isDirectory
        override fun children(): List<FileNode> =
            (f.listFiles() ?: emptyArray()).sorted().map { fileNodeOf(it) }
        override fun openStream(): InputStream = f.inputStream()
    }

    // ---------------------------------------------------------------------------
    // Tests
    // ---------------------------------------------------------------------------

    @Test
    fun copiesTreePreservingStructure() {
        val importer = AssetImporter(RuntimeEnvironment.getApplication())
        val src = fakeTree("m.pmx", "tex/face.png", "tex/髪.png")
        val pmx = importer.importModelTree(src, "modelA")
        val base = File(RuntimeEnvironment.getApplication().filesDir, "models/modelA")
        assertTrue("m.pmx copied", File(base, "m.pmx").exists())
        assertTrue("tex/face.png copied", File(base, "tex/face.png").exists())
        assertTrue("tex/髪.png copied", File(base, "tex/髪.png").exists())
        assertEquals(File(base, "m.pmx").absolutePath, pmx)
    }

    @Test
    fun copiedFilesHaveCorrectContent() {
        val importer = AssetImporter(RuntimeEnvironment.getApplication())
        val src = fakeTree("model.pmx", "tex/body.png")
        importer.importModelTree(src, "modelB")
        val base = File(RuntimeEnvironment.getApplication().filesDir, "models/modelB")
        assertEquals("data:model.pmx", File(base, "model.pmx").readText())
        assertEquals("data:tex/body.png", File(base, "tex/body.png").readText())
    }

    @Test
    fun returnsPmxAbsolutePath() {
        val importer = AssetImporter(RuntimeEnvironment.getApplication())
        val src = fakeTree("char.pmx", "tex/skin.png")
        val pmxPath = importer.importModelTree(src, "modelC")
        val base = File(RuntimeEnvironment.getApplication().filesDir, "models/modelC")
        assertEquals(File(base, "char.pmx").absolutePath, pmxPath)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsTraversalNodeName() {
        val importer = AssetImporter(RuntimeEnvironment.getApplication())
        // Build a tree that contains a node named ".."
        // (A real filesystem won't allow a file literally named "..", so we create
        // a custom FileNode that reports the dangerous name without touching disk.)
        val evilLeaf = object : FileNode {
            override val name: String get() = "../evil.txt"
            override val isDir: Boolean get() = false
            override fun children(): List<FileNode> = emptyList()
            override fun openStream(): InputStream = "evil".byteInputStream()
        }
        val root = object : FileNode {
            override val name: String get() = "root"
            override val isDir: Boolean get() = true
            override fun children(): List<FileNode> = listOf(evilLeaf)
            override fun openStream(): InputStream = "".byteInputStream()
        }
        // Should throw IllegalArgumentException due to path traversal
        importer.importModelTree(root, "modelEvil")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsDotDotDestName() {
        val importer = AssetImporter(RuntimeEnvironment.getApplication())
        val src = fakeTree("m.pmx")
        // destName of ".." must be rejected before any filesystem access
        importer.importModelTree(src, "..")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsSlashInDestName() {
        val importer = AssetImporter(RuntimeEnvironment.getApplication())
        val src = fakeTree("m.pmx")
        // destName containing a path separator must be rejected
        importer.importModelTree(src, "a/b")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsBlankDestName() {
        val importer = AssetImporter(RuntimeEnvironment.getApplication())
        val src = fakeTree("m.pmx")
        importer.importModelTree(src, "  ")
    }

    @Test
    fun skipsOrRejectsAbsoluteNamedNode() {
        val importer = AssetImporter(RuntimeEnvironment.getApplication())
        val absoluteLeaf = object : FileNode {
            override val name: String get() = "/etc/passwd"
            override val isDir: Boolean get() = false
            override fun children(): List<FileNode> = emptyList()
            override fun openStream(): InputStream = "evil".byteInputStream()
        }
        val safeLeaf = object : FileNode {
            override val name: String get() = "safe.pmx"
            override val isDir: Boolean get() = false
            override fun children(): List<FileNode> = emptyList()
            override fun openStream(): InputStream = "pmxdata".byteInputStream()
        }
        val root = object : FileNode {
            override val name: String get() = "root"
            override val isDir: Boolean get() = true
            override fun children(): List<FileNode> = listOf(absoluteLeaf, safeLeaf)
            override fun openStream(): InputStream = "".byteInputStream()
        }
        // Either throws or skips — either way the absolute-named file must NOT be written
        // outside the dest dir. We check that /etc/passwd was NOT modified.
        val etcPasswd = File("/etc/passwd")
        val sizeBefore = if (etcPasswd.exists()) etcPasswd.length() else -1L
        try {
            importer.importModelTree(root, "modelAbsolute")
        } catch (_: IllegalArgumentException) { /* acceptable */ }
        val sizeAfter = if (etcPasswd.exists()) etcPasswd.length() else -1L
        assertEquals("absolute-named node must not escape dest", sizeBefore, sizeAfter)
    }
}
