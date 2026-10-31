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
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import uk.nordtek.characterchat.R
import uk.nordtek.characterchat.chat.MessageRow
import uk.nordtek.characterchat.data.LlmSelection
import uk.nordtek.characterchat.llm.LlmErrorKind
import uk.nordtek.characterchat.ui.chat.BubbleSide
import uk.nordtek.characterchat.ui.chat.ChatTags
import uk.nordtek.characterchat.ui.chat.FadeProfile
import uk.nordtek.characterchat.ui.chat.HistoryMode
import uk.nordtek.characterchat.ui.chat.HistoryMode.Mode
import uk.nordtek.characterchat.ui.chat.bubbleAlignment
import uk.nordtek.characterchat.ui.chat.llmChoiceLabel
import uk.nordtek.characterchat.ui.chat.providerLabel
import uk.nordtek.characterchat.ui.chat.statusText
import kotlin.math.roundToInt

/** Everything the chat screen can ask of its owner. All defaults are no-ops (tests, previews). */
data class ChatCallbacks(
    val onSend: (String) -> Unit = {},
    val onRetry: () -> Unit = {},
    val onOpenSessions: () -> Unit = {},
    val onOpenSettings: () -> Unit = {},
    val onNewConversation: () -> Unit = {},
    val onSwitchCharacter: (Long) -> Unit = {},
    val onSwitchLlm: (LlmSelection) -> Unit = {},
    val onCopy: (String) -> Unit = {},
    val onReport: (Long) -> Unit = {},
    val onVoiceToggle: () -> Unit = {},
)

/** Wide screens (tablets, from nearly square to landscape): the character on the left, the thread on the right. */
internal const val WIDE_MIN_ASPECT = 0.9f
/** Share of the width the thread pane takes on a wide screen; the character is centred in the rest. */
internal const val WIDE_THREAD_FRACTION = 0.55f

internal fun isWideLayout(widthPx: Int, heightPx: Int): Boolean = heightPx > 0 && widthPx.toFloat() / heightPx >= WIDE_MIN_ASPECT

/** Extra horizontal offset (NDC-like, -1 = left edge) that moves a centred character to the centre of the left pane. */
internal fun wideAvatarShift(wide: Boolean): Float = if (wide) -WIDE_THREAD_FRACTION else 0f

