package uk.nordtek.characterchat.memory

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.nordtek.characterchat.chat.FakeToolHost
import uk.nordtek.characterchat.llm.ToolDef

class NotionRoutedToolHostTest {
    private fun def(name: String) = ToolDef(name, "長い説明".repeat(500), """{"type":"object","properties":{"x":{"type":"string"}}}""")

    private val notion = FakeToolHost(
        listOf("search", "fetch", "create-pages", "update-page").map { def("n__notion-$it") },
    )
    private val others = FakeToolHost(listOf(def("o__echo")))
    private val host = NotionRoutedToolHost("n", notion, others)

    @Test fun theChatIsOfferedOnlySearchAndFetchFromNotion() = runTest {
        assertEquals(listOf("n__notion-search", "n__notion-fetch", "o__echo"), host.listTools().map { it.name })
    }

    @Test fun theNotionDefinitionsAreShort() = runTest {
        val tools = host.listTools().filter { it.name.startsWith("n__") }
        val required = tools.associate { t ->
            assertTrue(t.name, t.description.length + t.inputSchemaJson.length < 500)
            t.name to Json.parseToJsonElement(t.inputSchemaJson).jsonObject["required"]!!.jsonArray.map { it.jsonPrimitive.content }
        }
        assertEquals(mapOf("n__notion-search" to listOf("query"), "n__notion-fetch" to listOf("id")), required)
    }

    @Test fun otherServersKeepTheirDefinitions() = runTest {
        assertEquals(def("o__echo"), host.listTools().last())
    }

    @Test fun aToolTheServerDoesNotListIsNotInvented() = runTest {
        val searchOnly = NotionRoutedToolHost("n", FakeToolHost(listOf(def("n__notion-search"))), others)
        assertEquals(listOf("n__notion-search", "o__echo"), searchOnly.listTools().map { it.name })
    }

    @Test fun theChatCannotWriteToNotion() = runTest {
        for (name in listOf("n__notion-create-pages", "n__notion-update-page", "N__notion-update-page")) {
            assertTrue(name, host.call(name, "{}").isError)
        }
        assertTrue(notion.calls.isEmpty())
        host.call("n__notion-search", "{}")
        assertEquals(listOf("n__notion-search" to "{}"), notion.calls)
    }
}
