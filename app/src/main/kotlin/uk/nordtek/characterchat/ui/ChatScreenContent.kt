package uk.nordtek.characterchat.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import java.io.File
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import uk.nordtek.characterchat.ui.chat.PhotoImage
import uk.nordtek.characterchat.ui.chat.PhotoViewer
import uk.nordtek.characterchat.R
import uk.nordtek.characterchat.chat.MessageRow
import uk.nordtek.characterchat.data.LlmSelection
import uk.nordtek.characterchat.llm.LlmErrorKind
import uk.nordtek.characterchat.ui.chat.BubbleSide
import uk.nordtek.characterchat.ui.chat.ChatTags
import uk.nordtek.characterchat.ui.chat.HistoryMode
import uk.nordtek.characterchat.ui.chat.HistoryMode.Mode
import uk.nordtek.characterchat.ui.chat.bubbleAlignment
import uk.nordtek.characterchat.ui.chat.llmChoiceLabel
import uk.nordtek.characterchat.ui.chat.providerLabel
import uk.nordtek.characterchat.ui.chat.statusText
import kotlin.math.roundToInt

/** Everything the chat screen can ask of its owner. All defaults are no-ops (tests, previews). */
data class ChatCallbacks(
    val onSend: () -> Unit = {},
    val onDraftChange: (String) -> Unit = {},
    val onAttachCamera: () -> Unit = {},
    val onAttachGallery: () -> Unit = {},
    /** Called with a callback that opens the attach choices; the owner calls it when allowed (maybe later), else raises the "unsupported" notice. */
    val onAttachPressed: (open: () -> Unit) -> Unit = { it() },
    val onRemovePhoto: (Int) -> Unit = {},
    val onRetryWithoutPhotos: () -> Unit = {},
    val onDismissNotice: () -> Unit = {},
    val onRetry: () -> Unit = {},
    val onOpenSessions: () -> Unit = {},
    val onOpenSettings: () -> Unit = {},
    val onNewConversation: () -> Unit = {},
    val onSwitchCharacter: (Long) -> Unit = {},
    val onSwitchLlm: (LlmSelection) -> Unit = {},
    val onCopy: (String) -> Unit = {},
    val onReport: (Long) -> Unit = {},
    val onVoiceToggle: () -> Unit = {},
    /** Edit a sent user message and continue it as a branch (its id). */
    val onBranchEdit: (Long) -> Unit = {},
    val onCancelBranch: () -> Unit = {},
)

/** Wide screens (tablets, from nearly square to landscape): the character on the left, the thread on the right. */
internal const val WIDE_MIN_ASPECT = 0.9f
/** Share of the width the thread pane takes on a wide screen; the character is centred in the rest. */
internal const val WIDE_THREAD_FRACTION = 0.55f
/** Portrait: the character is centred at the left third and the history stays in the right third, so they never overlap. */
internal const val PORTRAIT_AVATAR_CENTER = 1f / 3f
internal const val PORTRAIT_THREAD_FRACTION = 0.36f

internal fun isWideLayout(widthPx: Int, heightPx: Int): Boolean = heightPx > 0 && widthPx.toFloat() / heightPx >= WIDE_MIN_ASPECT

/**
 * Extra horizontal offset (NDC-like, -1 = left edge) of the character: wide = the centre of the left pane,
 * portrait = the left third of the screen.
 */
internal fun avatarShift(wide: Boolean): Float = if (wide) -WIDE_THREAD_FRACTION else 2f * PORTRAIT_AVATAR_CENTER - 1f

private const val SCRIM_ALPHA = 0.55f
/** Smallest weight Compose accepts for the spacer; below this it is dropped. */
private const val MIN_WEIGHT = 0.001f
private val BUBBLE_MAX_WIDTH = 320.dp
/** Reading mode lets the thread span the whole width (over the character), so bubbles may be wider too. */
private val READING_BUBBLE_MAX_WIDTH = 600.dp

/**
 * Stateless chat UI (layout B): [avatarLayer] fills the screen behind a scrim, the history overlay and the
 * translucent top bar. The real avatar (SurfaceView) is injected so JVM tests can replace it.
 *
 * @param llmChoices selectable LLMs; defaults to the current selection only (the full list arrives with Task 19).
 * @param avatarNotice non-blocking notice about avatar load failures.
 */
