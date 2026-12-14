package com.example.data.managers

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.example.data.local.AppDatabase
import com.example.data.local.BotEntity
import com.example.data.local.CastMemberEntity
import com.example.data.local.CharacterEmotionEntity
import com.example.data.local.EmotionHistoryEntity
import com.example.data.local.EmotionState
import com.example.data.local.MalformedOutputLogEntity
import com.example.data.local.MilestoneDefinitions
import com.example.data.local.MilestoneEntity
import com.example.data.local.PendingReappraisalEntity
import com.example.data.local.PersonalityProfile
import com.example.data.local.PrimaryEmotions
import com.example.data.local.PromptViolationLogEntity
import com.example.data.local.RelationshipAxes
import com.example.data.local.SelfCheckData
import com.example.data.local.SelfCheckFailureLogEntity
import com.example.data.local.SensitiveTriggerEntity
import com.example.data.local.TimePerceptionMismatchLogEntity
import com.example.data.local.UserSettingsEntity
import com.example.data.local.WorldAtmosphere
import com.example.data.local.WorldState
import com.example.data.repository.BaselineEmotionEngine
import com.example.data.repository.CastDetectorEngine
import com.example.data.repository.ContextMultiplierConfig
import com.example.data.repository.EmochiRepository
import com.example.data.repository.EmotionEngine
import com.example.data.repository.KeyCharacter
import com.example.data.repository.TimePerceptionEngine
import com.example.data.repository.TurkishTextAnalyzer
import com.example.util.SentimentAnalysisResult
import com.example.util.UserMood
import com.example.util.UserSentimentAnalyzer
import com.example.work.BackgroundEmotionAuditWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Faz 4 — Duygu motoru (`[[STATE_JSON]]`), Hikâye Zamanı & Yaş ilerletme (`advanceStoryTime`),
 * Başlangıç Duygu Analizi (`runBaselineAnalysis`), Hassas Tetikler (`SensitiveTrigger`),
 * Duygusal Olgunlaşma (`PendingReappraisal`), Duygu Düzenleme ve Dönüm Noktaları (`Milestone`)
 * koordinatörü.
 *
 * Single Source of Truth: [lastUnlockedMilestoneMap], [activeInSceneCastMap],
 * [lastDetectedUserToneMap], [lastTriggerMessageIndexMap], [lastNarrativeMilestoneMsgCountMap],
 * ve [baselineResultCache] bu sınıfa aittir.
 */
