package uk.nordtek.characterchat.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.Flow
import uk.nordtek.characterchat.R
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
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var noticeRes by remember { mutableStateOf<Int?>(null) }
    val callbacks = remember(viewModel, onOpenSessions, onOpenSettings, onVoiceToggle, context) {
        ChatCallbacks(
            onSend = viewModel::send,
            onRetry = viewModel::retry,
            onOpenSessions = onOpenSessions,
            onOpenSettings = onOpenSettings,
            onNewConversation = viewModel::newConversation,
            onSwitchCharacter = viewModel::switchCharacter,
            onSwitchLlm = viewModel::switchLlm,
            onCopy = { copyToClipboard(context, it) },
            onReport = { id -> sendReport(context, viewModel.report(id)) },
            onVoiceToggle = onVoiceToggle,
        )
    }
    ChatScreenContent(
        state = state,
        callbacks = callbacks,
        modifier = modifier,
        llmChoices = llmChoices,
        voiceActive = voiceActive,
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