@Composable
fun ChatScreenContent(
    state: ChatUiState,
    callbacks: ChatCallbacks,
    modifier: Modifier = Modifier,
    llmChoices: List<LlmSelection> = emptyList(),
    avatarNotice: String? = null,
    /** Voice conversation mode is running (the mic button then stops it). */
    voiceActive: Boolean = false,
    /** Directory holding the photo files (AppContainer.attachmentFiles.root). */
    photoRoot: File = File("attachments"),
    /** Notion is in use but logged out: memory and backup are stopped until the user logs in. */
    notionLoginRequired: Boolean = false,
    avatarLayer: @Composable (shiftX: Float) -> Unit,
) {
    var viewing by remember { mutableStateOf<File?>(null) }
    viewing?.let { PhotoViewer(it, onDismiss = { viewing = null }) }
    val density = LocalDensity.current
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var mode by rememberSaveable { mutableStateOf(Mode.NORMAL) }

    val newestKey = state.messages.lastOrNull()?.id to state.streamingText.isNotEmpty()
    val currentNewestKey by rememberUpdatedState(newestKey)
    LaunchedEffect(listState) {
        val enterPx = with(density) { 24.dp.roundToPx() }
        var lastKey = currentNewestKey
        snapshotFlow {
            listOf(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, if (listState.isScrollInProgress) 1 else 0, currentNewestKey.hashCode())
        }.collect { (index, offset, dragging, _) ->
            val key = currentNewestKey
            if (key != lastKey) { // a new item at the bottom: stay glued to it unless the user is reading
                lastKey = key
                if (mode == Mode.NORMAL) {
                    listState.scrollToItem(0)
                    return@collect
                }
            }
            mode = HistoryMode.nextMode(mode, index, offset, dragging == 1, enterPx)
        }
    }
    val reading by animateFloatAsState(if (mode == Mode.READING) 1f else 0f, label = "reading")
    val readingState = rememberUpdatedState(reading)

    BoxWithConstraints(modifier.fillMaxSize()) {
        val wide = isWideLayout(constraints.maxWidth, constraints.maxHeight)
        avatarLayer(avatarShift(wide))
        // Scrim over the avatar, below everything else (drawn only; no recomposition per animation frame).
        Box(Modifier.fillMaxSize().drawBehind { drawRect(Color.Black.copy(alpha = SCRIM_ALPHA * readingState.value)) })
        Column(Modifier.fillMaxSize()) {
            ChatTopBar(state, callbacks, llmChoices)
            Notices(state, callbacks, avatarNotice, notionLoginRequired)
            val history: @Composable (Modifier) -> Unit = { boxModifier ->
                Box(boxModifier) {
                    if (state.ready && state.character == null) {
                        NoCharacterHint(Modifier.align(Alignment.Center))
                    }
                    HistoryOverlay(
                        state = state,
                        listState = listState,
                        onCopy = callbacks.onCopy,
                        onReport = callbacks.onReport,
                        onBranchEdit = callbacks.onBranchEdit,
                        photoRoot = photoRoot,
                        onOpenPhoto = { viewing = it },
                        bubbleMaxWidth = if (mode == Mode.READING) READING_BUBBLE_MAX_WIDTH else BUBBLE_MAX_WIDTH,
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                    if (mode == Mode.READING) {
                        TextButton(
                            onClick = { mode = Mode.NORMAL; scope.launch { listState.animateScrollToItem(0) } },
                            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 8.dp).sizeIn(minHeight = 48.dp),
                        ) { Text(stringResource(R.string.chat_back_to_latest), color = Color.White) }
                    }
                }
            }
            val input: @Composable () -> Unit = {
                InputBar(
                    state = state,
                    callbacks = callbacks,
                    voiceActive = voiceActive,
                    photoRoot = photoRoot,
                    onSend = {
                        callbacks.onSend()
                        mode = Mode.NORMAL
                        scope.launch { listState.scrollToItem(0) }
                    },
                )
            }
            if (wide) { // history and input share the right pane; the character lives in the left one
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    val spacerWeight = (1f - WIDE_THREAD_FRACTION) * (1f - reading)
                    if (spacerWeight > MIN_WEIGHT) Spacer(Modifier.weight(spacerWeight))
                    Column(Modifier.weight(WIDE_THREAD_FRACTION + (1f - WIDE_THREAD_FRACTION) * reading).fillMaxHeight()) {
                        history(Modifier.weight(1f).fillMaxWidth())
                        input()
                    }
                }
            } else { // the history keeps to the right third (the character is at the left third); the input spans the width
                Column(Modifier.weight(1f).fillMaxWidth()) {
                    Row(Modifier.weight(1f).fillMaxWidth()) {
                        val spacerWeight = (1f - PORTRAIT_THREAD_FRACTION) * (1f - reading)
                        if (spacerWeight > MIN_WEIGHT) Spacer(Modifier.weight(spacerWeight))
                        history(Modifier.weight(PORTRAIT_THREAD_FRACTION + (1f - PORTRAIT_THREAD_FRACTION) * reading).fillMaxHeight())
                    }
                    input()
                }
            }
        }
    }
}