class EmotionAndTimeCoordinator(
    private val db: AppDatabase,
    private val context: Context?,
    private val managers: ManagerIndex,
    private val memoryVaultCoordinator: MemoryVaultCoordinator,
    private val parseKeyCharacters: (String) -> List<KeyCharacter>,
    private val getOrCreateSettings: suspend () -> UserSettingsEntity,
    private val getRegenerateCount: (String) -> Int,
    private val callUtilityLlm: suspend (
        settings: UserSettingsEntity,
        systemPrompt: String,
        userMessage: String,
        botId: String,
        maxTokens: Int,
        timeoutMs: Long
    ) -> String
) {
    private val botDao = db.botDao()
    private val messageDao = db.messageDao()
    private val emotionDao = db.characterEmotionDao()
    private val promptViolationLogDao = db.promptViolationLogDao()
    private val castMemberDao = db.castMemberDao()
    private val emotionHistoryDao = db.emotionHistoryDao()
    private val selfCheckFailureLogDao = db.selfCheckFailureLogDao()
    private val sensitiveTriggerDao = db.sensitiveTriggerDao()
    private val pendingReappraisalDao = db.pendingReappraisalDao()
    private val malformedOutputLogDao = db.malformedOutputLogDao()
    private val trLocale = Locale.forLanguageTag("tr-TR")

    internal val lastUnlockedMilestoneMap = ConcurrentHashMap<String, MilestoneEntity>()
    internal val activeInSceneCastMap = ConcurrentHashMap<String, MutableMap<String, Int>>()
    internal val lastDetectedUserToneMap = ConcurrentHashMap<String, String>()
    internal val lastTriggerMessageIndexMap = ConcurrentHashMap<String, Int>()
    internal val lastNarrativeMilestoneMsgCountMap = ConcurrentHashMap<String, Int>()
    private val baselineResultCache = ConcurrentHashMap<String, BaselineEmotionEngine.BaselineAnalysisResult>()
    private val sameSceneTurnCounterMap = ConcurrentHashMap<String, Int>()
    private val layer1TimeUpdatedMap = ConcurrentHashMap<String, Boolean>()

    fun clearBotEmotionMaps(botId: String, clearToneAndTriggers: Boolean = true) {
        lastNarrativeMilestoneMsgCountMap.remove(botId)
        activeInSceneCastMap.remove(botId)
        lastUnlockedMilestoneMap.remove(botId)
        sameSceneTurnCounterMap.remove(botId)
        layer1TimeUpdatedMap.remove(botId)
        if (clearToneAndTriggers) {
            lastDetectedUserToneMap.remove(botId)
            lastTriggerMessageIndexMap.remove(botId)
            lastTriggerMessageIndexMap.keys.removeAll { it.startsWith("$botId:") }
        }
    }

    fun clearTurnRollbackEmotionMaps(botId: String) {
        lastUnlockedMilestoneMap.remove(botId)
        lastNarrativeMilestoneMsgCountMap.remove(botId)
        lastDetectedUserToneMap.remove(botId)
        sameSceneTurnCounterMap.remove(botId)
        layer1TimeUpdatedMap.remove(botId)
    }

    fun clearRewindEmotionMaps(botId: String) {
        lastTriggerMessageIndexMap.keys.removeAll { it.startsWith("$botId:") }
        lastNarrativeMilestoneMsgCountMap.remove(botId)
        activeInSceneCastMap.remove(botId)
        lastUnlockedMilestoneMap.remove(botId)
        sameSceneTurnCounterMap.remove(botId)
        layer1TimeUpdatedMap.remove(botId)
    }

    fun getTurnsSinceLastTimeChange(botId: String): Int =
        sameSceneTurnCounterMap[botId] ?: 0

    fun recordNoTimeChangeTurn(botId: String): Int =
        sameSceneTurnCounterMap.merge(botId, 1, Int::plus) ?: 1

    fun resetSameSceneTurnCounter(botId: String) {
        sameSceneTurnCounterMap[botId] = 0
    }

    fun consumeLayer1TimeUpdateFlag(botId: String): Boolean =
        layer1TimeUpdatedMap.remove(botId) == true

    fun consumeLastUnlockedMilestone(botId: String): MilestoneEntity? =
        lastUnlockedMilestoneMap.remove(botId)

    fun setLastDetectedUserTone(botId: String, tone: String) {
        if (tone.isNotBlank()) lastDetectedUserToneMap[botId] = tone
    }

    fun getLastDetectedUserTone(botId: String): String? =
        lastDetectedUserToneMap[botId]

    // ── Active In-Scene Cast Tracking ─────────────────────────────────────────

    internal fun recordActiveInSceneCast(botId: String, names: Set<String>, currentMessageIndex: Int) {
        if (names.isEmpty()) return
        val map = activeInSceneCastMap.getOrPut(botId) { ConcurrentHashMap() }
        val safeIdx = currentMessageIndex.coerceAtLeast(1)
        names.forEach { name ->
            if (name.isNotBlank()) map[name] = safeIdx
        }
        map.entries.removeIf { (_, seenAt) -> safeIdx - seenAt > 6 }
    }

    internal fun getFreshActiveInSceneCast(botId: String, currentMessageIndex: Int): Set<String> {
        val map = activeInSceneCastMap[botId] ?: return emptySet()
        val safeIdx = currentMessageIndex.coerceAtLeast(1)
        map.entries.removeIf { (_, seenAt) -> safeIdx - seenAt > 6 }
        return map.keys.toSet()
    }

    // ── Milestones (System #18) ───────────────────────────────────────────────

    fun getMilestonesFlow(botId: String): Flow<List<MilestoneEntity>> =
        db.milestoneDao().getMilestonesFlow(botId)

    suspend fun getMilestonesForBot(botId: String): List<MilestoneEntity> =
        db.milestoneDao().getMilestonesForBot(botId)

    suspend fun getRecentMilestonesForBot(botId: String, limit: Int = 3): List<MilestoneEntity> =
        db.milestoneDao().getRecentMilestonesForBot(botId, limit)

    suspend fun checkAndSaveMilestone(
        botId: String,
        affection: Int,
        trust: Int,
        reachedAt: Long = System.currentTimeMillis(),
        previousAffection: Int? = null,
        previousTrust: Int? = null,
        messageCount: Int? = null,
        suppressBaselineSpam: Boolean = false
    ): MilestoneEntity? {
        val milestoneDao = db.milestoneDao()
        val reached = milestoneDao.getReachedMilestoneTypes(botId).toMutableSet()
        val bot = try { botDao.getBotById(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
        val dayCounter = bot?.storyDayCounter ?: 1L
        val calDate = bot?.storyCalendarDate.orEmpty()
        var highestNewlyUnlocked: MilestoneEntity? = null

        val baselineEmo = if (suppressBaselineSpam && bot != null) {
            try { getStoredBaselineResult(bot).baselineEmotionState } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
        } else null

        for (def in MilestoneDefinitions.all) {
            if (def.type in reached || milestoneDao.hasMilestoneKey(botId, def.type)) continue
            val value = if (def.field == "affection") affection else trust
            if (value >= def.threshold) {
                if (suppressBaselineSpam) {
                    val prevVal = if (def.field == "affection") {
                        previousAffection ?: baselineEmo?.affection ?: 50
                    } else {
                        previousTrust ?: baselineEmo?.trust ?: 50
                    }
                    val baselineVal = if (def.field == "affection") (baselineEmo?.affection ?: 50) else (baselineEmo?.trust ?: 50)
                    val crossedUpward = prevVal < def.threshold && baselineVal < def.threshold
                    val enoughMessages = (messageCount ?: 0) >= 6
                    if (baselineVal >= def.threshold || !crossedUpward || !enoughMessages) {
                        // Never spam DB or toast with Day-1 thresholds already satisfied by baseline!
                        continue
                    }
                }
                val stampedTitle = MilestoneDefinitions.buildStampedTitle(
                    baseTitle = "${def.title} (${def.threshold})",
                    storyDayCounter = dayCounter,
                    storyCalendarDate = calDate
                )
                val milestone = MilestoneEntity(
                    id = "${botId}_${def.type}",
                    botId = botId,
                    type = def.type,
                    title = stampedTitle,
                    emoji = def.emoji,
                    affectionAtTime = affection,
                    trustAtTime = trust,
                    reachedAt = reachedAt
                )
                milestoneDao.insertMilestone(milestone)
                reached.add(def.type)
                highestNewlyUnlocked = milestone
            }
        }
        return highestNewlyUnlocked
    }

    suspend fun recordNarrativeMilestone(
        botId: String,
        rawKey: String,
        rawTitle: String,
        rawDescription: String = "",
        affection: Int? = null,
        trust: Int? = null,
        reachedAt: Long = System.currentTimeMillis(),
        currentMessageCount: Int? = null,
        enforceAntiSpam: Boolean = false
    ): MilestoneEntity? {
        val cleanTitle = rawTitle.trim()
        val normalizedKey = MilestoneDefinitions.normalizeMilestoneKey(
            rawKey = rawKey.ifBlank { cleanTitle },
            narrativePrefix = true
        )
        if (normalizedKey.isBlank() || cleanTitle.isBlank()) return null

        val milestoneDao = db.milestoneDao()
        if (milestoneDao.hasMilestoneKey(botId, normalizedKey)) return null

        val existingMilestones = try { milestoneDao.getMilestonesForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        val duplicateTitle = existingMilestones.any { existing ->
            val overlap = TurkishTextAnalyzer.stemOverlapRatio(existing.displayTitle, cleanTitle)
            existing.displayTitle.equals(cleanTitle, ignoreCase = true) || overlap >= 0.62f
        }
        if (duplicateTitle) return null

        if (enforceAntiSpam) {
            val msgCount = currentMessageCount ?: try { messageDao.getMessageCountForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { 0 }
            if (msgCount < 8) return null
            val lastNarrMsgCount = lastNarrativeMilestoneMsgCountMap[botId] ?: 0
            val existingNarrCount = existingMilestones.count { it.isNarrative }
            val lastNarrTime = existingMilestones.filter { it.isNarrative }.maxOfOrNull { it.reachedAt } ?: 0L
            val msgsSinceLast = msgCount - lastNarrMsgCount
            if (lastNarrMsgCount > 0 && msgsSinceLast < 12) return null
            if (lastNarrTime > 0L && (reachedAt - lastNarrTime) < 10 * 60_000L && msgsSinceLast < 10) return null
            if (existingNarrCount >= (msgCount / 10).coerceAtLeast(1)) return null
        }

        val bot = try { botDao.getBotById(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
        val emo = try { bot?.let { EmotionState.fromJson(it.emotionState) } } catch (_: Exception) { null }
        val effAff = (affection ?: emo?.affection ?: 50).coerceIn(0, 100)
        val effTrust = (trust ?: emo?.trust ?: 50).coerceIn(0, 100)
        val stampedTitle = MilestoneDefinitions.buildStampedTitle(
            baseTitle = cleanTitle,
            description = rawDescription,
            storyDayCounter = bot?.storyDayCounter ?: 1L,
            storyCalendarDate = bot?.storyCalendarDate.orEmpty()
        )
        val milestone = MilestoneEntity(
            id = "${botId}_${normalizedKey}",
            botId = botId,
            type = normalizedKey,
            title = stampedTitle,
            emoji = "✦",
            affectionAtTime = effAff,
            trustAtTime = effTrust,
            reachedAt = reachedAt
        )
        milestoneDao.insertMilestone(milestone)
        if (currentMessageCount != null && currentMessageCount > 0) {
            lastNarrativeMilestoneMsgCountMap[botId] = currentMessageCount
        }
        return milestone
    }

    // ── Character Name Normalization & Duplicate Emotion Cleanup ──────────────

    fun normalizeCharacterName(rawName: String, definedCharacters: List<KeyCharacter> = emptyList()): String {
        if (rawName.isBlank()) return ""

        val prefixes = listOf(
            "dr.", "dr ", "doctor", "doktor", "mr.", "mr ", "mrs.", "mrs ", "ms.", "ms ",
            "bayan", "bay", "prof.", "prof ", "sir", "lady", "komiser", "dedektif", "kaptan",
            "captain", "ajan", "agent", "yüzbaşı", "teğmen", "başkomiser"
        )

        var cleaned = rawName.trim()
        val cleanedLowerRoot = cleaned.lowercase(Locale.ROOT)
        val cleanedLowerTr = cleaned.lowercase(trLocale)
        for (prefix in prefixes) {
            if (cleanedLowerRoot.startsWith(prefix) || cleanedLowerTr.startsWith(prefix)) {
                cleaned = cleaned.substring(prefix.length).trim()
                break
            }
        }

        val lowerCleaned = cleaned.lowercase(trLocale).replace("\u0307", "").replace(Regex("\\s+"), " ")

        for (kc in definedCharacters) {
            val kcNameClean = kc.name.trim()
            val kcLower = kcNameClean.lowercase(trLocale).replace("\u0307", "").replace(Regex("\\s+"), " ")

            if (lowerCleaned == kcLower || lowerCleaned.contains(kcLower) || kcLower.contains(lowerCleaned)) {
                return kcNameClean
            }
        }

        return cleaned.split(" ").filter { it.isNotBlank() }.joinToString(" ") { word ->
            word.lowercase(trLocale).replaceFirstChar { if (it.isLowerCase()) it.titlecase(trLocale) else it.toString() }
        }
    }

    suspend fun mergeDuplicateCharacterEmotions(botId: String) {
        val bot = botDao.getBotById(botId) ?: return
        val keyChars = parseKeyCharacters(bot.keyCharactersJson)
        val emotions = emotionDao.getEmotionsForBot(botId)
        if (emotions.isEmpty()) return

        val grouped = mutableMapOf<String, MutableList<CharacterEmotionEntity>>()
        for (item in emotions) {
            val normalized = normalizeCharacterName(item.characterName, keyChars)
            grouped.getOrPut(normalized) { mutableListOf() }.add(item)
        }

        for ((normName, list) in grouped) {
            if (list.size > 1) {
                val keep = list.last()
                val updatedKeep = keep.copy(characterName = normName)
                emotionDao.insertOrUpdate(updatedKeep)

                for (toDelete in list) {
                    if (toDelete.id != keep.id) {
                        emotionDao.deleteEmotionById(toDelete.id)
                    }
                }
            } else if (list.first().characterName != normName) {
                emotionDao.insertOrUpdate(list.first().copy(characterName = normName))
            }
        }
    }

    // ── STATE_JSON Extraction & Story Time Advancement ────────────────────────

    fun extractStateJson(rawResponse: String): JSONObject? {
        if (rawResponse.isBlank()) return null

        fun tryParse(raw: String): JSONObject? {
            return try {
                EmotionEngine.resolveAliases(JSONObject(raw))
            } catch (_: Exception) {
                try {
                    val fixed = raw
                        .replace(Regex("""'([^']*)'"""), "\"$1\"")
                        .replace(Regex(""",\s*([}\]])"""), "$1")
                        .let { s -> if (!s.trimEnd().endsWith("}")) "$s}" else s }
                    EmotionEngine.resolveAliases(JSONObject(fixed))
                } catch (_: Exception) { null }
            }
        }

        val allTagMatches = Regex("""(?is)\[\[STATE(?:_JSON)?\s*(\{.*?\})\s*\]\]""")
            .findAll(rawResponse).toList()
        if (allTagMatches.isNotEmpty()) {
            val last = allTagMatches.last().groupValues[1]
            val obj = tryParse(last)
            if (obj != null) return obj
        }

        val codeBlockMatch = Regex("""(?is)```(?:json)?\s*(\{.*?"(?:primary_emotions|relationship_axes|aff|pe|ra)".*?\})\s*```""")
            .find(rawResponse)
        if (codeBlockMatch != null) {
            val obj = tryParse(codeBlockMatch.groupValues[1])
            if (obj != null) return obj
        }

        val rawJsonMatch = Regex("""(?is)(\{(?:[^{}]|\{[^{}]*\}|\{(?:[^{}]|\{[^{}]*\})*\})*"(?:primary_emotions|relationship_axes|aff|pe|ra)"[^{]*\})""")
            .find(rawResponse)
        if (rawJsonMatch != null) {
            val obj = tryParse(rawJsonMatch.groupValues[1])
            if (obj != null) return obj
        }

        return null
    }

    fun calculateAffectionDifficultyMultiplier(aiName: String, personality: String, scenario: String): Double {
        val combined = "$aiName $personality $scenario".lowercase(trLocale).replace("\u0307", "")
        return when {
            combined.contains("patron") || combined.contains("boss") || combined.contains("yönetici") ||
            combined.contains("müdür") || combined.contains("ceo") || combined.contains("öğretmen") ||
            combined.contains("hoca") || combined.contains("profesör") || combined.contains("doktor") ||
            combined.contains("komutan") || combined.contains("subay") || combined.contains("amir") ||
            combined.contains("ünlü") || combined.contains("idol") || combined.contains("kral") ||
            combined.contains("imparator") -> 0.75

            combined.contains("yabancı") || combined.contains("yeni tanış") || combined.contains("müşteri") ||
            combined.contains("barista") || combined.contains("resepsiyonist") || combined.contains("garson") ||
            combined.contains("sürücü") || combined.contains("taksi") -> 0.9

            combined.contains("çocukluk arkadaşı") || combined.contains("eski dost") || combined.contains("sevgili") ||
            combined.contains("eş ") || combined.contains("nişanlı") || combined.contains("aşık") ||
            combined.contains("partner") || combined.contains("anne") || combined.contains("baba") ||
            combined.contains("kardeş") || combined.contains("karı") || combined.contains("koca") -> 1.4

            else -> 1.1
        }
    }

    suspend fun advanceStoryTime(
        botId: String,
        deltaDays: Int,
        newSceneTime: String? = null,
        currentEmotionOverride: EmotionState? = null
    ): EmochiRepository.StoryTimeAdvanceResult? {
        val bot = botDao.getBotById(botId) ?: return null
        val safeDeltaDays = deltaDays.coerceIn(0, 3650)
        val validatedScene = TimePerceptionEngine.validateSceneTime(newSceneTime)
        if (safeDeltaDays <= 0 && validatedScene == null) return null

        val effectiveDateInput = if (bot.hasExplicitStoryDate) bot.storyCalendarDate else ""
        val (computedDate, newDayCounter, newAge) = TimePerceptionEngine.advanceCalendarDateAndCheckAge(
            currentCalendarDateStr = effectiveDateInput,
            currentDayCounter = bot.storyDayCounter,
            elapsedDaysToAdd = safeDeltaDays,
            birthDateStr = bot.birthDate,
            initialAge = bot.initialAge
        )
        val finalCalendarDate = if (bot.hasExplicitStoryDate) computedDate else ""

        var decayResult: EmotionEngine.DecayResult? = null
        var nextEmotionJson = bot.emotionState
        if (safeDeltaDays > 0) {
            val baseEmotionState = currentEmotionOverride ?: EmotionState.fromJson(bot.emotionState)
            val baselineState = getStoredBaselineResult(bot).baselineEmotionState
            val dr = EmotionEngine.applyNaturalEmotionalDecayWithNote(
                currentState = baseEmotionState,
                storyDaysSkipped = safeDeltaDays,
                regulationCapacity = bot.emotionalRegulationCapacity,
                baseline = baselineState
            )
            decayResult = dr
            nextEmotionJson = dr.state.toJson()
            if (dr.promptNote.isNotBlank()) {
                memoryVaultCoordinator.setPendingDecayNote(botId, dr.promptNote)
            }
        }

        val finalSceneTime = validatedScene ?: bot.sceneTime
        val updatedWorldStateJson = if (validatedScene != null) {
            val ws = WorldState.fromJson(bot.worldAtmosphere)
            val prettyTimeOfDay = TimePerceptionEngine.prettySceneTime(validatedScene)
                .ifBlank { ws.meso.timeOfDay }
            ws.copy(meso = ws.meso.copy(timeOfDay = prettyTimeOfDay)).toJson()
        } else {
            bot.worldAtmosphere
        }

        val prevSceneNorm = TimePerceptionEngine.validateSceneTime(bot.sceneTime)
        val sceneActuallyChanged = validatedScene != null && validatedScene != prevSceneNorm
        val updatedBot = bot.copy(
            storyCalendarDate = finalCalendarDate,
            storyDayCounter = newDayCounter,
            currentAge = if (safeDeltaDays > 0) newAge else bot.currentAge,
            sceneTime = finalSceneTime,
            emotionState = nextEmotionJson,
            worldAtmosphere = updatedWorldStateJson,
            updatedAt = System.currentTimeMillis()
        )
        botDao.insertOrUpdate(updatedBot)
        if (safeDeltaDays > 0 || sceneActuallyChanged) {
            sameSceneTurnCounterMap[botId] = 0
        }

        if (safeDeltaDays > 0) {
            if (finalCalendarDate.isNotBlank()) {
                try { managers.castMemberManager.updateCastMembersAgeForBot(bot.id, finalCalendarDate) } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
            }
            try {
                val msgCount = try { messageDao.getMessagesForBotList(bot.id).size } catch (ce: CancellationException) { throw ce } catch (_: Exception) { 0 }
                memoryVaultCoordinator.reapExpiredMemories(bot.id, newDayCounter, msgCount)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}
            try {
                expireStaleReappraisals(
                    botId = bot.id,
                    currentStoryDay = newDayCounter,
                    regulationCapacity = bot.emotionalRegulationCapacity,
                    elapsedJumpDays = safeDeltaDays
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}
        }

        return EmochiRepository.StoryTimeAdvanceResult(
            updatedBot = updatedBot,
            deltaDays = safeDeltaDays,
            newSceneTime = validatedScene,
            decayResult = decayResult
        )
    }

    // ── Full-History Timeline Recalibration (New Version Migration Helper) ────

    private data class MessageTimelinePoint(
        val index: Int,
        val messageId: String,
        val timestamp: Long,
        val role: String,
        val storyDay: Long,
        val sceneTime: String
    )

    private data class AiTimelineTransition(
        val messageIndex: Int,
        val storyDay: Long,
        val sceneTime: String?
    )

    /**
     * Tüm sohbet mesajlarını (mesaj #1'den son mesaja) kronolojik olarak tarayıp
     * hikâye gününü (`storyDayCounter`), Türkçe takvim tarihini (`storyCalendarDate`),
     * sahne vaktini (`sceneTime`), dünya atmosferi vaktini, karakter yaşını,
     * `MemoryEventEntity` gün/tarih damgalarını ve aktif `MessageVersionEntity`
     * kayıtlarını tek atomik işlemde doğru zamana hizalar.
     *
     * Katman 1 (Deterministik tam tarama) her zaman çalışır; çevrimiçi Utility AI
     * mevcutsa Katman 2 doğrulamasıyla edebi geçişleri iyileştirir.
     */
    suspend fun recalibrateTimelineFromAllMessages(
        botId: String
    ): EmochiRepository.TimelineRecalibrationResult? = withContext(Dispatchers.IO) {
        val bot = botDao.getBotById(botId) ?: return@withContext null
        val allMessages = messageDao.getMessagesForBotList(botId)
            .filter { it.status != "error" && it.text.isNotBlank() }
            .sortedBy { it.timestamp }

        val previousDay = bot.storyDayCounter.coerceAtLeast(1L)
        val previousSceneTime = bot.sceneTime

        // Day 1 takvim çapasını idempotent biçimde bul (butona iki kez basılırsa çift saymaz)
        val memoryEventDao = db.memoryEventDao()
        val messageVersionDao = db.messageVersionDao()
        val existingEvents = try {
            memoryEventDao.getActiveEvents(botId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList()
        }

        var day1CalendarDate = if (bot.hasExplicitStoryDate) {
            val day1EventDate = existingEvents
                .filter { it.storyDayIndex == 1L && TimePerceptionEngine.isValidIsoCalendarDate(it.storyCalendarDateStr) }
                .minByOrNull { it.timestamp }
                ?.storyCalendarDateStr
                .orEmpty()
            when {
                day1EventDate.isNotBlank() -> day1EventDate
                TimePerceptionEngine.isValidIsoCalendarDate(bot.storyCalendarDate) -> {
                    val offset = (previousDay - 1L).coerceIn(0L, 3650L).toInt()
                    TimePerceptionEngine.shiftIsoCalendarDate(bot.storyCalendarDate, -offset)
                }
                else -> ""
            }
        } else ""

        // Başlangıç sahne vaktini senaryodan ve açılış mesajından çıkar
        val scenarioOpeningText = buildString {
            if (bot.scenario.isNotBlank()) appendLine(bot.scenario)
            val firstMsg = allMessages.firstOrNull()
            if (firstMsg != null) append(firstMsg.text)
        }
        val initialJump = TimePerceptionEngine.parseStoryTimeAdvance(
            narrativeText = scenarioOpeningText,
            currentSceneTime = "",
            allowNarrativeFallback = true
        )
        var runningDay = 1L
        var runningSceneTime = TimePerceptionEngine.validateSceneTime(initialJump.newSceneTime).orEmpty()

        // ── PASS 1: Tüm mesajlar üzerinde kronolojik deterministik tarama ─────
        val points = ArrayList<MessageTimelinePoint>(allMessages.size)
        val deterministicTransitionIndices = mutableSetOf<Int>()
        var lastUserText = ""

        allMessages.forEachIndexed { idx, msg ->
            val cleanText = com.example.util.ResponseSanitizer
                .stripAllInternalProtocolBlocks(msg.text)
                .trim()
            val isOoc = UserSentimentAnalyzer.isPureOocMessage(cleanText)

            if (msg.role == "user") {
                if (!isOoc) {
                    val validated = TimePerceptionEngine.parseStoryTimeAdvance(
                        narrativeText = cleanText,
                        currentSceneTime = runningSceneTime,
                        userMessageText = cleanText,
                        allowNarrativeFallback = true
                    )
                    if (validated.daysToAdvance > 0 || (validated.newSceneTime != null && validated.newSceneTime != runningSceneTime)) {
                        runningDay += validated.daysToAdvance
                        if (validated.newSceneTime != null) runningSceneTime = validated.newSceneTime
                        deterministicTransitionIndices.add(idx)
                    }
                    lastUserText = cleanText
                }
            } else {
                if (!isOoc) {
                    val validated = TimePerceptionEngine.parseStoryTimeAdvance(
                        narrativeText = cleanText,
                        currentSceneTime = runningSceneTime,
                        userMessageText = lastUserText,
                        allowNarrativeFallback = true
                    )
                    if (validated.daysToAdvance > 0 || (validated.newSceneTime != null && validated.newSceneTime != runningSceneTime)) {
                        runningDay += validated.daysToAdvance
                        if (validated.newSceneTime != null) runningSceneTime = validated.newSceneTime
                        deterministicTransitionIndices.add(idx)
                    }
                }
            }

            points.add(
                MessageTimelinePoint(
                    index = idx,
                    messageId = msg.id,
                    timestamp = msg.timestamp,
                    role = msg.role,
                    storyDay = runningDay,
                    sceneTime = runningSceneTime
                )
            )
        }

        // ── PASS 2: Çevrimiçi Utility AI ile bağlamsal doğrulama & iyileştirme ─
        var usedAi = false
        var aiReason = ""
        val finalPoints = points.toMutableList()

        if (allMessages.isNotEmpty()) {
            try {
                val settings = getOrCreateSettings()
                val digest = buildTimelineAuditDigest(
                    bot = bot,
                    messages = allMessages,
                    points = points,
                    transitionIndices = deterministicTransitionIndices,
                    day1CalendarDate = day1CalendarDate
                )
                val sysPrompt = buildString {
                    appendLine("Sen bir hikâye kronolojisi ve zaman çizelgesi denetçisisin.")
                    appendLine("Sana verilen sohbet mesajlarını baştan sona kronolojik olarak incele ve gerçek hikâye zamanını çıkar.")
                    appendLine("KRİTİK KURALLAR:")
                    appendLine("1. Geçmiş anılar (flashback: 'geçen yıl', 'dün gece hatırladım', 'çocukken') ve gelecek planları ('yarın buluşalım', 'haftaya gideriz') zamanı ASLA ilerletmez.")
                    appendLine("2. Sadece gerçekten yaşanan zaman geçişlerini (uyuyup uyanma, 'ertesi sabah', '3 gün sonra', sahne vakti değişimi) say.")
                    appendLine("3. Sahne vakitleri yalnızca şu 6 değerden biri olabilir: \"sabah\", \"öğle\", \"öğleden sonra\", \"akşam\", \"gece\", \"gece yarısı\".")
                    appendLine("4. story_day 1'den başlar ve asla geriye gitmez (monoton artan).")
                    appendLine("5. Aynı sahnedeki sıradan sohbetlerde günü veya vakti gereksiz yere ilerletme.")
                    appendLine("SADECE aşağıdaki geçerli JSON nesnesini döndür, başka açıklama ekleme:")
                    append("""{"final_story_day":1,"final_scene_time":"akşam","start_calendar_date":"","day_transitions":[{"message_index":0,"story_day":1,"scene_time":"sabah"}],"reason":"Kısa Türkçe özet"}""")
                }
                val rawAi = callUtilityLlm(
                    settings,
                    sysPrompt,
                    digest,
                    botId,
                    700,
                    15_000L
                )
                val parsed = parseAiTimelineAuditResponse(
                    rawResponse = rawAi,
                    totalMessages = allMessages.size,
                    allMessages = allMessages
                )
                if (parsed != null) {
                    val (aiFinalDay, aiFinalScene, aiStartDate, transitions, reason) = parsed
                    if (bot.hasExplicitStoryDate && day1CalendarDate.isBlank() && TimePerceptionEngine.isValidIsoCalendarDate(aiStartDate)) {
                        day1CalendarDate = aiStartDate
                    }
                    // Geçişleri mesaj indekslerine kronolojik olarak uygula
                    val sortedTransitions = transitions.sortedBy { it.messageIndex }
                    var curDay = 1L
                    var curScene = initialJump.newSceneTime?.let { TimePerceptionEngine.validateSceneTime(it) }.orEmpty()
                    var transPtr = 0
                    for (i in finalPoints.indices) {
                        while (transPtr < sortedTransitions.size && sortedTransitions[transPtr].messageIndex <= i) {
                            val tr = sortedTransitions[transPtr]
                            if (tr.storyDay >= curDay) {
                                curDay = tr.storyDay
                            }
                            if (!tr.sceneTime.isNullOrBlank()) {
                                curScene = tr.sceneTime
                            }
                            transPtr++
                        }
                        finalPoints[i] = finalPoints[i].copy(
                            storyDay = curDay,
                            sceneTime = curScene
                        )
                    }
                    // Son mesaj noktasını AI'ın doğruladığı final gün ve vakitle hizala
                    val lastIdx = finalPoints.lastIndex
                    if (lastIdx >= 0) {
                        val safeFinalDay = aiFinalDay.coerceAtLeast(finalPoints[lastIdx].storyDay)
                        val safeFinalScene = aiFinalScene.ifBlank { finalPoints[lastIdx].sceneTime }
                        finalPoints[lastIdx] = finalPoints[lastIdx].copy(
                            storyDay = safeFinalDay,
                            sceneTime = safeFinalScene
                        )
                    }
                    usedAi = true
                    aiReason = reason
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Çevrimdışı / zaman aşımı durumunda Pass 1 deterministik sonucu güvenle kullanılır
            }
        }

        val finalDay = finalPoints.lastOrNull()?.storyDay?.coerceAtLeast(1L) ?: 1L
        val finalSceneTime = finalPoints.lastOrNull()?.sceneTime
            ?.let { TimePerceptionEngine.validateSceneTime(it) }
            ?: TimePerceptionEngine.validateSceneTime(runningSceneTime)
            ?: bot.sceneTime

        val (computedFinalDate, _, computedAge) = TimePerceptionEngine.advanceCalendarDateAndCheckAge(
            currentCalendarDateStr = if (bot.hasExplicitStoryDate) day1CalendarDate else "",
            currentDayCounter = 1L,
            elapsedDaysToAdd = (finalDay - 1L).coerceIn(0L, 3650L).toInt(),
            birthDateStr = bot.birthDate,
            initialAge = bot.initialAge
        )
        val finalCalDate = if (bot.hasExplicitStoryDate) computedFinalDate else ""

        val updatedWorldStateJson = if (finalSceneTime.isNotBlank()) {
            try {
                val ws = WorldState.fromJson(bot.worldAtmosphere)
                val prettySlot = TimePerceptionEngine.prettySceneTime(finalSceneTime).ifBlank { ws.meso.timeOfDay }
                ws.copy(meso = ws.meso.copy(timeOfDay = prettySlot)).toJson()
            } catch (_: Exception) {
                bot.worldAtmosphere
            }
        } else {
            bot.worldAtmosphere
        }

        var updatedEventCount = 0
        val pointsByMessageId = finalPoints.associateBy { it.messageId }

        val updatedBot = db.withTransaction {
            val freshBot = botDao.getBotById(botId) ?: bot
            val nextBot = freshBot.copy(
                storyDayCounter = finalDay,
                storyCalendarDate = finalCalDate,
                sceneTime = finalSceneTime,
                currentAge = computedAge,
                worldAtmosphere = updatedWorldStateJson,
                updatedAt = System.currentTimeMillis()
            )
            botDao.insertOrUpdate(nextBot)

            // Tüm aktif MemoryEventEntity kayıtlarının gün/tarih damgasını yeni çizelgeye eşitle
            if (finalPoints.isNotEmpty()) {
                val eventsNow = memoryEventDao.getActiveEvents(botId)
                for (ev in eventsNow) {
                    val matchedPoint = finalPoints
                        .lastOrNull { it.timestamp <= ev.timestamp }
                        ?: finalPoints.minByOrNull { abs(it.timestamp - ev.timestamp) }
                        ?: continue
                    val targetDay = matchedPoint.storyDay.coerceAtLeast(1L)
                    val targetDateStr = if (bot.hasExplicitStoryDate && day1CalendarDate.isNotBlank()) {
                        TimePerceptionEngine.shiftIsoCalendarDate(
                            day1CalendarDate,
                            (targetDay - 1L).coerceIn(0L, 3650L).toInt()
                        )
                    } else ""
                    if (ev.storyDayIndex != targetDay || ev.storyCalendarDateStr != targetDateStr) {
                        memoryEventDao.updateEvent(
                            ev.copy(
                                storyDayIndex = targetDay,
                                storyCalendarDateStr = targetDateStr
                            )
                        )
                        updatedEventCount++
                    }
                }
            }

            // Aktif MessageVersionEntity kayıtlarının post-turn zaman alanlarını eşitle
            try {
                val allVersions = messageVersionDao.getAllVersionsForBot(botId)
                for (ver in allVersions) {
                    val pt = pointsByMessageId[ver.messageId] ?: continue
                    val verDateStr = if (bot.hasExplicitStoryDate && day1CalendarDate.isNotBlank()) {
                        TimePerceptionEngine.shiftIsoCalendarDate(
                            day1CalendarDate,
                            (pt.storyDay - 1L).coerceIn(0L, 3650L).toInt()
                        )
                    } else ""
                    if (ver.postStoryDayCounter != pt.storyDay ||
                        ver.postStoryCalendarDate != verDateStr ||
                        ver.postSceneTime != pt.sceneTime
                    ) {
                        messageVersionDao.updateVersion(
                            ver.copy(
                                postStoryDayCounter = pt.storyDay,
                                postStoryCalendarDate = verDateStr,
                                postSceneTime = pt.sceneTime
                            )
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}

            nextBot
        }

        sameSceneTurnCounterMap[botId] = 0
        layer1TimeUpdatedMap.remove(botId)

        if (finalCalDate.isNotBlank()) {
            try {
                managers.castMemberManager.updateCastMembersAgeForBot(botId, finalCalDate)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}
        }

        val finalReason = aiReason.ifBlank {
            if (allMessages.isEmpty()) {
                "Henüz mesaj olmadığı için hikâye Gün 1 başlangıç durumuna hizalandı."
            } else {
                "${allMessages.size} mesaj baştan sona tarandı ve zaman çizelgesi güncellendi."
            }
        }

        EmochiRepository.TimelineRecalibrationResult(
            updatedBot = updatedBot,
            previousDay = previousDay,
            newDay = finalDay,
            previousSceneTime = previousSceneTime,
            newSceneTime = finalSceneTime,
            newCalendarDate = finalCalDate,
            scannedMessageCount = allMessages.size,
            updatedEventCount = updatedEventCount,
            usedAi = usedAi,
            reason = finalReason
        )
    }

    private fun buildTimelineAuditDigest(
        bot: BotEntity,
        messages: List<com.example.data.local.MessageEntity>,
        points: List<MessageTimelinePoint>,
        transitionIndices: Set<Int>,
        day1CalendarDate: String
    ): String {
        val selectedIndices = linkedSetOf<Int>()
        val total = messages.size
        // İlk 4 mesaj (açılış)
        for (i in 0 until minOf(4, total)) selectedIndices.add(i)
        // Deterministik geçiş veya zaman ipucu barındıran tüm mesajlar
        val cueIndices = mutableListOf<Int>()
        messages.forEachIndexed { idx, msg ->
            if (idx in transitionIndices || TimePerceptionEngine.containsPotentialTimeCue(msg.text)) {
                cueIndices.add(idx)
            }
        }
        val maxCueSlots = 36
        if (cueIndices.size <= maxCueSlots) {
            selectedIndices.addAll(cueIndices)
        } else {
            val step = cueIndices.size.toDouble() / maxCueSlots.toDouble()
            for (k in 0 until maxCueSlots) {
                val pick = cueIndices[(k * step).toInt().coerceIn(0, cueIndices.lastIndex)]
                selectedIndices.add(pick)
            }
        }
        // Son 10 mesaj (güncel sahne)
        for (i in maxOf(0, total - 10) until total) selectedIndices.add(i)

        val sortedIdx = selectedIndices.sorted()
        return buildString {
            appendLine("[HİKÂYE ÖZET BİLGİSİ]")
            appendLine("- Karakter/Evren: ${bot.universeName.ifBlank { bot.aiName }}")
            if (bot.hasExplicitStoryDate && day1CalendarDate.isNotBlank()) {
                appendLine("- Bilinen Gün 1 Başlangıç Tarihi: $day1CalendarDate")
            }
            if (bot.scenario.isNotBlank()) {
                appendLine("- Senaryo Özeti: ${bot.scenario.replace("\n", " ").trim().take(280)}")
            }
            appendLine("- Toplam Mesaj Sayısı: $total")
            appendLine("\n[KRONOLOJİK MESAJ KESİTLERİ]")
            for (idx in sortedIdx) {
                val msg = messages[idx]
                val pt = points[idx]
                val roleLabel = if (msg.role == "user") "KULLANICI" else "KARAKTER"
                val snippet = com.example.util.ResponseSanitizer
                    .stripAllInternalProtocolBlocks(msg.text)
                    .replace(Regex("""\s+"""), " ")
                    .trim()
                    .take(240)
                val slotInfo = TimePerceptionEngine.prettySceneTime(pt.sceneTime).ifBlank { "Belirsiz" }
                appendLine("[M#$idx | $roleLabel | Tahmini: Gün ${pt.storyDay} / $slotInfo] $snippet")
            }
        }
    }

    private data class ParsedAiTimelineAudit(
        val finalStoryDay: Long,
        val finalSceneTime: String,
        val startCalendarDate: String,
        val transitions: List<AiTimelineTransition>,
        val reason: String
    )

    private fun parseAiTimelineAuditResponse(
        rawResponse: String,
        totalMessages: Int,
        allMessages: List<com.example.data.local.MessageEntity>
    ): ParsedAiTimelineAudit? {
        if (rawResponse.isBlank()) return null
        val startIdx = rawResponse.indexOf('{')
        val endIdx = rawResponse.lastIndexOf('}')
        if (startIdx < 0 || endIdx <= startIdx) return null
        val obj = try {
            JSONObject(rawResponse.substring(startIdx, endIdx + 1))
        } catch (_: Exception) {
            return null
        }

        val rawFinalDay = obj.optLong("final_story_day", -1L)
        if (rawFinalDay < 1L) return null

        val allCombinedText = allMessages.joinToString(" ") { it.text.take(400) }
        val maxAllowedDays = if (TimePerceptionEngine.hasExplicitLargeTimeUnit(allCombinedText)) 3650L else 60L
        val safeFinalDay = rawFinalDay.coerceIn(1L, maxAllowedDays)

        val rawFinalScene = obj.optString("final_scene_time", "").trim()
        val safeFinalScene = TimePerceptionEngine.validateSceneTime(rawFinalScene).orEmpty()
        val rawStartDate = obj.optString("start_calendar_date", "").trim()
        val safeStartDate = if (TimePerceptionEngine.isValidIsoCalendarDate(rawStartDate)) rawStartDate else ""
        val reason = obj.optString("reason", "").trim().take(180)

        val transitions = mutableListOf<AiTimelineTransition>()
        val arr = obj.optJSONArray("day_transitions")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val msgIdx = item.optInt("message_index", -1)
                if (msgIdx !in 0 until totalMessages) continue
                val day = item.optLong("story_day", -1L)
                if (day < 1L || day > safeFinalDay) continue
                val scene = TimePerceptionEngine.validateSceneTime(item.optString("scene_time", ""))
                transitions.add(
                    AiTimelineTransition(
                        messageIndex = msgIdx,
                        storyDay = day,
                        sceneTime = scene
                    )
                )
            }
        }

        return ParsedAiTimelineAudit(
            finalStoryDay = safeFinalDay,
            finalSceneTime = safeFinalScene,
            startCalendarDate = safeStartDate,
            transitions = transitions,
            reason = reason
        )
    }

    // ── Main Emotion Engine Turn Application ──────────────────────────────────

    suspend fun parseAndApplyEmotionUpdates(
        botId: String,
        rawResponse: String,
        userAlreadyJumped: Boolean = false,
        latestUserMessageText: String = "",
        deferNarrativeFallbackToUtilityAi: Boolean = false
    ): String {
        val bot = botDao.getBotById(botId) ?: return EmochiRepository.cleanEmotionTags(rawResponse)
        val settings = getOrCreateSettings()
        val totalMsgCount = messageDao.getMessageCountForBot(botId)
        val resolvedUserMsgText = latestUserMessageText.ifBlank {
            try {
                messageDao.getMessagesForBotList(botId).lastOrNull { it.role == "user" }?.text.orEmpty()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                ""
            }
        }
        layer1TimeUpdatedMap.remove(botId)

        // Pure OOC isolation: meta-notes ((...)) / [OOC:...] MUST NEVER mutate emotion, trust, milestones, or story time.
        if (resolvedUserMsgText.isNotBlank() && UserSentimentAnalyzer.isPureOocMessage(resolvedUserMsgText)) {
            return EmochiRepository.cleanEmotionTags(rawResponse)
        }

        val current = EmotionState.fromJson(bot.emotionState)
        val prevAffection = current.affection
        val prevPeak = maxOf(current.peakAffectionScore, prevAffection)

        val baseMultiplier = if (bot.baseAffectionDifficulty > 0.0) {
            bot.baseAffectionDifficulty
        } else {
            calculateAffectionDifficultyMultiplier(bot.aiName, bot.aiPersonality, bot.scenario)
        }

        val jsonObj = extractStateJson(rawResponse)

        var parsedDelta = 0
        var parsedReason = ""
        var parsedSetting = "private"
        var parsedMode = "casual"
        var parsedTension = "none"
        var parsedWhy = ""
        var parsedTrigIds = emptyList<String>()
        var parsedReapp = false
        var parsedSuppNew = ""

        var rawPrimaryEmotions = current.primaryEmotions
        var rawRelationshipAxes = current.relationshipAxes
        var rawPhysicalComfort = current.physicalComfortScore
        var rawObsession = current.obsessionScore
        var rawDominant = current.dominantEmotion
        var rawSuppressed = current.suppressedEmotion
        var parsedSelfCheck = SelfCheckData()
        var parsedWorldState = WorldState.fromJson(bot.worldAtmosphere)

        var parsedTrustDeltaCompact = 0
        var parsedNarrativeMilestone: MilestoneEntity? = null
        var parsedCompactReappObj: JSONObject? = null
        var naturalDecayAppliedThisTurn = false
        var hasExplicitPrimaryFromJson = false
        var hasExplicitAxesFromJson = false

        if (jsonObj != null) {
            fun optJsonStr(obj: JSONObject, key: String, fallback: String = ""): String {
                if (!obj.has(key) || obj.isNull(key)) return fallback
                val raw = obj.optString(key, fallback).trim()
                return if (raw.equals("null", ignoreCase = true)) fallback else raw
            }

            val primObj = jsonObj.optJSONObject("primary_emotions")
            if (primObj != null) {
                rawPrimaryEmotions = PrimaryEmotions.fromJsonObject(primObj)
                hasExplicitPrimaryFromJson = true
            }

            val relObj = jsonObj.optJSONObject("relationship_axes")
            if (relObj != null) {
                rawRelationshipAxes = RelationshipAxes.fromJsonObject(relObj)
                hasExplicitAxesFromJson = true
            }

            rawPhysicalComfort = jsonObj.optInt("physicalComfortScore", current.physicalComfortScore).coerceIn(0, 100)
            rawObsession = jsonObj.optInt("obsessionScore", current.obsessionScore).coerceIn(0, 100)
            val parsedDomRaw = optJsonStr(jsonObj, "dom").ifBlank {
                optJsonStr(jsonObj, "dominant_emotion").ifBlank {
                    optJsonStr(jsonObj, "mood", current.dominantEmotion)
                }
            }
            rawDominant = EmotionEngine.normalizeTurkishEmotionLabel(parsedDomRaw)
            rawSuppressed = optJsonStr(jsonObj, "suppressed_emotion", current.suppressedEmotion)

            val deltaObj = jsonObj.optJSONObject("delta")
            if (deltaObj != null) {
                parsedDelta = deltaObj.optInt("value", 0)
                parsedReason = optJsonStr(deltaObj, "reason")
                val ctxObj = deltaObj.optJSONObject("context")
                if (ctxObj != null) {
                    parsedSetting = optJsonStr(ctxObj, "setting", "private").ifBlank { "private" }
                    parsedMode = optJsonStr(ctxObj, "mode", "casual").ifBlank { "casual" }
                    parsedTension = optJsonStr(ctxObj, "tension", "none").ifBlank { "none" }
                }
            } else if (jsonObj.has("aff") && jsonObj.opt("aff") is Number) {
                parsedDelta = jsonObj.optInt("aff", 0).coerceIn(-10, 10)
            } else if (jsonObj.has("affectionDelta")) {
                parsedDelta = jsonObj.optInt("affectionDelta", 0)
            }

            if (jsonObj.has("trs") && jsonObj.opt("trs") is Number) {
                parsedTrustDeltaCompact = jsonObj.optInt("trs", 0).coerceIn(-10, 10)
                rawPrimaryEmotions = rawPrimaryEmotions.copy(
                    trust = (rawPrimaryEmotions.trust + parsedTrustDeltaCompact).coerceIn(0, 100)
                )
            }

            if (parsedTension == "none" && jsonObj.has("tension")) {
                parsedTension = when (optJsonStr(jsonObj, "tension").lowercase(Locale.ROOT)) {
                    "yüksek", "high", "crisis", "kriz" -> "crisis"
                    "orta", "medium", "conflict", "çatışma" -> "conflict"
                    else -> "none"
                }
            }

            parsedWhy = optJsonStr(jsonObj, "why").ifBlank { parsedReason }

            runCatching {
                val trigArr = jsonObj.optJSONArray("trig")
                if (trigArr != null) {
                    val ids = mutableListOf<String>()
                    for (i in 0 until trigArr.length()) {
                        if (trigArr.isNull(i)) continue
                        val id = trigArr.optString(i, "").trim()
                        if (id.isNotBlank() && !id.equals("null", ignoreCase = true)) ids.add(id)
                    }
                    parsedTrigIds = ids
                }
            }

            runCatching {
                val reappObj = jsonObj.optJSONObject("reapp")
                if (reappObj != null) {
                    parsedCompactReappObj = reappObj
                } else {
                    parsedReapp = jsonObj.optBoolean("reapp", false)
                }
            }

            val suppRaw = optJsonStr(jsonObj, "suppressed_emotion").ifBlank {
                optJsonStr(jsonObj, "supp_emo")
            }
            parsedSuppNew = suppRaw.ifBlank { rawSuppressed }

            val uToneRaw = optJsonStr(jsonObj, "u_tone")
            if (uToneRaw.isNotBlank()) {
                lastDetectedUserToneMap[botId] = uToneRaw
            }

            val worldObj = jsonObj.optJSONObject("world_state")
            if (worldObj != null) {
                parsedWorldState = WorldState.fromJson(worldObj.toString())
            }

            try {
                val rawSkip = if (jsonObj.has("skip") && !jsonObj.isNull("skip")) jsonObj.opt("skip") else null
                val storySkipObj = jsonObj.optJSONObject("story_time_skip")
                if (storySkipObj != null && storySkipObj.optBoolean("detected", false)) {
                    val amountStr = storySkipObj.optString("amount", "")
                    val daysFromJson = storySkipObj.optInt("days", 0)
                    val parsedAmt = if (amountStr.isNotBlank()) TimePerceptionEngine.parseStoryTimeJump(amountStr).daysToAdvance else 0
                    if (daysFromJson <= 0 && parsedAmt <= 0 && amountStr.isNotBlank()) {
                        Log.w("TimeSkipParse", "[timeSkipParseFailureLog] provider=${settings.selectedProvider} amount='$amountStr' raw=${rawResponse.take(120)}")
                        try {
                            db.timePerceptionMismatchLogDao().insertLog(
                                TimePerceptionMismatchLogEntity(
                                    botId = botId,
                                    userMessageText = "story_time_skip parse failure",
                                    modelResponseText = rawResponse.take(300),
                                    detectedTimeExpression = amountStr,
                                    codeCalculatedDays = 0,
                                    mismatchReason = "timeSkipParseFailure:provider=${settings.selectedProvider} amount='$amountStr'",
                                    timestamp = System.currentTimeMillis()
                                )
                            )
                        } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
                    }
                } else if (storySkipObj == null && rawResponse.contains("story_time_skip", ignoreCase = true)) {
                    Log.w("TimeSkipParse", "[timeSkipParseFailureLog] story_time_skip field present but failed to parse. provider=${settings.selectedProvider}")
                    try {
                        db.timePerceptionMismatchLogDao().insertLog(
                            TimePerceptionMismatchLogEntity(
                                botId = botId,
                                userMessageText = "story_time_skip json missing",
                                modelResponseText = rawResponse.take(300),
                                detectedTimeExpression = "",
                                codeCalculatedDays = 0,
                                mismatchReason = "timeSkipParseFailure:json_missing provider=${settings.selectedProvider}",
                                timestamp = System.currentTimeMillis()
                            )
                        )
                    } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
                }

                val rawSceneTime = if (jsonObj.has("scene_time") && !jsonObj.isNull("scene_time")) jsonObj.opt("scene_time") else null
                val rawSkipDays = if (jsonObj.has("skip_days") && !jsonObj.isNull("skip_days")) jsonObj.opt("skip_days") else null
                val rawSkipHours = if (jsonObj.has("skip_hours") && !jsonObj.isNull("skip_hours")) jsonObj.opt("skip_hours") else null
                val hybridSkip = TimePerceptionEngine.parseHybridSkip(
                    rawSkipJson = rawSkip,
                    legacyStorySkipObj = storySkipObj,
                    narrativeText = EmochiRepository.cleanEmotionTags(rawResponse),
                    rawSceneTimeJson = rawSceneTime,
                    currentSceneTime = bot.sceneTime,
                    rawSkipDaysJson = rawSkipDays,
                    rawSkipHoursJson = rawSkipHours,
                    userMessageText = resolvedUserMsgText,
                    allowNarrativeFallback = !deferNarrativeFallbackToUtilityAi
                )
                val effectiveDeltaDays = if (userAlreadyJumped) 0 else hybridSkip.daysToAdvance
                if (effectiveDeltaDays > 0 || hybridSkip.newSceneTime != null) {
                    val advanceRes = advanceStoryTime(
                        botId = botId,
                        deltaDays = effectiveDeltaDays,
                        newSceneTime = hybridSkip.newSceneTime,
                        currentEmotionOverride = current
                    )
                    if (advanceRes != null) {
                        layer1TimeUpdatedMap[botId] = true
                        if (advanceRes.newSceneTime != null) {
                            val prettyTime = TimePerceptionEngine.prettySceneTime(advanceRes.newSceneTime)
                                .ifBlank { parsedWorldState.meso.timeOfDay }
                            parsedWorldState = parsedWorldState.copy(
                                meso = parsedWorldState.meso.copy(timeOfDay = prettyTime)
                            )
                        }
                        if (advanceRes.decayResult != null) {
                            naturalDecayAppliedThisTurn = true
                            val decayed = advanceRes.decayResult.state
                            if (!hasExplicitPrimaryFromJson) {
                                rawPrimaryEmotions = decayed.primaryEmotions
                            }
                            if (!hasExplicitAxesFromJson) {
                                rawRelationshipAxes = decayed.relationshipAxes
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}

            val scObj = jsonObj.optJSONObject("self_check")
            if (scObj != null) {
                parsedSelfCheck = SelfCheckData.fromJsonObject(scObj)
            }
        } else {
            val regexDeltaMatch = Regex("""(?i)(?:delta|value|affectionScore|score)\s*[:=]\s*([+-]?\d+)""").find(rawResponse)
            val regexReasonMatch = Regex("""(?i)(?:reason|neden)\s*[:=]\s*["']?([^"\n\r,\]\}]+)["']?""").find(rawResponse)

            if (regexDeltaMatch != null) {
                parsedDelta = regexDeltaMatch.groupValues[1].toIntOrNull() ?: 0
                parsedReason = regexReasonMatch?.groupValues?.get(1)?.trim() ?: "Regex Tolerant Parsing"
            } else {
                val lastUserMsgText = try {
                    messageDao.getMessagesForBotList(botId).lastOrNull { it.role == "user" }?.text.orEmpty()
                } catch (ce: CancellationException) { throw ce } catch (_: Exception) { "" }
                val localSent = if (lastUserMsgText.isNotBlank()) {
                    UserSentimentAnalyzer.analyzeLocalDetailed(lastUserMsgText)
                } else {
                    SentimentAnalysisResult()
                }
                if (!localSent.isOocMeta && localSent.intensity >= 0.25f) {
                    val isHostileTone = localSent.tone.equals("hostile", ignoreCase = true) ||
                        localSent.tone.equals("angry", ignoreCase = true) ||
                        localSent.valence <= -0.65f
                    val safeStep = when (localSent.mood) {
                        UserMood.POSITIVE, UserMood.EXCITED -> if (localSent.intensity >= 0.7f) 2 else 1
                        UserMood.NEGATIVE -> if (isHostileTone) -3 else if (localSent.intensity >= 0.7f) -2 else -1
                        UserMood.WITHDRAWN -> -1
                        UserMood.NEUTRAL -> 0
                    }
                    parsedDelta = safeStep.coerceIn(-3, 3)
                    parsedReason = if (parsedDelta != 0) "Yerel duygu güvenlik ağı (STATE_JSON eksik)" else ""
                    if (safeStep > 0) {
                        rawPrimaryEmotions = rawPrimaryEmotions.copy(
                            joy = (rawPrimaryEmotions.joy + safeStep).coerceIn(0, 100),
                            trust = (rawPrimaryEmotions.trust + 1).coerceIn(0, 100)
                        )
                    } else if (safeStep < 0) {
                        rawPrimaryEmotions = rawPrimaryEmotions.copy(
                            sadness = (rawPrimaryEmotions.sadness + abs(safeStep)).coerceIn(0, 100),
                            anger = (rawPrimaryEmotions.anger + (if (isHostileTone) 2 else 1)).coerceIn(0, 100)
                        )
                    }
                } else {
                    parsedDelta = 0
                }
            }

            try {
                malformedOutputLogDao.insertLog(
                    MalformedOutputLogEntity(
                        botId = botId,
                        provider = settings.selectedProvider.ifBlank { "unknown" },
                        model = EmochiRepository.getEffectiveModelForProvider(settings).ifBlank { "default" },
                        rawOutput = rawResponse.take(1000),
                        errorMessage = if (regexDeltaMatch != null) "JSON_SYNTAX_ERROR_RECOVERED_BY_REGEX" else "JSON_AND_REGEX_PARSING_FAILED",
                        timestamp = System.currentTimeMillis()
                    )
                )
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}

            if (!deferNarrativeFallbackToUtilityAi) {
                try {
                    val narrativeOnlySkip = TimePerceptionEngine.parseHybridSkip(
                        rawSkipJson = null,
                        legacyStorySkipObj = null,
                        narrativeText = EmochiRepository.cleanEmotionTags(rawResponse),
                        rawSceneTimeJson = null,
                        currentSceneTime = bot.sceneTime,
                        userMessageText = resolvedUserMsgText,
                        allowNarrativeFallback = true
                    )
                    val effectiveDeltaDays = if (userAlreadyJumped) 0 else narrativeOnlySkip.daysToAdvance
                    if (effectiveDeltaDays > 0 || narrativeOnlySkip.newSceneTime != null) {
                        val advanceRes = advanceStoryTime(
                            botId = botId,
                            deltaDays = effectiveDeltaDays,
                            newSceneTime = narrativeOnlySkip.newSceneTime,
                            currentEmotionOverride = current
                        )
                        if (advanceRes != null) {
                            layer1TimeUpdatedMap[botId] = true
                            if (advanceRes.newSceneTime != null) {
                                val prettyTime = TimePerceptionEngine.prettySceneTime(advanceRes.newSceneTime)
                                    .ifBlank { parsedWorldState.meso.timeOfDay }
                                parsedWorldState = parsedWorldState.copy(
                                    meso = parsedWorldState.meso.copy(timeOfDay = prettyTime)
                                )
                            }
                            if (advanceRes.decayResult != null) {
                                naturalDecayAppliedThisTurn = true
                                val decayed = advanceRes.decayResult.state
                                rawPrimaryEmotions = decayed.primaryEmotions
                                rawRelationshipAxes = decayed.relationshipAxes
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {}
            }
        }

        val personality = if (bot.baselineEmotionAnalysisJson.isNotBlank()) {
            try {
                BaselineEmotionEngine.parseAnalysisJson(
                    bot.baselineEmotionAnalysisJson, bot.id, bot.aiName, bot.aiPersonality,
                    bot.scenario, bot.userCharName, bot.userCharDesc
                ).personalityProfile
            } catch (_: Exception) {
                PersonalityProfile.deriveFromPersonality(bot.aiName, bot.aiPersonality, bot.scenario)
            }
        } else {
            PersonalityProfile.deriveFromPersonality(bot.aiName, bot.aiPersonality, bot.scenario)
        }

        var pAffectionMult = 1.0
        var pTrustMult = 1.0
        var pResentmentMult = 1.0
        var pFearMult = 1.0
        var pJoyMult = 1.0

        if (personality.neuroticism > 70) {
            pFearMult *= 1.35
            pResentmentMult *= 1.35
        }
        if (personality.agreeableness > 70) {
            pTrustMult *= 1.2
            pResentmentMult *= 0.7
        }
        if (personality.extraversion > 70) {
            pJoyMult *= 1.3
        }

        when (personality.attachmentStyle) {
            "anxious" -> {
                pAffectionMult *= 1.15
                pFearMult *= 1.25
            }
            "avoidant" -> {
                pAffectionMult *= 0.65
            }
            "fearful_avoidant" -> {
                pAffectionMult *= 0.85
                pFearMult *= 1.3
            }
        }

        val settingMult = ContextMultiplierConfig.getSettingMultiplier(parsedSetting)
        val modeMult = ContextMultiplierConfig.getModeMultiplier(parsedMode)
        val tensionMult = ContextMultiplierConfig.getTensionMultiplier(parsedTension)
        val combinedContextMult = settingMult * modeMult * tensionMult

        if (parsedWorldState.macro.globalTensionLevel > 50) {
            pTrustMult *= 0.75
        }

        if (parsedTension == "crisis" || parsedWorldState.micro.sceneTension == "crisis") {
            parsedDelta = 0
            pAffectionMult = 0.0
        }

        if (rawPrimaryEmotions.fear > 50) {
            pAffectionMult *= 0.5
        }

        var nextRecoveryLock = current.recoveryLockUntilMessageCount
        if (parsedDelta <= -15) {
            val dropMagnitude = -parsedDelta
            val lockAdd = if (dropMagnitude > 25) 15 else 8
            nextRecoveryLock = maxOf(nextRecoveryLock, totalMsgCount + lockAdd)
        }

        val regCount = getRegenerateCount(botId)
        val sdfDate = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val todayStr = sdfDate.format(Date())
        val currentDailyGain = if (current.lastGainResetDate == todayStr) current.dailyAffectionGain else 0

        val romanticTextTr = "${bot.aiName} ${bot.aiPersonality} ${bot.scenario}".lowercase(trLocale).replace("\u0307", "")
        val isEstablishedRomantic = current.affection >= 60 ||
            listOf("eş", "eşim", "sevgili", "sevgilim", "aşık", "partner", "evli", "nişanlı", "koca", "karı", "gelin", "damat")
                .any { term -> romanticTextTr.contains(term) }

        val effectiveParsedDelta = if (parsedDelta > 8 && parsedWhy.isBlank() && parsedReason.isBlank()) {
            (parsedDelta * 0.5).toInt().coerceAtLeast(1)
        } else parsedDelta

        val reappDeltas = applySemanticTriggersAndReappraisal(
            botId = botId,
            bot = bot,
            current = current,
            rawResponse = rawResponse,
            totalMsgCount = totalMsgCount,
            effectiveParsedDelta = effectiveParsedDelta,
            parsedWhy = parsedWhy,
            parsedReason = parsedReason,
            parsedTrigIds = parsedTrigIds,
            parsedCompactReappObj = parsedCompactReappObj,
            parsedReapp = parsedReapp
        )
        val reappAngerDelta = reappDeltas.angerDelta
        val reappResentmentDelta = reappDeltas.resentmentDelta
        val reappTrustDelta = reappDeltas.trustDelta
        val reappAffectionDelta = reappDeltas.affectionDelta

        val clampedDelta = EmochiRepository.calculateClampedDelta(
            prevAffection = prevAffection,
            rawDelta = effectiveParsedDelta,
            totalMsgCount = totalMsgCount,
            baseMultiplier = baseMultiplier,
            combinedContextMult = combinedContextMult,
            personalityAffectionMult = pAffectionMult,
            recoveryLockUntilMessageCount = current.recoveryLockUntilMessageCount,
            dailyAffectionGain = currentDailyGain,
            consecutivePositiveCount = current.consecutivePositiveCount,
            regCount = regCount,
            isEstablishedRomantic = isEstablishedRomantic
        )

        var nextAffection = (prevAffection + clampedDelta + reappAffectionDelta).coerceIn(0, 100)

        val adjustedResentment = ((rawRelationshipAxes.resentmentScore * pResentmentMult).roundToInt() + reappResentmentDelta).coerceIn(0, 100)
        if (adjustedResentment >= 70) {
            nextAffection = minOf(nextAffection, 50)
        }

        var finalDominant = rawDominant
        if (rawPrimaryEmotions.anger > 60 && rawPrimaryEmotions.trust > 60) {
            finalDominant = "hurt"
        }

        val joyVal = rawPrimaryEmotions.joy
        val trustVal = ((rawPrimaryEmotions.trust * pTrustMult).roundToInt() + reappTrustDelta).coerceIn(0, 100)
        val fearVal = (rawPrimaryEmotions.fear * pFearMult).roundToInt().coerceIn(0, 100)
        val angerVal = ((rawPrimaryEmotions.anger * pResentmentMult).roundToInt() + reappAngerDelta).coerceIn(0, 100)
        val sadnessVal = rawPrimaryEmotions.sadness
        val antVal = rawPrimaryEmotions.anticipation
        val surVal = rawPrimaryEmotions.surprise
        val disVal = rawPrimaryEmotions.disgust

        val computedSecondary = when {
            joyVal > 50 && trustVal > 50 && nextAffection >= 60 -> "love"
            trustVal > 50 && fearVal > 50 -> "submission"
            angerVal > 50 && disVal > 50 -> "contempt"
            angerVal > 50 && antVal > 50 -> "aggressiveness"
            sadnessVal > 50 && surVal > 50 -> "disapproval"
            joyVal > 50 && fearVal > 50 -> "guilt"
            else -> null
        }

        val activeDefense = if (angerVal > 50 || fearVal > 50 || sadnessVal > 50) {
            when {
                personality.agreeableness > 60 && personality.conscientiousness > 60 -> "inkâr (denial)"
                personality.neuroticism > 60 -> "yansıtma (projection)"
                personality.attachmentStyle == "avoidant" -> "geri çekilme (withdrawal)"
                personality.openness > 60 -> "entelektüelleştirme (intellectualization)"
                else -> "none"
            }
        } else "none"

        val finalPrimaryEmotions = rawPrimaryEmotions.copy(
            trust = trustVal,
            fear = fearVal,
            anger = angerVal
        )

        val finalRelationshipAxes = rawRelationshipAxes.copy(
            affectionScore = nextAffection,
            resentmentScore = adjustedResentment
        )

        val newConsecutiveCount = if (clampedDelta > 0) current.consecutivePositiveCount + 1 else 0
        val newDailyGain = if (clampedDelta > 0) currentDailyGain + clampedDelta else currentDailyGain
        val newPeak = maxOf(prevPeak, nextAffection)

        val preConsistencyState = current.copy(
            primaryEmotions = finalPrimaryEmotions,
            relationshipAxes = finalRelationshipAxes,
            physicalComfortScore = rawPhysicalComfort,
            obsessionScore = rawObsession,
            dominantEmotion = EmotionEngine.normalizeTurkishEmotionLabel(finalDominant, fallback = current.dominantEmotion.ifBlank { "nötr" }),
            suppressedEmotion = parsedSuppNew.ifBlank { rawSuppressed }.let { rawSupp ->
                if (rawSupp.isBlank()) "" else EmotionEngine.normalizeTurkishEmotionLabel(rawSupp, fallback = "")
            },
            computedSecondaryEmotion = computedSecondary,
            defenseMechanism = activeDefense,
            deltaAxis = "affectionScore",
            deltaValue = clampedDelta,
            deltaReason = parsedWhy.ifBlank { parsedReason },
            setting = parsedSetting,
            mode = parsedMode,
            tension = parsedTension,
            consecutivePositiveCount = newConsecutiveCount,
            dailyAffectionGain = newDailyGain,
            lastGainResetDate = todayStr,
            peakAffectionScore = newPeak,
            recoveryLockUntilMessageCount = nextRecoveryLock
        )

        val consistencyResult = EmotionEngine.enforcePsychologicalConsistencyWithNote(preConsistencyState)
        val finalUpdatedState = consistencyResult.state

        val newConsistencyNote = consistencyResult.contradictionNote
        if (newConsistencyNote.isNotBlank() || parsedSelfCheck.didIContradictRecentEmotionalState) {
            val note = if (newConsistencyNote.isNotBlank()) newConsistencyNote
            else "Önceki state çelişkiliydi (model kendi self_check'inde işaretledi). Tutarlı bir state üret."
            memoryVaultCoordinator.setPendingConsistencyNote(botId, note)
        } else {
            memoryVaultCoordinator.setPendingConsistencyNote(botId, null)
        }

        val finalUpdatedStateWithDecay = if (naturalDecayAppliedThisTurn) {
            finalUpdatedState
        } else {
            EmotionEngine.applyPassiveDecayPerMessage(
                currentState = finalUpdatedState,
                messageIndex = totalMsgCount,
                regulationCapacity = bot.emotionalRegulationCapacity
            )
        }

        try {
            val updatedBot = botDao.getBotById(botId) ?: bot
            botDao.insertOrUpdate(
                updatedBot.copy(
                    emotionState = finalUpdatedStateWithDecay.toJson(),
                    previousEmotionState = current.toJson(),
                    worldAtmosphere = parsedWorldState.toJson(),
                    updatedAt = System.currentTimeMillis()
                )
            )

            if (jsonObj != null || bot.mode == "universe") {
                applySideCharacterJsonUpdates(
                    botId = botId,
                    bot = bot,
                    jsonObj = jsonObj,
                    rawResponse = rawResponse,
                    resolvedUserMsgText = resolvedUserMsgText,
                    fallbackDelta = parsedDelta,
                    fallbackMood = finalUpdatedStateWithDecay.dominantEmotion,
                    totalMsgCount = totalMsgCount,
                    combinedContextMult = combinedContextMult,
                    regCount = regCount,
                    todayStr = todayStr
                )
            }

            try {
                val mileObj = jsonObj?.optJSONObject("mile")
                if (mileObj != null) {
                    val mKey = mileObj.optString("k", "").trim()
                    val mTitle = mileObj.optString("t", "").trim()
                    val mDesc = mileObj.optString("d", "").trim()
                    if (mKey.isNotBlank() || mTitle.isNotBlank()) {
                        parsedNarrativeMilestone = recordNarrativeMilestone(
                            botId = botId,
                            rawKey = mKey.ifBlank { mTitle },
                            rawTitle = mTitle.ifBlank { mKey },
                            rawDescription = mDesc,
                            affection = finalUpdatedStateWithDecay.affection,
                            trust = finalUpdatedStateWithDecay.trust,
                            currentMessageCount = totalMsgCount,
                            enforceAntiSpam = true
                        )
                    }
                }
                val numericMilestone = checkAndSaveMilestone(
                    botId = botId,
                    affection = finalUpdatedStateWithDecay.affection,
                    trust = finalUpdatedStateWithDecay.trust,
                    previousAffection = current.affection,
                    previousTrust = current.trust,
                    messageCount = totalMsgCount,
                    suppressBaselineSpam = true
                )
                val bannerWinner = parsedNarrativeMilestone ?: numericMilestone
                if (bannerWinner != null) {
                    lastUnlockedMilestoneMap[botId] = bannerWinner
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}

            val pairedRegex = Regex("""(?is)\[\[?CHARACTER_EMOTION:\s*([^\]\n]+)\]\]?(.*?)\[\[?/(?:CHARACTER_EMOTION|CHARACTER)(?::\s*[^\]\n]+)?\]\]?""")
            val closingOnlyRegex = Regex("""(?is)(?:^|\n)((?:[^\n]+\n){1,6})\s*\[\[?/(?:CHARACTER_EMOTION|CHARACTER):\s*([^\]\n]+)\]\]?""")

            data class CharBlockMatch(val rawCharName: String, val blockText: String)
            val detectedBlocks = mutableListOf<CharBlockMatch>()

            for (m in pairedRegex.findAll(rawResponse)) {
                detectedBlocks.add(CharBlockMatch(m.groupValues[1].trim(), m.groupValues[2]))
            }
            for (m in closingOnlyRegex.findAll(rawResponse)) {
                val name = m.groupValues[2].trim()
                if (detectedBlocks.none { it.rawCharName.equals(name, ignoreCase = true) }) {
                    detectedBlocks.add(CharBlockMatch(name, m.groupValues[1]))
                }
            }

            val legacyActiveCast = try {
                castMemberDao.getCastMembersForBot(botId).filter { !it.pendingUserConfirmation && !it.isBlacklisted }
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            for (item in detectedBlocks) {
                val rawCharName = item.rawCharName
                val blockText = item.blockText
                val cleanedRaw = managers.castMemberManager.cleanCharacterNameCandidate(rawCharName)
                val normalizedCandidate = CastDetectorEngine.normalizeTurkishEntityName(cleanedRaw).ifBlank { cleanedRaw }
                val matchedCastMem = legacyActiveCast.firstOrNull { mem ->
                    mem.name.equals(normalizedCandidate, ignoreCase = true) ||
                        CastDetectorEngine.matchesMemberOrAlias(normalizedCandidate, listOf(rawCharName), mem)
                }
                val cleanCharName = matchedCastMem?.name?.trim()?.ifBlank { normalizedCandidate } ?: normalizedCandidate

                if (cleanCharName.isNotBlank() &&
                    !managers.castMemberManager.isMainOrUserCharacter(rawCharName, bot) &&
                    !managers.castMemberManager.isMainOrUserCharacter(cleanCharName, bot)
                ) {
                    managers.castMemberManager.ensureSideCharacterRegistered(
                        botId = botId,
                        rawCharacterName = cleanCharName,
                        role = "Yan Karakter",
                        cueSentence = rawResponse.take(200),
                        confidence = 85,
                        pendingConfirmation = false
                    )

                    val existingCharEntity = emotionDao.getEmotionForCharacter(botId, cleanCharName)
                    val existingState = existingCharEntity?.let { EmotionState.fromJson(it.emotionState) }
                        ?: EmotionState.calculateBaselineEmotionState(bot.aiName, cleanCharName, "")

                    val castMem = matchedCastMem ?: castMemberDao.findByName(botId, cleanCharName)
                    val sideRoleMult = if (castMem != null && castMem.baseAffectionDifficultyMultiplier > 0.0) {
                        EmochiRepository.determineEffectiveRoleMultiplier(castMem, rawResponse.take(200))
                    } else {
                        EmochiRepository.calculateCastMemberDifficultyMultiplier("Yan Karakter", cleanCharName, rawResponse.take(200))
                    }

                    fun repairJson(raw: String): JSONObject? = try {
                        JSONObject(raw)
                    } catch (_: Exception) {
                        try {
                            val fixed = raw
                                .replace(Regex("""'([^']*)'"""), "\"$1\"")
                                .replace(Regex(""",\s*([}\]])"""), "$1")
                                .let { s -> if (!s.trimEnd().endsWith("}")) "$s}" else s }
                            JSONObject(fixed)
                        } catch (_: Exception) { null }
                    }
                    val jsonInBlock = Regex("""\{[^{}]{5,500}\}""").findAll(blockText)
                        .mapNotNull { repairJson(it.value) }
                        .firstOrNull { it.has("mood") || it.has("affection_delta") || it.has("aff") || it.has("trust_delta") }

                    val moodMatch: String
                    val parsedRawAff: Int?
                    val parsedRawTrust: Int?
                    val parsedRawTension: Int?
                    val isAffAbsolute: Boolean
                    val isTrustAbsolute: Boolean

                    if (jsonInBlock != null) {
                        moodMatch = jsonInBlock.optString("mood", jsonInBlock.optString("dominant_emotion", existingState.dominantEmotion))
                        parsedRawAff = jsonInBlock.optInt("affection_delta", jsonInBlock.optInt("aff", Int.MIN_VALUE)).takeIf { it != Int.MIN_VALUE }
                        parsedRawTrust = jsonInBlock.optInt("trust_delta", jsonInBlock.optInt("trust", Int.MIN_VALUE)).takeIf { it != Int.MIN_VALUE }
                        parsedRawTension = jsonInBlock.optInt("tension_delta", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
                        isAffAbsolute = jsonInBlock.has("affection") && !jsonInBlock.has("affection_delta")
                        isTrustAbsolute = jsonInBlock.has("trust") && !jsonInBlock.has("trust_delta")
                    } else {
                        moodMatch = Regex("""(?i)(?:mood|birincil|primary_emotion|dominant_emotion)\s*:\s*([^\n\r,\|\]]+)""").find(blockText)?.groupValues?.get(1)?.trim() ?: existingState.dominantEmotion
                        parsedRawAff = Regex("""(?i)(?:affection|affection_delta|aff|yakınlık|yakinlik)\s*:\s*([+-]?\d+)""").find(blockText)?.groupValues?.get(1)?.toIntOrNull()
                        parsedRawTrust = Regex("""(?i)(?:trust|trust_delta|güven|guven)\s*:\s*([+-]?\d+)""").find(blockText)?.groupValues?.get(1)?.toIntOrNull()
                        parsedRawTension = Regex("""(?i)(?:tension|tension_delta|gerilim)\s*:\s*([+-]?\d+)""").find(blockText)?.groupValues?.get(1)?.toIntOrNull()
                        isAffAbsolute = blockText.contains("/100") || (parsedRawAff != null && !blockText.contains(Regex("""(?i)(?:affection|yakınlık|yakinlik)\s*:\s*[+-]""")) && parsedRawAff in 1..100)
                        isTrustAbsolute = blockText.contains("/100") || (parsedRawTrust != null && !blockText.contains(Regex("""(?i)(?:trust|güven|guven)\s*:\s*[+-]""")) && parsedRawTrust in 1..100)
                    }

                    val rawAffDelta = if (parsedRawAff == null) 0 else if (isAffAbsolute) (parsedRawAff - existingState.affection).coerceIn(-50, 50) else parsedRawAff.coerceIn(-50, 50)
                    val rawTrustDelta = if (parsedRawTrust == null) 0 else if (isTrustAbsolute) (parsedRawTrust - existingState.trust).coerceIn(-50, 50) else parsedRawTrust.coerceIn(-50, 50)
                    val rawTensionDelta = parsedRawTension?.coerceIn(-50, 50) ?: 0

                    val sidePrevAff = existingState.affection
                    val sidePrevDailyGain = if (castMem?.lastGainResetDate == todayStr) castMem.dailyAffectionGain else 0
                    val sideConsecutiveCount = castMem?.consecutivePositiveCount ?: 0
                    val sideRecoveryLock = castMem?.recoveryLockUntilMessageCount ?: 0

                    val clampedAffDelta = EmochiRepository.calculateClampedDelta(
                        prevAffection = sidePrevAff,
                        rawDelta = rawAffDelta,
                        totalMsgCount = totalMsgCount,
                        baseMultiplier = sideRoleMult,
                        combinedContextMult = combinedContextMult,
                        personalityAffectionMult = 1.0,
                        recoveryLockUntilMessageCount = sideRecoveryLock,
                        dailyAffectionGain = sidePrevDailyGain,
                        consecutivePositiveCount = sideConsecutiveCount,
                        regCount = regCount,
                        isEstablishedRomantic = sidePrevAff >= 70
                    )

                    val clampedTrustDelta = (rawTrustDelta * sideRoleMult).roundToInt().coerceIn(-25, 15)
                    val newAff = if (isAffAbsolute && parsedRawAff != null) parsedRawAff.coerceIn(0, 100) else (sidePrevAff + clampedAffDelta).coerceIn(0, 100)
                    val newTrust = if (isTrustAbsolute && parsedRawTrust != null) parsedRawTrust.coerceIn(0, 100) else (existingState.trust + clampedTrustDelta).coerceIn(0, 100)
                    val newTension = (existingState.tension.toIntOrNull()?.plus(rawTensionDelta) ?: 10).coerceIn(0, 100)

                    val updatedCharState = existingState.copy(
                        dominantEmotion = moodMatch,
                        primaryEmotions = existingState.primaryEmotions.copy(trust = newTrust),
                        relationshipAxes = existingState.relationshipAxes.copy(affectionScore = newAff),
                        tension = newTension.toString()
                    )

                    val charEntityToSave = existingCharEntity?.copy(characterName = cleanCharName, emotionState = updatedCharState.toJson())
                        ?: CharacterEmotionEntity(botId = botId, characterName = cleanCharName, emotionState = updatedCharState.toJson())
                    emotionDao.insertOrUpdate(charEntityToSave)

                    if (castMem != null) {
                        val sideNewConsecutive = if (clampedAffDelta > 0) sideConsecutiveCount + 1 else 0
                        val sideNewDailyGain = if (clampedAffDelta > 0) sidePrevDailyGain + clampedAffDelta else sidePrevDailyGain
                        val sideNewPeak = maxOf(castMem.peakAffectionScore, newAff)
                        var nextSideLock = sideRecoveryLock
                        if (rawAffDelta <= -15) {
                            val dropMag = -rawAffDelta
                            val lockAdd = if (dropMag > 25) 15 else 8
                            nextSideLock = maxOf(nextSideLock, totalMsgCount + lockAdd)
                        }
                        castMemberDao.updateCastMember(
                            castMem.copy(
                                affectionScore = newAff,
                                consecutivePositiveCount = sideNewConsecutive,
                                dailyAffectionGain = sideNewDailyGain,
                                lastGainResetDate = todayStr,
                                peakAffectionScore = sideNewPeak,
                                recoveryLockUntilMessageCount = nextSideLock
                            )
                        )
                    }
                    managers.castMemberManager.reEvaluateCastMemberRolesIfNeeded(botId, totalMsgCount, rawResponse.take(250))

                    emotionHistoryDao.insertHistory(
                        EmotionHistoryEntity(
                            botId = botId,
                            characterName = cleanCharName,
                            timestamp = System.currentTimeMillis(),
                            messageIndex = totalMsgCount,
                            affectionScore = newAff,
                            respectScore = updatedCharState.relationshipAxes.respectScore,
                            comfortScore = updatedCharState.relationshipAxes.comfortScore,
                            resentmentScore = updatedCharState.relationshipAxes.resentmentScore,
                            trustScore = newTrust,
                            physicalComfortScore = updatedCharState.physicalComfortScore,
                            obsessionScore = updatedCharState.obsessionScore,
                            dominantEmotion = moodMatch,
                            fullVectorJson = updatedCharState.toJson()
                        )
                    )
                }
            }

            val inlineTagRegex = Regex("""(?is)\[\[?(?:CHARACTER_EMOTION|CAST_MEMBER|CHARACTER):\s*([^\]\n]+)\]\]?""")
            inlineTagRegex.findAll(rawResponse).forEach { match ->
                val fullVal = match.groupValues[1].trim()
                if (!fullVal.contains("[/CHARACTER_EMOTION]", ignoreCase = true)) {
                    val parts = fullVal.split("|", ",")
                    val rawCharName = parts.firstOrNull()?.trim() ?: ""
                    val inferredRole = if (parts.size > 1) parts[1].trim() else "Yan Karakter"
                    val cleanCharName = managers.castMemberManager.cleanCharacterNameCandidate(rawCharName)
                    if (cleanCharName.isNotBlank() &&
                        !managers.castMemberManager.isMainOrUserCharacter(rawCharName, bot) &&
                        !managers.castMemberManager.isMainOrUserCharacter(cleanCharName, bot)
                    ) {
                        managers.castMemberManager.ensureSideCharacterRegistered(
                            botId = botId,
                            rawCharacterName = cleanCharName,
                            role = inferredRole,
                            cueSentence = rawResponse.take(200)
                        )
                    }
                }
            }

            emotionHistoryDao.insertHistory(
                EmotionHistoryEntity(
                    botId = botId,
                    timestamp = System.currentTimeMillis(),
                    messageIndex = totalMsgCount,
                    affectionScore = finalUpdatedStateWithDecay.affection,
                    respectScore = finalUpdatedStateWithDecay.relationshipAxes.respectScore,
                    comfortScore = finalUpdatedStateWithDecay.relationshipAxes.comfortScore,
                    resentmentScore = finalUpdatedStateWithDecay.relationshipAxes.resentmentScore,
                    trustScore = finalUpdatedStateWithDecay.primaryEmotions.trust,
                    physicalComfortScore = finalUpdatedStateWithDecay.physicalComfortScore,
                    obsessionScore = finalUpdatedStateWithDecay.obsessionScore,
                    dominantEmotion = finalUpdatedStateWithDecay.dominantEmotion,
                    fullVectorJson = finalUpdatedStateWithDecay.toJson()
                )
            )

            if (!parsedSelfCheck.isValid) {
                val failedList = mutableListOf<String>()
                if (!parsedSelfCheck.isDeltaJustifiedByScene) failedList.add("is_delta_justified_by_scene")
                if (!parsedSelfCheck.isExpressionConsistentWithAttachmentStyle) failedList.add("is_expression_consistent_with_attachment_style")
                if (parsedSelfCheck.didISkipAStage) failedList.add("did_i_skip_a_stage")
                if (parsedSelfCheck.didIContradictRecentEmotionalState) failedList.add("did_i_contradict_recent_emotional_state")

                selfCheckFailureLogDao.insertLog(
                    SelfCheckFailureLogEntity(
                        botId = botId,
                        messageIndex = totalMsgCount,
                        failedChecksJson = JSONArray(failedList).toString(),
                        modelResponseText = rawResponse.take(500),
                        timestamp = System.currentTimeMillis()
                    )
                )
            }

            try {
                val lastAuditAt = memoryVaultCoordinator.lastAuditMessageCountMap[botId] ?: 0
                val jitter = (botId.hashCode() % 10).let { if (it < 0) -it else it }
                val auditInterval = 50 + jitter
                if (totalMsgCount - lastAuditAt >= auditInterval) {
                    val recentHistory = emotionHistoryDao.getRecentHistoryForBot(botId, limit = 10)
                    if (recentHistory.size >= 5) {
                        val affValues = recentHistory.map { it.affectionScore }
                        val deltaSum = (affValues.last() - affValues.first())
                        if (abs(deltaSum) >= 20) {
                            memoryVaultCoordinator.lastAuditMessageCountMap[botId] = totalMsgCount
                            val inputData = Data.Builder()
                                .putString("botId", botId)
                                .build()
                            val auditRequest = OneTimeWorkRequestBuilder<BackgroundEmotionAuditWorker>()
                                .setInputData(inputData)
                                .setConstraints(
                                    Constraints.Builder()
                                        .setRequiredNetworkType(NetworkType.CONNECTED)
                                        .build()
                                )
                                .build()
                            context?.let { ctx ->
                                WorkManager.getInstance(ctx).enqueue(auditRequest)
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {}

        try {
            mergeDuplicateCharacterEmotions(botId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {}

        val cleanedText = EmochiRepository.cleanEmotionTags(rawResponse)

        val romanticTerms = listOf("canım", "tatlım", "aşkım", "seni seviyorum", "kalbim", "birtanem", "sevgilim", "bebeğim", "bebeim", "bebegim", "aşkımm")
        val lowerCleaned = cleanedText.lowercase()
        val hasForbiddenTerm = romanticTerms.any { lowerCleaned.contains(it) }

        if (hasForbiddenTerm && (nextAffection < 61 || totalMsgCount < 5)) {
            val violationType = if (totalMsgCount < 5) "EARLY_MESSAGE_ROMANTIC_TERM" else "ROMANTIC_TERM_BELOW_THRESHOLD"
            promptViolationLogDao.insertLog(
                PromptViolationLogEntity(
                    botId = botId,
                    messageText = cleanedText.take(200),
                    violationType = violationType,
                    timestamp = System.currentTimeMillis()
                )
            )
        }

        return cleanedText
    }

    private data class ReappraisalEmotionDelta(
        val angerDelta: Int = 0,
        val resentmentDelta: Int = 0,
        val trustDelta: Int = 0,
        val affectionDelta: Int = 0
    )

    private suspend fun applySemanticTriggersAndReappraisal(
        botId: String,
        bot: BotEntity,
        current: EmotionState,
        rawResponse: String,
        totalMsgCount: Int,
        effectiveParsedDelta: Int,
        parsedWhy: String,
        parsedReason: String,
        parsedTrigIds: List<String>,
        parsedCompactReappObj: JSONObject?,
        parsedReapp: Boolean
    ): ReappraisalEmotionDelta {
        if (parsedTrigIds.isNotEmpty()) {
            try {
                val knownTriggers = sensitiveTriggerDao.getTriggersForBot(botId)
                val knownTopics = knownTriggers.associateBy { it.triggerTopic.lowercase(trLocale) }
                for (trigTopic in parsedTrigIds) {
                    val trigger = knownTopics[trigTopic.lowercase(trLocale)]
                    if (trigger != null) {
                        Log.d("EmotionEngine", "[trig] Semantic trigger activated: ${trigger.triggerTopic} (mult=${trigger.intensityMultiplier})")
                        sensitiveTriggerDao.insertOrUpdate(
                            trigger.copy(recentTriggerCount = trigger.recentTriggerCount + 1)
                        )
                        val activeExisting = pendingReappraisalDao.getActivePendingReappraisals(botId)
                        val alreadyTracked = activeExisting.any {
                            it.originalEventDescription.contains(trigger.triggerTopic, ignoreCase = true)
                        }
                        if (!alreadyTracked) {
                            recordPendingReappraisalIfEligible(
                                botId = botId,
                                eventDescription = "Hassas yara tetiklendi: ${trigger.triggerTopic}" +
                                    if (parsedWhy.isNotBlank()) " ($parsedWhy)" else "",
                                emotionStateJson = current.toJson(),
                                currentMessageIndex = totalMsgCount,
                                rawDelta = -20,
                                storyDayCounter = bot.storyDayCounter,
                                forceFromTrigger = true
                            )
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}
        }

        var reappAngerDelta = 0
        var reappResentmentDelta = 0
        var reappTrustDelta = 0
        var reappAffectionDelta = 0
        if (parsedCompactReappObj != null) {
            try {
                val targetId = parsedCompactReappObj.optLong("id", -1L)
                val outcome = parsedCompactReappObj.optString("out", "").lowercase(Locale.ROOT).trim()
                if (targetId > 0L && outcome in setOf("softened", "resolved", "hardened")) {
                    val existing = pendingReappraisalDao.getAllForBot(botId).firstOrNull { it.id == targetId }
                    if (existing != null && !existing.resolved) {
                        when (outcome) {
                            "softened" -> {
                                reappAngerDelta -= 14
                                reappResentmentDelta -= 14
                                val updatedDesc = if (existing.originalEventDescription.contains("[Yumuşadı]")) {
                                    existing.originalEventDescription
                                } else {
                                    "${existing.originalEventDescription} [Yumuşadı]"
                                }
                                pendingReappraisalDao.update(
                                    existing.copy(
                                        originalEventDescription = updatedDesc,
                                        resolved = false,
                                        expired = false
                                    )
                                )
                            }
                            "resolved" -> {
                                reappAngerDelta -= 12
                                reappResentmentDelta -= 16
                                reappTrustDelta += 4
                                reappAffectionDelta += 4
                                pendingReappraisalDao.update(existing.copy(resolved = true, expired = false))
                            }
                            "hardened" -> {
                                reappAngerDelta += 6
                                reappResentmentDelta += 8
                                reappTrustDelta -= 4
                                val updatedDesc = if (existing.originalEventDescription.contains("[Sertleşti]")) {
                                    existing.originalEventDescription
                                } else {
                                    "${existing.originalEventDescription} [Sertleşti]"
                                }
                                pendingReappraisalDao.update(
                                    existing.copy(
                                        originalEventDescription = updatedDesc,
                                        resolved = true,
                                        expired = true
                                    )
                                )
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}
        } else if (parsedReapp && effectiveParsedDelta <= -10) {
            try {
                recordPendingReappraisalIfEligible(
                    botId = botId,
                    eventDescription = parsedWhy.ifBlank { parsedReason }.ifBlank { "reappraisal" },
                    emotionStateJson = current.toJson(),
                    currentMessageIndex = totalMsgCount,
                    rawDelta = effectiveParsedDelta,
                    storyDayCounter = bot.storyDayCounter
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}
        }

        return ReappraisalEmotionDelta(
            angerDelta = reappAngerDelta,
            resentmentDelta = reappResentmentDelta,
            trustDelta = reappTrustDelta,
            affectionDelta = reappAffectionDelta
        )
    }

    private suspend fun applySideCharacterJsonUpdates(
        botId: String,
        bot: BotEntity,
        jsonObj: JSONObject?,
        rawResponse: String,
        resolvedUserMsgText: String = "",
        fallbackDelta: Int = 0,
        fallbackMood: String = "nötr",
        totalMsgCount: Int,
        combinedContextMult: Double,
        regCount: Int,
        todayStr: String
    ) {
        val maxSideCharUpdates = 8
        val sideArr = jsonObj?.optJSONArray("cast_emo") ?: jsonObj?.optJSONArray("side_character_updates")
        val seenNames = mutableSetOf<String>()
        val confirmedCast = try {
            castMemberDao.getCastMembersForBot(botId).filter { !it.pendingUserConfirmation && !it.isBlacklisted }
        } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        if (confirmedCast.isEmpty()) return

        if (sideArr != null) {
            try {
                val recentText = try {
                    messageDao.getMessagesForBotList(botId).takeLast(4).joinToString(" ") { it.text }
                } catch (ce: CancellationException) { throw ce } catch (_: Exception) { "" }

                val limit = minOf(sideArr.length(), maxSideCharUpdates)
                for (i in 0 until limit) {
                    val entry = sideArr.optJSONObject(i) ?: continue
                    val rawName = entry.optString("n", "").ifBlank {
                        entry.optString("name", "").ifBlank { entry.optString("character", "") }
                    }.trim()
                    val normalizedTurkish = CastDetectorEngine.normalizeTurkishEntityName(rawName)
                    val cleanCandidate = normalizedTurkish.ifBlank { managers.castMemberManager.cleanCharacterNameCandidate(rawName) }
                    if (cleanCandidate.isBlank()) continue
                    if (managers.castMemberManager.isMainOrUserCharacter(rawName, bot) ||
                        managers.castMemberManager.isMainOrUserCharacter(cleanCandidate, bot)
                    ) continue

                    val castMem = confirmedCast.firstOrNull { member ->
                        member.name.equals(cleanCandidate, ignoreCase = true) ||
                            CastDetectorEngine.matchesMemberOrAlias(cleanCandidate, listOf(rawName), member)
                    } ?: continue
                    val memberAliases = CastDetectorEngine.extractStoredAliases(castMem.multiRoleJson)
                        .map { it.trim() }
                        .filter { it.length >= 2 }
                    val isCompactCastEmo = entry.has("n")
                    val isInScene = isCompactCastEmo ||
                        recentText.contains(castMem.name, ignoreCase = true) ||
                        rawResponse.contains(castMem.name, ignoreCase = true) ||
                        memberAliases.any { alias ->
                            recentText.contains(alias, ignoreCase = true) || rawResponse.contains(alias, ignoreCase = true)
                        }
                    if (!isInScene) continue

                    val canonicalName = castMem.name.trim()
                    val nameLower = canonicalName.lowercase(trLocale)
                    if (!seenNames.add(nameLower)) continue

                    val existingCharEntity = emotionDao.getEmotionForCharacter(botId, canonicalName)
                        ?: memberAliases.firstNotNullOfOrNull { alias ->
                            try { emotionDao.getEmotionForCharacter(botId, alias) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
                        }
                    val existingState = existingCharEntity
                        ?.let { EmotionState.fromJson(it.emotionState) }
                        ?: EmotionState.calculateBaselineEmotionState(bot.aiName, canonicalName, "").let { base ->
                            base.copy(
                                relationshipAxes = base.relationshipAxes.copy(
                                    affectionScore = castMem.affectionScore.coerceIn(0, 100)
                                )
                            )
                        }
                    val sideRoleMult = if (castMem.baseAffectionDifficultyMultiplier > 0.0) {
                        EmochiRepository.determineEffectiveRoleMultiplier(castMem, rawResponse.take(200))
                    } else {
                        EmochiRepository.calculateCastMemberDifficultyMultiplier("Yan Karakter", canonicalName, rawResponse.take(200))
                    }

                    val rawAffDelta = if (entry.has("v")) {
                        entry.optInt("v", 0).coerceIn(-8, 8)
                    } else {
                        entry.optInt("affection_delta", 0).coerceIn(-8, 8)
                    }
                    val rawTrustDelta = entry.optInt("trust_delta", if (entry.has("v")) (rawAffDelta / 2) else 0)
                        .coerceIn(-8, 8)
                    val rawMoodStr = entry.optString("d", "").ifBlank {
                        entry.optString("mood", existingState.dominantEmotion)
                    }.trim().ifBlank { existingState.dominantEmotion }
                    val moodStr = EmotionEngine.normalizeTurkishEmotionLabel(
                        rawMoodStr,
                        fallback = existingState.dominantEmotion.ifBlank { "nötr" }
                    )

                    val sidePrevAff = existingState.affection.coerceIn(0, 100)
                    val sidePrevDailyGain = if (castMem.lastGainResetDate == todayStr) castMem.dailyAffectionGain else 0
                    val sideConsecutiveCount = castMem.consecutivePositiveCount
                    val sideRecoveryLock = castMem.recoveryLockUntilMessageCount

                    val clampedSideAff = EmochiRepository.calculateClampedDelta(
                        prevAffection = sidePrevAff,
                        rawDelta = rawAffDelta,
                        totalMsgCount = totalMsgCount,
                        baseMultiplier = sideRoleMult,
                        combinedContextMult = combinedContextMult,
                        personalityAffectionMult = 1.0,
                        recoveryLockUntilMessageCount = sideRecoveryLock,
                        dailyAffectionGain = sidePrevDailyGain,
                        consecutivePositiveCount = sideConsecutiveCount,
                        regCount = regCount,
                        isEstablishedRomantic = sidePrevAff >= 70
                    ).coerceIn(-8, 8)
                    val clampedSideTrust = (rawTrustDelta * sideRoleMult).toInt().coerceIn(-8, 8)
                    val newSideAff = (sidePrevAff + clampedSideAff).coerceIn(0, 100)
                    val newSideTrust = (existingState.trust + clampedSideTrust).coerceIn(0, 100)

                    val updatedCharState = existingState.copy(
                        dominantEmotion = moodStr,
                        primaryEmotions = existingState.primaryEmotions.copy(trust = newSideTrust),
                        relationshipAxes = existingState.relationshipAxes.copy(affectionScore = newSideAff)
                    )
                    val charEntityToSave = existingCharEntity
                        ?.copy(characterName = canonicalName, emotionState = updatedCharState.toJson())
                        ?: CharacterEmotionEntity(botId = botId, characterName = canonicalName, emotionState = updatedCharState.toJson())
                    emotionDao.insertOrUpdate(charEntityToSave)

                    val sideNewConsec = if (clampedSideAff > 0) sideConsecutiveCount + 1 else 0
                    val sideNewDaily = if (clampedSideAff > 0) sidePrevDailyGain + clampedSideAff else sidePrevDailyGain
                    castMemberDao.updateCastMember(
                        castMem.copy(
                            affectionScore = newSideAff,
                            consecutivePositiveCount = sideNewConsec,
                            dailyAffectionGain = sideNewDaily,
                            lastGainResetDate = todayStr,
                            peakAffectionScore = maxOf(castMem.peakAffectionScore, newSideAff),
                            recoveryLockUntilMessageCount = sideRecoveryLock
                        )
                    )
                    emotionHistoryDao.insertHistory(
                        EmotionHistoryEntity(
                            botId = botId,
                            characterName = canonicalName,
                            timestamp = System.currentTimeMillis(),
                            messageIndex = totalMsgCount,
                            affectionScore = newSideAff,
                            respectScore = updatedCharState.relationshipAxes.respectScore,
                            comfortScore = updatedCharState.relationshipAxes.comfortScore,
                            resentmentScore = updatedCharState.relationshipAxes.resentmentScore,
                            trustScore = newSideTrust,
                            physicalComfortScore = updatedCharState.physicalComfortScore,
                            obsessionScore = updatedCharState.obsessionScore,
                            dominantEmotion = moodStr,
                            fullVectorJson = updatedCharState.toJson()
                        )
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}
        }

        // Universe-mode living character targeting: if model omitted cast_emo for an actively interacted
        // confirmed character in this scene, gently update that character's own emotion state (zero duplicates).
        if (bot.mode == "universe" && fallbackDelta != 0) {
            try {
                val sceneHaystack = "$resolvedUserMsgText\n$rawResponse".lowercase(trLocale)
                val interactedCast = confirmedCast.filter { member ->
                    val canonLower = member.name.trim().lowercase(trLocale)
                    if (canonLower in seenNames) return@filter false
                    val tokens = buildList {
                        add(canonLower)
                        member.name.trim().split(Regex("\\s+")).filter { it.length >= 3 }.forEach { add(it.lowercase(trLocale)) }
                        CastDetectorEngine.extractStoredAliases(member.multiRoleJson)
                            .map { it.trim().lowercase(trLocale) }
                            .filter { it.length >= 3 }
                            .forEach { add(it) }
                    }
                    tokens.any { tok -> sceneHaystack.contains(tok) }
                }.take(2)

                val gentleDelta = fallbackDelta.coerceIn(-4, 4)
                val safeMood = EmotionEngine.normalizeTurkishEmotionLabel(fallbackMood, fallback = "nötr")
                for (castMem in interactedCast) {
                    val canonicalName = castMem.name.trim()
                    if (!seenNames.add(canonicalName.lowercase(trLocale))) continue
                    val existingCharEntity = emotionDao.getEmotionForCharacter(botId, canonicalName)
                    val existingState = existingCharEntity
                        ?.let { EmotionState.fromJson(it.emotionState) }
                        ?: EmotionState.createDefault().let { base ->
                            base.copy(
                                dominantEmotion = safeMood,
                                relationshipAxes = base.relationshipAxes.copy(
                                    affectionScore = castMem.affectionScore.coerceIn(0, 100)
                                )
                            )
                        }
                    val newAff = (existingState.affection + gentleDelta).coerceIn(0, 100)
                    val newTrust = (existingState.trust + (gentleDelta / 2)).coerceIn(0, 100)
                    val updatedState = existingState.copy(
                        dominantEmotion = safeMood,
                        primaryEmotions = existingState.primaryEmotions.copy(trust = newTrust),
                        relationshipAxes = existingState.relationshipAxes.copy(affectionScore = newAff)
                    )
                    val entityToSave = existingCharEntity
                        ?.copy(characterName = canonicalName, emotionState = updatedState.toJson())
                        ?: CharacterEmotionEntity(botId = botId, characterName = canonicalName, emotionState = updatedState.toJson())
                    emotionDao.insertOrUpdate(entityToSave)
                    castMemberDao.updateCastMember(
                        castMem.copy(
                            affectionScore = newAff,
                            peakAffectionScore = maxOf(castMem.peakAffectionScore, newAff)
                        )
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}
        }
    }

    // ── Emotional Regulation ──────────────────────────────────────────────────

    fun calculateEmotionalRegulation(rawDelta: Int, capacity: Int): EmochiRepository.EmotionalRegulationOutput {
        val absDelta = abs(rawDelta)
        if (absDelta <= 25) {
            return EmochiRepository.EmotionalRegulationOutput(
                isRegulationActive = false,
                rawDelta = rawDelta,
                outwardExpressedDelta = rawDelta,
                capacity = capacity
            )
        }

        val expressed = if (capacity <= 40) {
            rawDelta
        } else {
            (rawDelta * (1.0 - (capacity / 200.0))).roundToInt()
        }

        return EmochiRepository.EmotionalRegulationOutput(
            isRegulationActive = true,
            rawDelta = rawDelta,
            outwardExpressedDelta = expressed,
            capacity = capacity
        )
    }

    // ── Baseline Emotion Profile Analysis ─────────────────────────────────────

    internal fun buildInputHash(
        aiName: String,
        personality: String,
        scenario: String,
        userCharName: String,
        userCharDesc: String,
        mode: String = "personal",
        universeName: String = "",
        keyCharactersJson: String = "[]"
    ): String {
        val raw = "$mode|$aiName|$universeName|$personality|$scenario|$userCharName|$userCharDesc|$keyCharactersJson"
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            md.digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
        } catch (_: Exception) { raw.length.toString() }
    }

    fun getStoredBaselineResult(bot: BotEntity): BaselineEmotionEngine.BaselineAnalysisResult {
        val effectiveName = if (bot.mode == "universe" && bot.universeName.isNotBlank()) bot.universeName else bot.aiName
        val json = bot.baselineEmotionAnalysisJson
        if (json.isBlank()) {
            return BaselineEmotionEngine.calculateDeterministicFallback(
                botId = bot.id, aiName = effectiveName, personality = bot.aiPersonality,
                scenario = bot.scenario, userCharName = bot.userCharName, userCharDesc = bot.userCharDesc
            )
        }
        return try {
            BaselineEmotionEngine.parseAnalysisJson(
                jsonStr = json, botId = bot.id, aiName = effectiveName, personality = bot.aiPersonality,
                scenario = bot.scenario, userCharName = bot.userCharName, userCharDesc = bot.userCharDesc
            )
        } catch (_: Exception) {
            BaselineEmotionEngine.calculateDeterministicFallback(
                botId = bot.id, aiName = effectiveName, personality = bot.aiPersonality,
                scenario = bot.scenario, userCharName = bot.userCharName, userCharDesc = bot.userCharDesc
            )
        }
    }

    internal fun buildUpdatedBotFromBaseline(
        bot: BotEntity,
        result: BaselineEmotionEngine.BaselineAnalysisResult,
        newHash: String,
        userEditedFields: Set<String>
    ): BotEntity {
        val editedSet = if (bot.baselineUserEditedFields.isNotBlank())
            bot.baselineUserEditedFields.split(",").toSet() + userEditedFields
        else userEditedFields
        val editedFieldsStr = editedSet.filter { it.isNotBlank() }.joinToString(",")

        val emotionJson = result.baselineEmotionState.toJson()
        val canonicalJson = result.toCanonicalJson()

        val updatedWorldAtmo = if (bot.mode == "universe" && result.universeAtmosphere != null) {
            val seed = result.universeAtmosphere
            val locPart = listOf(seed.currentLocation, seed.timeOfDay).filter { it.isNotBlank() }.joinToString(" • ")
            WorldAtmosphere(
                mood = seed.sceneMood.ifBlank { "sakin ve beklentili" },
                intensity = seed.sceneTension.coerceIn(1, 10),
                currentEvent = if (locPart.isNotBlank()) "Başlangıç sahnesi: $locPart" else "Açılış sahnesi ve hikayenin başlangıcı",
                macroAtmosphere = "${bot.universeName.ifBlank { bot.aiName }} evreni (Küresel gerilim: ${seed.globalTensionLevel}/10).",
                microAtmosphere = locPart.ifBlank { "Hikayenin başladığı başlangıç ortamı." }
            ).toJson()
        } else {
            bot.worldAtmosphere
        }

        return bot.copy(
            emotionState                = if ("emotionState" in editedSet) bot.emotionState else emotionJson,
            previousEmotionState        = if ("emotionState" in editedSet) bot.previousEmotionState else emotionJson,
            baseAffectionDifficulty     = if ("affectionDifficulty" in editedSet) bot.baseAffectionDifficulty else result.difficultyMultiplier,
            emotionalRegulationCapacity = if ("regulationCapacity" in editedSet) bot.emotionalRegulationCapacity else result.regulationCapacity,
            worldAtmosphere             = updatedWorldAtmo,
            baselineEmotionAnalysisJson = canonicalJson,
            baselineAnalysisSource      = result.analysisSource,
            baselineInputHash           = newHash,
            baselineUserEditedFields    = editedFieldsStr,
            updatedAt                   = System.currentTimeMillis()
        )
    }

    suspend fun runBaselineAnalysis(
        bot: BotEntity,
        forceReanalyze: Boolean = false,
        userEditedFields: Set<String> = emptySet()
    ): Pair<BotEntity, BaselineEmotionEngine.BaselineAnalysisResult> =
        withContext(Dispatchers.IO) {
            val effectiveName = if (bot.mode == "universe" && bot.universeName.isNotBlank()) bot.universeName else bot.aiName
            val newHash = buildInputHash(
                aiName = bot.aiName,
                personality = bot.aiPersonality,
                scenario = bot.scenario,
                userCharName = bot.userCharName,
                userCharDesc = bot.userCharDesc,
                mode = bot.mode,
                universeName = bot.universeName,
                keyCharactersJson = bot.keyCharactersJson
            )
            val cacheKey = "${bot.id}|$newHash"

            if (!forceReanalyze) {
                if (bot.baselineInputHash == newHash && bot.baselineEmotionAnalysisJson.isNotBlank()) {
                    val cached = getStoredBaselineResult(bot)
                    return@withContext bot to cached
                }
                val memCached = baselineResultCache[cacheKey]
                if (memCached != null) {
                    val updatedCachedBot = buildUpdatedBotFromBaseline(bot, memCached, newHash, userEditedFields)
                    return@withContext updatedCachedBot to memCached
                }
            } else {
                baselineResultCache.remove(cacheKey)
            }

            val castSummary = if (bot.mode == "universe") {
                parseKeyCharacters(bot.keyCharactersJson)
                    .filter { it.name.isNotBlank() }
                    .joinToString("; ") { c ->
                        if (c.desc.isNotBlank()) "${c.name.trim()} (${c.desc.trim()})" else c.name.trim()
                    }
            } else ""

            val result: BaselineEmotionEngine.BaselineAnalysisResult = try {
                val settings = getOrCreateSettings()
                val prompt = BaselineEmotionEngine.createAnalysisPrompt(
                    aiName = effectiveName,
                    personality = bot.aiPersonality,
                    scenario = bot.scenario,
                    userCharName = bot.userCharName,
                    userCharDesc = bot.userCharDesc,
                    mode = bot.mode,
                    keyCharactersSummary = castSummary
                )

                val rawText = callUtilityLlm(
                    settings,
                    "Sen bir karakter psikolojisi analizcisin. Yalnızca istenen JSON formatında yanıt ver, başka hiçbir şey yazma.",
                    prompt,
                    bot.id,
                    750,
                    8000L
                )

                if (rawText.isBlank()) {
                    throw IllegalStateException("empty_utility_response")
                }

                val parsed = BaselineEmotionEngine.parseAnalysisJson(
                    jsonStr = rawText,
                    botId = bot.id,
                    aiName = effectiveName,
                    personality = bot.aiPersonality,
                    scenario = bot.scenario,
                    userCharName = bot.userCharName,
                    userCharDesc = bot.userCharDesc
                )
                if (parsed.analysisSource == "keyword") {
                    parsed
                } else {
                    parsed.copy(analysisSource = "llm")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                BaselineEmotionEngine.calculateDeterministicFallback(
                    botId = bot.id,
                    aiName = effectiveName,
                    personality = bot.aiPersonality,
                    scenario = bot.scenario,
                    userCharName = bot.userCharName,
                    userCharDesc = bot.userCharDesc
                )
            }

            val anchoredResult = result.copy(
                sensitiveTriggers = result.sensitiveTriggers.map { it.copy(botId = bot.id) }
            )
            baselineResultCache[cacheKey] = anchoredResult

            try {
                persistBaselineTriggers(bot.id, anchoredResult.sensitiveTriggers)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}

            val updatedBot = buildUpdatedBotFromBaseline(bot, anchoredResult, newHash, userEditedFields)
            updatedBot to anchoredResult
        }

    internal suspend fun persistBaselineTriggersInTx(
        botId: String,
        triggers: List<SensitiveTriggerEntity>
    ) {
        val existing = sensitiveTriggerDao.getTriggersForBot(botId)
        val preservedManual = existing.filter {
            it.sourceDescription.startsWith(EmochiRepository.USER_CUSTOM_TRIGGER_PREFIX)
        }
        val manualTopics = preservedManual
            .map { it.triggerTopic.trim().lowercase(trLocale) }
            .toSet()

        val dedupedAuto = triggers
            .filter { it.triggerTopic.isNotBlank() }
            .distinctBy { it.triggerTopic.trim().lowercase(trLocale) }
            .filter { it.triggerTopic.trim().lowercase(trLocale) !in manualTopics }
            .take(3)

        sensitiveTriggerDao.deleteTriggersForBot(botId)
        for (manual in preservedManual) {
            sensitiveTriggerDao.insertOrUpdate(manual.copy(id = 0L, botId = botId))
        }
        for (auto in dedupedAuto) {
            sensitiveTriggerDao.insertOrUpdate(
                auto.copy(
                    id = 0L,
                    botId = botId,
                    triggerTopic = auto.triggerTopic.trim(),
                    intensityMultiplier = auto.intensityMultiplier.coerceIn(1.2, 2.5),
                    recentTriggerCount = 0
                )
            )
        }
    }

    suspend fun persistBaselineTriggers(
        botId: String,
        triggers: List<SensitiveTriggerEntity>
    ) = withContext(Dispatchers.IO) {
        db.withTransaction {
            persistBaselineTriggersInTx(botId, triggers)
        }
    }

    suspend fun saveSensitiveTriggers(botId: String, triggers: List<SensitiveTriggerEntity>) {
        persistBaselineTriggers(botId, triggers)
    }

    suspend fun syncWizardCastMembers(bot: BotEntity) {
        if (bot.mode != "universe") return
        withContext(Dispatchers.IO) {
            val keyChars = parseKeyCharacters(bot.keyCharactersJson).filter { it.name.isNotBlank() }
            if (keyChars.isEmpty()) return@withContext
            val now = System.currentTimeMillis()
            for (char in keyChars) {
                val cleanName = char.name.trim()
                val cleanDesc = char.desc.trim()
                val (profile, diffMult, initialAff) = BaselineEmotionEngine.deriveCastMemberBaseline(cleanName, cleanDesc)
                val existing = try { castMemberDao.findByName(bot.id, cleanName) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
                val relState = when {
                    initialAff >= 75 -> "Yakın"
                    initialAff <= 25 -> "Gergin"
                    else -> "Tanıdık"
                }
                if (existing == null) {
                    castMemberDao.insertCastMember(
                        CastMemberEntity(
                            botId = bot.id,
                            name = cleanName,
                            description = cleanDesc.ifBlank { "Ana evren karakteri" },
                            role = cleanDesc.take(40).ifBlank { "Ana Karakter" },
                            affectionScore = initialAff,
                            peakAffectionScore = initialAff,
                            relationshipState = relState,
                            firstAppearedAt = now,
                            importanceScore = 85,
                            isAutoAdded = false,
                            isBlacklisted = false,
                            detectionConfidence = 100,
                            pendingUserConfirmation = false,
                            appearanceCount = 1,
                            baseAffectionDifficultyMultiplier = diffMult,
                            personalityJson = profile.toJson()
                        )
                    )
                } else if (existing.appearanceCount <= 1 && (existing.personalityJson.isBlank() || existing.affectionScore == 50)) {
                    castMemberDao.updateCastMember(
                        existing.copy(
                            description = cleanDesc.ifBlank { existing.description },
                            affectionScore = initialAff,
                            peakAffectionScore = initialAff,
                            relationshipState = relState,
                            importanceScore = maxOf(existing.importanceScore, 85),
                            isAutoAdded = false,
                            pendingUserConfirmation = false,
                            baseAffectionDifficultyMultiplier = diffMult,
                            personalityJson = profile.toJson()
                        )
                    )
                }
            }
        }
    }

    // ── Sensitive Triggers & Pending Reappraisals (System #22) ────────────────

    private fun isMetaOrDictionaryQuestion(text: String): Boolean {
        val lower = text.lowercase(trLocale)
        return lower.contains("kelimesinin anlamı") ||
            lower.contains("kelimesi ne demek") ||
            lower.contains("sözcüğünün anlamı") ||
            lower.contains("ne demektir") ||
            Regex("""(?i)\b(anlamı nedir|tanımı nedir|kökeni nedir|ne demek\?)\b""").containsMatchIn(lower)
    }

    private fun extractTurkishTriggerStems(topic: String): List<String> {
        val normalized = topic.trim().lowercase(trLocale)
        if (normalized.isBlank()) return emptyList()
        val stems = mutableSetOf(normalized)
        val suffixes = listOf(
            "ilmesi", "ılması", "ulması", "ülmesi", "mek", "mak", "mesi", "ması",
            "liği", "lığı", "luğu", "lüğü", "lik", "lık", "luk", "lük",
            "leri", "ları", "ler", "lar", "nin", "nın", "nun", "nün",
            "den", "dan", "ten", "tan", "de", "da", "te", "ta",
            "in", "ın", "un", "ün", "i", "ı", "u", "ü", "e", "a"
        )
        val tokens = normalized.split(Regex("""[\s,;/]+""")).filter { it.length >= 3 }
        for (tok in tokens) {
            stems.add(tok)
            for (suf in suffixes) {
                if (tok.endsWith(suf) && tok.length - suf.length >= 4) {
                    stems.add(tok.removeSuffix(suf))
                    break
                }
            }
        }
        when {
            normalized.contains("terk") || normalized.contains("bırak") -> {
                stems.addAll(listOf("çekip gideceksin", "beni bırakacaksın", "herkes gibi gideceksin", "yalnız bırak", "terk ed", "bırakıp git"))
            }
            normalized.contains("ihanet") || normalized.contains("aldat") -> {
                stems.addAll(listOf("arkamdan iş", "sırtımdan vur", "ihanet", "aldat", "güvenimi yık"))
            }
            normalized.contains("yalan") || normalized.contains("sakla") -> {
                stems.addAll(listOf("yalan söyl", "benden sakla", "gizledin", "kandırdın"))
            }
        }
        return stems.filter { it.length >= 3 }.toList()
    }

    private fun matchesSensitiveTrigger(trigger: SensitiveTriggerEntity, cleanInSceneText: String): Boolean {
        val lowerText = cleanInSceneText.lowercase(trLocale)
        if (lowerText.isBlank()) return false
        val topicLower = trigger.triggerTopic.trim().lowercase(trLocale)
        if (topicLower.length >= 3 && lowerText.contains(topicLower)) return true
        val stems = extractTurkishTriggerStems(trigger.triggerTopic)
        val directMatch = stems.any { stem ->
            if (stem.contains(' ')) {
                lowerText.contains(stem)
            } else {
                Regex("""(?<![\p{L}\p{N}])${Regex.escape(stem)}""").containsMatchIn(lowerText)
            }
        }
        if (directMatch) return true

        val textStems = TurkishTextAnalyzer.extractStems(cleanInSceneText).toSet()
        val topicTokens = TurkishTextAnalyzer.extractStems(trigger.triggerTopic).filter { it.length >= 4 }
        return topicTokens.any { tStem ->
            val softened = when {
                tStem.endsWith("k") -> tStem.dropLast(1) + "ğ"
                tStem.endsWith("t") -> tStem.dropLast(1) + "d"
                tStem.endsWith("p") -> tStem.dropLast(1) + "b"
                tStem.endsWith("ç") -> tStem.dropLast(1) + "c"
                else -> tStem
            }
            textStems.any { w -> w.startsWith(tStem) || w.startsWith(softened) }
        }
    }

    suspend fun evaluateSensitiveTriggers(
        botId: String,
        userMessageText: String
    ): Double {
        val bot = botDao.getBotById(botId)
        val msgCount = try { messageDao.getMessageCountForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { 0 }
        return if (bot != null) {
            evaluateSensitiveTriggersLive(
                bot = bot,
                userMessageText = userMessageText,
                currentMessageIndex = msgCount,
                createReappraisal = false
            ).multiplier
        } else {
            val triggers = sensitiveTriggerDao.getTriggersForBot(botId)
            if (triggers.isEmpty()) return 1.0
            val stripped = userMessageText.replace(Regex("""\(\(.*?\)\)""", RegexOption.DOT_MATCHES_ALL), "").trim()
            if (stripped.isBlank() || isMetaOrDictionaryQuestion(stripped)) return 1.0
            var mult = 1.0
            for (trigger in triggers) {
                if (matchesSensitiveTrigger(trigger, stripped)) {
                    val newCount = trigger.recentTriggerCount + 1
                    val effective = if (newCount >= 4) 1.0 else trigger.intensityMultiplier
                    sensitiveTriggerDao.insertOrUpdate(trigger.copy(recentTriggerCount = newCount))
                    mult = maxOf(mult, effective)
                }
            }
            mult
        }
    }

    suspend fun evaluateSensitiveTriggersLive(
        bot: BotEntity,
        userMessageText: String,
        currentMessageIndex: Int,
        isOocMeta: Boolean = false,
        createReappraisal: Boolean = true
    ): EmochiRepository.SensitiveTriggerEvaluation = withContext(Dispatchers.IO) {
        if (isOocMeta || UserSentimentAnalyzer.isPureOocMessage(userMessageText)) {
            return@withContext EmochiRepository.SensitiveTriggerEvaluation()
        }
        val strippedOoc = userMessageText
            .replace(Regex("""\(\(.*?\)\)""", RegexOption.DOT_MATCHES_ALL), " ")
            .replace(Regex("""(?i)\[ooc[^\]]*]"""), " ")
            .trim()
        if (strippedOoc.isBlank() || isMetaOrDictionaryQuestion(strippedOoc)) {
            return@withContext EmochiRepository.SensitiveTriggerEvaluation()
        }

        val triggers = sensitiveTriggerDao.getTriggersForBot(bot.id)
        if (triggers.isEmpty()) return@withContext EmochiRepository.SensitiveTriggerEvaluation()

        val matched = mutableListOf<SensitiveTriggerEntity>()
        var effectiveMultiplier = 1.0

        for (trigger in triggers) {
            if (!matchesSensitiveTrigger(trigger, strippedOoc)) continue

            val cooldownKey = "${bot.id}:${trigger.id}"
            val lastFiredIdx = lastTriggerMessageIndexMap[cooldownKey]
            val withinCooldown = lastFiredIdx != null && (currentMessageIndex - lastFiredIdx) in 0..2
            if (withinCooldown) continue

            val newCount = trigger.recentTriggerCount + 1
            val mult = if (newCount >= 4) 1.0 else trigger.intensityMultiplier.coerceIn(1.2, 2.5)
            val updatedTrigger = trigger.copy(recentTriggerCount = newCount)
            sensitiveTriggerDao.insertOrUpdate(updatedTrigger)
            lastTriggerMessageIndexMap[cooldownKey] = currentMessageIndex
            matched.add(updatedTrigger)
            effectiveMultiplier = maxOf(effectiveMultiplier, mult)
        }

        if (matched.isEmpty()) {
            val touchedAnyIgnoringCooldown = triggers.any { matchesSensitiveTrigger(it, strippedOoc) }
            if (!touchedAnyIgnoringCooldown) {
                for (trigger in triggers) {
                    if (trigger.recentTriggerCount > 0) {
                        sensitiveTriggerDao.insertOrUpdate(trigger.copy(recentTriggerCount = 0))
                    }
                }
            }
            return@withContext EmochiRepository.SensitiveTriggerEvaluation()
        }

        val primary = matched.maxByOrNull { it.intensityMultiplier } ?: matched.first()
        var createdReappraisal = false
        if (createReappraisal) {
            try {
                val activeExisting = pendingReappraisalDao.getActivePendingReappraisals(bot.id)
                val alreadyTracked = activeExisting.any {
                    it.originalEventDescription.contains(primary.triggerTopic, ignoreCase = true)
                }
                if (!alreadyTracked) {
                    recordPendingReappraisalIfEligible(
                        botId = bot.id,
                        eventDescription = "\"${primary.triggerTopic}\" hassas yarası tetiklendi: ${strippedOoc.take(90)}",
                        emotionStateJson = bot.emotionState,
                        currentMessageIndex = currentMessageIndex,
                        rawDelta = -22,
                        storyDayCounter = bot.storyDayCounter,
                        forceFromTrigger = true
                    )
                    createdReappraisal = true
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}
        }

        val personality = try {
            PersonalityProfile.deriveFromPersonality(bot.aiName, bot.aiPersonality, bot.scenario)
        } catch (_: Exception) {
            null
        }
        val attachmentLabel = when (personality?.attachmentStyle) {
            "anxious" -> "kaygılı (anxious)"
            "avoidant" -> "kaçıngan (avoidant)"
            "fearful_avoidant" -> "korkulu-kaçıngan (fearful-avoidant)"
            else -> "güvenli/dengeli"
        }
        val severityLabel = when {
            effectiveMultiplier >= 2.1 -> "yüksek"
            effectiveMultiplier >= 1.5 -> "orta-yüksek"
            else -> "orta"
        }
        val directive = "[HASSAS YARA TETİKLENDİ]: \"${primary.triggerTopic}\" yarasına dokunuldu (şiddet: $severityLabel). " +
            "Karakterin bağlanma stiline ($attachmentLabel) uygun gerçekçi tepki ver — abartılı tiyatro değil, içten savunma/kırılma."

        EmochiRepository.SensitiveTriggerEvaluation(
            multiplier = effectiveMultiplier,
            matchedTriggers = matched,
            promptDirective = directive,
            createdReappraisal = createdReappraisal
        )
    }

    private fun embedStoryDayInEmotionJson(emotionStateJson: String, storyDayCounter: Long): String {
        return try {
            val obj = if (emotionStateJson.trim().startsWith("{")) {
                JSONObject(emotionStateJson)
            } else {
                JSONObject()
            }
            obj.put("storyDay", storyDayCounter.coerceAtLeast(1L))
            obj.toString()
        } catch (_: Exception) {
            """{"storyDay":${storyDayCounter.coerceAtLeast(1L)}}"""
        }
    }

    suspend fun recordPendingReappraisalIfEligible(
        botId: String,
        eventDescription: String,
        emotionStateJson: String,
        currentMessageIndex: Int,
        rawDelta: Int,
        storyDayCounter: Long? = null,
        forceFromTrigger: Boolean = false
    ) {
        if (!forceFromTrigger && rawDelta > -10) return

        val activeList = pendingReappraisalDao.getActivePendingReappraisals(botId)
        if (activeList.size >= 3) {
            val oldest = activeList.first()
            pendingReappraisalDao.update(oldest.copy(expired = true, resolved = false))
        }

        val resolvedStoryDay = storyDayCounter ?: try {
            botDao.getBotById(botId)?.storyDayCounter ?: 1L
        } catch (ce: CancellationException) { throw ce } catch (_: Exception) { 1L }

        val now = System.currentTimeMillis()
        val newReappraisal = PendingReappraisalEntity(
            botId = botId,
            originalEventDescription = eventDescription.trim().take(220),
            originalEmotionState = embedStoryDayInEmotionJson(emotionStateJson, resolvedStoryDay),
            triggeredAtMessageIndex = currentMessageIndex,
            triggeredAtTimestamp = now,
            reappraisalEligibleAtMessageIndex = currentMessageIndex,
            reappraisalEligibleAtTimestamp = now,
            resolved = false,
            expired = false
        )
        pendingReappraisalDao.insert(newReappraisal)
    }

    suspend fun expireStaleReappraisals(
        botId: String,
        currentStoryDay: Long,
        regulationCapacity: Int = 50,
        elapsedJumpDays: Int = 0
    ): Int = withContext(Dispatchers.IO) {
        val activeReapps = pendingReappraisalDao.getActivePendingReappraisals(botId)
        if (activeReapps.isEmpty()) return@withContext 0
        val maxAgeDays = if (regulationCapacity >= 80) 10L else 14L
        var expiredCount = 0
        for (pr in activeReapps) {
            val triggeredStoryDay = try {
                val obj = JSONObject(pr.originalEmotionState)
                if (obj.has("storyDay")) obj.optLong("storyDay", 1L) else 1L
            } catch (_: Exception) {
                1L
            }
            val storyDayDelta = (currentStoryDay - triggeredStoryDay).coerceAtLeast(0L)
            if (storyDayDelta >= maxAgeDays || elapsedJumpDays.toLong() >= maxAgeDays) {
                pendingReappraisalDao.update(pr.copy(expired = true, resolved = false))
                expiredCount++
            }
        }
        expiredCount
    }

    // ── Sensitive Trigger & Pending Reappraisal CRUD ──────────────────────────

    suspend fun getSensitiveTriggersForBot(botId: String): List<SensitiveTriggerEntity> = withContext(Dispatchers.IO) {
        sensitiveTriggerDao.getTriggersForBot(botId)
    }

    suspend fun addSensitiveTrigger(
        botId: String,
        topic: String,
        sourceDescription: String = "",
        intensityMultiplier: Double = 2.0
    ): SensitiveTriggerEntity? = withContext(Dispatchers.IO) {
        val cleanTopic = topic.trim()
        if (cleanTopic.length < 2) return@withContext null
        val existing = sensitiveTriggerDao.getTriggersForBot(botId)
            .firstOrNull { it.triggerTopic.equals(cleanTopic, ignoreCase = true) }
        if (existing != null) return@withContext existing
        val entity = SensitiveTriggerEntity(
            botId = botId,
            triggerTopic = cleanTopic,
            sourceDescription = sourceDescription.trim().ifBlank { "Kullanıcı tarafından eklendi" },
            intensityMultiplier = intensityMultiplier.coerceIn(1.2, 2.5),
            recentTriggerCount = 0
        )
        sensitiveTriggerDao.insertOrUpdate(entity)
        sensitiveTriggerDao.getTriggersForBot(botId)
            .firstOrNull { it.triggerTopic.equals(cleanTopic, ignoreCase = true) } ?: entity
    }

    suspend fun deleteSensitiveTrigger(botId: String, triggerId: Long) = withContext(Dispatchers.IO) {
        try {
            db.openHelper.writableDatabase.execSQL(
                "DELETE FROM sensitive_triggers WHERE botId = ? AND id = ?",
                arrayOf<Any>(botId, triggerId)
            )
            lastTriggerMessageIndexMap.remove("$botId:$triggerId")
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {}
    }

    suspend fun getActivePendingReappraisalsForBot(botId: String): List<PendingReappraisalEntity> = withContext(Dispatchers.IO) {
        pendingReappraisalDao.getActivePendingReappraisals(botId)
    }
}
