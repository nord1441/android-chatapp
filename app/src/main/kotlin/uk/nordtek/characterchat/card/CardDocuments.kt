package uk.nordtek.characterchat.card

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import uk.nordtek.characterchat.character.Character
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.coroutines.coroutineContext

/**
 * Picked documents <-> [CardService]. Everything that touches the provider runs on [io] (a cloud provider can block
 * for as long as a download takes). A provider that cannot seek is copied to a temporary file first, but only up to
 * [maxCopyBytes] and stopping when the caller is cancelled; the copy is always deleted.
 */
class CardDocuments(
    private val resolver: ContentResolver,
    private val cacheDir: File,
    private val service: CardService,
    private val io: CoroutineDispatcher,
    private val maxCopyBytes: Long = CardLimits.CARD_MAX_BYTES + PICTURE_ALLOWANCE,
) {
    /** Imports the card at [uri] as a new character; returns its id. Throws [CardException]. */
    suspend fun import(uri: Uri): Long = withContext(io) {
        val pfd = try { resolver.openFileDescriptor(uri, "r") } catch (e: Exception) { null }
        if (pfd != null) {
            FdSource(pfd).use { fd ->
                if (fd.size > 0 && runCatching { fd.openAt(0).close() }.isSuccess) return@withContext service.importFrom(fd)
            }
        }
        val temp = File.createTempFile("card", ".png", cacheDir)
        try {
            copyTo(uri, temp)
            service.importFrom(FileSource(temp))
        } finally {
            temp.delete()
        }
    }

    /** Writes [character] as a card to [dest]; a half-written document is deleted again. Throws [CardException]. */
    suspend fun export(character: Character, dest: Uri) = withContext(io) {
        try {
            val out = resolver.openOutputStream(dest) ?: throw CardException(CardError.IO)
            out.buffered(64 * 1024).use { service.exportTo(character, it) }
        } catch (e: Throwable) {
            runCatching { DocumentsContract.deleteDocument(resolver, dest) }
            throw when (e) {
                is CardException, is CancellationException -> e
                is IOException -> CardException(e.toCardError(), e)
                else -> CardException(CardError.IO, e)
            }
        }
    }

    private suspend fun copyTo(uri: Uri, temp: File) {
        val job = coroutineContext
        try {
            val input: InputStream = resolver.openInputStream(uri) ?: throw CardException(CardError.IO)
            input.use { i ->
                temp.outputStream().use { o ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        job.ensureActive()
                        val n = i.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > maxCopyBytes) throw CardException(CardError.TOO_LARGE)
                        o.write(buf, 0, n)
                    }
                }
            }
        } catch (e: CardException) {
            throw e
        } catch (e: IOException) {
            throw CardException(e.toCardError(), e)
        } catch (e: SecurityException) {
            throw CardException(CardError.IO, e)
        }
    }

    companion object {
        /** The picture in front of the payload. */
        const val PICTURE_ALLOWANCE = 64L * 1024 * 1024
    }
}
