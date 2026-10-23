package uk.nordtek.characterchat.importer

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import java.io.InputStream

/**
 * [FileNode] adapter that wraps an [androidx.documentfile.provider.DocumentFile].
 *
 * Used in production to bridge the SAF [DocumentFile] tree into [AssetImporter].
 */
class DocumentFileNode(
    private val doc: DocumentFile,
    private val context: Context
) : FileNode {

    override val name: String
        get() = doc.name ?: ""

    override val isDir: Boolean
        get() = doc.isDirectory

    override fun children(): List<FileNode> =
        doc.listFiles().map { DocumentFileNode(it, context) }

    override fun openStream(): InputStream =
        context.contentResolver.openInputStream(doc.uri)
            ?: throw IllegalStateException("Cannot open stream for ${doc.uri}")
}
