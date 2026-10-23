package uk.nordtek.characterchat.character

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.data.AppDatabase
import uk.nordtek.characterchat.data.CharacterEntity

@RunWith(RobolectricTestRunner::class)
class CharacterRepositoryTest {
    private lateinit var db: AppDatabase
    private lateinit var repo: CharacterRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = CharacterRepository(db.characterDao())
    }

    @After
    fun tearDown() = db.close()

    private fun sample(id: Long = 0) = Character(
        id = id,
        displayName = "Miku",
        modelPmx = "m/miku.pmx",
        persona = "cheerful",
        idleVmds = listOf("idle1.vmd", "idle2.vmd"),
        emotionMap = mapOf(
            Emotion.JOY to EmotionAction(listOf(MorphSpec("smile", 1f)), "joy.vmd"),
            Emotion.SAD to EmotionAction(listOf(MorphSpec("sad", 0.5f)), null),
        ),
        transform = Transform(0.1f, -0.2f, 1.5f, 30f),
    )

    @Test
    fun saveGetDelete() = runBlocking {
        val id = repo.save(sample())
        assertEquals(sample(id), repo.get(id))
        assertEquals(listOf(sample(id)), repo.observeAll().first())

        val updated = sample(id).copy(displayName = "Rin")
        assertEquals(id, repo.save(updated))
        assertEquals("Rin", repo.get(id)?.displayName)

        repo.delete(id)
        assertNull(repo.get(id))
        assertEquals(emptyList<Character>(), repo.observeAll().first())
    }

    @Test
    fun editingExistingCharacterKeepsChildRowsAlive() = runBlocking {
        val id = repo.save(sample())
        val sql = db.openHelper.writableDatabase
        sql.execSQL("PRAGMA foreign_keys=ON")
        sql.execSQL(
            "CREATE TABLE child_probe (id INTEGER PRIMARY KEY, characterId INTEGER NOT NULL " +
                "REFERENCES characters(id) ON DELETE CASCADE)",
        )
        sql.execSQL("INSERT INTO child_probe (id, characterId) VALUES (1, $id)")

        repo.save(sample(id).copy(displayName = "Edited"))

        sql.query("SELECT COUNT(*) FROM child_probe").use {
            it.moveToFirst()
            assertEquals(1, it.getInt(0))
        }
    }

    @Test
    fun edgeValuesRoundTrip() = runBlocking {
        val c = sample().copy(
            modelPmx = null,
            idleVmds = emptyList(),
            emotionMap = mapOf(
                Emotion.JOY to EmotionAction(listOf(MorphSpec("にこり", 0.7f)), null),
                Emotion.SHY to EmotionAction(emptyList(), null),
            ),
        )
        val id = repo.save(c)
        assertEquals(c.copy(id = id), repo.get(id))
    }

    @Test
    fun corruptJsonFallsBackToEmpty() = runBlocking {
        val id = db.characterDao().upsert(
            CharacterEntity(
                displayName = "Bad", modelPmx = null, persona = "",
                idleVmdsJson = "not json", emotionMapJson = "{broken",
                x = 0f, y = 0f, scale = 1f, rotYDeg = 0f,
            ),
        )
        val c = repo.get(id)!!
        assertEquals(emptyMap<Emotion, EmotionAction>(), c.emotionMap)
        assertEquals(emptyList<String>(), c.idleVmds)
    }

    @Test
    fun unknownKeysAndEmotionsAreIgnored() = runBlocking {
        val id = db.characterDao().upsert(
            CharacterEntity(
                displayName = "Old", modelPmx = null, persona = "",
                idleVmdsJson = "[]",
                emotionMapJson = """{"joy":{"morphs":[],"actionVmd":"a.vmd","extra":1},"bogus":{"morphs":[],"actionVmd":null}}""",
                x = 0f, y = 0f, scale = 1f, rotYDeg = 0f,
            ),
        )
        val c = repo.get(id)!!
        assertEquals(setOf(Emotion.JOY), c.emotionMap.keys)
        assertEquals("a.vmd", c.emotionMap[Emotion.JOY]?.actionVmd)
    }
}
