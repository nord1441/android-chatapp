package uk.nordtek.characterchat.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.character.Transform
import java.time.ZoneId
import java.time.ZonedDateTime

class PromptBuilderTest {
    private val character = Character(
        id = 1, displayName = "ミク", modelPmx = null, persona = "明るい女の子。語尾は「〜だよ」。",
        idleVmds = emptyList(), emotionMap = emptyMap(), transform = Transform(0f, 0f, 1f, 0f),
    )

    private val now = ZonedDateTime.of(2026, 11, 14, 14, 5, 0, 0, ZoneId.of("Asia/Tokyo")) // a Saturday

    @Test fun containsPersonaAndEmotionInstruction() {
        val p = PromptBuilder.system(character, null, toolsAvailable = false, now = now)
        assertTrue(p.contains("明るい女の子。語尾は「〜だよ」。"))
        assertTrue(p.contains("[emotion:"))
        for (e in Emotion.entries) assertTrue("missing ${e.tag}", p.contains(e.tag))
        assertTrue(p.contains("先頭"))
    }

    @Test fun notionInstructionWhenToolsAndDatabase() {
        val p = PromptBuilder.system(character, "db-1234abcd", toolsAvailable = true, now = now)
        assertTrue(p.contains("db-1234abcd"))
        assertTrue(p.contains("Notion"))
        assertTrue(p.contains("過去の会話"))
    }

    @Test fun noNotionInstructionWithoutTools() {
        val p = PromptBuilder.system(character, "db-1234abcd", toolsAvailable = false, now = now)
        assertFalse(p.contains("db-1234abcd"))
        assertFalse(p.contains("Notion"))
        assertTrue(p.contains("調べられない"))
    }

    @Test fun noNotionInstructionWithoutDatabase() {
        val p = PromptBuilder.system(character, null, toolsAvailable = true, now = now)
        assertFalse(p.contains("Notion"))
    }

    @Test fun personaIsSanitizedInThePrompt() {
        val c = character.copy(persona = "優しい\u0000\u202E口調\r\n次" + "x".repeat(3000))
        val prompt = PromptBuilder.system(c, null, false, now)
        assertTrue(prompt.contains("優しい口調\n次"))
        assertFalse(prompt.contains('\u0000') || prompt.contains('\u202E') || prompt.contains("x".repeat(2001)))
    }

    @Test fun statesTheCurrentDateWeekdayTimeAndZone() {
        val p = PromptBuilder.system(character, null, toolsAvailable = false, now = now)
        assertTrue(p, p.contains("2026年11月14日"))
        assertTrue(p, p.contains("土曜日"))
        assertTrue(p, p.contains("14時05分"))
        assertTrue(p, p.contains("Asia/Tokyo"))
        assertTrue(p, p.contains("UTC+09:00"))
        assertTrue(p, p.contains("2026-11-14T14:05+09:00")) // the form a date property takes
    }

    @Test fun theDateDoesNotDependOnTheDeviceZoneOrLocale() {
        val utc = now.withZoneSameInstant(ZoneId.of("UTC"))
        val p = PromptBuilder.system(character, null, toolsAvailable = false, now = utc)
        assertTrue(p, p.contains("2026年11月14日") && p.contains("5時05分") && p.contains("UTC+00:00"))
    }

    @Test fun tellsTheModelNotToGuessTheDate() {
        val p = PromptBuilder.system(character, null, toolsAvailable = false, now = now)
        assertTrue(p, p.contains("推測しない"))
        assertTrue(p, p.contains("今日") && p.contains("昨日"))
    }

    @Test fun theNotionDateInstructionIsOnlyThereWithNotion() {
        val with = PromptBuilder.system(character, "db-1234abcd", toolsAvailable = true, now = now)
        assertTrue(with, with.contains("日付プロパティ"))
        assertTrue(with, with.contains("YYYY-MM-DD"))
        val without = PromptBuilder.system(character, null, toolsAvailable = true, now = now)
        assertFalse(without.contains("日付プロパティ"))
    }

    @Test fun theNewestDateIsUsedEveryTime() {
        val a = PromptBuilder.system(character, null, false, now)
        val b = PromptBuilder.system(character, null, false, now.plusDays(1))
        assertTrue(a.contains("14日") && b.contains("15日"))
        assertEquals(false, a == b)
    }
}
