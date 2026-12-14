package com.example.data.managers

import android.content.Context
import com.example.data.local.BotEntity
import com.example.data.local.MessageEntity
import com.example.data.local.MilestoneEntity
import com.example.data.repository.AiReplyResult
import com.example.data.repository.EmochiRepository
import com.example.ui.viewmodel.TokenContextMetrics
import com.example.util.ApiErrorFormatter
import com.example.util.AppFeatureFlags
import com.example.util.DynamicDifficultyCalibrator
import com.example.util.ResponseSanitizer
import com.example.util.SceneImageGenerator
import com.example.work.ChatGenerationForegroundService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Process-scoped per-bot AI chat generation & post-turn orchestration engine.
 *
 * Lives on [com.example.EmochiApplication] rather than any Activity/ViewModel so active
 * streaming responses, Room writes, memory extraction, summaries, and scene-image generation
 * continue uninterrupted when the user presses Home, locks the screen, switches apps, backs
 * out to the bot list, or switches to another character.
 */
class BackgroundChatGenerationManager(
    context: Context,
    private val repository: EmochiRepository
) {
    private val appContext: Context = context.applicationContext
    private val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    data class BotGenerationState(
        val botId: String,
        val botName: String = "",
        val isSending: Boolean = false,
        val streamingMsgId: String? = null,
        val streamingText: String? = null,
        val isStreamingThinking: Boolean = false,
        val errorMessage: String? = null,
        val startedAtMs: Long = 0L
    )

    data class BotMemoryCommitEvent(
        val botId: String,
        val summary: EmochiRepository.MemoryCommitSummary,
        val defaultPov: String
    )

    data class AutoSpeakEvent(
        val botId: String,
        val messageId: String,
        val text: String
    )

    private val _botStates = MutableStateFlow<Map<String, BotGenerationState>>(emptyMap())
    val botStates: StateFlow<Map<String, BotGenerationState>> = _botStates.asStateFlow()

    val activeGeneratingBotIds: StateFlow<Set<String>> = _botStates
        .map { map -> map.values.asSequence().filter { it.isSending }.map { it.botId }.toSet() }
        .stateIn(appScope, SharingStarted.Eagerly, emptySet())

    private val _tokenContextMetricsByBotId = MutableStateFlow<Map<String, TokenContextMetrics>>(emptyMap())
    val tokenContextMetricsByBotId: StateFlow<Map<String, TokenContextMetrics>> = _tokenContextMetricsByBotId.asStateFlow()

    private val _lastSystemPromptByBotId = MutableStateFlow<Map<String, String>>(emptyMap())
    val lastSystemPromptByBotId: StateFlow<Map<String, String>> = _lastSystemPromptByBotId.asStateFlow()

    private val _generatingSceneImageIds = MutableStateFlow<Set<String>>(emptySet())
    val generatingSceneImageIds: StateFlow<Set<String>> = _generatingSceneImageIds.asStateFlow()

    private val _incompleteMessageIds = MutableStateFlow<Set<String>>(emptySet())
    val incompleteMessageIds: StateFlow<Set<String>> = _incompleteMessageIds.asStateFlow()

    private val _milestoneEvents = MutableSharedFlow<MilestoneEntity>(extraBufferCapacity = 8)
    val milestoneEvents: SharedFlow<MilestoneEntity> = _milestoneEvents.asSharedFlow()

    private val _memoryCommitEvents = MutableSharedFlow<BotMemoryCommitEvent>(extraBufferCapacity = 8)
    val memoryCommitEvents: SharedFlow<BotMemoryCommitEvent> = _memoryCommitEvents.asSharedFlow()

    private val _autoSpeakEvents = MutableSharedFlow<AutoSpeakEvent>(extraBufferCapacity = 4)
    val autoSpeakEvents: SharedFlow<AutoSpeakEvent> = _autoSpeakEvents.asSharedFlow()

    private val _botDataRefreshEvents = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val botDataRefreshEvents: SharedFlow<String> = _botDataRefreshEvents.asSharedFlow()

    private val _isAppInForeground = MutableStateFlow(true)
    private val _currentlyViewedBotId = MutableStateFlow<String?>(null)

    private val botMutexes = ConcurrentHashMap<String, Mutex>()
    private val botJobs = ConcurrentHashMap<String, Job>()
    private val postTurnExtractionJobs = ConcurrentHashMap<String, Job>()
    private val lastSummarizationMsgCountMap = ConcurrentHashMap<String, Int>()

    fun setAppInForeground(inForeground: Boolean) {
        _isAppInForeground.value = inForeground
    }

    fun setCurrentlyViewedBotId(botId: String?) {
        _currentlyViewedBotId.value = botId
    }

    fun isBotSending(botId: String): Boolean = _botStates.value[botId]?.isSending == true

    fun hasAnyActiveGeneration(): Boolean = _botStates.value.values.any { it.isSending }

    fun getStreamingMessageId(botId: String): String? = _botStates.value[botId]?.streamingMsgId

    fun setBotError(botId: String, message: String?) {
        updateBotState(botId) { prev ->
            prev.copy(errorMessage = message)
        }
    }

    fun clearError(botId: String) {
        updateBotState(botId) { prev ->
            if (prev.errorMessage == null) prev else prev.copy(errorMessage = null)
        }
    }

    fun setLastSystemPrompt(botId: String, prompt: String?) {
        _lastSystemPromptByBotId.update { map ->
            if (prompt.isNullOrBlank()) map - botId else map + (botId to prompt)
        }
    }

    fun cancelPostTurnExtraction(botId: String) {
        repository.utilityAiCoordinator.invalidateBot(botId)
        postTurnExtractionJobs.remove(botId)?.cancel()
    }

    fun stopGeneration(botId: String) {
        botJobs.remove(botId)?.cancel()
        updateBotState(botId) { prev ->
            prev.copy(
                isSending = false,
                streamingMsgId = null,
                streamingText = null,
                isStreamingThinking = false
            )
        }
        syncForegroundService()
    }

    fun onBotResetOrDeleted(botId: String) {
        stopGeneration(botId)
        cancelPostTurnExtraction(botId)
        lastSummarizationMsgCountMap.remove(botId)
        _botStates.update { it - botId }
        _tokenContextMetricsByBotId.update { it - botId }
        _lastSystemPromptByBotId.update { it - botId }
        syncForegroundService()
    }

    private fun mutexFor(botId: String): Mutex =
        botMutexes.computeIfAbsent(botId) { Mutex() }

    private fun updateBotState(
        botId: String,
        transform: (BotGenerationState) -> BotGenerationState
    ) {
        _botStates.update { current ->
            val prev = current[botId] ?: BotGenerationState(botId = botId)
            val next = transform(prev)
            current + (botId to next)
        }
    }

    private fun clearStreamingForBot(botId: String) {
        updateBotState(botId) { prev ->
            prev.copy(
                streamingMsgId = null,
                streamingText = null,
                isStreamingThinking = false
            )
        }
    }

    private fun syncForegroundService() {
        val activeStates = _botStates.value.values
            .filter { it.isSending }
            .sortedByDescending { it.startedAtMs }
        val primary = activeStates.firstOrNull()
        ChatGenerationForegroundService.syncState(
            context = appContext,
            activeCount = activeStates.size,
            primaryBotId = primary?.botId.orEmpty(),
            primaryBotName = primary?.botName.orEmpty()
        )
    }

    private fun shouldRunSummarization(botId: String, totalMsgCount: Int): Boolean {
        val lastCount = lastSummarizationMsgCountMap[botId] ?: 0
        val sinceLastSummarization = totalMsgCount - lastCount
        if (totalMsgCount < 10) return false
        return totalMsgCount % 6 == 0 || sinceLastSummarization >= 12
    }

    private fun markSummarizationDone(botId: String, msgCount: Int) {
        lastSummarizationMsgCountMap[botId] = msgCount
    }

    private fun schedulePostTurnMemoryExtraction(
        bot: BotEntity,
        allMsgs: List<MessageEntity>,
        userText: String,
        aiReply: String,
        sourceMessageId: String? = null
    ) {
        if (bot.id.startsWith("book_") || bot.mode == "book") return
        val job = repository.enqueueCoalescedPostTurnMemoryWork(
            bot = bot,
            recentMessages = allMsgs,
            latestUserMsg = userText,
            latestAiReply = aiReply,
            scope = appScope,
            sourceMessageId = sourceMessageId
        ) { summary ->
            try {
                if (summary.hasAnyChange) {
                    _memoryCommitEvents.tryEmit(
                        BotMemoryCommitEvent(
                            botId = bot.id,
                            summary = summary,
                            defaultPov = bot.aiName
                        )
                    )
                }
                _botDataRefreshEvents.tryEmit(bot.id)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
            }
        }
        if (job != null) {
            postTurnExtractionJobs[bot.id] = job
        }
    }

    private fun launchBotGeneration(
        botId: String,
        initialBotNameHint: String = "",
        block: suspend () -> Unit
    ): Boolean {
        val mutex = mutexFor(botId)
        if (isBotSending(botId)) return false
        if (!mutex.tryLock()) return false

        val now = System.currentTimeMillis()
        updateBotState(botId) { prev ->
            prev.copy(
                botName = initialBotNameHint.ifBlank { prev.botName },
                isSending = true,
                errorMessage = null,
                startedAtMs = now
            )
        }
        syncForegroundService()

        val job = appScope.launch {
            try {
                block()
            } finally {
                clearStreamingForBot(botId)
                updateBotState(botId) { prev -> prev.copy(isSending = false) }
                botJobs.remove(botId)
                if (mutex.isLocked) {
                    try {
                        mutex.unlock()
                    } catch (_: Exception) {
                    }
                }
                syncForegroundService()
            }
        }
        botJobs[botId] = job
        return true
    }

    private fun resolveDisplayName(bot: BotEntity): String {
        return if (bot.mode == "universe" && bot.universeName.isNotBlank()) {
            bot.universeName
        } else {
            bot.aiName.ifBlank { bot.universeName }.ifBlank { "Karakter" }
        }
    }

    private suspend fun executeStreamingReplyAndPersist(
        bot: BotEntity,
        messagesForPrompt: List<MessageEntity>,
        literaryFramingMode: Boolean = false,
        timestampHint: Long = System.currentTimeMillis(),
        beforeFinalPersist: (suspend () -> Unit)? = null,
        reuseMessageId: String? = null,
        saveAsNewVersion: Boolean = false,
        storageBotId: String = bot.id,
        speakerBotId: String = "",
        speakerName: String = "",
        extraSystemDirective: String = "",
        skipDynamicDifficultyUpdate: Boolean = false,
        preserveExistingTimestamp: Long? = null
    ): Pair<MessageEntity, AiReplyResult> {
        val isReuse = !reuseMessageId.isNullOrBlank()
        val liveMsgId = reuseMessageId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val msgTimestamp = preserveExistingTimestamp ?: timestampHint.coerceAtLeast(System.currentTimeMillis())
        var placeholderInserted = isReuse
        var latestVisibleText = ""
        var latestThinking = false
        var lastPublishMs = 0L
        var pendingFlushJob: Job? = null
        val coalesceLock = Any()

        updateBotState(storageBotId) { prev ->
            prev.copy(
                botName = resolveDisplayName(bot).ifBlank { prev.botName },
                streamingMsgId = if (isReuse) liveMsgId else prev.streamingMsgId,
                streamingText = if (isReuse) "" else prev.streamingText
            )
        }
        syncForegroundService()

        suspend fun ensurePlaceholderBubble() {
            if (!placeholderInserted) {
                placeholderInserted = true
                updateBotState(storageBotId) { prev ->
                    prev.copy(
                        streamingMsgId = liveMsgId,
                        streamingText = ""
                    )
                }
                repository.saveMessage(
                    MessageEntity(
                        id = liveMsgId,
                        botId = storageBotId,
                        role = "assistant",
                        text = "",
                        timestamp = msgTimestamp,
                        status = "streaming",
                        speakerBotId = speakerBotId,
                        speakerName = speakerName
                    )
                )
            }
        }

        fun publishNow(text: String, thinking: Boolean) {
            lastPublishMs = System.currentTimeMillis()
            updateBotState(storageBotId) { prev ->
                if (prev.streamingMsgId == liveMsgId) {
                    prev.copy(streamingText = text, isStreamingThinking = thinking)
                } else {
                    prev
                }
            }
        }

        try {
            val pairedUserMsgId = messagesForPrompt.lastOrNull { it.role == "user" }?.id.orEmpty()
            if (!isReuse && storageBotId == bot.id) {
                repository.captureTurnPreSnapshot(
                    botId = bot.id,
                    messageId = liveMsgId,
                    userMessageId = pairedUserMsgId
                )
            }

            val replyResult = repository.generateAiReplyStream(
                bot = bot,
                messages = messagesForPrompt,
                literaryFramingMode = literaryFramingMode,
                extraSystemDirective = extraSystemDirective,
                skipDynamicDifficultyUpdate = skipDynamicDifficultyUpdate,
                onFirstToken = {},
                onResetVisibleStream = {
                    synchronized(coalesceLock) {
                        pendingFlushJob?.cancel()
                        pendingFlushJob = null
                        latestVisibleText = ""
                        latestThinking = false
                    }
                    if (placeholderInserted) {
                        publishNow("", false)
                    }
                },
                onVisibleDelta = { visibleSnapshot, isThinking ->
                    if (visibleSnapshot.isNotEmpty() || isThinking) {
                        ensurePlaceholderBubble()
                    }
                    val shouldPublishImmediately: Boolean
                    synchronized(coalesceLock) {
                        latestVisibleText = visibleSnapshot
                        latestThinking = isThinking
                        val now = System.currentTimeMillis()
                        shouldPublishImmediately = (now - lastPublishMs) >= 33L || lastPublishMs == 0L
                        if (shouldPublishImmediately) {
                            pendingFlushJob?.cancel()
                            pendingFlushJob = null
                        } else if (pendingFlushJob == null || pendingFlushJob?.isActive != true) {
                            pendingFlushJob = appScope.launch {
                                delay(33L)
                                val (snapText, snapThink) = synchronized(coalesceLock) {
                                    pendingFlushJob = null
                                    Pair(latestVisibleText, latestThinking)
                                }
                                if (_botStates.value[storageBotId]?.streamingMsgId == liveMsgId) {
                                    publishNow(snapText, snapThink)
                                }
                            }
                        }
                    }
                    if (shouldPublishImmediately && _botStates.value[storageBotId]?.streamingMsgId == liveMsgId) {
                        publishNow(visibleSnapshot, isThinking)
                    }
                }
            )

            synchronized(coalesceLock) {
                pendingFlushJob?.cancel()
                pendingFlushJob = null
            }

            val replyText = replyResult.replyText
            if (replyText.isBlank()) {
                if (placeholderInserted && !isReuse) {
                    try { repository.deleteMessage(liveMsgId) } catch (_: Exception) {}
                }
                clearStreamingForBot(storageBotId)
                throw IllegalStateException("Model boş yanıt döndürdü.")
            }

            if (replyResult.systemPromptSnapshot.isNotBlank()) {
                _lastSystemPromptByBotId.update { it + (storageBotId to replyResult.systemPromptSnapshot) }
            }

            _tokenContextMetricsByBotId.update {
                it + (
                    storageBotId to TokenContextMetrics(
                        systemTokens = replyResult.estimatedSystemTokens,
                        memoryTokens = replyResult.estimatedMemoryTokens,
                        messagesTokens = replyResult.estimatedMessagesTokens,
                        contextWindowTokens = replyResult.modelContextWindowTokens.coerceAtLeast(4_096),
                        lastPromptTokens = replyResult.turnPromptTokens,
                        lastCandidateTokens = replyResult.turnCandidateTokens,
                        ragRouteMode = replyResult.ragRouteMode
                    )
                )
            }

            beforeFinalPersist?.invoke()

            val sanitizedReply = ResponseSanitizer.sanitizeForDisplay(replyText).ifBlank { replyText }
            // Guarantee final words are flushed to UI BEFORE persisting to Room (eliminates 33ms coalesce drop)
            if (placeholderInserted && _botStates.value[storageBotId]?.streamingMsgId == liveMsgId) {
                publishNow(sanitizedReply, false)
            }
            val finalAiMsg = if (isReuse && saveAsNewVersion) {
                repository.appendAndActivateMessageVersion(
                    botId = storageBotId,
                    messageId = liveMsgId,
                    newText = sanitizedReply,
                    newProvider = replyResult.usedProvider
                ) ?: MessageEntity(
                    id = liveMsgId,
                    botId = storageBotId,
                    role = "assistant",
                    text = sanitizedReply,
                    timestamp = msgTimestamp,
                    status = "success",
                    provider = replyResult.usedProvider,
                    speakerBotId = speakerBotId,
                    speakerName = speakerName
                ).also { repository.saveMessage(it) }
            } else {
                MessageEntity(
                    id = liveMsgId,
                    botId = storageBotId,
                    role = "assistant",
                    text = sanitizedReply,
                    timestamp = preserveExistingTimestamp ?: msgTimestamp.coerceAtLeast(System.currentTimeMillis()),
                    status = "success",
                    provider = replyResult.usedProvider,
                    speakerBotId = speakerBotId,
                    speakerName = speakerName
                ).also { repository.saveMessage(it) }
            }

            _incompleteMessageIds.update { set ->
                if (replyResult.isIncomplete) set + finalAiMsg.id else set - finalAiMsg.id
            }

            if (storageBotId == bot.id) {
                repository.finalizeTurnRollbackSnapshot(botId = bot.id, messageId = finalAiMsg.id)
            }
            clearStreamingForBot(storageBotId)

            // Only auto-speak if user is actively viewing this exact bot in the foreground!
            if (_isAppInForeground.value && _currentlyViewedBotId.value == storageBotId) {
                _autoSpeakEvents.tryEmit(
                    AutoSpeakEvent(
                        botId = storageBotId,
                        messageId = finalAiMsg.id,
                        text = sanitizedReply
                    )
                )
            }

            _botDataRefreshEvents.tryEmit(storageBotId)
            return Pair(finalAiMsg, replyResult)
        } catch (ce: CancellationException) {
            synchronized(coalesceLock) {
                pendingFlushJob?.cancel()
                pendingFlushJob = null
            }
            val partial = ResponseSanitizer.sanitizeForDisplay(latestVisibleText).trim()
            if (placeholderInserted && !isReuse) {
                if (partial.length >= 8) {
                    withContext(NonCancellable) {
                        try {
                            repository.saveMessage(
                                MessageEntity(
                                    id = liveMsgId,
                                    botId = storageBotId,
                                    role = "assistant",
                                    text = partial,
                                    timestamp = msgTimestamp,
                                    status = "success",
                                    speakerBotId = speakerBotId,
                                    speakerName = speakerName
                                )
                            )
                        } catch (_: Exception) {}
                    }
                } else {
                    withContext(NonCancellable) {
                        try { repository.deleteMessage(liveMsgId) } catch (_: Exception) {}
                    }
                }
            }
            clearStreamingForBot(storageBotId)
            throw ce
        } catch (e: Exception) {
            synchronized(coalesceLock) {
                pendingFlushJob?.cancel()
                pendingFlushJob = null
            }
            if (placeholderInserted && !isReuse) {
                try { repository.deleteMessage(liveMsgId) } catch (_: Exception) {}
            }
            clearStreamingForBot(storageBotId)
            throw e
        }
    }

    fun sendMessage(botId: String, text: String, botNameHint: String = "") {
        val sanitizedText = repository.sanitizeUserInput(text)
        if (sanitizedText.isBlank()) return

        launchBotGeneration(botId = botId, initialBotNameHint = botNameHint) {
            val currentBot = repository.getBot(botId) ?: return@launchBotGeneration
            updateBotState(botId) { it.copy(botName = resolveDisplayName(currentBot)) }
            syncForegroundService()
            var savedUserMsg: MessageEntity? = null
            var savedAnyAssistant = false
            try {
                repository.resetRegenerateCount(botId)

                val now = System.currentTimeMillis()
                val userMsg = MessageEntity(
                    id = UUID.randomUUID().toString(),
                    botId = botId,
                    role = "user",
                    text = sanitizedText,
                    timestamp = now,
                    status = "success"
                )
                repository.saveMessage(userMsg)
                savedUserMsg = userMsg

                val currentMsgs = repository.getMessageListForBot(botId)
                val previousAtmosphere = currentBot.worldAtmosphere
                val previousSceneTime = currentBot.sceneTime

                val activeGuests = if (AppFeatureFlags.isMultiBotSceneEnabled) {
                    MultiBotSceneCoordinator
                        .parseGuestBotIds(currentBot.activeGuestBotIdsJson)
                        .mapNotNull { gid -> repository.getBot(gid) }
                } else emptyList()

                val turnPlan = MultiBotSceneCoordinator.planTurnSpeakers(
                    hostBot = currentBot,
                    guestBots = activeGuests,
                    userMessageText = sanitizedText
                )
                val allParticipants = listOf(currentBot) + activeGuests

                var runningMsgs = currentMsgs
                var primaryAiMsg: MessageEntity? = null
                var primaryReplyResult: AiReplyResult? = null

                turnPlan.speakers.forEachIndexed { speakerIdx, speakerBot ->
                    val isGuestTurn = speakerBot.id != currentBot.id
                    val others = allParticipants.filter { it.id != speakerBot.id }
                    val isolationDirective = if (allParticipants.size > 1) {
                        MultiBotSceneCoordinator.buildMultiBotIsolationDirective(
                            speakingBot = speakerBot,
                            otherParticipants = others,
                            isGuestTurn = isGuestTurn
                        )
                    } else ""

                    val (aiMsg, replyResult) = executeStreamingReplyAndPersist(
                        bot = speakerBot,
                        messagesForPrompt = runningMsgs,
                        timestampHint = now + 10L + (speakerIdx * 25L),
                        storageBotId = botId,
                        speakerBotId = if (isGuestTurn) speakerBot.id else "",
                        speakerName = if (isGuestTurn) speakerBot.aiName.ifBlank { speakerBot.universeName } else "",
                        extraSystemDirective = isolationDirective
                    )
                    savedAnyAssistant = true
                    runningMsgs = runningMsgs + aiMsg
                    if (!isGuestTurn) {
                        primaryAiMsg = aiMsg
                        primaryReplyResult = replyResult
                    }
                }

                val freshBot = repository.getBot(botId) ?: currentBot
                repository.saveBot(freshBot.copy(updatedAt = System.currentTimeMillis()))
                primaryReplyResult?.unlockedMilestone?.let { _milestoneEvents.tryEmit(it) }

                val finalMsgs = runningMsgs
                if (primaryReplyResult?.memoryCommitSummary?.hasAnyChange == true) {
                    _memoryCommitEvents.tryEmit(
                        BotMemoryCommitEvent(
                            botId = botId,
                            summary = primaryReplyResult!!.memoryCommitSummary,
                            defaultPov = freshBot.aiName
                        )
                    )
                    _botDataRefreshEvents.tryEmit(botId)
                }
                val mainReplyMsg = primaryAiMsg ?: finalMsgs.lastOrNull { it.role == "assistant" }
                if (mainReplyMsg != null) {
                    schedulePostTurnMemoryExtraction(freshBot, finalMsgs, sanitizedText, mainReplyMsg.text, sourceMessageId = mainReplyMsg.id)
                    maybeAutoGenerateSceneImage(
                        bot = freshBot,
                        messages = finalMsgs,
                        previousAtmosphere = previousAtmosphere,
                        previousSceneTime = previousSceneTime,
                        targetMessage = mainReplyMsg
                    )
                }
                if (shouldRunSummarization(botId, finalMsgs.size)) {
                    repository.updateMemorySummaries(freshBot, finalMsgs)
                    markSummarizationDone(botId, finalMsgs.size)
                }

                if (DynamicDifficultyCalibrator.shouldRun(finalMsgs.size)) {
                    val calib = DynamicDifficultyCalibrator.calibrate(freshBot, finalMsgs)
                    DynamicDifficultyCalibrator.recordLastCalibrationReason(botId, calib.reason)
                    if (kotlin.math.abs(calib.delta) > 0.001f) {
                        val updatedBot = repository.getBot(botId)
                        if (updatedBot != null) {
                            repository.saveBot(updatedBot.copy(baseAffectionDifficulty = calib.newDifficulty.toDouble()))
                        }
                    }
                }
            } catch (_: CancellationException) {
                // User explicitly stopped generation
            } catch (e: Exception) {
                if (!savedAnyAssistant && savedUserMsg != null) {
                    try {
                        repository.saveMessage(savedUserMsg!!.copy(status = "failed"))
                    } catch (_: Exception) {}
                }
                setBotError(botId, ApiErrorFormatter.formatException(e))
            }
        }
    }

    fun retryMessage(botId: String, msgId: String, botNameHint: String = "") {
        launchBotGeneration(botId = botId, initialBotNameHint = botNameHint) {
            var retryingUserMsg: MessageEntity? = null
            var savedAssistant = false
            try {
                cancelPostTurnExtraction(botId)
                val allExisting = repository.getMessageListForBot(botId)
                val target = allExisting.firstOrNull { it.id == msgId }
                if (target != null && target.role == "user") {
                    // Failed user message: preserve the user's RP text and reset status to "success"
                    retryingUserMsg = target.copy(status = "success")
                    repository.saveMessage(retryingUserMsg!!)
                } else {
                    repository.deleteMessage(msgId)
                }
                _botDataRefreshEvents.tryEmit(botId)

                val currentBot = repository.getBot(botId) ?: return@launchBotGeneration
                updateBotState(botId) { it.copy(botName = resolveDisplayName(currentBot)) }
                syncForegroundService()
                val currentMsgs = repository.getMessageListForBot(botId)
                val now = System.currentTimeMillis()
                val (aiMsg, replyResult) = executeStreamingReplyAndPersist(
                    bot = currentBot,
                    messagesForPrompt = currentMsgs,
                    timestampHint = now
                )
                savedAssistant = true
                val freshBot = repository.getBot(botId) ?: currentBot
                repository.saveBot(freshBot.copy(updatedAt = System.currentTimeMillis()))
                replyResult.unlockedMilestone?.let { _milestoneEvents.tryEmit(it) }

                val finalMsgs = currentMsgs + aiMsg
                if (replyResult.memoryCommitSummary.hasAnyChange) {
                    _memoryCommitEvents.tryEmit(
                        BotMemoryCommitEvent(
                            botId = botId,
                            summary = replyResult.memoryCommitSummary,
                            defaultPov = freshBot.aiName
                        )
                    )
                    _botDataRefreshEvents.tryEmit(botId)
                }
                val lastUserText = currentMsgs.lastOrNull { it.role == "user" }?.text.orEmpty()
                if (lastUserText.isNotBlank()) {
                    schedulePostTurnMemoryExtraction(freshBot, finalMsgs, lastUserText, aiMsg.text, sourceMessageId = aiMsg.id)
                }
                if (shouldRunSummarization(botId, finalMsgs.size)) {
                    repository.updateMemorySummaries(freshBot, finalMsgs)
                    markSummarizationDone(botId, finalMsgs.size)
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                if (!savedAssistant && retryingUserMsg != null) {
                    try {
                        repository.saveMessage(retryingUserMsg!!.copy(status = "failed"))
                    } catch (_: Exception) {}
                }
                setBotError(botId, ApiErrorFormatter.formatException(e))
            }
        }
    }

    /**
     * Bölüm 2: Yarım kalmış bir AI mesajını yeni ayrı balon açmadan, doğrudan aynı balonun sonundan
     * dikişsiz olarak tamamlar ve `MessageEntity` ile sürüm geçmişini tutarlı biçimde günceller.
     */
    fun completeTruncatedMessage(botId: String, msgId: String, botNameHint: String = "") {
        launchBotGeneration(botId = botId, initialBotNameHint = botNameHint) {
            val currentBot = repository.getBot(botId) ?: return@launchBotGeneration
            updateBotState(botId) { it.copy(botName = resolveDisplayName(currentBot)) }
            syncForegroundService()
            try {
                val allMsgs = repository.getMessageListForBot(botId)
                val targetIdx = allMsgs.indexOfFirst { it.id == msgId && it.role == "assistant" }
                if (targetIdx < 0) return@launchBotGeneration
                val targetMsg = allMsgs[targetIdx]
                val existingPrefix = ResponseSanitizer.sanitizeForDisplay(targetMsg.text).trim()
                if (existingPrefix.isBlank()) return@launchBotGeneration

                val priorMsgs = allMsgs.subList(0, targetIdx)
                val tailSnippet = existingPrefix.takeLast(700)
                val continuationPrompt = MessageEntity(
                    id = "manual_complete_${System.currentTimeMillis()}",
                    botId = botId,
                    role = "user",
                    text = "[KESİNTİSİZ DEVAM KOMUTU]: Önceki yanıtın tam şu kelimede yarıda kesildi:\n\"\"\"$tailSnippet\"\"\"\n" +
                        "Önceki cümleleri ASLA tekrar etme; kaldığın kelimeden/noktadan itibaren aynı tonla dikişsiz devam edip sahneyi doğal bir cümle sonuyla tamamla ve yalnızca en sona [[STATE_JSON {...}]] ekle.",
                    timestamp = System.currentTimeMillis()
                )
                val promptMsgs = priorMsgs + targetMsg.copy(text = existingPrefix) + continuationPrompt

                updateBotState(botId) { prev ->
                    prev.copy(
                        streamingMsgId = msgId,
                        streamingText = existingPrefix,
                        isStreamingThinking = false
                    )
                }

                val replyResult = repository.generateAiReplyStream(
                    bot = currentBot,
                    messages = promptMsgs,
                    skipDynamicDifficultyUpdate = true,
                    onFirstToken = {},
                    onResetVisibleStream = {
                        updateBotState(botId) { prev ->
                            if (prev.streamingMsgId == msgId) prev.copy(streamingText = existingPrefix) else prev
                        }
                    },
                    onVisibleDelta = { visibleSuffix, isThinking ->
                        val liveJoined = if (visibleSuffix.isNotBlank()) {
                            ProviderFallbackManager.joinSeamlessContinuation(existingPrefix, visibleSuffix)
                        } else existingPrefix
                        updateBotState(botId) { prev ->
                            if (prev.streamingMsgId == msgId) {
                                prev.copy(streamingText = liveJoined, isStreamingThinking = isThinking)
                            } else prev
                        }
                    }
                )

                val cleanSuffix = ResponseSanitizer.sanitizeForDisplay(replyResult.replyText).trim()
                if (cleanSuffix.isBlank()) {
                    throw IllegalStateException("Devam metni üretilemedi, lütfen tekrar deneyin.")
                }
                val finalJoined = ProviderFallbackManager.joinSeamlessContinuation(existingPrefix, cleanSuffix)
                updateBotState(botId) { prev ->
                    if (prev.streamingMsgId == msgId) prev.copy(streamingText = finalJoined, isStreamingThinking = false) else prev
                }

                val updatedMsg = targetMsg.copy(
                    text = finalJoined,
                    status = "success",
                    provider = replyResult.usedProvider.ifBlank { targetMsg.provider }
                )
                repository.saveMessage(updatedMsg)

                val stillIncomplete = ProviderFallbackManager.isMessageIncomplete(
                    visibleText = finalJoined,
                    finishReason = replyResult.finishReason,
                    streamInterrupted = false
                )
                _incompleteMessageIds.update { set ->
                    if (stillIncomplete) set + msgId else set - msgId
                }
                clearStreamingForBot(botId)
                _botDataRefreshEvents.tryEmit(botId)
            } catch (_: CancellationException) {
                clearStreamingForBot(botId)
            } catch (e: Exception) {
                clearStreamingForBot(botId)
                setBotError(botId, ApiErrorFormatter.formatException(e))
            }
        }
    }

    /**
     * Aktif birincil sağlayıcıya kısa soğuma (25 sn) koyup sıradaki sağlıklı yedek sağlayıcıyla
     * son başarısız turu tek dokunuşla yeniden dener.
     */
    fun retryWithBackupProvider(botId: String, botNameHint: String = "") {
        appScope.launch {
            try {
                val settings = repository.getOrCreateSettings()
                val primary = settings.selectedProvider.lowercase(java.util.Locale.ROOT).trim()
                if (primary.isNotBlank()) {
                    ProviderHealthTracker.recordFailure(
                        providerKey = primary,
                        failureType = ProviderFailureType.RATE_LIMIT,
                        errorMessage = "Kullanıcı yedek sağlayıcıya geçti",
                        retryAfterSeconds = 25L
                    )
                }
                val msgs = repository.getMessageListForBot(botId)
                val failedUser = msgs.lastOrNull { it.role == "user" && it.status == "failed" }
                if (failedUser != null) {
                    retryMessage(botId, failedUser.id, botNameHint)
                } else {
                    regenerateLastResponse(botId, botNameHint)
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                setBotError(botId, ApiErrorFormatter.formatException(e))
            }
        }
    }

    fun regenerateLastResponse(botId: String, botNameHint: String = "") {
        launchBotGeneration(botId = botId, initialBotNameHint = botNameHint) {
            var rolledBackTargetMsgId: String? = null
            var previousActiveVersionIndex = 0
            try {
                cancelPostTurnExtraction(botId)

                val msgs = repository.getMessageListForBot(botId)
                if (msgs.isEmpty()) return@launchBotGeneration

                val lastIsUser = msgs.lastOrNull()?.role == "user"
                val (remainingMsgs, targetMsg) = if (lastIsUser) {
                    Pair(msgs, null)
                } else {
                    val lastAssistantIndex = msgs.indexOfLast { it.role == "assistant" }
                    if (lastAssistantIndex == -1) Pair(msgs, null)
                    else Pair(msgs.subList(0, lastAssistantIndex), msgs[lastAssistantIndex])
                }

                if (targetMsg != null) {
                    previousActiveVersionIndex = targetMsg.activeVersionIndex.coerceAtLeast(0)
                    repository.ensureInitialMessageVersion(botId, targetMsg)
                    repository.rollbackMessageTurnData(
                        botId = botId,
                        targetMessageId = targetMsg.id,
                        deleteTargetMessage = false,
                        preservePreTurnSnapshot = true
                    )
                    rolledBackTargetMsgId = targetMsg.id
                    _botDataRefreshEvents.tryEmit(botId)
                }

                val botToUse = repository.getBot(botId) ?: return@launchBotGeneration
                updateBotState(botId) { it.copy(botName = resolveDisplayName(botToUse)) }
                syncForegroundService()
                repository.incrementRegenerateCount(botId)
                val (aiMsg, replyResult) = executeStreamingReplyAndPersist(
                    bot = botToUse,
                    messagesForPrompt = remainingMsgs,
                    timestampHint = targetMsg?.timestamp ?: System.currentTimeMillis(),
                    reuseMessageId = targetMsg?.id,
                    saveAsNewVersion = targetMsg != null,
                    skipDynamicDifficultyUpdate = true,
                    preserveExistingTimestamp = targetMsg?.timestamp
                )
                rolledBackTargetMsgId = null
                replyResult.unlockedMilestone?.let { _milestoneEvents.tryEmit(it) }
                val freshBot = repository.getBot(botId) ?: botToUse
                val finalMsgs = remainingMsgs + aiMsg
                if (replyResult.memoryCommitSummary.hasAnyChange) {
                    _memoryCommitEvents.tryEmit(
                        BotMemoryCommitEvent(
                            botId = botId,
                            summary = replyResult.memoryCommitSummary,
                            defaultPov = freshBot.aiName
                        )
                    )
                    _botDataRefreshEvents.tryEmit(botId)
                }
                val lastUserText = remainingMsgs.lastOrNull { it.role == "user" }?.text.orEmpty()
                if (lastUserText.isNotBlank()) {
                    schedulePostTurnMemoryExtraction(freshBot, finalMsgs, lastUserText, aiMsg.text, sourceMessageId = aiMsg.id)
                }
            } catch (_: CancellationException) {
                val restoreId = rolledBackTargetMsgId
                if (restoreId != null) {
                    withContext(NonCancellable) {
                        try {
                            repository.switchLatestAssistantVersionAtomic(
                                botId = botId,
                                messageId = restoreId,
                                targetVersionIndex = previousActiveVersionIndex
                            )
                            _botDataRefreshEvents.tryEmit(botId)
                        } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                val restoreId = rolledBackTargetMsgId
                if (restoreId != null) {
                    withContext(NonCancellable) {
                        try {
                            repository.switchLatestAssistantVersionAtomic(
                                botId = botId,
                                messageId = restoreId,
                                targetVersionIndex = previousActiveVersionIndex
                            )
                            _botDataRefreshEvents.tryEmit(botId)
                        } catch (_: Exception) {}
                    }
                }
                setBotError(botId, ApiErrorFormatter.formatException(e))
            }
        }
    }

    fun triggerCrossTalkTurn(botId: String, botNameHint: String = "") {
        if (!AppFeatureFlags.isMultiBotSceneEnabled) return
        launchBotGeneration(botId = botId, initialBotNameHint = botNameHint) {
            try {
                val hostBot = repository.getBot(botId) ?: return@launchBotGeneration
                updateBotState(botId) { it.copy(botName = resolveDisplayName(hostBot)) }
                syncForegroundService()
                val guests = MultiBotSceneCoordinator
                    .parseGuestBotIds(hostBot.activeGuestBotIdsJson)
                    .mapNotNull { gid -> repository.getBot(gid) }
                if (guests.isEmpty()) return@launchBotGeneration

                var runningMsgs = repository.getMessageListForBot(botId)
                val lastSpeakerId = runningMsgs.lastOrNull { it.role == "assistant" }
                    ?.speakerBotId?.ifBlank { hostBot.id } ?: hostBot.id

                val speakers = MultiBotSceneCoordinator.planCrossTalkSpeakers(
                    hostBot = hostBot,
                    guestBots = guests,
                    lastSpeakerBotId = lastSpeakerId
                )
                val allParticipants = listOf(hostBot) + guests
                val baseTs = System.currentTimeMillis()

                speakers.forEachIndexed { idx, speakerBot ->
                    val isGuestTurn = speakerBot.id != hostBot.id
                    val others = allParticipants.filter { it.id != speakerBot.id }
                    val isolationDirective = MultiBotSceneCoordinator.buildMultiBotIsolationDirective(
                        speakingBot = speakerBot,
                        otherParticipants = others,
                        isGuestTurn = isGuestTurn
                    ) + "\n[SAHNE AKIŞI]: Kullanıcı sessizce izliyor; sahnedeki diğer karakterin son sözlerine veya hareketine doğal şekilde karşılık ver."

                    val (aiMsg, _) = executeStreamingReplyAndPersist(
                        bot = speakerBot,
                        messagesForPrompt = runningMsgs,
                        timestampHint = baseTs + (idx * 30L),
                        storageBotId = botId,
                        speakerBotId = if (isGuestTurn) speakerBot.id else "",
                        speakerName = if (isGuestTurn) speakerBot.aiName.ifBlank { speakerBot.universeName } else "",
                        extraSystemDirective = isolationDirective,
                        skipDynamicDifficultyUpdate = true
                    )
                    runningMsgs = runningMsgs + aiMsg
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                setBotError(botId, ApiErrorFormatter.formatException(e))
            }
        }
    }

    fun editMessage(botId: String, msgId: String, newText: String, botNameHint: String = "") {
        val trimmedNewText = newText.trim()
        if (trimmedNewText.isBlank()) return

        launchBotGeneration(botId = botId, initialBotNameHint = botNameHint) {
            try {
                cancelPostTurnExtraction(botId)
                val msgs = repository.getMessageListForBot(botId)
                val idx = msgs.indexOfFirst { it.id == msgId }
                if (idx == -1) return@launchBotGeneration

                val isUserMsg = msgs[idx].role == "user"
                val editedMsg = msgs[idx].copy(text = trimmedNewText)

                if (isUserMsg) {
                    for (i in msgs.lastIndex downTo (idx + 1)) {
                        repository.rollbackMessageTurnData(
                            botId = botId,
                            targetMessageId = msgs[i].id,
                            deleteTargetMessage = true
                        )
                    }
                    repository.rollbackMessageTurnData(
                        botId = botId,
                        targetMessageId = msgs[idx].id,
                        deleteTargetMessage = false
                    )
                    repository.saveMessage(editedMsg)
                    _botDataRefreshEvents.tryEmit(botId)

                    val botToUse = repository.getBot(botId) ?: return@launchBotGeneration
                    updateBotState(botId) { it.copy(botName = resolveDisplayName(botToUse)) }
                    syncForegroundService()
                    val truncatedList = msgs.subList(0, idx) + editedMsg
                    val (aiMsg, replyResult) = executeStreamingReplyAndPersist(
                        bot = botToUse,
                        messagesForPrompt = truncatedList,
                        timestampHint = editedMsg.timestamp + 10L
                    )
                    replyResult.unlockedMilestone?.let { _milestoneEvents.tryEmit(it) }
                    val freshBot = repository.getBot(botId) ?: botToUse
                    val finalMsgs = truncatedList + aiMsg
                    if (replyResult.memoryCommitSummary.hasAnyChange) {
                        _memoryCommitEvents.tryEmit(
                            BotMemoryCommitEvent(
                                botId = botId,
                                summary = replyResult.memoryCommitSummary,
                                defaultPov = freshBot.aiName
                            )
                        )
                        _botDataRefreshEvents.tryEmit(botId)
                    }
                    schedulePostTurnMemoryExtraction(freshBot, finalMsgs, trimmedNewText, aiMsg.text, sourceMessageId = aiMsg.id)
                } else {
                    repository.rollbackMessageTurnData(
                        botId = botId,
                        targetMessageId = msgId,
                        deleteTargetMessage = false
                    )
                    repository.saveMessage(editedMsg)
                    _botDataRefreshEvents.tryEmit(botId)
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                setBotError(botId, ApiErrorFormatter.formatException(e))
            }
        }
    }

    fun retryWithSoftenedPrompt(botId: String, botNameHint: String = "") {
        launchBotGeneration(botId = botId, initialBotNameHint = botNameHint) {
            val currentBot = repository.getBot(botId) ?: return@launchBotGeneration
            updateBotState(botId) { it.copy(botName = resolveDisplayName(currentBot)) }
            syncForegroundService()
            try {
                val msgs = repository.getMessageListForBot(botId)
                if (msgs.isEmpty()) return@launchBotGeneration

                if (msgs.last().role == "assistant" && msgs.last().status == "failed") {
                    repository.deleteMessage(msgs.last().id)
                }

                val currentMsgs = repository.getMessageListForBot(botId)
                if (currentMsgs.isEmpty()) return@launchBotGeneration

                val promptMsgs = if (currentMsgs.last().role == "user") {
                    currentMsgs
                } else {
                    // Failed during a scene continuation or non-user turn: retry as a softened continuation
                    currentMsgs + MessageEntity(
                        id = "retry_continue_prompt_${System.currentTimeMillis()}",
                        botId = botId,
                        role = "user",
                        text = "[SAHNEYİ DEVAM ETTİR]: Mevcut sahneyi doğal ve edebi bir dille doğrudan devam ettir.",
                        timestamp = System.currentTimeMillis()
                    )
                }

                val now = System.currentTimeMillis()
                val (aiMsg, replyResult) = executeStreamingReplyAndPersist(
                    bot = currentBot,
                    messagesForPrompt = promptMsgs,
                    literaryFramingMode = true,
                    timestampHint = now
                )
                val freshBot = repository.getBot(botId) ?: currentBot
                repository.saveBot(freshBot.copy(updatedAt = System.currentTimeMillis()))
                replyResult.unlockedMilestone?.let { _milestoneEvents.tryEmit(it) }
                val lastUserText = currentMsgs.lastOrNull { it.role == "user" }?.text.orEmpty()
                if (lastUserText.isNotBlank()) {
                    schedulePostTurnMemoryExtraction(freshBot, currentMsgs + aiMsg, lastUserText, aiMsg.text, sourceMessageId = aiMsg.id)
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                setBotError(botId, ApiErrorFormatter.formatException(e))
            }
        }
    }

    fun continueStoryScene(botId: String, botNameHint: String = "") {
        launchBotGeneration(botId = botId, initialBotNameHint = botNameHint) {
            val currentBot = repository.getBot(botId) ?: return@launchBotGeneration
            updateBotState(botId) { it.copy(botName = resolveDisplayName(currentBot)) }
            syncForegroundService()
            try {
                val currentMsgs = repository.getMessageListForBot(botId)
                val continuationPromptMsg = MessageEntity(
                    id = "continue_scene_prompt_${System.currentTimeMillis()}",
                    botId = botId,
                    role = "user",
                    text = "[SAHNEYİ DEVAM ETTİR]: Kullanıcının yeni bir mesaj yazmasına gerek kalmadan, mevcut roman sahnesini karakterin yeni bir eylemi, iç sesi (*...*) ve diyaloğuyla (\"...\") 2 ila 4 paragraf halinde doğrudan devam ettir.",
                    timestamp = System.currentTimeMillis()
                )
                val now = System.currentTimeMillis()
                val (_, replyResult) = executeStreamingReplyAndPersist(
                    bot = currentBot,
                    messagesForPrompt = currentMsgs + continuationPromptMsg,
                    timestampHint = now
                )
                val freshBot = repository.getBot(botId) ?: currentBot
                repository.saveBot(freshBot.copy(updatedAt = System.currentTimeMillis()))
                replyResult.unlockedMilestone?.let { _milestoneEvents.tryEmit(it) }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                setBotError(botId, ApiErrorFormatter.formatException(e))
            }
        }
    }

    fun generateSceneImageForMessage(botId: String, messageId: String, redraw: Boolean = false) {
        if (!AppFeatureFlags.isSceneImageEnabled) return
        if (messageId in _generatingSceneImageIds.value) return

        appScope.launch {
            _generatingSceneImageIds.update { it + messageId }
            try {
                val bot = repository.getBot(botId) ?: return@launch
                val msg = repository.getMessageListForBot(botId).firstOrNull { it.id == messageId } ?: return@launch
                val settings = repository.getOrCreateSettings()
                val nonce = if (redraw) (System.currentTimeMillis() % 10_000L).toInt() else 0
                val result = SceneImageGenerator.generateAndCacheSceneImage(
                    context = appContext,
                    bot = bot,
                    messageId = messageId,
                    messageText = msg.text,
                    retryNonce = nonce,
                    utilityPromptCaller = { sysP, usrP ->
                        repository.callUtilityLlm(
                            settings = settings,
                            systemPrompt = sysP,
                            userMessage = usrP,
                            botId = botId,
                            maxTokens = 90,
                            timeoutMs = 3500L
                        )
                    }
                )
                if (result.success) {
                    repository.updateMessageSceneImage(
                        messageId = messageId,
                        sceneImagePath = result.filePath,
                        sceneImagePrompt = result.promptUsed
                    )
                } else if (result.errorMessage.isNotBlank()) {
                    setBotError(botId, result.errorMessage)
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                setBotError(botId, e.message ?: "Sahne görseli üretilemedi.")
            } finally {
                _generatingSceneImageIds.update { it - messageId }
            }
        }
    }

    private fun maybeAutoGenerateSceneImage(
        bot: BotEntity,
        messages: List<MessageEntity>,
        previousAtmosphere: String,
        previousSceneTime: String,
        targetMessage: MessageEntity
    ) {
        if (!AppFeatureFlags.isSceneImageEnabled) return
        val shouldTrigger = SceneImageGenerator.shouldAutoTriggerSceneImage(
            messages = messages,
            previousAtmosphere = previousAtmosphere,
            currentAtmosphere = bot.worldAtmosphere,
            previousSceneTime = previousSceneTime,
            currentSceneTime = bot.sceneTime,
            latestAssistantText = targetMessage.text
        )
        if (shouldTrigger) {
            generateSceneImageForMessage(bot.id, targetMessage.id, redraw = false)
        }
    }
}
