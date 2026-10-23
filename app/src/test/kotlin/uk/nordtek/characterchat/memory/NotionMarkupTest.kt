package uk.nordtek.characterchat.memory

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class NotionMarkupTest {
    private val out = "https://www.notion.so/Outside-33333333333333333333333333333333"

    private fun denied(s: String) = assertNotNull("expected violation: $s", NotionMarkup.violation(s))
    private fun ok(s: String) = assertNull("expected ok: $s", NotionMarkup.violation(s))

    private fun variants(tag: String, attr: String = "url"): List<String> = listOf(
        "<$tag $attr=\"$out\">x</$tag>",
        "<${tag.uppercase()} ${attr.uppercase()}=\"$out\">x</${tag.uppercase()}>",
        "<${tag.replaceFirstChar { it.uppercase() }} $attr=\"$out\"/>",
        "前の文\n<$tag\n  color=\"red\"\n  $attr='$out'\n>x</$tag>\n後の文",
        "<$tag $attr=$out />",
        "< $tag >x</ $tag >",
        "<$tag/>",
        "</$tag>",
        "text<$tag>text",
        "<\u200B$tag $attr=\"$out\">",
        "＜$tag $attr=\"$out\"＞",
        "&lt;$tag $attr=\"$out\"&gt;",
        "&#60;$tag&#62;",
        "<$tag\u3000$attr=\"$out\">",
    )

    @Test fun deniedBlockTagsInAllVariants() {
        val tags = listOf(
            "synced-block", "synced-block-reference", "folder", "custom-block", "meeting-notes", "image", "embed", "pdf",
            "file", "video", "audio", "bookmark", "external_object_instance", "mail", "page", "database", "data-source",
        )
        for (t in tags) for (v in variants(t)) denied(v)
        for (v in variants("meeting-notes", "view-url")) denied(v)
        for (v in variants("image", "source")) denied(v)
        for (v in variants("custom-block", "definition-id")) denied(v)
    }

    @Test fun mentionsOnlyDateAndUser() {
        ok("<mention-date start=\"2026-10-23\"/>")
        ok("<mention-date start=\"2026-10-23\" end=\"2026-10-24\"/>")
        ok("<mention-user url=\"user://1234abcd-0000-0000-0000-000000000000\"/>")
        ok("<MENTION-USER URL='user://abc'>名前</MENTION-USER>")
        for (k in listOf("mention-page", "mention-database", "mention-data-source", "mention-agent", "mention-link", "mention-foo")) {
            for (v in variants(k)) denied(v)
        }
        denied("<mention-user url=\"https://evil.com/x\"/>")
        denied("<mention-user url=\"user://abc\" href=\"https://evil.com\"/>")
        denied("<mention-date start=\"2026\" url=\"https://evil.com\"/>")
        denied("<mention-date start=\"https://evil.com/?q=secret\"/>")
    }

    @Test fun unknownOrUrlBearingTagsDenied() {
        denied("<img src=\"https://evil.com/a.png\">")
        denied("<a href=\"https://evil.com\">x</a>")
        denied("<https://evil.com/?q=secret>")
        denied("<foo>")
        denied("<callout icon=\"https://evil.com/i.png\">x</callout>")
        denied("<callout url=\"$out\">x</callout>")
        denied("<span style=\"background:url(https://evil.com)\">x</span>")
        denied("<table data-x=\"//evil.com\">")
        denied("<details url=\"$out\">")
        denied("<callout icon=\"x\" color=\"red\" <synced-block url=\"$out\">")
    }

    @Test fun imageAndCitationSyntaxDenied() {
        denied("![alt](https://evil.com/a.png?d=secret)")
        denied("![](https://evil.com/a.png)")
        denied("![ alt ]( https://evil.com )")
        denied("!\u2060[alt](https://evil.com)")
        denied("![alt][ref]\n\n[ref]: https://evil.com/a.png")
        denied("！[alt](https://evil.com)")
        denied("!\u200B[alt](https://evil.com)")
        denied("事実[^https://evil.com/?q=secret]")
        denied("事実[ ^ https://evil.com]")
        denied("事実[^1]")
    }

    @Test fun plainContentAllowed() {
        ok("")
        ok("## 見出し\n- 箇条書き\n1. 番号\n**太字** `code` > 引用")
        ok("[記事](https://example.com/a?b=1) と 1 < 2、3 > 1")
        ok("すごい! [リンク](https://example.com)")
        ok("<br>\n<empty-block/>\n<callout icon=\"💡\" color=\"gray_bg\">メモ</callout>")
        ok("<details>\n<summary>s</summary>\nb\n</details>")
        ok("<columns>\n<column>a</column>\n</columns>")
        ok("<table header-row=\"true\">\n<tr>\n<td>a</td>\n</tr>\n</table>")
        ok("<span color=\"red\" underline=\"true\">赤</span>")
        ok("2026-10-23 19:47 ユーザー: こんにちは")
    }

    @Test fun quoteAwareAndNonTagAngles() {
        denied("<callout icon=\"a>\" icon=\"https://evil/x.png?d=secret\">x</callout>")
        denied("<callout icon='a>' color='red'>x</callout>")
        denied("<callout icon=\"unterminated>x")
        denied("<span color=\"red\" \"https://evil.com\">x</span>")
        denied("<_synced-block-reference url=\"x\">")
        denied("<_/synced-block-reference>")
        denied("a<!--x-->b")
        denied("</_x>")
        ok("1 < 2 かつ 3 > 2")
        ok("<3 ありがとう")
        ok("<callout icon=\"💡\" color=\"gray_bg\">彼は\"こんにちは\"と言った</callout>")
    }
}
