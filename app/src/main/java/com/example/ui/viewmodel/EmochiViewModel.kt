package com.example.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.local.AppDatabase
import com.example.data.local.BotEntity
import com.example.data.local.CastMemberEntity
import com.example.data.local.CharacterEmotionEntity
import com.example.data.local.MessageEntity
import com.example.data.local.UserSettingsEntity
import com.example.data.repository.BaselineEmotionEngine
import com.example.data.repository.EmochiRepository
import com.example.util.AppFeatureFlags
import com.example.util.DynamicDifficultyCalibrator
import com.example.work.RoutineNotificationWorker
import org.json.JSONObject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import java.util.UUID

sealed class UiState {
    object Loading : UiState()
    object Menu : UiState()
    object SetupWizard : UiState()
    data class Chat(val botId: String) : UiState()
}

data class OlderVersionPreviewState(
    val messageId: String,
    val versionIndex: Int,
    val versionCount: Int,
    val text: String,
    val provider: String
)

data class TokenContextMetrics(
    val systemTokens: Int = 0,
    val memoryTokens: Int = 0,
    val messagesTokens: Int = 0,
    val contextWindowTokens: Int = 128_000,
    val lastPromptTokens: Int = 0,
    val lastCandidateTokens: Int = 0,
    val ragRouteMode: com.example.data.repository.MemoryEngine.RagRouteMode =
        com.example.data.repository.MemoryEngine.RagRouteMode.HYBRID_FAST
) {
    val totalEstimatedTokens: Int
        get() = (systemTokens + memoryTokens + messagesTokens).coerceAtLeast(lastPromptTokens)

    val fillFraction: Float
        get() = if (contextWindowTokens <= 0) 0f
        else (totalEstimatedTokens.toFloat() / contextWindowTokens.toFloat()).coerceIn(0f, 1f)

    val fillPercent: Int
        get() = (fillFraction * 100f).toInt().coerceIn(0, 100)
}

