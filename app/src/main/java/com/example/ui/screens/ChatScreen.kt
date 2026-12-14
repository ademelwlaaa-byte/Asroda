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
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var inputText by remember(bot.id) {
        mutableStateOf(com.example.util.ChatDraftStore.loadDraft(context, bot.id))
    }
    val latestInputText by androidx.compose.runtime.rememberUpdatedState(inputText)
    LaunchedEffect(bot.id, inputText) {
        delay(180L)
        com.example.util.ChatDraftStore.saveDraft(context, bot.id, inputText)
    }
    DisposableEffect(bot.id, lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE ||
                event == androidx.lifecycle.Lifecycle.Event.ON_STOP
            ) {
                com.example.util.ChatDraftStore.saveDraft(
                    context = context,
                    botId = bot.id,
                    rawText = latestInputText,
                    flushSync = true
                )
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            com.example.util.ChatDraftStore.saveDraft(
                context = context,
                botId = bot.id,
                rawText = latestInputText,
                flushSync = true
            )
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

    val listState = remember(bot.id) { androidx.compose.foundation.lazy.LazyListState() }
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
    val incompleteMessageIds by viewModel.incompleteMessageIds.collectAsStateWithLifecycle()
    val activeGuestBots by viewModel.activeGuestBots.collectAsStateWithLifecycle()
    val tokenContextMetrics by viewModel.tokenContextMetrics.collectAsStateWithLifecycle()
    var showQuickApiSettings by remember(bot.id) { mutableStateOf(false) }
    var pinningToVaultMessage by remember(bot.id) { mutableStateOf<MessageEntity?>(null) }
    var addingToLorebookMessage by remember(bot.id) { mutableStateOf<MessageEntity?>(null) }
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

    // Sistem #18: Auto-dismiss milestone celebration after 4.5s (strictly scoped to active bot)
    LaunchedEffect(bot.id) {
        viewModel.milestoneEvent.collect { milestone ->
            if (milestone.botId != bot.id) return@collect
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

    // 20-message windowed pagination + stable top anchor while chatting
    val chatPageSize = 20
    var visibleMessageLimit by remember(bot.id) { mutableIntStateOf(chatPageSize) }
    var prevRawMessageCount by remember(bot.id) { mutableIntStateOf(rawValidMessages.size) }
    var expandedOldMessageIds by remember(bot.id) { mutableStateOf(emptySet<String>()) }
    var pendingPrependAnchorIndex by remember(bot.id) { mutableStateOf<Int?>(null) }
    var pendingSnapToBottomAfterCollapse by remember(bot.id) { mutableStateOf(false) }

    LaunchedEffect(bot.id, rawValidMessages.size) {
        val delta = rawValidMessages.size - prevRawMessageCount
        if (delta > 0 && prevRawMessageCount > 0 && rawValidMessages.size > visibleMessageLimit) {
            // Keep the top window anchor stable as new turns arrive so LazyColumn never drops index 0 mid-turn
            visibleMessageLimit += delta
        }
        prevRawMessageCount = rawValidMessages.size
    }

    val hiddenOlderCount = (rawValidMessages.size - visibleMessageLimit).coerceAtLeast(0)
    val paginatedValidMessages = remember(rawValidMessages, visibleMessageLimit) {
        if (rawValidMessages.size > visibleMessageLimit) rawValidMessages.takeLast(visibleMessageLimit)
        else rawValidMessages
    }
    val hasLoadOlderHeader = hiddenOlderCount > 0

    LaunchedEffect(pendingPrependAnchorIndex, paginatedValidMessages.size) {
        val anchorIdx = pendingPrependAnchorIndex ?: return@LaunchedEffect
        androidx.compose.runtime.withFrameNanos { }
        try {
            val clamped = anchorIdx.coerceIn(0, (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0))
            listState.scrollToItem(clamped)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Exception) {}
        pendingPrependAnchorIndex = null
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

    val searchResultIds = remember(searchResults) { searchResults.map { it.id } }
    LaunchedEffect(searchResultIds, localSearchQuery) {
        if (showSearchBar && localSearchQuery.isNotBlank() && searchResultIds.isNotEmpty()) {
            activeSearchIndex = 0
            jumpToMessageById(searchResultIds[0])
        }
    }

    LaunchedEffect(pendingJumpMessageId, paginatedValidMessages.size, hasLoadOlderHeader) {
        val targetId = pendingJumpMessageId ?: return@LaunchedEffect
        val idxInVisible = paginatedValidMessages.indexOfFirst { it.id == targetId }
        if (idxInVisible >= 0) {
            androidx.compose.runtime.withFrameNanos { }
            val lazyIdx = idxInVisible + if (hasLoadOlderHeader) 1 else 0
            try {
                listState.animateScrollToItem(lazyIdx)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Exception) {
                try {
                    listState.scrollToItem(lazyIdx)
                } catch (ce2: kotlinx.coroutines.CancellationException) {
                    throw ce2
                } catch (_: Exception) {}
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

    var isUserDraggingList by remember(bot.id) { mutableStateOf(false) }
    var isStickyToBottom by remember(bot.id) { mutableStateOf(true) }
    LaunchedEffect(isChatAtBottom, isUserDraggingList) {
        isStickyToBottom = com.example.util.ChatScrollPolicy.nextStickyState(
            currentSticky = isStickyToBottom,
            isUserScrollInProgress = isUserDraggingList,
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
                androidx.compose.runtime.withFrameNanos { }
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
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Exception) {}
    }

    LaunchedEffect(pendingSnapToBottomAfterCollapse, paginatedValidMessages.size) {
        if (!pendingSnapToBottomAfterCollapse) return@LaunchedEffect
        androidx.compose.runtime.withFrameNanos { }
        scrollToTrueBottom(animate = false)
        pendingSnapToBottomAfterCollapse = false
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

    // ── User-Controlled Reading & Top-Anchored AI Reply Reveal ──
    // 1. Initial entry: align cleanly ONCE (bottom for short last msg, crisp top for tall last msg).
    // 2. On Send / Continue / Cross-Talk / Retry: snapshot ALL pre-send IDs so we NEVER falsely match
    //    an older message 2-3 turns back; reveal the new user bubble smoothly at bottom, then glide
    //    the newly mounted AI reply cleanly from its BEGINNING until line 1 rests comfortably below
    //    the top header & fade mask — then stop completely so long replies stream quietly below fold.
    // 3. Any real human finger drag (DragInteraction.Start) immediately cancels auto-positioning.
    var hasDoneInitialEntryScroll by remember(bot.id) { mutableStateOf(false) }
    var awaitingNewTurnTopScroll by remember(bot.id) { mutableStateOf(false) }
    var sawSendingDuringAwait by remember(bot.id) { mutableStateOf(false) }
    var preSendMessageIds by remember(bot.id) { mutableStateOf<Set<String>>(emptySet()) }
    var didScrollToPendingUserMsg by remember(bot.id) { mutableStateOf(false) }
    var activeReplyAnchorMsgId by remember(bot.id) { mutableStateOf<String?>(null) }
    var pendingRecoverRegenTopMsgId by remember(bot.id) { mutableStateOf<String?>(null) }

    LaunchedEffect(bot.id, listState) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is androidx.compose.foundation.interaction.DragInteraction.Start -> {
                    isUserDraggingList = true
                    awaitingNewTurnTopScroll = false
                    activeReplyAnchorMsgId = null
                    pendingRecoverRegenTopMsgId = null
                    didScrollToPendingUserMsg = false
                    sawSendingDuringAwait = false
                }
                is androidx.compose.foundation.interaction.DragInteraction.Stop,
                is androidx.compose.foundation.interaction.DragInteraction.Cancel -> {
                    isUserDraggingList = false
                }
            }
        }
    }

    fun dismissInlinePopups() {
        expandedMenuMessageId = null
        expandedUserMenuMessageId = null
        reactionPickerMessageId = null
    }

    fun clearTurnScrollTracking() {
        awaitingNewTurnTopScroll = false
        sawSendingDuringAwait = false
        didScrollToPendingUserMsg = false
        activeReplyAnchorMsgId = null
        pendingRecoverRegenTopMsgId = null
    }

    fun markAwaitingNewTurnScroll() {
        preSendMessageIds = rawValidMessages.map { it.id }.toSet()
        didScrollToPendingUserMsg = false
        sawSendingDuringAwait = false
        activeReplyAnchorMsgId = null
        pendingRecoverRegenTopMsgId = null
        awaitingNewTurnTopScroll = true
    }

    fun markRegenerateTopAnchor() {
        val targetAiId = rawValidMessages.lastOrNull { it.role == "assistant" }?.id
        if (targetAiId != null) {
            awaitingNewTurnTopScroll = false
            didScrollToPendingUserMsg = false
            sawSendingDuringAwait = false
            activeReplyAnchorMsgId = targetAiId
            pendingRecoverRegenTopMsgId = targetAiId
        } else {
            markAwaitingNewTurnScroll()
        }
    }

    val screenDensity = androidx.compose.ui.platform.LocalDensity.current
    val latestIsSending by androidx.compose.runtime.rememberUpdatedState(isSending)
    val latestPaginatedMessages by androidx.compose.runtime.rememberUpdatedState(paginatedValidMessages)
    val latestHasLoadOlderHeader by androidx.compose.runtime.rememberUpdatedState(hasLoadOlderHeader)

    LaunchedEffect(bot.id, paginatedValidMessages.isNotEmpty()) {
        if (!hasDoneInitialEntryScroll && paginatedValidMessages.isNotEmpty()) {
            val totalLazy = (if (hasLoadOlderHeader) 1 else 0) + paginatedValidMessages.size + if (isSending) 1 else 0
            val lastMsg = paginatedValidMessages.lastOrNull()
            val lastMsgIdx = com.example.util.ChatScrollPolicy.computeNewTurnTopScrollIndex(
                hasLoadOlderHeader = hasLoadOlderHeader,
                messageIndexInVisible = paginatedValidMessages.lastIndex,
                totalLazyItems = totalLazy
            )
            if (lastMsgIdx != null) {
                try {
                    listState.scrollToItem(lastMsgIdx)
                    androidx.compose.runtime.withFrameNanos { }
                    val layoutInfo = listState.layoutInfo
                    val lastItem = layoutInfo.visibleItemsInfo.find { it.index == lastMsgIdx }
                    val viewportHeight = (layoutInfo.viewportEndOffset - layoutInfo.afterContentPadding) -
                        (layoutInfo.viewportStartOffset + layoutInfo.beforeContentPadding)
                    if (lastItem == null || viewportHeight <= 0 || lastItem.size <= viewportHeight) {
                        scrollToTrueBottom(animate = false)
                    }
                    // If the user re-entered while this bot is actively streaming in the background,
                    // smoothly attach our top-anchored reply reveal to the live streaming message.
                    if (isSending && lastMsg != null && lastMsg.role == "assistant" && lastMsg.status == "streaming") {
                        activeReplyAnchorMsgId = lastMsg.id
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (_: Exception) {}
            }
            hasDoneInitialEntryScroll = true
        }
    }

    // Track new user turn & hand off to the AI reply top-anchor observer as soon as the new AI bubble mounts
    LaunchedEffect(
        bot.id,
        awaitingNewTurnTopScroll,
        paginatedValidMessages.size,
        paginatedValidMessages.lastOrNull()?.id,
        isSending
    ) {
        if (!awaitingNewTurnTopScroll || paginatedValidMessages.isEmpty()) return@LaunchedEffect
        if (isSending) {
            sawSendingDuringAwait = true
        }

        // Strict full-set check: ONLY matches a genuinely brand-new assistant message (never an older turn!)
        val newestAiIdxInVisible = com.example.util.ChatScrollPolicy.findNewlyArrivedMessageIndex(
            visibleMessages = paginatedValidMessages,
            preSendMessageIds = preSendMessageIds,
            role = "assistant"
        )
        if (newestAiIdxInVisible >= 0) {
            val newAiMsg = paginatedValidMessages[newestAiIdxInVisible]
            activeReplyAnchorMsgId = newAiMsg.id
            awaitingNewTurnTopScroll = false
            sawSendingDuringAwait = false
            didScrollToPendingUserMsg = false
            return@LaunchedEffect
        }

        // If generation finished/failed/stopped without mounting a new AI bubble, clear the flag
        if (sawSendingDuringAwait && !isSending) {
            awaitingNewTurnTopScroll = false
            sawSendingDuringAwait = false
            didScrollToPendingUserMsg = false
            return@LaunchedEffect
        }

        // Smoothly reveal the newly sent user bubble + waiting shimmer at the bottom
        if (!didScrollToPendingUserMsg && !isUserDraggingList) {
            val newestUserIdxInVisible = com.example.util.ChatScrollPolicy.findNewlyArrivedMessageIndex(
                visibleMessages = paginatedValidMessages,
                preSendMessageIds = preSendMessageIds,
                role = "user"
            )
            if (newestUserIdxInVisible >= 0 || isSending) {
                didScrollToPendingUserMsg = true
                androidx.compose.runtime.withFrameNanos { }
                if (!isUserDraggingList) {
                    scrollToTrueBottom(animate = true)
                }
            }
        }
    }

    // Smoothly reveal the active AI reply from its BEGINNING until line 1 rests cleanly below header & fade mask
    LaunchedEffect(bot.id, activeReplyAnchorMsgId) {
        val targetId = activeReplyAnchorMsgId ?: return@LaunchedEffect
        val extraTopBreathingPx = with(screenDensity) { 4.dp.roundToPx() }

        // Wait one layout pass so the newly mounted AI bubble is measured in layoutInfo
        androidx.compose.runtime.withFrameNanos { }

        if (!isUserDraggingList && listState.layoutInfo.visibleItemsInfo.none { it.key == targetId }) {
            val idxInVis = latestPaginatedMessages.indexOfFirst { it.id == targetId }
            if (idxInVis >= 0) {
                val lazyIdx = idxInVis + if (latestHasLoadOlderHeader) 1 else 0
                try {
                    listState.animateScrollToItem(lazyIdx)
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    try { listState.scrollToItem(lazyIdx) } catch (_: Exception) {}
                }
                androidx.compose.runtime.withFrameNanos { }
            }
        }

        // On regenerate: if the bubble's top was clipped above the header, gently pull line 1 back into view
        if (!isUserDraggingList && pendingRecoverRegenTopMsgId == targetId) {
            pendingRecoverRegenTopMsgId = null
            val info = listState.layoutInfo
            val aiItem = info.visibleItemsInfo.find { it.key == targetId }
            if (aiItem != null) {
                val comfortableTopPx = info.viewportStartOffset + info.beforeContentPadding + extraTopBreathingPx
                val recoverDelta = com.example.util.ChatScrollPolicy.computeTopClipRecoveryDeltaPx(
                    bubbleTopPx = aiItem.offset,
                    comfortableTopPx = comfortableTopPx
                )
                if (recoverDelta < -2f) {
                    try {
                        listState.scrollBy(recoverDelta)
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (_: Exception) {}
                }
            }
        }

        androidx.compose.runtime.snapshotFlow {
            val info = listState.layoutInfo
            val aiItem = info.visibleItemsInfo.find { it.key == targetId }
            val comfortableTop = info.viewportStartOffset + info.beforeContentPadding + extraTopBreathingPx
            val viewportBottom = info.viewportEndOffset - info.afterContentPadding
            Triple(
                aiItem?.let { it.offset to (it.offset + it.size) },
                comfortableTop to viewportBottom,
                latestIsSending
            )
        }.collect { (bubbleBounds, viewportBounds, sendingNow) ->
            if (isUserDraggingList || activeReplyAnchorMsgId != targetId) {
                activeReplyAnchorMsgId = null
                return@collect
            }
            if (bubbleBounds != null) {
                val (bubbleTop, bubbleBottom) = bubbleBounds
                val (comfortableTop, viewportBottom) = viewportBounds
                val delta = com.example.util.ChatScrollPolicy.computeAiReplyTopAnchorScrollDeltaPx(
                    bubbleTopPx = bubbleTop,
                    bubbleBottomPx = bubbleBottom,
                    comfortableTopPx = comfortableTop,
                    viewportBottomPx = viewportBottom
                )
                var consumed = 0f
                if (delta > 2f) {
                    try {
                        consumed = listState.scrollBy(delta)
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (_: Exception) {}
                }
                val topReachedSweetSpot = bubbleTop <= comfortableTop + 4
                if (topReachedSweetSpot || (!sendingNow && (delta <= 2f || consumed < 1f))) {
                    activeReplyAnchorMsgId = null
                }
            } else if (!sendingNow) {
                activeReplyAnchorMsgId = null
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
                            dismissInlinePopups()
                            showPlusToolkit = false
                            onBack()
                        },
                        onQuickProfileClick = {
                            dismissInlinePopups()
                            showQuickProfile = true
                        },
                        onToggleSearch = {
                            dismissInlinePopups()
                            showPlusToolkit = false
                            showSearchBar = !showSearchBar
                            if (!showSearchBar) {
                                localSearchQuery = ""
                                activeSearchIndex = 0
                                viewModel.clearSearch()
                            }
                        },
                        onSettingsClick = {
                            dismissInlinePopups()
                            showBotSettings = true
                        },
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
                        ttsPlaybackStateFlow = viewModel.ttsPlaybackState,
                        onToggleTtsPauseResume = { viewModel.toggleTtsPauseResume() },
                        onCycleTtsRate = { viewModel.cycleTtsSpeechRate() },
                        onJumpToTtsMessage = { msgId -> jumpToMessageById(msgId) },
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
                    val latestAssistantMsgText = remember(validMessages) {
                        validMessages.lastOrNull { it.role == "assistant" }?.text.orEmpty()
                    }
                    ChatBottomInputDock(
                        inputText = inputText,
                        isSending = isSending,
                        canEditLastMessage = !isSending && !isSwitchingVersion && validMessages.isNotEmpty(),
                        showPlusToolkit = showPlusToolkit,
                        sendBurstTrigger = sendBurstTrigger,
                        rootSize = rootSize,
                        blurredBgBitmap = blurredBgBitmap,
                        refGlassBitmaps = refGlassBitmaps,
                        lastAssistantText = latestAssistantMsgText,
                        onInputTextChange = { inputText = it },
                        onTogglePlusToolkit = {
                            dismissInlinePopups()
                            showPlusToolkit = !showPlusToolkit
                        },
                        onDismissPlusToolkit = { showPlusToolkit = false },
                        onOpenStarredSheet = { showStarredSheet = true },
                        onContinueScene = {
                            dismissInlinePopups()
                            showPlusToolkit = false
                            markAwaitingNewTurnScroll()
                            if (onContinueScene != null) onContinueScene() else viewModel.continueStoryScene()
                        },
                        onSendMessage = { text ->
                            dismissInlinePopups()
                            showPlusToolkit = false
                            com.example.util.ChatDraftStore.clearDraft(context, bot.id, flushSync = true)
                            com.example.util.StorySessionGoalStore.recordTurn(context)
                            markAwaitingNewTurnScroll()
                            onSendMessage(text)
                        },
                        onEditLastMessage = {
                            dismissInlinePopups()
                            showPlusToolkit = false
                            validMessages.lastOrNull()?.let { target ->
                                editingMessageId = target.id
                                editingText = target.text
                            }
                        },
                        onOpenBackgroundPicker = { showBackgroundPicker = true },
                        onTriggerSendBurst = { sendBurstTrigger += 1 },
                        onStopGeneration = {
                            clearTurnScrollTracking()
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
                                    try {
                                        listState.animateScrollToItem(0)
                                    } catch (ce: kotlinx.coroutines.CancellationException) {
                                        throw ce
                                    } catch (_: Exception) {}
                                }
                            }
                        },
                        activeGuestBots = activeGuestBots,
                        onTriggerCrossTalk = {
                            dismissInlinePopups()
                            showPlusToolkit = false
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
                                val isEditedUserMsg = rawValidMessages.firstOrNull { it.id == id }?.role == "user"
                                editingMessageId = null
                                if (isEditedUserMsg) {
                                    markAwaitingNewTurnScroll()
                                }
                                onEditMessage(id, text)
                                android.widget.Toast.makeText(
                                    context,
                                    if (isEditedUserMsg) "Mesaj güncellendi, yeni yanıt üretiliyor..." else "Yanıt güncellendi",
                                    android.widget.Toast.LENGTH_SHORT
                                ).show()
                            },
                            onToggleUserMenu = { id ->
                                expandedMenuMessageId = null
                                reactionPickerMessageId = null
                                expandedUserMenuMessageId = if (expandedUserMenuMessageId != id) id else null
                            },
                            onToggleBotMenu = { id ->
                                expandedUserMenuMessageId = null
                                reactionPickerMessageId = null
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
                                expandedMenuMessageId = null
                                markAwaitingNewTurnScroll()
                                if (onContinueScene != null) onContinueScene() else viewModel.continueStoryScene()
                            },
                            onRegenerate = {
                                expandedMenuMessageId = null
                                markRegenerateTopAnchor()
                                onRegenerate()
                            },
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
                            incompleteMessageIds = incompleteMessageIds,
                            onCompleteTruncatedMessage = { msgId ->
                                expandedMenuMessageId = null
                                viewModel.completeTruncatedMessage(msgId)
                            },
                            onRetryFailedMessage = { msgId ->
                                expandedUserMenuMessageId = null
                                markAwaitingNewTurnScroll()
                                onRetryMessage?.invoke(msgId) ?: viewModel.retryMessage(msgId)
                            },
                            onPinMessageToVault = { msg ->
                                expandedMenuMessageId = null
                                expandedUserMenuMessageId = null
                                pinningToVaultMessage = msg
                            },
                            onAddMessageToLorebook = { msg ->
                                expandedMenuMessageId = null
                                expandedUserMenuMessageId = null
                                addingToLorebookMessage = msg
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    }

                    val lastMessageLazyIndex = remember(hasLoadOlderHeader, validMessages.size) {
                        if (validMessages.isEmpty()) -1
                        else (if (hasLoadOlderHeader) 1 else 0) + validMessages.lastIndex
                    }
                    val showScrollToBottom = remember(lastMessageLazyIndex) {
                        derivedStateOf {
                            val lastVisibleIdx = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index
                            com.example.util.ChatScrollPolicy.shouldShowScrollToBottomButton(
                                canScrollForward = listState.canScrollForward,
                                isAtBottom = isChatAtBottom,
                                lastMessageLazyIndex = lastMessageLazyIndex,
                                lastVisibleIndex = lastVisibleIdx
                            )
                        }
                    }

                    ChatFloatingErrorBanner(
                        errorMessage = errorMessage,
                        topInsetPadding = topInsetPadding,
                        isSending = isSending,
                        onRetryFromBanner = onRetryFromBanner?.let { retryFn ->
                            {
                                markAwaitingNewTurnScroll()
                                retryFn()
                            }
                        },
                        onRetryWithBackupProvider = {
                            markAwaitingNewTurnScroll()
                            viewModel.retryWithBackupProvider()
                        },
                        onOpenApiSettings = {
                            showQuickApiSettings = true
                        },
                        onRetryLiteraryFraming = {
                            markAwaitingNewTurnScroll()
                            viewModel.retryWithSoftenedPrompt(bot.id)
                        },
                        onClearError = onClearError,
                        modifier = Modifier.align(Alignment.TopCenter)
                    )

                    ChatScrollToBottomFab(
                        visible = showScrollToBottom.value,
                        rootSize = rootSize,
                        blurredBgBitmap = blurredBgBitmap,
                        onClick = {
                            haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                            isStickyToBottom = true
                            activeReplyAnchorMsgId = null
                            awaitingNewTurnTopScroll = false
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
            dismissInlinePopups()
            clearTurnScrollTracking()
            onRewindToMessage?.invoke(idToRewind)
        },
        onDismissMilestone = { activeMilestone = null },
        onOpenQuickProfile = { showQuickProfile = true },
        onDismissQuickProfile = { showQuickProfile = false },
        onDismissStarredSheet = { showStarredSheet = false },
        onJumpToMessage = jumpToMessageById,
        onSaveBotProfile = onSaveBotProfile,
        onResetChat = { fullReset ->
            dismissInlinePopups()
            clearTurnScrollTracking()
            if (fullReset) {
                inputText = ""
                com.example.util.ChatDraftStore.clearDraft(context, bot.id, flushSync = true)
            }
            onResetChat(fullReset)
        },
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
                    }.onFailure {
                        android.widget.Toast.makeText(
                            context,
                            "Zaman çizelgesi şu an hizalanamadı, lütfen tekrar deneyin.",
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
        val isEditedUserMsg = activeEditingMsg.role == "user"
        ChatEditMessageModal(
            messageId = activeEditingMsg.id,
            initialText = editingText.ifBlank { activeEditingMsg.text },
            isUserMessage = isEditedUserMsg,
            onDismiss = { editingMessageId = null },
            onSave = { updatedText ->
                editingMessageId = null
                if (isEditedUserMsg) {
                    markAwaitingNewTurnScroll()
                }
                onEditMessage(activeEditingMsg.id, updatedText)
                android.widget.Toast.makeText(
                    context,
                    if (isEditedUserMsg) "Mesaj güncellendi, yeni yanıt üretiliyor..." else "Yanıt güncellendi",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        )
    }

    if (showQuickApiSettings && userSettings != null) {
        com.example.ui.components.GlobalSettingsModal(
            settings = userSettings,
            onDismiss = { showQuickApiSettings = false },
            onSaveSettings = { updated -> viewModel.updateSettings(updated) },
            onExportData = { includeKeys -> viewModel.exportBackupJson(includeKeys) },
            onImportData = { json, merge -> viewModel.importBackupJson(json, merge) },
            viewModel = viewModel
        )
    }

    pinningToVaultMessage?.let { targetMsg ->
        val cleanPreview = remember(targetMsg.id) {
            com.example.util.ResponseSanitizer.stripAllInternalProtocolBlocks(targetMsg.text).trim().take(360)
        }
        var vaultSubject by remember(targetMsg.id) {
            mutableStateOf(
                if (targetMsg.role == "user") bot.userCharName.ifBlank { "Kullanıcı" } else displayName
            )
        }
        var vaultTitle by remember(targetMsg.id) { mutableStateOf("Sabitlenen Sahne Bilgisi") }
        var vaultValue by remember(targetMsg.id) { mutableStateOf(cleanPreview) }
        com.example.ui.components.MorCamDialogShell(
            onDismissRequest = { pinningToVaultMessage = null },
            title = "Hafızaya Sabitle (Kalıcı)",
            subtitle = "Bu bilgi Neural Vault'a kilitlenir ve gelecekteki tüm sahnelerde korunur."
        ) {
            com.example.ui.components.MorCamGlassTextField(
                value = vaultSubject,
                onValueChange = { vaultSubject = it },
                placeholder = "Özne / Karakter",
                singleLine = true
            )
            androidx.compose.foundation.layout.Spacer(modifier = Modifier.padding(top = 8.dp))
            com.example.ui.components.MorCamGlassTextField(
                value = vaultTitle,
                onValueChange = { vaultTitle = it },
                placeholder = "Kısa Başlık",
                singleLine = true
            )
            androidx.compose.foundation.layout.Spacer(modifier = Modifier.padding(top = 8.dp))
            com.example.ui.components.MorCamGlassTextField(
                value = vaultValue,
                onValueChange = { vaultValue = it },
                placeholder = "Hatırlanacak Gerçek / Not",
                singleLine = false,
                minHeight = 96.dp
            )
            androidx.compose.foundation.layout.Spacer(modifier = Modifier.padding(top = 12.dp))
            androidx.compose.foundation.layout.Row(
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp)
            ) {
                com.example.ui.components.MorCamCapsuleButton(
                    text = "Vazgeç",
                    variant = com.example.ui.components.MorCamButtonVariant.Secondary,
                    onClick = { pinningToVaultMessage = null },
                    modifier = Modifier.weight(1f)
                )
                com.example.ui.components.MorCamCapsuleButton(
                    text = "Sabitle",
                    variant = com.example.ui.components.MorCamButtonVariant.Primary,
                    enabled = vaultValue.isNotBlank(),
                    onClick = {
                        viewModel.pinMessageSnippetToVault(
                            botId = bot.id,
                            subject = vaultSubject,
                            title = vaultTitle,
                            snippet = vaultValue
                        ) { ok ->
                            android.widget.Toast.makeText(
                                context,
                                if (ok) "📌 Neural Vault'a kalıcı olarak sabitlendi" else "Kaydedilemedi",
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                        }
                        pinningToVaultMessage = null
                    },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }

    addingToLorebookMessage?.let { targetMsg ->
        val cleanPreview = remember(targetMsg.id) {
            com.example.util.ResponseSanitizer.stripAllInternalProtocolBlocks(targetMsg.text).trim().take(650)
        }
        var loreTitle by remember(targetMsg.id) { mutableStateOf("") }
        var loreKeywords by remember(targetMsg.id) { mutableStateOf("") }
        var loreContent by remember(targetMsg.id) { mutableStateOf(cleanPreview) }
        com.example.ui.components.MorCamDialogShell(
            onDismissRequest = { addingToLorebookMessage = null },
            title = "Lorebook'a Hızlı Ekle",
            subtitle = "Seçilen anahtar kelimeler geçtiğinde bu bilgi otomatik sahneye enjekte edilir."
        ) {
            com.example.ui.components.MorCamGlassTextField(
                value = loreTitle,
                onValueChange = { loreTitle = it },
                placeholder = "Madde Başlığı (Örn: Gümüş Hançer)",
                singleLine = true
            )
            androidx.compose.foundation.layout.Spacer(modifier = Modifier.padding(top = 8.dp))
            com.example.ui.components.MorCamGlassTextField(
                value = loreKeywords,
                onValueChange = { loreKeywords = it },
                placeholder = "Anahtar Kelimeler (virgülle ayırın)",
                singleLine = true
            )
            androidx.compose.foundation.layout.Spacer(modifier = Modifier.padding(top = 8.dp))
            com.example.ui.components.MorCamGlassTextField(
                value = loreContent,
                onValueChange = { loreContent = it },
                placeholder = "Ansiklopedi İçeriği",
                singleLine = false,
                minHeight = 96.dp
            )
            androidx.compose.foundation.layout.Spacer(modifier = Modifier.padding(top = 12.dp))
            androidx.compose.foundation.layout.Row(
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp)
            ) {
                com.example.ui.components.MorCamCapsuleButton(
                    text = "Vazgeç",
                    variant = com.example.ui.components.MorCamButtonVariant.Secondary,
                    onClick = { addingToLorebookMessage = null },
                    modifier = Modifier.weight(1f)
                )
                com.example.ui.components.MorCamCapsuleButton(
                    text = "Kaydet",
                    variant = com.example.ui.components.MorCamButtonVariant.Primary,
                    enabled = loreTitle.isNotBlank() && loreContent.isNotBlank(),
                    onClick = {
                        viewModel.quickAddLorebookEntryForBot(
                            botId = bot.id,
                            botName = displayName,
                            title = loreTitle,
                            keywords = loreKeywords,
                            content = loreContent
                        ) { ok ->
                            android.widget.Toast.makeText(
                                context,
                                if (ok) "📖 Lorebook'a eklendi ve bu bota bağlandı" else "Kaydedilemedi",
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                        }
                        addingToLorebookMessage = null
                    },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}