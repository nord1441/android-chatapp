package uk.nordtek.characterchat.importer

import android.content.Context
import android.net.Uri
import java.io.File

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
    fun importModelTree(tree: FileNode, destName: String): String {
        require(destName.isNotBlank() && !destName.contains('/') && !destName.contains('\\') && destName != "..") {
            "Invalid destName (must be a single non-empty path component, no separators or '..'): $destName"
        }
        val destRoot = File(context.filesDir, "models/$destName")
        destRoot.mkdirs()

        var pmxPath: String? = null

        fun copyNode(node: FileNode, currentDest: File) {
            for (child in node.children()) {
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
                    target.parentFile?.mkdirs()
                    child.openStream().use { input ->
                        target.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                    if (pmxPath == null && childName.endsWith(".pmx", ignoreCase = true)) {
                        pmxPath = target.absolutePath
                    }
                }
            }
        }

        copyNode(tree, destRoot)

        return pmxPath
            ?: throw IllegalStateException("No .pmx file found in the imported tree")
    }

    /**
     * Copies a single SAF file identified by [uri] into `filesDir/<destSubdir>/<fileName>`.
     * Returns the absolute path of the copied file.
     */
    fun importFile(uri: Uri, destSubdir: String, fileName: String): String {
        require(!fileName.contains('/') && !fileName.contains('\\') && fileName != ".." && !fileName.startsWith("/")) {
            "Invalid fileName: $fileName"
        }
        val destDir = File(context.filesDir, destSubdir)
        destDir.mkdirs()
        val destFile = File(destDir, fileName)
        context.contentResolver.openInputStream(uri)?.use { input ->
            destFile.outputStream().use { output ->
                input.copyTo(output)
            }
        } ?: throw IllegalStateException("Cannot open URI: $uri")
        return destFile.absolutePath
    }

    // ---------------------------------------------------------------------------
    // Internal helpers
    // ---------------------------------------------------------------------------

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
