package com.example.data.managers

import android.content.Context
import android.util.Log
import com.example.data.api.MemoryToolRegistry
import com.example.data.api.ModelResponseResult
import com.example.data.local.AppDatabase
import com.example.data.local.BotEntity
import com.example.data.local.CastMemberEntity
import com.example.data.local.CharacterEmotionEntity
import com.example.data.local.EntityRegistryEntity
import com.example.data.local.MemoryCheckpointEntity
import com.example.data.local.MemoryEventEntity
import com.example.data.local.MemoryFactEntity
import com.example.data.local.MemoryFragmentEntity
import com.example.data.local.MessageEntity
import com.example.data.local.MilestoneEntity
import com.example.data.local.PendingReappraisalEntity
import com.example.data.local.UserSettingsEntity
import com.example.data.repository.AiReplyResult
import com.example.data.repository.BookDeterministicReplyEngine
import com.example.data.repository.EmochiRepository
import com.example.data.repository.MemoryEngine
import com.example.data.repository.ProviderFallbackLogEntry
import com.example.data.repository.Quadruple
import com.example.data.repository.SystemPromptBuilder
import com.example.data.repository.TurkishLanguageGuard
import com.example.util.AppFeatureFlags
import com.example.util.BotDirectorNoteStore
import com.example.util.DynamicDifficultyCalibrator
import com.example.util.PromptInjectionSanitizer
import com.example.util.RepetitionDetector
import com.example.util.SecureApiKeyVault
import com.example.util.UserMood
import com.example.util.UserSentimentAnalyzer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

/**
 * Faz 5 — Sohbet turu orkestrasyonu (`generateAiReply`, `generateAiReplyStream`, `generateOpeningMessage`),
 * sistem promptu derleme (`buildSystemPrompt`), bağlam penceresi/token yönetimi & özetleme,
 * Utility LLM geçidi (`callUtilityLlm`, `callLlmForAudit`, `evaluateCharacterSignificance`,
 * `selectUtilityModelWithAi`) ve sağlayıcı bağlantı testleri koordinatörü.
 *
 * Single Source of Truth: [providerFallbackLog], [classificationCallFailureLog],
 * [regenerateCountMap], ve [lastSummarizedMessageCount] bu sınıfa aittir.
 */
