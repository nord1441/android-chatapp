package uk.nordtek.characterchat.avatar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EmotionMorphSuggesterTest {
    private val names = listOf(
        "まばたき", "ウィンク", "あ", "い", "笑い", "にこり", "困る", "怒り", "驚き", "照れ", "悲しい", "ハイライト消", "なごみ",
    )

    @Test fun mapsStandardNamesAndSkipsLipSyncAndBlink() {
        val s = EmotionMorphSuggester.suggest(names)
        assertEquals(listOf("にこり", "笑い"), s[Emotion.JOY]!!.map { it.name })
        assertEquals(listOf("困る"), s[Emotion.TROUBLED]!!.map { it.name })
        assertEquals(listOf("怒り"), s[Emotion.ANGRY]!!.map { it.name })
        assertEquals(listOf("驚き"), s[Emotion.SURPRISED]!!.map { it.name })
        assertEquals(listOf("照れ"), s[Emotion.SHY]!!.map { it.name })
        assertEquals(listOf("悲しい"), s[Emotion.SAD]!!.map { it.name })
        assertFalse(Emotion.NEUTRAL in s)
        val all = s.values.flatten().map { it.name }
        assertTrue(all.none { it in setOf("まばたき", "ウィンク", "あ", "い", "ハイライト消", "なごみ") })
    }

    @Test fun weightsAreFirstStrongerAndInRange() {
        val j = EmotionMorphSuggester.suggest(names)[Emotion.JOY]!!
        assertEquals(0.8f, j[0].weight, 0f)
        assertEquals(0.5f, j[1].weight, 0f)
    }

    @Test fun capsAtTwoPerEmotionAndAcceptsEnglish() {
        val s = EmotionMorphSuggester.suggest(listOf("smile", "Happy", "joy_big", "unrelated"))
        assertEquals(2, s[Emotion.JOY]!!.size)
        assertEquals(1, s.size)
    }

    @Test fun emptyOrUnrelatedGivesNothing() {
        assertTrue(EmotionMorphSuggester.suggest(emptyList()).isEmpty())
        assertTrue(EmotionMorphSuggester.suggest(listOf("頬ふくらまし", "unknown")).isEmpty())
    }
}
