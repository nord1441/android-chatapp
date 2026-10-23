package uk.nordtek.characterchat.avatar

import uk.nordtek.characterchat.character.Character

interface AvatarPort {
    fun setMorph(name: String, weight: Float, fade: Float)
    fun clearMorphs(fade: Float)
    fun playAction(vmd: String, fade: Float)
}

class AvatarController(private val port: AvatarPort) {

    /**
     * Always clears the previous emotion's morphs first (crossfade, so no pop), then applies the
     * new emotion's morphs/action if the character maps it. An unmapped emotion (incl. NEUTRAL
     * by default) therefore just returns the face to rest.
     */
    fun apply(character: Character, emotion: Emotion) {
        port.clearMorphs(FADE)
        val action = character.emotionMap[emotion] ?: return
        action.morphs.forEach { port.setMorph(it.name, it.weight, FADE) }
        action.actionVmd?.let { port.playAction(it, FADE) }
    }

    private companion object {
        const val FADE = 0.3f
    }
}
