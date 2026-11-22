package uk.nordtek.characterchat.ui.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.nordtek.characterchat.R
import java.io.File

/** Largest power of two that keeps both sides at or above [targetPx] (>= 1). */
internal fun sampleSizeFor(width: Int, height: Int, targetPx: Int): Int {
    if (width <= 0 || height <= 0 || targetPx <= 0) return 1
    var s = 1
    while (width / (s * 2) >= targetPx && height / (s * 2) >= targetPx) s *= 2
    return s
}

/** Decodes [file] downsampled to roughly [targetPx] on the short side; null when it is missing or not an image. */
internal fun decodeSampled(file: File, targetPx: Int): Bitmap? {
    if (!file.isFile) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    val opts = BitmapFactory.Options().apply { inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, targetPx) }
    return BitmapFactory.decodeFile(file.path, opts)
}

@Composable
private fun rememberPhoto(file: File, targetPx: Int): State<ImageBitmap?> =
    produceState<ImageBitmap?>(null, file, targetPx) {
        value = withContext(Dispatchers.IO) { decodeSampled(file, targetPx)?.asImageBitmap() }
    }

/** A photo file decoded off the main thread; shows a grey placeholder until (or unless) it decodes. */
@Composable
fun PhotoImage(
    file: File,
    modifier: Modifier = Modifier,
    targetPx: Int = 256,
    contentScale: ContentScale = ContentScale.Crop,
) {
    val bmp by rememberPhoto(file, targetPx)
    val b = bmp
    if (b == null) {
        Box(modifier.background(Color.Gray.copy(alpha = 0.4f)))
    } else {
        Image(b, contentDescription = null, modifier = modifier, contentScale = contentScale)
    }
}

/** Full-screen view of one photo; tap anywhere or the close button to dismiss. */
@Composable
fun PhotoViewer(file: File, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val closeDesc = stringResource(R.string.chat_photo_close)
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        Box(
            Modifier.fillMaxSize().background(Color.Black).testTag(ChatTags.PHOTO_VIEWER).clickable(onClick = onDismiss),
        ) {
            PhotoImage(file, Modifier.fillMaxSize(), targetPx = 2048, contentScale = ContentScale.Fit)
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp).sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .semantics { contentDescription = closeDesc },
            ) { Text("✕", color = Color.White) }
            val saveDesc = stringResource(R.string.chat_photo_save)
            TextButton(
                onClick = {
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) { saveToGallery(context, file) }
                        Toast.makeText(context, if (ok) R.string.chat_photo_saved else R.string.chat_photo_save_failed, Toast.LENGTH_SHORT).show()
                    }
                },
                modifier = Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(8.dp).sizeIn(minHeight = 48.dp)
                    .semantics { contentDescription = saveDesc },
            ) { Text(saveDesc, color = Color.White) }
        }
    }
}
