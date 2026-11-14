package uk.nordtek.characterchat.card

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

/** Opens a card. [open] validates the footer and reads `card.json`; entries are then read sequentially. */
class CardReader private constructor(private val source: RandomAccessSource, private val payloadStart: Long, private val payloadLength: Long, val manifest: CardManifest) {

    /** Calls [action] for every payload entry except `card.json`, in file order. [data] is valid only inside the call. */
    fun forEachEntry(action: (path: String, data: InputStream) -> Unit) {
        payload().use { zip ->
            guarded {
                var e = zip.nextEntry
                while (e != null) {
                    if (e.name != CardFormat.MANIFEST) action(e.name, NonClosing(zip)) // directories too: an honest card has none, the importer rejects them
                    e = zip.nextEntry
                }
            }
        }
    }

    private fun payload() = ZipInputStream(Limited(source.openAt(payloadStart), payloadLength))

    companion object {
        /** [CardError.NOT_A_CARD] when the footer, payload or `card.json` is not what this app wrote. */
        fun open(source: RandomAccessSource): CardReader {
            val size = source.size
            if (size < CardFormat.FOOTER_SIZE) throw CardException(CardError.NOT_A_CARD)
            val footer = try {
                source.openAt(size - CardFormat.FOOTER_SIZE).use { it.readNBytes(CardFormat.FOOTER_SIZE) }
            } catch (e: IOException) {
                throw CardException(CardError.IO, e)
            }
            val length = CardFormat.payloadLength(footer) ?: throw CardException(CardError.NOT_A_CARD)
            if (length <= 0 || length > size - CardFormat.FOOTER_SIZE) throw CardException(CardError.NOT_A_CARD)
            val start = size - CardFormat.FOOTER_SIZE - length
            val manifest = ZipInputStream(Limited(source.openAt(start), length)).use { zip ->
                guarded {
                    val first = zip.nextEntry
                    if (first == null || first.name != CardFormat.MANIFEST) throw CardException(CardError.NOT_A_CARD)
                    CardManifest.decode(zip.readNBytes(MAX_MANIFEST_BYTES + 1).also {
                        if (it.size > MAX_MANIFEST_BYTES) throw CardException(CardError.NOT_A_CARD)
                    })
                }
            }
            return CardReader(source, start, length, manifest)
        }

        private const val MAX_MANIFEST_BYTES = 1 shl 20
    }
}

private fun <T> guarded(block: () -> T): T = try {
    block()
} catch (e: CardException) {
    throw e
} catch (e: ZipException) {
    throw CardException(CardError.NOT_A_CARD, e)
} catch (e: IOException) {
    throw CardException(e.toCardError(), e)
}

private class NonClosing(input: InputStream) : FilterInputStream(input) {
    override fun close() = Unit
}

/** At most [limit] bytes of [input]; closing closes [input]. */
private class Limited(input: InputStream, private var left: Long) : FilterInputStream(input) {
    override fun read(): Int {
        if (left <= 0) return -1
        val b = super.read()
        if (b >= 0) left--
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (left <= 0) return -1
        val n = super.read(b, off, minOf(len.toLong(), left).toInt())
        if (n > 0) left -= n
        return n
    }
}
