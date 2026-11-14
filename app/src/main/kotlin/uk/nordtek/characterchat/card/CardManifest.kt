package uk.nordtek.characterchat.card

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import uk.nordtek.characterchat.character.MorphSpec

@Serializable
data class CardEmotion(val morphs: List<MorphSpec>, val actionVmd: String?)

/**
 * `card.json`: the character's settings. Paths are relative to `files/` inside the card (e.g. `model/a.pmx`,
 * `motions/0-idle.vmd`); emotion keys are `Emotion.tag`. No absolute paths, tokens or ids.
 */
@Serializable
data class CardManifest(
    val version: Int,
    val name: String,
    val persona: String,
    val x: Float,
    val y: Float,
    val scale: Float,
    val rotYDeg: Float,
    val modelPmx: String?,
    val idleVmds: List<String>,
    val emotions: Map<String, CardEmotion>,
) {
    fun encode(): ByteArray = json.encodeToString(serializer(), this).toByteArray(Charsets.UTF_8)

    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        /** [CardError.NOT_A_CARD] for unreadable JSON, [CardError.UNSUPPORTED_VERSION] for a newer card. */
        fun decode(bytes: ByteArray): CardManifest {
            val m = try {
                json.decodeFromString(serializer(), String(bytes, Charsets.UTF_8))
            } catch (e: SerializationException) {
                throw CardException(CardError.NOT_A_CARD, e)
            } catch (e: IllegalArgumentException) {
                throw CardException(CardError.NOT_A_CARD, e)
            }
            if (m.version > CardFormat.VERSION) throw CardException(CardError.UNSUPPORTED_VERSION)
            return m
        }
    }
}
