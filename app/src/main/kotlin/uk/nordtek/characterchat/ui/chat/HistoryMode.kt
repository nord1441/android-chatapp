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
     * - Leave READING only when the newest item is first visible and its offset is back within [exitThresholdPx].
     * - In between (the hysteresis band) the current mode is kept, so there is no flicker around the threshold.
     */
    fun nextMode(
        current: Mode,
        firstVisibleIndexFromBottom: Int,
        scrollOffsetPx: Int,
        isScrollInProgress: Boolean,
        enterThresholdPx: Int = 24,
        exitThresholdPx: Int = 6,
    ): Mode = when (current) {
        Mode.NORMAL -> when {
            firstVisibleIndexFromBottom > 0 -> Mode.READING
            isScrollInProgress && scrollOffsetPx > enterThresholdPx -> Mode.READING
            else -> Mode.NORMAL
        }
        Mode.READING ->
            if (firstVisibleIndexFromBottom == 0 && scrollOffsetPx <= exitThresholdPx) Mode.NORMAL else Mode.READING
    }
}
