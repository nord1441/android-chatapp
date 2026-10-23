package uk.nordtek.characterchat.importer

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** No `.pmx` file was found in the imported tree. */
class NoPmxFoundException : IllegalStateException("No .pmx file found in the imported tree")

/** The source is larger than the allowed size (a single file or the whole tree). */
class ImportTooLargeException : IOException("Import exceeds the size limit")

/**
 * Copies user-picked model assets (SAF tree or single file) into app-private storage,
 * preserving relative directory structure so PMX texture references resolve correctly.
 *
 * Path-traversal safety: every resolved destination path is checked to be strictly
 * contained within the declared destination root. Any entry whose name would escape
 * the root (e.g. `..`, `../evil.png`, `/etc/passwd`) throws [IllegalArgumentException].
 */
class AssetImporter(private val context: Context) {

    /**
     * Recursively copies [tree] into `filesDir/models/<destName>/`, preserving relative
     * directory structure. Returns the absolute path of the first `.pmx` file found.
     *
     * @throws IllegalArgumentException if a node name would place the entry outside
     *   the destination root (path-traversal / absolute-path attack).
     * @throws IllegalStateException if no `.pmx` file is present in the tree.
     */
    fun importModelTree(
        tree: FileNode,
        destName: String,
        maxFiles: Int = DEFAULT_MAX_FILES,
        maxTotalBytes: Long = DEFAULT_MAX_TREE_BYTES,
        checkpoint: () -> Unit = {},
    ): String {
        require(destName.isNotBlank() && !destName.contains('/') && !destName.contains('\\') && destName != "..") {
            "Invalid destName (must be a single non-empty path component, no separators or '..'): $destName"
        }
        val destRoot = File(context.filesDir, "models/$destName")
        val existedBefore = destRoot.exists()
        destRoot.mkdirs()

        var pmxPath: String? = null
        var files = 0
        var total = 0L

        fun copyNode(node: FileNode, currentDest: File) {
            for (child in node.children()) {
                checkpoint()
                // Safety: reject any name containing path separators or traversal segments.
                val childName = child.name
                checkContainment(childName, currentDest, destRoot)

                // After the check we use only the last path component (no separators
                // can survive since checkContainment already rejected them).
                val target = File(currentDest, childName)

                if (child.isDir) {
                    target.mkdirs()
                    copyNode(child, target)
                } else {
                    if (++files > maxFiles) throw ImportTooLargeException()
                    target.parentFile?.mkdirs()
                    child.openStream().use { input ->
                        target.outputStream().use { output ->
                            total += copyLimited(input, output, maxTotalBytes - total, checkpoint)
                        }
                    }
                    if (pmxPath == null && childName.endsWith(".pmx", ignoreCase = true)) {
                        pmxPath = target.absolutePath
                    }
                }
            }
        }

        try {
            copyNode(tree, destRoot)
            return pmxPath ?: throw NoPmxFoundException()
        } catch (t: Throwable) {
            // Never leave a half-copied model directory behind (failure or cancellation).
            if (!existedBefore) destRoot.deleteRecursively()
            throw t
        }
    }

    /**
     * Copies a single SAF file identified by [uri] into `filesDir/<destSubdir>/<fileName>`.
     * Returns the absolute path of the copied file.
     */
    fun importFile(
        uri: Uri,
        destSubdir: String,
        fileName: String,
        maxBytes: Long = Long.MAX_VALUE,
        checkpoint: () -> Unit = {},
    ): String {
        require(!fileName.contains('/') && !fileName.contains('\\') && fileName != ".." && !fileName.startsWith("/")) {
            "Invalid fileName: $fileName"
        }
        val destDir = File(context.filesDir, destSubdir)
        destDir.mkdirs()
        val destFile = File(destDir, fileName)
        // Copy to a sibling temp file and rename: a failed or cancelled import never leaves a partial file, and an
        // existing file of the same name stays intact until the new one is complete.
        val part = File(destDir, "$fileName.part")
        try {
            val input = context.contentResolver.openInputStream(uri) ?: throw IllegalStateException("Cannot open URI: $uri")
            input.use { src -> part.outputStream().use { out -> copyLimited(src, out, maxBytes, checkpoint) } }
            if (!part.renameTo(destFile)) {
                destFile.delete()
                if (!part.renameTo(destFile)) throw IOException("Cannot move imported file into place")
            }
        } catch (t: Throwable) {
            part.delete()
            throw t
        }
        return destFile.absolutePath
    }

    // ---------------------------------------------------------------------------
    // Internal helpers
    // ---------------------------------------------------------------------------

    /** Copies at most [limit] bytes (more -> [ImportTooLargeException]); calls [checkpoint] per chunk. Returns bytes copied. */
    private fun copyLimited(input: InputStream, output: OutputStream, limit: Long, checkpoint: () -> Unit): Long {
        val buf = ByteArray(64 * 1024)
        var copied = 0L
        while (true) {
            checkpoint()
            val n = input.read(buf)
            if (n < 0) return copied
            copied += n
            if (copied > limit) throw ImportTooLargeException()
            output.write(buf, 0, n)
        }
    }

    companion object {
        const val DEFAULT_MAX_FILES = 5_000
        const val DEFAULT_MAX_TREE_BYTES = 1_500L * 1024 * 1024
    }

    /**
     * Verifies that resolving [entryName] inside [currentDest] stays within [destRoot].
     * Rejects names that contain `/`, `\`, are an absolute path, or are `..`.
     *
     * @throws IllegalArgumentException if the resolved path escapes [destRoot].
     */
    private fun checkContainment(entryName: String, currentDest: File, destRoot: File) {
        // Reject any name that contains a separator or looks like an absolute path.
        require(
            !entryName.contains('/') &&
            !entryName.contains('\\') &&
            !entryName.startsWith("/") &&
            entryName != ".."
        ) {
            "Unsafe entry name rejected (path traversal / absolute path): $entryName"
        }

        // Double-check: canonical resolved path must start with destRoot's canonical path.
        val resolved = File(currentDest, entryName).canonicalFile
        val rootCanonical = destRoot.canonicalFile
        require(resolved.path.startsWith(rootCanonical.path + File.separator) ||
                resolved.path == rootCanonical.path) {
            "Entry resolves outside destination root: $resolved"
        }
    }
}
