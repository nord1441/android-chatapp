package uk.nordtek.characterchat.avatar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.character.EmotionAction
import uk.nordtek.characterchat.character.MorphSpec
import uk.nordtek.characterchat.character.Transform

class AvatarControllerTest {

    private class FakeAvatarPort : AvatarPort {
        val calls = mutableListOf<String>()
        override fun setMorph(name: String, weight: Float, fade: Float) {
            calls += "setMorph($name,$weight,$fade)"
        }
        override fun clearMorphs(fade: Float) {
            calls += "clearMorphs($fade)"
        }
        override fun playAction(vmd: String, fade: Float) {
            calls += "playAction($vmd,$fade)"
        }
    }

    private val character = Character(
        id = 1,
        displayName = "Test",
        modelPmx = null,
        persona = "",
        idleVmds = emptyList(),
        emotionMap = mapOf(
            Emotion.JOY to EmotionAction(
                listOf(MorphSpec("smile", 1f), MorphSpec("eyes", 0.5f)),
                "joy.vmd",
            ),
            Emotion.SAD to EmotionAction(listOf(MorphSpec("sad", 0.8f)), null),
        ),
        transform = Transform(0f, 0f, 1f, 0f),
    )

    @Test
    fun joyClearsThenSetsMorphsAndPlaysAction() {
        val port = FakeAvatarPort()
        AvatarController(port).apply(character, Emotion.JOY)
        assertEquals(
            listOf(
                "clearMorphs(0.3)",
                "setMorph(smile,1.0,0.3)",
                "setMorph(eyes,0.5,0.3)",
                "playAction(joy.vmd,0.3)",
            ),
            port.calls,
        )
    }

    @Test
    fun noActionVmdMeansNoPlayAction() {
        val port = FakeAvatarPort()
        AvatarController(port).apply(character, Emotion.SAD)
        assertEquals(listOf("clearMorphs(0.3)", "setMorph(sad,0.8,0.3)"), port.calls)
    }

    @Test
    fun emotionChangeClearsStaleMorphsBeforeSettingNewOnes() {
        val port = FakeAvatarPort()
        val controller = AvatarController(port)
        controller.apply(character, Emotion.JOY)
        port.calls.clear()
        controller.apply(character, Emotion.SAD)
        assertEquals(listOf("clearMorphs(0.3)", "setMorph(sad,0.8,0.3)"), port.calls)
    }

    @Test
    fun emotionMissingFromMapOnlyClears() {
        val port = FakeAvatarPort()
        AvatarController(port).apply(character, Emotion.ANGRY)
        assertEquals(listOf("clearMorphs(0.3)"), port.calls)
    }

    @Test
    fun neutralClears() {
        val port = FakeAvatarPort()
        AvatarController(port).apply(character, Emotion.NEUTRAL)
        assertEquals(listOf("clearMorphs(0.3)"), port.calls)
    }

    @Test
    fun fromTagIsCaseInsensitiveAndNullForUnknown() {
        assertEquals(Emotion.JOY, Emotion.fromTag("JOY"))
        assertEquals(Emotion.SHY, Emotion.fromTag("shy"))
        assertNull(Emotion.fromTag("foo"))
    }
}
