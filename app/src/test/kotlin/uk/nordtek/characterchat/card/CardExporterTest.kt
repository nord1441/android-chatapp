package uk.nordtek.characterchat.card

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.character.EmotionAction
import uk.nordtek.characterchat.character.MorphSpec
import uk.nordtek.characterchat.character.Transform
import java.io.ByteArrayOutputStream
import java.io.File

class CardExporterTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var filesDir: File
    private val png = byteArrayOf(0x89.toByte(), 80, 78, 71, 9, 9, 9)
    private var tokens = 0

    @Before
    fun setUp() {
        filesDir = tmp.newFolder("files")
        tokens = 0
    }

    private fun write(path: String, bytes: ByteArray): File = File(filesDir, path).also { it.parentFile!!.mkdirs(); it.writeBytes(bytes) }

    /** A character like the app stores: model under models/<token>/, motions as motions/<token>-<name>.vmd. */
    private fun character(withModel: Boolean = true): Character {
        val pmx = if (withModel) write("models/m1111222233334444/a.pmx", byteArrayOf(1, 2, 3)).path else null
        if (withModel) write("models/m1111222233334444/tex/t.png", byteArrayOf(4, 5))
        val idle = write("motions/aaaabbbbccccdddd-idle.vmd", byteArrayOf(6)).path
        val wave = write("motions/aaaabbbbccccdddd-wave.vmd", byteArrayOf(7, 8)).path
        return Character(
            id = 5, displayName = "理佐", modelPmx = pmx, persona = "ていねい", idleVmds = listOf(idle),
            emotionMap = mapOf(Emotion.JOY to EmotionAction(listOf(MorphSpec("笑い", 0.8f)), wave)),
            transform = Transform(0.1f, -0.2f, 1.5f, 30f),
        )
    }

    private fun exporter(limits: CardImporter.Limits = CardImporter.Limits()) = CardExporter(filesDir, limits)

    private fun export(c: Character, limits: CardImporter.Limits = CardImporter.Limits()): ByteArray {
        val out = ByteArrayOutputStream()
        exporter(limits).export(c, png, out)
        return out.toByteArray()
    }

    private fun source(bytes: ByteArray) = FileSource(tmp.newFile().also { it.writeBytes(bytes) })

    private fun importerInto(dir: File) = CardImporter(dir, newToken = { "imp${tokens++}" })

    private fun assertCardError(expected: CardError, block: () -> Unit) {
        try {
            block(); fail("expected CardException($expected)")
        } catch (e: CardException) {
            assertEquals(expected, e.error)
        }
    }

    @Test
    fun roundTripThroughImporterRestoresTheCharacter() {
        val original = character()
        val bytes = export(original)
        val target = tmp.newFolder("other-device")
        val c = importerInto(target).import(source(bytes))
        assertEquals("理佐", c.displayName)
        assertEquals("ていねい", c.persona)
        assertEquals(original.transform, c.transform)
        assertEquals(original.emotionMap.getValue(Emotion.JOY).morphs, c.emotionMap.getValue(Emotion.JOY).morphs)
        assertArrayEquals(byteArrayOf(1, 2, 3), File(c.modelPmx!!).readBytes())
        assertArrayEquals(byteArrayOf(4, 5), File(File(c.modelPmx!!).parentFile, "tex/t.png").readBytes())
        assertArrayEquals(byteArrayOf(6), File(c.idleVmds.single()).readBytes())
        assertArrayEquals(byteArrayOf(7, 8), File(c.emotionMap.getValue(Emotion.JOY).actionVmd!!).readBytes())
        assertTrue(c.modelPmx!!.startsWith(target.path)) // new location, not the original files
    }

    @Test
    fun modelNestedInASubfolderKeepsItsRelativePath() {
        val pmx = write("models/m9999/sub/deep/a.pmx", byteArrayOf(1))
        write("models/m9999/tex/t.png", byteArrayOf(2)) // a sibling of the .pmx's folder, still part of the model
        val c = Character(1, "x", pmx.path, "", emptyList(), emptyMap(), Transform(0f, 0f, 1f, 0f))
        val back = importerInto(tmp.newFolder("t")).import(source(export(c)))
        assertTrue(File(back.modelPmx!!).path.endsWith("sub/deep/a.pmx"))
        assertTrue(File(File(back.modelPmx!!).parentFile!!.parentFile!!.parentFile, "tex/t.png").isFile)
    }

    @Test
    fun cardStartsWithThePngBytes() {
        val bytes = export(character())
        assertArrayEquals(png, bytes.copyOfRange(0, png.size))
    }

    @Test
    fun settingsOnlyCardWhenThereIsNoModel() {
        val c = character(withModel = false).copy(idleVmds = emptyList(), emotionMap = emptyMap())
        val back = importerInto(tmp.newFolder("t")).import(source(export(c)))
        assertNull(back.modelPmx)
        assertEquals("理佐", back.displayName)
    }

    @Test
    fun missingFilesAreDroppedNotFatal() {
        val c = character()
        File(c.modelPmx!!).delete()
        val gone = write("motions/zzzzzzzzzzzzzzzz-gone.vmd", byteArrayOf(1))
        val withGone = c.copy(idleVmds = c.idleVmds + gone.path)
        gone.delete()
        val back = importerInto(tmp.newFolder("t")).import(source(export(withGone)))
        assertNull(back.modelPmx)
        assertEquals(1, back.idleVmds.size)
    }

    @Test
    fun pathsOutsideOurFoldersAreIgnored() {
        val outside = tmp.newFile("secret.pmx").also { it.writeBytes(byteArrayOf(66)) }
        val c = character().copy(modelPmx = outside.path, idleVmds = listOf(outside.path))
        val bytes = export(c)
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains("secret"))
        val back = importerInto(tmp.newFolder("t")).import(source(bytes))
        assertNull(back.modelPmx)
        assertTrue(back.idleVmds.isEmpty())
    }

    @Test
    fun oversizedModelOrMotionIsTooLargeAndNothingIsWritten() {
        val c = character()
        for (limits in listOf(
            CardImporter.Limits(modelFiles = 1), CardImporter.Limits(modelBytes = 4),
            CardImporter.Limits(motionBytes = 1), CardImporter.Limits(cardBytes = 5),
        )) {
            val out = ByteArrayOutputStream()
            assertCardError(CardError.TOO_LARGE) { exporter(limits).export(c, png, out) }
            assertEquals("nothing may be written for $limits", 0, out.size())
        }
    }

    @Test
    fun tooManyMotionsIsTooLargeAndNothingIsWritten() {
        val idle = (0 until 3).map { write("motions/aaaabbbbccccdd0$it-m$it.vmd", byteArrayOf(it.toByte())).path }
        val c = character(withModel = false).copy(idleVmds = idle, emotionMap = emptyMap())
        val out = ByteArrayOutputStream()
        assertCardError(CardError.TOO_LARGE) { exporter(CardImporter.Limits(motionFiles = 2)).export(c, png, out) }
        assertEquals(0, out.size())
    }

    @Test
    fun exportedManifestHasNoAbsolutePathsOrTokens() {
        val c = character()
        val bytes = export(c)
        val m = CardReader.open(source(bytes)).manifest
        val paths = listOfNotNull(m.modelPmx) + m.idleVmds + m.emotions.values.mapNotNull { it.actionVmd }
        assertTrue(paths.isNotEmpty())
        paths.forEach {
            assertFalse(it, it.startsWith("/"))
            assertFalse(it, it.contains("1111222233334444"))
            assertFalse(it, it.contains("aaaabbbbccccdddd"))
            assertFalse(it, it.contains(filesDir.path))
        }
        val names = mutableListOf<String>()
        CardReader.open(source(bytes)).forEachEntry { p, _ -> names += p }
        names.forEach { assertFalse(it, it.contains("1111222233334444") || it.contains("aaaabbbbccccdddd")) }
    }

    @Test
    fun sameMotionUsedTwiceIsStoredOnce() {
        val c = character()
        val idle = c.idleVmds.single()
        val twice = c.copy(emotionMap = mapOf(Emotion.JOY to EmotionAction(emptyList(), idle)))
        val names = mutableListOf<String>()
        CardReader.open(source(export(twice))).forEachEntry { p, _ -> if (p.startsWith(CardFormat.MOTION_DIR)) names += p }
        assertEquals(1, names.size)
    }
}