class ChatTurnCoordinator(
    private val db: AppDatabase,
    private val context: Context?,
    private val managers: ManagerIndex,
    private val lorebookManager: LorebookManager,
    private val utilityAiCoordinator: UtilityAiCoordinator,
    private val memoryVaultCoordinator: MemoryVaultCoordinator,
    private val emotionAndTimeCoordinator: EmotionAndTimeCoordinator,
    private val getBuildConfigKey: () -> String,
    private val getOrCreateSettings: suspend () -> UserSettingsEntity,
    private val recordTokenUsage: suspend (botId: String?, promptTokens: Long, candidateTokens: Long) -> Unit,
    private val loadAssetText: (fileName: String) -> String?,
    private val getStarredMessages: suspend (botId: String) -> List<MessageEntity>
) {
    private val botDao = db.botDao()
    private val emotionDao = db.characterEmotionDao()
    private val storyProgressDao = db.storyProgressDao()
    private val memoryCheckpointDao = db.memoryCheckpointDao()
    private val pendingReappraisalDao = db.pendingReappraisalDao()

    private val MAX_FALLBACK_LOG_ENTRIES = 100
    private val MAX_CLASSIFICATION_LOG_ENTRIES = 100

    private val _providerFallbackLog = MutableStateFlow<List<ProviderFallbackLogEntry>>(emptyList())
    val providerFallbackLog: StateFlow<List<ProviderFallbackLogEntry>> = _providerFallbackLog.asStateFlow()

    val classificationCallFailureLog = CopyOnWriteArrayList<EmochiRepository.ClassificationCallFailure>()
    internal val regenerateCountMap = ConcurrentHashMap<String, Int>()
    private val lastSummarizedMessageCount = ConcurrentHashMap<String, Int>()

    fun clearFallbackLogs() {
        _providerFallbackLog.value = emptyList()
    }

    internal fun logFallbackAttempt(entry: ProviderFallbackLogEntry) {
        val safeEntry = entry.copy(
            errorMessage = entry.errorMessage?.let { SecureApiKeyVault.redactSecrets(it) }
        )
        val updated = (_providerFallbackLog.value + safeEntry).let { list ->
            if (list.size > MAX_FALLBACK_LOG_ENTRIES) list.takeLast(MAX_FALLBACK_LOG_ENTRIES) else list
        }
        _providerFallbackLog.value = updated
        Log.d("EmochiFallback", "[${safeEntry.status}] ${safeEntry.providerName} - ${safeEntry.errorMessage ?: "Success"}")
    }

    internal fun recordClassificationFailure(provider: String, errorMessage: String) {
        val redacted = SecureApiKeyVault.redactSecrets(errorMessage)
        classificationCallFailureLog.add(
            EmochiRepository.ClassificationCallFailure(provider = provider, errorMessage = redacted)
        )
        while (classificationCallFailureLog.size > MAX_CLASSIFICATION_LOG_ENTRIES) {
            classificationCallFailureLog.removeAt(0)
        }
    }

    fun clearClassificationCallFailureLogs() {
        classificationCallFailureLog.clear()
    }

    fun getRegenerateCount(botId: String): Int = regenerateCountMap[botId] ?: 0

    fun incrementRegenerateCount(botId: String): Int {
        val next = (regenerateCountMap[botId] ?: 0) + 1
        regenerateCountMap[botId] = next
        return next
    }

    fun resetRegenerateCount(botId: String) {
        regenerateCountMap[botId] = 0
    }

    fun clearAllSummarizedCounts() {
        lastSummarizedMessageCount.clear()
    }

    fun clearPersistedSummarizedCount(botId: String) {
        lastSummarizedMessageCount.remove(botId)
        try {
            context?.getSharedPreferences("emochi_memory_meta", Context.MODE_PRIVATE)
                ?.edit()?.remove("last_sum_$botId")?.apply()
        } catch (_: Exception) {}
    }

    fun removeBotRuntimeState(botId: String, clearPersistedSummary: Boolean) {
        regenerateCountMap.remove(botId)
        if (clearPersistedSummary) {
            clearPersistedSummarizedCount(botId)
        }
    }

    // --- Context Window & Token Management Engine ---

    fun getModelContextLimit(model: String): Int {
        val m = model.trim().lowercase(Locale.ROOT)
        return when {
            m.contains("gemini") -> 1_000_000
            m.contains("gpt-4.1") || m.contains("gpt-5") -> 1_000_000
            m.contains("claude") -> 200_000
            m.contains("gpt-4o") || m.contains("o1") || m.contains("o3") || m.contains("o4") -> 128_000
            m.contains("grok") || m.contains("kimi") || m.contains("llama-4") || m.contains("llama-3.3") || m.contains("llama-3.1") -> 128_000
            m.contains("mistral-large") || m.contains("qwen3") || m.contains("qwen-2.5") || m.contains("qwen2.5") -> 128_000
            m.contains("deepseek") || m.contains("glm") -> 64_000
            m.contains("llama") || m.contains("groq") || m.contains("mixtral") || m.contains("gemma") -> 32_768
            else -> 32_000
        }
    }

    fun estimateTokenCount(text: String): Int {
        if (text.isBlank()) return 0
        return (text.length / 3.5).toInt().coerceAtLeast(1)
    }

    fun estimateTotalTokens(systemPrompt: String, messages: List<MessageEntity>): Int {
        var count = estimateTokenCount(systemPrompt)
        for (msg in messages) {
            count += estimateTokenCount(msg.text) + 4
        }
        return count
    }

    private suspend fun getPersistedSummarizedCount(botId: String): Int {
        lastSummarizedMessageCount[botId]?.let { return it }
        val fromPrefs = try {
            context?.getSharedPreferences("emochi_memory_meta", Context.MODE_PRIVATE)
                ?.getInt("last_sum_$botId", -1) ?: -1
        } catch (_: Exception) { -1 }
        if (fromPrefs >= 0) {
            lastSummarizedMessageCount[botId] = fromPrefs
            return fromPrefs
        }
        val fromCheckpoints = try {
            memoryCheckpointDao.getMaxMessageRangeEnd(botId) ?: 0
        } catch (_: Exception) { 0 }
        lastSummarizedMessageCount[botId] = fromCheckpoints
        return fromCheckpoints
    }

    private fun savePersistedSummarizedCount(botId: String, count: Int) {
        val safe = count.coerceAtLeast(0)
        lastSummarizedMessageCount[botId] = safe
        try {
            context?.getSharedPreferences("emochi_memory_meta", Context.MODE_PRIVATE)
                ?.edit()?.putInt("last_sum_$botId", safe)?.apply()
        } catch (_: Exception) {}
    }

    private suspend fun prepareContextAndSummarizeIfNeeded(
        bot: BotEntity,
        messages: List<MessageEntity>,
        modelName: String
    ): Pair<BotEntity, List<MessageEntity>> {
        val modelLimit = getModelContextLimit(modelName)
        // Section 1.1: Dynamic L0 Working Memory Window (36 / 28 / 18)
        val maxWindow = when {
            modelLimit >= 128_000 -> 36
            modelLimit >= 64_000 -> 28
            else -> 18
        }
        val activeMessages = if (messages.size > maxWindow) messages.takeLast(maxWindow) else messages
        if (activeMessages.size <= 8) return Pair(bot, activeMessages)

        val maxBudgetTokens = (modelLimit * 0.75).toInt().coerceAtMost(24_000)

        val userQuery = activeMessages.lastOrNull { it.role == "user" }?.text ?: ""
        val relevantFragments = managers.memoryRetrievalManager.getRelevantMemoryFragments(
            bot = bot,
            queryText = userQuery,
            apiKey = getBuildConfigKey()
        )
        val currentSysPrompt = buildSystemPrompt(bot, getOrCreateSettings(), relevantFragments = relevantFragments)
        val currentTokens = estimateTotalTokens(currentSysPrompt, activeMessages)

        val keepCount = if (modelLimit <= 32_768) 14 else 18
        val alreadySummarized = getPersistedSummarizedCount(bot.id).coerceIn(0, messages.size)
        val unsummarizedOverflow = (messages.size - keepCount - alreadySummarized).coerceAtLeast(0)
        val isCriticallyFull = ((currentTokens > maxBudgetTokens * 0.9) || (unsummarizedOverflow >= 24)) && unsummarizedOverflow >= 8
        val exceedsTriggerThreshold = unsummarizedOverflow >= 12

        if (isCriticallyFull) {
            // Summarize only the newly overflowed older slice into memory notes/fragments
            // WITHOUT EVER deleting messages from Room database.
            val endExclusive = (messages.size - keepCount).coerceAtLeast(alreadySummarized)
            val olderSlice = messages.subList(alreadySummarized, endExclusive)
            val recentMessages = messages.takeLast(keepCount)

            if (olderSlice.isNotEmpty()) {
                val updatedBot = summarizeAndArchiveOlderMessages(bot, olderSlice)
                savePersistedSummarizedCount(bot.id, endExclusive)
                botDao.setNeedsSummarization(bot.id, false)
                return Pair(updatedBot, trimMessagesToTokenBudget(recentMessages, currentSysPrompt, maxBudgetTokens))
            }
        } else if (exceedsTriggerThreshold) {
            if (!bot.needsSummarization) {
                botDao.setNeedsSummarization(bot.id, true)
            }
        }

        return Pair(bot, trimMessagesToTokenBudget(activeMessages, currentSysPrompt, maxBudgetTokens))
    }

    /**
     * Smoothly trims oldest messages from the active context window when individual novel turns
     * are very long, while ALWAYS preserving at least the 6 most recent messages.
     */
    internal fun trimMessagesToTokenBudget(
        messages: List<MessageEntity>,
        systemPrompt: String,
        maxBudgetTokens: Int,
        minKeepMessages: Int = 6
    ): List<MessageEntity> {
        if (messages.size <= minKeepMessages) return messages
        val sysTokens = estimateTokenCount(systemPrompt)
        var total = sysTokens + messages.sumOf { estimateTokenCount(it.text) + 4 }
        if (total <= maxBudgetTokens) return messages

        val mutable = messages.toMutableList()
        while (mutable.size > minKeepMessages && total > maxBudgetTokens) {
            val dropped = mutable.removeAt(0)
            total -= (estimateTokenCount(dropped.text) + 4)
        }
        return mutable
    }

    private suspend fun summarizeAndArchiveOlderMessages(
        bot: BotEntity,
        olderMessages: List<MessageEntity>
    ): BotEntity {
        val settings = getOrCreateSettings()

        val aiName = if (bot.mode == "universe") bot.universeName else bot.aiName
        val userLabel = bot.userCharName.ifBlank { "Kullanıcı" }

        val recapText = olderMessages.joinToString("\n") { m ->
            val sender = if (m.role == "user") userLabel else aiName
            "$sender: ${m.text}"
        }

        val prompt = "Aşağıdaki geçmiş sahne mesajlarından önemli gelişmeleri ve olay örgüsünü %100 DOĞAL TÜRKÇE ile özetle (İngilizce cümle veya başlık ASLA yazma) ve SADECE şu formatta yaz:\n\nDURUM:\n- (yan karakterler, mekanlar, çözülmemiş konular — en fazla 5 Türkçe madde)\n\nHAFIZA:\n- (duygusal gelişmeler, ilişki değişimleri, verilen sözler — en fazla 5 Türkçe madde)"

        var updatedBot = bot
        var summarizationSucceeded = false

        // 1. Utility Model Tabanlı Özetleme Denemesi (resolveUtilityModel + temp=0.12 + Türkçe Dil Kalkanı)
        try {
            val raw = callUtilityLlm(
                settings = settings,
                systemPrompt = "Sen Asroda'nın Türkçe hikâye ve hafıza özetleyicisisin. Tüm maddeleri KESİNLİKLE %100 DOĞAL TÜRKÇE yaz; tek bir İngilizce cümle yazma.",
                userMessage = "$prompt\n\nGEÇMİŞ SAHNE:\n$recapText",
                botId = bot.id,
                maxTokens = 450,
                timeoutMs = 7000L
            )

            if (raw.contains("DURUM:", ignoreCase = true) || raw.contains("HAFIZA:", ignoreCase = true)) {
                val durumMatch = raw.split(Regex("HAFIZA:", RegexOption.IGNORE_CASE))[0]
                    .replace(Regex("DURUM:", RegexOption.IGNORE_CASE), "").trim()

                val hafizaMatch = raw.split(Regex("HAFIZA:", RegexOption.IGNORE_CASE)).getOrNull(1)?.trim() ?: ""

                val summaryIsTurkish = !TurkishLanguageGuard.isEnglishDominant("$durumMatch\n$hafizaMatch")
                if (summaryIsTurkish && (durumMatch.length >= 10 || hafizaMatch.length >= 10)) {
                    // Save into memory_fragments table for RAG semantic search
                    memoryVaultCoordinator.saveMemoryFragmentsFromSummary(bot.id, durumMatch, hafizaMatch)

                    val newStory = listOf(bot.storyNotes, durumMatch).filter { it.isNotBlank() }.joinToString("\n")
                        .lines().takeLast(40).joinToString("\n")

                    val newMemory = listOf(bot.memoryNotes, hafizaMatch).filter { it.isNotBlank() }.joinToString("\n")
                        .lines().takeLast(40).joinToString("\n")

                    updatedBot = bot.copy(
                        storyNotes = newStory,
                        memoryNotes = newMemory,
                        needsSummarization = false,
                        updatedAt = System.currentTimeMillis()
                    )
                    botDao.insertOrUpdate(updatedBot)
                    summarizationSucceeded = true
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            e.printStackTrace()
            summarizationSucceeded = false
        }

        // 2. Yerel Sahne Checkpoint Arşivi Fallback (AI Bağlantısı veya Key Olmadığında — asla Anılar'a ham sohbet kopyalamaz!)
        if (!summarizationSucceeded) {
            try {
                val localSummaryHeader = "[Önceki Sahne Arşivi]"
                val sampleOldMsgs = olderMessages.takeLast(6).joinToString("\n") { m ->
                    val sender = if (m.role == "user") userLabel else aiName
                    val snippet = if (m.text.length > 90) m.text.take(90) + "..." else m.text
                    "- $sender: $snippet"
                }
                val fallbackStorySnippet = "$localSummaryHeader\n$sampleOldMsgs"

                val nextNum = (try { memoryCheckpointDao.getMaxCheckpointNumber(bot.id) } catch (_: Exception) { 0 } ?: 0) + 1
                val cpVec = MemoryEngine.computeTurkishFeatureEmbedding(fallbackStorySnippet)
                try {
                    memoryCheckpointDao.insertCheckpoint(
                        MemoryCheckpointEntity(
                            id = 0L,
                            botId = bot.id,
                            checkpointNumber = nextNum,
                            messageRangeStart = 1,
                            messageRangeEnd = olderMessages.size,
                            summaryText = "Sahne #$nextNum (Yerel Arşiv): ${olderMessages.takeLast(4).joinToString(" | ") { it.text.take(70) }}",
                            embedding = managers.memoryRetrievalManager.floatArrayToJson(cpVec),
                            timestamp = System.currentTimeMillis(),
                            isTemporary = true
                        )
                    )
                } catch (_: Exception) {}

                val combinedStory = listOf(bot.storyNotes, fallbackStorySnippet).filter { it.isNotBlank() }
                    .joinToString("\n").lines().takeLast(40).joinToString("\n")

                updatedBot = bot.copy(
                    storyNotes = combinedStory,
                    needsSummarization = false,
                    updatedAt = System.currentTimeMillis()
                )
                botDao.insertOrUpdate(updatedBot)
                summarizationSucceeded = true
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        // 3. Eski mesajlar veritabanında KALICI olarak korunur (asla silinmez!).
        return updatedBot
    }

    /**
     * Instance LLM-backed character significance evaluator using resolveUtilityModel().
     * Skips network completely when no API keys/free providers are configured, logs any provider error,
     * and gracefully falls back to the deterministic companion heuristic.
     */
    suspend fun evaluateCharacterSignificance(
        candidateName: String,
        sceneContext: String
    ): Quadruple<Boolean, String, Int, Double> = withContext(Dispatchers.IO) {
        val settings = getOrCreateSettings()
        val hasExplicitProviderKey = when {
            settings.selectedProvider.startsWith("custom_") -> {
                val cid = settings.selectedProvider.removePrefix("custom_").toLongOrNull()
                val cp = if (cid != null) db.customProviderDao().getProviderById(cid) else null
                cp != null && cp.baseUrl.isNotBlank()
            }
            settings.selectedProvider == "groq" -> settings.groqApiKey.isNotBlank()
            settings.selectedProvider == "openai" -> settings.openaiApiKey.isNotBlank()
            settings.selectedProvider == "claude" -> settings.claudeApiKey.isNotBlank()
            settings.selectedProvider == "openrouter" -> settings.openRouterApiKey.isNotBlank()
            settings.selectedProvider == "nvidia" -> settings.nvidiaApiKey.isNotBlank()
            settings.selectedProvider == "mistral" -> settings.mistralApiKey.isNotBlank()
            settings.selectedProvider == "gemini" -> settings.customApiKey.isNotBlank()
            else -> false
        }
        val hasAnyBackupKey = settings.groqApiKey.isNotBlank() ||
            settings.openaiApiKey.isNotBlank() ||
            settings.claudeApiKey.isNotBlank() ||
            settings.openRouterApiKey.isNotBlank() ||
            settings.nvidiaApiKey.isNotBlank() ||
            settings.mistralApiKey.isNotBlank() ||
            settings.customApiKey.isNotBlank() ||
            settings.enableLlm7 || settings.enablePollinations || settings.enableOvh

        if (!hasExplicitProviderKey && !hasAnyBackupKey) {
            return@withContext EmochiRepository.evaluateCharacterSignificance(candidateName, sceneContext)
        }

        val activeProvider = settings.selectedProvider.ifBlank { "gemini" }
        try {
            val res = managers.providerFallbackManager.executeUtilityRequest(
                settings = settings,
                systemPrompt = "Return ONLY JSON: {\"is_significant\":true,\"role\":\"...\",\"confidence\":0-100,\"status\":\"authority|peer|stranger|intimate\"}.",
                userMessage = "Character: $candidateName\nScene: $sceneContext",
                buildConfigGeminiKey = getBuildConfigKey(),
                maxTokens = 160,
                timeoutMs = 3000L
            )
            val raw = res.text.trim()
            if (raw.isBlank()) {
                recordClassificationFailure(activeProvider, "Error: Empty utility response")
                return@withContext EmochiRepository.evaluateCharacterSignificance(candidateName, sceneContext)
            }
            val cleaned = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            val start = cleaned.indexOf('{')
            val end = cleaned.lastIndexOf('}')
            val jsonStr = if (start >= 0 && end > start) cleaned.substring(start, end + 1) else cleaned
            val obj = JSONObject(jsonStr)
            val isSig = obj.optBoolean("is_significant", true)
            val role = obj.optString("role", "Yan Karakter").ifBlank { "Yan Karakter" }
            val conf = obj.optInt("confidence", 75).coerceIn(0, 100)
            val status = obj.optString("status", "").lowercase(Locale.ROOT)
            val mult = when (status) {
                "authority" -> 0.70
                "stranger" -> 0.85
                "peer" -> 1.05
                "intimate" -> 1.35
                else -> EmochiRepository.calculateCastMemberDifficultyMultiplier(role, candidateName, sceneContext)
            }
            Quadruple(isSig, role, conf, mult)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            recordClassificationFailure(activeProvider, e.message ?: "Error classifying character")
            EmochiRepository.evaluateCharacterSignificance(candidateName, sceneContext)
        }
    }

    suspend fun selectUtilityModelWithAi(
        providerKey: String,
        customProviderId: Long? = null,
        apiKeyOverride: String? = null
    ): ProviderFallbackManager.AiUtilityModelSelectionResult {
        val baseSettings = getOrCreateSettings()
        val settings = if (!apiKeyOverride.isNullOrBlank()) {
            when (providerKey.trim().lowercase(Locale.ROOT)) {
                "gemini" -> baseSettings.copy(customApiKey = apiKeyOverride)
                "groq" -> baseSettings.copy(groqApiKey = apiKeyOverride)
                "openai" -> baseSettings.copy(openaiApiKey = apiKeyOverride)
                "claude" -> baseSettings.copy(claudeApiKey = apiKeyOverride)
                "openrouter" -> baseSettings.copy(openRouterApiKey = apiKeyOverride)
                "nvidia" -> baseSettings.copy(nvidiaApiKey = apiKeyOverride)
                "mistral" -> baseSettings.copy(mistralApiKey = apiKeyOverride)
                else -> baseSettings
            }
        } else baseSettings

        val resolvedCustomId = customProviderId ?: if (providerKey.startsWith("custom_")) {
            providerKey.removePrefix("custom_").toLongOrNull()
        } else null
        val customEntity = resolvedCustomId?.let {
            try { db.customProviderDao().getProviderById(it) } catch (_: Exception) { null }
        }
        return managers.providerFallbackManager.selectUtilityModelWithAi(
            providerKey = providerKey,
            settings = settings,
            customEntity = customEntity,
            buildConfigGeminiKey = getBuildConfigKey()
        )
    }

    // --- System Prompt & AI Generation ---

    fun buildSystemPrompt(
        bot: BotEntity,
        settings: UserSettingsEntity,
        includeStyleGuide: Boolean = true,
        relevantFragments: List<MemoryFragmentEntity> = emptyList(),
        relevantEvents: List<MemoryEventEntity> = emptyList(),
        relevantFacts: List<MemoryFactEntity> = emptyList(),
        registeredEntities: List<EntityRegistryEntity> = emptyList(),
        recentCheckpoints: List<MemoryCheckpointEntity> = emptyList(),
        castMembers: List<CastMemberEntity> = emptyList(),
        starredAnchorMessages: List<MessageEntity> = emptyList(),
        lastMessageTimestamp: Long = 0L,
        totalMessageCount: Int = 0,
        compactMode: Boolean = false,
        recentSceneText: String = "",
        activeRoutineHint: String = "",
        activeRoutineDayName: String = "",
        characterEmotions: List<CharacterEmotionEntity> = emptyList(),
        modelContextWindowTokens: Int = 128_000,
        literaryFramingMode: Boolean = false,
        graphResolutionNote: String? = null,
        pendingReappraisals: List<PendingReappraisalEntity> = emptyList(),
        recentMilestones: List<MilestoneEntity> = emptyList(),
        explicitInSceneCastNames: Set<String> = emptySet(),
        userSubtextHint: String = "",
        latestUserMessage: String = "",
        isPureOocTurn: Boolean = false,
        sensitiveTriggerDirective: String = "",
        lorebookPromptBlock: String = "",
        deepRecallItems: List<String> = emptyList(),
        sagaSummaries: List<MemoryCheckpointEntity> = emptyList()
    ): String {
        val consistencyNote = memoryVaultCoordinator.pendingConsistencyNoteMap.remove(bot.id)
        val decayNote = memoryVaultCoordinator.pendingDecayNoteMap.remove(bot.id)
        return SystemPromptBuilder.build(
            SystemPromptBuilder.PromptBuildInput(
                bot = bot,
                settings = settings,
                includeStyleGuide = includeStyleGuide,
                relevantFragments = relevantFragments,
                relevantEvents = relevantEvents,
                relevantFacts = relevantFacts,
                registeredEntities = registeredEntities,
                recentCheckpoints = recentCheckpoints,
                castMembers = castMembers,
                starredAnchorMessages = starredAnchorMessages,
                recentSceneText = recentSceneText,
                activeRoutineHint = activeRoutineHint,
                activeRoutineDayName = activeRoutineDayName,
                characterEmotions = characterEmotions,
                consistencyNote = consistencyNote,
                decayNote = decayNote,
                lastMessageTimestamp = lastMessageTimestamp,
                totalMessageCount = totalMessageCount,
                modelContextWindowTokens = modelContextWindowTokens,
                compactMode = compactMode,
                literaryFramingMode = literaryFramingMode,
                graphResolutionNote = graphResolutionNote,
                pendingReappraisals = pendingReappraisals,
                recentMilestones = recentMilestones,
                explicitInSceneCastNames = explicitInSceneCastNames,
                userSubtextHint = userSubtextHint,
                latestUserMessage = latestUserMessage,
                isPureOocTurn = isPureOocTurn,
                sensitiveTriggerDirective = sensitiveTriggerDirective,
                lorebookPromptBlock = lorebookPromptBlock,
                deepRecallItems = deepRecallItems,
                sagaSummaries = sagaSummaries
            )
        )
    }

    suspend fun executeModelRequestWithFallback(
        model: String,
        settings: UserSettingsEntity,
        systemPrompt: String,
        messages: List<MessageEntity>,
        botId: String? = null
    ): ModelResponseResult {
        return managers.providerFallbackManager.executeWithFallback(
            model = model,
            settings = settings,
            systemPrompt = systemPrompt,
            messages = messages,
            buildConfigGeminiKey = getBuildConfigKey(),
            tools = MemoryToolRegistry.CENTRAL_TOOLS,
            executionMode = ProviderFallbackManager.ExecutionMode.NARRATIVE
        )
    }

    suspend fun resolveEffectiveModelForProvider(settings: UserSettingsEntity): String {
        val provider = settings.selectedProvider.lowercase(Locale.ROOT).trim()
        if (provider.startsWith("custom_")) {
            val cid = provider.removePrefix("custom_").toLongOrNull()
            if (cid != null) {
                val customModel = try {
                    db.customProviderDao().getProviderById(cid)?.modelName?.trim()
                } catch (_: Exception) {
                    null
                }
                if (!customModel.isNullOrBlank()) return customModel
            }
        }
        return EmochiRepository.getEffectiveModelForProvider(settings)
    }

    internal suspend fun prepareNarrativeTurnContext(
        bot: BotEntity,
        messages: List<MessageEntity>,
        literaryFramingMode: Boolean,
        extraSystemDirective: String = "",
        skipDynamicDifficultyUpdate: Boolean = false
    ): EmochiRepository.PreparedNarrativeTurn {
        val settings = getOrCreateSettings()
        val effectiveModel = resolveEffectiveModelForProvider(settings)
        val (updatedBot, contextMessages) = prepareContextAndSummarizeIfNeeded(bot, messages, effectiveModel)

        val castMembers = try { managers.castMemberManager.getCastMembersForBot(updatedBot.id) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        val activeCastNames = (listOf(updatedBot.userCharName, updatedBot.aiName, updatedBot.universeName) +
            castMembers.map { it.name }).filter { it.isNotBlank() }.distinct()
        val modelContextWindow = getModelContextLimit(effectiveModel)

        if (messages.size % 5 == 0 || updatedBot.storyDayCounter > 1L) {
            try {
                memoryVaultCoordinator.reapExpiredMemories(updatedBot.id, updatedBot.storyDayCounter, messages.size)
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
        }
        if (messages.size > 0 && messages.size % 12 == 0) {
            try {
                memoryVaultCoordinator.consolidateAndCleanBotMemories(updatedBot.id)
                managers.castMemberManager.auditAndCleanCastForBot(updatedBot.id)
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
        }

        val recentSceneText = contextMessages.takeLast(6).joinToString(" ") { it.text }
        val routineStoryDate = if (updatedBot.hasExplicitStoryDate) updatedBot.storyCalendarDate else ""
        val currentStoryDayKey = managers.worldStateManager.buildStoryDayKey(routineStoryDate, updatedBot.storyDayCounter)
        val activeRoutineDayName = managers.worldStateManager.resolveStoryDayName(routineStoryDate, updatedBot.storyDayCounter)
        val latestUserMessageText = contextMessages.lastOrNull { it.role == "user" }?.text.orEmpty()
        val lastBotSummaryText = contextMessages.lastOrNull { it.role == "assistant" }?.text.orEmpty().take(220)
        val previousStateJsonTone = emotionAndTimeCoordinator.lastDetectedUserToneMap.remove(updatedBot.id)

        // Section 4 & 6.1: Parallel read-only pre-turn preparation (RAG + Sentiment + Lorebook + Local Meta)
        val (
            ragBundle,
            sentimentResult,
            lorebookSelection,
            starredAnchors,
            activeRoutine,
            liveCharacterEmotions,
            recentMilestones
        ) = coroutineScope {
            val ragDeferred = async {
                managers.memoryRetrievalManager.retrieveCoPilotedContext(
                    bot = updatedBot,
                    recentMessages = contextMessages,
                    activeCastNames = activeCastNames,
                    apiKey = getBuildConfigKey(),
                    modelContextWindowTokens = modelContextWindow,
                    aiSelector = { ragSysPrompt, ragUserPrompt ->
                        callUtilityLlm(
                            settings = settings,
                            systemPrompt = ragSysPrompt,
                            userMessage = ragUserPrompt,
                            botId = updatedBot.id,
                            maxTokens = 180,
                            timeoutMs = 2400L
                        )
                    },
                    graphResolver = { userQuery ->
                        managers.worldStateManager.detectAndResolveGraphQuery(updatedBot.id, userQuery, castMembers)
                            ?.promptExplanation
                            ?.takeIf { it.isNotBlank() }
                    }
                )
            }
            val sentimentDeferred = async {
                UserSentimentAnalyzer.analyzeSentimentWithMicroAi(
                    userMessage = latestUserMessageText,
                    lastBotMessageSummary = lastBotSummaryText,
                    timeoutMs = 2500L,
                    utilityCaller = { sysP, usrP, maxTok ->
                        callUtilityLlm(
                            settings = settings,
                            systemPrompt = sysP,
                            userMessage = usrP,
                            botId = updatedBot.id,
                            maxTokens = maxTok,
                            timeoutMs = 2500L
                        )
                    }
                )
            }
            val lorebookDeferred = async {
                try {
                    lorebookManager.buildLorebookPromptBlockForBot(
                        botId = updatedBot.id,
                        recentMessages = contextMessages.takeLast(12).map { it.text },
                        compactMode = modelContextWindow <= 32_768
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    LorebookManager.SelectionResult(emptyList(), 0, "")
                }
            }
            val starredDeferred = async {
                try { getStarredMessages(updatedBot.id).takeLast(4) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            }
            val routineDeferred = async {
                try {
                    managers.worldStateManager.getActiveRoutineReminder(
                        botId = updatedBot.id,
                        currentStoryDate = routineStoryDate,
                        storyDayCounter = updatedBot.storyDayCounter,
                        sceneTimeOfDay = updatedBot.sceneTime
                    )
                } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
            }
            val emotionsDeferred = async {
                try { emotionDao.getEmotionsForBot(updatedBot.id) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            }
            val milestonesDeferred = async {
                try { db.milestoneDao().getRecentMilestonesForBot(updatedBot.id, limit = 3) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            }

            Tuple7(
                ragDeferred.await(),
                sentimentDeferred.await(),
                lorebookDeferred.await(),
                starredDeferred.await(),
                routineDeferred.await(),
                emotionsDeferred.await(),
                milestonesDeferred.await()
            )
        }

        if (ragBundle.facts.isNotEmpty()) {
            try {
                memoryVaultCoordinator.reinforceRecalledFacts(updatedBot.id, ragBundle.facts, updatedBot.storyDayCounter)
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
        }
        if (ragBundle.fragments.isNotEmpty()) {
            try {
                memoryVaultCoordinator.trackHiddenFragmentRecallsAndPromoteIfNeeded(
                    botId = updatedBot.id,
                    recalledFragments = ragBundle.fragments,
                    currentStoryDay = updatedBot.storyDayCounter,
                    currentMessageCount = messages.size
                )
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
        }

        val activeRoutineHint = activeRoutine?.routineDescription?.trim().orEmpty()
        var effectiveBot = updatedBot
        if (AppFeatureFlags.isDynamicDifficultyEnabled && !sentimentResult.isOocMeta && !skipDynamicDifficultyUpdate) {
            val turnCalib = when {
                sentimentResult.usedMicroAi -> DynamicDifficultyCalibrator.calibrateTurn(
                    bot = effectiveBot,
                    sentiment = sentimentResult
                )
                !previousStateJsonTone.isNullOrBlank() -> DynamicDifficultyCalibrator.calibrateFromStateJsonUserTone(
                    bot = effectiveBot,
                    uToneRaw = previousStateJsonTone
                )
                else -> null
            }
            if (turnCalib != null) {
                DynamicDifficultyCalibrator.recordLastCalibrationReason(effectiveBot.id, turnCalib.reason)
                if (abs(turnCalib.delta) > 0.005f) {
                    effectiveBot = effectiveBot.copy(baseAffectionDifficulty = turnCalib.newDifficulty.toDouble())
                    try {
                        botDao.insertOrUpdate(effectiveBot)
                    } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
                }
            }
        }

        // System #22: Live Sensitive Trigger evaluation & Story-Day Reappraisal expiration
        try {
            emotionAndTimeCoordinator.expireStaleReappraisals(
                botId = effectiveBot.id,
                currentStoryDay = effectiveBot.storyDayCounter,
                regulationCapacity = effectiveBot.emotionalRegulationCapacity
            )
        } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
        val triggerEval = try {
            emotionAndTimeCoordinator.evaluateSensitiveTriggersLive(
                bot = effectiveBot,
                userMessageText = latestUserMessageText,
                currentMessageIndex = messages.size,
                isOocMeta = sentimentResult.isOocMeta,
                createReappraisal = true
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            EmochiRepository.SensitiveTriggerEvaluation()
        }
        val activePendingReappraisals = try {
            pendingReappraisalDao.getActivePendingReappraisals(effectiveBot.id)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList()
        }

        val userSubtextHint = UserSentimentAnalyzer.buildSubtextPromptHint(sentimentResult)
        val baseSysPrompt = buildSystemPrompt(
            bot = effectiveBot,
            settings = settings,
            includeStyleGuide = true,
            relevantFragments = ragBundle.fragments,
            relevantEvents = ragBundle.events,
            relevantFacts = ragBundle.facts,
            recentCheckpoints = ragBundle.checkpoints,
            castMembers = castMembers,
            starredAnchorMessages = starredAnchors,
            lastMessageTimestamp = messages.dropLast(1).lastOrNull()?.timestamp ?: 0L,
            totalMessageCount = messages.size,
            recentSceneText = recentSceneText,
            activeRoutineHint = activeRoutineHint,
            activeRoutineDayName = activeRoutineDayName,
            characterEmotions = liveCharacterEmotions,
            modelContextWindowTokens = modelContextWindow,
            literaryFramingMode = literaryFramingMode,
            graphResolutionNote = ragBundle.graphResolutionNote,
            pendingReappraisals = activePendingReappraisals,
            recentMilestones = recentMilestones,
            explicitInSceneCastNames = emotionAndTimeCoordinator.getFreshActiveInSceneCast(effectiveBot.id, messages.size),
            userSubtextHint = userSubtextHint,
            latestUserMessage = latestUserMessageText,
            isPureOocTurn = sentimentResult.isOocMeta,
            sensitiveTriggerDirective = triggerEval.promptDirective,
            lorebookPromptBlock = lorebookSelection.promptBlock,
            deepRecallItems = ragBundle.deepRecallItems,
            sagaSummaries = ragBundle.sagaSummaries
        )

        val detectedMood = if (sentimentResult.usedMicroAi) sentimentResult.mood else UserSentimentAnalyzer.analyze(contextMessages)
        val moodHint = when {
            sentimentResult.isOocMeta -> ""
            effectiveBot.writingStyle.equals("chat", ignoreCase = true) -> UserSentimentAnalyzer.buildMoodHint(detectedMood)
            effectiveBot.mode == "personal" &&
                !effectiveBot.intensity.equals("intense", ignoreCase = true) &&
                (detectedMood == UserMood.NEGATIVE || detectedMood == UserMood.WITHDRAWN) ->
                UserSentimentAnalyzer.buildMoodHint(detectedMood)
            else -> ""
        }
        val rawDirectorRule = context?.let { BotDirectorNoteStore.loadRule(it, effectiveBot.id) }.orEmpty()
        val directorRule = PromptInjectionSanitizer.sanitizeDirective(rawDirectorRule)
        val recentAssistantTexts = contextMessages.filter { it.role == "assistant" }.takeLast(5).map { it.text }
        val repeatingPhrases = RepetitionDetector.detectLoopingPhrases(recentAssistantTexts)
        val extraDirectives = buildString {
            if (moodHint.isNotBlank()) append(moodHint)
            if (directorRule.isNotBlank()) {
                append("\n\n[ÖZEL YÖNETMEN KURALI — KESİNLİKLE UY]: ")
                append(directorRule)
            }
            if (repeatingPhrases.isNotEmpty()) {
                append("\n\n[TEKRAR ÖNLEME]: Son yanıtlarda tekrarlanan şu kalıpları bir daha kullanma, taze ve özgün ifadeler seç: ")
                append(repeatingPhrases.joinToString(", ") { "\"$it\"" })
            }
            if (extraSystemDirective.isNotBlank()) {
                append(extraSystemDirective)
            }
        }
        val sysPrompt = if (extraDirectives.isNotBlank()) baseSysPrompt + extraDirectives else baseSysPrompt

        // Token breakdown estimation (~3.6 chars per token for Turkish/mixed RP)
        val memoryChars = ragBundle.facts.sumOf { it.subject.length + it.key.length + it.value.length + 12 } +
            ragBundle.events.sumOf { it.description.length + 12 } +
            ragBundle.fragments.sumOf { it.content.length + 8 } +
            ragBundle.checkpoints.sumOf { it.summaryText.length + 12 } +
            ragBundle.sagaSummaries.sumOf { it.summaryText.length + 12 } +
            lorebookSelection.promptBlock.length +
            effectiveBot.pinnedMemory.length + effectiveBot.memoryNotes.length
        val estimatedMemoryTokens = (memoryChars / 3.6).toInt().coerceAtLeast(0)
        val totalSysTokens = (sysPrompt.length / 3.6).toInt().coerceAtLeast(1)
        val estimatedSystemTokens = (totalSysTokens - estimatedMemoryTokens).coerceAtLeast(totalSysTokens / 3)
        val estimatedMessagesTokens = (contextMessages.sumOf { it.text.length + 12 } / 3.6).toInt().coerceAtLeast(0)

        return EmochiRepository.PreparedNarrativeTurn(
            settings = settings,
            effectiveModel = effectiveModel,
            updatedBot = effectiveBot,
            contextMessages = contextMessages,
            sysPrompt = sysPrompt,
            ragRouteMode = ragBundle.routeMode,
            activeRoutine = activeRoutine,
            currentStoryDayKey = currentStoryDayKey,
            modelContextWindowTokens = modelContextWindow,
            estimatedSystemTokens = estimatedSystemTokens,
            estimatedMemoryTokens = estimatedMemoryTokens,
            estimatedMessagesTokens = estimatedMessagesTokens
        )
    }

    private data class Tuple7<A, B, C, D, E, F, G>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
        val fifth: E,
        val sixth: F,
        val seventh: G
    )

    private suspend fun finalizeNarrativeTurnResponse(
        prepared: EmochiRepository.PreparedNarrativeTurn,
        totalMessageCount: Int,
        response: ModelResponseResult
    ): AiReplyResult {
        val botId = prepared.updatedBot.id
        recordTokenUsage(botId, response.promptTokens, response.candidateTokens)

        val latestUserText = prepared.contextMessages.lastOrNull { it.role == "user" }?.text.orEmpty()
        val channelASummary = try {
            memoryVaultCoordinator.executeActiveMemoryToolCalls(
                botId = botId,
                responseText = response.text,
                toolCalls = response.toolCalls,
                explicitUserOverride = MemoryEngine.hasExplicitUserOverrideIntent(latestUserText)
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            EmochiRepository.MemoryCommitSummary()
        }

        emotionAndTimeCoordinator.lastUnlockedMilestoneMap.remove(botId)
        try {
            emotionAndTimeCoordinator.parseAndApplyEmotionUpdates(
                botId = botId,
                rawResponse = response.text,
                latestUserMessageText = latestUserText,
                deferNarrativeFallbackToUtilityAi = true
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {}
        val unlockedMilestone = emotionAndTimeCoordinator.lastUnlockedMilestoneMap.remove(botId)

        if (prepared.activeRoutine != null) {
            try {
                managers.worldStateManager.markRoutineMentioned(
                    routineId = prepared.activeRoutine.id,
                    storyDate = prepared.currentStoryDayKey,
                    botId = botId
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}
        }

        try {
            if (totalMessageCount > 0 && totalMessageCount % 25 == 0) {
                memoryVaultCoordinator.checkAndGenerateCheckpoint(botId, totalMessageCount, intervalMessages = 25)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {}

        val cleanedText = EmochiRepository.cleanEmotionTags(response.text)
            .ifBlank { com.example.util.ProtocolTagStripper.stripAllInternalProtocols(response.text).trim() }
        val finalIncomplete = response.isIncomplete ||
            ProviderFallbackManager.isMessageIncomplete(
                visibleText = cleanedText,
                finishReason = response.finishReason,
                streamInterrupted = false
            )
        return AiReplyResult(
            replyText = cleanedText,
            usedProvider = response.usedProvider,
            systemPromptSnapshot = prepared.sysPrompt,
            memoryCommitSummary = channelASummary,
            ragRouteMode = prepared.ragRouteMode,
            unlockedMilestone = unlockedMilestone,
            estimatedSystemTokens = prepared.estimatedSystemTokens,
            estimatedMemoryTokens = prepared.estimatedMemoryTokens,
            estimatedMessagesTokens = prepared.estimatedMessagesTokens,
            modelContextWindowTokens = prepared.modelContextWindowTokens,
            turnPromptTokens = response.promptTokens.toInt(),
            turnCandidateTokens = response.candidateTokens.toInt(),
            finishReason = response.finishReason,
            isIncomplete = finalIncomplete
        )
    }

    suspend fun generateAiReply(
        bot: BotEntity,
        messages: List<MessageEntity>,
        literaryFramingMode: Boolean = false
    ): AiReplyResult = withContext(Dispatchers.IO) {
        if (bot.id.startsWith("book_") || bot.mode == "book") {
            val bookReply = BookDeterministicReplyEngine.generate(
                bot = bot,
                messages = messages,
                storyProgressDao = storyProgressDao,
                loadAssetText = loadAssetText
            )
            return@withContext AiReplyResult(
                replyText = bookReply,
                usedProvider = "Interaktif Kitap Motoru",
                systemPromptSnapshot = "Book Mode (${bot.aiName.ifBlank { bot.universeName }})"
            )
        }

        val prepared = prepareNarrativeTurnContext(bot, messages, literaryFramingMode)
        val response = executeModelRequestWithFallback(
            model = prepared.effectiveModel,
            settings = prepared.settings,
            systemPrompt = prepared.sysPrompt,
            messages = prepared.contextMessages,
            botId = prepared.updatedBot.id
        )
        finalizeNarrativeTurnResponse(prepared, messages.size, response)
    }

    /**
     * Sistem #23: Gerçek Zamanlı SSE Streaming ile yanıt üretir.
     * `StreamingTextSanitizer` üzerinden 0-sızıntı temiz metni canlı olarak [onVisibleDelta] ile yayınlar;
     * akış tamamlandığında `[[STATE_JSON]]`, duygu, hafıza araçları, rutin ve kilometre taşlarını
     * tam olarak [generateAiReply] ile aynı biçimde işler.
     */
    suspend fun generateAiReplyStream(
        bot: BotEntity,
        messages: List<MessageEntity>,
        literaryFramingMode: Boolean = false,
        extraSystemDirective: String = "",
        skipDynamicDifficultyUpdate: Boolean = false,
        onVisibleDelta: suspend (visibleSnapshot: String, isThinking: Boolean) -> Unit,
        onFirstToken: () -> Unit = {},
        onResetVisibleStream: suspend () -> Unit = {}
    ): AiReplyResult = withContext(Dispatchers.IO) {
        if (bot.id.startsWith("book_") || bot.mode == "book") {
            val bookReply = BookDeterministicReplyEngine.generate(
                bot = bot,
                messages = messages,
                storyProgressDao = storyProgressDao,
                loadAssetText = loadAssetText
            )
            onFirstToken()
            onVisibleDelta(bookReply, false)
            return@withContext AiReplyResult(
                replyText = bookReply,
                usedProvider = "Interaktif Kitap Motoru",
                systemPromptSnapshot = "Book Mode (${bot.aiName.ifBlank { bot.universeName }})"
            )
        }

        val prepared = prepareNarrativeTurnContext(
            bot = bot,
            messages = messages,
            literaryFramingMode = literaryFramingMode,
            extraSystemDirective = extraSystemDirective,
            skipDynamicDifficultyUpdate = skipDynamicDifficultyUpdate
        )
        val streamResult = managers.providerFallbackManager.executeChatStream(
            model = prepared.effectiveModel,
            settings = prepared.settings,
            systemPrompt = prepared.sysPrompt,
            messages = prepared.contextMessages,
            buildConfigGeminiKey = getBuildConfigKey(),
            tools = MemoryToolRegistry.CENTRAL_TOOLS,
            customLengthHint = prepared.updatedBot.customLength,
            onVisibleDelta = onVisibleDelta,
            onFirstToken = onFirstToken,
            onResetVisibleStream = onResetVisibleStream
        )
        finalizeNarrativeTurnResponse(
            prepared,
            messages.size,
            streamResult.response.copy(
                finishReason = streamResult.finishReason.ifBlank { streamResult.response.finishReason },
                isIncomplete = streamResult.isIncomplete || streamResult.response.isIncomplete
            )
        )
    }

    suspend fun generateOpeningMessage(
        bot: BotEntity,
        forceRegenerate: Boolean = false,
        toneHint: String = ""
    ): String = withContext(Dispatchers.IO) {
        if (!forceRegenerate && bot.openingMessage.isNotBlank()) return@withContext bot.openingMessage
        val settings = getOrCreateSettings()
        val effectiveModel = resolveEffectiveModelForProvider(settings)
        val sysPrompt = buildSystemPrompt(bot, settings, compactMode = true)
        val trLocale = Locale.forLanguageTag("tr-TR")
        val toneInstruction = when (toneHint.trim().lowercase(trLocale)) {
            "dramatic", "dramatik & gerilimli" -> "Ton: Dramatik, yüksek gerilimli ve atmosferik olsun."
            "warm", "sıcak & samimi"           -> "Ton: Sıcak, samimi, yakın ve doğal hissettirsin."
            "mysterious", "gizemli & yavaş"    -> "Ton: Gizemli, yavaş tempolu, merak uyandıran ve edebi olsun."
            else -> if (toneHint.isNotBlank()) "Ton: $toneHint." else ""
        }
        val altInstruction = if (forceRegenerate && bot.openingMessage.isNotBlank()) {
            " Önceki taslaktaki cümleleri ve açılış kurgusunu tekrarlamadan tamamen taze, farklı bir açıdan alternatif bir açılış sahnesi yaz."
        } else ""
        val promptText = buildString {
            append("Senaryoya uygun etkileyici, karakterin sesini ve ortamın atmosferini hissettiren bir açılış sahnesi ve ilk diyaloğu Türkçe olarak yaz (en fazla 1200 karakter).")
            if (toneInstruction.isNotBlank()) {
                append(" ")
                append(toneInstruction)
            }
            if (altInstruction.isNotBlank()) {
                append(altInstruction)
            }
        }
        val initMsg = MessageEntity(
            id = "opening_gen_${System.currentTimeMillis()}",
            botId = bot.id,
            role = "user",
            text = promptText,
            timestamp = System.currentTimeMillis()
        )
        return@withContext try {
            val res = executeModelRequestWithFallback(effectiveModel, settings, sysPrompt, listOf(initMsg), bot.id)
            EmochiRepository.cleanEmotionTags(res.text).trim().ifBlank { "Gözlerini sana çevirdi ve hafifçe gülümsedi. \"Sonunda geldin.\"" }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            "Gözlerini sana çevirdi ve hafifçe gülümsedi. \"Sonunda geldin.\""
        }
    }

    suspend fun updateMemorySummaries(bot: BotEntity, messages: List<MessageEntity>) = withContext(Dispatchers.IO) {
        if (messages.size < 16) return@withContext
        val settings = getOrCreateSettings()
        val effectiveModel = resolveEffectiveModelForProvider(settings)
        try {
            prepareContextAndSummarizeIfNeeded(bot, messages, effectiveModel)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {}
    }

    /**
     * Single unified low-temperature (0.12) Utility Model gateway.
     * Always resolves cheap model via resolveUtilityModel() and attaches X-Emochi-Call-Type: utility
     * (stripped by EmochiApplication.createTemperatureInterceptor() before network transmission).
     */
    suspend fun callUtilityLlm(
        settings: UserSettingsEntity,
        systemPrompt: String,
        userMessage: String,
        botId: String = "",
        maxTokens: Int = 420,
        timeoutMs: Long = 5000L
    ): String = withContext(Dispatchers.IO) {
        utilityAiCoordinator.executeUtilityCall(
            onCircuitOpenFallback = { "" }
        ) {
            val res = try {
                managers.providerFallbackManager.executeUtilityRequest(
                    settings = settings,
                    systemPrompt = systemPrompt,
                    userMessage = userMessage,
                    buildConfigGeminiKey = getBuildConfigKey(),
                    maxTokens = maxTokens,
                    timeoutMs = timeoutMs
                )
            } catch (t: TimeoutCancellationException) {
                throw IOException("Utility LLM timeout after ${timeoutMs}ms", t)
            }
            if (botId.isNotBlank()) {
                recordTokenUsage(botId, res.promptTokens, res.candidateTokens)
            }
            res.text.trim()
        } ?: ""
    }

    suspend fun callLlmForAudit(
        settings: UserSettingsEntity,
        systemPrompt: String,
        userMessage: String,
        botId: String = ""
    ): String = callUtilityLlm(
        settings = settings,
        systemPrompt = systemPrompt,
        userMessage = userMessage,
        botId = botId,
        maxTokens = 420,
        timeoutMs = 5500L
    )

    // --- Provider Connection Tests ---

    suspend fun testLlm7Connection(): EmochiRepository.ProviderTestResult =
        managers.providerFallbackManager.testEndpointConnection(
            url = "https://api.llm7.io/v1/chat/completions",
            apiKey = "",
            modelName = "default",
            apiFormat = "openai",
            testTools = true
        )

    suspend fun testPollinationsConnection(modelName: String = "openai"): EmochiRepository.ProviderTestResult =
        managers.providerFallbackManager.testEndpointConnection(
            url = "https://text.pollinations.ai/openai/chat/completions",
            apiKey = "",
            modelName = modelName.ifBlank { "openai" },
            apiFormat = "openai",
            testTools = false
        )

    suspend fun testOvhConnection(modelName: String = "Meta-Llama-3_3-70B-Instruct"): EmochiRepository.ProviderTestResult =
        managers.providerFallbackManager.testEndpointConnection(
            url = "https://oai.endpoints.kepler.ai.cloud.ovh.net/v1/chat/completions",
            apiKey = "",
            modelName = modelName.ifBlank { "Meta-Llama-3_3-70B-Instruct" },
            apiFormat = "openai",
            testTools = false
        )

    suspend fun fetchModelsFromEndpoint(baseUrl: String, apiKey: String): List<String> =
        managers.providerFallbackManager.fetchModelsFromOpenAiCompatibleEndpoint(
            baseUrl = baseUrl,
            apiKey = apiKey
        )

    suspend fun fetchNvidiaModels(apiKey: String): List<String> =
        managers.providerFallbackManager.fetchModelsFromOpenAiCompatibleEndpoint(
            baseUrl = "https://integrate.api.nvidia.com/v1",
            apiKey = apiKey
        )

    suspend fun simulateNvidiaRateLimitTest(
        apiKey: String,
        modelName: String = "deepseek-ai/deepseek-v4-flash"
    ): EmochiRepository.ProviderTestResult = testNvidiaConnection(apiKey, modelName)

    suspend fun testCustomProviderConnection(
        baseUrl: String,
        apiKey: String,
        modelName: String,
        apiFormat: String = "openai"
    ): EmochiRepository.ProviderTestResult = managers.providerFallbackManager.testEndpointConnection(
        url = baseUrl,
        apiKey = apiKey,
        modelName = modelName,
        apiFormat = apiFormat,
        testTools = true
    )

    suspend fun testOpenRouterConnection(
        apiKey: String,
        modelName: String = "deepseek/deepseek-chat"
    ): EmochiRepository.ProviderTestResult = managers.providerFallbackManager.testEndpointConnection(
        url = "https://openrouter.ai/api/v1/chat/completions",
        apiKey = apiKey,
        modelName = modelName.ifBlank { "deepseek/deepseek-chat" },
        apiFormat = "openai",
        testTools = true
    )

    suspend fun testNvidiaConnection(
        apiKey: String,
        modelName: String = ""
    ): EmochiRepository.ProviderTestResult = managers.providerFallbackManager.testEndpointConnection(
        url = "https://integrate.api.nvidia.com/v1/chat/completions",
        apiKey = apiKey,
        modelName = modelName.ifBlank { "deepseek-ai/deepseek-v4-flash" },
        apiFormat = "openai",
        testTools = false
    )

    suspend fun testMistralConnection(
        apiKey: String,
        modelName: String = "mistral-large-latest"
    ): EmochiRepository.ProviderTestResult = managers.providerFallbackManager.testEndpointConnection(
        url = "https://api.mistral.ai/v1/chat/completions",
        apiKey = apiKey,
        modelName = modelName.ifBlank { "mistral-large-latest" },
        apiFormat = "openai",
        testTools = true
    )
}
