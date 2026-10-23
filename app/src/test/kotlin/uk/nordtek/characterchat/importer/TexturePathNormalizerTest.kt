package uk.nordtek.characterchat.importer
import org.junit.Assert.*
import org.junit.Test

class TexturePathNormalizerTest {
    @Test fun convertsBackslashesToSlashes() {
        assertEquals("tex/face.png", TexturePathNormalizer.normalize("tex\\face.png"))
    }
    @Test fun stripsLeadingDotSlash() {
        assertEquals("body.png", TexturePathNormalizer.normalize("./body.png"))
    }
    @Test fun preservesJapaneseNames() {
        assertEquals("テクスチャ/髪.png", TexturePathNormalizer.normalize("テクスチャ\\髪.png"))
    }
    @Test(expected = IllegalArgumentException::class) fun rejectsTraversal() {
        TexturePathNormalizer.normalize("..\\..\\secret.png")
    }
}
