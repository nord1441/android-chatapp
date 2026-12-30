package uk.nordtek.characterchat.ui

import kotlinx.coroutines.flow.flowOf
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import uk.nordtek.characterchat.R
import uk.nordtek.characterchat.ui.chat.saveToGallery
import uk.nordtek.characterchat.data.BackgroundSetting
import uk.nordtek.characterchat.data.LlmSelection

/**
 * The chat screen: wires the [ChatViewModel] to the stateless [ChatScreenContent] and the real [AvatarLayer].
 *
 * @param background the persisted background (container.settings.background).
 * @param llmChoices selectable LLMs for the top-bar switcher (container.llmChoices: per provider with a key, its last model).
 */
@Composable
fun ChatScreen(
    viewModel: ChatViewModel,
    background: Flow<BackgroundSetting?>,
    onOpenSessions: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    llmChoices: List<LlmSelection> = emptyList(),
    voiceActive: Boolean = false,
    onVoiceToggle: () -> Unit = {},
    photoRoot: File = File("attachments"),
    notionLoginRequired: Flow<Boolean> = flowOf(false),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val loginRequired by notionLoginRequired.collectAsStateWithLifecycle(initialValue = false)
    var noticeRes by remember { mutableStateOf<Int?>(null) }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(ChatViewModel.MAX_PHOTOS)) { uris ->
        viewModel.addPhotos(uris)
    }
    // The pending camera file survives process death while the camera app is in front.
    var pendingCamera by rememberSaveable { mutableStateOf<String?>(null) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val file = pendingCamera?.let(::File)
        pendingCamera = null // handled; later cleanups may now remove it
        if (ok && file != null && file.length() > 0) {
            // Keep a copy in the gallery too (the temp file is removed later, so copy before that happens).
            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch { saveToGallery(context.applicationContext, file) }
            // addPhotos copies the picture asynchronously, so the temp file is removed with the next capture / screen start.
            viewModel.addPhotos(listOf(Uri.fromFile(file)))
        } else {
            file?.delete()
        }
    }
    LaunchedEffect(Unit) { // pendingCamera is already restored here; a capture in flight must survive recreation
        val keep = pendingCamera?.let(::File)
        withContext(Dispatchers.IO) { clearStaleCameraFiles(cameraDir(context), keep) }
    }
    // A key saved or replaced for the selected provider changes its capability without changing the selection.
    LaunchedEffect(viewModel, llmChoices) { viewModel.recheckPhotoSupport() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.recheckPhotoSupport() }
    val callbacks = remember(viewModel, onOpenSessions, onOpenSettings, onVoiceToggle, context) {
        ChatCallbacks(
            onSend = { viewModel.send() },
            onDraftChange = viewModel::setDraftText,
            onAttachGallery = { gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
            onAttachCamera = {
                val dir = cameraDir(context).apply { mkdirs() }
                clearStaleCameraFiles(dir, pendingCamera?.let(::File))
                val file = File.createTempFile("camera", ".jpg", dir)
                pendingCamera = file.path
                camera.launch(FileProvider.getUriForFile(context, context.packageName + ".photos", file))
            },
            onAttachPressed = viewModel::onAttachPressed,
            onRemovePhoto = viewModel::removePhoto,
            onRetryWithoutPhotos = viewModel::retryWithoutPhotos,
            onDismissNotice = viewModel::dismissNotice,
            onRetry = viewModel::retry,
            onOpenSessions = onOpenSessions,
            onOpenSettings = onOpenSettings,
            onNewConversation = viewModel::newConversation,
            onSwitchCharacter = viewModel::switchCharacter,
            onSwitchLlm = viewModel::switchLlm,
            onCopy = { copyToClipboard(context, it) },
            onReport = { id -> sendReport(context, viewModel.report(id)) },
            onVoiceToggle = onVoiceToggle,
            onBranchEdit = viewModel::startBranchEdit,
            onCancelBranch = viewModel::cancelBranchEdit,
        )
    }
    ChatScreenContent(
        state = state,
        callbacks = callbacks,
        modifier = modifier,
        llmChoices = llmChoices,
        photoRoot = photoRoot,
        voiceActive = voiceActive,
        notionLoginRequired = loginRequired,
        avatarNotice = noticeRes?.let { androidx.compose.ui.res.stringResource(it) },
        avatarLayer = { shiftX -> AvatarLayer(viewModel, background, onNoticeRes = { noticeRes = it }, shiftX = shiftX) },
    )
}

private fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText(null, text))
    Toast.makeText(context, R.string.chat_copied, Toast.LENGTH_SHORT).show()
}

/** Opens a mail chooser prefilled from [draft]; never crashes when no mail app exists. */
private fun sendReport(context: Context, draft: ReportDraft?) {
    if (draft == null) {
        Toast.makeText(context, R.string.chat_report_unavailable, Toast.LENGTH_SHORT).show()
        return
    }
    val intent = Intent(Intent.ACTION_SENDTO).apply {
        data = Uri.parse("mailto:" + Uri.encode(draft.recipient, "@,"))
        putExtra(Intent.EXTRA_EMAIL, arrayOf(draft.recipient).filter { it.isNotEmpty() }.toTypedArray())
        putExtra(Intent.EXTRA_SUBJECT, draft.subject)
        putExtra(Intent.EXTRA_TEXT, draft.body)
    }
    try {
        context.startActivity(Intent.createChooser(intent, context.getString(R.string.chat_report_chooser)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, R.string.chat_report_no_app, Toast.LENGTH_LONG).show()
    }
}

private fun cameraDir(context: Context) = File(context.cacheDir, "camera")

/** Deletes everything in [dir] except [keep] (the capture currently in flight, if any). */
internal fun clearStaleCameraFiles(dir: File, keep: File?) {
    dir.listFiles()?.forEach { if (keep == null || it.absoluteFile != keep.absoluteFile) it.delete() }
}
