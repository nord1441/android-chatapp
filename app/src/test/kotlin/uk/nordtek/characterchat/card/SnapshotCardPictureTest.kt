package uk.nordtek.characterchat.card

import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.character.Transform

@RunWith(RobolectricTestRunner::class)
class SnapshotCardPictureTest {
    @get:Rule val tmp = TemporaryFolder()

    private val pngMagic = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())
    private val calls = mutableListOf<String?>()

    private fun character(model: String?) = Character(1, "x", model, "", emptyList(), emptyMap(), Transform(0f, 0f, 1f, 0f))

    private fun picture(capture: (String?) -> Bitmap?) =
        SnapshotCardPicture({ model, _ -> calls += model; capture(model) }, Dispatchers.Unconfined)

    private fun plain() = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)

    @Test
    fun aMissingModelFileGivesAPlainPictureWithoutTryingToRenderIt() = runBlocking {
        val png = picture { if (it != null) null else plain() }.render(character("/nonexistent/a.pmx"))
        assertArrayEquals(pngMagic, png.copyOfRange(0, 4))
        assertEquals(listOf<String?>(null), calls)
    }

    @Test
    fun aModelThatFailsToRenderFallsBackToAPlainPicture() = runBlocking {
        val pmx = tmp.newFile("a.pmx").path
        val png = picture { if (it != null) null else plain() }.render(character(pmx))
        assertArrayEquals(pngMagic, png.copyOfRange(0, 4))
        assertEquals(listOf<String?>(pmx, null), calls)
    }

    @Test
    fun noPictureAtAllIsSnapshotFailed() = runBlocking {
        try {
            picture { null }.render(character(null)); fail()
        } catch (e: CardException) {
            assertEquals(CardError.SNAPSHOT_FAILED, e.error)
        }
    }
}
