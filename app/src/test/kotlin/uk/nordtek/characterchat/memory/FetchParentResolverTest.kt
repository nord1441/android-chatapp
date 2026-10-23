package uk.nordtek.characterchat.memory

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class FetchParentResolverTest {
    private val ds = NotionSchemaParserTest.DS
    private val other = "c".repeat(32)
    private val page = "a".repeat(32)
    private val page2 = "b".repeat(32)
    private val world = FakeNotion()
    private val resolver = FetchParentResolver(world.host, "${world.serverId}__")

    private fun fetches() = world.host.named("notion-fetch").size

    @Test fun clearForgetsEverything() = runTest {
        world.parents[page] = "collection://${NotionIds.dashed(ds)}"
        world.parents[page2] = "collection://${NotionIds.dashed(ds)}"
        assertEquals(ds, resolver.parentOf(page))
        assertEquals(ds, resolver.parentOf(page2))
        world.parents[page] = "collection://$other"
        assertEquals(ds, resolver.parentOf(page)) // cached
        assertEquals(2, fetches())
        resolver.clear()
        assertEquals(other, resolver.parentOf(page))
        assertEquals(ds, resolver.parentOf(page2))
        assertEquals(4, fetches())
    }

    @Test fun invalidateForgetsOnePage() = runTest {
        world.parents[page] = "collection://${NotionIds.dashed(ds)}"
        world.parents[page2] = "collection://${NotionIds.dashed(ds)}"
        resolver.parentOf(page)
        resolver.parentOf(page2)
        world.parents[page] = "collection://$other"
        resolver.invalidate(NotionIds.dashed(page))
        assertEquals(other, resolver.parentOf(page))
        assertEquals(ds, resolver.parentOf(page2))
        assertEquals(3, fetches())
        resolver.invalidate("not an id") // ignored
    }
}
