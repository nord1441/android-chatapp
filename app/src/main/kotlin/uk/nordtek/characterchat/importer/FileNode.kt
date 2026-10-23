package uk.nordtek.characterchat.importer

import java.io.InputStream

/**
 * Platform-agnostic abstraction over a file/directory entry.
 *
 * Production code wraps [androidx.documentfile.provider.DocumentFile] via [DocumentFileNode].
 * Test code wraps [java.io.File] directly — no SAF required in unit tests.
 */
interface FileNode {
    val name: String
    val isDir: Boolean
    fun children(): List<FileNode>
    fun openStream(): InputStream
}