class EmochiViewModel @JvmOverloads constructor(
    application: Application,
    val repository: EmochiRepository = com.example.EmochiApplication.getSharedRepository(application)
) : AndroidViewModel(application) {

    private val generationManager: com.example.data.managers.BackgroundChatGenerationManager =
        com.example.EmochiApplication.getSharedGenerationManager(application)

    val generatingBotIds: StateFlow<Set<String>> = generationManager.activeGeneratingBotIds

    fun setAppInForeground(inForeground: Boolean) {
        generationManager.setAppInForeground(inForeground)
    }

    private val _uiState = MutableStateFlow<UiState>(UiState.Menu)
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    init {
        // 1. Initialize Feature Flags, DraftStore & background routine notifications
        AppFeatureFlags.init(application)
        com.example.util.ChatDraftStore.init(application)
        if (AppFeatureFlags.isRoutineNotifEnabled) {
            RoutineNotificationWorker.schedule(application)
        }
        // 2. Single ordered bootstrap coroutine (settings, starter bots, orphaned empty-message cleanup)
        viewModelScope.launch {
            try {
                if (!generationManager.hasAnyActiveGeneration()) {
                    repository.deleteEmptyMessages()
                }
            } catch (_: Exception) {}
            try {
                repository.getOrCreateSettings()
                repository.initStarterBotsIfEmpty()
            } catch (_: Exception) {}
        }
        // 3. Bridge process-scoped background generation events into active UI state
        viewModelScope.launch {
            generationManager.milestoneEvents.collect { milestone ->
                _milestoneEvent.tryEmit(milestone)
            }
        }
        viewModelScope.launch {
            generationManager.memoryCommitEvents.collect { ev ->
                if (_activeBotId.value == ev.botId) {
                    emitMemoryCommitNotice(ev.summary, ev.defaultPov)
                    loadArchivedMemories(ev.botId)
                }
            }
        }
        viewModelScope.launch {
            generationManager.autoSpeakEvents.collect { ev ->
                if (_activeBotId.value == ev.botId) {
                    maybeAutoSpeakReply(ev.messageId, ev.text)
                }
            }
        }
        viewModelScope.launch {
            generationManager.botDataRefreshEvents.collect { botId ->
                if (_activeBotId.value == botId) {
                    loadArchivedMemories(botId)
                    loadEntityRelations(botId)
                    loadHiddenRagCount(botId)
                    loadEmotionalDefenseState(botId)
                }
            }
        }
    }

    val botList: StateFlow<List<BotEntity>> = repository.allBots
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = emptyList()
        )

    val lastMessagePreviewByBotId: StateFlow<Map<String, String>> = repository.lastMessagePreviewByBotId
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = emptyMap()
        )

    val userSettings: StateFlow<UserSettingsEntity?> = repository.userSettingsFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = null
        )

    val providerFallbackLog = repository.providerFallbackLog

    private val _isSelectingUtilityModel = MutableStateFlow<String?>(null)
    val isSelectingUtilityModel: StateFlow<String?> = _isSelectingUtilityModel.asStateFlow()

    private val _utilityModelSelectionMessage = MutableStateFlow<String?>(null)
    val utilityModelSelectionMessage: StateFlow<String?> = _utilityModelSelectionMessage.asStateFlow()

    // System #6: Double-tap idempotency guard for Aiden Stories & Templates creation
    private val templateCreationLock = java.util.concurrent.atomic.AtomicBoolean(false)
    private val _isCreatingFromTemplate = MutableStateFlow(false)
    val isCreatingFromTemplate: StateFlow<Boolean> = _isCreatingFromTemplate.asStateFlow()

    // ── Response Version Previews & Atomic Switching Lock ──
    private val _olderVersionPreviews = MutableStateFlow<Map<String, OlderVersionPreviewState>>(emptyMap())
    val olderVersionPreviews: StateFlow<Map<String, OlderVersionPreviewState>> = _olderVersionPreviews.asStateFlow()

    private val _isSwitchingVersion = MutableStateFlow(false)
    val isSwitchingVersion: StateFlow<Boolean> = _isSwitchingVersion.asStateFlow()
    private val versionSwitchMutex = kotlinx.coroutines.sync.Mutex()

    // ── Conversation Branching (Parallel Timelines) ──
    private val _branchFamily = MutableStateFlow<List<BotEntity>>(emptyList())
    val branchFamily: StateFlow<List<BotEntity>> = _branchFamily.asStateFlow()

    private val _branchMessageCounts = MutableStateFlow<Map<String, Int>>(emptyMap())
    val branchMessageCounts: StateFlow<Map<String, Int>> = _branchMessageCounts.asStateFlow()

    // ── Scene Image Generation Status (process-scoped so images survive app exit) ──
    val generatingSceneImageIds: StateFlow<Set<String>> = generationManager.generatingSceneImageIds

    // ── Multi-Bot Scene Guests ──
    private val _activeGuestBots = MutableStateFlow<List<BotEntity>>(emptyList())
    val activeGuestBots: StateFlow<List<BotEntity>> = _activeGuestBots.asStateFlow()

    fun clearUtilityModelSelectionMessage() {
        _utilityModelSelectionMessage.value = null
    }

    fun selectUtilityModelWithAi(
        providerKey: String,
        apiKeyOverride: String? = null,
        baseUrlOverride: String? = null,
        silent: Boolean = false
    ) {
        viewModelScope.launch {
            if (!silent) {
                _isSelectingUtilityModel.value = providerKey
                _utilityModelSelectionMessage.value = null
            }
            try {
                val res = repository.selectUtilityModelWithAi(
                    providerKey = providerKey,
                    apiKeyOverride = apiKeyOverride
                )
                if (!silent) {
                    val info = res.reasoning.ifBlank { if (res.source == "ai") "AI seçti" else "Otomatik" }
                    _utilityModelSelectionMessage.value = if (res.selectedModel.isNotBlank()) {
                        "✦ ${res.selectedModel} ($info)"
                    } else {
                        info
                    }
                }
            } catch (e: Exception) {
                if (!silent) {
                    _utilityModelSelectionMessage.value = "Destek modeli seçilemedi: ${e.message}"
                }
            } finally {
                if (!silent && _isSelectingUtilityModel.value == providerKey) {
                    _isSelectingUtilityModel.value = null
                }
            }
        }
    }

    suspend fun testLlm7Connection(): EmochiRepository.ProviderTestResult {
        val res = repository.testLlm7Connection()
        if (res.isSuccess) {
            com.example.data.managers.ProviderHealthTracker.resetHealth("llm7")
            if (AppFeatureFlags.getAiUtilityModel("llm7").isBlank()) {
                selectUtilityModelWithAi("llm7", silent = true)
            }
        }
        return res
    }

    suspend fun testPollinationsConnection(modelName: String = "openai"): EmochiRepository.ProviderTestResult {
        val res = repository.testPollinationsConnection(modelName)
        if (res.isSuccess) {
            com.example.data.managers.ProviderHealthTracker.resetHealth("pollinations")
            if (AppFeatureFlags.getAiUtilityModel("pollinations").isBlank()) {
                selectUtilityModelWithAi("pollinations", silent = true)
            }
        }
        return res
    }

    suspend fun fetchNvidiaModels(apiKey: String): List<String> {
        return repository.fetchNvidiaModels(apiKey)
    }

    suspend fun simulateNvidiaRateLimitTest(apiKey: String, modelName: String = ""): EmochiRepository.ProviderTestResult {
        return repository.simulateNvidiaRateLimitTest(apiKey, modelName)
    }

    private val _activeBotId = MutableStateFlow<String?>(null)
    val activeBotId: StateFlow<String?> = _activeBotId.asStateFlow()

    private val _immediateBotCache = MutableStateFlow<BotEntity?>(null)
    val immediateBotCache: StateFlow<BotEntity?> = _immediateBotCache.asStateFlow()

    private val _immediateOpeningMessageCache = MutableStateFlow<List<MessageEntity>>(emptyList())
    val immediateOpeningMessageCache: StateFlow<List<MessageEntity>> = _immediateOpeningMessageCache.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val activeBot: StateFlow<BotEntity?> = _activeBotId
        .flatMapLatest { id ->
            if (id == null) flowOf(null) else repository.getBotFlow(id)
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = null
        )

    @OptIn(ExperimentalCoroutinesApi::class)
    val activeMessages: StateFlow<List<MessageEntity>> = _activeBotId
        .flatMapLatest { id ->
            if (id == null) flowOf(emptyList()) else repository.getMessagesFlow(id)
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = emptyList()
        )

    @OptIn(ExperimentalCoroutinesApi::class)
    val activeCharacterEmotions: StateFlow<List<CharacterEmotionEntity>> = _activeBotId
        .flatMapLatest { id ->
            if (id == null) flowOf(emptyList()) else repository.getCharacterEmotionsFlow(id)
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = emptyList()
        )

    @OptIn(ExperimentalCoroutinesApi::class)
    val activeAffectionEvents: StateFlow<List<com.example.data.local.AffectionEventEntity>> = _activeBotId
        .flatMapLatest { id ->
            if (id == null) flowOf(emptyList()) else repository.getAffectionEventsFlow(id)
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = emptyList()
        )

    @OptIn(ExperimentalCoroutinesApi::class)
    val activeMilestones: StateFlow<List<com.example.data.local.MilestoneEntity>> = _activeBotId
        .flatMapLatest { id ->
            if (id == null) flowOf(emptyList()) else repository.getMilestonesFlow(id)
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = emptyList()
        )

    val customProviders: StateFlow<List<com.example.data.local.CustomProviderEntity>> = repository.getCustomProvidersFlow()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = emptyList()
        )

    // ── Faz 3: Dinamik Lorebook & Evren Ansiklopedisi ──
    val allLorebooks: StateFlow<List<com.example.data.local.LorebookEntity>> = repository.getAllLorebooksFlow()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = emptyList()
        )

    fun getLorebookEntriesFlow(lorebookId: String) = repository.getEntriesForLorebookFlow(lorebookId)

    fun getLinkedLorebookIdsFlow(botId: String) = repository.getLinkedLorebookIdsFlow(botId)

    fun upsertLorebook(lorebook: com.example.data.local.LorebookEntity) {
        viewModelScope.launch { repository.upsertLorebook(lorebook) }
    }

    fun deleteLorebook(lorebookId: String) {
        viewModelScope.launch { repository.deleteLorebook(lorebookId) }
    }

    fun upsertLorebookEntry(entry: com.example.data.local.LorebookEntryEntity) {
        viewModelScope.launch { repository.upsertLorebookEntry(entry) }
    }

    fun deleteLorebookEntry(entryId: String) {
        viewModelScope.launch { repository.deleteLorebookEntry(entryId) }
    }

    fun setLorebookLinkedToBot(botId: String, lorebookId: String, linked: Boolean) {
        viewModelScope.launch { repository.setLorebookLinkedToBot(botId, lorebookId, linked) }
    }

    suspend fun exportLorebookToJson(lorebookId: String): String? = repository.exportLorebookToJson(lorebookId)

    suspend fun importLorebookFromJson(rawJson: String, linkToBotId: String? = null) =
        repository.importLorebookFromJson(rawJson, linkToBotId)

    suspend fun installNevermoreStarterLorebook(linkToBotId: String? = null) =
        repository.installNevermoreStarterLorebook(linkToBotId)

    suspend fun backfillAidenPresetCharactersIfEmpty(botId: String): Boolean =
        repository.backfillAidenPresetCharactersIfEmpty(botId)

    suspend fun testCustomProviderConnection(
        baseUrl: String,
        apiKey: String,
        modelName: String,
        apiFormat: String
    ): EmochiRepository.ProviderTestResult {
        val cleanKey = com.example.util.ApiKeyFormatValidator.sanitizeKey(apiKey)
        val cleanUrl = com.example.util.CustomApiUrlNormalizer.normalizeBaseUrl(baseUrl).ifBlank { baseUrl.trim() }
        return repository.testCustomProviderConnection(cleanUrl, cleanKey, modelName, apiFormat)
    }

    suspend fun testOvhConnection(modelName: String = "Meta-Llama-3_3-70B-Instruct"): EmochiRepository.ProviderTestResult {
        val res = repository.testOvhConnection(modelName)
        if (res.isSuccess) {
            com.example.data.managers.ProviderHealthTracker.resetHealth("ovh")
            if (AppFeatureFlags.getAiUtilityModel("ovh").isBlank()) {
                selectUtilityModelWithAi("ovh", silent = true)
            }
        }
        return res
    }

    suspend fun fetchModelsForEndpoint(baseUrl: String, apiKey: String): List<String> {
        return repository.fetchModelsFromEndpoint(baseUrl, apiKey)
    }

    fun saveCustomProvider(
        label: String,
        baseUrl: String,
        apiKey: String,
        modelName: String,
        apiFormat: String,
        supportsFunctionCalling: Boolean,
        utilityModel: String = "",
        detectedSmallModels: String = "[]",
        onSaved: (Long) -> Unit = {}
    ) {
        viewModelScope.launch {
            val cleanKey = com.example.util.ApiKeyFormatValidator.sanitizeKey(apiKey)
            val encryptedKey = com.example.util.SecureApiKeyVault.encrypt(cleanKey)
            val cleanUtil = utilityModel.trim()
            val utilSource = when {
                cleanUtil.isNotBlank() -> "manual"
                detectedSmallModels.isNotBlank() && detectedSmallModels != "[]" -> "auto"
                else -> ""
            }
            val normalizedUrl = com.example.util.CustomApiUrlNormalizer.normalizeBaseUrl(baseUrl).ifBlank { baseUrl.trim() }
            val entity = com.example.data.local.CustomProviderEntity(
                label = label.ifBlank { modelName },
                baseUrl = normalizedUrl,
                apiKeyEncrypted = encryptedKey,
                modelName = modelName.trim(),
                apiFormat = apiFormat,
                supportsFunctionCalling = supportsFunctionCalling,
                utilityModel = cleanUtil,
                utilityModelSource = utilSource,
                detectedSmallModels = detectedSmallModels.ifBlank { "[]" }
            )
            val newId = repository.insertCustomProvider(entity)
            com.example.data.managers.ProviderHealthTracker.resetHealth("custom_$newId")
            if (cleanUtil.isNotBlank()) {
                // Persist user's explicit manual small model so UI badges & resolver NEVER overwrite it with auto!
                com.example.util.AppFeatureFlags.setAiUtilityModel("custom_$newId", cleanUtil, "manual")
            } else {
                selectUtilityModelWithAi("custom_$newId", silent = true)
            }
            onSaved(newId)
        }
    }

    fun updateCustomProviderModel(id: Long, newModelName: String) {
        viewModelScope.launch {
            val existing = repository.getCustomProviderById(id) ?: return@launch
            val updated = existing.copy(modelName = newModelName.trim())
            repository.updateCustomProvider(updated)
            com.example.data.managers.ProviderHealthTracker.resetHealth("custom_$id")
            val currentSettings = repository.getOrCreateSettings()
            if (currentSettings.selectedProvider == "custom_$id") {
                updateSettings(currentSettings.copy(selectedModel = newModelName.trim()))
            }
        }
    }

    fun updateCustomProviderFull(
        id: Long,
        label: String,
        baseUrl: String,
        apiKey: String?,
        modelName: String,
        apiFormat: String,
        supportsFunctionCalling: Boolean,
        utilityModel: String? = null,
        detectedSmallModels: String? = null
    ) {
        viewModelScope.launch {
            val existing = repository.getCustomProviderById(id) ?: return@launch
            val finalEncryptedKey = if (!apiKey.isNullOrBlank()) {
                val cleanKey = com.example.util.ApiKeyFormatValidator.sanitizeKey(apiKey)
                com.example.util.SecureApiKeyVault.encrypt(cleanKey)
            } else {
                existing.apiKeyEncrypted
            }
            val finalUtil = utilityModel?.trim() ?: existing.utilityModel
            val finalDetected = detectedSmallModels?.ifBlank { "[]" } ?: existing.detectedSmallModels
            val finalUtilSource = when {
                finalUtil.isNotBlank() -> "manual"
                finalDetected != "[]" -> "auto"
                else -> ""
            }
            val normalizedUrl = com.example.util.CustomApiUrlNormalizer.normalizeBaseUrl(baseUrl).ifBlank { baseUrl.trim() }
            val updated = existing.copy(
                label = label.ifBlank { modelName },
                baseUrl = normalizedUrl,
                apiKeyEncrypted = finalEncryptedKey,
                modelName = modelName.trim(),
                apiFormat = apiFormat,
                supportsFunctionCalling = supportsFunctionCalling,
                utilityModel = finalUtil,
                utilityModelSource = finalUtilSource,
                detectedSmallModels = finalDetected
            )
            repository.updateCustomProvider(updated)
            com.example.data.managers.ProviderHealthTracker.resetHealth("custom_$id")
            if (finalUtil.isNotBlank()) {
                // Always sync manual small model into AppFeatureFlags so old auto-selected model is replaced!
                com.example.util.AppFeatureFlags.setAiUtilityModel("custom_$id", finalUtil, "manual")
            } else {
                com.example.util.AppFeatureFlags.clearAiUtilityModel("custom_$id")
            }
            val currentSettings = repository.getOrCreateSettings()
            if (currentSettings.selectedProvider == "custom_$id") {
                updateSettings(currentSettings.copy(selectedModel = modelName.trim()))
            }
        }
    }

    fun deleteCustomProvider(id: Long) {
        viewModelScope.launch {
            repository.deleteCustomProvider(id)
            val currentSettings = repository.getOrCreateSettings()
            if (currentSettings.selectedProvider == "custom_$id") {
                updateSettings(currentSettings.copy(selectedProvider = "gemini"))
            }
        }
    }

    private val _localBusy = MutableStateFlow(false)
    private val _globalErrorMessage = MutableStateFlow<String?>(null)

    val isSending: StateFlow<Boolean> = combine(_activeBotId, generationManager.botStates, _localBusy) { botId, states, busy ->
        busy || (botId != null && states[botId]?.isSending == true)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val errorMessage: StateFlow<String?> = combine(_activeBotId, generationManager.botStates, _globalErrorMessage) { botId, states, globalErr ->
        (if (botId != null) states[botId]?.errorMessage else null) ?: globalErr
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // Sistem #23: Per-bot Gerçek Zamanlı SSE Streaming durumu (arka planda kesintisiz devam eder)
    val streamingMsgId: StateFlow<String?> = combine(_activeBotId, generationManager.botStates) { botId, states ->
        if (botId != null) states[botId]?.streamingMsgId else null
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val streamingText: StateFlow<String?> = combine(_activeBotId, generationManager.botStates) { botId, states ->
        if (botId != null) states[botId]?.streamingText else null
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val isStreamingThinking: StateFlow<Boolean> = combine(_activeBotId, generationManager.botStates) { botId, states ->
        if (botId != null) states[botId]?.isStreamingThinking == true else false
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // ── Live Token & Context Counter (per-bot isolated) ──
    val tokenContextMetrics: StateFlow<TokenContextMetrics> = combine(_activeBotId, generationManager.tokenContextMetricsByBotId) { botId, map ->
        (if (botId != null) map[botId] else null) ?: TokenContextMetrics()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, TokenContextMetrics())

    private fun setScopedError(message: String?) {
        val activeId = _activeBotId.value
        if (activeId != null) {
            generationManager.setBotError(activeId, message)
        } else {
            _globalErrorMessage.value = message
        }
    }

    // Sistem #20 (Bilgi Grafiği) & Sistem #22 (Hassas Tetikleyiciler & Açık Olgunlaşmalar) UI StateFlows
    private val _entityRelations = MutableStateFlow<List<com.example.data.local.EntityRelationEntity>>(emptyList())
    val entityRelations: StateFlow<List<com.example.data.local.EntityRelationEntity>> = _entityRelations.asStateFlow()

    private val _sensitiveTriggers = MutableStateFlow<List<com.example.data.local.SensitiveTriggerEntity>>(emptyList())
    val sensitiveTriggers: StateFlow<List<com.example.data.local.SensitiveTriggerEntity>> = _sensitiveTriggers.asStateFlow()

    private val _pendingReappraisals = MutableStateFlow<List<com.example.data.local.PendingReappraisalEntity>>(emptyList())
    val pendingReappraisals: StateFlow<List<com.example.data.local.PendingReappraisalEntity>> = _pendingReappraisals.asStateFlow()

    fun loadEntityRelations(botId: String) {
        viewModelScope.launch {
            _entityRelations.value = try {
                repository.getEntityRelationsForBot(botId)
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    fun deleteEntityRelation(botId: String, relationId: Long) {
        viewModelScope.launch {
            try {
                repository.deleteEntityRelation(relationId)
                _entityRelations.value = repository.getEntityRelationsForBot(botId)
            } catch (_: Exception) {}
        }
    }

    fun loadEmotionalDefenseState(botId: String) {
        viewModelScope.launch {
            _sensitiveTriggers.value = try {
                repository.getSensitiveTriggersForBot(botId)
            } catch (_: Exception) {
                emptyList()
            }
            _pendingReappraisals.value = try {
                repository.getActivePendingReappraisalsForBot(botId)
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    fun addSensitiveTrigger(botId: String, keyword: String, response: String = "", intensityMultiplier: Double = 2.0) {
        val trimmed = keyword.trim()
        if (trimmed.isBlank()) return
        viewModelScope.launch {
            try {
                repository.addSensitiveTrigger(botId, trimmed, response, intensityMultiplier)
                _sensitiveTriggers.value = repository.getSensitiveTriggersForBot(botId)
            } catch (_: Exception) {}
        }
    }

    fun deleteSensitiveTrigger(botId: String, triggerId: Long) {
        viewModelScope.launch {
            try {
                repository.deleteSensitiveTrigger(botId, triggerId)
                _sensitiveTriggers.value = repository.getSensitiveTriggersForBot(botId)
            } catch (_: Exception) {}
        }
    }

    /**
     * Sadece şu an açık olan botun aktif SSE yanıt üretimini durdurur;
     * arka planda çalışan diğer botların üretimini kesinlikle kesmez.
     */
    fun stopGeneration() {
        val botId = _activeBotId.value ?: return
        generationManager.stopGeneration(botId)
    }

    private fun refreshBranchFamily(botId: String) {
        viewModelScope.launch {
            try {
                val family = repository.getBranchFamily(botId)
                _branchFamily.value = family
                _branchMessageCounts.value = repository.getMessageCountsForBots(family.map { it.id })
            } catch (_: Exception) {}
        }
    }

    private fun refreshActiveGuestBots(botId: String) {
        viewModelScope.launch {
            try {
                val host = repository.getBot(botId)
                val guestIds = com.example.data.managers.MultiBotSceneCoordinator.parseGuestBotIds(host?.activeGuestBotIdsJson)
                val resolved = guestIds.mapNotNull { gid -> repository.getBot(gid) }
                _activeGuestBots.value = resolved
            } catch (_: Exception) {
                _activeGuestBots.value = emptyList()
            }
        }
    }

    private fun setActiveBotId(botId: String?) {
        if (_activeBotId.value != botId) {
            // Do NOT stop background generation on navigation/bot switch — let active replies finish cleanly!
            searchJob?.cancel()
            searchJob = null
            _olderVersionPreviews.value = emptyMap()
            _pendingCastMember.value = null
            pendingCastBannerShownAtMessageCount = -1
            _searchQuery.value = null
            _searchResults.value = emptyList()
            _starredMessages.value = emptyList()
            _memoryCommitNotice.value = null
        }
        _activeBotId.value = botId
        EmochiRepository.activeBotId = botId
        generationManager.setCurrentlyViewedBotId(botId)
        if (botId != null) {
            loadEntityRelations(botId)
            loadEmotionalDefenseState(botId)
            refreshBranchFamily(botId)
            refreshActiveGuestBots(botId)
            viewModelScope.launch {
                try {
                    repository.backfillAidenPresetCharactersIfEmpty(botId)
                } catch (_: Exception) {}
            }
        } else {
            _entityRelations.value = emptyList()
            _sensitiveTriggers.value = emptyList()
            _pendingReappraisals.value = emptyList()
            _branchFamily.value = emptyList()
            _branchMessageCounts.value = emptyMap()
            _activeGuestBots.value = emptyList()
        }
    }

    private val ttsManager = com.example.util.ChatTtsManager(application)
    val isSpeaking: StateFlow<Boolean> = ttsManager.isSpeaking
    val speakingMessageId: StateFlow<String?> = ttsManager.speakingMessageId
    val ttsPlaybackState: StateFlow<com.example.util.ChatTtsManager.TtsPlaybackState> = ttsManager.playbackState
    val availableTtsVoices: StateFlow<List<com.example.util.ChatTtsManager.TtsVoiceOption>> = ttsManager.availableVoices
    val isTurkishVoiceMissing: StateFlow<Boolean> = ttsManager.isTurkishVoiceMissing

    private fun currentBotEmotionState(): com.example.data.local.EmotionState? {
        val raw = (activeBot.value ?: _immediateBotCache.value)?.emotionState
        return if (!raw.isNullOrBlank()) {
            try { com.example.data.local.EmotionState.fromJson(raw) } catch (_: Exception) { null }
        } else null
    }

    private fun maybeAutoSpeakReply(messageId: String, fullText: String) {
        val settings = userSettings.value ?: return
        if (settings.enableTts && AppFeatureFlags.isTtsAutoReadRepliesEnabled) {
            speakMessage(messageId = messageId, text = fullText)
        }
    }

    fun speakMessage(
        messageId: String,
        text: String,
        speed: Float? = null,
        pitch: Float? = null,
        emotionState: com.example.data.local.EmotionState? = null
    ) {
        if (ttsManager.speakingMessageId.value == messageId) {
            if (ttsManager.playbackState.value.isPaused) {
                ttsManager.resume()
                return
            }
            if (ttsManager.isSpeaking.value) {
                ttsManager.stop()
                return
            }
        }
        val settings = userSettings.value
        val effSpeed = speed ?: settings?.ttsSpeed ?: 1.0f
        val effPitch = pitch ?: settings?.ttsPitch ?: 1.0f
        val voiceName = settings?.selectedVoiceName ?: ""
        val lang = settings?.appLanguage ?: "tr"
        ttsManager.speakMessage(
            messageId = messageId,
            rawText = text,
            speed = effSpeed,
            pitch = effPitch,
            voiceName = voiceName,
            languageTag = lang,
            readActions = AppFeatureFlags.isTtsReadActionsEnabled,
            emotionState = emotionState ?: currentBotEmotionState()
        )
    }

    fun speakText(text: String, speed: Float? = null, pitch: Float? = null) {
        speakMessage(messageId = "tts_legacy_global", text = text, speed = speed, pitch = pitch)
    }

    fun previewTtsVoice(
        voiceName: String,
        speed: Float,
        pitch: Float,
        languageTag: String = "tr",
        neuralVoiceId: String? = null
    ) {
        ttsManager.previewVoice(
            voiceName = voiceName,
            speed = speed,
            pitch = pitch,
            languageTag = languageTag,
            neuralVoiceId = neuralVoiceId
        )
    }

    fun refreshTtsVoices() {
        ttsManager.refreshVoices()
    }

    fun toggleTtsPauseResume() {
        ttsManager.togglePauseResume()
    }

    fun cycleTtsSpeechRate(): Float {
        return ttsManager.cycleSpeechRate()
    }

    fun stopSpeaking() {
        ttsManager.stop()
    }

    override fun onCleared() {
        super.onCleared()
        // Never kill BackgroundChatGenerationManager on Activity/ViewModel recreation or exit!
        EmochiRepository.activeBotId = null
        generationManager.setCurrentlyViewedBotId(null)
        ttsManager.shutdown()
    }

    fun openMenu() {
        stopSpeaking()
        _globalErrorMessage.value = null
        _memoryCommitNotice.value = null
        setActiveBotId(null)
        _immediateBotCache.value = null
        _immediateOpeningMessageCache.value = emptyList()
        _uiState.value = UiState.Menu
    }

    private val _pendingWizardImportUrl = MutableStateFlow<String?>(null)
    val pendingWizardImportUrl: StateFlow<String?> = _pendingWizardImportUrl.asStateFlow()

    fun startWizard() {
        stopSpeaking()
        _globalErrorMessage.value = null
        setActiveBotId(null)
        _uiState.value = UiState.SetupWizard
    }

    fun openWizardWithImportUrl(url: String) {
        val clean = url.trim()
        if (clean.isBlank()) return
        _pendingWizardImportUrl.value = clean
        startWizard()
    }

    fun consumePendingWizardImportUrl() {
        _pendingWizardImportUrl.value = null
    }

    suspend fun enrichImportedBotDraftWithAi(
        extracted: com.example.util.BotLinkImporter.ExtractedBotProfile
    ): com.example.util.BotLinkImporter.ImportedBotDraft? {
        val settings = userSettings.value ?: return null
        val sourceText = buildString {
            if (extracted.title.isNotBlank()) append("Başlık: ${extracted.title}\n")
            if (extracted.description.isNotBlank()) append("Açıklama: ${extracted.description}\n")
            if (extracted.personality.isNotBlank()) append("Kişilik: ${extracted.personality}\n")
            if (extracted.scenario.isNotBlank()) append("Senaryo: ${extracted.scenario}\n")
            if (extracted.greeting.isNotBlank()) append("Karşılama: ${extracted.greeting}\n")
        }.trim()
        if (sourceText.isBlank()) return null

        val systemPrompt = """
            Sen Asroda rol yapma karakter editörüsün. Verilen yabancı/ham web karakter bilgisini doğal, akıcı ve edebi TÜRKÇE bir karakter kartı taslağına dönüştür.
            SADECE geçerli bir JSON nesnesi döndür (kod bloğu veya ek açıklama ekleme):
            {"name":"Karakter Adı","personality":"Kişilik, konuşma tarzı ve geçmiş özeti (Türkçe)","scenario":"Başlangıç sahnesi ve ortam (Türkçe)","openingMessage":"Karakterin *aksiyon* ve \"diyalog\" içeren ilk açılış mesajı (Türkçe)"}
        """.trimIndent()

        val rawReply = try {
            repository.callUtilityLlm(
                settings = settings,
                systemPrompt = systemPrompt,
                userMessage = sourceText.take(2_800),
                botId = "link_import",
                maxTokens = 700,
                timeoutMs = 14_000L
            )
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Exception) {
            return null
        }

        val start = rawReply.indexOf('{')
        val end = rawReply.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            val obj = org.json.JSONObject(rawReply.substring(start, end + 1))
            val name = obj.optString("name", "").trim()
            if (name.isBlank()) return null
            com.example.util.BotLinkImporter.ImportedBotDraft(
                name = name.take(60),
                personality = obj.optString("personality", "").trim().take(2_500),
                scenario = obj.optString("scenario", "").trim().take(1_800),
                openingMessage = obj.optString("openingMessage", "").trim().take(1_500),
                avatarUrl = "",
                sourceUrl = extracted.sourceUrl,
                usedAiEnrichment = true,
                blockedOrProtected = extracted.blockedOrProtected
            )
        } catch (_: Exception) {
            null
        }
    }

    fun openBot(botId: String) {
        stopSpeaking()
        if (_activeBotId.value != botId) {
            _archivedMemories.value = emptyList()
            _hiddenRagCount.value = 0
            _hiddenRagFragments.value = emptyList()
            _memoryCommitNotice.value = null
        }
        _globalErrorMessage.value = null
        val cachedBot = botList.value.firstOrNull { it.id == botId } ?: _immediateBotCache.value?.takeIf { it.id == botId }
        if (cachedBot != null) {
            _immediateBotCache.value = cachedBot
        }
        setActiveBotId(botId)
        _uiState.value = UiState.Chat(botId)

        viewModelScope.launch {
            ensureOpeningMessage(botId)
        }
    }

    fun ensureOpeningMessageForActiveBot() {
        val botId = _activeBotId.value ?: return
        viewModelScope.launch {
            ensureOpeningMessage(botId)
        }
    }

    private val openingMutex = kotlinx.coroutines.sync.Mutex()

    suspend fun ensureOpeningMessage(botId: String) {
        openingMutex.withLock {
            var bot = repository.getBot(botId)
            var retryCount = 0
            while (bot == null && retryCount < 5) {
                kotlinx.coroutines.delay(100)
                bot = repository.getBot(botId)
                retryCount++
            }

            if (bot != null) {
                val existingMsgs = repository.getMessageListForBot(botId)
                val hasInjectedRefMsgs = existingMsgs.size == 3 && existingMsgs.all { it.id.contains("_ref_msg_") }
                if (existingMsgs.isEmpty() || hasInjectedRefMsgs) {
                    if (hasInjectedRefMsgs) {
                        repository.resetMessagesForBot(bot.id)
                    }
                    val openingMsg = MessageEntity(
                        id = UUID.randomUUID().toString(),
                        botId = bot.id,
                        role = "assistant",
                        text = repository.resolveOpeningText(bot),
                        timestamp = System.currentTimeMillis()
                    )
                    repository.saveMessage(openingMsg)
                }
            }
        }
    }

    fun clearError() {
        _globalErrorMessage.value = null
        _activeBotId.value?.let { generationManager.clearError(it) }
    }

    // ── Wizard baseline analysis state (Single unified, cancellable flow) ─────

    sealed class BaselineAnalysisUiState {
        object Idle : BaselineAnalysisUiState()
        object Loading : BaselineAnalysisUiState()
        data class Success(
            val result: BaselineEmotionEngine.BaselineAnalysisResult,
            val updatedBot: BotEntity,
            val isLowConfidence: Boolean,
            val resetUserEdits: Boolean = false
        ) : BaselineAnalysisUiState()
        data class Error(
            val message: String,
            val fallbackResult: BaselineEmotionEngine.BaselineAnalysisResult
        ) : BaselineAnalysisUiState()
    }

    private val _baselineAnalysisState = MutableStateFlow<BaselineAnalysisUiState>(BaselineAnalysisUiState.Idle)
    val baselineAnalysisState: StateFlow<BaselineAnalysisUiState> = _baselineAnalysisState.asStateFlow()

    private var _baselineAnalysisJob: kotlinx.coroutines.Job? = null

    fun analyzeBaseline(
        bot: BotEntity,
        forceReanalyze: Boolean = false,
        userEditedFields: Set<String> = emptySet()
    ) {
        _baselineAnalysisJob?.cancel()
        _baselineAnalysisState.value = BaselineAnalysisUiState.Loading
        _baselineAnalysisJob = viewModelScope.launch {
            try {
                val (updatedBot, result) = repository.runBaselineAnalysis(bot, forceReanalyze, userEditedFields)
                _baselineAnalysisState.value = BaselineAnalysisUiState.Success(
                    result = result,
                    updatedBot = updatedBot,
                    isLowConfidence = result.confidence < 60,
                    resetUserEdits = forceReanalyze
                )
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                val effectiveName = if (bot.mode == "universe" && bot.universeName.isNotBlank()) bot.universeName else bot.aiName
                val fallback = BaselineEmotionEngine.calculateDeterministicFallback(
                    botId = bot.id,
                    aiName = effectiveName,
                    personality = bot.aiPersonality,
                    scenario = bot.scenario,
                    userCharName = bot.userCharName,
                    userCharDesc = bot.userCharDesc
                )
                _baselineAnalysisState.value = BaselineAnalysisUiState.Error(
                    message = e.message ?: "Analiz başarısız. Otomatik tahmin uygulandı.",
                    fallbackResult = fallback
                )
            }
        }
    }

    fun cancelBaselineAnalysis() {
        _baselineAnalysisJob?.cancel()
        _baselineAnalysisJob = null
        if (_baselineAnalysisState.value is BaselineAnalysisUiState.Loading) {
            _baselineAnalysisState.value = BaselineAnalysisUiState.Idle
        }
    }

    fun resetBaselineAnalysisState() {
        _baselineAnalysisJob?.cancel()
        _baselineAnalysisJob = null
        _baselineAnalysisState.value = BaselineAnalysisUiState.Idle
    }

    private val wizardSubmitLock = java.util.concurrent.atomic.AtomicBoolean(false)

    private val _isCreatingBot = MutableStateFlow(false)
    val isCreatingBot: StateFlow<Boolean> = _isCreatingBot.asStateFlow()

    private val _wizardSubmitError = MutableStateFlow<String?>(null)
    val wizardSubmitError: StateFlow<String?> = _wizardSubmitError.asStateFlow()

    fun clearWizardSubmitError() {
        _wizardSubmitError.value = null
    }

    fun createBotFromWizard(
        bot: BotEntity,
        triggers: List<com.example.data.local.SensitiveTriggerEntity> = emptyList(),
        onComplete: () -> Unit = {},
        onFailure: (String) -> Unit = {}
    ) {
        // Sistem #3: Double-submit lock — concurrent clicks create strictly 1 bot
        if (!wizardSubmitLock.compareAndSet(false, true)) return
        _isCreatingBot.value = true
        _wizardSubmitError.value = null

        viewModelScope.launch {
            try {
                _localBusy.value = true
                val cleanTriggers = triggers
                    .filter { it.triggerTopic.isNotBlank() }
                    .map { it.copy(botId = bot.id) }

                // Single atomic Room transaction: Bot + Triggers + CastMembers + OpeningMessage
                repository.createBotAtomic(bot = bot, baselineTriggers = cleanTriggers)

                resetBaselineAnalysisState()
                setActiveBotId(bot.id)
                _uiState.value = UiState.Chat(bot.id)
                onComplete()
            } catch (e: Exception) {
                val msg = "Bot oluşturulamadı: ${e.message ?: "Veritabanı hatası"}"
                _wizardSubmitError.value = msg
                _globalErrorMessage.value = msg
                onFailure(msg)
            } finally {
                _localBusy.value = false
                _isCreatingBot.value = false
                wizardSubmitLock.set(false)
            }
        }
    }

    fun reanalyzeBotBaselineInSettings(
        bot: BotEntity,
        overwriteLiveEmotion: Boolean,
        onDone: (Result<BotEntity>) -> Unit
    ) {
        viewModelScope.launch {
            try {
                val (analyzedBot, result) = repository.runBaselineAnalysis(
                    bot = bot,
                    forceReanalyze = true,
                    userEditedFields = emptySet()
                )
                val finalBot = if (overwriteLiveEmotion) {
                    analyzedBot
                } else {
                    // Keep active live chat emotionState while updating baseline metadata & profile
                    analyzedBot.copy(
                        emotionState = bot.emotionState,
                        previousEmotionState = bot.previousEmotionState
                    )
                }
                repository.saveBot(finalBot)
                repository.persistBaselineTriggers(finalBot.id, result.sensitiveTriggers)
                onDone(Result.success(finalBot))
            } catch (e: Exception) {
                onDone(Result.failure(e))
            }
        }
    }

    private val _isRecalibratingTimeline = MutableStateFlow(false)
    val isRecalibratingTimeline: StateFlow<Boolean> = _isRecalibratingTimeline.asStateFlow()

    fun recalibrateTimelineFromAllMessages(
        botId: String,
        onDone: (Result<EmochiRepository.TimelineRecalibrationResult>) -> Unit = {}
    ) {
        if (_isRecalibratingTimeline.value) return
        viewModelScope.launch {
            _isRecalibratingTimeline.value = true
            try {
                val res = repository.recalibrateTimelineFromAllMessages(botId)
                if (res != null) {
                    onDone(Result.success(res))
                } else {
                    onDone(Result.failure(IllegalStateException("Bot bulunamadı")))
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                onDone(Result.failure(e))
            } finally {
                _isRecalibratingTimeline.value = false
            }
        }
    }

    private val _isRecalibratingCast = MutableStateFlow(false)
    val isRecalibratingCast: StateFlow<Boolean> = _isRecalibratingCast.asStateFlow()

    fun recalibrateCastFromAllMessages(
        botId: String,
        onDone: (Result<EmochiRepository.CastRecalibrationResult>) -> Unit = {}
    ) {
        if (_isRecalibratingCast.value) return
        viewModelScope.launch {
            _isRecalibratingCast.value = true
            try {
                val res = repository.recalibrateCastFromAllMessages(botId)
                if (res != null) {
                    if (_pendingCastMember.value?.botId == botId) {
                        _pendingCastMember.value = null
                    }
                    checkForPendingCastMembers(botId)
                    onDone(Result.success(res))
                } else {
                    onDone(Result.failure(IllegalStateException("Sohbet bulunamadı")))
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                onDone(Result.failure(e))
            } finally {
                _isRecalibratingCast.value = false
            }
        }
    }

    data class MemoryCommitNotice(
        val id: Long = System.currentTimeMillis(),
        val title: String,
        val subtitle: String,
        val isLivingMemory: Boolean
    )

    private val _memoryCommitNotice = MutableStateFlow<MemoryCommitNotice?>(null)
    val memoryCommitNotice: StateFlow<MemoryCommitNotice?> = _memoryCommitNotice.asStateFlow()

    val lastRagRouteMode: StateFlow<com.example.data.repository.MemoryEngine.RagRouteMode> =
        repository.lastRagRouteMode

    private val _archivedMemories = MutableStateFlow<List<com.example.data.local.ArchivedMemoryEntity>>(emptyList())
    val archivedMemories: StateFlow<List<com.example.data.local.ArchivedMemoryEntity>> = _archivedMemories.asStateFlow()

    private val _hiddenRagCount = MutableStateFlow(0)
    val hiddenRagCount: StateFlow<Int> = _hiddenRagCount.asStateFlow()

    private val _hiddenRagFragments = MutableStateFlow<List<com.example.data.local.MemoryFragmentEntity>>(emptyList())
    val hiddenRagFragments: StateFlow<List<com.example.data.local.MemoryFragmentEntity>> = _hiddenRagFragments.asStateFlow()

    private fun cancelPostTurnExtraction(botId: String) {
        generationManager.cancelPostTurnExtraction(botId)
    }

    fun loadHiddenRagCount(botId: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                _hiddenRagCount.value = repository.getHiddenRagFragmentCount(botId)
                _hiddenRagFragments.value = repository.getHiddenRagFragments(botId)
            } catch (_: Exception) {}
        }
    }

    fun promoteHiddenRagFragmentToVault(botId: String, fragment: com.example.data.local.MemoryFragmentEntity) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                repository.promoteHiddenRagFragmentToVault(botId, fragment)
                if (_activeBotId.value == botId) {
                    _hiddenRagCount.value = repository.getHiddenRagFragmentCount(botId)
                    _hiddenRagFragments.value = repository.getHiddenRagFragments(botId)
                }
            } catch (_: Exception) {}
        }
    }

    fun deleteHiddenRagFragment(botId: String, fragmentId: Long) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                repository.deleteHiddenRagFragment(botId, fragmentId)
                if (_activeBotId.value == botId) {
                    _hiddenRagCount.value = repository.getHiddenRagFragmentCount(botId)
                    _hiddenRagFragments.value = repository.getHiddenRagFragments(botId)
                }
            } catch (_: Exception) {}
        }
    }

    fun deleteArchivedMemoryRecord(botId: String, archiveId: Long) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                repository.deleteArchivedMemoryRecord(botId, archiveId)
                if (_activeBotId.value == botId) {
                    _archivedMemories.value = repository.getArchivedMemories(botId)
                }
            } catch (_: Exception) {}
        }
    }

    /**
     * One-tap smart maintenance for a bot:
     * - Archives any legacy English auto-saved memories & normalizes English emotion/key labels to Turkish
     * - Merges near-duplicate Living Memories
     * - Audits auto-added cast cards (removes places/extras, merges alias duplicates, translates English roles)
     */
    fun runSmartMemoryAndCastCleanup(botId: String, onDone: (String) -> Unit = {}) {
        viewModelScope.launch {
            val summary = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val memReport = try {
                    repository.consolidateAndCleanBotMemories(botId)
                } catch (_: Exception) {
                    EmochiRepository.MemoryConsolidationReport()
                }
                val castReport = try {
                    repository.managers.castMemberManager.auditAndCleanCastForBot(botId)
                } catch (_: Exception) {
                    com.example.data.managers.CastMemberManager.CastCleanupReport()
                }
                if (_activeBotId.value == botId) {
                    try {
                        _archivedMemories.value = repository.getArchivedMemories(botId)
                        _hiddenRagCount.value = repository.getHiddenRagFragmentCount(botId)
                    } catch (_: Exception) {}
                }
                val parts = mutableListOf<String>()
                val memCleaned = memReport.removedEnglishSpamCount + memReport.mergedDuplicateEventsCount
                if (memCleaned > 0) parts.add("$memCleaned tekrar/İngilizce anı temizlendi")
                if (memReport.normalizedLabelsCount > 0) parts.add("${memReport.normalizedLabelsCount} etiket Türkçeleştirildi")
                val castCleaned = castReport.removedFalsePositives + castReport.mergedDuplicates + castReport.normalizedTurkishRoles
                if (castCleaned > 0) parts.add("$castCleaned karakter kartı düzenlendi")
                if (parts.isEmpty()) "Bellek ve karakter kadrosu zaten tertemiz!" else parts.joinToString(" • ")
            }
            onDone(summary)
        }
    }

    fun dismissMemoryCommitNotice() {
        _memoryCommitNotice.value = null
    }

    private fun emitMemoryCommitNotice(
        summary: EmochiRepository.MemoryCommitSummary,
        defaultPov: String
    ) {
        if (!summary.hasAnyChange) return
        val crudParts = mutableListOf<String>()
        if (summary.savedFactsCount > 0) crudParts.add("+${summary.savedFactsCount} eklendi")
        if (summary.updatedFactsCount > 0) crudParts.add("${summary.updatedFactsCount} güncellendi")
        if (summary.deletedFactsCount > 0) crudParts.add("${summary.deletedFactsCount} arşivlendi")
        val crudText = crudParts.joinToString(" • ")

        val hasLiving = !summary.savedMemoryTitle.isNullOrBlank()
        val notice = when {
            hasLiving && crudText.isNotBlank() -> MemoryCommitNotice(
                title = "Yeni Anı & Neural Vault Güncellendi",
                subtitle = "${summary.savedMemoryPov ?: defaultPov}'ın gözünden • $crudText",
                isLivingMemory = true
            )
            hasLiving -> MemoryCommitNotice(
                title = "Yeni Anı: ${summary.savedMemoryTitle}",
                subtitle = "${summary.savedMemoryPov ?: defaultPov}'ın gözünden işlendi",
                isLivingMemory = true
            )
            else -> MemoryCommitNotice(
                title = "Neural Vault Güncellendi",
                subtitle = crudText.ifBlank { "Bellek kaydı güncellendi" },
                isLivingMemory = false
            )
        }
        viewModelScope.launch {
            _memoryCommitNotice.value = notice
            kotlinx.coroutines.delay(4500L)
            if (_memoryCommitNotice.value?.id == notice.id) {
                _memoryCommitNotice.value = null
            }
        }
    }

    private fun currentBotNameHint(botId: String): String {
        val bot = activeBot.value?.takeIf { it.id == botId }
            ?: _immediateBotCache.value?.takeIf { it.id == botId }
            ?: botList.value.firstOrNull { it.id == botId }
        return if (bot != null) {
            if (bot.mode == "universe" && bot.universeName.isNotBlank()) bot.universeName
            else bot.aiName.ifBlank { bot.universeName }
        } else ""
    }

    fun sendMessage(text: String) {
        val botId = _activeBotId.value ?: return
        val sanitizedText = repository.sanitizeUserInput(text)
        if (sanitizedText.isBlank() || generationManager.isBotSending(botId) || _isSwitchingVersion.value) return
        com.example.util.ChatDraftStore.clearDraft(getApplication(), botId, flushSync = true)
        generationManager.sendMessage(
            botId = botId,
            text = sanitizedText,
            botNameHint = currentBotNameHint(botId)
        )
    }

    val incompleteMessageIds: StateFlow<Set<String>> = generationManager.incompleteMessageIds

    fun retryMessage(msgId: String) {
        val botId = _activeBotId.value ?: return
        if (generationManager.isBotSending(botId) || _isSwitchingVersion.value) return
        generationManager.retryMessage(
            botId = botId,
            msgId = msgId,
            botNameHint = currentBotNameHint(botId)
        )
    }

    fun completeTruncatedMessage(msgId: String) {
        val botId = _activeBotId.value ?: return
        if (generationManager.isBotSending(botId) || _isSwitchingVersion.value) return
        generationManager.completeTruncatedMessage(
            botId = botId,
            msgId = msgId,
            botNameHint = currentBotNameHint(botId)
        )
    }

    fun retryWithBackupProvider() {
        val botId = _activeBotId.value ?: return
        if (generationManager.isBotSending(botId) || _isSwitchingVersion.value) return
        generationManager.retryWithBackupProvider(
            botId = botId,
            botNameHint = currentBotNameHint(botId)
        )
    }

    fun regenerateLastResponse() {
        val botId = _activeBotId.value ?: return
        if (generationManager.isBotSending(botId) || _isSwitchingVersion.value) return
        generationManager.regenerateLastResponse(
            botId = botId,
            botNameHint = currentBotNameHint(botId)
        )
    }

    /**
     * Switches between stored versions of an assistant message via explicit ‹ / › buttons
     * (NO horizontal swipe).
     * - For the latest assistant message: uses dedicated [versionSwitchMutex] + [_isSwitchingVersion]
     *   (never flashes [_isSending] shimmer or triggers scroll jumps), atomically rolls back previous
     *   active version side-effects, activates the selected version text, and restores its post-turn
     *   emotion/world/calendar/cast snapshot.
     * - For older messages (chat continued after): shows a non-destructive preview + Mor Cam action bar
     *   allowing the user to fork a parallel branch from that version or preview only.
     */
    fun switchMessageVersion(msgId: String, targetIndex: Int) {
        val botId = _activeBotId.value ?: return
        if (generationManager.isBotSending(botId) || _isSwitchingVersion.value || generationManager.getStreamingMessageId(botId) != null) return

        viewModelScope.launch {
            val msgs = repository.getMessageListForBot(botId)
            val msg = msgs.firstOrNull { it.id == msgId } ?: return@launch
            if (msg.versionCount <= 1) return@launch
            val safeTarget = targetIndex.coerceIn(0, (msg.versionCount - 1).coerceAtLeast(0))
            val isLatestAssistant = msgs.lastOrNull { it.role == "assistant" }?.id == msgId

            if (isLatestAssistant) {
                if (safeTarget == msg.activeVersionIndex) return@launch
                if (!versionSwitchMutex.tryLock()) return@launch
                _isSwitchingVersion.value = true
                try {
                    cancelPostTurnExtraction(botId)
                    val switched = repository.switchLatestAssistantVersionAtomic(
                        botId = botId,
                        messageId = msgId,
                        targetVersionIndex = safeTarget
                    )
                    if (switched != null) {
                        _olderVersionPreviews.value = _olderVersionPreviews.value - msgId
                        loadArchivedMemories(botId)
                        loadEntityRelations(botId)
                        loadHiddenRagCount(botId)
                        loadEmotionalDefenseState(botId)
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    setScopedError(e.message ?: "Yanıt sürümü değiştirilemedi.")
                } finally {
                    versionSwitchMutex.unlock()
                    _isSwitchingVersion.value = false
                }
            } else {
                // Older message: preview without mutating subsequent timeline
                if (safeTarget == msg.activeVersionIndex) {
                    _olderVersionPreviews.value = _olderVersionPreviews.value - msgId
                    return@launch
                }
                val version = repository.getMessageVersion(msgId, safeTarget) ?: return@launch
                _olderVersionPreviews.value = _olderVersionPreviews.value + (
                    msgId to OlderVersionPreviewState(
                        messageId = msgId,
                        versionIndex = version.versionIndex,
                        versionCount = msg.versionCount,
                        text = version.text,
                        provider = version.provider
                    )
                )
            }
        }
    }

    fun dismissOlderVersionPreview(msgId: String) {
        _olderVersionPreviews.value = _olderVersionPreviews.value - msgId
    }

    fun forkFromPreviewedVersion(msgId: String) {
        val preview = _olderVersionPreviews.value[msgId] ?: return
        _olderVersionPreviews.value = _olderVersionPreviews.value - msgId
        forkConversationAtMessage(
            targetMessageId = msgId,
            customBranchLabel = "Sürüm #${preview.versionIndex + 1} Dalı",
            overrideTargetAssistantVersionIndex = preview.versionIndex
        )
    }

    // ── AAA Conversation Branching ──

    fun forkConversationAtMessage(
        targetMessageId: String,
        customBranchLabel: String = "",
        overrideTargetAssistantVersionIndex: Int? = null,
        onBranchCreated: ((BotEntity) -> Unit)? = null
    ) {
        val botId = _activeBotId.value ?: return
        if (generationManager.isBotSending(botId) || _isSwitchingVersion.value) return
        viewModelScope.launch {
            try {
                cancelPostTurnExtraction(botId)
                val forked = repository.forkConversationAtMessage(
                    sourceBotId = botId,
                    targetMessageId = targetMessageId,
                    customBranchLabel = customBranchLabel,
                    overrideTargetAssistantVersionIndex = overrideTargetAssistantVersionIndex
                )
                if (forked != null) {
                    openBot(forked.id)
                    refreshBranchFamily(forked.id)
                    onBranchCreated?.invoke(forked)
                }
            } catch (e: Exception) {
                setScopedError(e.message ?: "Yeni sohbet dalı oluşturulamadı.")
            }
        }
    }

    fun renameBranch(branchBotId: String, newLabel: String) {
        viewModelScope.launch {
            try {
                repository.renameBranch(branchBotId, newLabel)
                _activeBotId.value?.let { refreshBranchFamily(it) }
            } catch (_: Exception) {}
        }
    }

    fun deleteBranch(branchBotId: String) {
        viewModelScope.launch {
            generationManager.onBotResetOrDeleted(branchBotId)
            com.example.util.ChatDraftStore.clearDraft(getApplication(), branchBotId, flushSync = true)
            val activeId = _activeBotId.value
            val familyBefore = _branchFamily.value
            val fallbackBotId = familyBefore.firstOrNull { it.id != branchBotId }?.id
            repository.deleteBot(branchBotId)
            if (activeId == branchBotId) {
                if (fallbackBotId != null) {
                    openBot(fallbackBotId)
                } else {
                    openMenu()
                }
            } else if (activeId != null) {
                refreshBranchFamily(activeId)
            }
        }
    }

    fun loadBranchFamilyForBot(botId: String) {
        refreshBranchFamily(botId)
    }

    // ── Scene Image Generation (Pollinations.ai Micro-WebP) ──

    fun generateSceneImageForMessage(messageId: String, redraw: Boolean = false) {
        val botId = _activeBotId.value ?: return
        generationManager.generateSceneImageForMessage(botId = botId, messageId = messageId, redraw = redraw)
    }

    fun removeSceneImageForMessage(messageId: String) {
        val botId = _activeBotId.value ?: return
        viewModelScope.launch {
            val bot = repository.getBot(botId)
            val msg = repository.getMessageListForBot(botId).firstOrNull { it.id == messageId } ?: return@launch
            if (msg.sceneImagePath.isNotBlank() && bot?.chatBgUrl != msg.sceneImagePath) {
                com.example.util.SceneImageGenerator.deleteSceneImageFile(msg.sceneImagePath)
            }
            repository.updateMessageSceneImage(messageId, "", "")
        }
    }

    fun setSceneImageAsChatBackground(messageId: String) {
        val botId = _activeBotId.value ?: return
        viewModelScope.launch {
            val bot = repository.getBot(botId) ?: return@launch
            val msg = repository.getMessageListForBot(botId).firstOrNull { it.id == messageId } ?: return@launch
            if (msg.sceneImagePath.isNotBlank()) {
                repository.saveBot(bot.copy(chatBgUrl = msg.sceneImagePath, updatedAt = System.currentTimeMillis()))
            }
        }
    }

    // ── Multi-Bot Scene Controls ──

    fun addGuestBotToScene(guestBotId: String) {
        val hostBotId = _activeBotId.value ?: return
        viewModelScope.launch {
            val host = repository.getBot(hostBotId) ?: return@launch
            val updatedJson = com.example.data.managers.MultiBotSceneCoordinator.addGuestBotId(
                currentJson = host.activeGuestBotIdsJson,
                hostBotId = hostBotId,
                guestBotId = guestBotId
            )
            repository.updateBotGuestIds(hostBotId, updatedJson)
            refreshActiveGuestBots(hostBotId)
        }
    }

    fun removeGuestBotFromScene(guestBotId: String) {
        val hostBotId = _activeBotId.value ?: return
        viewModelScope.launch {
            val host = repository.getBot(hostBotId) ?: return@launch
            val updatedJson = com.example.data.managers.MultiBotSceneCoordinator.removeGuestBotId(
                currentJson = host.activeGuestBotIdsJson,
                hostBotId = hostBotId,
                guestBotId = guestBotId
            )
            repository.updateBotGuestIds(hostBotId, updatedJson)
            refreshActiveGuestBots(hostBotId)
        }
    }

    fun triggerCrossTalkTurn() {
        val botId = _activeBotId.value ?: return
        if (generationManager.isBotSending(botId) || _isSwitchingVersion.value || !AppFeatureFlags.isMultiBotSceneEnabled) return
        generationManager.triggerCrossTalkTurn(botId = botId, botNameHint = currentBotNameHint(botId))
    }

    // ── Dynamic Difficulty Reset ──

    fun resetDynamicDifficulty(botId: String) {
        viewModelScope.launch {
            try {
                repository.resetDynamicDifficulty(botId)
            } catch (_: Exception) {}
        }
    }

    fun editMessage(msgId: String, newText: String) {
        val botId = _activeBotId.value ?: return
        val trimmedNewText = newText.trim()
        if (trimmedNewText.isBlank() || generationManager.isBotSending(botId) || _isSwitchingVersion.value) return
        generationManager.editMessage(
            botId = botId,
            msgId = msgId,
            newText = trimmedNewText,
            botNameHint = currentBotNameHint(botId)
        )
    }

    fun deleteMessage(msgId: String) {
        if (_isSwitchingVersion.value) return
        val botId = _activeBotId.value
        if (botId != null && generationManager.getStreamingMessageId(botId) == msgId) {
            generationManager.stopGeneration(botId)
        }
        viewModelScope.launch {
            if (botId != null) cancelPostTurnExtraction(botId)
            repository.deleteMessage(msgId)
            if (botId != null) {
                loadArchivedMemories(botId)
                loadEntityRelations(botId)
                loadHiddenRagCount(botId)
                loadEmotionalDefenseState(botId)
            }
        }
    }

    fun rewindToMessage(botId: String, msgId: String) {
        if (_isSwitchingVersion.value) return
        generationManager.stopGeneration(botId)
        viewModelScope.launch {
            try {
                cancelPostTurnExtraction(botId)
                repository.rewindToMessage(botId, msgId)
                loadArchivedMemories(botId)
                loadEntityRelations(botId)
                loadHiddenRagCount(botId)
                loadEmotionalDefenseState(botId)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                generationManager.setBotError(botId, e.message ?: "Geri alma başarısız oldu.")
            }
        }
    }

    fun resetChat(botId: String, fullReset: Boolean = false) {
        viewModelScope.launch {
            generationManager.onBotResetOrDeleted(botId)
            if (fullReset) {
                com.example.util.ChatDraftStore.clearDraft(getApplication(), botId, flushSync = true)
            }
            val currentBot = repository.getBot(botId) ?: return@launch
            repository.resetMessagesForBot(botId)
            if (fullReset) {
                repository.resetBotMemoryAndEmotion(botId)
            }

            val updatedBot = repository.getBot(botId) ?: currentBot
            val opening = MessageEntity(
                id = UUID.randomUUID().toString(),
                botId = botId,
                role = "assistant",
                text = repository.resolveOpeningText(updatedBot),
                timestamp = System.currentTimeMillis()
            )
            repository.saveMessage(opening)
        }
    }

    fun deleteBot(botId: String) {
        viewModelScope.launch {
            generationManager.onBotResetOrDeleted(botId)
            com.example.util.ChatDraftStore.clearDraft(getApplication(), botId, flushSync = true)
            com.example.util.StoryBookmarkStore.clearAllForBot(getApplication(), botId)
            com.example.util.BotScratchpadStore.clearNote(getApplication(), botId)
            com.example.util.BotDirectorNoteStore.clearRule(getApplication(), botId)
            repository.deleteBot(botId)
            if (_activeBotId.value == botId) {
                openMenu()
            }
        }
    }

    fun toggleBotProactive(botId: String) {
        viewModelScope.launch {
            val bot = repository.getBot(botId) ?: return@launch
            repository.saveBot(bot.copy(proactiveEnabled = !bot.proactiveEnabled))
        }
    }

    // ── Milestone System ────────────────────────────────────────────────
    private val _milestoneEvent = MutableSharedFlow<com.example.data.local.MilestoneEntity>(extraBufferCapacity = 1)
    val milestoneEvent: SharedFlow<com.example.data.local.MilestoneEntity> = _milestoneEvent.asSharedFlow()

    private suspend fun checkMilestones(botId: String, affection: Int, trust: Int) {
        try {
            val newMilestone = repository.checkAndSaveMilestone(
                botId = botId,
                affection = affection,
                trust = trust,
                suppressBaselineSpam = true
            )
            if (newMilestone != null) _milestoneEvent.tryEmit(newMilestone)
        } catch (_: Exception) {}
    }

    // ── System Prompt Debug (per-bot isolated) ──────────────────────────
    val lastSystemPrompt: StateFlow<String?> = combine(_activeBotId, generationManager.lastSystemPromptByBotId) { botId, map ->
        if (botId != null) map[botId] else null
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), null)

    fun captureSystemPrompt(bot: com.example.data.local.BotEntity, msgs: List<com.example.data.local.MessageEntity>) {
        viewModelScope.launch {
            try {
                val prompt = repository.buildSystemPrompt(bot, userSettings.value ?: com.example.data.local.UserSettingsEntity())
                generationManager.setLastSystemPrompt(bot.id, prompt)
            } catch (_: Exception) {}
        }
    }

    // ── Message Search ──────────────────────────────────────────────────
    private val _searchQuery = MutableStateFlow<String?>(null)
    val searchQuery: StateFlow<String?> = _searchQuery.asStateFlow()

    private val _searchResults = MutableStateFlow<List<com.example.data.local.MessageEntity>>(emptyList())
    val searchResults: StateFlow<List<com.example.data.local.MessageEntity>> = _searchResults.asStateFlow()

    private var searchJob: kotlinx.coroutines.Job? = null

    fun setSearchQuery(query: String?) {
        _searchQuery.value = query
        searchJob?.cancel()
        searchJob = null
        if (query.isNullOrBlank()) {
            _searchResults.value = emptyList()
            return
        }
        val botId = _activeBotId.value ?: return
        searchJob = viewModelScope.launch {
            val trimmed = query.trim()
            val dbMatches = repository.searchMessages(botId, trimmed)
            val liveMsgs = activeMessages.value
            val foldedMatchIds = com.example.util.ChatSearchHelper
                .findMatches(liveMsgs, trimmed)
                .map { it.messageId }
                .toHashSet()
            val merged = LinkedHashMap<String, com.example.data.local.MessageEntity>()
            dbMatches.forEach { merged[it.id] = it }
            liveMsgs.forEach { msg ->
                if (msg.id in foldedMatchIds && !merged.containsKey(msg.id)) {
                    merged[msg.id] = msg
                }
            }
            if (_searchQuery.value == query && _activeBotId.value == botId) {
                _searchResults.value = merged.values.sortedBy { it.timestamp }
            }
        }
    }

    fun clearSearch() {
        searchJob?.cancel()
        searchJob = null
        _searchQuery.value = null
        _searchResults.value = emptyList()
    }

    // ── Message Star ────────────────────────────────────────────────────
    fun toggleMessageStar(msgId: String) {
        viewModelScope.launch {
            repository.toggleMessageStar(msgId)
            val botId = _activeBotId.value
            if (botId != null) {
                _starredMessages.value = repository.getStarredMessages(botId)
            }
        }
    }

    fun setMessageReaction(msgId: String, reaction: String) {
        viewModelScope.launch {
            repository.setMessageReaction(msgId, reaction)
        }
    }

    private val _starredMessages = MutableStateFlow<List<com.example.data.local.MessageEntity>>(emptyList())
    val starredMessages: StateFlow<List<com.example.data.local.MessageEntity>> = _starredMessages.asStateFlow()

    fun loadStarredMessages() {
        val botId = _activeBotId.value ?: return
        viewModelScope.launch {
            _starredMessages.value = repository.getStarredMessages(botId)
        }
    }

    fun cloneBot(sourceBotId: String, onComplete: ((String) -> Unit)? = null) {
        viewModelScope.launch {
            try {
                _localBusy.value = true
                val cloned = repository.cloneBot(sourceBotId)
                if (cloned != null) {
                    setActiveBotId(cloned.id)
                    _uiState.value = UiState.Chat(cloned.id)
                    onComplete?.invoke(cloned.id)
                } else {
                    setScopedError("Bot kopyalanamadı: Kaynak bot bulunamadı.")
                }
            } catch (e: Exception) {
                setScopedError("Bot kopyalanırken hata oluştu: ${e.message}")
            } finally {
                _localBusy.value = false
            }
        }
    }

    suspend fun getContentFilterCountForBot(botId: String): Int {
        return repository.getContentFilterCountForBot(botId)
    }

    fun retryWithSoftenedPrompt(botId: String) {
        if (generationManager.isBotSending(botId) || _isSwitchingVersion.value) return
        generationManager.retryWithSoftenedPrompt(botId = botId, botNameHint = currentBotNameHint(botId))
    }

    fun continueStoryScene() {
        val botId = _activeBotId.value ?: return
        if (generationManager.isBotSending(botId) || _isSwitchingVersion.value) return
        generationManager.continueStoryScene(botId = botId, botNameHint = currentBotNameHint(botId))
    }

    fun createPresetBot(preset: BotEntity): Boolean {
        if (!templateCreationLock.compareAndSet(false, true)) {
            return false
        }
        _isCreatingFromTemplate.value = true
        stopSpeaking()
        _globalErrorMessage.value = null

        val (botToSave, _) = repository.prepareBotFromTemplate(preset)
        val now = botToSave.updatedAt
        // U1: Permanently mark template/preset-origin bots so they can NEVER be published as public
        AppFeatureFlags.markTemplateOriginBot(botToSave.id)
        val initialOpeningMsg = MessageEntity(
            id = UUID.randomUUID().toString(),
            botId = botToSave.id,
            role = "assistant",
            text = repository.resolveOpeningText(botToSave),
            timestamp = now
        )

        // Synchronously set active bot + opening message cache and transition straight to ChatScreen!
        _immediateBotCache.value = botToSave
        _immediateOpeningMessageCache.value = listOf(initialOpeningMsg)
        setActiveBotId(botToSave.id)
        _uiState.value = UiState.Chat(botToSave.id)

        viewModelScope.launch {
            try {
                repository.createBotFromTemplateAtomic(preset = preset, targetId = botToSave.id)
                if (preset.id == "preset_aiden_nevermore_wednesday" ||
                    preset.universeName.contains("Nevermore", ignoreCase = true)
                ) {
                    try {
                        repository.installNevermoreStarterLorebook(linkToBotId = botToSave.id)
                    } catch (_: Exception) {}
                }
            } finally {
                _isCreatingFromTemplate.value = false
                templateCreationLock.set(false)
            }
        }
        return true
    }

    fun updateBotProfile(updatedBot: BotEntity) {
        viewModelScope.launch {
            val trLocale = java.util.Locale.forLanguageTag("tr-TR")
            val oldBot = repository.getBot(updatedBot.id)
            if (oldBot != null) {
                val oldChars = repository.parseKeyCharacters(oldBot.keyCharactersJson)
                val newChars = repository.parseKeyCharacters(updatedBot.keyCharactersJson)
                val newNames = newChars.map { repository.cleanCharacterNameCandidate(it.name).lowercase(trLocale) }.toSet()

                for (oldChar in oldChars) {
                    val oldClean = repository.cleanCharacterNameCandidate(oldChar.name)
                    if (oldClean.isNotBlank() && !newNames.contains(oldClean.lowercase(trLocale))) {
                        repository.deleteCharacterAndBlacklist(updatedBot.id, oldChar.name)
                        repository.deleteCharacterAndBlacklist(updatedBot.id, oldClean)
                    }
                }
            }
            repository.saveBot(updatedBot)
        }
    }

    fun updateCharacterEmotion(botId: String, characterName: String, newMood: String, affection: Int, trust: Int, tension: Int, intensity: Int = 5) {
        viewModelScope.launch {
            val existing = repository.getEmotionForCharacter(botId, characterName)
            val baseState = com.example.data.local.EmotionState.fromJson(existing?.emotionState)
            val normalizedMood = com.example.data.repository.EmotionEngine.normalizeTurkishEmotionLabel(newMood, fallback = baseState.dominantEmotion.ifBlank { "nötr" })
            val mappedTension = when {
                tension >= 70 -> "crisis"
                tension >= 40 -> "conflict"
                else -> "none"
            }
            val updatedState = baseState.copy(
                dominantEmotion = normalizedMood,
                primaryEmotions = baseState.primaryEmotions.copy(trust = trust.coerceIn(0, 100)),
                relationshipAxes = baseState.relationshipAxes.copy(affectionScore = affection.coerceIn(0, 100)),
                tension = mappedTension
            )
            val updatedStateJson = updatedState.toJson()

            val entity = existing?.copy(emotionState = updatedStateJson)
                ?: CharacterEmotionEntity(botId = botId, characterName = characterName, emotionState = updatedStateJson)
            repository.insertOrUpdateCharacterEmotion(entity)
            checkMilestones(botId, affection, trust)
        }
    }

    fun updateCharacterEmotionState(botId: String, characterName: String, emotionStateJson: String) {
        viewModelScope.launch {
            val existing = repository.getEmotionForCharacter(botId, characterName)
            val entity = existing?.copy(emotionState = emotionStateJson)
                ?: CharacterEmotionEntity(botId = botId, characterName = characterName, emotionState = emotionStateJson)
            repository.insertOrUpdateCharacterEmotion(entity)
        }
    }

    fun updateSettings(settings: UserSettingsEntity) {
        viewModelScope.launch {
            val previous = try { repository.getOrCreateSettings() } catch (_: Exception) { null }
            val sanitized = settings.copy(
                customApiKey = settings.customApiKey.trim(),
                groqApiKey = settings.groqApiKey.trim(),
                claudeApiKey = settings.claudeApiKey.trim(),
                openaiApiKey = settings.openaiApiKey.trim(),
                openRouterApiKey = settings.openRouterApiKey.trim(),
                openRouterModel = settings.openRouterModel.trim(),
                nvidiaApiKey = settings.nvidiaApiKey.trim(),
                nvidiaModel = settings.nvidiaModel.trim(),
                mistralApiKey = settings.mistralApiKey.trim(),
                mistralModel = settings.mistralModel.trim(),
                backupApiKey = settings.backupApiKey.trim(),
                ttsSpeed = settings.ttsSpeed.coerceIn(0.5f, 2.0f),
                ttsPitch = settings.ttsPitch.coerceIn(0.5f, 2.0f)
            )
            repository.updateUserSettings(sanitized)
            if (previous != null) {
                if (previous.customApiKey != sanitized.customApiKey || previous.geminiModel != sanitized.geminiModel) {
                    com.example.data.managers.ProviderHealthTracker.resetHealth("gemini")
                    if (sanitized.customApiKey.isNotBlank() && previous.customApiKey != sanitized.customApiKey) {
                        selectUtilityModelWithAi("gemini", silent = true)
                    }
                }
                if (previous.groqApiKey != sanitized.groqApiKey || previous.groqModel != sanitized.groqModel) {
                    com.example.data.managers.ProviderHealthTracker.resetHealth("groq")
                    if (sanitized.groqApiKey.isNotBlank() && previous.groqApiKey != sanitized.groqApiKey) {
                        selectUtilityModelWithAi("groq", silent = true)
                    }
                }
                if (previous.openaiApiKey != sanitized.openaiApiKey || previous.openaiModel != sanitized.openaiModel) {
                    com.example.data.managers.ProviderHealthTracker.resetHealth("openai")
                    if (sanitized.openaiApiKey.isNotBlank() && previous.openaiApiKey != sanitized.openaiApiKey) {
                        selectUtilityModelWithAi("openai", silent = true)
                    }
                }
                if (previous.claudeApiKey != sanitized.claudeApiKey || previous.claudeModel != sanitized.claudeModel) {
                    com.example.data.managers.ProviderHealthTracker.resetHealth("claude")
                    if (sanitized.claudeApiKey.isNotBlank() && previous.claudeApiKey != sanitized.claudeApiKey) {
                        selectUtilityModelWithAi("claude", silent = true)
                    }
                }
                if (previous.openRouterApiKey != sanitized.openRouterApiKey || previous.openRouterModel != sanitized.openRouterModel) {
                    com.example.data.managers.ProviderHealthTracker.resetHealth("openrouter")
                    if (sanitized.openRouterApiKey.isNotBlank() && previous.openRouterApiKey != sanitized.openRouterApiKey) {
                        selectUtilityModelWithAi("openrouter", silent = true)
                    }
                }
                if (previous.nvidiaApiKey != sanitized.nvidiaApiKey || previous.nvidiaModel != sanitized.nvidiaModel) {
                    com.example.data.managers.ProviderHealthTracker.resetHealth("nvidia")
                    if (sanitized.nvidiaApiKey.isNotBlank() && previous.nvidiaApiKey != sanitized.nvidiaApiKey) {
                        selectUtilityModelWithAi("nvidia", silent = true)
                    }
                }
                if (previous.mistralApiKey != sanitized.mistralApiKey || previous.mistralModel != sanitized.mistralModel) {
                    com.example.data.managers.ProviderHealthTracker.resetHealth("mistral")
                    if (sanitized.mistralApiKey.isNotBlank() && previous.mistralApiKey != sanitized.mistralApiKey) {
                        selectUtilityModelWithAi("mistral", silent = true)
                    }
                }
            }
        }
    }

    suspend fun testOpenRouterConnection(apiKey: String, modelName: String = "deepseek/deepseek-chat"): EmochiRepository.ProviderTestResult {
        val res = repository.testOpenRouterConnection(apiKey, modelName)
        if (res.isSuccess) {
            com.example.data.managers.ProviderHealthTracker.resetHealth("openrouter")
            if (AppFeatureFlags.getAiUtilityModel("openrouter").isBlank()) {
                selectUtilityModelWithAi("openrouter", apiKeyOverride = apiKey, silent = true)
            }
        }
        return res
    }

    suspend fun testNvidiaConnection(apiKey: String, modelName: String = ""): EmochiRepository.ProviderTestResult {
        val res = repository.testNvidiaConnection(apiKey, modelName)
        if (res.isSuccess) {
            com.example.data.managers.ProviderHealthTracker.resetHealth("nvidia")
            if (AppFeatureFlags.getAiUtilityModel("nvidia").isBlank()) {
                selectUtilityModelWithAi("nvidia", apiKeyOverride = apiKey, silent = true)
            }
        }
        return res
    }

    suspend fun testMistralConnection(apiKey: String, modelName: String = "mistral-large-latest"): EmochiRepository.ProviderTestResult {
        val res = repository.testMistralConnection(apiKey, modelName)
        if (res.isSuccess) {
            com.example.data.managers.ProviderHealthTracker.resetHealth("mistral")
            if (AppFeatureFlags.getAiUtilityModel("mistral").isBlank()) {
                selectUtilityModelWithAi("mistral", apiKeyOverride = apiKey, silent = true)
            }
        }
        return res
    }

    suspend fun exportBackupJson(includeApiKeys: Boolean = false): String {
        return repository.exportDataSnapshot(includeApiKeys = includeApiKeys)
    }

    suspend fun importBackupJson(
        jsonStr: String,
        overwriteExisting: Boolean = false
    ): com.example.data.repository.BackupImportSummary {
        return repository.importDataSnapshot(jsonStr = jsonStr, overwriteExisting = overwriteExisting)
    }

    suspend fun generateOpeningForWizard(
        botDraft: BotEntity,
        forceRegenerate: Boolean = true,
        toneHint: String = ""
    ): String {
        return repository.generateOpeningMessage(
            bot = botDraft,
            forceRegenerate = forceRegenerate,
            toneHint = toneHint
        )
    }

    fun deleteCharacter(botId: String, characterName: String) {
        viewModelScope.launch {
            repository.deleteCharacterAndBlacklist(botId, characterName)
        }
    }

    /** 3.3: Otomatik eklenen bir cast member'ı sil. blacklist=true ise bir daha önerilmez. */
    fun deleteAutoAddedCastMember(botId: String, castMemberId: Long, characterName: String, blacklist: Boolean) {
        viewModelScope.launch {
            if (blacklist) {
                repository.blacklistCastMember(botId, castMemberId)
            } else {
                repository.dismissPendingCastMember(botId, castMemberId)
                // Non-blacklist: sadece sil (CastDetectorEngine blacklist'e ekleme)
                repository.deleteAutoAddedCastMemberById(botId, castMemberId)
            }
        }
    }

    suspend fun getCastMembersForBot(botId: String) = repository.getCastMembersForBot(botId)

    fun getActiveFactsFlow(botId: String) = repository.getActiveFactsFlow(botId)
    fun getActiveEventsFlow(botId: String) = repository.getActiveEventsFlow(botId)

    fun loadArchivedMemories(botId: String) {
        viewModelScope.launch {
            _archivedMemories.value = repository.getArchivedMemories(botId)
        }
    }

    fun toggleMemoryFactLock(fact: com.example.data.local.MemoryFactEntity) {
        viewModelScope.launch {
            repository.toggleMemoryFactLock(fact)
        }
    }

    fun restoreArchivedMemory(botId: String, archive: com.example.data.local.ArchivedMemoryEntity) {
        viewModelScope.launch {
            val restored = repository.restoreArchivedMemory(botId, archive)
            _archivedMemories.value = repository.getArchivedMemories(botId)
            if (restored) {
                val notice = MemoryCommitNotice(
                    title = "Kayıt Arşivden Geri Yüklendi",
                    subtitle = if (archive.memoryType.equals("event", ignoreCase = true)) {
                        "Yaşanan Anı tekrar aktif belleğe alındı"
                    } else {
                        "Neural Vault bilgisi tekrar aktif belleğe alındı"
                    },
                    isLivingMemory = archive.memoryType.equals("event", ignoreCase = true)
                )
                _memoryCommitNotice.value = notice
                kotlinx.coroutines.delay(3500L)
                if (_memoryCommitNotice.value?.id == notice.id) {
                    _memoryCommitNotice.value = null
                }
            }
        }
    }

    fun deleteMemoryFact(id: Long) {
        viewModelScope.launch {
            repository.deleteMemoryFact(id)
            _activeBotId.value?.let { _archivedMemories.value = repository.getArchivedMemories(it) }
        }
    }

    fun deleteMemoryEvent(id: Long) {
        viewModelScope.launch {
            repository.deleteMemoryEvent(id)
            _activeBotId.value?.let { _archivedMemories.value = repository.getArchivedMemories(it) }
        }
    }

    fun updateMemoryFact(fact: com.example.data.local.MemoryFactEntity) {
        viewModelScope.launch {
            repository.updateMemoryFact(fact)
        }
    }

    fun updateMemoryEvent(event: com.example.data.local.MemoryEventEntity) {
        viewModelScope.launch {
            repository.updateMemoryEvent(event)
        }
    }

    fun clearAllAutoMemories(botId: String) {
        viewModelScope.launch {
            repository.deleteAllAutoMemories(botId)
            _archivedMemories.value = repository.getArchivedMemories(botId)
        }
    }

    fun pinMessageSnippetToVault(
        botId: String,
        subject: String,
        title: String,
        snippet: String,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        viewModelScope.launch {
            val cleanSnippet = com.example.util.ResponseSanitizer
                .stripAllInternalProtocolBlocks(snippet)
                .trim()
                .take(420)
            if (cleanSnippet.isBlank()) {
                onComplete?.invoke(false)
                return@launch
            }
            val cleanSubject = subject.trim().ifBlank { "Hikâye" }.take(60)
            val cleanKey = title.trim().ifBlank { "Sabitlenen Sahne Notu" }.take(80)
            val success = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val now = System.currentTimeMillis()
                    val encodedConfidence = com.example.data.repository.MemoryLifecycleCodec.withPromotedCore("certain")
                    val fact = com.example.data.local.MemoryFactEntity(
                        id = 0L,
                        botId = botId,
                        subject = cleanSubject,
                        key = cleanKey,
                        value = cleanSnippet,
                        confidence = encodedConfidence,
                        lastConfirmedAt = now,
                        userCorrected = true,
                        supersededBy = null,
                        isBotSaved = false,
                        embeddingJson = ""
                    )
                    repository.memoryFactDao.insertFact(fact)
                    repository.invalidateMemoryCaches(botId)
                    true
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    false
                }
            }
            onComplete?.invoke(success)
        }
    }

    fun quickAddLorebookEntryForBot(
        botId: String,
        botName: String,
        title: String,
        keywords: String,
        content: String,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        viewModelScope.launch {
            val cleanTitle = title.trim().take(80)
            val cleanContent = com.example.util.ResponseSanitizer
                .stripAllInternalProtocolBlocks(content)
                .trim()
                .take(800)
            if (cleanTitle.isBlank() || cleanContent.isBlank()) {
                onComplete?.invoke(false)
                return@launch
            }
            val success = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val linkedBookIds = repository.lorebookDao.getLinkedLorebookIds(botId)
                    val targetBookId = linkedBookIds.firstOrNull() ?: run {
                        val newBook = com.example.data.local.LorebookEntity(
                            name = "${botName.trim().ifBlank { "Evren" }} Ansiklopedisi",
                            description = "Sohbetten hızlı kaydedilen evren notları"
                        )
                        repository.upsertLorebook(newBook)
                        repository.setLorebookLinkedToBot(botId, newBook.id, true)
                        newBook.id
                    }
                    val cleanKeywords = keywords.trim().ifBlank { cleanTitle }
                    repository.upsertLorebookEntry(
                        com.example.data.local.LorebookEntryEntity(
                            lorebookId = targetBookId,
                            title = cleanTitle,
                            keywords = cleanKeywords,
                            content = cleanContent,
                            category = "sahne",
                            priority = 7,
                            isConstant = false,
                            isEnabled = true
                        )
                    )
                    true
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    false
                }
            }
            onComplete?.invoke(success)
        }
    }

    // --- Pending Cast Member Confirmation (3.2, 3.3) ---

    private val _pendingCastMember = MutableStateFlow<CastMemberEntity?>(null)
    val pendingCastMember: StateFlow<CastMemberEntity?> = _pendingCastMember.asStateFlow()

    // 3.2: mesaj sayacı — kaç mesaj geçtikten sonra banner otomatik kapanacak
    private var pendingCastBannerShownAtMessageCount = -1
    private val PENDING_CAST_BANNER_TIMEOUT_MESSAGES = 5

    fun checkForPendingCastMembers(botId: String, currentMessageCount: Int = -1) {
        viewModelScope.launch {
            val pending = repository.getFirstPendingCastMember(botId)
            if (pending != null) {
                // Zaman aşımı kontrolü: 5 mesaj geçtiyse ve kullanıcı cevap vermediyse sessizce kapat (= hayır)
                if (pendingCastBannerShownAtMessageCount >= 0 &&
                    currentMessageCount >= 0 &&
                    (currentMessageCount - pendingCastBannerShownAtMessageCount) >= PENDING_CAST_BANNER_TIMEOUT_MESSAGES) {
                    // Timeout: dismiss without blacklisting (sadece bu seferlik hayır)
                    repository.dismissPendingCastMember(botId, pending.id)
                    _pendingCastMember.value = null
                    pendingCastBannerShownAtMessageCount = -1
                    android.util.Log.d("CastBanner", "Auto-dismissed pending cast '${pending.name}' after $PENDING_CAST_BANNER_TIMEOUT_MESSAGES messages timeout")
                    return@launch
                }
                if (_pendingCastMember.value?.id != pending.id) {
                    pendingCastBannerShownAtMessageCount = if (currentMessageCount >= 0) currentMessageCount else pendingCastBannerShownAtMessageCount
                }
                _pendingCastMember.value = pending
            } else {
                _pendingCastMember.value = null
                pendingCastBannerShownAtMessageCount = -1
            }
        }
    }

    fun confirmPendingCastMember(botId: String, castMemberId: Long) {
        viewModelScope.launch {
            repository.confirmPendingCastMember(botId, castMemberId)
            _pendingCastMember.value = null
            pendingCastBannerShownAtMessageCount = -1
        }
    }

    /** "Hayır, önemli değil": sadece bu seferlik dismiss, blacklist'e EKLEME (gelecekte tekrar sorulabilir). */
    fun dismissCastMemberTemporarily(botId: String, castMemberId: Long) {
        viewModelScope.launch {
            repository.dismissPendingCastMember(botId, castMemberId)
            _pendingCastMember.value = null
            pendingCastBannerShownAtMessageCount = -1
        }
    }

    /** "Bir daha sorma": sets isBlacklisted=true so this name is never suggested again. */
    fun blacklistAndDismissCastMember(botId: String, castMemberId: Long) {
        viewModelScope.launch {
            repository.blacklistCastMember(botId, castMemberId)
            _pendingCastMember.value = null
            pendingCastBannerShownAtMessageCount = -1
        }
    }

    suspend fun getRecentEmotionHistory(botId: String, limit: Int = 30) =
        repository.getRecentEmotionHistory(botId, limit)

    suspend fun getRecentCharacterEmotionHistory(botId: String, characterName: String, limit: Int = 20) =
        repository.getRecentCharacterEmotionHistory(botId, characterName, limit)

    private fun extractUserFriendlyErrorMessage(e: Exception): String {
        return com.example.util.ApiErrorFormatter.formatException(e)
    }
}
