package uk.nordtek.characterchat.card

import android.os.ParcelFileDescriptor
import java.io.BufferedInputStream
import java.io.InputStream

/**
 * A seekable card file behind a [ParcelFileDescriptor] (a picked document). Every [openAt] uses its own duplicate (so
 * closing one stream never closes the source), but duplicates SHARE the file offset: open one stream at a time.
 */
class FdSource(private val pfd: ParcelFileDescriptor) : RandomAccessSource {
    override val size: Long = pfd.statSize

    override fun openAt(offset: Long): InputStream {
        val input = ParcelFileDescriptor.AutoCloseInputStream(pfd.dup())
        try {
            input.channel.position(offset) // fails for a pipe: the caller maps the IOException to CardError.IO
        } catch (t: Throwable) {
            input.close(); throw t
        }
        return BufferedInputStream(input, 64 * 1024)
    }

    override fun close() = pfd.close()
}
