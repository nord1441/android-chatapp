package uk.nordtek.characterchat.chat

import uk.nordtek.characterchat.avatar.Emotion
import org.junit.Assert.assertEquals
import org.junit.Test

class EmotionTagStreamTest {
    private fun run(vararg chunks: String): Pair<String, List<Emotion>> {
        val s = EmotionTagStream()
        val outs = chunks.map { s.push(it) } + s.finish()
        return outs.joinToString("") { it.text } to outs.mapNotNull { it.emotion }
    }

    @Test fun splitTagAcrossChunks() {
        val (text, emotions) = run("[emo", "tion:j", "oy]こん", "にちは")
        assertEquals("こんにちは", text)
        assertEquals(listOf(Emotion.JOY), emotions)
    }

    @Test fun noTagYieldsNeutralAtFirstText() {
        val s = EmotionTagStream()
        assertEquals(EmotionTagStream.Output("こんにちは", Emotion.NEUTRAL), s.push("こんにちは"))
        assertEquals(EmotionTagStream.Output("", null), s.finish())
    }

    @Test fun unknownTagStrippedNeutral() {
        assertEquals("やあ" to listOf(Emotion.NEUTRAL), run("[emotion:foo]やあ"))
    }

    @Test fun otherBracketPassesThrough() {
        val s = EmotionTagStream()
        assertEquals(EmotionTagStream.Output("[note]やあ", Emotion.NEUTRAL), s.push("[note]やあ"))
    }

    @Test fun leadingWhitespaceBeforeTagDropped() {
        assertEquals("ごめん" to listOf(Emotion.SAD), run("\n[emotion:sad]ごめん"))
    }

    @Test fun leadingWhitespaceBeforePlainTextPreserved() {
        assertEquals("  やあ" to listOf(Emotion.NEUTRAL), run("  ", "やあ"))
    }

    @Test fun streamEndsMidTag() {
        val s = EmotionTagStream()
        assertEquals(EmotionTagStream.Output("", null), s.push("[emotion:jo"))
        assertEquals(EmotionTagStream.Output("[emotion:jo", Emotion.NEUTRAL), s.finish())
    }

    @Test fun tagOnlyValidAtStart() {
        assertEquals("やあ[emotion:joy]" to listOf(Emotion.NEUTRAL), run("やあ[emotion:joy]"))
    }

    @Test fun laterTagStaysInTextAfterRealTag() {
        assertEquals("a[emotion:sad]" to listOf(Emotion.JOY), run("[emotion:joy]", "a[emotion:sad]"))
    }

    @Test fun emptyStreamFinishNeutral() {
        assertEquals(EmotionTagStream.Output("", Emotion.NEUTRAL), EmotionTagStream().finish())
    }

    @Test fun finishAfterTagOnlyHasNullEmotion() {
        val s = EmotionTagStream()
        assertEquals(EmotionTagStream.Output("", Emotion.JOY), s.push("[emotion:joy]"))
        assertEquals(EmotionTagStream.Output("", null), s.finish())
    }

    @Test fun prefixAndValueCaseInsensitive() {
        assertEquals("x" to listOf(Emotion.JOY), run("[EMOTION:Joy]x"))
    }

    @Test fun bogusLongTagReleasedAsText() {
        val input = "[emotion:" + "a".repeat(200)
        val s = EmotionTagStream()
        val o = s.push("[emotion:" + "a".repeat(20))
        assertEquals(EmotionTagStream.Output("", null), o)
        val o2 = s.push("a".repeat(180))
        assertEquals(input, o2.text)
        assertEquals(Emotion.NEUTRAL, o2.emotion)
        assertEquals(EmotionTagStream.Output("", null), s.finish())
    }

    @Test fun longValueEvenWithBracketIsPlainText() {
        val input = "[emotion:" + "a".repeat(40) + "]x"
        assertEquals(input to listOf(Emotion.NEUTRAL), run(input))
    }

    @Test fun releasedImmediatelyWhenPrefixMismatches() {
        val s = EmotionTagStream()
        assertEquals(EmotionTagStream.Output("[x", Emotion.NEUTRAL), s.push("[x"))
        assertEquals(EmotionTagStream.Output("[emotion:joy]", null), s.push("[emotion:joy]"))
    }

    /** Splits only at code point boundaries (never inside a surrogate pair). */
    @Test fun anySplitPointYieldsSameText() {
        val cases = mapOf(
            "[emotion:joy]こんにちは" to "こんにちは",
            "\n[emotion:sad]ごめん😢ね👨‍👩‍👧" to "ごめん😢ね👨‍👩‍👧",
            "😀やあ[note][emotion:joy]" to "😀やあ[note][emotion:joy]",
        )
        for ((input, expected) in cases) {
            val bounds = input.indices.filter { it == 0 || !Character.isLowSurrogate(input[it]) } + input.length
            for (i in bounds) for (j in bounds.filter { it >= i }) {
                val (text, emotions) = run(input.substring(0, i), input.substring(i, j), input.substring(j))
                assertEquals("split $i,$j of $input", expected, text)
                assertEquals("split $i,$j of $input", 1, emotions.size)
            }
        }
    }
}
