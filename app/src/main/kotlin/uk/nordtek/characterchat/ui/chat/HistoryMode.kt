package uk.nordtek.characterchat.ui.chat

/**
 * State machine for the history overlay. The list uses `reverseLayout = true`, so index 0 is the newest item and
 * the scroll offset is how far that first visible item is scrolled off toward older messages.
 *
 * NORMAL: ~40% height, faded top, avatar visible. READING: whole area, no fade, scrim over the avatar.
 */
object HistoryMode {
    enum class Mode { NORMAL, READING }

    /**
     * - Enter READING when an older item is first visible, or (during a user scroll only) when the newest item is
     *   scrolled off by more than [enterThresholdPx].
     * - READING is sticky: scrolling back to the bottom does NOT leave it, so the end of the history can be read
     *   while focused. The caller leaves READING explicitly ("back to latest" button, or sending a message).
     */
    fun nextMode(
        current: Mode,
        firstVisibleIndexFromBottom: Int,
        scrollOffsetPx: Int,
        isScrollInProgress: Boolean,
        enterThresholdPx: Int = 24,
    ): Mode = when (current) {
        Mode.NORMAL -> when {
            firstVisibleIndexFromBottom > 0 -> Mode.READING
            isScrollInProgress && scrollOffsetPx > enterThresholdPx -> Mode.READING
            else -> Mode.NORMAL
        }
        Mode.READING -> Mode.READING
    }
}
