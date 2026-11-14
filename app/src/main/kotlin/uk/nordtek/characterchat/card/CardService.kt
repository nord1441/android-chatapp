package uk.nordtek.characterchat.card

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.character.assetPaths
import java.io.OutputStream
import kotlin.coroutines.coroutineContext

/** The card's picture as PNG bytes. Throws [CardException] ([CardError.SNAPSHOT_FAILED]) when it cannot be made. */
fun interface CardPicture {
    suspend fun render(character: Character): ByteArray
}

/** Export and import of cards on top of the character store. Android-free except for what it is handed. */
class CardService(
    private val exporter: CardExporter,
    private val importer: CardImporter,
    private val picture: CardPicture,
    /** Stores a new character and returns its id (the character store's save). */
    private val save: suspend (Character) -> Long,
    /** Deletes imported files no stored character refers to (reference safe). */
    private val releaseAssets: suspend (Collection<String>) -> Unit,
    /** Waits for a running start-up sweep, so it never interleaves with the files an import creates. */
    private val awaitIdle: suspend () -> Unit,
    private val io: CoroutineDispatcher,
) {
    /** Renders the picture first, then writes the card to [out]. Throws [CardException]. */
    suspend fun exportTo(character: Character, out: OutputStream) = withContext(io) {
        val png = picture.render(character)
        exporter.export(character, png, out)
    }

    /** Imports [source] as a NEW character, saves it and returns its id. Throws [CardException]; nothing stays on failure. */
    suspend fun importFrom(source: RandomAccessSource): Long = withContext(io) {
        awaitIdle()
        val job = coroutineContext[Job]
        val character = importer.import(source, checkpoint = { job?.ensureActive() })
        try {
            save(character)
        } catch (e: CancellationException) {
            releaseAssets(character.assetPaths())
            throw e
        } catch (e: Exception) {
            releaseAssets(character.assetPaths())
            throw CardException(CardError.IO, e)
        }
    }
}