private const val NORMAL_HEIGHT_FRACTION = 0.67f
private const val SCRIM_ALPHA = 0.55f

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
    avatarLayer: @Composable (shiftX: Float) -> Unit,
) {
    val density = LocalDensity.current
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var mode by rememberSaveable { mutableStateOf(Mode.NORMAL) }

    val newestKey = state.messages.lastOrNull()?.id to state.streamingText.isNotEmpty()
    val currentNewestKey by rememberUpdatedState(newestKey)
    LaunchedEffect(listState) {
        val enterPx = with(density) { 24.dp.roundToPx() }
        val exitPx = with(density) { 8.dp.roundToPx() }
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
            mode = HistoryMode.nextMode(mode, index, offset, dragging == 1, enterPx, exitPx)
        }
    }
    val reading by animateFloatAsState(if (mode == Mode.READING) 1f else 0f, label = "reading")
    val readingState = rememberUpdatedState(reading)

    BoxWithConstraints(modifier.fillMaxSize()) {
        val wide = isWideLayout(constraints.maxWidth, constraints.maxHeight)
        avatarLayer(wideAvatarShift(wide))
        // Scrim over the avatar, below everything else (drawn only; no recomposition per animation frame).
        Box(Modifier.fillMaxSize().drawBehind { drawRect(Color.Black.copy(alpha = SCRIM_ALPHA * readingState.value)) })
        Column(Modifier.fillMaxSize()) {
            ChatTopBar(state, callbacks, llmChoices)
            Notices(state, callbacks, avatarNotice)
            val thread: @Composable ColumnScope.() -> Unit = {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    if (state.ready && state.character == null) {
                        NoCharacterHint(Modifier.align(Alignment.Center))
                    }
                    HistoryOverlay(
                        state = state,
                        listState = listState,
                        reading = readingState,
                        onCopy = callbacks.onCopy,
                        onReport = callbacks.onReport,
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                    if (mode == Mode.READING) {
                        TextButton(
                            onClick = { scope.launch { listState.animateScrollToItem(0) } },
                            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 8.dp).sizeIn(minHeight = 48.dp),
                        ) { Text(stringResource(R.string.chat_back_to_latest), color = Color.White) }
                    }
                }
                InputBar(
                    busy = state.busy,
                    voiceActive = voiceActive,
                    onVoiceToggle = callbacks.onVoiceToggle,
                    onSend = { text ->
                        callbacks.onSend(text)
                        scope.launch { listState.scrollToItem(0) }
                    },
                )
            }
            if (wide) {
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    Spacer(Modifier.weight(1f - WIDE_THREAD_FRACTION)) // the character lives here; nothing overlaps it
                    Column(Modifier.weight(WIDE_THREAD_FRACTION).fillMaxHeight(), content = thread)
                }
            } else {
                Column(Modifier.weight(1f).fillMaxWidth(), content = thread)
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
private fun Notices(state: ChatUiState, cb: ChatCallbacks, avatarNotice: String?) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        statusText(state.toolStatus)?.let { ToolStatusChip(it) }
        state.error?.let { ErrorBanner(it, cb.onRetry, cb.onOpenSettings) }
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
private fun ErrorBanner(error: ChatError, onRetry: () -> Unit, onOpenSettings: () -> Unit) {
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
 * Newest message at the bottom (reverseLayout). In NORMAL mode the list takes ~2/3 of the area and a vertical
 * gradient mask (DstIn on an offscreen layer) makes older messages progressively transparent; [reading] (0..1)
 * widens it to the full area and relaxes the mask to opaque.
 */
@Composable
private fun HistoryOverlay(
    state: ChatUiState,
    listState: androidx.compose.foundation.lazy.LazyListState,
    reading: State<Float>,
    onCopy: (String) -> Unit,
    onReport: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val rows = remember(state.messages) { state.messages.asReversed() }
    val profile = FadeProfile.DEFAULT
    val description = stringResource(R.string.chat_history_list)
    LazyColumn(
        state = listState,
        reverseLayout = true,
        // Bottom-aligned: with reverseLayout a bare spacedBy() would pack the few messages against the TOP of the area.
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.Bottom),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        modifier = modifier
            .fillMaxWidth()
            .layout { measurable, constraints ->
                val h = (constraints.maxHeight * (NORMAL_HEIGHT_FRACTION + (1f - NORMAL_HEIGHT_FRACTION) * reading.value)).roundToInt()
                val p = measurable.measure(constraints.copy(minHeight = h, maxHeight = h))
                layout(p.width, h) { p.place(0, 0) }
            }
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                val r = reading.value
                if (r < 1f) {
                    val stops = profile.stops.map { it.position to Color.Black.copy(alpha = profile.alphaAt(it.position, r)) }
                    drawRect(brush = Brush.verticalGradient(colorStops = stops.toTypedArray()), blendMode = BlendMode.DstIn)
                }
            }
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
                )
            }
        }
        items(rows, key = { it.id }) { m: MessageRow ->
            Bubble(m.role, m.text, m.id, live = false, onCopy = onCopy, onReport = onReport)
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
) {
    val side = bubbleAlignment(role)
    val isUser = side == BubbleSide.END
    var menu by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start) {
        Box {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = if (isUser) scheme.primary.copy(alpha = 0.92f) else scheme.surface.copy(alpha = 0.9f),
                contentColor = if (isUser) scheme.onPrimary else scheme.onSurface,
                modifier = Modifier
                    .widthIn(max = 320.dp)
                    .then(
                        if (!isUser && messageId != null) {
                            Modifier.combinedClickable(onClick = {}, onLongClick = { menu = true })
                        } else {
                            Modifier
                        },
                    )
                    .then(if (live) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier),
            ) {
                Text(text, Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyLarge)
            }
            if (!isUser && messageId != null) {
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.chat_copy)) }, onClick = { menu = false; onCopy(text) })
                    DropdownMenuItem(text = { Text(stringResource(R.string.chat_report)) }, onClick = { menu = false; onReport(messageId) })
                }
            }
        }
    }
}

// ---- input -------------------------------------------------------------------------------------------------

@Composable
private fun InputBar(busy: Boolean, voiceActive: Boolean, onVoiceToggle: () -> Unit, onSend: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    val canSend = !busy && text.isNotBlank()
    fun submit() {
        if (canSend) {
            onSend(text)
            text = ""
        }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f))
            .imePadding()
            .navigationBarsPadding()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            modifier = Modifier.weight(1f).testTag(ChatTags.INPUT),
            placeholder = { Text(stringResource(R.string.chat_input_hint)) },
            maxLines = 4,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { submit() }),
        )
        val voiceDesc = stringResource(if (voiceActive) R.string.chat_voice_stop else R.string.chat_voice_start)
        IconButton(
            onClick = onVoiceToggle,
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
