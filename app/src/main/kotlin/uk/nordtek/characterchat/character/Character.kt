package uk.nordtek.characterchat.character

import kotlinx.serialization.Serializable
import uk.nordtek.characterchat.avatar.Emotion

@Serializable
data class MorphSpec(val name: String, val weight: Float)

@Serializable
data class EmotionAction(val morphs: List<MorphSpec>, val actionVmd: String?)

data class Transform(val x: Float, val y: Float, val scale: Float, val rotYDeg: Float)

data class Character(
    val id: Long,
    val displayName: String,
    val modelPmx: String?,
    val persona: String,
    val idleVmds: List<String>,
    val emotionMap: Map<Emotion, EmotionAction>,
    val transform: Transform,
)
