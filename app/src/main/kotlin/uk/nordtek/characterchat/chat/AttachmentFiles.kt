package uk.nordtek.characterchat.chat

import java.io.File
import java.util.UUID

/** Photo files owned by chat messages. [path] is always a bare file name directly under [root]. */
interface AttachmentFiles {
    val root: File
    fun read(path: String): ByteArray
    /** Copies [path] to a new file and returns the new file name. */
    fun copy(path: String): String
    fun delete(path: String)
    fun list(): List<String>
    /** Epoch millis of the last modification (0 when the file does not exist). */
    fun lastModified(path: String): Long
}

class DirAttachmentFiles(override val root: File) : AttachmentFiles {
    private fun file(path: String): File {
        require(path.isNotEmpty() && path == File(path).name) { "Not a bare file name: $path" }
        return File(root, path)
    }

    override fun read(path: String): ByteArray = file(path).readBytes()

    override fun copy(path: String): String {
        val src = file(path)
        val ext = src.extension.let { if (it.isEmpty()) "" else ".$it" }
        val name = UUID.randomUUID().toString() + ext
        root.mkdirs()
        src.copyTo(File(root, name))
        return name
    }

    override fun delete(path: String) {
        file(path).delete()
    }

    override fun list(): List<String> = root.list()?.toList().orEmpty()

    override fun lastModified(path: String): Long = file(path).lastModified()
}