// ---- top bar -----------------------------------------------------------------------------------------------

@Composable
private fun ChatTopBar(state: ChatUiState, cb: ChatCallbacks, llmChoices: List<LlmSelection>) {
    Row(
        Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.35f)).statusBarsPadding().heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BarIconButton("☰", stringResource(R.string.chat_open_sessions), cb.onOpenSessions)

        var charMenu by remember { mutableStateOf(false) }
        Box(Modifier.weight(1f, fill = false)) {
            val name = state.character?.displayName ?: stringResource(R.string.chat_no_character_name)
            val desc = stringResource(R.string.chat_character_switcher)
            TextButton(
                onClick = { charMenu = true },
                modifier = Modifier.sizeIn(minHeight = 48.dp).semantics { contentDescription = desc },
            ) { Text("$name ▾", color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            DropdownMenu(expanded = charMenu, onDismissRequest = { charMenu = false }) {
                state.characters.forEach { c ->
                    DropdownMenuItem(text = { Text(c.displayName) }, onClick = { charMenu = false; cb.onSwitchCharacter(c.id) })
                }
            }
        }

        run { // a green dot beside the name while she is online, a red one while she is not
            val label = stringResource(if (state.online) R.string.chat_online else R.string.chat_offline)
            Box(
                Modifier.padding(start = 2.dp, end = 4.dp).size(10.dp)
                    .background(if (state.online) Color(0xFF3DDC5A) else Color(0xFFE5484D), CircleShape)
                    .testTag(if (state.online) ChatTags.ONLINE else ChatTags.OFFLINE)
                    .semantics { contentDescription = label },
            )
        }
        Box(Modifier.weight(1f))

        var llmMenu by remember { mutableStateOf(false) }
        Box(Modifier.weight(1f, fill = false)) {
            val label = state.llm?.let { providerLabel(it.provider) } ?: stringResource(R.string.chat_llm_none)
            val desc = stringResource(R.string.chat_llm_switcher)
            TextButton(
                onClick = { llmMenu = true },
                modifier = Modifier.sizeIn(minHeight = 48.dp).semantics { contentDescription = desc },
            ) { Text("$label ▾", color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            DropdownMenu(expanded = llmMenu, onDismissRequest = { llmMenu = false }) {
                val choices = llmChoices.ifEmpty { listOfNotNull(state.llm) }
                choices.forEach { sel ->
                    val prefix = if (sel == state.llm) "✓ " else ""
                    DropdownMenuItem(
                        text = { Text(prefix + llmChoiceLabel(sel)) },
                        onClick = { llmMenu = false; cb.onSwitchLlm(sel) },
                    )
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_llm_change_in_settings)) },
                    onClick = { llmMenu = false; cb.onOpenSettings() },
                )
            }
        }

        BarIconButton("＋", stringResource(R.string.chat_new_conversation), cb.onNewConversation)
        BarIconButton("⚙", stringResource(R.string.chat_settings), cb.onOpenSettings)
    }
}

@Composable
private fun BarIconButton(glyph: String, description: String, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.semantics { contentDescription = description }) {
        Text(glyph, color = Color.White, style = MaterialTheme.typography.titleLarge)
    }
}

