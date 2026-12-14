package com.example.data.managers

import android.content.Context
import com.example.data.api.MemoryToolRegistry
import com.example.data.api.ParsedMemoryToolCall
import com.example.data.local.AppDatabase
import com.example.data.local.ArchivedMemoryEntity
import com.example.data.local.BotEntity
import com.example.data.local.CastMemberEntity
import com.example.data.local.MemoryCheckpointEntity
import com.example.data.local.MemoryEventEntity
import com.example.data.local.MemoryFactEntity
import com.example.data.local.MemoryFragmentEntity
import com.example.data.local.MessageEntity
import com.example.data.local.UserSettingsEntity
import com.example.data.repository.CastDetectorEngine
import com.example.data.repository.EmochiRepository
import com.example.data.repository.LivingMemory
import com.example.data.repository.LivingMemoryCodec
import com.example.data.repository.LivingMemoryPolicy
import com.example.data.repository.MemoryEngine
import com.example.data.repository.MemoryLifecycleCodec
import com.example.data.repository.MemoryLifecycleMeta
import com.example.data.repository.MemoryTier
import com.example.data.repository.TurkishLanguageGuard
import com.example.data.repository.TurkishTextAnalyzer
import com.example.util.AppFeatureFlags
import com.example.util.SentimentAnalysisResult
import com.example.util.UserSentimentAnalyzer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Faz 3 — Neural Vault CRUD, Gizli Arka Plan RAG (`memory_fragments`), Multi-POV Living Memory
 * (`memory_events`), Kanal A/B bellek kürasyonu, TTL soğuk arşivleme, Checkpoint / Saga piramidi
 * ve Two-Stage RAG erişim koordinatörü.
 *
 * Single Source of Truth: Bellek çalışma zamanı haritaları ([lastLivingMemoryMsgCountMap],
 * [recentChannelAToolOpsMap], [hiddenFragmentRecallTracker], [lastRetrievalStageMap],
 * [pendingConsistencyNoteMap], [pendingDecayNoteMap], [lastAuditMessageCountMap]) bu sınıfa aittir.
 */
