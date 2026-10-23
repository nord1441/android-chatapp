package uk.nordtek.characterchat.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.character.Transform

class PromptBuilderTest {
    private val character = Character(
        id = 1, displayName = "ミク", modelPmx = null, persona = "明るい女の子。語尾は「〜だよ」。",
        idleVmds = emptyList(), emotionMap = emptyMap(), transform = Transform(0f, 0f, 1f, 0f),
    )

    @Test fun containsPersonaAndEmotionInstruction() {
        val p = PromptBuilder.system(character, null, toolsAvailable = false)
        assertTrue(p.contains("明るい女の子。語尾は「〜だよ」。"))
        assertTrue(p.contains("[emotion:"))
        for (e in Emotion.entries) assertTrue("missing ${e.tag}", p.contains(e.tag))
        assertTrue(p.contains("先頭"))
    }

    @Test fun notionInstructionWhenToolsAndDatabase() {
        val p = PromptBuilder.system(character, "db-1234abcd", toolsAvailable = true)
        assertTrue(p.contains("db-1234abcd"))
        assertTrue(p.contains("Notion"))
        assertTrue(p.contains("過去の会話"))
    }

    @Test fun noNotionInstructionWithoutTools() {
        val p = PromptBuilder.system(character, "db-1234abcd", toolsAvailable = false)
        assertFalse(p.contains("db-1234abcd"))
        assertFalse(p.contains("Notion"))
        assertTrue(p.contains("調べられない"))
    }

    @Test fun noNotionInstructionWithoutDatabase() {
        val p = PromptBuilder.system(character, null, toolsAvailable = true)
        assertFalse(p.contains("Notion"))
    }

    @Test fun personaIsSanitizedInThePrompt() {
        val c = character.copy(persona = "優しい\u0000\u202E口調\r\n次" + "x".repeat(3000))
        val prompt = PromptBuilder.system(c, null, false)
        assertTrue(prompt.contains("優しい口調\n次"))
        assertFalse(prompt.contains('\u0000') || prompt.contains('\u202E') || prompt.contains("x".repeat(2001)))
    }
}
