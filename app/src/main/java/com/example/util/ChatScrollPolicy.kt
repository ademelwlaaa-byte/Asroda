package com.example.util

/**
 * Pure, deterministic scroll policy for [com.example.ui.screens.ChatScreen].
 *
 * Phase 6 User-Controlled Reading Policy:
 * 1. Sending a new message scrolls ONCE so the top of the new AI reply (and/or user turn above it)
 *    is comfortably visible — allowing natural top-to-bottom reading as tokens stream in.
 * 2. NEVER auto-scrolls during token streaming, upon streaming completion, on regenerate, on version
 *    switching (`‹ 1 / N ›`), or when the keyboard opens.
 * 3. Shows the floating Mor Cam scroll-to-bottom (`↓`) button whenever the viewport is not at the
 *    true bottom (`canScrollForward && !isAtBottom`), and only scrolls to bottom on explicit tap.
 */
object ChatScrollPolicy {

    const val DEFAULT_BOTTOM_TOLERANCE_PX: Int = 80
    const val STREAM_SCROLL_THROTTLE_MS: Long = 120L

    /**
     * Returns true when the list is positioned at or within [tolerancePx] of the true bottom.
     */
    fun isAtBottom(
        totalItems: Int,
        canScrollForward: Boolean,
        lastVisibleIndex: Int?,
        lastVisibleEndPx: Int?,
        viewportEndPx: Int,
        tolerancePx: Int = DEFAULT_BOTTOM_TOLERANCE_PX
    ): Boolean {
        if (totalItems <= 0 || !canScrollForward) return true
        val idx = lastVisibleIndex ?: return false
        val endPx = lastVisibleEndPx ?: return false
        if (idx < 0 || idx > totalItems - 1) return false
        val itemsFromEnd = (totalItems - 1) - idx
        if (itemsFromEnd > 0) return false
        val safeTolerance = tolerancePx.coerceAtLeast(0).toLong()
        return (endPx.toLong() - viewportEndPx.toLong()) <= safeTolerance
    }

    /**
     * Returns true when the floating Mor Cam "scroll to bottom" (`↓`) button should be shown:
     * any time there is unread content below the current viewport.
     */
    fun shouldShowScrollToBottomButton(
        canScrollForward: Boolean,
        isAtBottom: Boolean
    ): Boolean = canScrollForward && !isAtBottom

    /**
     * Computes the LazyColumn index to align when a newly sent turn begins so the top of the
     * new assistant reply is comfortably visible without chasing the bottom.
     */
    fun computeNewTurnTopScrollIndex(
        hasLoadOlderHeader: Boolean,
        messageIndexInVisible: Int,
        totalLazyItems: Int
    ): Int? {
        if (totalLazyItems <= 0 || messageIndexInVisible < 0) return null
        val rawIndex = messageIndexInVisible + if (hasLoadOlderHeader) 1 else 0
        return rawIndex.coerceIn(0, totalLazyItems - 1)
    }

    /**
     * Updates sticky-bottom tracking for manual FAB clicks and bottom proximity.
     */
    fun nextStickyState(
        currentSticky: Boolean,
        isUserScrollInProgress: Boolean,
        isAtBottom: Boolean,
        userInitiatedSnapToBottom: Boolean = false
    ): Boolean {
        if (userInitiatedSnapToBottom) return true
        if (isAtBottom) return true
        if (isUserScrollInProgress) return false
        return currentSticky
    }

    /**
     * Computes how many pixels to scroll forward to reveal the bottom of the last item, or `0f`
     * if already fully visible. Returns `null` when the last item is not currently composed in
     * the viewport (caller should fall back to `scrollToItem(totalItems - 1)`).
     */
    fun computeBottomOverflowPx(
        totalItems: Int,
        lastVisibleIndex: Int?,
        lastVisibleEndPx: Int?,
        viewportEndPx: Int
    ): Float? {
        if (totalItems <= 0) return 0f
        val idx = lastVisibleIndex ?: return null
        val endPx = lastVisibleEndPx ?: return null
        if (idx < 0 || idx < totalItems - 1) return null
        val overflow = endPx.toLong() - viewportEndPx.toLong()
        return if (overflow > 0L) overflow.toFloat() else 0f
    }

    /**
     * Phase 6 strict rule: NEVER auto-scroll during streaming chunks so users can read
     * smoothly from the top of the response without fighting the viewport.
     */
    fun shouldAutoScrollOnStreamChunk(
        chunk: String?,
        isStickyToBottom: Boolean,
        isUserScrollInProgress: Boolean,
        nowMs: Long,
        lastScrollMs: Long,
        throttleMs: Long = STREAM_SCROLL_THROTTLE_MS
    ): Boolean = false
}
