package uk.nordtek.characterchat.card

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import uk.nordtek.characterchat.character.MorphSpec
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

class CardFormatTest {
    private val tmp = mutableListOf<File>()

    @After
    fun cleanup() = tmp.forEach { it.delete() }

    private val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 1, 2, 3, 4, 5, 6, 7, 8, 9, 10)

    private fun manifest(version: Int = CardFormat.VERSION) = CardManifest(
        version = version, name = "理佐", persona = "ていねいな口調", x = 0.1f, y = -0.2f, scale = 1.5f, rotYDeg = 30f,
        modelPmx = "model/a.pmx", idleVmds = listOf("motions/0-idle.vmd"),
        emotions = mapOf("joy" to CardEmotion(listOf(MorphSpec("笑い", 0.8f)), "motions/1-wave.vmd")),
    )

    private fun cardBytes(m: CardManifest = manifest(), entries: List<CardEntry> = emptyList()): ByteArray {
        val out = ByteArrayOutputStream()
        CardWriter.write(png, m, entries, out)
        return out.toByteArray()
    }

    private fun file(bytes: ByteArray): FileSource {
        val f = File.createTempFile("card", ".png").also { tmp += it }
        f.writeBytes(bytes)
        return FileSource(f)
    }

    private fun entry(path: String, data: ByteArray) = CardEntry(path) { ByteArrayInputStream(data) }

    private fun assertCardError(expected: CardError, block: () -> Unit) {
        try {
            block()
            fail("expected CardException($expected)")
        } catch (e: CardException) {
            assertEquals(expected, e.error)
        }
    }

    @Test
    fun roundTripKeepsManifestAndEntries() {
        val a = byteArrayOf(1, 2, 3)
        val b = ByteArray(5000) { (it % 251).toByte() }
        val src = file(cardBytes(entries = listOf(entry("files/model/a.pmx", a), entry("files/motions/0-idle.vmd", b))))
        val reader = CardReader.open(src)
        assertEquals(manifest(), reader.manifest)
        val seen = LinkedHashMap<String, ByteArray>()
        reader.forEachEntry { path, data -> seen[path] = data.readBytes() }
        assertEquals(listOf("files/model/a.pmx", "files/motions/0-idle.vmd"), seen.keys.toList())
        assertArrayEquals(a, seen["files/model/a.pmx"])
        assertArrayEquals(b, seen["files/motions/0-idle.vmd"])
    }

    @Test
    fun cardStartsWithTheOriginalPngBytes() {
        val bytes = cardBytes(entries = listOf(entry("files/model/a.pmx", byteArrayOf(9))))
        assertArrayEquals(png, bytes.copyOfRange(0, png.size))
    }

    @Test
    fun footerIsSixteenBytesAndRoundTrips() {
        val f = CardFormat.footer(123456789012L)
        assertEquals(16, f.size)
        assertEquals(123456789012L, CardFormat.payloadLength(f))
        val bad = f.copyOf().also { it[15] = (it[15] + 1).toByte() }
        assertNull(CardFormat.payloadLength(bad))
    }

    @Test
    fun fileWithoutFooterIsNotACard() {
        assertCardError(CardError.NOT_A_CARD) { CardReader.open(file(png)) }
        assertCardError(CardError.NOT_A_CARD) { CardReader.open(file(byteArrayOf(1, 2, 3))) }
        // a footer that claims more payload than the file holds
        val lying = png + CardFormat.footer(10_000)
        assertCardError(CardError.NOT_A_CARD) { CardReader.open(file(lying)) }
        // a truncated card: the footer is gone
        val card = cardBytes(entries = listOf(entry("files/model/a.pmx", ByteArray(100))))
        assertCardError(CardError.NOT_A_CARD) { CardReader.open(file(card.copyOf(card.size - 20))) }
    }

    @Test
    fun newerVersionIsUnsupportedAndUnknownKeysAreIgnored() {
        assertCardError(CardError.UNSUPPORTED_VERSION) { CardReader.open(file(cardBytes(manifest(version = 2)))).manifest }
        val json = String(manifest().encode()).let { it.substring(0, it.length - 1) + ",\"future\":42}" }
        assertEquals(manifest(), CardManifest.decode(json.toByteArray()))
    }

    @Test
    fun brokenManifestJsonIsNotACard() {
        assertCardError(CardError.NOT_A_CARD) { CardManifest.decode("{".toByteArray()) }
        assertTrue(runCatching { CardManifest.decode("[]".toByteArray()) }.exceptionOrNull() is CardException)
    }
}
