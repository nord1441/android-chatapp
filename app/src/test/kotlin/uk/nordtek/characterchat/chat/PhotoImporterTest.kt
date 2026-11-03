package uk.nordtek.characterchat.chat

import android.graphics.Bitmap
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoImporterTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var dir: File
    private lateinit var importer: PhotoImporter

    @Before fun setUp() {
        dir = File(tmp.root, "attachments")
        importer = PhotoImporter(
            ApplicationProvider.getApplicationContext<android.content.Context>().contentResolver,
            DirAttachmentFiles(dir),
        )
    }

    private fun bitmapFile(name: String, w: Int, h: Int, format: Bitmap.CompressFormat): File {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(0xFF3366CC.toInt())
        return File(tmp.newFolder(), name).also { f -> f.outputStream().use { bmp.compress(format, 95, it) } }
    }

    @Test fun sizingKeepsAspectRatio() {
        assertEquals(1568 to 1176, PhotoSizing.target(4000, 3000))
        assertEquals(1000 to 800, PhotoSizing.target(1000, 800))
        assertEquals(1176 to 1568, PhotoSizing.target(3000, 4000))
    }

    @Test fun importDownscalesToMaxLongSide() = runBlocking {
        val src = bitmapFile("big.png", 3000, 2000, Bitmap.CompressFormat.PNG)
        val a = importer.import(Uri.fromFile(src))
        assertNotNull(a)
        assertEquals(1568, a!!.width)
        assertEquals(1045, a.height)
        assertEquals("image/jpeg", a.mimeType)
        val bytes = File(dir, a.path).readBytes()
        assertEquals(0xFF.toByte(), bytes[0])
        assertEquals(0xD8.toByte(), bytes[1])
    }

    @Test fun importAppliesExifRotationAndDropsExif() = runBlocking {
        val src = bitmapFile("rot.jpg", 400, 200, Bitmap.CompressFormat.JPEG)
        ExifInterface(src.absolutePath).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            setAttribute(ExifInterface.TAG_GPS_LATITUDE, "35/1,40/1,0/1")
            setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
            saveAttributes()
        }
        val a = importer.import(Uri.fromFile(src))
        assertNotNull(a)
        assertEquals(200, a!!.width)
        assertEquals(400, a.height)
        val out = ExifInterface(File(dir, a.path).absolutePath)
        assertNull(out.getAttribute(ExifInterface.TAG_GPS_LATITUDE))
        val o = out.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED)
        assertTrue(o == ExifInterface.ORIENTATION_UNDEFINED || o == ExifInterface.ORIENTATION_NORMAL)
    }

    @Test fun importReturnsNullForNonImage() = runBlocking {
        val src = File(tmp.newFolder(), "a.txt").also { it.writeText("hello") }
        assertNull(importer.import(Uri.fromFile(src)))
        assertTrue(dir.list().orEmpty().isEmpty())
    }

    @Test fun discardDeletesFile() = runBlocking {
        val src = bitmapFile("d.png", 100, 100, Bitmap.CompressFormat.PNG)
        val a = importer.import(Uri.fromFile(src))!!
        importer.discard(a)
        assertTrue(dir.list().orEmpty().isEmpty())
    }

    private fun failingImporter(encoder: (Bitmap, java.io.OutputStream) -> Boolean) = PhotoImporter(
        ApplicationProvider.getApplicationContext<android.content.Context>().contentResolver,
        DirAttachmentFiles(dir),
        encoder,
    )

    @Test fun compressReturningFalseLeavesNoFile() = runBlocking {
        val src = bitmapFile("p.png", 100, 100, Bitmap.CompressFormat.PNG)
        val imp = failingImporter { _, os -> os.write(1); false }
        assertNull(imp.import(Uri.fromFile(src)))
        assertTrue(dir.list().orEmpty().isEmpty())
    }

    @Test fun throwableDuringEncodeLeavesNoFile() = runBlocking {
        val src = bitmapFile("p.png", 100, 100, Bitmap.CompressFormat.PNG)
        val imp = failingImporter { _, os -> os.write(1); throw OutOfMemoryError() }
        assertNull(imp.import(Uri.fromFile(src)))
        assertTrue(dir.list().orEmpty().isEmpty())
    }
}
