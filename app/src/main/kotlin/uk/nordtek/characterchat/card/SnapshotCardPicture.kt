package uk.nordtek.characterchat.card

import android.graphics.Bitmap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import uk.nordtek.characterchat.character.Character
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * The card's picture: the character rendered without a background. A model file that is gone, or one that cannot be
 * rendered, gives a plain picture instead (the card still carries all the settings); only when not even that can be
 * made is the export refused ([CardError.SNAPSHOT_FAILED]).
 *
 * [capture] draws [Character]'s model (null = no model: a plain picture); production passes `AvatarSnapshot.capture`.
 */
class SnapshotCardPicture(
    private val capture: suspend (modelPmx: String?, character: Character) -> Bitmap?,
    private val io: CoroutineDispatcher,
) : CardPicture {
    override suspend fun render(character: Character): ByteArray {
        val model = character.modelPmx?.takeIf { File(it).isFile }
        val bmp = (if (model != null) capture(model, character) else null)
            ?: capture(null, character)
            ?: throw CardException(CardError.SNAPSHOT_FAILED)
        return withContext(io) {
            ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it); bmp.recycle() }.toByteArray()
        }
    }
}
