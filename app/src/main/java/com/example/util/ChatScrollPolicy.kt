package com.example.util

import com.example.data.local.MessageEntity

/**
 * Pure, deterministic scroll policy for [com.example.ui.screens.ChatScreen].
 *
 * User-Controlled Reading & Comfort Policy:
 * 1. Sending a new turn captures the full pre-send message ID set so we NEVER falsely match
 *    or jump backward to an older message 2-3 turns up.
 * 2. When the newly sent user message appears, the timeline smoothly reveals it at the bottom.
 * 3. When the brand-new AI reply mounts and streams, the viewport gently glides downward ONLY
 *    as needed to reveal incoming lines UNTIL the AI bubble's TOP reaches [comfortableTopPx]
 *    (safely below the top header & fade mask). The instant line 1 rests at [comfortableTopPx],
 *    auto-scrolling stops completely (`0f`) so the user reads naturally from the beginning while
 *    longer replies continue streaming quietly below the fold.
 * 4. Any real user drag immediately cancels turn auto-positioning (zero tug-of-war).
 * 5. The floating Mor Cam "En Aşağı İn" (`↓`) button appears ONLY when the user has scrolled
 *    at least [MIN_MESSAGES_ABOVE_BOTTOM_FOR_FAB] (2+) messages above the bottom.
 */
object ChatScrollPolicy {

    const val DEFAULT_BOTTOM_TOLERANCE_PX: Int = 80
    const val STREAM_SCROLL_THROTTLE_MS: Long = 120L
    const val MIN_MESSAGES_ABOVE_BOTTOM_FOR_FAB: Int = 2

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
     * Returns true when the floating Mor Cam "En Aşağı İn" (`↓`) button should be shown:
     * only when the user has scrolled at least [minMessagesAboveBottom] (default 2) messages
     * above the last message in the timeline — never cluttering the screen while reading the
     * current/latest AI reply from its top.
     */
    fun shouldShowScrollToBottomButton(
        canScrollForward: Boolean,
        isAtBottom: Boolean,
        lastMessageLazyIndex: Int,
        lastVisibleIndex: Int?,
        minMessagesAboveBottom: Int = MIN_MESSAGES_ABOVE_BOTTOM_FOR_FAB
    ): Boolean {
        if (!canScrollForward || isAtBottom) return false
        if (lastMessageLazyIndex < 0) return false
        val visibleIdx = lastVisibleIndex ?: return false
        val messagesBelowViewport = (lastMessageLazyIndex - visibleIdx).coerceAtLeast(0)
        return messagesBelowViewport >= minMessagesAboveBottom.coerceAtLeast(1)
    }

    /**
     * Finds the index in [visibleMessages] of the newest message with [role] that was NOT
     * present in [preSendMessageIds].
     *
     * Checking against the full pre-send ID set guarantees we NEVER falsely match an older
     * message 2-3 turns back before the new message has mounted.
     */
    fun findNewlyArrivedMessageIndex(
        visibleMessages: List<MessageEntity>,
        preSendMessageIds: Set<String>,
        role: String
    ): Int = visibleMessages.indexOfLast { it.role == role && it.id !in preSendMessageIds }

    /**
     * Computes the LazyColumn index corresponding to [messageIndexInVisible].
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
     * Computes the exact downward scroll delta (in pixels, >= 0f) needed to smoothly reveal
     * a newly arriving/growing AI reply from its BEGINNING without EVER pushing its top
     * above [comfortableTopPx] (below the top bar & fade mask).
     *
     * - Short/medium replies: smoothly reveal every line as it streams in.
     * - Long replies: glide up until line 1 of the AI reply sits squarely at [comfortableTopPx],
     *   then return `0f` so reading stays rock-solid from the beginning.
     */
    fun computeAiReplyTopAnchorScrollDeltaPx(
        bubbleTopPx: Int,
        bubbleBottomPx: Int,
        comfortableTopPx: Int,
        viewportBottomPx: Int
    ): Float {
        val overflowBelow = (bubbleBottomPx - viewportBottomPx).coerceAtLeast(0)
        if (overflowBelow <= 0) return 0f
        val headroomAboveTop = (bubbleTopPx - comfortableTopPx).coerceAtLeast(0)
        if (headroomAboveTop <= 0) return 0f
        return minOf(overflowBelow, headroomAboveTop).toFloat()
    }

    /**
     * Computes a negative scroll delta (scroll UP) when a regenerated/active AI bubble's top
     * is currently clipped above [comfortableTopPx], returning `0f` if its top is already
     * cleanly visible at or below [comfortableTopPx].
     */
    fun computeTopClipRecoveryDeltaPx(
        bubbleTopPx: Int,
        comfortableTopPx: Int
    ): Float {
        val clippedAbove = comfortableTopPx - bubbleTopPx
        return if (clippedAbove > 0) -clippedAbove.toFloat() else 0f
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
     * Strict rule: NEVER blindly yank the viewport to the bottom on every streaming chunk;
     * use [computeAiReplyTopAnchorScrollDeltaPx] to anchor from the reply's beginning instead.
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
