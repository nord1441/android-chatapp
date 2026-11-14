package uk.nordtek.characterchat.card

import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Fixed failure categories of card export / import. The UI maps them to fixed strings; exception texts never leave this layer. */
enum class CardError { NOT_A_CARD, UNSUPPORTED_VERSION, TOO_LARGE, NO_SPACE, IO, SNAPSHOT_FAILED }

class CardException(val error: CardError, cause: Throwable? = null) : Exception(error.name, cause)

/** A full disk is reported as such; every other I/O failure is [CardError.IO]. */
fun java.io.IOException.toCardError(): CardError = if (message.orEmpty().contains("No space left")) CardError.NO_SPACE else CardError.IO

/** Same limits on export and import. */
object CardLimits {
    const val MODEL_MAX_FILES = 5_000
    const val MODEL_MAX_BYTES = 1_500L * 1024 * 1024
    const val MOTION_MAX_BYTES = 64L * 1024 * 1024
    /** Idle motions (20) + one action per emotion (7) is the most a character uses; this leaves plenty of room. */
    const val MOTION_MAX_FILES = 100
    const val CARD_MAX_BYTES = 2L * 1024 * 1024 * 1024
}

/**
 * A card is `[PNG][ZIP payload][footer]`. The footer is the payload length (8 bytes, little endian) and [MAGIC]; the
 * reader finds the payload from the last [FOOTER_SIZE] bytes only.
 */
object CardFormat {
    const val VERSION = 1
    const val FOOTER_SIZE = 16
    val MAGIC: ByteArray = "CCCARD01".toByteArray(Charsets.US_ASCII)
    const val MANIFEST = "card.json"
    const val MODEL_DIR = "files/model/"
    const val MOTION_DIR = "files/motions/"

    fun footer(payloadLength: Long): ByteArray =
        ByteBuffer.allocate(FOOTER_SIZE).order(ByteOrder.LITTLE_ENDIAN).putLong(payloadLength).put(MAGIC).array()

    /** The payload length stored in [footer], or null when the magic is wrong. */
    fun payloadLength(footer: ByteArray): Long? {
        if (footer.size != FOOTER_SIZE) return null
        if (!footer.copyOfRange(8, FOOTER_SIZE).contentEquals(MAGIC)) return null
        return ByteBuffer.wrap(footer, 0, 8).order(ByteOrder.LITTLE_ENDIAN).long
    }
}

/** A seekable source of the card's bytes (a local file; a ParcelFileDescriptor in production). */
interface RandomAccessSource : Closeable {
    val size: Long

    /** A new stream positioned at [offset]. */
    fun openAt(offset: Long): InputStream
}

class FileSource(private val file: File) : RandomAccessSource {
    override val size: Long get() = file.length()

    override fun openAt(offset: Long): InputStream =
        FileInputStream(file).also { var left = offset; while (left > 0) { val n = it.skip(left); if (n <= 0) break; left -= n } }

    override fun close() = Unit
}