// ---- notices -----------------------------------------------------------------------------------------------

@Composable
private fun Notices(state: ChatUiState, cb: ChatCallbacks, avatarNotice: String?, notionLoginRequired: Boolean) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (notionLoginRequired) NotionLoginBanner(cb.onOpenSettings)
        if (state.typing) TypingChip()
        statusText(state.toolStatus)?.let { ToolStatusChip(it) }
        state.error?.let { ErrorBanner(it, cb.onRetry, cb.onRetryWithoutPhotos, cb.onOpenSettings) }
        state.notice?.let { NoticeBanner(noticeText(it, state.llm), cb.onDismissNotice) }
        avatarNotice?.let {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                contentColor = MaterialTheme.colorScheme.onSurface, // a translucent colour has no automatic content colour
            ) {
                Text(it, Modifier.padding(horizontal = 12.dp, vertical = 6.dp), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun NotionLoginBanner(onOpenSettings: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        modifier = Modifier.fillMaxWidth().testTag(ChatTags.NOTION_LOGIN).semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.notion_login_required), Modifier.weight(1f).padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = onOpenSettings) { Text(stringResource(R.string.notion_login_required_action)) }
        }
    }
}

@Composable
private fun TypingChip() {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.testTag(ChatTags.TYPING).semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Text(stringResource(R.string.chat_typing), Modifier.padding(horizontal = 12.dp, vertical = 6.dp), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun ToolStatusChip(label: String) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Text(
            stringResource(R.string.chat_tool_running, label),
            Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelMedium,
        )
    }
}

@Composable
private fun ErrorBanner(error: ChatError, onRetry: () -> Unit, onRetryWithoutPhotos: () -> Unit, onOpenSettings: () -> Unit) {
    var dismissed by remember(error) { mutableStateOf(false) }
    if (dismissed) return
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Row(Modifier.padding(start = 12.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(error.message, style = MaterialTheme.typography.bodyMedium)
                Row {
                    if (error.canRetry) {
                        TextButton(onClick = onRetry, modifier = Modifier.sizeIn(minHeight = 48.dp)) { Text(stringResource(R.string.chat_retry)) }
                    }
                    if (error.canRetryWithoutPhotos) {
                        TextButton(
                            onClick = onRetryWithoutPhotos,
                            modifier = Modifier.sizeIn(minHeight = 48.dp).testTag(ChatTags.RETRY_WITHOUT_PHOTOS),
                        ) { Text(stringResource(R.string.chat_retry_without_photos)) }
                    }
                    if (error.kind == LlmErrorKind.INVALID_KEY) {
                        TextButton(onClick = onOpenSettings, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                            Text(stringResource(R.string.chat_open_settings))
                        }
                    }
                }
            }
            val desc = stringResource(R.string.chat_dismiss_error)
            IconButton(onClick = { dismissed = true }, modifier = Modifier.semantics { contentDescription = desc }) { Text("✕") }
        }
    }
}

@Composable
private fun noticeText(notice: ChatNotice, llm: LlmSelection?): String = when (notice) {
    ChatNotice.PHOTOS_UNSUPPORTED -> stringResource(R.string.chat_photos_unsupported, llm?.let { providerLabel(it.provider) } ?: stringResource(R.string.chat_llm_none))
    ChatNotice.PHOTO_UNREADABLE -> stringResource(R.string.chat_photo_unreadable)
    ChatNotice.PHOTOS_LIMIT -> stringResource(R.string.chat_photos_limit)
}

@Composable
private fun NoticeBanner(text: String, onDismiss: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            val desc = stringResource(R.string.chat_dismiss_error)
            IconButton(onClick = onDismiss, modifier = Modifier.semantics { contentDescription = desc }) { Text("✕") }
        }
    }
}

@Composable
private fun NoCharacterHint(modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.padding(24.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Text(stringResource(R.string.chat_no_character), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyLarge)
    }
}

// ---- history -----------------------------------------------------------------------------------------------

/**
 * Newest message at the bottom (reverseLayout), filling the whole area it is given. Every bubble is drawn with the
 * same see-through-ness (settings), not fading by age.
 */
