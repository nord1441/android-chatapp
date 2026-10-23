package uk.nordtek.characterchat.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * PLACEHOLDER (Task 19 replaces the body, keeping this signature).
 *
 * Final intended contract: lists past sessions (newest first, grouped by character); tapping a row calls
 * [onResume] with the session id (the host then calls `ChatViewModel.resume(id)` and navigates back to the chat);
 * swipe/long-press delete calls [onDelete] (`ChatViewModel.deleteSession`); [onBack] returns to the chat.
 */
@Composable
fun SessionListScreen(
    onBack: () -> Unit,
    onResume: (sessionId: Long) -> Unit,
    onDelete: (sessionId: Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    PlaceholderScreen(titleRes = uk.nordtek.characterchat.R.string.sessions_title, onBack = onBack, modifier = modifier)
}
