package uk.nordtek.characterchat.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CameraCleanupTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun files(vararg names: String): File {
        val dir = tmp.newFolder("camera")
        names.forEach { File(dir, it).writeText("x") }
        return dir
    }

    @Test fun keepsThePendingCaptureAndDeletesTheRest() {
        val dir = files("a.jpg", "b.jpg", "c.jpg")
        clearStaleCameraFiles(dir, File(dir, "b.jpg"))
        assertEquals(listOf("b.jpg"), dir.list()!!.toList())
    }

    @Test fun deletesAllWhenNothingIsPending() {
        val dir = files("a.jpg", "b.jpg")
        clearStaleCameraFiles(dir, null)
        assertTrue(dir.list()!!.isEmpty())
    }

    @Test fun missingDirIsFine() {
        clearStaleCameraFiles(File(tmp.root, "nope"), null)
    }
}
