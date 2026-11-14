package uk.nordtek.characterchat.card

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.character.MorphSpec
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException

class CardImporterTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var root: File
    private lateinit var filesDir: File
    private var tokens = 0

    @Before
    fun setUp() {
        root = tmp.newFolder("root")
        filesDir = File(root, "files").also { it.mkdirs() }
        tokens = 0
    }

    private val png = byteArrayOf(0x89.toByte(), 80, 78, 71, 1, 2, 3)

    private fun manifest(
        name: String = "理佐", persona: String = "ていねい", x: Float = 0.1f, y: Float = 0f, scale: Float = 1f,
        model: String? = "model/a.pmx", idle: List<String> = listOf("motions/0-idle.vmd"),
        emotions: Map<String, CardEmotion> = mapOf("joy" to CardEmotion(listOf(MorphSpec("笑い", 0.8f)), "motions/1-wave.vmd")),
    ) = CardManifest(CardFormat.VERSION, name, persona, x, y, scale, 0f, model, idle, emotions)

    private fun entry(path: String, data: ByteArray) = CardEntry(path) { ByteArrayInputStream(data) }

    private val defaultEntries = listOf(
        entry("files/model/a.pmx", byteArrayOf(1, 2, 3)),
        entry("files/model/tex/t.png", byteArrayOf(4, 5)),
        entry("files/motions/0-idle.vmd", byteArrayOf(6)),
        entry("files/motions/1-wave.vmd", byteArrayOf(7, 8)),
    )

    private fun card(m: CardManifest = manifest(), entries: List<CardEntry> = defaultEntries): File {
        val out = ByteArrayOutputStream()
        CardWriter.write(png, m, entries, out)
        return tmp.newFile().also { it.writeBytes(out.toByteArray()) }
    }

    private fun importer(limits: CardImporter.Limits = CardImporter.Limits()) =
        CardImporter(filesDir, newToken = { "tok${tokens++}" }, limits = limits)

    private fun assertCardError(expected: CardError, block: () -> Unit) {
        try {
            block(); fail("expected CardException($expected)")
        } catch (e: CardException) {
            assertEquals(expected, e.error)
        }
    }

    /** Everything under filesDir except the two (possibly empty) parent folders. */
    private fun leftovers() = filesDir.walkTopDown().filter { it != filesDir && it.name != "models" && it.name != "motions" }.toList()

    @Test
    fun importsModelMotionsAndSettingsAsNewCharacter() {
        val c = importer().import(FileSource(card()))
        assertEquals(0L, c.id)
        assertEquals("理佐", c.displayName)
        val pmx = File(c.modelPmx!!)
        assertEquals(File(filesDir, "models/mtok0/a.pmx").canonicalPath, pmx.canonicalPath)
        assertArrayEquals(byteArrayOf(1, 2, 3), pmx.readBytes())
        assertArrayEquals(byteArrayOf(4, 5), File(pmx.parentFile, "tex/t.png").readBytes())
        val idle = File(c.idleVmds.single())
        assertTrue(idle.canonicalPath.startsWith(File(filesDir, "motions").canonicalPath))
        assertArrayEquals(byteArrayOf(6), idle.readBytes())
        val joy = c.emotionMap.getValue(Emotion.JOY)
        assertEquals(listOf(MorphSpec("笑い", 0.8f)), joy.morphs)
        assertArrayEquals(byteArrayOf(7, 8), File(joy.actionVmd!!).readBytes())
        assertEquals(0.1f, c.transform.x, 0f)
    }

    @Test
    fun twoImportsOfTheSameCardAreIndependent() {
        val f = card()
        val a = importer().import(FileSource(f))
        val b = importer().import(FileSource(f))
        assertNotEquals(a.modelPmx, b.modelPmx)
        File(a.modelPmx!!).parentFile!!.deleteRecursively()
        File(a.idleVmds.single()).delete()
        assertTrue(File(b.modelPmx!!).isFile)
        assertTrue(File(b.idleVmds.single()).isFile)
    }

    @Test
    fun zipSlipEntriesAreRejectedAndNothingIsWritten() {
        listOf("../evil.txt", "/abs.txt", "a\\b.txt", "files/model/../../x", "files/model//x", "files/model/./x", "files/other/x", "files/model/").forEach { bad ->
            val path = if (bad.startsWith("files/")) bad else "files/model/$bad"
            val f = card(manifest(model = null, idle = emptyList(), emotions = emptyMap()), listOf(entry(path, byteArrayOf(1))))
            assertCardError(CardError.NOT_A_CARD) { importer().import(FileSource(f)) }
            assertEquals("leftovers after $bad: ${leftovers()}", emptyList<File>(), leftovers())
            assertEquals(listOf("files"), root.list()!!.toList()) // nothing escaped next to filesDir
        }
    }

    @Test
    fun entryOutsideTheCardFoldersIsRejectedEvenWithAGoodName() {
        val f = card(manifest(model = null, idle = emptyList(), emotions = emptyMap()), listOf(entry("evil.txt", byteArrayOf(1))))
        assertCardError(CardError.NOT_A_CARD) { importer().import(FileSource(f)) }
        assertEquals(emptyList<File>(), leftovers())
    }

    @Test
    fun duplicateEntryNamesAreRejected() {
        // ZipOutputStream refuses duplicates, so write two names and make them equal in the raw bytes.
        val raw = ByteArrayOutputStream().also {
            CardWriter.write(png, manifest(idle = emptyList(), emotions = emptyMap()), listOf(
                entry("files/model/aaa.pmx", byteArrayOf(1)), entry("files/model/bbb.pmx", byteArrayOf(2)),
            ), it)
        }.toByteArray()
        val s = String(raw, Charsets.ISO_8859_1).replace("bbb.pmx", "aaa.pmx")
        val f = tmp.newFile().also { it.writeBytes(s.toByteArray(Charsets.ISO_8859_1)) }
        assertCardError(CardError.NOT_A_CARD) { importer().import(FileSource(f)) }
        assertEquals(emptyList<File>(), leftovers())
    }

    @Test
    fun modelOverTheLimitsIsTooLargeAndLeavesNothing() {
        val f = card(entries = defaultEntries + entry("files/model/more.bin", byteArrayOf(9)))
        assertCardError(CardError.TOO_LARGE) { importer(CardImporter.Limits(modelFiles = 2)).import(FileSource(f)) }
        assertEquals(emptyList<File>(), leftovers())
        assertCardError(CardError.TOO_LARGE) { importer(CardImporter.Limits(modelBytes = 4)).import(FileSource(f)) }
        assertEquals(emptyList<File>(), leftovers())
    }

    @Test
    fun motionOverTheLimitIsTooLarge() {
        assertCardError(CardError.TOO_LARGE) { importer(CardImporter.Limits(motionBytes = 1)).import(FileSource(card())) }
        assertEquals(emptyList<File>(), leftovers())
    }

    @Test
    fun tooManyMotionEntriesIsTooLargeAndLeavesNothing() {
        val motions = (0 until 3).map { entry("files/motions/$it-m.vmd", ByteArray(0)) } // empty files escape the byte limits
        val m = manifest(model = null, idle = emptyList(), emotions = emptyMap())
        assertCardError(CardError.TOO_LARGE) { importer(CardImporter.Limits(motionFiles = 2)).import(FileSource(card(m, motions))) }
        assertEquals(emptyList<File>(), leftovers())
    }

    @Test
    fun wholeCardOverTheLimitIsTooLarge() {
        assertCardError(CardError.TOO_LARGE) { importer(CardImporter.Limits(cardBytes = 5)).import(FileSource(card())) }
        assertEquals(emptyList<File>(), leftovers())
    }

    @Test
    fun cancellationCleansUp() {
        var calls = 0
        try {
            importer().import(FileSource(card()), checkpoint = { if (++calls == 2) throw CancellationException("stop") })
            fail("expected cancellation")
        } catch (_: CancellationException) {
        }
        assertEquals(emptyList<File>(), leftovers())
    }

    @Test
    fun manifestFieldsAreSanitizedLikeTheEditor() {
        val motions = (0 until 30).map { entry("files/motions/$it-m.vmd", byteArrayOf(it.toByte())) }
        val morphs = (0 until 12).map { MorphSpec("m$it", 5f) }
        val m = manifest(
            name = "あ".repeat(80), persona = "a\u0000b", x = -9f, scale = 99f,
            model = null, idle = (0 until 30).map { "motions/$it-m.vmd" },
            emotions = mapOf("joy" to CardEmotion(morphs, null), "bogus" to CardEmotion(emptyList(), null)),
        )
        val c = importer().import(FileSource(card(m, motions)))
        assertEquals(40, c.displayName.length)
        assertFalse(c.persona.contains('\u0000'))
        assertEquals(-1f, c.transform.x, 0f)
        assertEquals(3f, c.transform.scale, 0f)
        assertEquals(20, c.idleVmds.size)
        val joy = c.emotionMap.getValue(Emotion.JOY)
        assertEquals(8, joy.morphs.size)
        assertTrue(joy.morphs.all { it.weight == 1f })
        assertEquals(setOf(Emotion.JOY), c.emotionMap.keys)
    }

    @Test
    fun blankNameFallsBackToADefault() {
        val c = importer().import(FileSource(card(manifest(name = "  \n "))))
        assertEquals("キャラクター", c.displayName)
    }

    @Test
    fun missingReferencedFilesAreDropped() {
        val m = manifest(model = "model/none.pmx", idle = listOf("motions/gone.vmd", "motions/0-idle.vmd"),
            emotions = mapOf("joy" to CardEmotion(listOf(MorphSpec("笑い", 1f)), "motions/nope.vmd")))
        val c = importer().import(FileSource(card(m)))
        assertNull(c.modelPmx)
        assertEquals(1, c.idleVmds.size)
        assertNull(c.emotionMap.getValue(Emotion.JOY).actionVmd)
    }

    private class FlakySource(private val inner: RandomAccessSource, private val failOnOpen: Int, private val message: String) : RandomAccessSource {
        private var opens = 0
        override val size get() = inner.size
        override fun openAt(offset: Long): InputStream {
            if (++opens >= failOnOpen) throw IOException(message)
            return inner.openAt(offset)
        }
        override fun close() = inner.close()
    }

    @Test
    fun ioErrorsMapToTheirCategory() {
        val f = card()
        assertCardError(CardError.NO_SPACE) { importer().import(FlakySource(FileSource(f), 3, "No space left on device")) }
        assertEquals(emptyList<File>(), leftovers())
        assertCardError(CardError.IO) { importer().import(FlakySource(FileSource(f), 3, "boom")) }
        assertEquals(emptyList<File>(), leftovers())
    }
}
