package uk.nordtek.characterchat.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class McpServerSlugTest {
    private val regex = Regex("[a-z][a-z0-9-]{0,31}")

    @Test fun table() {
        val cases = listOf(
            "My Server" to "my-server",
            "GitHub" to "github",
            "  Hello   World  " to "hello-world",
            "weather_api v2" to "weather-api-v2",
            "日本語サーバー" to "server",
            "検索 search" to "search",
            "天気Weather予報" to "weather",
            "Ｆｕｌｌ　Ｗｉｄｔｈ" to "full-width",
            "Café Münch" to "cafe-munch",
            "---" to "server",
            "" to "server",
            "!!!" to "server",
            "a--b" to "a-b",
            "-lead and trail-" to "lead-and-trail",
            "😀 emoji 😀" to "emoji",
            "123 api" to "s-123-api",
            "7" to "s-7",
            "２４時間" to "s-24",
        )
        for ((name, want) in cases) assertEquals("name=$name", want, McpServerSlug.generate(name, emptySet()))
    }

    @Test fun longNamesAreCutAtThirtyTwoWithoutTrailingHyphen() {
        val id = McpServerSlug.generate("a".repeat(50), emptySet())
        assertEquals(32, id.length)
        val hyphenAt32 = "a".repeat(31) + " bbbbbb"
        assertEquals("a".repeat(31), McpServerSlug.generate(hyphenAt32, emptySet()))
    }

    @Test fun collisionsGetNumericSuffixes() {
        assertEquals("search-2", McpServerSlug.generate("Search", setOf("search")))
        assertEquals("search-3", McpServerSlug.generate("Search", setOf("search", "search-2")))
        assertEquals("server-2", McpServerSlug.generate("日本語", setOf("server")))
        assertEquals("server-3", McpServerSlug.generate("", setOf("server", "server-2")))
    }

    @Test fun suffixKeepsTheIdWithinThirtyTwoChars() {
        val base = "a".repeat(32)
        val id = McpServerSlug.generate(base, setOf(base))
        assertEquals("a".repeat(30) + "-2", id)
        assertEquals(32, id.length)
        val id3 = McpServerSlug.generate(base, setOf(base, id))
        assertEquals("a".repeat(30) + "-3", id3)
    }

    @Test fun suffixedBaseDoesNotLeaveDoubleHyphen() {
        val base = "a".repeat(29) + "-bb" // 32 chars, hyphen at index 29
        val id = McpServerSlug.generate(base, setOf(base))
        assertTrue(id, regex.matches(id))
        assertTrue(id, !id.contains("--"))
    }

    @Test fun alwaysMatchesTheRepositoryRegex() {
        for (name in listOf("A", "あ", "x".repeat(200), "9", "a b c d e f g h i j k l m n o p q r s t u v w x y z")) {
            val id = McpServerSlug.generate(name, emptySet())
            assertTrue(id, regex.matches(id))
        }
    }

    @Test fun takenIsComparedCaseInsensitively() {
        assertEquals("search-2", McpServerSlug.generate("Search", setOf("SEARCH")))
    }
}