@Composable
private fun HistoryOverlay(
    state: ChatUiState,
    listState: androidx.compose.foundation.lazy.LazyListState,
    onCopy: (String) -> Unit,
    onReport: (Long) -> Unit,
    onBranchEdit: (Long) -> Unit,
    photoRoot: File,
    onOpenPhoto: (File) -> Unit,
    bubbleMaxWidth: Dp,
    modifier: Modifier = Modifier,
) {
    val rows = remember(state.messages) { state.messages.asReversed() }
    val opacity = 1f - state.historyTransparency
    val description = stringResource(R.string.chat_history_list)
    LazyColumn(
        state = listState,
        reverseLayout = true,
        // Bottom-aligned: with reverseLayout a bare spacedBy() would pack the few messages against the TOP of the area.
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.Bottom),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        modifier = modifier
            .fillMaxSize()
            .testTag(ChatTags.HISTORY)
            .semantics { contentDescription = description },
    ) {
        if (state.streamingText.isNotEmpty()) {
            item(key = "streaming") {
                Bubble(
                    role = "assistant",
                    text = state.streamingText,
                    messageId = null,
                    live = true,
                    onCopy = onCopy,
                    onReport = onReport,
                    opacity = opacity,
                    maxWidth = bubbleMaxWidth,
                )
            }
        }
        items(rows, key = { it.id }) { m: MessageRow ->
            Bubble(
                m.role, m.text, m.id, live = false, onCopy = onCopy, onReport = onReport,
                photos = m.attachments.map { File(photoRoot, it.path) }, onOpenPhoto = onOpenPhoto,
                onBranchEdit = onBranchEdit, branchEnabled = !state.busy, opacity = opacity,
                maxWidth = bubbleMaxWidth,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Bubble(
    role: String,
    text: String,
    messageId: Long?,
    live: Boolean,
    onCopy: (String) -> Unit,
    onReport: (Long) -> Unit,
    photos: List<File> = emptyList(),
    onOpenPhoto: (File) -> Unit = {},
    onBranchEdit: (Long) -> Unit = {},
    /** "Edit and branch" is offered on user messages, disabled while a reply is pending. */
    branchEnabled: Boolean = false,
    /** 1 - the history transparency setting. */
    opacity: Float = 0.9f,
    maxWidth: Dp = BUBBLE_MAX_WIDTH,
) {
    val side = bubbleAlignment(role)
    val isUser = side == BubbleSide.END
    var menu by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start) {
        Box {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = if (isUser) scheme.primary.copy(alpha = opacity) else scheme.surface.copy(alpha = opacity),
                contentColor = if (isUser) scheme.onPrimary else scheme.onSurface,
                modifier = Modifier
                    .widthIn(max = maxWidth)
                    .then(
                        if (messageId != null) {
                            Modifier.combinedClickable(onClick = {}, onLongClick = { menu = true })
                        } else {
                            Modifier
                        },
                    )
                    .then(if (live) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier),
            ) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (photos.isNotEmpty()) PhotoGrid(photos, onOpenPhoto)
                    if (text.isNotEmpty() || photos.isEmpty()) Text(text, style = MaterialTheme.typography.bodyLarge)
                }
            }
            if (messageId != null) {
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.chat_copy)) }, onClick = { menu = false; onCopy(text) })
                    if (isUser) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_branch_edit)) },
                            onClick = { menu = false; onBranchEdit(messageId) },
                            enabled = branchEnabled,
                            modifier = Modifier.testTag(ChatTags.BRANCH_EDIT),
                        )
                    } else {
                        DropdownMenuItem(text = { Text(stringResource(R.string.chat_report)) }, onClick = { menu = false; onReport(messageId) })
                    }
                }
            }
        }
    }
}

@Composable
private fun PhotoGrid(photos: List<File>, onOpen: (File) -> Unit) {
    val desc = stringResource(R.string.chat_photo_description)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        photos.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                row.forEach { f ->
                    PhotoImage(
                        f,
                        Modifier.size(if (photos.size == 1) 200.dp else 100.dp).clip(RoundedCornerShape(8.dp))
                            .testTag(ChatTags.BUBBLE_PHOTO)
                            .semantics { contentDescription = desc }
                            .clickable { onOpen(f) },
                        targetPx = 400,
                    )
                }
            }
        }
    }
}

