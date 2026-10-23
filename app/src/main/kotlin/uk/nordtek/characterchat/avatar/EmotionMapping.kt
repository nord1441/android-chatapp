package uk.nordtek.characterchat.avatar

import android.util.Log
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import uk.nordtek.characterchat.character.EmotionAction

/** JSON codec for the persisted emotion map (keys are lowercase emotion tags). */
object EmotionMapping {
    private const val TAG = "EmotionMapping"
    private val json = Json { ignoreUnknownKeys = true }
    private val mapSerializer = MapSerializer(String.serializer(), EmotionAction.serializer())

    fun encode(map: Map<Emotion, EmotionAction>): String =
        json.encodeToString(mapSerializer, map.mapKeys { it.key.tag })

    /** Unknown emotion keys are dropped; corrupt JSON yields an empty map. */
    fun decode(s: String): Map<Emotion, EmotionAction> = try {
        json.decodeFromString(mapSerializer, s)
            .mapNotNull { (k, v) -> Emotion.fromTag(k)?.let { it to v } }
            .toMap()
    } catch (e: Exception) {
        Log.w(TAG, "Corrupt emotion map JSON, using empty map", e)
        emptyMap()
    }

    /** Throws on corrupt JSON or an unknown emotion tag (used where a lossy decode would be unsafe). */
    fun decodeStrict(s: String): Map<Emotion, EmotionAction> =
        json.decodeFromString(mapSerializer, s).mapKeys { (k, _) -> requireNotNull(Emotion.fromTag(k)) { "unknown emotion" } }

    fun decodeListStrict(s: String): List<String> = json.decodeFromString(ListSerializer(String.serializer()), s)

    fun encodeList(list: List<String>): String =
        json.encodeToString(ListSerializer(String.serializer()), list)

    fun decodeList(s: String): List<String> = try {
        json.decodeFromString(ListSerializer(String.serializer()), s)
    } catch (e: Exception) {
        Log.w(TAG, "Corrupt string list JSON, using empty list", e)
        emptyList()
    }
}