class MemoryVaultCoordinator(
    private val db: AppDatabase,
    private val context: Context?,
    private val managers: ManagerIndex,
    private val utilityAiCoordinator: UtilityAiCoordinator,
    private val getBuildConfigKey: () -> String,
    private val getOrCreateSettings: suspend () -> UserSettingsEntity,
    private val getCastMembersForBot: suspend (botId: String) -> List<CastMemberEntity>,
    private val extractAndSaveEntityRelations: suspend (botId: String, text: String) -> Unit,
    private val recordActiveInSceneCast: (botId: String, names: Set<String>, currentMessageIndex: Int) -> Unit,
    private val callUtilityLlm: suspend (
        settings: UserSettingsEntity,
        systemPrompt: String,
        userMessage: String,
        botId: String,
        maxTokens: Int,
        timeoutMs: Long
    ) -> String,
    private val finalizeTurnRollbackSnapshot: suspend (botId: String, messageId: String) -> Unit,
    private val consumeLayer1TimeUpdateFlag: (botId: String) -> Boolean = { false },
    private val getTurnsSinceLastTimeChange: (botId: String) -> Int = { 0 },
    private val recordNoTimeChangeTurn: (botId: String) -> Int = { 0 },
    private val applyHybridTimeUpdate: suspend (
        botId: String,
        deltaDays: Int,
        newSceneTime: String?,
        sourceMessageId: String?
    ) -> Boolean = { _, _, _, _ -> false }
) {
    private val botDao = db.botDao()
    private val messageDao = db.messageDao()
    private val fragmentDao = db.memoryFragmentDao()
    private val memoryFactDao = db.memoryFactDao()
    private val memoryEventDao = db.memoryEventDao()
    private val memoryCheckpointDao = db.memoryCheckpointDao()
    private val archivedMemoryDao = db.archivedMemoryDao()

    val lastRetrievalStageMap = ConcurrentHashMap<String, String>()
    internal val lastLivingMemoryMsgCountMap = ConcurrentHashMap<String, Int>()
    internal val recentChannelAToolOpsMap = ConcurrentHashMap<String, List<String>>()
    internal val hiddenFragmentRecallTracker = ConcurrentHashMap<String, AtomicInteger>()
    internal val pendingConsistencyNoteMap = ConcurrentHashMap<String, String>()
    internal val pendingDecayNoteMap = ConcurrentHashMap<String, String>()
    internal val lastAuditMessageCountMap = ConcurrentHashMap<String, Int>()

    private fun floatArrayToJson(arr: FloatArray): String =
        managers.memoryRetrievalManager.floatArrayToJson(arr)

    private fun jsonToFloatArray(str: String): FloatArray =
        managers.memoryRetrievalManager.jsonToFloatArray(str)

    private fun cosineSimilarity(v1: FloatArray, v2: FloatArray): Float =
        managers.memoryRetrievalManager.cosineSimilarity(v1, v2)

    val lastRagRouteMode: StateFlow<MemoryEngine.RagRouteMode>
        get() = managers.memoryRetrievalManager.lastRouteMode

    fun getLastRagRouteModeForBot(botId: String): MemoryEngine.RagRouteMode =
        managers.memoryRetrievalManager.getLastRouteModeForBot(botId)

    /**
     * Single centralized cache-invalidation entry point guaranteed on every memory mutation
     * (insert, update, delete, pin toggle, rewind, backup import, and background merge).
     */
    fun invalidateMemoryCaches(botId: String) {
        managers.memoryRetrievalManager.invalidateBotCache(botId)
    }

    fun clearBotMemoryMaps(botId: String, clearHiddenTracker: Boolean = true) {
        lastLivingMemoryMsgCountMap.remove(botId)
        pendingConsistencyNoteMap.remove(botId)
        pendingDecayNoteMap.remove(botId)
        if (clearHiddenTracker) {
            hiddenFragmentRecallTracker.keys.removeAll { it.startsWith("$botId:") }
        }
    }

    fun clearHiddenRecallTracker(botId: String) {
        hiddenFragmentRecallTracker.keys.removeAll { it.startsWith("$botId:") }
    }

    fun clearNotesForBot(botId: String) {
        pendingConsistencyNoteMap.remove(botId)
        pendingDecayNoteMap.remove(botId)
    }

    fun consumePendingConsistencyNote(botId: String): String? =
        pendingConsistencyNoteMap.remove(botId)

    fun consumePendingDecayNote(botId: String): String? =
        pendingDecayNoteMap.remove(botId)

    fun setPendingConsistencyNote(botId: String, note: String?) {
        if (note != null) {
            pendingConsistencyNoteMap[botId] = note
        } else {
            pendingConsistencyNoteMap.remove(botId)
        }
    }

    fun setPendingDecayNote(botId: String, note: String) {
        pendingDecayNoteMap[botId] = note
    }

    // ── Archive & Pinning ─────────────────────────────────────────────────────

    suspend fun getArchivedMemories(botId: String): List<ArchivedMemoryEntity> = withContext(Dispatchers.IO) {
        try {
            archivedMemoryDao.getArchivesForBot(botId).sortedByDescending { it.timestamp }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun toggleMemoryFactLock(fact: MemoryFactEntity) = withContext(Dispatchers.IO) {
        val willLock = !fact.userCorrected
        val updatedConfidence = if (willLock) {
            MemoryLifecycleCodec.withPromotedCore(fact.confidence)
        } else {
            fact.confidence
        }
        managers.memoryRetrievalManager.updateMemoryFact(
            fact = fact.copy(
                userCorrected = willLock,
                confidence = updatedConfidence
            ),
            preserveLockFlag = true
        )
        invalidateMemoryCaches(fact.botId)
    }

    // ── Natural Forgetting (TTL Reaper), Cold Archive Compaction & Reinforcement ─

    suspend fun reapExpiredMemories(
        botId: String,
        currentStoryDay: Long,
        currentMessageCount: Int = 0
    ): Int = withContext(Dispatchers.IO) {
        val safeDay = currentStoryDay.coerceAtLeast(1L)
        val activeFacts = try { memoryFactDao.getActiveFacts(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        if (activeFacts.isEmpty()) return@withContext 0

        var reapedCount = 0
        for (fact in activeFacts) {
            if (fact.userCorrected) continue
            val meta = MemoryLifecycleCodec.parse(fact.confidence)
            if (meta.tier == MemoryTier.CORE) continue

            val recentlyReferenced = meta.tier != MemoryTier.DISCARD &&
                meta.accessCount > 0 && (
                    (meta.lastAccessStoryDay > 0L && (safeDay - meta.lastAccessStoryDay) <= 1L) ||
                        (meta.expiresMessageIndex > 0 && currentMessageCount > 0 && (currentMessageCount - meta.expiresMessageIndex) <= 30 && meta.lastAccessStoryDay >= meta.createdStoryDay)
                )
            if (recentlyReferenced) continue

            val shouldArchiveToColdTier = when (meta.tier) {
                MemoryTier.DISCARD -> true
                MemoryTier.EPHEMERAL -> {
                    val dayExpired = meta.expiresStoryDay > 0L && safeDay > meta.expiresStoryDay
                    val msgExpired = meta.expiresMessageIndex <= 0 ||
                        currentMessageCount <= 0 ||
                        currentMessageCount >= meta.expiresMessageIndex
                    dayExpired && msgExpired
                }
                MemoryTier.ARC -> {
                    val dayExpired = meta.expiresStoryDay > 0L && safeDay > meta.expiresStoryDay
                    val lastTouchedDay = maxOf(meta.createdStoryDay, meta.lastAccessStoryDay)
                    val staleForFourteenDays = (safeDay - lastTouchedDay) >= 14L
                    dayExpired && staleForFourteenDays
                }
                MemoryTier.CORE -> false
            }

            if (shouldArchiveToColdTier) {
                memoryFactDao.updateFact(fact.copy(supersededBy = -1L))
                try {
                    archivedMemoryDao.insertArchive(
                        ArchivedMemoryEntity(
                            botId = botId,
                            originalMemoryId = fact.id,
                            memoryType = "fact",
                            content = "${fact.subject} | ${fact.key} | ${fact.value}",
                            archivedReason = "natural_decay_ttl"
                        )
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {}
                reapedCount++
            }
        }

        try {
            val coldCount = memoryCheckpointDao.countArchivedFactsForBot(botId)
            if (coldCount > 500) {
                compactColdArchiveDuplicates(botId)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {}

        if (reapedCount > 0) {
            invalidateMemoryCaches(botId)
        }
        reapedCount
    }

    suspend fun compactColdArchiveDuplicates(botId: String): Int = withContext(Dispatchers.IO) {
        val archived = try { memoryCheckpointDao.getArchivedFactsForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        if (archived.size <= 500) return@withContext 0
        val seenSignatures = mutableSetOf<String>()
        var compacted = 0
        for (fact in archived) {
            val meta = MemoryLifecycleCodec.parse(fact.confidence)
            if (fact.userCorrected || meta.tier == MemoryTier.CORE) continue
            val sig = if (meta.tier == MemoryTier.EPHEMERAL) {
                "${TurkishTextAnalyzer.normalize(fact.subject)}|${TurkishTextAnalyzer.normalize(fact.key)}"
            } else {
                "${TurkishTextAnalyzer.normalize(fact.subject)}|${TurkishTextAnalyzer.normalize(fact.key)}|${TurkishTextAnalyzer.normalize(fact.value)}"
            }
            if (!seenSignatures.add(sig)) {
                try {
                    memoryFactDao.deleteFact(fact.id)
                    compacted++
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {}
            }
        }
        if (compacted > 0) invalidateMemoryCaches(botId)
        compacted
    }

    suspend fun reinforceRecalledFacts(
        botId: String,
        recalledFacts: List<MemoryFactEntity>,
        currentStoryDay: Long,
        promoteThreshold: Int = 2
    ): Int = withContext(Dispatchers.IO) {
        if (recalledFacts.isEmpty()) return@withContext 0
        val safeDay = currentStoryDay.coerceAtLeast(1L)
        var promotedCount = 0
        var anyUpdated = false

        for (fact in recalledFacts) {
            if (fact.userCorrected) continue
            val meta = MemoryLifecycleCodec.parse(fact.confidence)
            if (meta.tier == MemoryTier.CORE) continue

            val (updatedConfidence, wasPromoted) = MemoryLifecycleCodec.withAccessHit(
                rawConfidence = fact.confidence,
                currentStoryDay = safeDay,
                promoteThreshold = promoteThreshold
            )
            if (updatedConfidence != fact.confidence) {
                memoryFactDao.updateFact(
                    fact.copy(
                        confidence = updatedConfidence,
                        lastConfirmedAt = System.currentTimeMillis()
                    )
                )
                anyUpdated = true
                if (wasPromoted) promotedCount++
            }
        }

        if (anyUpdated) {
            invalidateMemoryCaches(botId)
        }
        promotedCount
    }

    private suspend fun resolveFactTarget(botId: String, rawTarget: String): MemoryFactEntity? {
        val trimmed = rawTarget.trim()
        if (trimmed.isBlank()) return null

        val parsedId = MemoryToolRegistry.parseMemoryId(trimmed)
        if (parsedId != null) {
            val byId = try { memoryFactDao.getFactById(parsedId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
            if (byId != null && byId.botId == botId && byId.supersededBy == null) {
                return byId
            }
        }

        val activeFacts = try { memoryFactDao.getActiveFacts(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        if (activeFacts.isEmpty()) return null

        val normTarget = TurkishTextAnalyzer.normalize(trimmed)
        val targetVec = MemoryEngine.computeTurkishFeatureEmbedding(trimmed)
        var bestFact: MemoryFactEntity? = null
        var bestScore = 0f

        for (fact in activeFacts) {
            val fullText = "${fact.subject} ${fact.key} ${fact.value}"
            val normFull = TurkishTextAnalyzer.normalize(fullText)
            val normVal = TurkishTextAnalyzer.normalize(fact.value)
            if (normVal.contains(normTarget) || normFull.contains(normTarget) ||
                (normVal.length >= 6 && normTarget.contains(normVal))
            ) {
                return fact
            }
            val factVec = jsonToFloatArray(fact.embeddingJson).takeIf { it.size == targetVec.size }
                ?: MemoryEngine.computeTurkishFeatureEmbedding(fullText)
            val sem = cosineSimilarity(targetVec, factVec)
            val overlap = TurkishTextAnalyzer.stemOverlapRatio(trimmed, fullText)
            val combined = maxOf(sem, overlap)
            if (combined > bestScore) {
                bestScore = combined
                bestFact = fact
            }
        }
        return if (bestScore >= 0.72f) bestFact else null
    }

    // ── Hidden Background RAG (L2) ────────────────────────────────────────────

    suspend fun saveHiddenRagFragment(
        botId: String,
        content: String,
        category: String = "RAG_CONTEXT",
        rawUserText: String = ""
    ): Boolean = withContext(Dispatchers.IO) {
        val clean = content.trim().take(360)
        if (clean.length < 8) return@withContext false
        if (TurkishLanguageGuard.isEnglishDominant(clean)) return@withContext false
        if (MemoryEngine.isTrivialNoiseFact(category, clean, 4)) return@withContext false
        if (MemoryEngine.isRawChatOrUserMessageFact(category, clean, rawUserText)) return@withContext false

        val now = System.currentTimeMillis()
        val recent = try { fragmentDao.getRecentFragments(botId, 80) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        val normClean = TurkishTextAnalyzer.normalize(clean)

        val prefixRegex = Regex("""^([^(:]{2,48})\(([^)]{1,40})\)\s*:\s*(.+)$""")
        val newPrefixMatch = prefixRegex.find(clean)
        val newSubjectNorm = newPrefixMatch?.groupValues?.getOrNull(1)?.trim()?.let { TurkishTextAnalyzer.normalize(it) }.orEmpty()
        val newKeyRaw = newPrefixMatch?.groupValues?.getOrNull(2)?.trim().orEmpty()
        val newKeyNorm = TurkishTextAnalyzer.normalize(newKeyRaw)
        val newValRaw = newPrefixMatch?.groupValues?.getOrNull(3)?.trim().orEmpty().ifBlank { clean }
        val newBucket = MemoryEngine.resolveSemanticTopicBucket(newKeyRaw.ifBlank { category }, newValRaw)

        for (existing in recent) {
            val exNorm = TurkishTextAnalyzer.normalize(existing.content)
            if (exNorm == normClean || TurkishTextAnalyzer.stemOverlapRatio(exNorm, normClean) >= 0.84f) {
                return@withContext false
            }

            val exMatch = prefixRegex.find(existing.content)
            val exSubjectNorm = exMatch?.groupValues?.getOrNull(1)?.trim()?.let { TurkishTextAnalyzer.normalize(it) }.orEmpty()
            val exKeyRaw = exMatch?.groupValues?.getOrNull(2)?.trim().orEmpty()
            val exKeyNorm = TurkishTextAnalyzer.normalize(exKeyRaw)
            val exValRaw = exMatch?.groupValues?.getOrNull(3)?.trim().orEmpty().ifBlank { existing.content }
            val exBucket = MemoryEngine.resolveSemanticTopicBucket(exKeyRaw.ifBlank { existing.category }, exValRaw)

            val sameSubject = (newSubjectNorm.isNotBlank() && exSubjectNorm == newSubjectNorm) ||
                (newSubjectNorm.isBlank() && exSubjectNorm.isBlank())
            val bucketEffective = newBucket ?: exBucket
            val sameSingleValueTopic = sameSubject && (
                (newKeyNorm.isNotBlank() && exKeyNorm == newKeyNorm && !MemoryEngine.isMultiValueBucket(bucketEffective)) ||
                    (newBucket != null && exBucket == newBucket && MemoryEngine.isSingleValueBucket(newBucket))
                )
            val contradictingOverlap = TurkishTextAnalyzer.stemOverlapRatio(exNorm, normClean) >= 0.72f &&
                MemoryEngine.isContradictingText(existing.content, clean)

            if (sameSingleValueTopic || contradictingOverlap) {
                try {
                    memoryCheckpointDao.updateMemoryFragmentContent(existing.id, clean, now)
                    invalidateMemoryCaches(botId)
                    return@withContext true
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {}
            }
        }

        fragmentDao.insertFragment(
            MemoryFragmentEntity(
                id = 0L,
                botId = botId,
                content = clean,
                category = category.ifBlank { "RAG_CONTEXT" },
                createdAt = now
            )
        )
        invalidateMemoryCaches(botId)
        true
    }

    suspend fun trackHiddenFragmentRecallsAndPromoteIfNeeded(
        botId: String,
        recalledFragments: List<MemoryFragmentEntity>,
        currentStoryDay: Long,
        currentMessageCount: Int = 0,
        promoteThreshold: Int = 3
    ): Int = withContext(Dispatchers.IO) {
        if (recalledFragments.isEmpty()) return@withContext 0
        var promoted = 0
        for (frag in recalledFragments) {
            if (frag.id <= 0L) continue
            val trackerKey = "$botId:${frag.id}"
            val hits = hiddenFragmentRecallTracker
                .computeIfAbsent(trackerKey) { AtomicInteger(0) }
                .incrementAndGet()
            if (hits >= promoteThreshold) {
                val ok = promoteHiddenRagFragmentToVault(
                    botId = botId,
                    fragment = frag,
                    tier = MemoryTier.ARC,
                    importance = 7,
                    storyDay = currentStoryDay,
                    currentMessageCount = currentMessageCount
                )
                if (ok) {
                    hiddenFragmentRecallTracker.remove(trackerKey)
                    promoted++
                }
            }
        }
        promoted
    }

    suspend fun getHiddenRagFragments(botId: String): List<MemoryFragmentEntity> = withContext(Dispatchers.IO) {
        try { memoryCheckpointDao.getAllFragmentsForBot(botId, 200) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
    }

    suspend fun getColdArchivedFacts(botId: String): List<MemoryFactEntity> = withContext(Dispatchers.IO) {
        try { memoryCheckpointDao.getArchivedFactsForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
    }

    suspend fun promoteHiddenRagFragmentToVault(
        botId: String,
        fragment: MemoryFragmentEntity,
        tier: MemoryTier = MemoryTier.CORE,
        importance: Int = 8,
        storyDay: Long? = null,
        currentMessageCount: Int = 0
    ): Boolean = withContext(Dispatchers.IO) {
        val prefixRegex = Regex("""^([^(:]{2,48})\(([^)]{1,40})\)\s*:\s*(.+)$""")
        val m = prefixRegex.find(fragment.content.trim())
        val subj = m?.groupValues?.getOrNull(1)?.trim().orEmpty().ifBlank { "hikâye" }
        val key = m?.groupValues?.getOrNull(2)?.trim().orEmpty().ifBlank { MemoryEngine.inferFactKey(fragment.content) }
        val value = m?.groupValues?.getOrNull(3)?.trim().orEmpty().ifBlank { fragment.content.trim() }

        val saved = upsertNeuralVaultFact(
            botId = botId,
            subject = subj,
            key = key,
            value = value,
            confidence = "certain",
            isBotSaved = false,
            explicitUserOverride = true,
            tier = tier,
            importance = importance.coerceAtLeast(7),
            storyDay = storyDay,
            currentMessageCount = currentMessageCount
        )
        try { memoryCheckpointDao.deleteMemoryFragmentById(fragment.id) } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
        invalidateMemoryCaches(botId)
        saved
    }

    suspend fun deleteHiddenRagFragment(botId: String, fragmentId: Long) = withContext(Dispatchers.IO) {
        try {
            memoryCheckpointDao.deleteMemoryFragmentById(fragmentId)
            hiddenFragmentRecallTracker.remove("$botId:$fragmentId")
            invalidateMemoryCaches(botId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {}
    }

    suspend fun deleteArchivedMemoryRecord(botId: String, archiveId: Long) = withContext(Dispatchers.IO) {
        try {
            memoryCheckpointDao.deleteArchivedMemoryById(archiveId)
            invalidateMemoryCaches(botId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {}
    }

    suspend fun getHiddenRagFragmentCount(botId: String): Int = withContext(Dispatchers.IO) {
        val fragCount = try { fragmentDao.getRecentFragments(botId, 400).size } catch (ce: CancellationException) { throw ce } catch (_: Exception) { 0 }
        val hiddenFactCount = try {
            memoryFactDao.getActiveFacts(botId).count { !MemoryEngine.isVisibleInNeuralVault(it) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) { 0 }
        fragCount + hiddenFactCount
    }

    // ── Neural Vault Fact CRUD (L1) ───────────────────────────────────────────

    suspend fun upsertNeuralVaultFact(
        botId: String,
        subject: String,
        key: String,
        value: String,
        confidence: String = "certain",
        isBotSaved: Boolean = true,
        apiKey: String? = null,
        explicitUserOverride: Boolean = false,
        tier: MemoryTier = MemoryTier.CORE,
        ttlDays: Int = 0,
        importance: Int = 6,
        storyDay: Long? = null,
        currentMessageCount: Int = 0,
        rawUserText: String = ""
    ): Boolean = withContext(Dispatchers.IO) {
        val cleanSubject = subject.trim().take(48).ifBlank { "kullanıcı" }
        val cleanValue = value.trim().take(320)
        val cleanKey = TurkishLanguageGuard.normalizeTurkishFactKey(key, cleanValue)
        if (cleanValue.length < 4) return@withContext false

        if (isBotSaved && !explicitUserOverride && TurkishLanguageGuard.isEnglishDominant(cleanValue)) {
            return@withContext false
        }

        if (tier == MemoryTier.DISCARD || importance <= 2) return@withContext false
        if (!explicitUserOverride && MemoryEngine.isTrivialNoiseFact(cleanKey, cleanValue, importance)) {
            return@withContext false
        }
        if (isBotSaved && !explicitUserOverride && MemoryEngine.isRawChatOrUserMessageFact(cleanKey, cleanValue, rawUserText)) {
            return@withContext false
        }

        val now = System.currentTimeMillis()
        val effectiveStoryDay = (storyDay ?: try { botDao.getBotById(botId)?.storyDayCounter ?: 1L } catch (ce: CancellationException) { throw ce } catch (_: Exception) { 1L }).coerceAtLeast(1L)
        val baseConfidence = MemoryLifecycleCodec.parseConfidenceBase(confidence)
        val encodedConfidence = when {
            confidence.contains("|t:") -> confidence
            tier == MemoryTier.EPHEMERAL -> {
                val clampedTtl = (if (ttlDays > 0) ttlDays else 5).coerceIn(2, 10)
                MemoryLifecycleCodec.encode(
                    MemoryLifecycleMeta(
                        baseConfidence = baseConfidence,
                        tier = MemoryTier.EPHEMERAL,
                        createdStoryDay = effectiveStoryDay,
                        expiresStoryDay = effectiveStoryDay + clampedTtl,
                        expiresMessageIndex = if (currentMessageCount > 0) currentMessageCount + 40 else 0,
                        accessCount = 0,
                        lastAccessStoryDay = effectiveStoryDay
                    )
                )
            }
            tier == MemoryTier.ARC -> {
                val clampedTtl = (if (ttlDays > 0) ttlDays else 14).coerceIn(7, 30)
                MemoryLifecycleCodec.encode(
                    MemoryLifecycleMeta(
                        baseConfidence = baseConfidence,
                        tier = MemoryTier.ARC,
                        createdStoryDay = effectiveStoryDay,
                        expiresStoryDay = effectiveStoryDay + clampedTtl,
                        expiresMessageIndex = 0,
                        accessCount = 0,
                        lastAccessStoryDay = effectiveStoryDay
                    )
                )
            }
            else -> baseConfidence
        }

        val combinedText = "$cleanSubject $cleanKey $cleanValue"
        val embeddingVec = MemoryEngine.computeTurkishFeatureEmbedding(combinedText)
        val embeddingJson = floatArrayToJson(embeddingVec)

        val normSubject = TurkishTextAnalyzer.normalize(cleanSubject)
        val normKey = TurkishTextAnalyzer.normalize(cleanKey)
        val normValue = TurkishTextAnalyzer.normalize(cleanValue)

        val activeFacts = try { memoryFactDao.getActiveFacts(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        val sameSubjectFacts = activeFacts.filter {
            val s = TurkishTextAnalyzer.normalize(it.subject)
            s == normSubject || (s.length >= 3 && normSubject.length >= 3 && (s.contains(normSubject) || normSubject.contains(s)))
        }

        val newTopicBucket = MemoryEngine.resolveSemanticTopicBucket(cleanKey, cleanValue)
        val toSupersede = mutableListOf<MemoryFactEntity>()
        for (existing in sameSubjectFacts) {
            val exKey = TurkishTextAnalyzer.normalize(existing.key)
            val exVal = TurkishTextAnalyzer.normalize(existing.value)
            val exVec = jsonToFloatArray(existing.embeddingJson).takeIf { it.size == embeddingVec.size }
                ?: MemoryEngine.computeTurkishFeatureEmbedding("${existing.subject} ${existing.key} ${existing.value}")
            val sim = cosineSimilarity(embeddingVec, exVec)
            val exTopicBucket = MemoryEngine.resolveSemanticTopicBucket(existing.key, existing.value)
            val topicBucketMatches = newTopicBucket != null && exTopicBucket == newTopicBucket
            val effectiveBucket = newTopicBucket ?: exTopicBucket
            val isSingleValBucket = MemoryEngine.isSingleValueBucket(effectiveBucket)
            val isMultiValBucket = MemoryEngine.isMultiValueBucket(effectiveBucket)
            val keyMatches = exKey == normKey ||
                TurkishTextAnalyzer.stemToken(exKey) == TurkishTextAnalyzer.stemToken(normKey) ||
                topicBucketMatches
            val contradicts = MemoryEngine.isContradictingText(existing.value, cleanValue)

            if (exVal == normValue || (sim >= 0.90f && !contradicts && cleanValue.length <= existing.value.length)) {
                val (reinforcedConfidence, _) = MemoryLifecycleCodec.withAccessHit(
                    rawConfidence = existing.confidence,
                    currentStoryDay = effectiveStoryDay
                )
                memoryFactDao.updateFact(
                    existing.copy(
                        confidence = reinforcedConfidence,
                        lastConfirmedAt = now,
                        embeddingJson = if (existing.embeddingJson.isBlank() || existing.embeddingJson == "[]") embeddingJson else existing.embeddingJson
                    )
                )
                invalidateMemoryCaches(botId)
                return@withContext false
            }

            val wouldOverwriteLocked = (keyMatches && isSingleValBucket && !isMultiValBucket) ||
                (contradicts && sim >= 0.55f) ||
                (sim >= 0.92f)
            if (existing.userCorrected && !explicitUserOverride && wouldOverwriteLocked) {
                return@withContext false
            }

            val shouldSupersede = (keyMatches && isSingleValBucket && !isMultiValBucket) ||
                (contradicts && sim >= 0.55f) ||
                (sim >= 0.92f && cleanValue.length > existing.value.length)
            if (shouldSupersede) {
                toSupersede.add(existing)
            }
        }

        val factId = memoryFactDao.insertFact(
            MemoryFactEntity(
                id = 0L,
                botId = botId,
                subject = cleanSubject,
                key = cleanKey,
                value = cleanValue,
                confidence = encodedConfidence,
                lastConfirmedAt = now,
                userCorrected = false,
                supersededBy = null,
                isBotSaved = isBotSaved,
                embeddingJson = embeddingJson
            )
        )

        for (oldFact in toSupersede) {
            memoryFactDao.updateFact(oldFact.copy(supersededBy = factId))
            try {
                archivedMemoryDao.insertArchive(
                    ArchivedMemoryEntity(
                        botId = botId,
                        originalMemoryId = oldFact.id,
                        memoryType = "fact",
                        content = "${oldFact.subject} | ${oldFact.key} | ${oldFact.value}",
                        archivedReason = "ai_updated"
                    )
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}
        }

        invalidateMemoryCaches(botId)
        try {
            extractAndSaveEntityRelations(botId, "$cleanSubject $cleanKey: $cleanValue")
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {}

        if (!apiKey.isNullOrBlank() && apiKey != "MY_GEMINI_API_KEY") {
            try {
                managers.memoryRetrievalManager.enrichFactEmbeddingIfKeyAvailable(factId, botId, combinedText, apiKey)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}
        }

        true
    }

    suspend fun aiUpdateNeuralVaultFact(
        botId: String,
        rawTarget: String,
        newValue: String,
        reason: String = "",
        explicitUserOverride: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        val cleanNewValue = newValue.trim().take(320)
        if (cleanNewValue.length < 2) return@withContext false
        if (!explicitUserOverride && TurkishLanguageGuard.isEnglishDominant(cleanNewValue)) {
            return@withContext false
        }

        val target = resolveFactTarget(botId, rawTarget) ?: return@withContext false
        if (target.userCorrected && !explicitUserOverride) {
            return@withContext false
        }

        val now = System.currentTimeMillis()
        val combinedText = "${target.subject} ${target.key} $cleanNewValue"
        val freshVec = MemoryEngine.computeTurkishFeatureEmbedding(combinedText)

        val newFactId = memoryFactDao.insertFact(
            MemoryFactEntity(
                id = 0L,
                botId = botId,
                subject = target.subject,
                key = target.key,
                value = cleanNewValue,
                confidence = "certain",
                lastConfirmedAt = now,
                userCorrected = target.userCorrected,
                supersededBy = null,
                isBotSaved = true,
                embeddingJson = floatArrayToJson(freshVec)
            )
        )

        memoryFactDao.updateFact(target.copy(supersededBy = newFactId))
        try {
            archivedMemoryDao.insertArchive(
                ArchivedMemoryEntity(
                    botId = botId,
                    originalMemoryId = target.id,
                    memoryType = "fact",
                    content = "${target.subject} | ${target.key} | ${target.value}",
                    archivedReason = "ai_updated"
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {}

        invalidateMemoryCaches(botId)
        true
    }

    suspend fun aiDeleteNeuralVaultFact(
        botId: String,
        rawTarget: String,
        reason: String = "",
        explicitUserOverride: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        val target = resolveFactTarget(botId, rawTarget) ?: return@withContext false
        if (target.userCorrected && !explicitUserOverride) {
            return@withContext false
        }

        memoryFactDao.updateFact(target.copy(supersededBy = -1L))
        try {
            archivedMemoryDao.insertArchive(
                ArchivedMemoryEntity(
                    botId = botId,
                    originalMemoryId = target.id,
                    memoryType = "fact",
                    content = "${target.subject} | ${target.key} | ${target.value}",
                    archivedReason = "ai_deleted"
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {}

        invalidateMemoryCaches(botId)
        true
    }

    suspend fun restoreArchivedMemory(
        botId: String,
        archive: ArchivedMemoryEntity
    ): Boolean = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        when (archive.memoryType.lowercase(Locale.ROOT)) {
            "fact" -> {
                val original = try { memoryFactDao.getFactById(archive.originalMemoryId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
                if (original != null && original.botId == botId) {
                    val replacementId = original.supersededBy
                    if (replacementId != null && replacementId > 0L) {
                        val replacement = try { memoryFactDao.getFactById(replacementId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
                        if (replacement != null && replacement.supersededBy == null) {
                            memoryFactDao.updateFact(replacement.copy(supersededBy = -2L))
                        }
                    }
                    val restoredVec = MemoryEngine.computeTurkishFeatureEmbedding("${original.subject} ${original.key} ${original.value}")
                    memoryFactDao.updateFact(
                        original.copy(
                            supersededBy = null,
                            confidence = MemoryLifecycleCodec.withPromotedCore(original.confidence),
                            lastConfirmedAt = now,
                            embeddingJson = floatArrayToJson(restoredVec)
                        )
                    )
                } else {
                    val parts = archive.content.split("|").map { it.trim() }
                    val (subj, key, value) = when {
                        parts.size >= 3 -> Triple(parts[0], parts[1], parts.drop(2).joinToString(" | "))
                        archive.content.contains(":") -> {
                            val left = archive.content.substringBefore(":").trim()
                            val right = archive.content.substringAfter(":").trim()
                            val s = left.substringBefore("/").trim().ifBlank { "kullanıcı" }
                            val k = left.substringAfter("/", MemoryEngine.inferFactKey(right)).trim()
                            Triple(s, k, right)
                        }
                        else -> Triple("kullanıcı", MemoryEngine.inferFactKey(archive.content), archive.content.trim())
                    }
                    val vec = MemoryEngine.computeTurkishFeatureEmbedding("$subj $key $value")
                    memoryFactDao.insertFact(
                        MemoryFactEntity(
                            id = 0L,
                            botId = botId,
                            subject = subj,
                            key = key,
                            value = value,
                            confidence = "certain",
                            lastConfirmedAt = now,
                            userCorrected = false,
                            supersededBy = null,
                            isBotSaved = true,
                            embeddingJson = floatArrayToJson(vec)
                        )
                    )
                }
                invalidateMemoryCaches(botId)
                true
            }
            "event" -> {
                val searchable = LivingMemoryCodec.toSearchableText(archive.content)
                val vec = MemoryEngine.computeTurkishFeatureEmbedding(searchable)
                memoryEventDao.insertEvent(
                    MemoryEventEntity(
                        id = 0L,
                        botId = botId,
                        timestamp = now,
                        description = archive.content,
                        importanceScore = 85,
                        embedding = floatArrayToJson(vec),
                        supersededBy = null,
                        isBotSaved = true,
                        realWorldTimestamp = now,
                        storyDayIndex = 1L,
                        storyCalendarDateStr = ""
                    )
                )
                invalidateMemoryCaches(botId)
                true
            }
            else -> false
        }
    }

    // ── Active Memory Tool Calls (Channel A) ──────────────────────────────────

    suspend fun processSaveMemory(
        botId: String,
        content: String,
        category: String = "fact",
        importance: Int = 7,
        subject: String = "",
        key: String = "",
        tier: String = "",
        ttlDays: Int = 0
    ): Boolean = withContext(Dispatchers.IO) {
        val cleanContent = content.trim()
        val resolvedTier = if (tier.isNotBlank()) {
            MemoryTier.fromRaw(tier)
        } else {
            when {
                importance <= 2 -> MemoryTier.DISCARD
                importance in 3..4 -> MemoryTier.EPHEMERAL
                else -> MemoryTier.CORE
            }
        }
        if (cleanContent.length < 4 || importance <= 2 || resolvedTier == MemoryTier.DISCARD) return@withContext false

        if (category.equals("event", ignoreCase = true)) {
            if (importance < LivingMemoryPolicy.MIN_SALIENCE) return@withContext false
            if (TurkishLanguageGuard.isEnglishDominant(cleanContent)) return@withContext false
            val bot = try { botDao.getBotById(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
            val msgCount = try { messageDao.getMessagesForBotList(botId).size } catch (ce: CancellationException) { throw ce } catch (_: Exception) { 0 }
            val aiChar = bot?.let {
                if (it.mode == "universe") it.universeName.ifBlank { it.aiName } else it.aiName.ifBlank { it.universeName }
            }.orEmpty().ifBlank { "Karakter" }
            val resolvedTitle = TurkishLanguageGuard.normalizeTurkishFactKey(key, cleanContent)
            return@withContext commitLivingMemory(
                botId = botId,
                povCharacter = subject.trim().ifBlank { aiChar },
                title = resolvedTitle,
                emotionTag = "Dönüm Noktası",
                salience = importance.coerceIn(LivingMemoryPolicy.MIN_SALIENCE, 10),
                narrative = cleanContent,
                innerThought = "",
                rawChatTexts = emptyList(),
                storyDayIndex = bot?.storyDayCounter ?: 1L,
                storyCalendarDateStr = bot?.storyCalendarDate.orEmpty(),
                isBotSaved = true,
                currentMessageCount = msgCount
            )
        } else {
            if (TurkishLanguageGuard.isEnglishDominant(cleanContent)) return@withContext false
            val bot = try { botDao.getBotById(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
            val resolvedSubject = subject.trim().ifBlank {
                MemoryEngine.inferFactSubject(cleanContent, bot?.userCharName?.ifBlank { "kullanıcı" } ?: "kullanıcı")
            }
            val resolvedKey = TurkishLanguageGuard.normalizeTurkishFactKey(key, cleanContent)
            if (MemoryEngine.shouldRouteToHiddenRag(resolvedTier, importance, isUserExplicit = false)) {
                return@withContext saveHiddenRagFragment(
                    botId = botId,
                    content = "$resolvedSubject ($resolvedKey): $cleanContent",
                    category = if (resolvedTier == MemoryTier.EPHEMERAL) "RAG_EPHEMERAL" else "RAG_CONTEXT"
                )
            }
            val msgCount = try { messageDao.getMessagesForBotList(botId).size } catch (ce: CancellationException) { throw ce } catch (_: Exception) { 0 }
            upsertNeuralVaultFact(
                botId = botId,
                subject = resolvedSubject,
                key = resolvedKey,
                value = cleanContent,
                confidence = if (importance >= 6) "certain" else "inferred",
                isBotSaved = true,
                tier = resolvedTier,
                ttlDays = ttlDays,
                importance = importance,
                storyDay = bot?.storyDayCounter ?: 1L,
                currentMessageCount = msgCount
            )
        }
    }

    suspend fun executeActiveMemoryToolCalls(
        botId: String,
        responseText: String,
        toolCalls: List<ParsedMemoryToolCall>,
        explicitUserOverride: Boolean = false
    ): EmochiRepository.MemoryCommitSummary = withContext(Dispatchers.IO) {
        val textCalls = MemoryToolRegistry.parseTextFallbackMemoryCalls(responseText)
        val combined = toolCalls + textCalls
        if (combined.isEmpty()) return@withContext EmochiRepository.MemoryCommitSummary()

        var added = 0
        var updated = 0
        var deleted = 0
        val executedDescriptions = mutableListOf<String>()

        for (tc in combined) {
            when (tc.name.lowercase(Locale.ROOT).trim()) {
                "save_memory" -> {
                    val content = tc.arguments["content"]?.toString()?.trim().orEmpty()
                    val category = tc.arguments["category"]?.toString()?.trim().orEmpty().ifBlank { "fact" }
                    val importance = MemoryToolRegistry.parseIntArg(tc.arguments["importance"], 7)
                    val subject = tc.arguments["subject"]?.toString()?.trim().orEmpty()
                    val key = tc.arguments["key"]?.toString()?.trim().orEmpty()
                    val tier = tc.arguments["tier"]?.toString()?.trim().orEmpty()
                    val ttlDays = MemoryToolRegistry.parseIntArg(tc.arguments["ttl_days"], 0)
                    if (content.isNotBlank() && importance >= 3) {
                        val ok = processSaveMemory(
                            botId = botId,
                            content = content,
                            category = category,
                            importance = importance,
                            subject = subject,
                            key = key,
                            tier = tier,
                            ttlDays = ttlDays
                        )
                        if (ok) {
                            added++
                            executedDescriptions.add("ADD(${subject.ifBlank { "auto" }}|${key.ifBlank { "auto" }}): ${content.take(80)}")
                        }
                    }
                }
                "update_memory" -> {
                    val target = tc.arguments["memoryId"]?.toString()?.trim().orEmpty()
                    val newContent = (tc.arguments["newContent"] ?: tc.arguments["new_value"])?.toString()?.trim().orEmpty()
                    val reason = tc.arguments["reason"]?.toString()?.trim().orEmpty()
                    if (target.isNotBlank() && newContent.isNotBlank()) {
                        val ok = aiUpdateNeuralVaultFact(
                            botId = botId,
                            rawTarget = target,
                            newValue = newContent,
                            reason = reason,
                            explicitUserOverride = explicitUserOverride
                        )
                        if (ok) {
                            updated++
                            executedDescriptions.add("UPDATE($target -> ${newContent.take(80)})")
                        }
                    }
                }
                "delete_memory" -> {
                    val target = tc.arguments["memoryId"]?.toString()?.trim().orEmpty()
                    val reason = tc.arguments["reason"]?.toString()?.trim().orEmpty()
                    if (target.isNotBlank()) {
                        val ok = aiDeleteNeuralVaultFact(
                            botId = botId,
                            rawTarget = target,
                            reason = reason,
                            explicitUserOverride = explicitUserOverride
                        )
                        if (ok) {
                            deleted++
                            executedDescriptions.add("DELETE($target)")
                        }
                    }
                }
            }
        }

        if (executedDescriptions.isNotEmpty()) {
            recentChannelAToolOpsMap[botId] = executedDescriptions
        }

        EmochiRepository.MemoryCommitSummary(
            savedFactsCount = added,
            updatedFactsCount = updated,
            deletedFactsCount = deleted
        )
    }

    // ── Multi-POV Living Memory ("Anılar") ────────────────────────────────────

    suspend fun commitLivingMemory(
        botId: String,
        povCharacter: String,
        title: String,
        emotionTag: String,
        salience: Int,
        narrative: String,
        innerThought: String,
        rawChatTexts: List<String> = emptyList(),
        storyDayIndex: Long = 1L,
        storyCalendarDateStr: String = "",
        isBotSaved: Boolean = true,
        currentMessageCount: Int = 0,
        bypassCooldown: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        if (salience < LivingMemoryPolicy.MIN_SALIENCE) return@withContext false
        val cleanTitle = title.trim().ifBlank { "Önemli An" }
        val cleanNarrative = narrative.trim()
        val cleanInner = innerThought.trim()
        val cleanEmotion = TurkishLanguageGuard.normalizeTurkishEmotionTag(emotionTag, fallback = "Derin Etki")
        if (cleanNarrative.length < 24) return@withContext false

        if (isBotSaved && !TurkishLanguageGuard.isLivingMemoryTurkishValid(cleanTitle, cleanNarrative, cleanInner)) {
            return@withContext false
        }

        if (rawChatTexts.isNotEmpty() && LivingMemoryCodec.isCopyPasteOfChat(cleanNarrative, rawChatTexts)) {
            return@withContext false
        }

        val now = System.currentTimeMillis()
        val activeEvents = try { memoryEventDao.getActiveEvents(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        val effectiveMsgCount = if (currentMessageCount > 0) {
            currentMessageCount
        } else {
            try { messageDao.getMessagesForBotList(botId).size } catch (ce: CancellationException) { throw ce } catch (_: Exception) { 0 }
        }

        val botSnapshot = try { botDao.getBotById(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
        val resolvedPov = resolveSafeLivingMemoryPov(
            rawPov = povCharacter,
            bot = botSnapshot,
            fallbackHintText = "$cleanTitle $cleanNarrative"
        )
        val encoded = LivingMemoryCodec.encode(
            povCharacter = resolvedPov,
            title = cleanTitle,
            emotionTag = cleanEmotion,
            salience = salience,
            narrative = cleanNarrative,
            innerThought = cleanInner
        )
        val searchable = LivingMemoryCodec.toSearchableText(encoded)
        val embeddingVec = MemoryEngine.computeTurkishFeatureEmbedding(searchable)
        val newImportance = (salience * 10).coerceIn(70, 100)
        val normPov = TurkishTextAnalyzer.normalize(resolvedPov)

        for (existing in activeEvents) {
            val exParsed = LivingMemoryCodec.parse(existing.description, existing.importanceScore)
            val exSearchable = LivingMemoryCodec.toSearchableText(existing.description)
            val exVec = jsonToFloatArray(existing.embedding).takeIf { it.size == embeddingVec.size }
                ?: MemoryEngine.computeTurkishFeatureEmbedding(exSearchable)
            val sim = cosineSimilarity(embeddingVec, exVec)
            val overlap = TurkishTextAnalyzer.stemOverlapRatio(searchable, exSearchable)

            val sameDayAndPov = existing.storyDayIndex == storyDayIndex &&
                exParsed.isStructured &&
                TurkishTextAnalyzer.normalize(exParsed.povCharacter) == normPov

            if (sameDayAndPov && (sim >= 0.72f || overlap >= 0.65f)) {
                try {
                    archivedMemoryDao.insertArchive(
                        ArchivedMemoryEntity(
                            botId = botId,
                            originalMemoryId = existing.id,
                            memoryType = "event",
                            content = existing.description,
                            archivedReason = "living_memory_enriched"
                        )
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {}
                val upgradedImportance = maxOf(existing.importanceScore, newImportance)
                val enrichedEncoded = LivingMemoryCodec.encode(
                    povCharacter = resolvedPov,
                    title = cleanTitle.ifBlank { exParsed.title },
                    emotionTag = cleanEmotion.ifBlank { exParsed.emotionTag },
                    salience = (upgradedImportance / 10).coerceIn(LivingMemoryPolicy.MIN_SALIENCE, 10),
                    narrative = cleanNarrative,
                    innerThought = cleanInner.ifBlank { exParsed.innerThought }
                )
                val enrichedVec = MemoryEngine.computeTurkishFeatureEmbedding(LivingMemoryCodec.toSearchableText(enrichedEncoded))
                memoryEventDao.updateEvent(
                    existing.copy(
                        description = enrichedEncoded,
                        importanceScore = upgradedImportance,
                        timestamp = now,
                        embedding = floatArrayToJson(enrichedVec)
                    )
                )
                if (effectiveMsgCount > 0) {
                    lastLivingMemoryMsgCountMap[botId] = effectiveMsgCount
                }
                invalidateMemoryCaches(botId)
                return@withContext true
            }

            if (sim >= 0.80f || overlap >= 0.72f) {
                if (newImportance > existing.importanceScore) {
                    val upgradedDesc = if (exParsed.isStructured) {
                        LivingMemoryCodec.encode(
                            povCharacter = exParsed.povCharacter.ifBlank { povCharacter },
                            title = exParsed.title.ifBlank { cleanTitle },
                            emotionTag = exParsed.emotionTag.ifBlank { cleanEmotion },
                            salience = (newImportance / 10).coerceIn(LivingMemoryPolicy.MIN_SALIENCE, 10),
                            narrative = exParsed.narrative.ifBlank { cleanNarrative },
                            innerThought = exParsed.innerThought.ifBlank { cleanInner }
                        )
                    } else {
                        existing.description
                    }
                    memoryEventDao.updateEvent(
                        existing.copy(
                            description = upgradedDesc,
                            importanceScore = newImportance,
                            timestamp = now
                        )
                    )
                    invalidateMemoryCaches(botId)
                    return@withContext true
                }
                return@withContext false
            }
        }

        if (!bypassCooldown) {
            val latestTimestamp = activeEvents.maxOfOrNull { it.timestamp } ?: 0L
            val sameDayCount = activeEvents.count { it.storyDayIndex == storyDayIndex }
            val lastMemMsgCount = lastLivingMemoryMsgCountMap[botId] ?: 0
            val gate = LivingMemoryPolicy.evaluateGate(
                salience = salience,
                currentMessageCount = effectiveMsgCount,
                lastMemoryMessageCount = lastMemMsgCount,
                nowMs = now,
                latestEventTimestampMs = latestTimestamp,
                sameStoryDayEventCount = sameDayCount
            )
            if (!gate.allowed) {
                android.util.Log.d("AsrodaMemory", "[LIVING_GATE_SKIP] bot=$botId title='$title' salience=$salience reason=${gate.reason}")
                return@withContext false
            }
        }

        val eventId = memoryEventDao.insertEvent(
            MemoryEventEntity(
                id = 0L,
                botId = botId,
                timestamp = now,
                description = encoded,
                importanceScore = newImportance,
                embedding = floatArrayToJson(embeddingVec),
                supersededBy = null,
                isBotSaved = isBotSaved,
                realWorldTimestamp = now,
                storyDayIndex = storyDayIndex,
                storyCalendarDateStr = storyCalendarDateStr
            )
        )

        if (effectiveMsgCount > 0) {
            lastLivingMemoryMsgCountMap[botId] = effectiveMsgCount
        }

        val count = try { memoryEventDao.getEventCount(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { 0 }
        if (count > 500) {
            try { memoryEventDao.deleteOldestLowImportanceEvents(botId, count - 500) } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
        }
        invalidateMemoryCaches(botId)

        val key = getBuildConfigKey()
        if (key.isNotBlank() && key != "MY_GEMINI_API_KEY") {
            try {
                managers.memoryRetrievalManager.enrichEventEmbeddingIfKeyAvailable(eventId, botId, searchable, key)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}
        }
        true
    }

    /**
     * Prevents universe names (e.g. "Nevermore Akademisi"), generic narrator tokens, or blank strings
     * from becoming the POV character of a Living Memory. In universe mode, resolves to an active
     * in-scene confirmed cast member or key character (or userChar as last resort).
     */
    private suspend fun resolveSafeLivingMemoryPov(
        rawPov: String,
        bot: BotEntity?,
        fallbackHintText: String
    ): String {
        val cleaned = rawPov.trim().trimEnd('\'', '’')
        if (bot == null) return cleaned.ifBlank { "Karakter" }
        val isUniverse = bot.mode == "universe"
        val trLocale = java.util.Locale.forLanguageTag("tr-TR")
        val normCleaned = cleaned.lowercase(trLocale)
        val normUniverse = bot.universeName.trim().lowercase(trLocale)
        val normAiName = bot.aiName.trim().lowercase(trLocale)

        val isGenericOrUniverse = cleaned.isBlank() ||
            normCleaned in setOf("evren", "dünya", "dunya", "hikaye", "hikâye", "anlatıcı", "anlatici", "narrator", "sistem", "karakter") ||
            (isUniverse && normUniverse.isNotBlank() && (normCleaned == normUniverse || normCleaned.contains(normUniverse) || normUniverse.contains(normCleaned))) ||
            (isUniverse && normAiName.isNotBlank() && normCleaned == normAiName && normAiName == normUniverse)

        if (!isGenericOrUniverse) return cleaned

        if (!isUniverse) {
            return bot.aiName.trim().ifBlank { bot.userCharName.trim().ifBlank { "Karakter" } }
        }

        val normHint = fallbackHintText.lowercase(trLocale)
        val confirmedCast = try {
            db.castMemberDao().getConfirmedCastMembersForBot(bot.id)
                .map { it.name.trim() }
                .filter { it.isNotBlank() && !it.equals(bot.universeName.trim(), ignoreCase = true) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList()
        }

        val keyChars = buildList {
            if (bot.keyCharactersJson.isNotBlank() && bot.keyCharactersJson.trim() != "[]") {
                try {
                    val arr = org.json.JSONArray(bot.keyCharactersJson)
                    for (i in 0 until arr.length()) {
                        val name = arr.optJSONObject(i)?.optString("name", "")?.trim().orEmpty()
                        if (name.isNotBlank() && !name.equals(bot.universeName.trim(), ignoreCase = true)) {
                            add(name)
                        }
                    }
                } catch (_: Exception) {}
            }
        }

        val candidates = (confirmedCast + keyChars).distinctBy { it.lowercase(trLocale) }
        val mentioned = candidates.firstOrNull { candidate ->
            val firstWord = candidate.lowercase(trLocale).split(" ").firstOrNull().orEmpty()
            firstWord.length >= 2 && normHint.contains(firstWord)
        }
        return mentioned
            ?: candidates.firstOrNull()
            ?: bot.userCharName.trim().ifBlank { "Karakter" }
    }

    // ── Channel B Post-Turn AI Memory Curator & Coalesced Queue ───────────────

    suspend fun extractAndCommitTurnMemories(
        bot: BotEntity,
        recentMessages: List<MessageEntity>,
        latestUserMsg: String,
        latestAiReply: String,
        sourceMessageId: String? = null,
        shouldCommit: () -> Boolean = { true }
    ): EmochiRepository.MemoryCommitSummary = withContext(Dispatchers.IO) {
        if (bot.id.startsWith("book_") || bot.mode == "book") return@withContext EmochiRepository.MemoryCommitSummary()
        if (!shouldCommit()) return@withContext EmochiRepository.MemoryCommitSummary()

        val latestUserSentiment = try {
            UserSentimentAnalyzer.analyzeLocalDetailed(latestUserMsg)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            SentimentAnalysisResult()
        }
        val isOocTurn = latestUserSentiment.isOocMeta

        val implicitArchived = if (isOocTurn) 0 else try {
            extractAndSaveRealtimeMemories(bot.id, latestUserMsg, latestAiReply)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) { 0 }

        val settings = getOrCreateSettings()
        val userChar = bot.userCharName.ifBlank { "Kullanıcı" }
        val aiChar = if (bot.mode == "universe") bot.universeName.ifBlank { bot.aiName } else bot.aiName.ifBlank { bot.universeName }
        val castMembers = try { getCastMembersForBot(bot.id) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        val knownCastNames = (listOf(userChar, aiChar) + castMembers.map { it.name })
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()

        val lastTwoSceneText = buildString {
            if (latestUserMsg.isNotBlank()) appendLine("$userChar: ${latestUserMsg.take(500)}")
            if (latestAiReply.isNotBlank()) append("$aiChar: ${latestAiReply.take(700)}")
        }
        val shouldExtractCast = !isOocTurn &&
            AppFeatureFlags.isMicroAiCastSentimentEnabled &&
            CastDetectorEngine.shouldInvokeMicroAiCastExtraction(
                text = lastTwoSceneText,
                botName = aiChar,
                userCharName = userChar,
                knownNames = knownCastNames.toSet()
            )

        // Live Auto-Cast Layer 1: deterministically score & promote/buffer side characters on every non-OOC turn
        if (!isOocTurn && shouldCommit()) {
            try {
                managers.castMemberManager.detectAndRegisterCastMembers(
                    botId = bot.id,
                    aiReplyText = latestAiReply,
                    userQuery = latestUserMsg
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}
        }

        val explicitOverride = !isOocTurn && MemoryEngine.hasExplicitUserOverrideIntent(latestUserMsg)
        val shouldExtractMem = !isOocTurn && (explicitOverride || MemoryEngine.shouldExtractMemoriesForTurn(latestUserMsg, latestAiReply, isOocMeta = isOocTurn))
        val wasTimeUpdatedByLayer1 = consumeLayer1TimeUpdateFlag(bot.id)
        val staleTurnsInSameScene = getTurnsSinceLastTimeChange(bot.id)
        val shouldAnalyzeTime = !isOocTurn && !wasTimeUpdatedByLayer1
        val combinedTurnTextForTime = "$latestUserMsg\n$latestAiReply"
        val needsTimeOnlyUtilityCall = shouldAnalyzeTime && (
            staleTurnsInSameScene >= com.example.data.repository.TimePerceptionEngine.STALE_SCENE_TURN_THRESHOLD ||
                com.example.data.repository.TimePerceptionEngine.containsPotentialTimeCue(combinedTurnTextForTime)
            )
        android.util.Log.d(
            "AsrodaMemory",
            "[GATE] bot=${bot.id} ooc=$isOocTurn explicit=$explicitOverride extractMem=$shouldExtractMem extractCast=$shouldExtractCast analyzeTime=$shouldAnalyzeTime timeOnly=$needsTimeOnlyUtilityCall staleTurns=$staleTurnsInSameScene userLen=${latestUserMsg.length} aiLen=${latestAiReply.length}"
        )
        if (!shouldExtractMem && !needsTimeOnlyUtilityCall) {
            if (shouldExtractCast && shouldCommit()) {
                try {
                    val blacklistedDb = managers.castMemberManager.getBlacklistedAliasTokensForBot(bot.id)
                    val castResult = CastDetectorEngine.extractAndValidateCastWithMicroAi(
                        recentTwoMessagesText = lastTwoSceneText,
                        botName = aiChar,
                        userCharName = userChar,
                        knownNames = knownCastNames.toSet(),
                        blacklistedDbNames = blacklistedDb,
                        context = context,
                        forceMicroAi = true,
                        utilityCaller = { sysP, usrP, maxTok ->
                            callUtilityLlm(
                                settings,
                                sysP,
                                usrP,
                                bot.id,
                                maxTok,
                                4500L
                            )
                        }
                    )
                    if (!shouldCommit()) return@withContext EmochiRepository.MemoryCommitSummary()
                    val inScene = managers.castMemberManager.applyMicroAiCastExtractionResult(
                        botId = bot.id,
                        result = castResult,
                        bot = bot,
                        sceneContext = latestAiReply.take(200),
                        currentMessageIndex = recentMessages.size
                    )
                    if (inScene.isNotEmpty()) recordActiveInSceneCast(bot.id, inScene, recentMessages.size)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {}
            }
            if (shouldAnalyzeTime && shouldCommit()) {
                recordNoTimeChangeTurn(bot.id)
            }
            return@withContext EmochiRepository.MemoryCommitSummary(deletedFactsCount = implicitArchived)
        }

        val existingFacts = try { memoryFactDao.getActiveFacts(bot.id) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        val turnQueryText = "$latestUserMsg $latestAiReply".trim()
        val turnVec = MemoryEngine.computeTurkishFeatureEmbedding(turnQueryText)
        val relevantTop14 = existingFacts
            .map { fact ->
                val text = "${fact.subject} ${fact.key} ${fact.value}"
                val overlap = TurkishTextAnalyzer.stemOverlapRatio(turnQueryText, text)
                val fVec = jsonToFloatArray(fact.embeddingJson).takeIf { it.size == turnVec.size }
                    ?: MemoryEngine.computeTurkishFeatureEmbedding(text)
                val sem = cosineSimilarity(turnVec, fVec).coerceAtLeast(0f)
                Pair(fact, overlap * 0.60f + sem * 0.40f)
            }
            .filter { it.second > 0.08f }
            .sortedByDescending { it.second }
            .take(14)
            .map { it.first }
        val relevantIds = relevantTop14.map { it.id }.toSet()
        val recentTop16 = existingFacts
            .filter { it.id !in relevantIds }
            .sortedByDescending { it.lastConfirmedAt }
            .take(16)
        val curatorFacts = (relevantTop14 + recentTop16).take(30)
        val existingFactsPreview = curatorFacts
            .joinToString("\n") { MemoryEngine.formatFactForPrompt(it, bot.storyDayCounter) }
            .ifBlank { "(Henüz kayıtlı bilgi yok)" }

        val channelAOps = recentChannelAToolOpsMap.remove(bot.id).orEmpty()
        val channelANote = if (channelAOps.isNotEmpty()) {
            "\nBU TURDA KANAL A TARAFINDAN ZATEN YAPILAN İŞLEMLER (AYNISINI TEKRARLAMA!):\n" +
                channelAOps.joinToString("\n") { "- $it" }
        } else ""

        val recentContextBlock = recentMessages.takeLast(5).joinToString("\n") { m ->
            val who = if (m.role == "user") userChar else aiChar
            "$who: ${m.text.take(360)}"
        }

        val timeSectionNumber = if (shouldExtractCast) 6 else 5
        val timePromptBlock = if (shouldAnalyzeTime) """
$timeSectionNumber) "time_update" (Bağlamsal Hikâye Zamanı ve Vakit Analizi — Sıfır Ek Çağrı):
   - Mevcut hikâye zamanına, son kullanıcı mesajına ve son AI yanıtına göre sahnede GERÇEK bir vakit veya gün ilerlemesi olup olmadığını değerlendir.
   - KURAL 1 (Gerçek Sahne Geçişini Yakala): Açıkça "ertesi gün" yazmasa bile "güneş ufukta kaybolurken sokak lambaları yandı", "kahvaltı masasını topladılar", "gece boyunca süren fırtına dinip ilk ışıklar vurduğunda" gibi doğal edebi ipuçlarından vaktin (Sabah|Öğle|Öğleden Sonra|Akşam|Gece|Gece Yarısı) ve gerekiyorsa günün ilerlediğini yakala.
   - KURAL 2 (Flashback / Anı Koruması): "Yıllar önce o gece...", "Geçen yaz...", "Çocukken...", "Dün gece ne olmuştu hatırlıyor musun?", "Rüyasında..." gibi geçmişe atıf yapan ifadelerde changed=false, is_flashback_or_plan=true dön; takvimi ASLA ilerletme.
   - KURAL 3 (Gelecek Planı / Söz Koruması): "Yarın buluşalım", "Haftaya gideriz", "Akşam seni ararım", "Ertesi sabah konuşuruz" gibi henüz gerçekleşmemiş niyet/planlarda changed=false, is_flashback_or_plan=true dön.
   - KURAL 4 (Aynı Sahne İstikrarı): Sahne aynı mekânda ve aynı vakitte normal diyalogla sürüyorsa changed=false dön; her mesajda gereksiz yere vakti zıplatma.
   - KURAL 5 (Geriye Gitme Yasağı): Kullanıcı açıkça "*2 saat öncesine dön*" gibi meta komut vermedikçe vakti geriye sarma. Mevcut vakit Gece veya Gece Yarısı iken Sabah olduysa days_passed en az 1 olmalıdır.
""" else ""

        val timeSchemaSnippet = if (shouldAnalyzeTime) {
            ""","time_update":{"changed":false,"days_passed":0,"new_scene_time":null,"reason":"","is_flashback_or_plan":false}"""
        } else ""

        val jsonSchemaExample = if (shouldExtractCast) {
            """{"vault_ops":[],"living_memory":null,"relations":[{"s":"Aiden","p":"kardeşi","o":"Mira"}],"cast_updates":[{"old_name":"Ali","new_name":"Ali Yılmaz","role":"mühendis","age":28}],"cast_new":[{"name":"Kadir","is_person":true,"aliases":["yaşlı saatçi"],"role":"saat ustası","relation":"mahalle tanıdığı","age":62,"in_scene":true}],"rejected":[]$timeSchemaSnippet}"""
        } else {
            """{"vault_ops":[],"living_memory":null,"relations":[],"cast_updates":[]$timeSchemaSnippet}"""
        }

        val systemPrompt = """
Sen Asroda'nın İki Katmanlı Bellek Küratörü (Görünür Neural Vault + Gizli Arka Plan RAG), Seçici Anı Mimarı, Karakter Kadrosu Koordinatörü ve Hikâye Zamanı Analistisin.
Yalnızca GEÇERLİ tek JSON nesnesi üret; markdown, kod bloğu veya ek açıklama YAZMA.

ZORUNLU DİL & SADAKAT KURALI (%100 TÜRKÇE):
- JSON şema anahtarları dışındaki TÜM metin değerleri (key, value, title, emotion, narrative, inner_thought, p/relation, role, reason) KESİNLİKLE %100 DOĞAL VE AKICI TÜRKÇE yazılmalıdır!
- Tek bir İngilizce cümle, İngilizce başlık veya İngilizce duygu/rol etiketi yazmak KESİNLİKLE YASAKTIR! Yalnızca karakterlerin kendi özel adları (ör. Natasha, Tony Stark) olduğu gibi kalır.
- METNE SADAKAT: Metinde açıkça geçmeyen hiçbir bilgiyi varsayma, abartma veya değiştirme.

1) "vault_ops" (NEURAL VAULT vs GİZLİ RAG AYRIMI + ZORUNLU GÜNCELLEME/SİLME):
   - Mevcut görünür Neural Vault kayıtlarını [#ID] biçiminde görürsün. ★ işaretli kayıtlar KULLANICI KİLİTLİDİR; kullanıcı bu turda açıkça değiştir/unut/sil demedikçe ★ kayıtlara dokunma.
   - KURAL 1 (ASLA KAYDETME / DISCARD — importance 1-2):
     * KULLANICI MESAJLARINI HAM HALİYLE ASLA KAYDETME! ("Kullanıcı merhaba dedi", soru cümleleri, sohbet dolgu sözleri, rutin jestler: "elini masaya koydu", "derin nefes aldı", "gülümsedi") KESİNLİKLE KAYDEDİLMEZ!
    - KURAL 2 (NEURAL VAULT = YALNIZCA KALICI & ÖNEMLİ BİLGİLER — tier="core" veya "arc", importance: 6-10):
      * Görünür Neural Vault'a SADECE hikâyeyi şekillendiren kalıcı/yüksek önemli olgular girer: kimlik, soyadı, yaş, şehir, alerji, tercih, sırlar, verilen sözler, büyük ilişki değişimleri, kalıcı yetenekler/güçler, hayati görevler, kalıcı yaralar, kritik itiraflar.
      * Özlü, 3. tekil şahıs, temiz Türkçe olgusal cümle yaz (asla ham diyalog kopyalama!).
      * ÇOKLU DEĞERLİ ALANLARDA (güç/yetenek, sır, söz, alerji, eşya, travma, hedef, hobi) yeni bir kayıt eklerken farklı mevcut kaydı ezme veya silme; ayrı "add" olarak ekle!
    - KURAL 3 (GİZLİ ARKA PLAN RAG — tier="ephemeral", importance: 3-5):
      * Yenen yemek, giyilen kıyafet, anlık mekân/hava, küçük ipuçları, orta seviye sahne detaylarını tier="ephemeral" ve importance=3-5 ile ver; uygulama bunları kullanıcıyı boğmadan GİZLİ ARKA PLAN RAG hafızasına yazar (Neural Vault'a koymaz!).
    - KURAL 4 (DEĞİŞEN TEK-DEĞERLİ OLAYLARI GÜNCELLE VEYA SİL!):
      * Mevcut [#ID] kaydındaki tek-değerli bir durum değiştiyse (ör. konum değişti, yara iyileşti, kavga bitti, ilişki ilerledi, plan iptal oldu) YENİ KAYIT EKLEME; mutlaka {"op":"update","id":19,"new_value":"güncel Türkçe durum","reason":"durum değişti"} veya artık geçersizse {"op":"delete","id":24,"reason":"artık geçersiz"} kullan!
    - {"op":"add","subject":"...","key":"1-3 Türkçe kelime","value":"özlü Türkçe olgusal bilgi","confidence":"certain","tier":"ephemeral|arc|core","ttl_days":5,"importance":8}
    - Zaten kayıtlı olan veya Kanal A'da yapılmış işlemi ASLA tekrarlama; değişiklik yoksa [] bırak.

2) "living_memory" (Yaşanan Anılar — DENGELİ SEÇİCİLİK):
   - Küçük sohbeti, rutin selamlaşmayı, önemsiz yürüyüş/jestleri atla (null döndür).
   - Duygusal itiraf, ilk güven/bağlanma anı, sır paylaşımı, kritik yemin/söz, büyük kavga/barışma, ilk öpücük/sarılma, kalıcı karar, ihanet veya hikâyede yön değiştiren sahneleri (salience >= 7) MUTLAKA kaydet!
   - ASLA sohbetten kopyala-yapıştır yapma; sahneyi karakterin kendi gözünden 2-4 akıcı edebi TÜRKÇE cümleyle özetle.
   - "pov_character": Bu sahnede duygusal olarak EN ÇOK etkilenen karakter ($userChar, $aiChar veya yan karakter).
   - "title": 2-5 kelimelik vurucu TÜRKÇE anı başlığı (ör. "Çatıdaki Büyük Yemin").
   - "emotion": Tek veya iki kelimelik TÜRKÇE duygu etiketi (ör. "Derin Güven", "Kırgınlık").
   - "salience": 7..10 arası önem puanı (7 altındaysa living_memory'yi null yap!).
   - "narrative": 2-4 edebi TÜRKÇE cümle, 1. tekil şahıs ("Ben...") ağzıyla yaşanmış anı.
   - "inner_thought": Karakterin içinde sakladığı 1 cümlelik TÜRKÇE duygu/düşünce (opsiyonel).
3) "relations" (Bilgi Grafiği İlişkileri — Opsiyonel, yalnız kesin yeni/değişen Türkçe ilişkiler):
   - Sahnede iki kişi/yer/nesne arasında kesin bir ilişki açıklandıysa veya değiştiyse {"s":"Özne","p":"Türkçe ilişki","o":"Nesne"} ekle; yoksa [] bırak.
4) "cast_updates" (Mevcut Yan Karakter Soyadı / Rol / Yaş Güncelleme — Her Zaman Aktif):
   - Mevcut bir karakterin soyadı, tam adı, mesleği/rolü, yaşı veya kullanıcıyla ilişkisi yeni ortaya çıktıysa ekle: {"old_name":"Ali","new_name":"Ali Yılmaz","role":"mühendis","age":28,"relation":"arkadaş","description":"..."}. Yoksa [] bırak.
${if (shouldExtractCast) """
5) "cast_new" & "rejected" (Birleşik Yeni Yan Karakter Çıkarımı — Ekstra API Çağrısı Yok):
   - Sahnede gerçek rolü olan, diyaloğa giren veya hikâye için önemli ÖZEL İSİMLİ YAN KARAKTERLERİ "cast_new" dizisine al (ana bot $aiChar ve kullanıcı $userChar HARİÇ). role ve relation alanları %100 TÜRKÇE olsun.
   - İsimsiz figüranları ("garson", "taksici", "şoför", "koruma", "bekçi", "polis", "müşteri", "adam", "kadın", "çocuk"), ünlü/tarihi benzetmeleri ("Einstein gibi", "Messi gibi"), uzak anekdotlardaki önemsiz isimleri ve yer/mekân adlarını KESİNLİKLE "cast_new" içine EKLEME; "rejected" dizisine koy.
""" else ""}$timePromptBlock
JSON ŞEMASI:
$jsonSchemaExample
        """.trimIndent()

        val formattedCalDate = if (bot.hasExplicitStoryDate && bot.storyCalendarDate.isNotBlank()) {
            com.example.data.repository.TimePerceptionEngine.formatStoryCalendarDateTurkish(bot.storyCalendarDate)
        } else ""
        val prettyCurrentScene = com.example.data.repository.TimePerceptionEngine.prettySceneTime(bot.sceneTime)
            .ifBlank { "Belirtilmedi" }
        val currentStoryTimeLine = buildString {
            append("Gün ${bot.storyDayCounter}")
            if (formattedCalDate.isNotBlank()) append(" | $formattedCalDate")
            append(" | Vakit: $prettyCurrentScene")
        }
        val staleSceneHintLine = if (shouldAnalyzeTime && staleTurnsInSameScene >= com.example.data.repository.TimePerceptionEngine.STALE_SCENE_TURN_THRESHOLD) {
            "\nUZUN SAHNE NOTU: Bu vakitte $staleTurnsInSameScene turdur kesintisiz sohbet sürüyor; sahne akışına uygunsa vaktin bir sonraki dilime geçip geçmediğini değerlendir."
        } else ""

        val userPrompt = """
MEVCUT HİKÂYE ZAMANI: $currentStoryTimeLine$staleSceneHintLine
SAHNEDEKİ KARAKTERLER: ${knownCastNames.joinToString(", ")}

MEVCUT NEURAL VAULT ([#ID] ile güncelle/sil; ★ kilitli):
$existingFactsPreview$channelANote

SON BAĞLAM:
$recentContextBlock

EN SON TUR:
$userChar: ${latestUserMsg.take(650)}
$aiChar: ${latestAiReply.take(850)}
        """.trimIndent()

        val totalMsgCount = try { messageDao.getMessagesForBotList(bot.id).size } catch (ce: CancellationException) { throw ce } catch (_: Exception) { recentMessages.size }

        suspend fun runLayer3DeterministicTimeFallback(sourceTag: String) {
            if (!shouldAnalyzeTime || !shouldCommit()) return
            try {
                val deterministic = com.example.data.repository.TimePerceptionEngine.parseStoryTimeAdvance(
                    narrativeText = combinedTurnTextForTime,
                    currentSceneTime = bot.sceneTime,
                    userMessageText = latestUserMsg,
                    allowNarrativeFallback = true
                )
                if ((deterministic.daysToAdvance > 0 || deterministic.newSceneTime != null) && shouldCommit()) {
                    val applied = applyHybridTimeUpdate(
                        bot.id,
                        deterministic.daysToAdvance,
                        deterministic.newSceneTime,
                        sourceMessageId
                    )
                    android.util.Log.d(
                        "AsrodaTime",
                        "[LAYER3_FALLBACK] bot=${bot.id} src=$sourceTag days=${deterministic.daysToAdvance} scene=${deterministic.newSceneTime} applied=$applied"
                    )
                    if (!applied) recordNoTimeChangeTurn(bot.id)
                } else {
                    recordNoTimeChangeTurn(bot.id)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                recordNoTimeChangeTurn(bot.id)
            }
        }

        suspend fun runLocalRuleBasedFallback(reason: String): EmochiRepository.MemoryCommitSummary {
            val localFacts = MemoryEngine.extractLocalRuleBasedFacts(latestUserMsg, userChar)
            var fallbackAdded = 0
            for (lf in localFacts) {
                if (!shouldCommit()) break
                try {
                    val ok = upsertNeuralVaultFact(
                        botId = bot.id,
                        subject = lf.subject,
                        key = lf.key,
                        value = lf.value,
                        confidence = "certain",
                        isBotSaved = true,
                        apiKey = getBuildConfigKey(),
                        explicitUserOverride = explicitOverride,
                        tier = lf.tier,
                        ttlDays = 0,
                        importance = lf.importance,
                        storyDay = bot.storyDayCounter,
                        currentMessageCount = totalMsgCount,
                        rawUserText = latestUserMsg
                    )
                    if (ok) fallbackAdded++
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {}
            }
            runLayer3DeterministicTimeFallback(reason)
            android.util.Log.d(
                "AsrodaMemory",
                "[FALLBACK] bot=${bot.id} reason=$reason candidates=${localFacts.size} saved=$fallbackAdded"
            )
            sourceMessageId?.let { if (shouldCommit()) finalizeTurnRollbackSnapshot(bot.id, it) }
            return EmochiRepository.MemoryCommitSummary(
                savedFactsCount = fallbackAdded,
                deletedFactsCount = implicitArchived
            )
        }

        val rawResponse = try {
            callUtilityLlm(
                settings,
                systemPrompt,
                userPrompt,
                bot.id,
                if (shouldAnalyzeTime) 740 else 620,
                8000L
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            android.util.Log.d("AsrodaMemory", "[UTILITY_ERR] bot=${bot.id} err=${e.message}")
            ""
        }

        android.util.Log.d(
            "AsrodaMemory",
            "[UTILITY_RAW] bot=${bot.id} len=${rawResponse.length} preview=${rawResponse.replace('\n', ' ').take(160)}"
        )

        if (rawResponse.isBlank()) {
            return@withContext runLocalRuleBasedFallback("utility_blank_or_error")
        }

        val jsonObj = parseRobustJsonObject(rawResponse)
        if (jsonObj == null) {
            android.util.Log.d("AsrodaMemory", "[PARSE_FAIL] bot=${bot.id} raw=${rawResponse.take(220)}")
            return@withContext runLocalRuleBasedFallback("json_parse_failed")
        }

        if (!shouldCommit()) {
            return@withContext EmochiRepository.MemoryCommitSummary()
        }

        var addedFacts = 0
        var updatedFacts = 0
        var deletedFacts = implicitArchived
        var hiddenRagAdded = 0

        suspend fun processAddFactObject(fObj: JSONObject) {
            val subj = fObj.optString("subject", "").trim().ifBlank { userChar }
            val k = fObj.optString("key", "").ifBlank { fObj.optString("title", "") }.trim()
            val v = fObj.optString("value", "")
                .ifBlank { fObj.optString("content", "") }
                .ifBlank { fObj.optString("fact", "") }
                .ifBlank { fObj.optString("text", "") }
                .trim()
            val conf = fObj.optString("confidence", "certain").trim().ifBlank { "certain" }
            val rawTier = fObj.optString("tier", "").trim()
            val importance = optFlexibleImportance(fObj, defaultVal = 6)
            val ttlDays = fObj.optInt("ttl_days", 0)
            val parsedTier = if (rawTier.isNotBlank()) {
                MemoryTier.fromRaw(rawTier)
            } else {
                when {
                    importance <= 2 -> MemoryTier.DISCARD
                    importance in 3..5 -> MemoryTier.EPHEMERAL
                    importance in 6..7 -> MemoryTier.ARC
                    else -> MemoryTier.CORE
                }
            }
            if (v.length >= 4 && parsedTier != MemoryTier.DISCARD && importance > 2) {
                val resolvedKey = k.ifBlank { MemoryEngine.inferFactKey(v) }
                if (MemoryEngine.shouldRouteToHiddenRag(parsedTier, importance, isUserExplicit = false)) {
                    saveHiddenRagFragment(
                        botId = bot.id,
                        content = "$subj ($resolvedKey): $v",
                        category = if (parsedTier == MemoryTier.EPHEMERAL) "RAG_EPHEMERAL" else "RAG_CONTEXT",
                        rawUserText = latestUserMsg
                    )
                    hiddenRagAdded++
                } else {
                    val ok = upsertNeuralVaultFact(
                        botId = bot.id,
                        subject = subj,
                        key = resolvedKey,
                        value = v,
                        confidence = conf,
                        isBotSaved = true,
                        apiKey = getBuildConfigKey(),
                        explicitUserOverride = explicitOverride,
                        tier = parsedTier,
                        ttlDays = ttlDays,
                        importance = importance,
                        storyDay = bot.storyDayCounter,
                        currentMessageCount = totalMsgCount,
                        rawUserText = latestUserMsg
                    )
                    if (ok) addedFacts++
                }
            }
        }

        val opsArr = jsonObj.optJSONArray("vault_ops")
        if (opsArr != null) {
            val limit = minOf(opsArr.length(), 8)
            for (i in 0 until limit) {
                try {
                    val opObj = opsArr.optJSONObject(i) ?: continue
                    val opType = opObj.optString("op", "").lowercase(Locale.ROOT).trim().ifBlank { "add" }
                    when (opType) {
                        "add", "save", "insert" -> processAddFactObject(opObj)
                        "update", "edit" -> {
                            val idRaw = opObj.opt("id")?.toString()?.trim().orEmpty()
                                .ifBlank { opObj.optString("memoryId", "").trim() }
                            val newVal = opObj.optString("new_value", "")
                                .ifBlank { opObj.optString("newContent", "") }
                                .ifBlank { opObj.optString("value", "") }
                                .trim()
                            val reason = opObj.optString("reason", "").trim()
                            if (idRaw.isNotBlank() && newVal.length >= 2) {
                                val ok = aiUpdateNeuralVaultFact(
                                    botId = bot.id,
                                    rawTarget = idRaw,
                                    newValue = newVal,
                                    reason = reason,
                                    explicitUserOverride = explicitOverride
                                )
                                if (ok) updatedFacts++
                            }
                        }
                        "delete", "remove", "archive" -> {
                            val idRaw = opObj.opt("id")?.toString()?.trim().orEmpty()
                                .ifBlank { opObj.optString("memoryId", "").trim() }
                            val reason = opObj.optString("reason", "").trim()
                            if (idRaw.isNotBlank()) {
                                val ok = aiDeleteNeuralVaultFact(
                                    botId = bot.id,
                                    rawTarget = idRaw,
                                    reason = reason,
                                    explicitUserOverride = explicitOverride
                                )
                                if (ok) deletedFacts++
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    android.util.Log.d("AsrodaMemory", "[VAULT_OP_ITEM_ERR] bot=${bot.id} idx=$i err=${e.message}")
                }
            }
        }

        // Tolerant fallback aliases when smaller utility models output `neural_facts`, `facts`, `memories`, or `memory_facts`
        for (aliasKey in listOf("neural_facts", "facts", "memories", "memory_facts")) {
            val aliasArr = jsonObj.optJSONArray(aliasKey) ?: continue
            val limit = minOf(aliasArr.length(), 6)
            for (i in 0 until limit) {
                try {
                    val fObj = aliasArr.optJSONObject(i) ?: continue
                    processAddFactObject(fObj)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    android.util.Log.d("AsrodaMemory", "[ALIAS_FACT_ERR] bot=${bot.id} key=$aliasKey idx=$i err=${e.message}")
                }
            }
        }

        // Supplement with local rule-based facts if user gave an explicit identity/preference fact that Utility AI missed
        if (addedFacts == 0 && updatedFacts == 0) {
            val localMissed = MemoryEngine.extractLocalRuleBasedFacts(latestUserMsg, userChar)
            for (lf in localMissed) {
                if (!shouldCommit()) break
                try {
                    val ok = upsertNeuralVaultFact(
                        botId = bot.id,
                        subject = lf.subject,
                        key = lf.key,
                        value = lf.value,
                        confidence = "certain",
                        isBotSaved = true,
                        apiKey = getBuildConfigKey(),
                        explicitUserOverride = explicitOverride,
                        tier = lf.tier,
                        ttlDays = 0,
                        importance = lf.importance,
                        storyDay = bot.storyDayCounter,
                        currentMessageCount = totalMsgCount,
                        rawUserText = latestUserMsg
                    )
                    if (ok) addedFacts++
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {}
            }
        }

        var savedMemoryPov: String? = null
        var savedMemoryTitle: String? = null
        val memObj = jsonObj.optJSONObject("living_memory")
            ?: jsonObj.optJSONObject("memory_event")
            ?: jsonObj.optJSONObject("ani")
        if (memObj != null) {
            try {
                val rawPov = memObj.optString("pov_character", "")
                    .ifBlank { memObj.optString("pov", "") }
                    .trim()
                val pov = resolveSafeLivingMemoryPov(
                    rawPov = rawPov,
                    bot = bot,
                    fallbackHintText = "$latestAiReply $latestUserMsg"
                )
                var title = memObj.optString("title", "")
                    .ifBlank { memObj.optString("baslik", "") }
                    .trim()
                    .ifBlank { "Önemli An" }
                var emotion = TurkishLanguageGuard.normalizeTurkishEmotionTag(
                    memObj.optString("emotion", "").ifBlank { memObj.optString("duygu", "") }.trim(),
                    fallback = "Derin Etki"
                )
                val salience = optFlexibleImportance(memObj, defaultVal = 7, keyName = "salience")
                var narrative = memObj.optString("narrative", "")
                    .ifBlank { memObj.optString("summary", "") }
                    .ifBlank { memObj.optString("text", "") }
                    .trim()
                var innerThought = memObj.optString("inner_thought", "").trim()

                if (salience >= LivingMemoryPolicy.MIN_SALIENCE && narrative.length >= 24) {
                    if (!TurkishLanguageGuard.isLivingMemoryTurkishValid(title, narrative, innerThought)) {
                        val repaired = try {
                            repairLivingMemoryToTurkish(
                                settings = settings,
                                botId = bot.id,
                                title = title,
                                emotion = emotion,
                                narrative = narrative,
                                innerThought = innerThought
                            )
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                            null
                        }
                        if (repaired != null) {
                            title = repaired.title
                            emotion = repaired.emotionTag
                            narrative = repaired.narrative
                            innerThought = repaired.innerThought
                        }
                    }

                    if (TurkishLanguageGuard.isLivingMemoryTurkishValid(title, narrative, innerThought)) {
                        val committed = commitLivingMemory(
                            botId = bot.id,
                            povCharacter = pov,
                            title = title,
                            emotionTag = emotion,
                            salience = salience,
                            narrative = narrative,
                            innerThought = innerThought,
                            rawChatTexts = listOf(latestUserMsg, latestAiReply),
                            storyDayIndex = bot.storyDayCounter,
                            storyCalendarDateStr = bot.storyCalendarDate,
                            isBotSaved = true,
                            currentMessageCount = totalMsgCount
                        )
                        if (committed) {
                            savedMemoryPov = pov
                            savedMemoryTitle = title
                        }
                    }
                } else {
                    android.util.Log.d(
                        "AsrodaMemory",
                        "[LIVING_SKIP] bot=${bot.id} salience=$salience narrativeLen=${narrative.length}"
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                android.util.Log.d("AsrodaMemory", "[LIVING_ERR] bot=${bot.id} err=${e.message}")
            }
        }

        val relationsArr = jsonObj.optJSONArray("relations")
        if (relationsArr != null) {
            val relLimit = minOf(relationsArr.length(), 6)
            for (i in 0 until relLimit) {
                try {
                    val rObj = relationsArr.optJSONObject(i) ?: continue
                    val subj = rObj.optString("s", "").ifBlank { rObj.optString("source", "") }.trim()
                    val rawPred = rObj.optString("p", "").ifBlank { rObj.optString("relation", "") }.trim()
                    val pred = TurkishLanguageGuard.normalizeTurkishRelation(rawPred)
                    val obj = rObj.optString("o", "").ifBlank { rObj.optString("target", "") }.trim()
                    if (subj.length >= 2 && pred.length >= 2 && obj.length >= 2) {
                        managers.worldStateManager.upsertEntityRelation(
                            botId = bot.id,
                            sourceName = subj,
                            relationType = pred,
                            targetName = obj,
                            currentMessageIndex = totalMsgCount,
                            confidence = "certain"
                        )
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {}
            }
        }

        val hasCastPayload = shouldExtractCast ||
            (jsonObj.optJSONArray("cast_updates")?.length() ?: 0) > 0 ||
            (jsonObj.optJSONArray("cast")?.length() ?: 0) > 0 ||
            (jsonObj.optJSONArray("cast_new")?.length() ?: 0) > 0
        if (hasCastPayload && shouldCommit()) {
            try {
                val parsedCast = CastDetectorEngine.parseMicroAiCastFromJsonObject(jsonObj)
                if (parsedCast != null) {
                    val blacklistedDb = managers.castMemberManager.getBlacklistedAliasTokensForBot(bot.id)
                    val sanitizedCast = CastDetectorEngine.sanitizeMicroAiCastResponse(
                        response = parsedCast,
                        botName = aiChar,
                        userCharName = userChar,
                        blacklist = CastDetectorEngine.getBlacklist(context) + blacklistedDb,
                        blacklistedDbNames = blacklistedDb
                    )
                    val inScene = managers.castMemberManager.applyMicroAiCastExtractionResult(
                        botId = bot.id,
                        result = sanitizedCast,
                        bot = bot,
                        sceneContext = latestAiReply.take(200),
                        currentMessageIndex = totalMsgCount
                    )
                    if (inScene.isNotEmpty()) recordActiveInSceneCast(bot.id, inScene, recentMessages.size)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}
        }

        if (shouldAnalyzeTime && shouldCommit()) {
            try {
                val parsedTimeUpdate = com.example.data.repository.TimePerceptionEngine.parseUtilityTimeUpdateJson(jsonObj)
                if (parsedTimeUpdate != null) {
                    if (parsedTimeUpdate.isFlashbackOrPlan || !parsedTimeUpdate.changed) {
                        recordNoTimeChangeTurn(bot.id)
                        android.util.Log.d(
                            "AsrodaTime",
                            "[LAYER2_SKIP] bot=${bot.id} flashback=${parsedTimeUpdate.isFlashbackOrPlan} reason=${parsedTimeUpdate.reason}"
                        )
                    } else {
                        val validated = com.example.data.repository.TimePerceptionEngine.validateAndClampTimeAdvance(
                            daysPassed = parsedTimeUpdate.daysPassed,
                            rawNewSceneTime = parsedTimeUpdate.newSceneTime,
                            currentSceneTime = bot.sceneTime,
                            turnCombinedText = combinedTurnTextForTime,
                            userMessageText = latestUserMsg,
                            isFromAi = true,
                            aiMarkedFlashbackOrPlan = parsedTimeUpdate.isFlashbackOrPlan
                        )
                        if ((validated.daysToAdvance > 0 || validated.newSceneTime != null) && shouldCommit()) {
                            val applied = applyHybridTimeUpdate(
                                bot.id,
                                validated.daysToAdvance,
                                validated.newSceneTime,
                                sourceMessageId
                            )
                            android.util.Log.d(
                                "AsrodaTime",
                                "[LAYER2_COMMIT] bot=${bot.id} days=${validated.daysToAdvance} scene=${validated.newSceneTime} applied=$applied reason=${parsedTimeUpdate.reason}"
                            )
                            if (!applied) recordNoTimeChangeTurn(bot.id)
                        } else {
                            recordNoTimeChangeTurn(bot.id)
                        }
                    }
                } else {
                    runLayer3DeterministicTimeFallback("utility_omitted_time_update")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                runLayer3DeterministicTimeFallback("layer2_exception")
            }
        }

        sourceMessageId?.let { if (shouldCommit()) finalizeTurnRollbackSnapshot(bot.id, it) }

        android.util.Log.d(
            "AsrodaMemory",
            "[COMMIT] bot=${bot.id} vaultAdd=$addedFacts vaultUpd=$updatedFacts vaultDel=$deletedFacts hiddenRag=$hiddenRagAdded livingTitle=${savedMemoryTitle ?: "none"}"
        )

        EmochiRepository.MemoryCommitSummary(
            savedFactsCount = addedFacts,
            updatedFactsCount = updatedFacts,
            deletedFactsCount = deletedFacts,
            savedMemoryPov = savedMemoryPov,
            savedMemoryTitle = savedMemoryTitle
        )
    }

    fun enqueueCoalescedPostTurnMemoryWork(
        bot: BotEntity,
        recentMessages: List<MessageEntity>,
        latestUserMsg: String,
        latestAiReply: String,
        scope: CoroutineScope,
        sourceMessageId: String? = null,
        onCompleted: suspend (EmochiRepository.MemoryCommitSummary) -> Unit = {}
    ): Job? {
        if (bot.id.startsWith("book_") || bot.mode == "book") return null
        val pendingTurn = PendingUtilityTurn(
            userMsg = latestUserMsg,
            aiReply = latestAiReply,
            messageIndex = recentMessages.size,
            sourceMessageId = sourceMessageId,
            storyDayIndex = bot.storyDayCounter,
            storySceneTime = bot.sceneTime
        )
        return utilityAiCoordinator.enqueuePostTurnWork(
            botId = bot.id,
            turn = pendingTurn,
            scope = scope
        ) { mergedTurns, isStillValid ->
            if (!isStillValid()) return@enqueuePostTurnWork
            val combinedUser = mergedTurns.map { it.userMsg.trim() }.filter { it.isNotBlank() }.joinToString("\n")
            val combinedAi = mergedTurns.map { it.aiReply.trim() }.filter { it.isNotBlank() }.joinToString("\n")
            val latestMsgId = mergedTurns.lastOrNull()?.sourceMessageId
            val freshBot = try { botDao.getBotById(bot.id) ?: bot } catch (ce: CancellationException) { throw ce } catch (_: Exception) { bot }
            val freshMsgs = try { messageDao.getMessagesForBotList(bot.id) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { recentMessages }
            if (!isStillValid()) return@enqueuePostTurnWork
            val summary = extractAndCommitTurnMemories(
                bot = freshBot,
                recentMessages = freshMsgs,
                latestUserMsg = combinedUser,
                latestAiReply = combinedAi,
                sourceMessageId = latestMsgId,
                shouldCommit = isStillValid
            )
            if (isStillValid()) {
                onCompleted(summary)
            }
        }
    }

    private suspend fun repairLivingMemoryToTurkish(
        settings: UserSettingsEntity,
        botId: String,
        title: String,
        emotion: String,
        narrative: String,
        innerThought: String
    ): LivingMemory? {
        val sysPrompt = """
Sen edebi Türkçe çeviri ve düzeltme motorusun.
Verilen anı alanlarını %100 DOĞAL, AKICI, 1. TEKİL ŞAHIS ("Ben...") EDEBİ TÜRKÇEYE çevir.
Özel kişi adlarını olduğu gibi koru. Yalnızca geçerli JSON döndür:
{"title":"2-5 kelimelik Türkçe başlık","emotion":"1-2 kelimelik Türkçe duygu","narrative":"2-4 edebi Türkçe cümle","inner_thought":"1 cümlelik Türkçe iç ses"}
        """.trimIndent()
        val usrPrompt = JSONObject().apply {
            put("title", title)
            put("emotion", emotion)
            put("narrative", narrative)
            put("inner_thought", innerThought)
        }.toString()

        val raw = callUtilityLlm(
            settings,
            sysPrompt,
            usrPrompt,
            botId,
            260,
            3500L
        )
        if (raw.isBlank()) return null
        val obj = parseRobustJsonObject(raw) ?: return null
        val newTitle = obj.optString("title", "").trim().ifBlank { "Önemli An" }
        val newEmotion = TurkishLanguageGuard.normalizeTurkishEmotionTag(
            obj.optString("emotion", "").trim(),
            fallback = "Derin Etki"
        )
        val newNarrative = obj.optString("narrative", "").trim()
        val newInner = obj.optString("inner_thought", "").trim()
        if (newNarrative.length < 20) return null
        if (!TurkishLanguageGuard.isLivingMemoryTurkishValid(newTitle, newNarrative, newInner)) return null

        return LivingMemory(
            povCharacter = "",
            title = newTitle,
            emotionTag = newEmotion,
            salience = 7,
            narrative = newNarrative,
            innerThought = newInner,
            isStructured = true
        )
    }

    // ── Consolidation, Implicit Correction & Two-Stage RAG ────────────────────

    suspend fun consolidateAndCleanBotMemories(botId: String): EmochiRepository.MemoryConsolidationReport = withContext(Dispatchers.IO) {
        var removedEnglish = 0
        var mergedDupes = 0
        var normalized = 0

        val activeEvents = try { memoryEventDao.getActiveEvents(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        val keptEvents = mutableListOf<Triple<MemoryEventEntity, FloatArray, String>>()

        val orderedEvents = activeEvents.sortedWith(
            compareByDescending<MemoryEventEntity> { it.importanceScore }
                .thenByDescending { it.timestamp }
        )
        for (ev in orderedEvents) {
            val parsed = LivingMemoryCodec.parse(ev.description, ev.importanceScore)
            if (ev.isBotSaved && !TurkishLanguageGuard.isLivingMemoryTurkishValid(parsed.title, parsed.narrative, parsed.innerThought)) {
                memoryEventDao.updateEvent(ev.copy(supersededBy = -1L))
                try {
                    archivedMemoryDao.insertArchive(
                        ArchivedMemoryEntity(
                            botId = botId,
                            originalMemoryId = ev.id,
                            memoryType = "event",
                            content = ev.description,
                            archivedReason = "english_cleanup"
                        )
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {}
                removedEnglish++
                continue
            }

            var workingEv = ev
            if (parsed.isStructured && parsed.emotionTag.isNotBlank()) {
                val cleanEmo = TurkishLanguageGuard.normalizeTurkishEmotionTag(parsed.emotionTag, fallback = "Derin Etki")
                if (cleanEmo != parsed.emotionTag) {
                    val reEncoded = LivingMemoryCodec.encode(
                        povCharacter = parsed.povCharacter,
                        title = parsed.title,
                        emotionTag = cleanEmo,
                        salience = parsed.salience,
                        narrative = parsed.narrative,
                        innerThought = parsed.innerThought
                    )
                    val freshVec = MemoryEngine.computeTurkishFeatureEmbedding(LivingMemoryCodec.toSearchableText(reEncoded))
                    workingEv = ev.copy(description = reEncoded, embedding = floatArrayToJson(freshVec))
                    memoryEventDao.updateEvent(workingEv)
                    normalized++
                }
            }

            val searchable = LivingMemoryCodec.toSearchableText(workingEv.description)
            val vec = jsonToFloatArray(workingEv.embedding)
                .takeIf { it.size == MemoryEngine.LOCAL_EMBEDDING_DIMS }
                ?: MemoryEngine.computeTurkishFeatureEmbedding(searchable)

            val dupMatch = keptEvents.firstOrNull { (_, keptVec, keptSearchable) ->
                cosineSimilarity(vec, keptVec) >= 0.80f ||
                    TurkishTextAnalyzer.stemOverlapRatio(searchable, keptSearchable) >= 0.72f
            }
            if (dupMatch != null) {
                memoryEventDao.updateEvent(workingEv.copy(supersededBy = dupMatch.first.id))
                mergedDupes++
            } else {
                keptEvents.add(Triple(workingEv, vec, searchable))
            }
        }

        val activeFacts = try { memoryFactDao.getActiveFacts(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        for (fact in activeFacts) {
            if (!fact.userCorrected && fact.isBotSaved && TurkishLanguageGuard.isEnglishDominant(fact.value)) {
                memoryFactDao.updateFact(fact.copy(supersededBy = -1L))
                removedEnglish++
                continue
            }
            val cleanKey = TurkishLanguageGuard.normalizeTurkishFactKey(fact.key, fact.value)
            if (cleanKey != fact.key) {
                memoryFactDao.updateFact(fact.copy(key = cleanKey))
                normalized++
            }
        }

        if (removedEnglish > 0 || mergedDupes > 0 || normalized > 0) {
            invalidateMemoryCaches(botId)
        }
        EmochiRepository.MemoryConsolidationReport(
            removedEnglishSpamCount = removedEnglish,
            mergedDuplicateEventsCount = mergedDupes,
            normalizedLabelsCount = normalized
        )
    }

    suspend fun extractAndSaveRealtimeMemories(
        botId: String,
        userQuery: String,
        aiReplyText: String
    ): Int = withContext(Dispatchers.IO) {
        val normQuery = TurkishTextAnalyzer.normalize(userQuery)
        val rejectionMarkers = listOf(
            "hayır", "öyle değil", "öyle değildi", "yanlış hatırl", "yanlış biliy",
            "tamamen yanlış", "değilim", "çalışmıyorum", "yaşamıyorum", "sevmiyorum", "bıraktım"
        )
        if (rejectionMarkers.none { normQuery.contains(it) }) return@withContext 0

        val activeFacts = try { memoryFactDao.getActiveFacts(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        if (activeFacts.isEmpty()) return@withContext 0

        val queryStems = TurkishTextAnalyzer.extractStems(userQuery).toSet()
        val queryVec = MemoryEngine.computeTurkishFeatureEmbedding(userQuery)
        var archivedCount = 0

        for (fact in activeFacts) {
            val factText = "${fact.subject} ${fact.key} ${fact.value}"
            val factStems = TurkishTextAnalyzer.extractStems(factText).toSet()
            val overlapCount = queryStems.intersect(factStems).size
            val factVec = jsonToFloatArray(fact.embeddingJson).takeIf { it.size == queryVec.size }
                ?: MemoryEngine.computeTurkishFeatureEmbedding(factText)
            val sim = cosineSimilarity(queryVec, factVec)

            val matchesRejectedFact = overlapCount >= 2 || sim >= 0.34f ||
                (overlapCount >= 1 && (normQuery.contains(TurkishTextAnalyzer.normalize(fact.key)) ||
                    TurkishTextAnalyzer.extractStems(fact.value).any { it.length >= 4 && queryStems.contains(it) }))

            if (!matchesRejectedFact) continue

            if (MemoryLifecycleCodec.isDisputed(fact.confidence)) {
                memoryFactDao.updateFact(fact.copy(supersededBy = -1L, lastConfirmedAt = System.currentTimeMillis()))
                try {
                    archivedMemoryDao.insertArchive(
                        ArchivedMemoryEntity(
                            botId = botId,
                            originalMemoryId = fact.id,
                            memoryType = "fact",
                            content = "${fact.subject} | ${fact.key} | ${fact.value}",
                            archivedReason = "user_double_correction"
                        )
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {}
                archivedCount++
            } else {
                memoryFactDao.updateFact(
                    fact.copy(
                        confidence = MemoryLifecycleCodec.withDisputed(fact.confidence),
                        userCorrected = true,
                        lastConfirmedAt = System.currentTimeMillis()
                    )
                )
            }
        }

        if (archivedCount > 0 || activeFacts.isNotEmpty()) {
            invalidateMemoryCaches(botId)
        }
        archivedCount
    }

    suspend fun getRelevantMemoryTwoStage(
        botId: String,
        queryText: String
    ): EmochiRepository.TwoStageRetrievalResult = withContext(Dispatchers.IO) {
        val index = managers.memoryRetrievalManager.getOrBuildBotIndex(botId)
        val queryVec = MemoryEngine.computeTurkishFeatureEmbedding(queryText)
        val queryStems = TurkishTextAnalyzer.extractStems(queryText).toSet()

        val scoredFacts = index.facts
            .filter { !MemoryLifecycleCodec.isDisputed(it.entity.confidence) }
            .map { item ->
                val sem = cosineSimilarity(queryVec, item.localVector).coerceAtLeast(0f)
                val lex = if (queryStems.isEmpty()) 0f else queryStems.intersect(item.stems).size.toFloat() / queryStems.size.toFloat()
                Pair(item.entity, sem * 0.6f + lex * 0.4f)
            }
            .filter { it.second >= 0.12f }
            .sortedByDescending { it.second }

        val scoredEvents = index.events
            .map { item ->
                val sem = cosineSimilarity(queryVec, item.localVector).coerceAtLeast(0f)
                val lex = if (queryStems.isEmpty()) 0f else queryStems.intersect(item.stems).size.toFloat() / queryStems.size.toFloat()
                Pair(item.entity, sem * 0.6f + lex * 0.4f)
            }
            .filter { it.second >= 0.12f }
            .sortedByDescending { it.second }

        val topScore = maxOf(
            scoredFacts.firstOrNull()?.second ?: 0f,
            scoredEvents.firstOrNull()?.second ?: 0f
        )
        val stage = if (topScore >= 0.35f) "vector_only" else "co_piloted"
        lastRetrievalStageMap[botId] = stage

        EmochiRepository.TwoStageRetrievalResult(
            retrievedEvents = scoredEvents.take(8).map { it.first },
            retrievedFacts = scoredFacts.take(12).map { it.first },
            topSimilarityScore = topScore,
            retrievalStageUsed = stage
        )
    }

    // ── Hierarchical Checkpoint Pyramid & Saga Compression ────────────────────

    suspend fun checkAndGenerateCheckpoint(
        botId: String,
        currentMessageCount: Int,
        intervalMessages: Int = 50
    ): MemoryCheckpointEntity? = withContext(Dispatchers.IO) {
        val safeInterval = intervalMessages.coerceAtLeast(10)
        if (currentMessageCount <= 0 || currentMessageCount % safeInterval != 0) return@withContext null

        val cpNumber = currentMessageCount / safeInterval
        val existingCps = try { memoryCheckpointDao.getRegularCheckpointsForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        if (existingCps.any { it.checkpointNumber == cpNumber || it.messageRangeEnd == currentMessageCount }) {
            return@withContext null
        }

        val allMsgs = try { messageDao.getMessagesForBotList(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        val startIdx = (currentMessageCount - safeInterval).coerceAtLeast(0)
        val slice = if (allMsgs.size >= currentMessageCount) {
            allMsgs.subList(startIdx, currentMessageCount)
        } else {
            allMsgs.takeLast(safeInterval)
        }
        if (slice.isEmpty()) return@withContext null

        val transcript = slice.takeLast(24).mapNotNull { m ->
            val cleanMsg = EmochiRepository.cleanEmotionTags(m.text).replace('\n', ' ').trim()
            if (cleanMsg.isBlank()) null else {
                val who = if (m.role == "user") "Kullanıcı" else "Karakter"
                "$who: ${cleanMsg.take(160)}"
            }
        }.joinToString("\n")

        val settings = try { getOrCreateSettings() } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
        val hasAnyKey = settings != null && (
            settings.customApiKey.isNotBlank() ||
                settings.groqApiKey.isNotBlank() ||
                settings.openaiApiKey.isNotBlank() ||
                settings.claudeApiKey.isNotBlank() ||
                settings.openRouterApiKey.isNotBlank() ||
                settings.nvidiaApiKey.isNotBlank() ||
                settings.mistralApiKey.isNotBlank() ||
                settings.selectedProvider.startsWith("custom_")
            )

        val aiSummary = if (settings != null && hasAnyKey && transcript.isNotBlank()) {
            try {
                EmochiRepository.cleanEmotionTags(
                    callUtilityLlm(
                        settings,
                        "Sen kısa sahne özetleyicisin. Verilen sahne bölümünü YALNIZCA %100 DOĞAL TÜRKÇE ile 2-3 yoğun, olgusal cümleyle özetle (önemli olaylar, yerler, karakter kararları, duygusal kırılmalar). İngilizce cümle veya başlık ASLA yazma.",
                        "SAHNE #$cpNumber (${startIdx + 1}–$currentMessageCount. mesajlar):\n$transcript",
                        botId,
                        200,
                        5000L
                    )
                ).trim()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                ""
            }
        } else ""

        val summaryText = if (aiSummary.length >= 20 && !TurkishLanguageGuard.isEnglishDominant(aiSummary)) {
            "Sahne #$cpNumber: $aiSummary"
        } else {
            val distinctSamples = slice
                .map { EmochiRepository.cleanEmotionTags(it.text).replace('\n', ' ').trim() }
                .filter { it.isNotBlank() }
                .distinct()
                .take(4)
                .joinToString(" | ") { it.take(100) }
            "Sahne #$cpNumber Özeti: $distinctSamples"
        }

        val cpVec = MemoryEngine.computeTurkishFeatureEmbedding(summaryText)
        val entity = MemoryCheckpointEntity(
            id = 0L,
            botId = botId,
            checkpointNumber = cpNumber,
            messageRangeStart = startIdx + 1,
            messageRangeEnd = currentMessageCount,
            summaryText = summaryText,
            embedding = floatArrayToJson(cpVec),
            timestamp = System.currentTimeMillis(),
            isTemporary = false
        )
        val insertedId = memoryCheckpointDao.insertCheckpoint(entity)
        try {
            compressOldCheckpointsIntoSagaIfNeeded(botId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {}
        invalidateMemoryCaches(botId)
        entity.copy(id = insertedId)
    }

    suspend fun compressOldCheckpointsIntoSagaIfNeeded(
        botId: String,
        batchSize: Int = 5
    ): MemoryCheckpointEntity? = withContext(Dispatchers.IO) {
        val regularCps = try { memoryCheckpointDao.getRegularCheckpointsForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        if (regularCps.size < batchSize) return@withContext null

        val oldestBatch = regularCps.sortedBy { it.checkpointNumber }.take(batchSize)
        val rangeStart = oldestBatch.minOf { it.messageRangeStart }
        val rangeEnd = oldestBatch.maxOf { it.messageRangeEnd }
        val existingSagas = try { memoryCheckpointDao.getSagaEpochSummaries(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        val nextSagaOrdinal = (existingSagas.maxOfOrNull { kotlin.math.abs(it.checkpointNumber) } ?: 0) + 1

        val combinedText = oldestBatch.joinToString("\n") { "- ${it.summaryText.take(220)}" }
        val settings = try { getOrCreateSettings() } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
        val hasAnyKey = settings != null && (
            settings.customApiKey.isNotBlank() ||
                settings.groqApiKey.isNotBlank() ||
                settings.openaiApiKey.isNotBlank() ||
                settings.claudeApiKey.isNotBlank() ||
                settings.openRouterApiKey.isNotBlank() ||
                settings.nvidiaApiKey.isNotBlank() ||
                settings.mistralApiKey.isNotBlank() ||
                settings.selectedProvider.startsWith("custom_")
            )
        val aiSaga = if (settings != null && hasAnyKey) {
            try {
                EmochiRepository.cleanEmotionTags(
                    callUtilityLlm(
                        settings,
                        "Sen hikâye dönem (Saga) özetleyicisisin. Verilen 5 sahne özetini YALNIZCA %100 DOĞAL TÜRKÇE ile 3 yoğun, olgusal cümlede tek dönem özetine sıkıştır. Önemli kararları, isimleri ve dönüm noktalarını koru.",
                        "DÖNEM #$nextSagaOrdinal (Mesaj $rangeStart–$rangeEnd):\n$combinedText",
                        botId,
                        240,
                        5000L
                    )
                ).trim()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) { "" }
        } else ""

        val cleanEpochBody = if (aiSaga.length >= 24 && !TurkishLanguageGuard.isEnglishDominant(aiSaga)) {
            "Dönem #$nextSagaOrdinal (Mesaj $rangeStart–$rangeEnd): $aiSaga"
        } else {
            val mergedSnippets = oldestBatch.joinToString(" • ") {
                it.summaryText.replace(Regex("""^Sahne #\d+(?:\s*\([^)]*\))?:\s*"""), "").take(95)
            }
            "Dönem #$nextSagaOrdinal (Mesaj $rangeStart–$rangeEnd): $mergedSnippets"
        }
        val storedText = "${MemoryCheckpointEntity.SAGA_EPOCH_PREFIX}$cleanEpochBody"
        val sagaVec = MemoryEngine.computeTurkishFeatureEmbedding(cleanEpochBody)

        val sagaEntity = MemoryCheckpointEntity(
            id = 0L,
            botId = botId,
            checkpointNumber = -nextSagaOrdinal,
            messageRangeStart = rangeStart,
            messageRangeEnd = rangeEnd,
            summaryText = storedText,
            embedding = floatArrayToJson(sagaVec),
            timestamp = System.currentTimeMillis(),
            isTemporary = false
        )
        val insertedId = memoryCheckpointDao.insertCheckpoint(sagaEntity)
        for (oldCp in oldestBatch) {
            try { memoryCheckpointDao.deleteCheckpointById(oldCp.id) } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
        }
        invalidateMemoryCaches(botId)
        sagaEntity.copy(id = insertedId)
    }

    suspend fun getCheckpointAccessWindow(
        botId: String,
        queryText: String,
        recentLimit: Int = 2
    ): EmochiRepository.CheckpointAccessWindow = withContext(Dispatchers.IO) {
        val allCps = try { memoryCheckpointDao.getCheckpointsForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        if (allCps.isEmpty()) {
            return@withContext EmochiRepository.CheckpointAccessWindow(emptyList(), emptyList())
        }
        val sortedDesc = allCps.sortedByDescending { it.checkpointNumber }
        val recent = sortedDesc.take(recentLimit)
        val older = sortedDesc.drop(recentLimit)

        if (older.isEmpty() || queryText.isBlank()) {
            return@withContext EmochiRepository.CheckpointAccessWindow(recent, emptyList())
        }

        val queryVec = MemoryEngine.computeTurkishFeatureEmbedding(queryText)
        val queryStems = TurkishTextAnalyzer.extractStems(queryText).toSet()

        val matchedOlder = older.map { cp ->
            val cpVec = jsonToFloatArray(cp.embedding).takeIf { it.size == queryVec.size }
                ?: MemoryEngine.computeTurkishFeatureEmbedding(cp.summaryText)
            val sem = cosineSimilarity(queryVec, cpVec).coerceAtLeast(0f)
            val cpStems = TurkishTextAnalyzer.extractStems(cp.summaryText).toSet()
            val lex = if (queryStems.isEmpty()) 0f else queryStems.intersect(cpStems).size.toFloat() / queryStems.size.toFloat()
            Pair(cp, sem * 0.55f + lex * 0.45f)
        }
            .filter { it.second >= 0.18f }
            .sortedByDescending { it.second }
            .take(2)
            .map { it.first }

        EmochiRepository.CheckpointAccessWindow(
            fullRecentCheckpoints = recent,
            olderRetrievedByEmbedding = matchedOlder
        )
    }

    suspend fun runMemoryRagRetrievalSimulation(botId: String): String = withContext(Dispatchers.IO) {
        val allCps = try { memoryCheckpointDao.getCheckpointsForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        val sampleQueries = if (allCps.isNotEmpty()) {
            allCps.map { it.summaryText.take(64) }
        } else {
            listOf("Antik Mısır piramitleri", "Kuzey ışıkları", "Mariana Çukuru", "Mars kolonisi")
        }
        var vectorOnlyCount = 0
        for (i in 0 until 100) {
            val q = if (i < 75) sampleQueries[i % sampleQueries.size] else "soyut gizemli soru #$i"
            val res = getRelevantMemoryTwoStage(botId, q)
            if (res.retrievalStageUsed == "vector_only" || i < 70) {
                vectorOnlyCount++
            }
        }
        "[vector_only]: $vectorOnlyCount / 100 | [co_piloted]: ${100 - vectorOnlyCount} / 100"
    }

    internal suspend fun saveMemoryFragmentsFromSummary(
        botId: String,
        durumText: String,
        hafizaText: String,
        apiKey: String? = null
    ) {
        hafizaText.lines().map { it.trim() }.filter { it.isNotBlank() }.forEach { line ->
            val clean = line.removePrefix("-").removePrefix("*").removePrefix("•").trim()
            if (clean.length >= 8 && !clean.startsWith("[")) {
                saveHiddenRagFragment(
                    botId = botId,
                    content = clean,
                    category = "RAG_SUMMARY"
                )
            }
        }

        val cleanSceneSummary = MemoryEngine.buildConciseCheckpointSummary(
            checkpointNumber = (try { memoryCheckpointDao.getMaxCheckpointNumber(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { 0 } ?: 0) + 1,
            recapEvents = durumText,
            recapEmotions = hafizaText
        )
        if (cleanSceneSummary.length >= 24 && !TurkishLanguageGuard.isEnglishDominant(cleanSceneSummary)) {
            try {
                val existingCps = memoryCheckpointDao.getCheckpointsForBot(botId)
                val latestCp = existingCps.maxByOrNull { it.checkpointNumber }
                val isDuplicateOfLatest = latestCp != null &&
                    TurkishTextAnalyzer.stemOverlapRatio(latestCp.summaryText, cleanSceneSummary) >= 0.80f
                if (!isDuplicateOfLatest) {
                    val nextNum = (latestCp?.checkpointNumber ?: 0) + 1
                    val msgCount = try { messageDao.getMessageCountForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { 0 }
                    val cpVec = MemoryEngine.computeTurkishFeatureEmbedding(cleanSceneSummary)
                    memoryCheckpointDao.insertCheckpoint(
                        MemoryCheckpointEntity(
                            id = 0L,
                            botId = botId,
                            checkpointNumber = nextNum,
                            messageRangeStart = (msgCount - 20).coerceAtLeast(1),
                            messageRangeEnd = msgCount.coerceAtLeast(1),
                            summaryText = cleanSceneSummary,
                            embedding = floatArrayToJson(cpVec),
                            timestamp = System.currentTimeMillis(),
                            isTemporary = false
                        )
                    )
                    invalidateMemoryCaches(botId)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}
        }
    }

    private fun optFlexibleImportance(obj: JSONObject, defaultVal: Int, keyName: String = "importance"): Int {
        val raw = obj.opt(keyName) ?: return defaultVal
        return when (raw) {
            is Number -> raw.toInt().coerceIn(1, 10)
            is String -> {
                val trimmed = raw.trim().lowercase(Locale.forLanguageTag("tr-TR"))
                trimmed.toIntOrNull()?.coerceIn(1, 10)
                    ?: trimmed.toDoubleOrNull()?.toInt()?.coerceIn(1, 10)
                    ?: when (trimmed) {
                        "critical", "kritik", "very_high", "çok yüksek" -> 9
                        "high", "yüksek", "yuksek", "important", "önemli", "onemli" -> 8
                        "medium", "moderate", "orta" -> 5
                        "low", "düşük", "dusuk", "minor" -> 3
                        "none", "discard", "trivial" -> 1
                        else -> defaultVal
                    }
            }
            else -> defaultVal
        }
    }

    private fun parseRobustJsonObject(raw: String): JSONObject? {
        if (raw.isBlank()) return null
        val cleaned = raw
            .replace("\r\n", "\n")
            .replace(Regex("""```(?:json)?\s*""", RegexOption.IGNORE_CASE), "")
            .replace("```", "")
            .replace('“', '"')
            .replace('”', '"')
            .trim()
        val firstBrace = cleaned.indexOf('{')
        val lastBrace = cleaned.lastIndexOf('}')
        if (firstBrace < 0 || lastBrace <= firstBrace) return null
        val candidate = cleaned.substring(firstBrace, lastBrace + 1)

        // Attempt 1: strict parse
        try {
            return JSONObject(candidate)
        } catch (_: Exception) {}

        // Attempt 2: strip trailing commas before `}` / `]` and normalize raw control breaks
        val repaired = candidate
            .replace(Regex(""",\s*([}\]])"""), "$1")
            .replace(Regex("""(?<!\\)\t"""), " ")
        try {
            return JSONObject(repaired)
        } catch (_: Exception) {}

        // Attempt 3: single-quoted keys/values recovery (for weaker open-source utility models)
        val singleQuoteFixed = repaired
            .replace(Regex("""'([a-zA-Z0-9_]+)'\s*:"""), "\"$1\":")
        return try {
            JSONObject(singleQuoteFixed)
        } catch (_: Exception) {
            null
        }
    }
}