// ---- input -------------------------------------------------------------------------------------------------

@Composable
private fun InputBar(state: ChatUiState, callbacks: ChatCallbacks, voiceActive: Boolean, photoRoot: File, onSend: () -> Unit) {
    val canSend = (!state.busy || state.waiting) && (state.draftText.isNotBlank() || state.draftPhotos.isNotEmpty())
    fun submit() {
        if (canSend) onSend()
    }
    Column(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f))
            .imePadding()
            .navigationBarsPadding(),
    ) {
        if (state.branchFromMessageId != null) BranchBanner(enabled = !state.busy, onCancel = callbacks.onCancelBranch)
        if (state.draftPhotos.isNotEmpty()) {
            Row(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val removeDesc = stringResource(R.string.chat_photo_remove)
                state.draftPhotos.forEachIndexed { i, p ->
                    Box(Modifier.size(64.dp).testTag(ChatTags.draftPhoto(i))) {
                        PhotoImage(File(photoRoot, p.path), Modifier.matchParentSize().clip(RoundedCornerShape(8.dp)), targetPx = 128)
                        IconButton(
                            onClick = { callbacks.onRemovePhoto(i) },
                            modifier = Modifier.align(Alignment.TopEnd).size(28.dp).background(Color.Black.copy(alpha = 0.6f), CircleShape)
                                .semantics { contentDescription = removeDesc },
                        ) { Text("✕", color = Color.White, style = MaterialTheme.typography.labelSmall) }
                    }
                }
            }
        }
        Row(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.Bottom) {
            var attachMenu by remember { mutableStateOf(false) }
            Box {
                val attachDesc = stringResource(R.string.chat_attach)
                IconButton(
                    onClick = { callbacks.onAttachPressed { attachMenu = true } },
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .alpha(if (state.photosSupported) 1f else 0.4f)
                        .testTag(ChatTags.ATTACH)
                        .semantics { contentDescription = attachDesc },
                ) { Text("📎", style = MaterialTheme.typography.titleLarge) }
                DropdownMenu(expanded = attachMenu, onDismissRequest = { attachMenu = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.chat_attach_camera)) },
                        onClick = { attachMenu = false; callbacks.onAttachCamera() },
                        modifier = Modifier.testTag(ChatTags.ATTACH_CAMERA),
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.chat_attach_gallery)) },
                        onClick = { attachMenu = false; callbacks.onAttachGallery() },
                        modifier = Modifier.testTag(ChatTags.ATTACH_GALLERY),
                    )
                }
            }
            OutlinedTextField(
                value = state.draftText,
                onValueChange = callbacks.onDraftChange,
                modifier = Modifier.weight(1f).testTag(ChatTags.INPUT),
                placeholder = { Text(stringResource(R.string.chat_input_hint)) },
                maxLines = 4,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { submit() }),
            )
            val voiceDesc = stringResource(if (voiceActive) R.string.chat_voice_stop else R.string.chat_voice_start)
            IconButton(
                onClick = callbacks.onVoiceToggle,
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics { contentDescription = voiceDesc },
            ) { Text(if (voiceActive) "⏹" else "🎤", style = MaterialTheme.typography.titleLarge) }
            val desc = stringResource(R.string.chat_send)
            IconButton(
                onClick = ::submit,
                enabled = canSend,
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics { contentDescription = desc },
            ) { Text("➤", style = MaterialTheme.typography.titleLarge) }
        }
    }
}

/** Shown above the input while the draft is an edit that will be sent as a new branch; ✕ leaves the mode. */
@Composable
private fun BranchBanner(enabled: Boolean, onCancel: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 12.dp).testTag(ChatTags.BRANCH_BANNER),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.chat_branch_banner),
            Modifier.weight(1f),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        val desc = stringResource(R.string.chat_branch_cancel)
        IconButton(
            onClick = onCancel,
            enabled = enabled,
            modifier = Modifier.testTag(ChatTags.BRANCH_CANCEL).semantics { contentDescription = desc },
        ) { Text("✕") }
    }
}
