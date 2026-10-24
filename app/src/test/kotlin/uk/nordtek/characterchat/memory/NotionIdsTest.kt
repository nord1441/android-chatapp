package uk.nordtek.characterchat.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NotionIdsTest {
    private val id = "1429989fe8ac4effbc8f57f56486db54"
    private val dashed = "1429989f-e8ac-4eff-bc8f-57f56486db54"

    @Test fun acceptsEquivalentForms() {
        val ok = listOf(
            dashed,
            id,
            dashed.uppercase(),
            id.uppercase(),
            "  $dashed\n",
            "collection://$dashed",
            "collection://$id",
            "https://www.notion.so/Title-$id?pvs=4",
            "https://www.notion.so/Some-Long-Title-Words-$id",
            "https://www.notion.so/$id",
            "https://notion.so/$id",
            "https://app.notion.com/p/$id?v=0123456789abcdef0123456789abcdef",
            "https://www.notion.so/workspace/Title-$id",
            "https://www.notion.so/workspace/Title-$id/",
            "https://xyz.notion.site/Page-Title-$id",
            "https://www.notion.so/$dashed",
            "https://www.notion.so/Title-$id#abc",
        )
        for (s in ok) assertEquals(s, id, NotionIds.normalize(s))
    }

    @Test fun lastPathRunWinsQueryAndFragmentIgnored() {
        val other = "ffffffffffffffffffffffffffffffff"
        assertEquals(id, NotionIds.normalize("https://www.notion.so/ws/A-$other/B-$id"))
        assertEquals(id, NotionIds.normalize("https://www.notion.so/Title-$id?p=$other&pm=s"))
        assertEquals(id, NotionIds.normalize("https://www.notion.so/Title-$id#$other"))
        assertNull(NotionIds.normalize("https://www.notion.so/Title?p=$other"))
        assertNull(NotionIds.normalize("https://www.notion.so/#$other"))
    }

    @Test fun rejectsForeignHostsAndJunk() {
        val bad = listOf(
            "", "   ", "abc", "memory",
            id.dropLast(1), id + "0", "g" + id.drop(1),
            "1429989f-e8ac-4eff-bc8f-57f56486db5", "1429989f-e8ac4eff-bc8f-57f56486db54",
            "$dashed/../x", "$id/x", "x$id", "$id x",
            "https://evil.com/$id",
            "https://notion.so.evil.com/Title-$id",
            "https://evil.com/notion.so/$id",
            "https://evilnotion.so/$id",
            "https://www.notion.so@evil.com/$id",
            "http://www.notion.so/$id",
            "ftp://www.notion.so/$id",
            "https://www.notion.so/Title-a$id",
            "https://www.notion.so/a/../Title-$id",
            "https://www.notion.so/",
            "view://$dashed",
            "collection://$dashed/x",
            "collection://",
            "notion://docs/$id",
        )
        for (s in bad) assertNull(s, NotionIds.normalize(s))
    }

    @Test fun dashedFormatting() {
        assertEquals(dashed, NotionIds.dashed(id))
    }
}
