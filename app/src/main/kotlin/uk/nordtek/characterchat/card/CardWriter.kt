package uk.nordtek.characterchat.card

import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** One file of the card's payload; [path] is the full ZIP entry name (e.g. `files/motions/0-idle.vmd`). */
class CardEntry(val path: String, val open: () -> InputStream)

object CardWriter {
    /** Writes [png], then the ZIP payload (`card.json` first, then [entries] in order), then the footer. Does not close [out]. */
    fun write(png: ByteArray, manifest: CardManifest, entries: List<CardEntry>, out: OutputStream) {
        out.write(png)
        val counting = CountingOutputStream(out)
        val zip = ZipOutputStream(counting)
        zip.setLevel(0) // textures and motions are already compressed; keep it streaming and fast
        zip.putNextEntry(ZipEntry(CardFormat.MANIFEST))
        zip.write(manifest.encode())
        zip.closeEntry()
        for (e in entries) {
            zip.putNextEntry(ZipEntry(e.path))
            e.open().use { it.copyTo(zip) }
            zip.closeEntry()
        }
        zip.finish() // not close(): the caller owns [out]
        out.write(CardFormat.footer(counting.count))
    }
}

private class CountingOutputStream(private val out: OutputStream) : OutputStream() {
    var count = 0L
        private set

    override fun write(b: Int) { out.write(b); count++ }
    override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); count += len }
    override fun flush() = out.flush()
}
