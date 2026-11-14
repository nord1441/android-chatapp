package uk.nordtek.characterchat.card

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.character.CharacterRepository
import uk.nordtek.characterchat.character.EmotionAction
import uk.nordtek.characterchat.character.MorphSpec
import uk.nordtek.characterchat.character.Transform
import uk.nordtek.characterchat.character.assetPaths
import uk.nordtek.characterchat.data.AppDatabase
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
class CardPortTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: AppDatabase
    private lateinit var characters: CharacterRepository
    private lateinit var filesDir: File
    private val released = mutableListOf<Collection<String>>()
    private var idleCalls = 0
    private var saveError: Exception? = null
    private var picture = CardPicture { byteArrayOf(0x89.toByte(), 80, 78, 71, 1) }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        characters = CharacterRepository(db.characterDao())
        filesDir = tmp.newFolder("files")
    }

    @After
    fun tearDown() = runCatching { db.close() }.let { }

    private fun service() = CardService(
        exporter = CardExporter(filesDir), importer = CardImporter(filesDir), picture = { picture.render(it) },
        save = { c -> saveError?.let { throw it }; characters.save(c) },
        releaseAssets = { paths ->
            released += paths
            // like CharacterAssets: a model's whole folder (models/<token>) goes, a motion is one file
            paths.forEach { f -> File(f).let { if (it.parentFile?.parentFile?.name == "models") it.parentFile!!.deleteRecursively() else it.delete() } }
        },
        awaitIdle = { idleCalls++ },
        io = Dispatchers.Unconfined,
    )

    private fun write(path: String, bytes: ByteArray) = File(filesDir, path).also { it.parentFile!!.mkdirs(); it.writeBytes(bytes) }

    private fun character(): Character {
        val pmx = write("models/m1/a.pmx", byteArrayOf(1, 2, 3)).path
        val idle = write("motions/tok-idle.vmd", byteArrayOf(4)).path
        return Character(0, "理佐", pmx, "ていねい", listOf(idle), mapOf(Emotion.JOY to EmotionAction(listOf(MorphSpec("笑い", 1f)), null)), Transform(0f, 0f, 1f, 0f))
    }

    private fun cardFile(c: Character): FileSource {
        val out = ByteArrayOutputStream()
        runBlocking { service().exportTo(c, out) }
        return FileSource(tmp.newFile().also { it.writeBytes(out.toByteArray()) })
    }

    @Test
    fun exportThenImportKeepsTheCharacterAndSavesItAsNew() = runBlocking {
        val card = cardFile(character())
        val id = service().importFrom(card)
        assertTrue(id > 0)
        val c = characters.get(id)!!
        assertEquals("理佐", c.displayName)
        assertEquals(listOf(MorphSpec("笑い", 1f)), c.emotionMap.getValue(Emotion.JOY).morphs)
        assertTrue(File(c.modelPmx!!).isFile)
        assertTrue(idleCalls > 0) // waited for a running start-up sweep before creating files
    }

    @Test
    fun aFileThatIsNotACardChangesNothing() = runBlocking {
        val notCard = FileSource(tmp.newFile().also { it.writeBytes(byteArrayOf(1, 2, 3, 4)) })
        try { service().importFrom(notCard); fail() } catch (e: CardException) { assertEquals(CardError.NOT_A_CARD, e.error) }
        assertTrue(characters.observeAll().first().isEmpty())
    }

    @Test
    fun aSaveFailureReleasesTheImportedFiles() = runBlocking {
        val card = cardFile(character())
        val before = filesDir.walkTopDown().filter { it.isFile }.map { it.path }.toSet()
        saveError = java.io.IOException("disk") // saving now fails
        try { service().importFrom(card); fail() } catch (e: CardException) { assertEquals(CardError.IO, e.error) }
        assertEquals(1, released.size)
        val after = filesDir.walkTopDown().filter { it.isFile }.map { it.path }.toSet()
        assertEquals(before, after) // the imported model and motion are gone again
    }

    @Test
    fun aFailingPictureIsReportedAndNothingIsWritten() = runBlocking {
        picture = CardPicture { throw CardException(CardError.SNAPSHOT_FAILED) }
        val out = ByteArrayOutputStream()
        try { service().exportTo(character(), out); fail() } catch (e: CardException) { assertEquals(CardError.SNAPSHOT_FAILED, e.error) }
        assertEquals(0, out.size())
    }

    @Test
    fun importedCharacterIsIndependentOfTheOriginal() = runBlocking {
        val original = character()
        val id = service().importFrom(cardFile(original))
        val c = characters.get(id)!!
        assertFalse(c.assetPaths().any { it in original.assetPaths() })
    }
}
