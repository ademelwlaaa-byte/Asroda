package com.example.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.data.local.AffectionEventEntity
import com.example.data.local.BotEntity
import com.example.data.local.CharacterEmotionEntity
import com.example.data.local.MessageEntity
import com.example.data.local.MilestoneEntity
import com.example.data.local.UserSettingsEntity
import com.example.data.repository.KeyCharacter
import com.example.ui.components.BotSettingsModal
import com.example.ui.viewmodel.EmochiViewModel
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ChatScreen(
    bot: BotEntity,
    messages: List<MessageEntity>,
    userSettings: UserSettingsEntity?,
    isSending: Boolean,
    errorMessage: String?,
    keyCharacters: List<KeyCharacter>,
    characterEmotions: List<CharacterEmotionEntity> = emptyList(),
    affectionEvents: List<AffectionEventEntity> = emptyList(),
    onBack: () -> Unit,
    onSendMessage: (String) -> Unit,
    onContinueScene: (() -> Unit)? = null,
    onRegenerate: () -> Unit,
    onEditMessage: (String, String) -> Unit,
    onDeleteMessage: (String) -> Unit,
    onSaveBotProfile: (BotEntity, List<KeyCharacter>) -> Unit,
    onResetChat: (Boolean) -> Unit,
    onDeleteBot: () -> Unit,
    onSpeakText: ((String) -> Unit)? = null,
    onSpeakMessage: ((String, String) -> Unit)? = null,
    speakingMessageIdFlow: StateFlow<String?> = MutableStateFlow(null),
    onStopSpeaking: () -> Unit = {},
    onEnsureOpeningMessage: () -> Unit = {},
    onClearError: () -> Unit = {},
    onRetryMessage: ((String) -> Unit)? = null,
    onRetryFromBanner: (() -> Unit)? = null,
    onRewindToMessage: ((String) -> Unit)? = null,
    onCloneBot: (() -> Unit)? = null,
    streamingMsgIdFlow: StateFlow<String?> = MutableStateFlow(null),
    streamingTextFlow: StateFlow<String?> = MutableStateFlow(null),
    isStreamingThinkingFlow: StateFlow<Boolean> = MutableStateFlow(false),
    onStopGeneration: (() -> Unit)? = null
) {
    val context = LocalContext.current
    var inputText by remember(bot.id) {
        mutableStateOf(com.example.util.ChatDraftStore.loadDraft(context, bot.id))
    }
    val latestInputText by androidx.compose.runtime.rememberUpdatedState(inputText)
    LaunchedEffect(bot.id, inputText) {
        delay(300L)
        com.example.util.ChatDraftStore.saveDraft(context, bot.id, inputText)
    }
    DisposableEffect(bot.id) {
        onDispose {
            com.example.util.ChatDraftStore.saveDraft(context, bot.id, latestInputText)
        }
    }
    var showBotSettings by remember(bot.id) { mutableStateOf(false) }
    var showQuickProfile by remember(bot.id) { mutableStateOf(false) }
    var showBackgroundPicker by remember(bot.id) { mutableStateOf(false) }
    var showPlusToolkit by remember(bot.id) { mutableStateOf(false) }
    var showStarredSheet by remember(bot.id) { mutableStateOf(false) }
    var showStoryStatsDialog by remember(bot.id) { mutableStateOf(false) }
    var showBookmarksDialog by remember(bot.id) { mutableStateOf(false) }
    var showDirectorDialog by remember(bot.id) { mutableStateOf(false) }
    var showScratchpadDialog by remember(bot.id) { mutableStateOf(false) }
    var chatFontScale by remember { mutableStateOf(com.example.util.ChatTypographyStore.loadFontScale(context)) }
    var storyBookmarks by remember(bot.id) {
        mutableStateOf(com.example.util.StoryBookmarkStore.loadBookmarks(context, bot.id))
    }
    var showQuickNeuralVault by remember(bot.id) { mutableStateOf(false) }

    var editingMessageId by remember(bot.id) { mutableStateOf<String?>(null) }
    var editingText by remember(bot.id) { mutableStateOf("") }
    var expandedMenuMessageId by remember(bot.id) { mutableStateOf<String?>(null) }
    var expandedUserMenuMessageId by remember(bot.id) { mutableStateOf<String?>(null) }
    var rewindTargetMessageId by remember(bot.id) { mutableStateOf<String?>(null) }
    var branchTargetMessageId by remember(bot.id) { mutableStateOf<String?>(null) }
    var showBranchTreeModal by remember(bot.id) { mutableStateOf(false) }
    var showGuestBotPicker by remember(bot.id) { mutableStateOf(false) }
    var showMemoryTimeline by remember(bot.id) { mutableStateOf(false) }
    var inspectingSceneImageMessage by remember(bot.id) { mutableStateOf<MessageEntity?>(null) }
    var timelineCheckpoints by remember(bot.id) { mutableStateOf<List<com.example.data.local.MemoryCheckpointEntity>>(emptyList()) }
    var reactionPickerMessageId by remember(bot.id) { mutableStateOf<String?>(null) }
    var showSearchBar by remember(bot.id) { mutableStateOf(false) }
    var localSearchQuery by remember(bot.id) { mutableStateOf("") }
    var activeMilestone by remember(bot.id) { mutableStateOf<MilestoneEntity?>(null) }

    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val viewModel: EmochiViewModel = viewModel()
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current

    DisposableEffect(bot.id) {
        onDispose { viewModel.clearSearch() }
    }

    val searchResults by viewModel.searchResults.collectAsStateWithLifecycle()
    val starredMessages by viewModel.starredMessages.collectAsStateWithLifecycle()
    val activeMilestones by viewModel.activeMilestones.collectAsStateWithLifecycle()
    val memoryCommitNotice by viewModel.memoryCommitNotice.collectAsStateWithLifecycle()
    val pendingCastMember by viewModel.pendingCastMember.collectAsStateWithLifecycle()
    val olderVersionPreviews by viewModel.olderVersionPreviews.collectAsStateWithLifecycle()
    val isSwitchingVersion by viewModel.isSwitchingVersion.collectAsStateWithLifecycle()
    val branchFamily by viewModel.branchFamily.collectAsStateWithLifecycle()
    val branchMessageCounts by viewModel.branchMessageCounts.collectAsStateWithLifecycle()
    val generatingSceneImageIds by viewModel.generatingSceneImageIds.collectAsStateWithLifecycle()
    val activeGuestBots by viewModel.activeGuestBots.collectAsStateWithLifecycle()
    val tokenContextMetrics by viewModel.tokenContextMetrics.collectAsStateWithLifecycle()
    val allUserBots by viewModel.botList.collectAsStateWithLifecycle()
    val isRecalibratingTimeline by viewModel.isRecalibratingTimeline.collectAsStateWithLifecycle()
    var timelineRecalibrationSummary by remember(bot.id) { mutableStateOf<String?>(null) }
    val activeEventsFlow = remember(bot.id) { viewModel.getActiveEventsFlow(bot.id) }
    val activeTimelineEvents by activeEventsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val guestBotsById = remember(allUserBots) { allUserBots.associateBy { it.id } }
    val reactionEmojis = remember { listOf("❤️", "😂", "😮", "😢", "👍", "🔥") }

    LaunchedEffect(bot.id) {
        viewModel.loadBranchFamilyForBot(bot.id)
    }

    LaunchedEffect(showMemoryTimeline, bot.id) {
        if (showMemoryTimeline) {
            timelineCheckpoints = try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    viewModel.repository.memoryCheckpointDao.getCheckpointsForBot(bot.id)
                }
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    // Sistem #18: Auto-dismiss milestone celebration after 4.5s
    LaunchedEffect(Unit) {
        viewModel.milestoneEvent.collect { milestone ->
            activeMilestone = milestone
            delay(4500L)
            if (activeMilestone?.id == milestone.id) {
                activeMilestone = null
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose { onStopSpeaking() }
    }

    val hasInlineChatOverlayOpen = showPlusToolkit ||
        reactionPickerMessageId != null ||
        expandedMenuMessageId != null ||
        expandedUserMenuMessageId != null ||
        editingMessageId != null ||
        showSearchBar
    androidx.activity.compose.BackHandler(enabled = hasInlineChatOverlayOpen) {
        when {
            showPlusToolkit -> showPlusToolkit = false
            reactionPickerMessageId != null -> reactionPickerMessageId = null
            expandedMenuMessageId != null -> expandedMenuMessageId = null
            expandedUserMenuMessageId != null -> expandedUserMenuMessageId = null
            editingMessageId != null -> editingMessageId = null
            showSearchBar -> {
                showSearchBar = false
                localSearchQuery = ""
                viewModel.clearSearch()
            }
        }
    }

    val rawValidMessages = remember(messages) {
        messages.filter { (it.text.isNotBlank() || it.status == "streaming") && !it.id.contains("_ref_msg_") }
    }

    // 20-message windowed pagination + auto-collapse for messages > 5 from bottom
    val chatPageSize = 20
    var visibleMessageLimit by remember(bot.id) { mutableIntStateOf(chatPageSize) }
    var expandedOldMessageIds by remember(bot.id) { mutableStateOf(emptySet<String>()) }
    var pendingPrependAnchorIndex by remember(bot.id) { mutableStateOf<Int?>(null) }
    var pendingSnapToBottomAfterCollapse by remember(bot.id) { mutableStateOf(false) }

    val hiddenOlderCount = (rawValidMessages.size - visibleMessageLimit).coerceAtLeast(0)
    val paginatedValidMessages = remember(rawValidMessages, visibleMessageLimit) {
        if (rawValidMessages.size > visibleMessageLimit) rawValidMessages.takeLast(visibleMessageLimit)
        else rawValidMessages
    }
    val hasLoadOlderHeader = hiddenOlderCount > 0

    LaunchedEffect(pendingPrependAnchorIndex, paginatedValidMessages.size) {
        val anchorIdx = pendingPrependAnchorIndex ?: return@LaunchedEffect
        try {
            val clamped = anchorIdx.coerceIn(0, (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0))
            listState.scrollToItem(clamped)
        } catch (_: Exception) {}
        pendingPrependAnchorIndex = null
    }

    LaunchedEffect(pendingSnapToBottomAfterCollapse, paginatedValidMessages.size) {
        if (!pendingSnapToBottomAfterCollapse) return@LaunchedEffect
        val totalItems = (if (hasLoadOlderHeader) 1 else 0) + paginatedValidMessages.size + if (isSending) 1 else 0
        if (totalItems > 0) {
            try { listState.scrollToItem(totalItems - 1) } catch (_: Exception) {}
        }
        pendingSnapToBottomAfterCollapse = false
    }

    var highlightedMessageId by remember(bot.id) { mutableStateOf<String?>(null) }
    var pendingJumpMessageId by remember(bot.id) { mutableStateOf<String?>(null) }
    var activeSearchIndex by remember(bot.id, localSearchQuery) { mutableIntStateOf(0) }

    val jumpToMessageById: (String) -> Unit = remember(rawValidMessages, visibleMessageLimit) {
        { targetMsgId ->
            val rawIdx = rawValidMessages.indexOfFirst { it.id == targetMsgId }
            if (rawIdx >= 0) {
                val neededFromEnd = rawValidMessages.size - rawIdx
                if (neededFromEnd > visibleMessageLimit) {
                    visibleMessageLimit = ((neededFromEnd + chatPageSize - 1) / chatPageSize) * chatPageSize
                }
                expandedOldMessageIds = expandedOldMessageIds + targetMsgId
                pendingJumpMessageId = targetMsgId
            }
        }
    }

    LaunchedEffect(bot.id) { viewModel.loadStarredMessages() }
    LaunchedEffect(bot.id, messages.size) { viewModel.checkForPendingCastMembers(bot.id, messages.size) }

    LaunchedEffect(searchResults, localSearchQuery) {
        if (showSearchBar && localSearchQuery.isNotBlank() && searchResults.isNotEmpty()) {
            activeSearchIndex = 0
            jumpToMessageById(searchResults[0].id)
        }
    }

    LaunchedEffect(pendingJumpMessageId, paginatedValidMessages.size, hasLoadOlderHeader) {
        val targetId = pendingJumpMessageId ?: return@LaunchedEffect
        val idxInVisible = paginatedValidMessages.indexOfFirst { it.id == targetId }
        if (idxInVisible >= 0) {
            val lazyIdx = idxInVisible + if (hasLoadOlderHeader) 1 else 0
            try { listState.animateScrollToItem(lazyIdx) } catch (_: Exception) {
                try { listState.scrollToItem(lazyIdx) } catch (_: Exception) {}
            }
            highlightedMessageId = targetId
            pendingJumpMessageId = null
        }
    }

    LaunchedEffect(highlightedMessageId) {
        if (highlightedMessageId != null) {
            delay(2200)
            highlightedMessageId = null
        }
    }

    val visibleItemKeys by remember {
        derivedStateOf { listState.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? String }.toSet() }
    }
    LaunchedEffect(visibleItemKeys, listState.isScrollInProgress) {
        if (visibleItemKeys.isNotEmpty()) {
            if (expandedMenuMessageId != null && expandedMenuMessageId !in visibleItemKeys) expandedMenuMessageId = null
            if (expandedUserMenuMessageId != null && expandedUserMenuMessageId !in visibleItemKeys) expandedUserMenuMessageId = null
            if (reactionPickerMessageId != null && reactionPickerMessageId !in visibleItemKeys) reactionPickerMessageId = null
        }
    }

    val isChatAtBottom by remember {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()
            val contentEnd = layoutInfo.viewportEndOffset - layoutInfo.afterContentPadding
            com.example.util.ChatScrollPolicy.isAtBottom(
                totalItems = layoutInfo.totalItemsCount,
                canScrollForward = listState.canScrollForward,
                lastVisibleIndex = lastVisible?.index,
                lastVisibleEndPx = lastVisible?.let { it.offset + it.size },
                viewportEndPx = contentEnd
            )
        }
    }

    var isStickyToBottom by remember(bot.id) { mutableStateOf(true) }
    LaunchedEffect(isChatAtBottom, listState.isScrollInProgress) {
        isStickyToBottom = com.example.util.ChatScrollPolicy.nextStickyState(
            currentSticky = isStickyToBottom,
            isUserScrollInProgress = listState.isScrollInProgress,
            isAtBottom = isChatAtBottom
        )
    }

    suspend fun scrollToTrueBottom(animate: Boolean) {
        val layoutInfo = listState.layoutInfo
        val total = layoutInfo.totalItemsCount
        if (total <= 0) return
        val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()
        val contentEnd = layoutInfo.viewportEndOffset - layoutInfo.afterContentPadding
        val overflowPx = com.example.util.ChatScrollPolicy.computeBottomOverflowPx(
            totalItems = total,
            lastVisibleIndex = lastVisible?.index,
            lastVisibleEndPx = lastVisible?.let { it.offset + it.size },
            viewportEndPx = contentEnd
        )
        try {
            if (overflowPx != null) {
                if (overflowPx > 0f) {
                    listState.scrollBy(overflowPx)
                }
            } else {
                if (animate) {
                    listState.animateScrollToItem(total - 1)
                } else {
                    listState.scrollToItem(total - 1)
                }
                val updatedInfo = listState.layoutInfo
                val updatedLast = updatedInfo.visibleItemsInfo.lastOrNull()
                val updatedEnd = updatedInfo.viewportEndOffset - updatedInfo.afterContentPadding
                val extraOverflow = com.example.util.ChatScrollPolicy.computeBottomOverflowPx(
                    totalItems = updatedInfo.totalItemsCount,
                    lastVisibleIndex = updatedLast?.index,
                    lastVisibleEndPx = updatedLast?.let { it.offset + it.size },
                    viewportEndPx = updatedEnd
                )
                if (extraOverflow != null && extraOverflow > 0f) {
                    listState.scrollBy(extraOverflow)
                }
            }
        } catch (_: Exception) {}
    }

    LaunchedEffect(isChatAtBottom, listState.isScrollInProgress, visibleMessageLimit, expandedOldMessageIds.size, pendingJumpMessageId, highlightedMessageId, showSearchBar) {
        if (isChatAtBottom && !listState.isScrollInProgress && pendingJumpMessageId == null && highlightedMessageId == null && !showSearchBar) {
            delay(180)
            if (isChatAtBottom && !listState.isScrollInProgress && pendingJumpMessageId == null && highlightedMessageId == null && !showSearchBar) {
                if (expandedOldMessageIds.isNotEmpty()) expandedOldMessageIds = emptySet()
                if (visibleMessageLimit > chatPageSize) {
                    visibleMessageLimit = chatPageSize
                    pendingSnapToBottomAfterCollapse = true
                }
            }
        }
    }

    val isBookMode = remember(bot) {
        bot.mode == "book" ||
            bot.id == "preset_aiden_mcu_cosmic" ||
            bot.aiName.contains("Kitap") ||
            bot.aiPersonality.contains("KİTAP MODU") ||
            bot.scenario.contains("KİTAP MODU")
    }

    LaunchedEffect(bot.id, rawValidMessages.isEmpty(), isBookMode) {
        if (rawValidMessages.isEmpty() && !isSending && !isBookMode) {
            onEnsureOpeningMessage()
        }
    }

    // ── Phase 6: User-Controlled Reading & One-Shot Turn Top Scroll ──
    // 1. Initial entry: align cleanly ONCE so the latest message top (if tall) or bottom (if short) is shown.
    // 2. On user Send / Continue / Cross-Talk: scroll ONCE so the TOP of the new AI reply is visible.
    // 3. NEVER auto-scroll during token streaming, on stream finish, on regenerate, or on version switch.
    var hasDoneInitialEntryScroll by remember(bot.id) { mutableStateOf(false) }
    var awaitingNewTurnTopScroll by remember(bot.id) { mutableStateOf(false) }
    var sawSendingDuringAwait by remember(bot.id) { mutableStateOf(false) }
    var preSendLastAssistantId by remember(bot.id) { mutableStateOf<String?>(null) }
    var preSendLastUserId by remember(bot.id) { mutableStateOf<String?>(null) }
    var didScrollToPendingUserMsg by remember(bot.id) { mutableStateOf(false) }

    fun markAwaitingNewTurnScroll() {
        preSendLastAssistantId = rawValidMessages.lastOrNull { it.role == "assistant" }?.id
        preSendLastUserId = rawValidMessages.lastOrNull { it.role == "user" }?.id
        didScrollToPendingUserMsg = false
        sawSendingDuringAwait = false
        awaitingNewTurnTopScroll = true
    }

    LaunchedEffect(bot.id, paginatedValidMessages.size) {
        if (!hasDoneInitialEntryScroll && paginatedValidMessages.isNotEmpty()) {
            val totalLazy = (if (hasLoadOlderHeader) 1 else 0) + paginatedValidMessages.size + if (isSending) 1 else 0
            val lastMsgIdx = com.example.util.ChatScrollPolicy.computeNewTurnTopScrollIndex(
                hasLoadOlderHeader = hasLoadOlderHeader,
                messageIndexInVisible = paginatedValidMessages.lastIndex,
                totalLazyItems = totalLazy
            )
            if (lastMsgIdx != null) {
                try {
                    listState.scrollToItem(lastMsgIdx)
                    kotlinx.coroutines.yield()
                    val layoutInfo = listState.layoutInfo
                    val lastItem = layoutInfo.visibleItemsInfo.find { it.index == lastMsgIdx }
                    val viewportHeight = (layoutInfo.viewportEndOffset - layoutInfo.afterContentPadding) -
                        (layoutInfo.viewportStartOffset + layoutInfo.beforeContentPadding)
                    // If the last message fits comfortably within the viewport, align bottom cleanly;
                    // if it's taller than the viewport, stay at its TOP so reading starts naturally from line 1.
                    if (lastItem != null && viewportHeight > 0 && lastItem.size <= viewportHeight) {
                        scrollToTrueBottom(animate = false)
                    }
                } catch (_: Exception) {}
            }
            hasDoneInitialEntryScroll = true
        }
    }

    LaunchedEffect(paginatedValidMessages, awaitingNewTurnTopScroll, hasLoadOlderHeader, isSending) {
        if (!awaitingNewTurnTopScroll || paginatedValidMessages.isEmpty()) return@LaunchedEffect
        if (isSending) {
            sawSendingDuringAwait = true
        }
        val totalLazy = (if (hasLoadOlderHeader) 1 else 0) + paginatedValidMessages.size + if (isSending) 1 else 0

        // Check if the brand-new assistant reply bubble has mounted (streaming or complete)
        val newestAiIdxInVisible = paginatedValidMessages.indexOfLast {
            it.role == "assistant" && it.id != preSendLastAssistantId
        }
        if (newestAiIdxInVisible >= 0) {
            val targetLazyIdx = com.example.util.ChatScrollPolicy.computeNewTurnTopScrollIndex(
                hasLoadOlderHeader = hasLoadOlderHeader,
                messageIndexInVisible = newestAiIdxInVisible,
                totalLazyItems = totalLazy
            )
            if (targetLazyIdx != null && !listState.isScrollInProgress) {
                try {
                    listState.animateScrollToItem(targetLazyIdx)
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    try { listState.scrollToItem(targetLazyIdx) } catch (_: Exception) {}
                }
            }
            // One-shot complete: hand 100% scroll control back to the user for streaming & reading!
            awaitingNewTurnTopScroll = false
            sawSendingDuringAwait = false
            didScrollToPendingUserMsg = false
            return@LaunchedEffect
        }

        // If generation finished/failed/stopped without mounting a new AI bubble, clear the one-shot flag
        if (sawSendingDuringAwait && !isSending) {
            awaitingNewTurnTopScroll = false
            sawSendingDuringAwait = false
            didScrollToPendingUserMsg = false
            return@LaunchedEffect
        }

        // Before the AI reply mounts, bring the newly sent user bubble into view once
        if (!didScrollToPendingUserMsg) {
            val newestUserIdxInVisible = paginatedValidMessages.indexOfLast {
                it.role == "user" && it.id != preSendLastUserId
            }
            if (newestUserIdxInVisible >= 0) {
                val targetLazyIdx = com.example.util.ChatScrollPolicy.computeNewTurnTopScrollIndex(
                    hasLoadOlderHeader = hasLoadOlderHeader,
                    messageIndexInVisible = newestUserIdxInVisible,
                    totalLazyItems = totalLazy
                )
                if (targetLazyIdx != null && !listState.isScrollInProgress) {
                    try {
                        listState.animateScrollToItem(targetLazyIdx)
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        try { listState.scrollToItem(targetLazyIdx) } catch (_: Exception) {}
                    }
                }
                didScrollToPendingUserMsg = true
            }
        }
    }

    val isUniverse = bot.mode == "universe"
    val displayName = if (isUniverse) bot.universeName.ifBlank { bot.aiName.ifBlank { "Evren" } } else bot.aiName.ifBlank { bot.universeName.ifBlank { "Karakter" } }
    val avatarInitial = remember(displayName) {
        displayName.trim()
            .firstOrNull { it.isLetterOrDigit() }
            ?.toString()
            ?.uppercase(Locale.forLanguageTag("tr-TR"))
            ?: "A"
    }

    val initialMessageIds = remember(bot.id) { rawValidMessages.map { it.id }.toSet() }
    var sendBurstTrigger by remember(bot.id) { mutableIntStateOf(0) }
    var copiedMsgId by remember(bot.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(copiedMsgId) {
        if (copiedMsgId != null) {
            delay(1500)
            copiedMsgId = null
        }
    }

    val emotionHud = rememberChatEmotionHudState(bot = bot, rawValidMessages = rawValidMessages)
    val pulseGlowAlpha = emotionHud.pulseGlowAlpha
    val emotionAuraColor = emotionHud.emotionAuraColor
    val affectionDeltaText = emotionHud.affectionDeltaText
    val affectionDeltaTrigger = emotionHud.affectionDeltaTrigger
    val affectionDeltaPositive = emotionHud.affectionDeltaPositive

    if (isBookMode) {
        BookReaderView(
            bot = bot,
            messages = rawValidMessages,
            isSending = isSending,
            errorMessage = errorMessage,
            onBack = onBack,
            onSendMessage = onSendMessage,
            onEnsureOpeningMessage = onEnsureOpeningMessage,
            onResetChat = { onResetChat(it) },
            onClearError = onClearError
        )
        if (showBotSettings) {
            BotSettingsModal(
                bot = bot,
                keyCharacters = keyCharacters,
                characterEmotions = characterEmotions,
                affectionEvents = affectionEvents,
                milestones = activeMilestones,
                onDismiss = { showBotSettings = false },
                onSave = onSaveBotProfile,
                onResetChat = onResetChat,
                onDeleteBot = onDeleteBot,
                onCloneBot = onCloneBot
            )
        }
        return
    }

    val rootSizeState = remember { mutableStateOf(IntSize.Zero) }
    val rootPosState = remember { mutableStateOf(Offset.Zero) }
    val rootSize = rootSizeState.value
    val blurredBgState = com.example.util.rememberFrostedBackdrop(
        key = "wisteria_chat_bg",
        drawableResId = com.example.R.drawable.img_chat_bg_aiden_wisteria,
        targetWidth = 360,
        maxHeight = 1080,
        blurRadius = 5,
        blurPasses = 2,
        outputRgb565 = true
    )
    val blurredBgBitmap = blurredBgState.value ?: com.example.util.FrostedBackdropCache.placeholderImageBitmap
    val refGlassBitmaps = rememberAetheriaRefGlassBitmaps()
    val validMessages = paginatedValidMessages

    CompositionLocalProvider(
        LocalAetheriaRootPos provides rootPosState,
        LocalAetheriaRootSize provides rootSizeState
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { rootSizeState.value = it }
                .onGloballyPositioned { if (it.isAttached) rootPosState.value = it.positionInRoot() }
        ) {
            val isImeVisible = WindowInsets.isImeVisible
            ChatImeAndMenuScrollEffects(
                listState = listState,
                isImeVisible = isImeVisible,
                hasLoadOlderHeader = hasLoadOlderHeader,
                validMessagesCount = validMessages.size,
                isSending = isSending,
                expandedMenuMessageId = expandedMenuMessageId,
                expandedUserMenuMessageId = expandedUserMenuMessageId,
                reactionPickerMessageId = reactionPickerMessageId
            )

            RpAtmosphericBackground()
            ChatCustomBackgroundLayer(bot = bot)

            Scaffold(
                modifier = Modifier.graphicsLayer { alpha = if (showBotSettings) 0f else 1f },
                containerColor = Color.Transparent,
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
                topBar = {
                    ChatHeaderTopBar(
                        bot = bot,
                        headerTitle = displayName,
                        avatarInitial = avatarInitial,
                        emotionAuraColor = emotionAuraColor,
                        pulseGlowAlpha = pulseGlowAlpha,
                        affectionDeltaTrigger = affectionDeltaTrigger,
                        affectionDeltaText = affectionDeltaText,
                        affectionDeltaPositive = affectionDeltaPositive,
                        refGlassBitmaps = refGlassBitmaps,
                        showSearchBar = showSearchBar,
                        localSearchQuery = localSearchQuery,
                        matchCount = searchResults.size,
                        activeMatchIndex = activeSearchIndex,
                        starredCount = starredMessages.size,
                        speakingMessageIdFlow = speakingMessageIdFlow,
                        isImeVisible = isImeVisible,
                        rootSize = rootSize,
                        blurredBgBitmap = blurredBgBitmap,
                        onBackClick = {
                            expandedMenuMessageId = null
                            expandedUserMenuMessageId = null
                            reactionPickerMessageId = null
                            onBack()
                        },
                        onQuickProfileClick = { showQuickProfile = true },
                        onToggleSearch = {
                            showSearchBar = !showSearchBar
                            if (!showSearchBar) {
                                localSearchQuery = ""
                                activeSearchIndex = 0
                                viewModel.clearSearch()
                            }
                        },
                        onSettingsClick = { showBotSettings = true },
                        onQueryChange = { q ->
                            localSearchQuery = q
                            activeSearchIndex = 0
                            viewModel.setSearchQuery(q.ifBlank { null })
                        },
                        onClearQuery = {
                            localSearchQuery = ""
                            activeSearchIndex = 0
                            viewModel.clearSearch()
                        },
                        onPrevMatch = {
                            if (searchResults.isNotEmpty()) {
                                activeSearchIndex = (activeSearchIndex - 1 + searchResults.size) % searchResults.size
                                jumpToMessageById(searchResults[activeSearchIndex].id)
                            }
                        },
                        onNextMatch = {
                            if (searchResults.isNotEmpty()) {
                                activeSearchIndex = (activeSearchIndex + 1) % searchResults.size
                                jumpToMessageById(searchResults[activeSearchIndex].id)
                            }
                        },
                        onOpenStarredSheet = { showStarredSheet = true },
                        onStopSpeaking = onStopSpeaking,
                        branchFamilyCount = branchFamily.size,
                        onOpenBranchTree = {
                            viewModel.loadBranchFamilyForBot(bot.id)
                            showBranchTreeModal = true
                        },
                        tokenMetrics = tokenContextMetrics,
                        activeGuestCount = activeGuestBots.size,
                        onOpenGuestPicker = { showGuestBotPicker = true },
                        onOpenMemoryTimeline = { showMemoryTimeline = true }
                    )
                },
                bottomBar = {
                    ChatBottomInputDock(
                        inputText = inputText,
                        isSending = isSending,
                        canEditLastMessage = !isSending && !isSwitchingVersion && validMessages.isNotEmpty(),
                        showPlusToolkit = showPlusToolkit,
                        sendBurstTrigger = sendBurstTrigger,
                        rootSize = rootSize,
                        blurredBgBitmap = blurredBgBitmap,
                        refGlassBitmaps = refGlassBitmaps,
                        onInputTextChange = { inputText = it },
                        onTogglePlusToolkit = { showPlusToolkit = !showPlusToolkit },
                        onDismissPlusToolkit = { showPlusToolkit = false },
                        onOpenStarredSheet = { showStarredSheet = true },
                        onContinueScene = {
                            markAwaitingNewTurnScroll()
                            if (onContinueScene != null) onContinueScene() else viewModel.continueStoryScene()
                        },
                        onSendMessage = { text ->
                            com.example.util.ChatDraftStore.clearDraft(context, bot.id)
                            com.example.util.StorySessionGoalStore.recordTurn(context)
                            markAwaitingNewTurnScroll()
                            onSendMessage(text)
                        },
                        onEditLastMessage = {
                            validMessages.lastOrNull()?.let { target ->
                                editingMessageId = target.id
                                editingText = target.text
                            }
                        },
                        onOpenBackgroundPicker = { showBackgroundPicker = true },
                        onTriggerSendBurst = { sendBurstTrigger += 1 },
                        onStopGeneration = {
                            if (onStopGeneration != null) onStopGeneration() else viewModel.stopGeneration()
                        },
                        onCopyTranscript = {
                            val md = com.example.util.ChatTranscriptFormatter.formatMarkdown(
                                botDisplayName = displayName,
                                userDisplayName = bot.userCharName.ifBlank { "Sen" },
                                messages = rawValidMessages
                            )
                            if (md.isNotBlank()) {
                                val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                cm?.setPrimaryClip(android.content.ClipData.newPlainText(displayName, md))
                                android.widget.Toast.makeText(
                                    context,
                                    "Hikaye panoya kopyalandı (${rawValidMessages.size} mesaj)",
                                    android.widget.Toast.LENGTH_SHORT
                                ).show()
                            }
                        },
                        onShareTranscript = {
                            val md = com.example.util.ChatTranscriptFormatter.formatMarkdown(
                                botDisplayName = displayName,
                                userDisplayName = bot.userCharName.ifBlank { "Sen" },
                                messages = rawValidMessages
                            )
                            if (md.isNotBlank()) {
                                try {
                                    val shareIntent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(android.content.Intent.EXTRA_SUBJECT, "$displayName — Asroda Hikayesi")
                                        putExtra(android.content.Intent.EXTRA_TEXT, md)
                                    }
                                    val chooser = android.content.Intent.createChooser(shareIntent, "Hikayeyi Paylaş").apply {
                                        if (context !is android.app.Activity) {
                                            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                        }
                                    }
                                    context.startActivity(chooser)
                                } catch (_: Exception) {}
                            }
                        },
                        onOpenStoryStats = { showStoryStatsDialog = true },
                        onOpenBookmarks = {
                            storyBookmarks = com.example.util.StoryBookmarkStore.loadBookmarks(context, bot.id)
                            showBookmarksDialog = true
                        },
                        autoTtsEnabled = userSettings?.enableTts == true && com.example.util.AppFeatureFlags.isTtsAutoReadRepliesEnabled,
                        onToggleAutoTts = {
                            val current = userSettings
                            val currentlyOn = current?.enableTts == true && com.example.util.AppFeatureFlags.isTtsAutoReadRepliesEnabled
                            val next = !currentlyOn
                            com.example.util.AppFeatureFlags.setTtsAutoReadReplies(next)
                            if (next && current != null && !current.enableTts) {
                                viewModel.updateSettings(current.copy(enableTts = true))
                            }
                            android.widget.Toast.makeText(
                                context,
                                if (next) "Otomatik sesli okuma açıldı" else "Otomatik sesli okuma kapatıldı",
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                        },
                        onOpenDirector = { showDirectorDialog = true },
                        onOpenScratchpad = { showScratchpadDialog = true },
                        onJumpToStart = {
                            isStickyToBottom = false
                            val firstMsgId = rawValidMessages.firstOrNull()?.id
                            if (firstMsgId != null && hiddenOlderCount > 0) {
                                jumpToMessageById(firstMsgId)
                            } else {
                                coroutineScope.launch {
                                    try { listState.animateScrollToItem(0) } catch (_: Exception) {}
                                }
                            }
                        },
                        activeGuestBots = activeGuestBots,
                        onTriggerCrossTalk = {
                            markAwaitingNewTurnScroll()
                            viewModel.triggerCrossTalkTurn()
                        }
                    )
                }
            ) { innerPadding ->
                val topInsetPadding = innerPadding.calculateTopPadding()
                val bottomInsetPadding = innerPadding.calculateBottomPadding()

                Box(modifier = Modifier.fillMaxSize()) {
                    val baseDensity = androidx.compose.ui.platform.LocalDensity.current
                    CompositionLocalProvider(
                        androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(
                            density = baseDensity.density,
                            fontScale = baseDensity.fontScale * chatFontScale
                        )
                    ) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        ChatMessageTimelineList(
                            bot = bot,
                            displayName = displayName,
                            avatarInitial = avatarInitial,
                            listState = listState,
                            topInsetPadding = topInsetPadding,
                            bottomInsetPadding = bottomInsetPadding,
                            validMessages = validMessages,
                            initialMessageIds = initialMessageIds,
                            hasLoadOlderHeader = hasLoadOlderHeader,
                            chatPageSize = chatPageSize,
                            hiddenOlderCount = hiddenOlderCount,
                            editingMessageId = editingMessageId,
                            editingText = editingText,
                            highlightedMessageId = highlightedMessageId,
                            expandedOldMessageIds = expandedOldMessageIds,
                            expandedMenuMessageId = expandedMenuMessageId,
                            expandedUserMenuMessageId = expandedUserMenuMessageId,
                            reactionPickerMessageId = reactionPickerMessageId,
                            activeHighlightQuery = if (showSearchBar) localSearchQuery else "",
                            copiedMsgId = copiedMsgId,
                            isSending = isSending,
                            isSwitchingVersion = isSwitchingVersion,
                            emotionAuraColor = emotionAuraColor,
                            reactionEmojis = reactionEmojis,
                            rootSize = rootSize,
                            blurredBgBitmap = blurredBgBitmap,
                            refGlassBitmaps = refGlassBitmaps,
                            streamingMsgIdFlow = streamingMsgIdFlow,
                            streamingTextFlow = streamingTextFlow,
                            isStreamingThinkingFlow = isStreamingThinkingFlow,
                            speakingMessageIdFlow = speakingMessageIdFlow,
                            onLoadOlder = { nextBatchCount ->
                                val willStillHaveHeader = (hiddenOlderCount - nextBatchCount) > 0
                                visibleMessageLimit += chatPageSize
                                pendingPrependAnchorIndex = nextBatchCount + if (willStillHaveHeader) 1 else 0
                            },
                            onEditingTextChange = { editingText = it },
                            onCancelEdit = { editingMessageId = null },
                            onSaveEdit = { id, text ->
                                editingMessageId = null
                                onEditMessage(id, text)
                                android.widget.Toast.makeText(context, "Mesaj güncellendi", android.widget.Toast.LENGTH_SHORT).show()
                            },
                            onToggleUserMenu = { id ->
                                expandedUserMenuMessageId = if (expandedUserMenuMessageId != id) id else null
                            },
                            onToggleBotMenu = { id ->
                                expandedMenuMessageId = if (expandedMenuMessageId != id) id else null
                            },
                            onCloseBotMenu = { expandedMenuMessageId = null },
                            onCloseReactionPicker = { reactionPickerMessageId = null },
                            onToggleReactionPicker = { id ->
                                expandedMenuMessageId = null
                                expandedUserMenuMessageId = null
                                reactionPickerMessageId = if (reactionPickerMessageId == id) null else id
                            },
                            onToggleExpandOld = { id ->
                                expandedOldMessageIds = if (id in expandedOldMessageIds) expandedOldMessageIds - id else expandedOldMessageIds + id
                            },
                            onSetReaction = { id, emoji -> viewModel.setMessageReaction(id, emoji) },
                            onCopied = { copiedMsgId = it },
                            onContinueScene = {
                                expandedUserMenuMessageId = null
                                markAwaitingNewTurnScroll()
                                if (onContinueScene != null) onContinueScene() else viewModel.continueStoryScene()
                            },
                            onRegenerate = onRegenerate,
                            onSpeakMessage = { id, text ->
                                if (onSpeakMessage != null) onSpeakMessage(id, text) else onSpeakText?.invoke(text)
                            },
                            onStopSpeaking = onStopSpeaking,
                            onToggleStar = { viewModel.toggleMessageStar(it) },
                            onStartEdit = { msg ->
                                editingMessageId = msg.id
                                editingText = msg.text
                                expandedUserMenuMessageId = null
                                expandedMenuMessageId = null
                            },
                            onRequestRewind = { id ->
                                rewindTargetMessageId = id
                                expandedUserMenuMessageId = null
                            },
                            onDeleteMessage = { id ->
                                expandedUserMenuMessageId = null
                                expandedMenuMessageId = null
                                onDeleteMessage(id)
                                android.widget.Toast.makeText(context, "Mesaj silindi", android.widget.Toast.LENGTH_SHORT).show()
                            },
                            olderVersionPreviews = olderVersionPreviews,
                            generatingSceneImageIds = generatingSceneImageIds,
                            guestBotsById = guestBotsById,
                            onSwitchMessageVersion = { msgId, targetIdx ->
                                viewModel.switchMessageVersion(msgId, targetIdx)
                            },
                            onForkFromPreviewedVersion = { msgId ->
                                viewModel.forkFromPreviewedVersion(msgId)
                                android.widget.Toast.makeText(context, "Bu sürümden yeni sohbet dalı açıldı", android.widget.Toast.LENGTH_SHORT).show()
                            },
                            onDismissOlderVersionPreview = { msgId ->
                                viewModel.dismissOlderVersionPreview(msgId)
                            },
                            onRequestBranchFromMessage = { msgId ->
                                expandedMenuMessageId = null
                                expandedUserMenuMessageId = null
                                branchTargetMessageId = msgId
                            },
                            onGenerateSceneImage = { msgId ->
                                viewModel.generateSceneImageForMessage(msgId, redraw = false)
                            },
                            onInspectSceneImage = { msg ->
                                inspectingSceneImageMessage = msg
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    }

                    val showScrollToBottom = remember {
                        derivedStateOf {
                            com.example.util.ChatScrollPolicy.shouldShowScrollToBottomButton(
                                canScrollForward = listState.canScrollForward,
                                isAtBottom = isChatAtBottom
                            )
                        }
                    }

                    ChatFloatingErrorBanner(
                        errorMessage = errorMessage,
                        topInsetPadding = topInsetPadding,
                        onRetryFromBanner = onRetryFromBanner,
                        onClearError = onClearError,
                        modifier = Modifier.align(Alignment.TopCenter)
                    )

                    ChatScrollToBottomFab(
                        visible = showScrollToBottom.value,
                        rootSize = rootSize,
                        blurredBgBitmap = blurredBgBitmap,
                        onClick = {
                            isStickyToBottom = true
                            val totalCount = (if (hasLoadOlderHeader) 1 else 0) + validMessages.size + if (isSending) 1 else 0
                            coroutineScope.launch {
                                expandedOldMessageIds = emptySet()
                                if (visibleMessageLimit > chatPageSize) {
                                    visibleMessageLimit = chatPageSize
                                    pendingSnapToBottomAfterCollapse = true
                                } else if (totalCount > 0) {
                                    scrollToTrueBottom(animate = true)
                                }
                            }
                        },
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(bottom = bottomInsetPadding + 10.dp, end = 14.dp)
                    )
                }
            }

            if (showBotSettings) {
                BotSettingsModal(
                    bot = bot,
                    keyCharacters = keyCharacters,
                    characterEmotions = characterEmotions,
                    affectionEvents = affectionEvents,
                    milestones = activeMilestones,
                    onDismiss = { showBotSettings = false },
                    onSave = onSaveBotProfile,
                    onResetChat = onResetChat,
                    onDeleteBot = onDeleteBot,
                    onCloneBot = onCloneBot
                )
            }
        }
    }

    ChatScreenOverlaysHost(
        bot = bot,
        displayName = displayName,
        messages = messages,
        keyCharacters = keyCharacters,
        characterEmotions = characterEmotions,
        affectionEvents = affectionEvents,
        activeMilestones = activeMilestones,
        starredMessages = starredMessages,
        memoryCommitNotice = memoryCommitNotice,
        pendingCastMember = pendingCastMember,
        rewindTargetMessageId = rewindTargetMessageId,
        activeMilestone = activeMilestone,
        showBotSettings = showBotSettings,
        showBackgroundPicker = showBackgroundPicker,
        showQuickNeuralVault = showQuickNeuralVault,
        showStarredSheet = showStarredSheet,
        showQuickProfile = showQuickProfile,
        viewModel = viewModel,
        onDismissBackgroundPicker = { showBackgroundPicker = false },
        onOpenBotSettings = { showBotSettings = true },
        onDismissQuickNeuralVault = { showQuickNeuralVault = false },
        onOpenQuickNeuralVault = { showQuickNeuralVault = true },
        onDismissRewind = { rewindTargetMessageId = null },
        onConfirmRewind = { idToRewind ->
            rewindTargetMessageId = null
            onRewindToMessage?.invoke(idToRewind)
        },
        onDismissMilestone = { activeMilestone = null },
        onOpenQuickProfile = { showQuickProfile = true },
        onDismissQuickProfile = { showQuickProfile = false },
        onDismissStarredSheet = { showStarredSheet = false },
        onJumpToMessage = jumpToMessageById,
        onSaveBotProfile = onSaveBotProfile,
        onResetChat = onResetChat,
        onOpenMemoryTimeline = { showMemoryTimeline = true },
        branchTargetMessageId = branchTargetMessageId,
        onDismissBranchDialog = { branchTargetMessageId = null },
        onConfirmCreateBranch = { msgId, label ->
            branchTargetMessageId = null
            haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
            viewModel.forkConversationAtMessage(
                targetMessageId = msgId,
                customBranchLabel = label,
                onBranchCreated = {
                    android.widget.Toast.makeText(context, "Yeni sohbet dalı oluşturuldu", android.widget.Toast.LENGTH_SHORT).show()
                }
            )
        },
        showGuestBotPicker = showGuestBotPicker,
        allUserBots = allUserBots,
        activeGuestBots = activeGuestBots,
        onDismissGuestBotPicker = { showGuestBotPicker = false },
        onAddGuestBot = { guestId -> viewModel.addGuestBotToScene(guestId) },
        onRemoveGuestBot = { guestId -> viewModel.removeGuestBotFromScene(guestId) },
        inspectingSceneImageMessage = inspectingSceneImageMessage,
        onDismissSceneImageInspect = { inspectingSceneImageMessage = null },
        onSetSceneImageAsBg = { msgId -> viewModel.setSceneImageAsChatBackground(msgId) },
        onRedrawSceneImage = { msgId -> viewModel.generateSceneImageForMessage(msgId, redraw = true) },
        onRemoveSceneImage = { msgId -> viewModel.removeSceneImageForMessage(msgId) }
    )

    if (showBranchTreeModal) {
        ChatBranchTreeModal(
            activeBotId = bot.id,
            branchFamily = branchFamily.ifEmpty { listOf(bot) },
            messageCounts = branchMessageCounts,
            onDismiss = { showBranchTreeModal = false },
            onSwitchBranch = { targetBotId ->
                showBranchTreeModal = false
                if (targetBotId != bot.id) {
                    viewModel.openBot(targetBotId)
                }
            },
            onRenameBranch = { targetId, newLabel ->
                viewModel.renameBranch(targetId, newLabel)
            },
            onDeleteBranch = { targetId ->
                viewModel.deleteBranch(targetId)
            }
        )
    }

    if (showMemoryTimeline) {
        com.example.ui.components.MemoryTimelineModal(
            botName = displayName,
            events = activeTimelineEvents,
            checkpoints = timelineCheckpoints,
            milestones = activeMilestones,
            childBranches = branchFamily.filter { it.parentBotId.isNotBlank() },
            onDismiss = {
                showMemoryTimeline = false
                timelineRecalibrationSummary = null
            },
            currentStoryDay = bot.storyDayCounter,
            currentCalendarDate = if (bot.hasExplicitStoryDate) bot.storyCalendarDate else "",
            currentSceneTime = bot.sceneTime,
            isRecalibratingTimeline = isRecalibratingTimeline,
            recalibrationSummary = timelineRecalibrationSummary,
            onRecalibrateTimeline = {
                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                viewModel.recalibrateTimelineFromAllMessages(bot.id) { res ->
                    res.onSuccess { info ->
                        val slotLabel = com.example.data.repository.TimePerceptionEngine
                            .prettySceneTime(info.newSceneTime)
                            .ifBlank { "Belirtilmedi" }
                        val modeLabel = if (info.usedAi) "Hibrit AI" else "Yerel Tarama"
                        val summary = "Gün ${info.previousDay} → Gün ${info.newDay} · $slotLabel · " +
                            "${info.scannedMessageCount} mesaj tarandı" +
                            (if (info.updatedEventCount > 0) " · ${info.updatedEventCount} anı güncellendi" else "") +
                            " ($modeLabel)"
                        timelineRecalibrationSummary = summary
                        android.widget.Toast.makeText(
                            context,
                            "Zaman çizelgesi hizalandı: Gün ${info.newDay} · $slotLabel ✨",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }.onFailure { err ->
                        android.widget.Toast.makeText(
                            context,
                            "Zaman çizelgesi düzenlenemedi: ${err.message}",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        )
    }

    if (showStoryStatsDialog) {
        com.example.ui.components.ChatStoryStatsDialog(
            context = context,
            bot = bot,
            displayName = displayName,
            validMessages = rawValidMessages,
            onDismiss = { showStoryStatsDialog = false }
        )
    }

    if (showBookmarksDialog) {
        com.example.ui.components.ChatStoryBookmarksDialog(
            context = context,
            botId = bot.id,
            displayName = displayName,
            validMessages = rawValidMessages,
            storyBookmarks = storyBookmarks,
            onBookmarksChanged = { storyBookmarks = it },
            onJumpToMessage = jumpToMessageById,
            onDismiss = { showBookmarksDialog = false }
        )
    }

    if (showDirectorDialog) {
        val lastAiReply = rawValidMessages.lastOrNull { it.role == "assistant" }?.text.orEmpty()
        com.example.ui.components.ChatStoryDirectorDialog(
            context = context,
            botId = bot.id,
            displayName = displayName,
            lastAssistantText = lastAiReply,
            currentResponseLength = userSettings?.responseLength ?: "standard",
            currentTtsSpeed = userSettings?.ttsSpeed ?: 1.0f,
            currentFontScale = chatFontScale,
            onSelectResponseLength = { len ->
                userSettings?.let { viewModel.updateSettings(it.copy(responseLength = len)) }
                android.widget.Toast.makeText(context, "Yanıt uzunluğu güncellendi", android.widget.Toast.LENGTH_SHORT).show()
            },
            onSelectTtsSpeed = { spd ->
                userSettings?.let { viewModel.updateSettings(it.copy(ttsSpeed = spd)) }
                android.widget.Toast.makeText(context, "Ses hızı: ${spd}x", android.widget.Toast.LENGTH_SHORT).show()
            },
            onSelectFontScale = { sc ->
                chatFontScale = com.example.util.ChatTypographyStore.saveFontScale(context, sc)
                android.widget.Toast.makeText(context, "Sohbet yazı boyutu kaydedildi", android.widget.Toast.LENGTH_SHORT).show()
            },
            onInsertMacro = { macroText ->
                inputText = if (inputText.isBlank()) macroText else "${inputText.trimEnd()}\n$macroText"
            },
            onDismiss = { showDirectorDialog = false }
        )
    }

    if (showScratchpadDialog) {
        com.example.ui.components.ChatScratchpadDialog(
            context = context,
            botId = bot.id,
            displayName = displayName,
            onDismiss = { showScratchpadDialog = false }
        )
    }

    val activeEditingMsg = editingMessageId?.let { editId ->
        rawValidMessages.firstOrNull { it.id == editId }
    }
    if (activeEditingMsg != null) {
        ChatEditMessageModal(
            initialText = editingText.ifBlank { activeEditingMsg.text },
            isUserMessage = activeEditingMsg.role == "user",
            onDismiss = { editingMessageId = null },
            onSave = { updatedText ->
                editingMessageId = null
                onEditMessage(activeEditingMsg.id, updatedText)
                android.widget.Toast.makeText(context, "Mesaj güncellendi", android.widget.Toast.LENGTH_SHORT).show()
            }
        )
    }
}