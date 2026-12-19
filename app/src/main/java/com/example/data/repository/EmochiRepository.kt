package com.example.data.repository

import com.example.BuildConfig
import com.example.data.api.ModelResponseResult
import com.example.data.api.ParsedMemoryToolCall
import com.example.data.local.AffectionEventEntity
import com.example.data.local.AppDatabase
import com.example.data.local.ArchivedMemoryEntity
import com.example.data.local.BotEntity
import com.example.data.local.CastMemberEntity
import com.example.data.local.CharacterEmotionEntity
import com.example.data.local.CustomProviderEntity
import com.example.data.local.EmotionHistoryEntity
import com.example.data.local.EmotionState
import com.example.data.local.EmptyResponseLogEntity
import com.example.data.local.EntityRegistryEntity
import com.example.data.local.EntityRelationEntity
import com.example.data.local.LorebookEntity
import com.example.data.local.LorebookEntryEntity
import com.example.data.local.MemoryCheckpointEntity
import com.example.data.local.MemoryEventEntity
import com.example.data.local.MemoryFactEntity
import com.example.data.local.MemoryFragmentEntity
import com.example.data.local.MessageEntity
import com.example.data.local.MessageVersionEntity
import com.example.data.local.MilestoneEntity
import com.example.data.local.PendingReappraisalEntity
import com.example.data.local.RoutineEntity
import com.example.data.local.SensitiveTriggerEntity
import com.example.data.local.UserSettingsEntity
import com.example.data.local.WorldAtmosphere
import com.example.data.managers.ApiPriorityCodec
import com.example.data.managers.ApiProviderCatalog
import com.example.data.managers.BackupSnapshotManager
import com.example.data.managers.BotLifecycleAndRollbackManager
import com.example.data.managers.ChatTurnCoordinator
import com.example.data.managers.EmotionAndTimeCoordinator
import com.example.data.managers.GraphTraversalResult
import com.example.data.managers.LorebookManager
import com.example.data.managers.ManagerIndex
import com.example.data.managers.MemoryVaultCoordinator
import com.example.data.managers.ProviderFallbackManager
import com.example.data.managers.UtilityAiCoordinator
import com.example.util.AppFeatureFlags
import com.example.util.SecureApiKeyVault
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

data class KeyCharacter(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val desc: String = ""
)

data class Quadruple<A, B, C, D>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D
)

data class Tuple5<A, B, C, D, E>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D,
    val fifth: E
)

data class EffectiveBotSettings(
    val isNsfwAllowed: Boolean,
    val responseLength: String,
    val enableOoc: Boolean
)

data class BackupSnapshot(
    val version: Int = 2,
    val exportedAt: Long = System.currentTimeMillis(),
    val bots: List<BotEntity>,
    val messages: List<MessageEntity>,
    val settings: UserSettingsEntity,
    val memoryFacts: List<MemoryFactEntity> = emptyList(),
    val memoryEvents: List<MemoryEventEntity> = emptyList(),
    val memoryCheckpoints: List<MemoryCheckpointEntity> = emptyList(),
    val castMembers: List<CastMemberEntity> = emptyList(),
    val characterEmotions: List<CharacterEmotionEntity> = emptyList(),
    val sensitiveTriggers: List<SensitiveTriggerEntity> = emptyList(),
    val routines: List<RoutineEntity> = emptyList(),
    val entityRelations: List<EntityRelationEntity> = emptyList(),
    val milestones: List<MilestoneEntity> = emptyList(),
    val customProviders: List<CustomProviderEntity> = emptyList(),
    val pendingReappraisals: List<PendingReappraisalEntity> = emptyList(),
    val archivedMemories: List<ArchivedMemoryEntity> = emptyList(),
    val lorebooks: List<LorebookEntity> = emptyList(),
    val lorebookEntries: List<LorebookEntryEntity> = emptyList(),
    val botLorebookLinks: List<com.example.data.local.BotLorebookLinkEntity> = emptyList(),
    val entityRegistry: List<EntityRegistryEntity> = emptyList(),
    val storyProgress: List<com.example.data.local.StoryProgressEntity> = emptyList(),
    val emotionHistory: List<EmotionHistoryEntity> = emptyList(),
    val affectionEvents: List<AffectionEventEntity> = emptyList(),
    val memoryFragments: List<MemoryFragmentEntity> = emptyList(),
    val sceneTemplates: List<com.example.data.local.SceneTemplateEntity> = emptyList(),
    val messageVersions: List<MessageVersionEntity> = emptyList(),
    val userPersonasJson: String? = null
)

data class BackupImportSummary(
    val version: Int = 2,
    val botsCount: Int = 0,
    val messagesCount: Int = 0,
    val memoryFactsCount: Int = 0,
    val memoryEventsCount: Int = 0,
    val castMembersCount: Int = 0,
    val milestonesCount: Int = 0,
    val overwriteExisting: Boolean = false
)

fun UserSettingsEntity.sanitizedForBackup(): UserSettingsEntity = copy(
    customApiKey = "",
    groqApiKey = "",
    claudeApiKey = "",
    openaiApiKey = "",
    openRouterApiKey = "",
    nvidiaApiKey = "",
    mistralApiKey = "",
    backupApiKey = ""
)

fun UserSettingsEntity.mergePreservingExistingKeys(existing: UserSettingsEntity?): UserSettingsEntity {
    if (existing == null) return this
    return copy(
        customApiKey = customApiKey.ifBlank { existing.customApiKey },
        groqApiKey = groqApiKey.ifBlank { existing.groqApiKey },
        claudeApiKey = claudeApiKey.ifBlank { existing.claudeApiKey },
        openaiApiKey = openaiApiKey.ifBlank { existing.openaiApiKey },
        openRouterApiKey = openRouterApiKey.ifBlank { existing.openRouterApiKey },
        nvidiaApiKey = nvidiaApiKey.ifBlank { existing.nvidiaApiKey },
        mistralApiKey = mistralApiKey.ifBlank { existing.mistralApiKey },
        backupApiKey = backupApiKey.ifBlank { existing.backupApiKey }
    )
}

data class ProviderFallbackLogEntry(
    val timestamp: Long = System.currentTimeMillis(),
    val providerName: String,
    val status: String, // "TRYING", "SUCCESS", "FAILED"
    val statusCode: Int? = null,
    val errorMessage: String? = null,
    val layer: Int = 1
)

data class AiReplyResult(
    val replyText: String,
    val usedProvider: String,
    val systemPromptSnapshot: String = "",
    val memoryCommitSummary: EmochiRepository.MemoryCommitSummary = EmochiRepository.MemoryCommitSummary(),
    val ragRouteMode: MemoryEngine.RagRouteMode = MemoryEngine.RagRouteMode.HYBRID_FAST,
    val unlockedMilestone: MilestoneEntity? = null,
    val estimatedSystemTokens: Int = 0,
    val estimatedMemoryTokens: Int = 0,
    val estimatedMessagesTokens: Int = 0,
    val modelContextWindowTokens: Int = 128_000,
    val turnPromptTokens: Int = 0,
    val turnCandidateTokens: Int = 0,
    val finishReason: String = "",
    val isIncomplete: Boolean = false
)

object ContextMultiplierConfig {
    var publicSettingMultiplier: Double = 0.4
    var privateSettingMultiplier: Double = 1.0

    var formalModeMultiplier: Double = 0.3
    var casualModeMultiplier: Double = 1.0

    var noneTensionMultiplier: Double = 1.0
    var conflictTensionMultiplier: Double = 0.1
    var crisisTensionMultiplier: Double = 0.0

    fun getSettingMultiplier(setting: String): Double {
        val s = setting.lowercase(Locale.ROOT).trim()
        return if (s.contains("public") || s == "pub" || s == "p_pub") publicSettingMultiplier else privateSettingMultiplier
    }

    fun getModeMultiplier(mode: String): Double {
        val m = mode.lowercase(Locale.ROOT).trim()
        return if (m.contains("formal") || m == "form" || m == "f") formalModeMultiplier else casualModeMultiplier
    }

    fun getTensionMultiplier(tension: String): Double {
        val t = tension.lowercase(Locale.ROOT).trim()
        return when {
            t.contains("crisis") || t == "cris" || t == "cr" -> crisisTensionMultiplier
            t.contains("conflict") || t == "conf" || t == "c" -> conflictTensionMultiplier
            else -> noneTensionMultiplier
        }
    }
}

/**
 * EmochiRepository — Geriye %100 uyumlu Modüler Facade.
 *
 * Tüm iş mantığı 5 bağımsız, döngüsüz koordinatöre bölünmüştür:
 * - [BookDeterministicReplyEngine]: İnteraktif kitap yanıt motoru
 * - [BotLifecycleAndRollbackManager]: Bot/Lorebook/Mesaj CRUD, sürüm geçişi, dallanma, atomik geri alma/sarma
 * - [MemoryVaultCoordinator]: Neural Vault, Gizli RAG, Multi-POV Living Memory, TTL, Checkpoint/Saga, Two-Stage RAG
 * - [EmotionAndTimeCoordinator]: `[[STATE_JSON]]` duygu motoru, hikâye zamanı/yaş, başlangıç analizi, hassas tetikler, dönüm noktaları
 * - [ChatTurnCoordinator]: Sohbet turu orkestrasyonu, streaming, bağlam penceresi, Utility LLM, sağlayıcı bağlantı testleri
 */
class EmochiRepository(
    private val db: AppDatabase,
    private val context: android.content.Context? = null
) {
    companion object {
        @Volatile
        var activeBotId: String? = null

        @Volatile
        var ovhCooldownUntilTimestamp: Long = 0L

        const val THRESHOLD_VECTOR_ONLY = 0.75f
        const val THRESHOLD_QUERY_REWRITE = 0.50f
        const val MAX_USER_INPUT_CHARS = 4000
        private const val BUFFER_MAX_SIZE = 30
        private const val BUFFER_EXPIRY_TURNS = 40

        @JvmStatic
        fun cleanEmotionTags(rawText: String): String {
            if (rawText.isBlank()) return ""
            val result = com.example.util.ProtocolTagStripper.stripAllInternalProtocols(rawText)

            val cleanLines = result.lines().filterNot { line ->
                val trimmed = line.trim().trimStart('-', '*', '•', '>', ' ', '"', '\'').trim()
                val l = trimmed.lowercase(Locale.ROOT)
                val lTr = trimmed.lowercase(Locale.forLanguageTag("tr-TR"))

                fun checkPrefix(p: String): Boolean = l.startsWith(p) || lTr.startsWith(p)

                checkPrefix("primary_emotion") ||
                checkPrefix("secondary_emotion") ||
                checkPrefix("primary_emotions") ||
                checkPrefix("secondary_emotions") ||
                checkPrefix("dominant_emotion") ||
                checkPrefix("suppressed_emotion") ||
                checkPrefix("computed_secondary_emotion") ||
                checkPrefix("birincil") ||
                checkPrefix("ikincil") ||
                checkPrefix("dominant_duygu") ||
                checkPrefix("baskın_duygu") ||
                checkPrefix("baskin_duygu") ||
                checkPrefix("baskılanan") ||
                checkPrefix("baskilanan") ||
                checkPrefix("bastırılan") ||
                checkPrefix("bastirilan") ||
                checkPrefix("yakınlık") ||
                checkPrefix("yakinlik") ||
                checkPrefix("güven") ||
                checkPrefix("guven") ||
                checkPrefix("kırgınlık") ||
                checkPrefix("kirginlik") ||
                checkPrefix("saygı") ||
                checkPrefix("saygi") ||
                checkPrefix("rahatlık") ||
                checkPrefix("rahatlik") ||
                checkPrefix("gerilim") ||
                checkPrefix("bağlılık") ||
                checkPrefix("baglilik") ||
                checkPrefix("takıntı") ||
                checkPrefix("takinti") ||
                checkPrefix("relationship_axes") ||
                checkPrefix("physicalcomfortscore") ||
                checkPrefix("fiziksel_rahatlık") ||
                checkPrefix("fiziksel_rahatlik") ||
                checkPrefix("self_check") ||
                checkPrefix("schemaversion") ||
                checkPrefix("mood:") ||
                checkPrefix("secondary_mood:") ||
                checkPrefix("suppressed_emotion:") ||
                checkPrefix("intensity:") ||
                checkPrefix("current_event:") ||
                checkPrefix("macro_atmosphere:") ||
                checkPrefix("micro_atmosphere:") ||
                checkPrefix("affection_delta:") ||
                checkPrefix("trust_delta:") ||
                checkPrefix("tension_delta:") ||
                checkPrefix("hurt_delta:") ||
                checkPrefix("speech_pattern:") ||
                checkPrefix("obsession_delta:") ||
                checkPrefix("active_memory_call") ||
                checkPrefix("[active_memory_call") ||
                checkPrefix("[emotion_update") ||
                checkPrefix("[character_emotion") ||
                checkPrefix("[world_atmosphere") ||
                checkPrefix("[[state") ||
                checkPrefix("[state_json") ||
                checkPrefix("state_json") ||
                checkPrefix("[[character_emotion") ||
                checkPrefix("[[cast_member") ||
                checkPrefix("[/character_emotion") ||
                checkPrefix("[[/character_emotion") ||
                checkPrefix("[/world_atmosphere") ||
                checkPrefix("[/emotion_update") ||
                checkPrefix("[/cast_member") ||
                checkPrefix("delta:") ||
                checkPrefix("reason:") ||
                checkPrefix("setting:") ||
                checkPrefix("mode:") ||
                checkPrefix("tension:") ||
                checkPrefix("affection:") ||
                checkPrefix("trust:") ||
                checkPrefix("hurt:") ||
                checkPrefix("obsession:") ||
                checkPrefix("respect:") ||
                checkPrefix("comfort:") ||
                // Filter pipe-separated emotion stat lines e.g. "Yakınlık: 55/100 | Güven: 65/100 | Kırgınlık: 0/100"
                (trimmed.contains("|") && (
                    l.contains("güven:") || l.contains("guven:") || l.contains("trust:") ||
                    l.contains("kırgınlık:") || l.contains("kirginlik:") || l.contains("hurt:") ||
                    l.contains("yakınlık:") || l.contains("yakinlik:") || l.contains("affection:") ||
                    l.contains("saygı:") || l.contains("saygi:") || l.contains("respect:") ||
                    l.contains("gerilim:") || l.contains("tension:")
                )) ||
                trimmed.matches(Regex("""(?i)(?:yakınlık|yakinlik|affection|güven|guven|trust|kırgınlık|kirginlik|hurt|gerilim|tension)\s*:\s*\d+.*""")) ||
                l.contains("character_emotion") ||
                l.contains("world_atmosphere") ||
                l.contains("emotion_update") ||
                l.contains("[[state") ||
                l.contains("[state_json")
            }

            val cleaned = cleanLines.joinToString("\n").trim()
            if (cleaned.isNotBlank()) return cleaned

            // Fallback 1: Try parsing pure JSON responses for embedded narrative text (never recycle STATE_JSON / <think>!)
            val looksLikeInternalTagOnly = rawText.contains("STATE_JSON", ignoreCase = true) ||
                rawText.contains("[[STATE", ignoreCase = true) ||
                rawText.contains("<think>", ignoreCase = true) ||
                rawText.contains("<reasoning>", ignoreCase = true) ||
                com.example.util.ProtocolTagStripper.containsProtocolJsonSignature(rawText)
            if (!looksLikeInternalTagOnly) {
                try {
                    val jsonMatch = Regex("""(?is)\{.*\}""").find(rawText)?.value
                    if (jsonMatch != null) {
                        val jsonObj = JSONObject(jsonMatch)
                        val possibleKeys = listOf("response_text", "dialogue", "response", "reply", "message", "content", "narrative", "text")
                        for (key in possibleKeys) {
                            val str = jsonObj.optString(key, "")
                            if (str.isNotBlank()) {
                                return cleanEmotionTags(str.trim())
                            }
                        }
                    }
                } catch (_: Exception) {}
            }

            // Zero tag leakage: if only internal tags/think blocks existed, return empty string (0 chars leaked)
            return ""
        }

        fun calculateCastMemberDifficultyMultiplier(role: String, characterName: String, cueSentence: String = ""): Double {
            val combined = "$role $characterName $cueSentence".lowercase(Locale.forLanguageTag("tr-TR"))
            return when {
                combined.contains("düşman") || combined.contains("rakip") || combined.contains("hain") || combined.contains("hasım") -> 0.50

                combined.contains("patron") || combined.contains("boss") || combined.contains("yönetici") ||
                combined.contains("müdür") || combined.contains("ceo") || combined.contains("öğretmen") ||
                combined.contains("hoca") || combined.contains("profesör") || combined.contains("doktor") ||
                combined.contains("dr.") || combined.contains("komutan") || combined.contains("subay") ||
                combined.contains("amir") || combined.contains("yüzbaşı") || combined.contains("kaptan") ||
                combined.contains("kral") || combined.contains("prens") || combined.contains("baba") ||
                combined.contains("anne") -> 0.70

                combined.contains("yabancı") || combined.contains("tanıdık") || combined.contains("müşteri") ||
                combined.contains("barista") || combined.contains("garson") || combined.contains("sürücü") -> 0.85

                combined.contains("sevgili") || combined.contains("eş") || combined.contains("yakın dost") ||
                combined.contains("dost") || combined.contains("arkadaşım") || combined.contains("kardeş") -> 1.40

                combined.contains("güvenilir arkadaş") || combined.contains("sırdaş") -> 1.20

                else -> 1.05
            }
        }

        fun determineEffectiveRoleMultiplier(member: CastMemberEntity, sceneContext: String): Double {
            val lowerContext = sceneContext.lowercase(Locale.forLanguageTag("tr-TR"))
            val workWords = listOf("işyeri", "ofis", "rapor", "toplantı", "görev", "şirket", "proje", "patron", "çalış", "mesai", "bütçe", "sunum")
            val hasStandaloneIs = Regex("""\biş\b""").containsMatchIn(lowerContext)
            val isWorkContext = hasStandaloneIs || workWords.any { lowerContext.contains(it) }
            val isPersonalContext = listOf("özel", "anı", "eski", "akşam", "sevgili", "aşk", "ev", "kahve", "sohbet", "yemek", "kalp", "romantik", "baş başa", "gece").any { lowerContext.contains(it) }

            val candidateRoles = mutableListOf<String>()
            if (member.role.isNotBlank()) {
                member.role.split("/", ",").map { it.trim() }.filter { it.isNotBlank() }.forEach { candidateRoles.add(it) }
            }
            if (member.secondaryRole.isNotBlank()) {
                member.secondaryRole.split("/", ",").map { it.trim() }.filter { it.isNotBlank() }.forEach { candidateRoles.add(it) }
            }
            if (member.multiRoleJson.isNotBlank() && member.multiRoleJson != "[]") {
                try {
                    val arr = JSONArray(member.multiRoleJson)
                    for (i in 0 until arr.length()) {
                        val r = arr.optString(i).trim()
                        if (r.isNotBlank() && !r.startsWith("alias:", ignoreCase = true)) {
                            candidateRoles.add(r)
                        }
                    }
                } catch (_: Exception) {}
            }

            val baseMult = if (member.baseAffectionDifficultyMultiplier > 0.0) {
                member.baseAffectionDifficultyMultiplier
            } else {
                calculateCastMemberDifficultyMultiplier(member.role, member.name, "")
            }

            val roleMultipliers = candidateRoles.distinct().map { roleItem ->
                calculateCastMemberDifficultyMultiplier(roleItem, member.name, "")
            }.toMutableList()
            if (member.baseAffectionDifficultyMultiplier > 0.0) {
                roleMultipliers.add(member.baseAffectionDifficultyMultiplier)
            }

            if (roleMultipliers.size > 1) {
                val chosen = when {
                    isWorkContext && !isPersonalContext -> roleMultipliers.minOrNull() ?: baseMult
                    isPersonalContext && !isWorkContext -> roleMultipliers.maxOrNull() ?: baseMult
                    isWorkContext && isPersonalContext -> roleMultipliers.minOrNull() ?: baseMult
                    else -> roleMultipliers.minOrNull() ?: baseMult
                }
                android.util.Log.d("MultiRole", "[determineEffectiveRoleMultiplier] ${member.name} roles=${candidateRoles.distinct()} multipliers=$roleMultipliers isWork=$isWorkContext isPersonal=$isPersonalContext → chosen=$chosen")
                return chosen
            }
            return baseMult
        }

        // ─── Central: single-source provider/settings resolution for utility calls ─────────
        fun resolveActiveProviderAndSettings(
            settings: UserSettingsEntity,
            customMap: Map<Long, CustomProviderEntity>,
            buildKey: String,
            apiKey: String? = null
        ): Pair<String?, UserSettingsEntity> {
            val effectiveSettings = if (!apiKey.isNullOrBlank()) {
                when (settings.selectedProvider) {
                    "groq" -> if (settings.groqApiKey.isBlank()) settings.copy(groqApiKey = apiKey) else settings
                    "claude" -> if (settings.claudeApiKey.isBlank()) settings.copy(claudeApiKey = apiKey) else settings
                    "openai" -> if (settings.openaiApiKey.isBlank()) settings.copy(openaiApiKey = apiKey) else settings
                    "openrouter" -> if (settings.openRouterApiKey.isBlank()) settings.copy(openRouterApiKey = apiKey) else settings
                    "nvidia" -> if (settings.nvidiaApiKey.isBlank()) settings.copy(nvidiaApiKey = apiKey) else settings
                    "mistral" -> if (settings.mistralApiKey.isBlank()) settings.copy(mistralApiKey = apiKey) else settings
                    else -> if (settings.customApiKey.isBlank()) settings.copy(customApiKey = apiKey) else settings
                }
            } else settings

            val hasValidGemini = effectiveSettings.customApiKey.isNotBlank() || (buildKey.isNotBlank() && buildKey != "MY_GEMINI_API_KEY")
            fun hasKey(p: String): Boolean = when (p) {
                "gemini" -> hasValidGemini
                "groq" -> effectiveSettings.groqApiKey.isNotBlank() || effectiveSettings.customApiKey.isNotBlank()
                "claude" -> effectiveSettings.claudeApiKey.isNotBlank()
                "openai" -> effectiveSettings.openaiApiKey.isNotBlank()
                "openrouter" -> effectiveSettings.openRouterApiKey.isNotBlank()
                "nvidia" -> effectiveSettings.nvidiaApiKey.isNotBlank()
                "mistral" -> effectiveSettings.mistralApiKey.isNotBlank()
                "llm7" -> effectiveSettings.enableLlm7 && effectiveSettings.llm7Enabled
                "pollinations" -> effectiveSettings.enablePollinations && effectiveSettings.pollinationsEnabled
                "ovh" -> effectiveSettings.enableOvh && effectiveSettings.ovhEnabled
                else -> if (p.startsWith("custom_")) {
                    val id = p.removePrefix("custom_").toLongOrNull()
                    id != null && customMap.containsKey(id)
                } else false
            }
            val freeFirst = ApiPriorityCodec.isFreeFirst(effectiveSettings.fallbackChainOrder)
            val keyedChain = ApiPriorityCodec.resolveOrderedConfiguredKeyedProviders(
                settings = effectiveSettings,
                customProviders = customMap.values.toList()
            ).filter { hasKey(it) }
            val freeChain = ApiProviderCatalog.FREE_KEYLESS_IDS.filter { hasKey(it) }

            val active = if (freeFirst) {
                freeChain.firstOrNull() ?: keyedChain.firstOrNull()
            } else {
                keyedChain.firstOrNull()
                    ?: if (hasKey(effectiveSettings.selectedProvider)) effectiveSettings.selectedProvider else null
                    ?: freeChain.firstOrNull()
            } ?: if (hasValidGemini) "gemini" else null

            android.util.Log.d("resolveActiveProvider", "[resolveActiveProviderAndSettings] freeFirst=$freeFirst selected=${settings.selectedProvider} → active=$active")
            return Pair(active, effectiveSettings)
        }

        fun evaluateCharacterSignificance(
            candidateName: String,
            sceneContext: String,
            apiKey: String? = null
        ): Quadruple<Boolean, String, Int, Double> {
            val clean = candidateName.trim().removeSurrounding("\"").removeSurrounding("'")
            val lower = clean.lowercase()

            val genericExtras = setOf("garson", "zorba", "çocuk", "adam", "kadın", "polis", "müşteri", "yoldan geçen", "şoför", "taksici", "nöbetçi", "biri", "herkes")
            if (genericExtras.contains(lower) || genericExtras.any { lower.contains(it) && !lower.contains("doktor") && !lower.contains("komutan") }) {
                return Quadruple(false, "Figüran", 20, 1.0)
            }

            val isProperName = clean.length in 3..25 && clean.firstOrNull()?.isUpperCase() == true
            val hasSpeechOrTitle = sceneContext.contains("$clean dedi") || sceneContext.contains("$clean sordu") ||
                    sceneContext.contains("Bay $clean") || sceneContext.contains("Doktor $clean") || sceneContext.contains("Dr. $clean") ||
                    clean.contains("Doktor", ignoreCase = true) || clean.contains("Dr.", ignoreCase = true) ||
                    clean.contains("Komutan", ignoreCase = true) || clean.contains("Kaptan", ignoreCase = true)
            val confidence = if (hasSpeechOrTitle) 85 else if (isProperName) 65 else 40
            val role = when {
                clean.contains("Doktor", ignoreCase = true) || clean.contains("Dr.", ignoreCase = true) ||
                sceneContext.contains("Doktor", ignoreCase = true) || sceneContext.contains("Dr.", ignoreCase = true) -> "Doktor"
                clean.contains("Komutan", ignoreCase = true) || clean.contains("Kaptan", ignoreCase = true) ||
                sceneContext.contains("Komutan", ignoreCase = true) || sceneContext.contains("Kaptan", ignoreCase = true) -> "Komutan"
                sceneContext.contains("arkadaş", ignoreCase = true) || sceneContext.contains("dost", ignoreCase = true) -> "Arkadaş"
                else -> "Yan Karakter"
            }
            val mult = calculateCastMemberDifficultyMultiplier(role, clean, sceneContext)
            return Quadruple(confidence >= 50, role, confidence, mult)
        }

        fun calculateClampedDelta(
            prevAffection: Int,
            rawDelta: Int,
            totalMsgCount: Int,
            baseMultiplier: Double,
            combinedContextMult: Double,
            personalityAffectionMult: Double,
            recoveryLockUntilMessageCount: Int,
            dailyAffectionGain: Int,
            consecutivePositiveCount: Int,
            regCount: Int = 0,
            isEstablishedRomantic: Boolean = false
        ): Int = EmotionEngine.calculateClampedAffectionDelta(
            prevAffection = prevAffection,
            rawDelta = rawDelta,
            totalMsgCount = totalMsgCount,
            baseMultiplier = baseMultiplier,
            combinedContextMult = combinedContextMult,
            personalityAffectionMult = personalityAffectionMult,
            recoveryLockUntilMessageCount = recoveryLockUntilMessageCount,
            dailyAffectionGain = dailyAffectionGain,
            consecutivePositiveCount = consecutivePositiveCount,
            regCount = regCount,
            isEstablishedRomantic = isEstablishedRomantic
        )

        fun sanitizeModelName(model: String): String {
            val trimmed = model.trim()
            val clean = trimmed.lowercase()
            return when {
                clean.contains("decommissioned") ||
                    clean == "llama3-70b-8192" ||
                    clean == "llama3-8b-8192" -> "openai/gpt-oss-120b"
                clean.isEmpty() -> "gemini-2.0-flash"
                else -> trimmed
            }
        }

        fun getEffectiveModelForProvider(settings: UserSettingsEntity): String {
            val provider = settings.selectedProvider.lowercase(Locale.ROOT).trim()
            val raw = when (provider) {
                "groq" -> settings.groqModel.ifBlank { "openai/gpt-oss-120b" }
                "openai" -> settings.openaiModel.ifBlank { "gpt-4o" }
                "gemini" -> settings.geminiModel.ifBlank { "gemini-2.0-flash" }
                "claude" -> settings.claudeModel.ifBlank { "claude-3-5-sonnet-20241022" }
                "openrouter" -> settings.openRouterModel.ifBlank { "deepseek/deepseek-chat" }
                "nvidia" -> settings.nvidiaModel.ifBlank { "deepseek-ai/deepseek-v4-flash" }
                "mistral" -> settings.mistralModel.ifBlank { "mistral-large-latest" }
                "pollinations" -> settings.pollinationsModel.ifBlank { "openai" }
                "ovh" -> settings.ovhModel.ifBlank { "meta-llama/Meta-Llama-3-70B-Instruct" }
                else -> "gemini-2.0-flash"
            }
            return sanitizeModelName(raw)
        }

        const val USER_CUSTOM_TRIGGER_PREFIX = "[USER] "

        /**
         * Starter bots, template bots, interactive books, and bots created/cloned from templates
         * are NEVER allowed to be published publicly ("Herkese Açık olamaz").
         */
        fun isBotPublishable(bot: BotEntity): Boolean {
            if (bot.isTemplate) return false
            if (bot.mode.equals("book", ignoreCase = true)) return false
            val idLower = bot.id.lowercase(Locale.ROOT)
            if (idLower.startsWith("starter_") ||
                idLower.startsWith("preset_") ||
                idLower.startsWith("book_") ||
                idLower.startsWith("aiden_") ||
                idLower.startsWith("tpl_")
            ) {
                return false
            }
            if (AppFeatureFlags.isTemplateOriginBot(bot.id)) return false
            return true
        }

        // ─── Utility Model Resolution ────────────────────────────────────────────
        fun resolveUtilityModel(
            providerKey: String,
            settings: UserSettingsEntity,
            customProvider: CustomProviderEntity? = null
        ): String {
            val normalizedKey = providerKey.lowercase(Locale.ROOT).trim()
            if (customProvider != null) {
                val manual = customProvider.utilityModel.trim()
                if (manual.isNotBlank() && (customProvider.utilityModelSource.equals("manual", ignoreCase = true) || customProvider.utilityModelSource.isBlank())) {
                    return manual
                }
            }
            val aiSelected = AppFeatureFlags.getAiUtilityModel(normalizedKey)
            if (!aiSelected.isNullOrBlank()) {
                return aiSelected
            }
            return when (normalizedKey) {
                "groq" -> "openai/gpt-oss-20b"
                "openai" -> "gpt-4o-mini"
                "claude" -> "claude-3-haiku-20240307"
                "mistral" -> "mistral-small-latest"
                "gemini" -> "gemini-2.0-flash"
                "openrouter" -> "google/gemini-2.0-flash-lite-001"
                "nvidia" -> "meta/llama-3.1-8b-instruct"
                "pollinations" -> "openai-fast"
                "ovh" -> "Llama-3.2-3B-Instruct"
                "llm7" -> "gpt-4o-mini"
                else -> {
                    val manual = customProvider?.utilityModel?.takeIf { it.isNotBlank() }
                    if (manual != null) {
                        return manual
                    }
                    val autoDetected = customProvider?.let { parseDetectedSmallModels(it.detectedSmallModels).firstOrNull() }
                    if (autoDetected != null) {
                        return autoDetected
                    }
                    customProvider?.modelName?.takeIf { it.isNotBlank() } ?: "gpt-4o-mini"
                }
            }
        }

        fun parseDetectedSmallModels(json: String): List<String> {
            if (json.isBlank() || json == "[]") return emptyList()
            return try {
                val arr = JSONArray(json)
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            } catch (_: Exception) { emptyList() }
        }

        fun detectSmallModelCandidates(modelIds: List<String>): List<String> {
            val smallKeywords = setOf("mini", "small", "lite", "flash", "nano", "turbo", "fast", "tiny", "base")
            val paramRegex = Regex("""(\d+)b\b""", RegexOption.IGNORE_CASE)
            val namePriority = listOf("mini", "small", "lite", "flash", "nano", "turbo", "fast", "tiny", "base")

            data class Candidate(val id: String, val paramCount: Int?, val nameRank: Int)

            return modelIds
                .filter { id ->
                    val lower = id.lowercase()
                    val param = paramRegex.find(lower)?.groupValues?.get(1)?.toIntOrNull()
                    if (param != null && param > 20) {
                        false
                    } else {
                        smallKeywords.any { lower.contains(it) } || (param != null && param <= 20)
                    }
                }
                .map { id ->
                    val lower = id.lowercase()
                    val param = paramRegex.find(lower)?.groupValues?.get(1)?.toIntOrNull()
                    val nameRank = namePriority.indexOfFirst { lower.contains(it) }.let { if (it == -1) 999 else it }
                    Candidate(id, param, nameRank)
                }
                .sortedWith(compareBy(
                    { it.paramCount ?: Int.MAX_VALUE },
                    { it.nameRank }
                ))
                .map { it.id }
        }
    }

    // ── Passive Nested DTO Contracts (100% backward compatible) ──────────────

    data class ClassificationCallFailure(
        val provider: String,
        val errorMessage: String,
        val timestamp: Long = System.currentTimeMillis()
    )

    data class SensitiveTriggerEvaluation(
        val multiplier: Double = 1.0,
        val matchedTriggers: List<SensitiveTriggerEntity> = emptyList(),
        val promptDirective: String = "",
        val createdReappraisal: Boolean = false
    )

    data class MemoryRankingWeights(
        val semanticWeight: Float = 0.45f,
        val keywordWeight: Float = 0.25f,
        val importanceWeight: Float = 0.20f,
        val recencyWeight: Float = 0.10f,
        val properNounKeywordWeight: Float = 0.40f,
        val properNounSemanticWeight: Float = 0.30f
    ) {
        companion object {
            @Volatile
            var activeConfig: MemoryRankingWeights = MemoryRankingWeights()

            fun forQuery(queryText: String, baseConfig: MemoryRankingWeights = activeConfig): MemoryRankingWeights {
                val hasProperNoun = queryText.any { it.isUpperCase() } &&
                    queryText.split(Regex("\\s+")).any { word ->
                        val cleanWord = word.trim(',', '.', '?', '!', ':', ';', '"', '\'', '(', ')')
                        cleanWord.length >= 3 && cleanWord.first().isUpperCase()
                    }
                val hasDate = Regex("""(?i)\d{1,4}[-/\.]\d{1,2}|pazartesi|salı|çarşamba|perşembe|cuma|cumartesi|pazar|ocak|şubat|mart|nisan|mayıs|haziran|temmuz|ağustos|eylül|ekim|kasım|aralık|\d{4}""").containsMatchIn(queryText)
                return if (hasProperNoun || hasDate) {
                    baseConfig.copy(
                        semanticWeight = baseConfig.properNounSemanticWeight,
                        keywordWeight = baseConfig.properNounKeywordWeight
                    )
                } else {
                    baseConfig
                }
            }
        }
    }

    data class TwoStageRetrievalResult(
        val retrievedEvents: List<MemoryEventEntity>,
        val retrievedFacts: List<MemoryFactEntity>,
        val topSimilarityScore: Float,
        val retrievalStageUsed: String
    )

    data class MemoryCommitSummary(
        val savedFactsCount: Int = 0,
        val updatedFactsCount: Int = 0,
        val deletedFactsCount: Int = 0,
        val savedMemoryPov: String? = null,
        val savedMemoryTitle: String? = null
    ) {
        val hasAnyChange: Boolean
            get() = savedFactsCount > 0 || updatedFactsCount > 0 || deletedFactsCount > 0 || !savedMemoryTitle.isNullOrBlank()

        fun mergeWith(other: MemoryCommitSummary): MemoryCommitSummary = MemoryCommitSummary(
            savedFactsCount = savedFactsCount + other.savedFactsCount,
            updatedFactsCount = updatedFactsCount + other.updatedFactsCount,
            deletedFactsCount = deletedFactsCount + other.deletedFactsCount,
            savedMemoryPov = other.savedMemoryPov ?: savedMemoryPov,
            savedMemoryTitle = other.savedMemoryTitle ?: savedMemoryTitle
        )
    }

    data class MemoryConsolidationReport(
        val removedEnglishSpamCount: Int = 0,
        val mergedDuplicateEventsCount: Int = 0,
        val normalizedLabelsCount: Int = 0
    )

    data class CastMemberAuditResult(
        val member: CastMemberEntity,
        val isLikelyExtra: Boolean,
        val reason: String
    )

    data class CheckpointAccessWindow(
        val fullRecentCheckpoints: List<MemoryCheckpointEntity>,
        val olderRetrievedByEmbedding: List<MemoryCheckpointEntity>
    )

    data class StoryTimeAdvanceResult(
        val updatedBot: BotEntity,
        val deltaDays: Int,
        val newSceneTime: String?,
        val decayResult: EmotionEngine.DecayResult?
    )

    data class TimelineRecalibrationResult(
        val updatedBot: BotEntity,
        val previousDay: Long,
        val newDay: Long,
        val previousSceneTime: String,
        val newSceneTime: String,
        val newCalendarDate: String,
        val scannedMessageCount: Int,
        val updatedEventCount: Int,
        val usedAi: Boolean,
        val reason: String
    )

    data class CastRecalibrationResult(
        val scannedMessageCount: Int,
        val addedCount: Int,
        val updatedCount: Int,
        val removedFalsePositives: Int,
        val mergedDuplicates: Int,
        val normalizedRoles: Int,
        val totalActiveCastCount: Int,
        val usedAi: Boolean,
        val summaryNote: String = ""
    )

    data class EmotionalRegulationOutput(
        val isRegulationActive: Boolean,
        val rawDelta: Int,
        val outwardExpressedDelta: Int,
        val capacity: Int
    )

    data class ProviderTestResult(
        val isSuccess: Boolean,
        val supportsFunctionCalling: Boolean = false,
        val errorMessage: String = "",
        val rawResponse: String = "",
        val latencyMs: Long = 0L
    )

    internal data class PreparedNarrativeTurn(
        val settings: UserSettingsEntity,
        val effectiveModel: String,
        val updatedBot: BotEntity,
        val contextMessages: List<MessageEntity>,
        val sysPrompt: String,
        val ragRouteMode: MemoryEngine.RagRouteMode,
        val activeRoutine: RoutineEntity?,
        val currentStoryDayKey: String,
        val modelContextWindowTokens: Int = 128_000,
        val estimatedSystemTokens: Int = 0,
        val estimatedMemoryTokens: Int = 0,
        val estimatedMessagesTokens: Int = 0
    )

    // ── Lifecycle, DAOs & Shared Serialization ───────────────────────────────

    internal val repositoryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var backupDebounceJob: Job? = null
    private val BACKUP_DEBOUNCE_MS = 10_000L
    private val trLocale = Locale.forLanguageTag("tr-TR")

    /** Explicit lifecycle teardown for tests or process shutdown (prevents leaked repositoryScope). */
    fun close() {
        backupDebounceJob?.cancel()
        backupDebounceJob = null
        repositoryScope.cancel()
    }

    internal val botDao = db.botDao()
    internal val messageDao = db.messageDao()
    internal val settingsDao = db.userSettingsDao()
    internal val fragmentDao = db.memoryFragmentDao()
    internal val emotionDao = db.characterEmotionDao()
    internal val storyProgressDao = db.storyProgressDao()
    internal val affectionEventDao = db.affectionEventDao()
    internal val promptViolationLogDao = db.promptViolationLogDao()
    internal val sceneTemplateDao = db.sceneTemplateDao()
    internal val memoryFactDao = db.memoryFactDao()
    internal val memoryEventDao = db.memoryEventDao()
    internal val entityRegistryDao = db.entityRegistryDao()
    internal val memoryCheckpointDao = db.memoryCheckpointDao()
    internal val castMemberDao = db.castMemberDao()
    internal val emotionHistoryDao = db.emotionHistoryDao()
    internal val selfCheckFailureLogDao = db.selfCheckFailureLogDao()
    internal val sensitiveTriggerDao = db.sensitiveTriggerDao()
    internal val pendingReappraisalDao = db.pendingReappraisalDao()
    internal val activeMemoryCallLogDao = db.activeMemoryCallLogDao()
    internal val timePerceptionMismatchLogDao = db.timePerceptionMismatchLogDao()
    internal val malformedOutputLogDao = db.malformedOutputLogDao()
    internal val entityRelationDao = db.entityRelationDao()
    internal val routineDao = db.routineDao()
    internal val implicitCorrectionLogDao = db.implicitCorrectionLogDao()
    internal val archivedMemoryDao = db.archivedMemoryDao()
    internal val lorebookDao = db.lorebookDao()
    internal val turnRollbackSnapshotDao = db.turnRollbackSnapshotDao()
    internal val messageVersionDao = db.messageVersionDao()

    val lorebookManager = LorebookManager(lorebookDao)
    val utilityAiCoordinator = UtilityAiCoordinator()

    val managers: ManagerIndex by lazy {
        ManagerIndex(
            db = db,
            onLogFallback = { entry -> chatTurnCoordinator.logFallbackAttempt(entry) }
        )
    }

    private val moshi = Moshi.Builder().add(KotlinJsonAdapterFactory()).build()
    private val keyCharListAdapter = moshi.adapter<List<KeyCharacter>>(
        Types.newParameterizedType(List::class.java, KeyCharacter::class.java)
    )
    private val backupAdapter = moshi.adapter(BackupSnapshot::class.java)

    private val backupSnapshotManager: BackupSnapshotManager by lazy {
        BackupSnapshotManager(
            db = db,
            context = context,
            backupAdapter = backupAdapter,
            onAfterRestore = {
                chatTurnCoordinator.clearAllSummarizedCounts()
                managers.memoryRetrievalManager.clearAllCaches()
                autoBackupToStorage()
            }
        )
    }

    // ── Modular Coordinators (Zero Circular Dependencies) ────────────────────

    private val memoryVaultCoordinator: MemoryVaultCoordinator by lazy {
        MemoryVaultCoordinator(
            db = db,
            context = context,
            managers = managers,
            utilityAiCoordinator = utilityAiCoordinator,
            getBuildConfigKey = ::getBuildConfigKey,
            getOrCreateSettings = ::getOrCreateSettings,
            getCastMembersForBot = { botId -> managers.castMemberManager.getCastMembersForBot(botId) },
            extractAndSaveEntityRelations = { botId, text ->
                managers.worldStateManager.extractAndSaveEntityRelations(botId = botId, text = text)
            },
            recordActiveInSceneCast = { botId, names, msgIdx ->
                emotionAndTimeCoordinator.recordActiveInSceneCast(botId, names, msgIdx)
            },
            callUtilityLlm = { settings, sysPrompt, userMsg, botId, maxTokens, timeoutMs ->
                chatTurnCoordinator.callUtilityLlm(
                    settings = settings,
                    systemPrompt = sysPrompt,
                    userMessage = userMsg,
                    botId = botId,
                    maxTokens = maxTokens,
                    timeoutMs = timeoutMs
                )
            },
            finalizeTurnRollbackSnapshot = { botId, messageId ->
                botLifecycleManager.finalizeTurnRollbackSnapshot(botId, messageId)
            },
            consumeLayer1TimeUpdateFlag = { botId ->
                emotionAndTimeCoordinator.consumeLayer1TimeUpdateFlag(botId)
            },
            getTurnsSinceLastTimeChange = { botId ->
                emotionAndTimeCoordinator.getTurnsSinceLastTimeChange(botId)
            },
            recordNoTimeChangeTurn = { botId ->
                emotionAndTimeCoordinator.recordNoTimeChangeTurn(botId)
            },
            applyHybridTimeUpdate = { botId, deltaDays, newSceneTime, sourceMessageId ->
                val result = emotionAndTimeCoordinator.advanceStoryTime(
                    botId = botId,
                    deltaDays = deltaDays,
                    newSceneTime = newSceneTime
                )
                if (result != null && !sourceMessageId.isNullOrBlank()) {
                    botLifecycleManager.syncMessageVersionPostTimeState(botId, sourceMessageId)
                }
                result != null
            }
        )
    }

    private val emotionAndTimeCoordinator: EmotionAndTimeCoordinator by lazy {
        EmotionAndTimeCoordinator(
            db = db,
            context = context,
            managers = managers,
            memoryVaultCoordinator = memoryVaultCoordinator,
            parseKeyCharacters = ::parseKeyCharacters,
            getOrCreateSettings = ::getOrCreateSettings,
            getRegenerateCount = { botId -> chatTurnCoordinator.getRegenerateCount(botId) },
            callUtilityLlm = { settings, sysPrompt, userMsg, botId, maxTokens, timeoutMs ->
                chatTurnCoordinator.callUtilityLlm(
                    settings = settings,
                    systemPrompt = sysPrompt,
                    userMessage = userMsg,
                    botId = botId,
                    maxTokens = maxTokens,
                    timeoutMs = timeoutMs
                )
            }
        )
    }

    private val botLifecycleManager: BotLifecycleAndRollbackManager by lazy {
        BotLifecycleAndRollbackManager(
            db = db,
            context = context,
            lorebookManager = lorebookManager,
            utilityAiCoordinator = utilityAiCoordinator,
            parseKeyCharacters = ::parseKeyCharacters,
            serializeKeyCharacters = ::serializeKeyCharacters,
            extractAndSaveRoutinesFromBotPersonality = { botId, personality, scenario ->
                managers.worldStateManager.extractAndSaveRoutinesFromBotPersonality(botId, personality, scenario)
            },
            ensureKeyCharacterMirroredAsCastMember = { botId, keyChar ->
                managers.castMemberManager.ensureKeyCharacterMirroredAsCastMember(botId, keyChar)
            },
            updateCastMembersAgeForBot = { botId, dateStr ->
                managers.castMemberManager.updateCastMembersAgeForBot(botId, dateStr)
            },
            persistBaselineTriggersInTx = { botId, triggers ->
                emotionAndTimeCoordinator.persistBaselineTriggersInTx(botId, triggers)
            },
            getStoredBaselineResult = { bot ->
                emotionAndTimeCoordinator.getStoredBaselineResult(bot)
            },
            buildInputHash = { aiName, personality, scenario, userCharName, userCharDesc, mode, universeName, keyCharactersJson ->
                emotionAndTimeCoordinator.buildInputHash(
                    aiName = aiName,
                    personality = personality,
                    scenario = scenario,
                    userCharName = userCharName,
                    userCharDesc = userCharDesc,
                    mode = mode,
                    universeName = universeName,
                    keyCharactersJson = keyCharactersJson
                )
            },
            buildUpdatedBotFromBaseline = { bot, result, newHash, userEditedFields ->
                emotionAndTimeCoordinator.buildUpdatedBotFromBaseline(bot, result, newHash, userEditedFields)
            },
            onClearBotRuntimeCaches = { botId, clearPersistedSummary ->
                chatTurnCoordinator.removeBotRuntimeState(botId, clearPersistedSummary)
                memoryVaultCoordinator.clearBotMemoryMaps(botId, clearHiddenTracker = true)
                emotionAndTimeCoordinator.clearBotEmotionMaps(botId, clearToneAndTriggers = true)
            },
            onClearTurnRollbackCaches = { botId ->
                memoryVaultCoordinator.clearBotMemoryMaps(botId, clearHiddenTracker = false)
                emotionAndTimeCoordinator.clearTurnRollbackEmotionMaps(botId)
            },
            onClearCloneCaches = { botId ->
                chatTurnCoordinator.removeBotRuntimeState(botId, clearPersistedSummary = false)
                memoryVaultCoordinator.clearBotMemoryMaps(botId, clearHiddenTracker = false)
                emotionAndTimeCoordinator.clearRewindEmotionMaps(botId)
            },
            invalidateMemoryCaches = { botId -> memoryVaultCoordinator.invalidateMemoryCaches(botId) },
            autoBackupToStorage = ::autoBackupToStorage
        )
    }

    private val chatTurnCoordinator: ChatTurnCoordinator by lazy {
        ChatTurnCoordinator(
            db = db,
            context = context,
            managers = managers,
            lorebookManager = lorebookManager,
            utilityAiCoordinator = utilityAiCoordinator,
            memoryVaultCoordinator = memoryVaultCoordinator,
            emotionAndTimeCoordinator = emotionAndTimeCoordinator,
            getBuildConfigKey = ::getBuildConfigKey,
            getOrCreateSettings = ::getOrCreateSettings,
            recordTokenUsage = ::recordTokenUsage,
            loadAssetText = ::loadAssetText,
            getStarredMessages = { botId -> botLifecycleManager.getStarredMessages(botId) }
        )
    }

    // ── Delegated Reactive Streams & Runtime Maps ────────────────────────────

    val providerFallbackLog: StateFlow<List<ProviderFallbackLogEntry>>
        get() = chatTurnCoordinator.providerFallbackLog

    val classificationCallFailureLog: CopyOnWriteArrayList<ClassificationCallFailure>
        get() = chatTurnCoordinator.classificationCallFailureLog

    val lastRetrievalStageMap: ConcurrentHashMap<String, String>
        get() = memoryVaultCoordinator.lastRetrievalStageMap

    internal val regenerateCountMap: ConcurrentHashMap<String, Int>
        get() = chatTurnCoordinator.regenerateCountMap

    internal val recentChannelAToolOpsMap: ConcurrentHashMap<String, List<String>>
        get() = memoryVaultCoordinator.recentChannelAToolOpsMap

    internal val pendingConsistencyNoteMap: ConcurrentHashMap<String, String>
        get() = memoryVaultCoordinator.pendingConsistencyNoteMap

    val allBots: Flow<List<BotEntity>> = botDao.getAllBots()
    val lastMessagePreviewByBotId: Flow<Map<String, String>> = messageDao.getLatestMessagePreviews()
        .map { rows ->
            rows.associate { row ->
                row.botId to com.example.ui.components.StoryOverlayTextSanitizer.sanitizePreview(
                    row.text,
                    maxLength = 180
                )
            }.filterValues { it.isNotBlank() }
        }
    val userSettingsFlow: Flow<UserSettingsEntity?> = settingsDao.getUserSettingsFlow()
        .map { it?.let(SecureApiKeyVault::decryptSettingsKeys) }

    val lastRagRouteMode: StateFlow<MemoryEngine.RagRouteMode>
        get() = memoryVaultCoordinator.lastRagRouteMode

    // ── Core Helpers ─────────────────────────────────────────────────────────

    private fun getBuildConfigKey(): String {
        return try {
            val key = BuildConfig.GEMINI_API_KEY.trim()
            if (key == "MY_GEMINI_API_KEY") "" else key
        } catch (_: Throwable) {
            ""
        }
    }

    private fun loadAssetText(fileName: String): String? {
        return try {
            context?.assets?.open(fileName)?.bufferedReader()?.use { it.readText() }
        } catch (_: Exception) {
            null
        }
    }

    private fun filterValidCharacterEmotions(
        list: List<CharacterEmotionEntity>,
        bot: BotEntity?,
        blacklistedLower: Set<String>
    ): List<CharacterEmotionEntity> {
        return list.filter { em ->
            val clean = cleanCharacterNameCandidate(em.characterName)
            clean.length >= 2 &&
                (bot == null || (!isMainOrUserCharacter(em.characterName, bot) && !isMainOrUserCharacter(clean, bot))) &&
                !blacklistedLower.contains(em.characterName.lowercase(trLocale)) &&
                !blacklistedLower.contains(clean.lowercase(trLocale))
        }
    }

    fun sanitizeUserInput(userText: String): String {
        if (userText.isBlank()) return userText
        val bounded = if (userText.length > MAX_USER_INPUT_CHARS) userText.take(MAX_USER_INPUT_CHARS) else userText
        return bounded
            .replace(Regex("""(?i)<think>.*?</think>""", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("""(?i)<reasoning>.*?</reasoning>""", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("""(?i)\[\[STATE.*?\]\]""", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("""(?i)\[\[.*?\]\]""", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("""(?i)\[ACTIVE_MEMORY_CALL:.*?\]""", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("""(?i)\[CHARACTER_EMOTION:.*?\]""", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("""(?i)\[CAST_MEMBER:.*?\]""", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("""(?i)\[SYSTEM:.*?\]""", RegexOption.DOT_MATCHES_ALL), "")
            .replace("SYSTEM:", "")
            .replace("affectionScore=", "")
            .replace("delta=", "")
            .trim()
    }

    fun getAffectionEventsFlow(botId: String) = affectionEventDao.getEventsForBot(botId)

    fun getCharacterEmotionsFlow(botId: String): Flow<List<CharacterEmotionEntity>> {
        return combine(
            emotionDao.getEmotionsForBotFlow(botId),
            botDao.getBotByIdFlow(botId)
        ) { list, bot ->
            val blacklisted = castMemberDao.getBlacklistedNamesForBot(botId)
                .map { it.lowercase(trLocale) }
                .toSet()
            filterValidCharacterEmotions(list, bot, blacklisted)
        }.flowOn(Dispatchers.IO)
    }

    suspend fun getCharacterEmotions(botId: String): List<CharacterEmotionEntity> = withContext(Dispatchers.IO) {
        val list = emotionDao.getEmotionsForBot(botId)
        val bot = botDao.getBotById(botId)
        val blacklisted = castMemberDao.getBlacklistedNamesForBot(botId)
            .map { it.lowercase(trLocale) }
            .toSet()
        filterValidCharacterEmotions(list, bot, blacklisted)
    }

    fun getBotFlow(id: String): Flow<BotEntity?> = botDao.getBotByIdFlow(id)
    fun getMessagesFlow(botId: String): Flow<List<MessageEntity>> = messageDao.getMessagesForBot(botId)
    suspend fun getBot(id: String): BotEntity? = botDao.getBotById(id)

    fun resolveOpeningText(bot: BotEntity): String = botLifecycleManager.resolveOpeningText(bot)

    // ── Custom Provider & Character Emotion Wrappers ─────────────────────────

    fun getCustomProvidersFlow() = db.customProviderDao().getAllProvidersFlow()

    suspend fun insertCustomProvider(entity: CustomProviderEntity): Long =
        db.customProviderDao().insertProvider(entity)

    suspend fun getCustomProviderById(id: Long): CustomProviderEntity? =
        db.customProviderDao().getProviderById(id)

    suspend fun updateCustomProvider(entity: CustomProviderEntity) =
        db.customProviderDao().updateProvider(entity)

    suspend fun deleteCustomProvider(id: Long) =
        db.customProviderDao().deleteProvider(id)

    suspend fun getEmotionForCharacter(botId: String, characterName: String): CharacterEmotionEntity? =
        db.characterEmotionDao().getEmotionForCharacter(botId, characterName)

    suspend fun insertOrUpdateCharacterEmotion(entity: CharacterEmotionEntity) =
        db.characterEmotionDao().insertOrUpdate(entity)

    // ── User Settings, Backup & Starter Seeding ──────────────────────────────

    suspend fun updateUserSettings(settings: UserSettingsEntity) {
        settingsDao.insertOrUpdate(SecureApiKeyVault.encryptSettingsKeys(settings))
        autoBackupToStorage()
    }

    fun autoBackupToStorage() {
        backupDebounceJob?.cancel()
        backupDebounceJob = repositoryScope.launch {
            delay(BACKUP_DEBOUNCE_MS)
            backupSnapshotManager.doActualBackup()
        }
    }

    suspend fun forceBackupNow() = withContext(Dispatchers.IO) {
        backupDebounceJob?.cancel()
        backupSnapshotManager.doActualBackup()
    }

    suspend fun autoRestoreFromStorage(): Boolean =
        backupSnapshotManager.autoRestoreFromStorage()

    suspend fun getMessageListForBot(botId: String): List<MessageEntity> =
        messageDao.getMessagesForBotList(botId)

    suspend fun initStarterBotsIfEmpty() = withContext(Dispatchers.IO) {
        var existingBots = botDao.getAllBotsList()
        if (existingBots.isEmpty()) {
            val restored = autoRestoreFromStorage()
            if (restored) {
                existingBots = botDao.getAllBotsList()
            }
        }
        val now = System.currentTimeMillis()

        if (existingBots.any { it.id == "starter_aiden_stories" }) {
            botDao.deleteBotById("starter_aiden_stories")
            messageDao.deleteMessagesForBot("starter_aiden_stories")
            existingBots = botDao.getAllBotsList()
        }

        val aylaOpening = "Selam Sencer! Nasılsın bakalım bugün? Kahvemi aldım, balkona geçtim de aklıma sen geldin. Günün nasıl geçti, anlat bakalım?"
        val aetheriaOpening = "Yağmur, Aetheria'nın neon tabelalarından süzülüp dar sokağın taşlarını mor ve mavi yansımalarla boyuyordu. Valeria, kapüşonunun altından sana doğru temkinli bir adım attı; yanında duran Kael'in eli kılıcının kabzasındaydı.\n\n\"Tam zamanında geldin Rider,\" dedi Valeria alçak ama otoriter bir sesle. \"Konsey muhafızları alt sektörü kapatmadan önce çipi görmem gerekiyor. Yanında mı?\""

        for (b in existingBots) {
            if (b.id == "starter_ayla" && b.openingMessage.contains("Emma")) {
                val fixed = b.copy(openingMessage = aylaOpening)
                botDao.insertOrUpdate(fixed)
                val msgs = messageDao.getMessagesForBotList(b.id)
                if (msgs.any { it.id.contains("_ref_msg_") || it.text.contains("Emma") }) {
                    messageDao.deleteMessagesForBot(b.id)
                    messageDao.insertMessage(
                        MessageEntity(
                            id = UUID.randomUUID().toString(),
                            botId = b.id,
                            role = "assistant",
                            text = aylaOpening,
                            timestamp = now
                        )
                    )
                }
            } else if (b.id == "starter_aetheria" && b.openingMessage.contains("Emma")) {
                val fixed = b.copy(openingMessage = aetheriaOpening)
                botDao.insertOrUpdate(fixed)
                val msgs = messageDao.getMessagesForBotList(b.id)
                if (msgs.any { it.id.contains("_ref_msg_") || it.text.contains("Emma") }) {
                    messageDao.deleteMessagesForBot(b.id)
                    messageDao.insertMessage(
                        MessageEntity(
                            id = UUID.randomUUID().toString(),
                            botId = b.id,
                            role = "assistant",
                            text = aetheriaOpening,
                            timestamp = now
                        )
                    )
                }
            } else {
                val msgs = messageDao.getMessagesForBotList(b.id)
                if (msgs.size == 3 && msgs.all { it.id.contains("_ref_msg_") }) {
                    messageDao.deleteMessagesForBot(b.id)
                    messageDao.insertMessage(
                        MessageEntity(
                            id = UUID.randomUUID().toString(),
                            botId = b.id,
                            role = "assistant",
                            text = resolveOpeningText(b),
                            timestamp = now
                        )
                    )
                }
            }
        }

        for (b in existingBots) {
            if (b.isPublic && !isBotPublishable(b)) {
                botDao.insertOrUpdate(b.copy(isPublic = false))
            }
        }

        if (existingBots.isEmpty()) {
            val aylaBaseline = EmotionState.calculateBaselineEmotionState(
                aiName = "Ayla",
                personality = "Sıcak, neşeli, empati yeteneği yüksek, konuşkan ve korumacı bir yakın arkadaş.",
                scenario = "Lise/üniversiteden beri en yakın dostun. Akşam saatlerinde kahveni yudumlarken sana mesaj atıyor.",
                userCharName = "Sencer",
                userCharDesc = "Ayla'nın en güvendiği yakın dostu."
            ).toJson()

            val starterBot1 = BotEntity(
                id = "starter_ayla",
                mode = "personal",
                aiName = "Ayla",
                aiPersonality = "Sıcak, neşeli, empati yeteneği yüksek, konuşkan ve korumacı bir yakın arkadaş. Zeki espriler yapmayı ve senin gününün nasıl geçtiğini dinlemeyi sever.",
                scenario = "Lise/üniversiteden beri en yakın dostun. Akşam saatlerinde kahveni yudumlarken sana mesaj atıyor.",
                universeName = "Kişisel Sohbet",
                keyCharactersJson = "[]",
                userCharName = "Sencer",
                userCharDesc = "Ayla'nın en güvendiği yakın dostu.",
                openingMessage = aylaOpening,
                writingStyle = "rp",
                intensity = "normal",
                customLength = "default",
                isNsfw = true,
                isPublic = false,
                isTemplate = true,
                emotionState = aylaBaseline,
                previousEmotionState = aylaBaseline,
                pinnedMemory = "Ayla her zaman içten ve samimidir. Sencer'e çok değer verir.",
                updatedAt = now
            )

            val aetheriaBaseline = EmotionState.calculateBaselineEmotionState(
                aiName = "Valeria",
                personality = "Gizemli, temkinli ve otoriter lonca lideri",
                scenario = "Neon ışıklarıyla aydınlatılmış Aetheria şehrinin yüksek kuleleri ve gölgeli alt sokaklarında tehlikeli bir lonca anlaşması yapılmak üzeredir.",
                userCharName = "Rider",
                userCharDesc = "Loncanın en yetenekli bilgi tüccarı."
            ).toJson()

            val aetheriaWorldAtmosphere = WorldAtmosphere(
                mood = "gergin ve kasvetli",
                intensity = 8,
                currentEvent = "Veri çipi teslimatı ve lonca muhafızlarının takibi",
                macroAtmosphere = "Siberpunk Aetheria'da şirket klanları ve yeraltı loncaları hakimdir. Şehirde gizli yürütülen her adım ölümcül yaptırımlara tabidir.",
                microAtmosphere = "Yağmurlu ve loş neon ışıklı dar bir sokak. Yağmurlukların yakası kaldırılmış, takip edilme riski yüksek."
            ).toJson()

            val starterBot2 = BotEntity(
                id = "starter_aetheria",
                mode = "universe",
                aiName = "Aetheria Yönetmeni",
                aiPersonality = "Atmosferik, gizemli ve sürükleyici bir fantezi-siberpunk dünyası anlatıcısı.",
                scenario = "Neon ışıklarıyla aydınlatılmış Aetheria şehrinin yüksek kuleleri ve gölgeli alt sokaklarında tehlikeli bir lonca anlaşması yapılmak üzeredir.",
                universeName = "Aetheria: Neon & Büyü",
                keyCharactersJson = """[{"id":"c1","name":"Valeria","desc":"Büyü teknolojisi uzmanı lonca lideri"},{"id":"c2","name":"Kael","desc":"Sessiz ve tehlikeli paralı asker"}]""",
                userCharName = "Rider",
                userCharDesc = "Loncanın en yetenekli bilgi tüccarı.",
                openingMessage = aetheriaOpening,
                writingStyle = "rp",
                intensity = "normal",
                customLength = "default",
                isNsfw = true,
                isPublic = false,
                isTemplate = true,
                emotionState = aetheriaBaseline,
                previousEmotionState = aetheriaBaseline,
                worldAtmosphere = aetheriaWorldAtmosphere,
                pinnedMemory = "Aetheria evreninde yüksek teknoloji ile kadim sihir iç içedir.",
                updatedAt = now - 1000
            )

            botDao.insertOrUpdate(starterBot1)
            botDao.insertOrUpdate(starterBot2)
            try {
                extractAndSaveRoutinesFromBotPersonality(starterBot1.id, starterBot1.aiPersonality, starterBot1.scenario)
                extractAndSaveRoutinesFromBotPersonality(starterBot2.id, starterBot2.aiPersonality, starterBot2.scenario)
            } catch (_: Exception) {}

            messageDao.insertMessage(
                MessageEntity(
                    id = UUID.randomUUID().toString(),
                    botId = starterBot1.id,
                    role = "assistant",
                    text = starterBot1.openingMessage,
                    timestamp = now
                )
            )
            messageDao.insertMessage(
                MessageEntity(
                    id = UUID.randomUUID().toString(),
                    botId = starterBot2.id,
                    role = "assistant",
                    text = starterBot2.openingMessage,
                    timestamp = now - 1000
                )
            )
            autoBackupToStorage()
        }
    }

    suspend fun getOrCreateSettings(): UserSettingsEntity {
        var settings = settingsDao.getUserSettings()
        if (settings == null) {
            settings = UserSettingsEntity(
                selectedModel = "gemini-2.0-flash",
                fallbackModel = "gemini-2.0-flash",
                geminiModel = "gemini-2.0-flash"
            )
            settingsDao.insertOrUpdate(settings)
        }
        return SecureApiKeyVault.decryptSettingsKeys(settings)
    }

    private suspend fun recordTokenUsage(botId: String? = null, promptTokens: Long, candidateTokens: Long) {
        val cleanPrompt = promptTokens.coerceAtLeast(0L)
        val cleanCand = candidateTokens.coerceAtLeast(0L)
        val totalTokens = cleanPrompt + cleanCand

        android.util.Log.d("StateBlockTokenLog", "BotId: $botId | PromptTokens: $cleanPrompt | CandidateTokens: $cleanCand | TotalResponseTokens: $totalTokens")

        val currentRaw = settingsDao.getUserSettings() ?: UserSettingsEntity(
            selectedModel = "gemini-2.0-flash",
            fallbackModel = "gemini-2.0-flash",
            geminiModel = "gemini-2.0-flash"
        )
        val updated = currentRaw.copy(
            totalPromptTokens = (currentRaw.totalPromptTokens + cleanPrompt).coerceAtLeast(0L),
            totalCandidateTokens = (currentRaw.totalCandidateTokens + cleanCand).coerceAtLeast(0L)
        )
        settingsDao.insertOrUpdate(updated)

        if (!botId.isNullOrBlank()) {
            val bot = botDao.getBotById(botId)
            if (bot != null) {
                val updatedBot = bot.copy(
                    totalPromptTokens = (bot.totalPromptTokens + cleanPrompt).coerceAtLeast(0L),
                    totalCandidateTokens = (bot.totalCandidateTokens + cleanCand).coerceAtLeast(0L)
                )
                botDao.insertOrUpdate(updatedBot)
            }
        }
    }

    fun parseKeyCharacters(json: String): List<KeyCharacter> {
        return try {
            if (json.isBlank()) emptyList() else keyCharListAdapter.fromJson(json) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun serializeKeyCharacters(chars: List<KeyCharacter>): String {
        return try {
            keyCharListAdapter.toJson(chars)
        } catch (_: Exception) {
            "[]"
        }
    }

    // ── Phase 2 Delegations: BotLifecycleAndRollbackManager ──────────────────

    suspend fun saveBot(bot: BotEntity) = botLifecycleManager.saveBot(bot)

    suspend fun createBotAtomic(
        bot: BotEntity,
        baselineTriggers: List<SensitiveTriggerEntity> = emptyList(),
        createOpeningMessage: Boolean = true
    ): BotEntity = botLifecycleManager.createBotAtomic(bot, baselineTriggers, createOpeningMessage)

    fun prepareBotFromTemplate(
        preset: BotEntity,
        targetId: String? = null
    ): Pair<BotEntity, List<SensitiveTriggerEntity>> =
        botLifecycleManager.prepareBotFromTemplate(preset, targetId)

    suspend fun createBotFromTemplateAtomic(
        preset: BotEntity,
        targetId: String? = null
    ): BotEntity = botLifecycleManager.createBotFromTemplateAtomic(preset, targetId)

    suspend fun getUnifiedCastMembers(botId: String): List<CastMemberEntity> =
        botLifecycleManager.getUnifiedCastMembers(botId)

    suspend fun cloneBot(sourceBotId: String): BotEntity? =
        botLifecycleManager.cloneBot(sourceBotId)

    fun getAllLorebooksFlow() = botLifecycleManager.getAllLorebooksFlow()
    fun getEntriesForLorebookFlow(lorebookId: String) = botLifecycleManager.getEntriesForLorebookFlow(lorebookId)
    fun getLinkedLorebookIdsFlow(botId: String) = botLifecycleManager.getLinkedLorebookIdsFlow(botId)
    suspend fun getEntriesForLorebook(lorebookId: String) = botLifecycleManager.getEntriesForLorebook(lorebookId)
    suspend fun upsertLorebook(lorebook: LorebookEntity) = botLifecycleManager.upsertLorebook(lorebook)
    suspend fun deleteLorebook(lorebookId: String) = botLifecycleManager.deleteLorebook(lorebookId)
    suspend fun upsertLorebookEntry(entry: LorebookEntryEntity) = botLifecycleManager.upsertLorebookEntry(entry)
    suspend fun deleteLorebookEntry(entryId: String) = botLifecycleManager.deleteLorebookEntry(entryId)
    suspend fun setLorebookLinkedToBot(botId: String, lorebookId: String, linked: Boolean) =
        botLifecycleManager.setLorebookLinkedToBot(botId, lorebookId, linked)
    suspend fun exportLorebookToJson(lorebookId: String): String? =
        botLifecycleManager.exportLorebookToJson(lorebookId)
    suspend fun importLorebookFromJson(rawJson: String, linkToBotId: String? = null): LorebookEntity =
        botLifecycleManager.importLorebookFromJson(rawJson, linkToBotId)
    suspend fun installNevermoreStarterLorebook(linkToBotId: String? = null): LorebookEntity =
        botLifecycleManager.installNevermoreStarterLorebook(linkToBotId)

    suspend fun backfillAidenPresetCharactersIfEmpty(botId: String): Boolean =
        botLifecycleManager.backfillAidenPresetCharactersIfEmpty(botId)

    suspend fun deleteBot(id: String) = botLifecycleManager.deleteBot(id)
    suspend fun resetBotMemoryAndEmotion(botId: String) = botLifecycleManager.resetBotMemoryAndEmotion(botId)
    suspend fun saveMessage(msg: MessageEntity) = botLifecycleManager.saveMessage(msg)
    suspend fun deleteEmptyMessages() = botLifecycleManager.deleteEmptyMessages()
    suspend fun deleteMessage(id: String) = botLifecycleManager.deleteMessage(id)
    suspend fun searchMessages(botId: String, query: String): List<MessageEntity> =
        botLifecycleManager.searchMessages(botId, query)
    suspend fun toggleMessageStar(msgId: String) = botLifecycleManager.toggleMessageStar(msgId)
    suspend fun setMessageReaction(msgId: String, reaction: String) =
        botLifecycleManager.setMessageReaction(msgId, reaction)
    suspend fun getStarredMessages(botId: String): List<MessageEntity> =
        botLifecycleManager.getStarredMessages(botId)
    suspend fun resetMessagesForBot(botId: String) = botLifecycleManager.resetMessagesForBot(botId)

    suspend fun captureTurnPreSnapshot(
        botId: String,
        messageId: String,
        userMessageId: String = ""
    ) = botLifecycleManager.captureTurnPreSnapshot(botId, messageId, userMessageId)

    suspend fun finalizeTurnRollbackSnapshot(
        botId: String,
        messageId: String
    ) = botLifecycleManager.finalizeTurnRollbackSnapshot(botId, messageId)

    suspend fun rollbackMessageTurnData(
        botId: String,
        targetMessageId: String,
        deleteTargetMessage: Boolean = false,
        preservePreTurnSnapshot: Boolean = false
    ): Boolean = botLifecycleManager.rollbackMessageTurnData(
        botId = botId,
        targetMessageId = targetMessageId,
        deleteTargetMessage = deleteTargetMessage,
        preservePreTurnSnapshot = preservePreTurnSnapshot
    )

    internal suspend fun captureCurrentCastSnapshotJson(botId: String): String =
        botLifecycleManager.captureCurrentCastSnapshotJson(botId)

    internal suspend fun restoreCastSnapshotJson(botId: String, castSnapshotJson: String) =
        botLifecycleManager.restoreCastSnapshotJson(botId, castSnapshotJson)

    suspend fun getMessageVersions(messageId: String): List<MessageVersionEntity> =
        botLifecycleManager.getMessageVersions(messageId)

    suspend fun getMessageVersion(messageId: String, versionIndex: Int): MessageVersionEntity? =
        botLifecycleManager.getMessageVersion(messageId, versionIndex)

    suspend fun ensureInitialMessageVersion(
        botId: String,
        message: MessageEntity
    ): MessageVersionEntity? = botLifecycleManager.ensureInitialMessageVersion(botId, message)

    suspend fun appendAndActivateMessageVersion(
        botId: String,
        messageId: String,
        newText: String,
        newProvider: String,
        maxVersions: Int = 10
    ): MessageEntity? = botLifecycleManager.appendAndActivateMessageVersion(
        botId = botId,
        messageId = messageId,
        newText = newText,
        newProvider = newProvider,
        maxVersions = maxVersions
    )

    suspend fun switchLatestAssistantVersionAtomic(
        botId: String,
        messageId: String,
        targetVersionIndex: Int
    ): MessageVersionEntity? = botLifecycleManager.switchLatestAssistantVersionAtomic(
        botId = botId,
        messageId = messageId,
        targetVersionIndex = targetVersionIndex
    )

    suspend fun updateMessageSceneImage(
        messageId: String,
        sceneImagePath: String,
        sceneImagePrompt: String
    ) = botLifecycleManager.updateMessageSceneImage(messageId, sceneImagePath, sceneImagePrompt)

    suspend fun updateBotGuestIds(botId: String, guestIdsJson: String) =
        botLifecycleManager.updateBotGuestIds(botId, guestIdsJson)

    suspend fun resetDynamicDifficulty(botId: String) =
        botLifecycleManager.resetDynamicDifficulty(botId)

    suspend fun getBranchFamily(botId: String): List<BotEntity> =
        botLifecycleManager.getBranchFamily(botId)

    suspend fun getMessageCountsForBots(botIds: List<String>): Map<String, Int> =
        botLifecycleManager.getMessageCountsForBots(botIds)

    suspend fun renameBranch(botId: String, newLabel: String): Boolean =
        botLifecycleManager.renameBranch(botId, newLabel)

    suspend fun forkConversationAtMessage(
        sourceBotId: String,
        targetMessageId: String,
        customBranchLabel: String = "",
        overrideTargetAssistantVersionIndex: Int? = null
    ): BotEntity? = botLifecycleManager.forkConversationAtMessage(
        sourceBotId = sourceBotId,
        targetMessageId = targetMessageId,
        customBranchLabel = customBranchLabel,
        overrideTargetAssistantVersionIndex = overrideTargetAssistantVersionIndex
    )

    suspend fun rewindToMessage(botId: String, targetMessageId: String): Boolean =
        botLifecycleManager.rewindToMessage(botId, targetMessageId)

    // ── Phase 3 Delegations: MemoryVaultCoordinator ──────────────────────────

    fun getLastRagRouteModeForBot(botId: String): MemoryEngine.RagRouteMode =
        memoryVaultCoordinator.getLastRagRouteModeForBot(botId)

    fun invalidateMemoryCaches(botId: String) =
        memoryVaultCoordinator.invalidateMemoryCaches(botId)

    fun invalidateMemoryCache(botId: String) =
        memoryVaultCoordinator.invalidateMemoryCaches(botId)

    suspend fun getArchivedMemories(botId: String): List<ArchivedMemoryEntity> =
        memoryVaultCoordinator.getArchivedMemories(botId)

    suspend fun toggleMemoryFactLock(fact: MemoryFactEntity) =
        memoryVaultCoordinator.toggleMemoryFactLock(fact)

    suspend fun reapExpiredMemories(
        botId: String,
        currentStoryDay: Long,
        currentMessageCount: Int = 0
    ): Int = memoryVaultCoordinator.reapExpiredMemories(botId, currentStoryDay, currentMessageCount)

    suspend fun compactColdArchiveDuplicates(botId: String): Int =
        memoryVaultCoordinator.compactColdArchiveDuplicates(botId)

    suspend fun reinforceRecalledFacts(
        botId: String,
        recalledFacts: List<MemoryFactEntity>,
        currentStoryDay: Long,
        promoteThreshold: Int = 2
    ): Int = memoryVaultCoordinator.reinforceRecalledFacts(botId, recalledFacts, currentStoryDay, promoteThreshold)

    suspend fun saveHiddenRagFragment(
        botId: String,
        content: String,
        category: String = "RAG_CONTEXT",
        rawUserText: String = ""
    ): Boolean = memoryVaultCoordinator.saveHiddenRagFragment(botId, content, category, rawUserText)

    suspend fun trackHiddenFragmentRecallsAndPromoteIfNeeded(
        botId: String,
        recalledFragments: List<MemoryFragmentEntity>,
        currentStoryDay: Long,
        currentMessageCount: Int = 0,
        promoteThreshold: Int = 3
    ): Int = memoryVaultCoordinator.trackHiddenFragmentRecallsAndPromoteIfNeeded(
        botId = botId,
        recalledFragments = recalledFragments,
        currentStoryDay = currentStoryDay,
        currentMessageCount = currentMessageCount,
        promoteThreshold = promoteThreshold
    )

    suspend fun getHiddenRagFragments(botId: String): List<MemoryFragmentEntity> =
        memoryVaultCoordinator.getHiddenRagFragments(botId)

    suspend fun getColdArchivedFacts(botId: String): List<MemoryFactEntity> =
        memoryVaultCoordinator.getColdArchivedFacts(botId)

    suspend fun promoteHiddenRagFragmentToVault(
        botId: String,
        fragment: MemoryFragmentEntity,
        tier: MemoryTier = MemoryTier.CORE,
        importance: Int = 8,
        storyDay: Long? = null,
        currentMessageCount: Int = 0
    ): Boolean = memoryVaultCoordinator.promoteHiddenRagFragmentToVault(
        botId = botId,
        fragment = fragment,
        tier = tier,
        importance = importance,
        storyDay = storyDay,
        currentMessageCount = currentMessageCount
    )

    suspend fun deleteHiddenRagFragment(botId: String, fragmentId: Long) =
        memoryVaultCoordinator.deleteHiddenRagFragment(botId, fragmentId)

    suspend fun deleteArchivedMemoryRecord(botId: String, archiveId: Long) =
        memoryVaultCoordinator.deleteArchivedMemoryRecord(botId, archiveId)

    suspend fun getHiddenRagFragmentCount(botId: String): Int =
        memoryVaultCoordinator.getHiddenRagFragmentCount(botId)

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
    ): Boolean = memoryVaultCoordinator.upsertNeuralVaultFact(
        botId = botId,
        subject = subject,
        key = key,
        value = value,
        confidence = confidence,
        isBotSaved = isBotSaved,
        apiKey = apiKey,
        explicitUserOverride = explicitUserOverride,
        tier = tier,
        ttlDays = ttlDays,
        importance = importance,
        storyDay = storyDay,
        currentMessageCount = currentMessageCount,
        rawUserText = rawUserText
    )

    suspend fun aiUpdateNeuralVaultFact(
        botId: String,
        rawTarget: String,
        newValue: String,
        reason: String = "",
        explicitUserOverride: Boolean = false
    ): Boolean = memoryVaultCoordinator.aiUpdateNeuralVaultFact(
        botId = botId,
        rawTarget = rawTarget,
        newValue = newValue,
        reason = reason,
        explicitUserOverride = explicitUserOverride
    )

    suspend fun aiDeleteNeuralVaultFact(
        botId: String,
        rawTarget: String,
        reason: String = "",
        explicitUserOverride: Boolean = false
    ): Boolean = memoryVaultCoordinator.aiDeleteNeuralVaultFact(
        botId = botId,
        rawTarget = rawTarget,
        reason = reason,
        explicitUserOverride = explicitUserOverride
    )

    suspend fun restoreArchivedMemory(
        botId: String,
        archive: ArchivedMemoryEntity
    ): Boolean = memoryVaultCoordinator.restoreArchivedMemory(botId, archive)

    suspend fun processSaveMemory(
        botId: String,
        content: String,
        category: String = "fact",
        importance: Int = 7,
        subject: String = "",
        key: String = "",
        tier: String = "",
        ttlDays: Int = 0
    ): Boolean = memoryVaultCoordinator.processSaveMemory(
        botId = botId,
        content = content,
        category = category,
        importance = importance,
        subject = subject,
        key = key,
        tier = tier,
        ttlDays = ttlDays
    )

    suspend fun executeActiveMemoryToolCalls(
        botId: String,
        responseText: String,
        toolCalls: List<ParsedMemoryToolCall>,
        explicitUserOverride: Boolean = false
    ): MemoryCommitSummary = memoryVaultCoordinator.executeActiveMemoryToolCalls(
        botId = botId,
        responseText = responseText,
        toolCalls = toolCalls,
        explicitUserOverride = explicitUserOverride
    )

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
    ): Boolean = memoryVaultCoordinator.commitLivingMemory(
        botId = botId,
        povCharacter = povCharacter,
        title = title,
        emotionTag = emotionTag,
        salience = salience,
        narrative = narrative,
        innerThought = innerThought,
        rawChatTexts = rawChatTexts,
        storyDayIndex = storyDayIndex,
        storyCalendarDateStr = storyCalendarDateStr,
        isBotSaved = isBotSaved,
        currentMessageCount = currentMessageCount,
        bypassCooldown = bypassCooldown
    )

    suspend fun extractAndCommitTurnMemories(
        bot: BotEntity,
        recentMessages: List<MessageEntity>,
        latestUserMsg: String,
        latestAiReply: String,
        sourceMessageId: String? = null,
        shouldCommit: () -> Boolean = { true }
    ): MemoryCommitSummary = memoryVaultCoordinator.extractAndCommitTurnMemories(
        bot = bot,
        recentMessages = recentMessages,
        latestUserMsg = latestUserMsg,
        latestAiReply = latestAiReply,
        sourceMessageId = sourceMessageId,
        shouldCommit = shouldCommit
    )

    fun enqueueCoalescedPostTurnMemoryWork(
        bot: BotEntity,
        recentMessages: List<MessageEntity>,
        latestUserMsg: String,
        latestAiReply: String,
        scope: CoroutineScope,
        sourceMessageId: String? = null,
        onCompleted: suspend (MemoryCommitSummary) -> Unit = {}
    ): Job? = memoryVaultCoordinator.enqueueCoalescedPostTurnMemoryWork(
        bot = bot,
        recentMessages = recentMessages,
        latestUserMsg = latestUserMsg,
        latestAiReply = latestAiReply,
        scope = scope,
        sourceMessageId = sourceMessageId,
        onCompleted = onCompleted
    )

    suspend fun consolidateAndCleanBotMemories(botId: String): MemoryConsolidationReport =
        memoryVaultCoordinator.consolidateAndCleanBotMemories(botId)

    suspend fun extractAndSaveRealtimeMemories(
        botId: String,
        userQuery: String,
        aiReplyText: String
    ): Int = memoryVaultCoordinator.extractAndSaveRealtimeMemories(botId, userQuery, aiReplyText)

    suspend fun getRelevantMemoryTwoStage(
        botId: String,
        queryText: String
    ): TwoStageRetrievalResult = memoryVaultCoordinator.getRelevantMemoryTwoStage(botId, queryText)

    suspend fun checkAndGenerateCheckpoint(
        botId: String,
        currentMessageCount: Int,
        intervalMessages: Int = 50
    ): MemoryCheckpointEntity? =
        memoryVaultCoordinator.checkAndGenerateCheckpoint(botId, currentMessageCount, intervalMessages)

    suspend fun compressOldCheckpointsIntoSagaIfNeeded(
        botId: String,
        batchSize: Int = 5
    ): MemoryCheckpointEntity? =
        memoryVaultCoordinator.compressOldCheckpointsIntoSagaIfNeeded(botId, batchSize)

    suspend fun getCheckpointAccessWindow(
        botId: String,
        queryText: String,
        recentLimit: Int = 2
    ): CheckpointAccessWindow =
        memoryVaultCoordinator.getCheckpointAccessWindow(botId, queryText, recentLimit)

    suspend fun runMemoryRagRetrievalSimulation(botId: String): String =
        memoryVaultCoordinator.runMemoryRagRetrievalSimulation(botId)

    fun getActiveFactsFlow(botId: String) = memoryFactDao.getActiveFactsFlow(botId)
    fun getActiveEventsFlow(botId: String) = memoryEventDao.getActiveEventsFlow(botId)

    suspend fun getRecentEmotionHistory(botId: String, limit: Int = 30): List<EmotionHistoryEntity> =
        emotionHistoryDao.getRecentHistoryForBot(botId, limit)

    suspend fun getRecentCharacterEmotionHistory(botId: String, characterName: String, limit: Int = 20): List<EmotionHistoryEntity> =
        emotionHistoryDao.getRecentHistoryForCharacter(botId, characterName, limit)

    suspend fun logEmptyResponse(
        botId: String,
        provider: String,
        model: String,
        finishReason: String,
        rawLength: Int,
        errorMessage: String
    ) {
        try {
            db.emptyResponseLogDao().insertLog(
                EmptyResponseLogEntity(
                    botId = botId,
                    provider = provider,
                    model = model,
                    finishReason = finishReason,
                    rawLength = rawLength,
                    errorMessage = errorMessage,
                    timestamp = System.currentTimeMillis()
                )
            )
        } catch (e: Exception) {
            android.util.Log.e("EmochiRepository", "EmptyResponseLog kaydedilemedi: ${e.message}")
        }
    }

    suspend fun getContentFilterCountForBot(botId: String): Int = withContext(Dispatchers.IO) {
        db.emptyResponseLogDao().getContentFilterCountForBot(botId)
    }

    // ── Phase 4 Delegations: EmotionAndTimeCoordinator ───────────────────────

    fun getMilestonesFlow(botId: String): Flow<List<MilestoneEntity>> =
        emotionAndTimeCoordinator.getMilestonesFlow(botId)

    suspend fun getMilestonesForBot(botId: String): List<MilestoneEntity> =
        emotionAndTimeCoordinator.getMilestonesForBot(botId)

    suspend fun getRecentMilestonesForBot(botId: String, limit: Int = 3): List<MilestoneEntity> =
        emotionAndTimeCoordinator.getRecentMilestonesForBot(botId, limit)

    suspend fun checkAndSaveMilestone(
        botId: String,
        affection: Int,
        trust: Int,
        reachedAt: Long = System.currentTimeMillis(),
        previousAffection: Int? = null,
        previousTrust: Int? = null,
        messageCount: Int? = null,
        suppressBaselineSpam: Boolean = false
    ): MilestoneEntity? = emotionAndTimeCoordinator.checkAndSaveMilestone(
        botId = botId,
        affection = affection,
        trust = trust,
        reachedAt = reachedAt,
        previousAffection = previousAffection,
        previousTrust = previousTrust,
        messageCount = messageCount,
        suppressBaselineSpam = suppressBaselineSpam
    )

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
    ): MilestoneEntity? = emotionAndTimeCoordinator.recordNarrativeMilestone(
        botId = botId,
        rawKey = rawKey,
        rawTitle = rawTitle,
        rawDescription = rawDescription,
        affection = affection,
        trust = trust,
        reachedAt = reachedAt,
        currentMessageCount = currentMessageCount,
        enforceAntiSpam = enforceAntiSpam
    )

    fun normalizeCharacterName(rawName: String, definedCharacters: List<KeyCharacter> = emptyList()): String =
        emotionAndTimeCoordinator.normalizeCharacterName(rawName, definedCharacters)

    suspend fun mergeDuplicateCharacterEmotions(botId: String) =
        emotionAndTimeCoordinator.mergeDuplicateCharacterEmotions(botId)

    fun extractStateJson(rawResponse: String): JSONObject? =
        emotionAndTimeCoordinator.extractStateJson(rawResponse)

    fun calculateAffectionDifficultyMultiplier(aiName: String, personality: String, scenario: String): Double =
        emotionAndTimeCoordinator.calculateAffectionDifficultyMultiplier(aiName, personality, scenario)

    suspend fun advanceStoryTime(
        botId: String,
        deltaDays: Int,
        newSceneTime: String? = null,
        currentEmotionOverride: EmotionState? = null
    ): StoryTimeAdvanceResult? = emotionAndTimeCoordinator.advanceStoryTime(
        botId = botId,
        deltaDays = deltaDays,
        newSceneTime = newSceneTime,
        currentEmotionOverride = currentEmotionOverride
    )

    suspend fun recalibrateTimelineFromAllMessages(
        botId: String
    ): TimelineRecalibrationResult? {
        val result = emotionAndTimeCoordinator.recalibrateTimelineFromAllMessages(botId)
        if (result != null) {
            managers.memoryRetrievalManager.invalidateBotCache(botId)
            autoBackupToStorage()
        }
        return result
    }

    suspend fun parseAndApplyEmotionUpdates(
        botId: String,
        rawResponse: String,
        userAlreadyJumped: Boolean = false
    ): String = emotionAndTimeCoordinator.parseAndApplyEmotionUpdates(botId, rawResponse, userAlreadyJumped)

    fun calculateEmotionalRegulation(rawDelta: Int, capacity: Int): EmotionalRegulationOutput =
        emotionAndTimeCoordinator.calculateEmotionalRegulation(rawDelta, capacity)

    internal fun buildInputHash(
        aiName: String,
        personality: String,
        scenario: String,
        userCharName: String,
        userCharDesc: String,
        mode: String = "personal",
        universeName: String = "",
        keyCharactersJson: String = "[]"
    ): String = emotionAndTimeCoordinator.buildInputHash(
        aiName = aiName,
        personality = personality,
        scenario = scenario,
        userCharName = userCharName,
        userCharDesc = userCharDesc,
        mode = mode,
        universeName = universeName,
        keyCharactersJson = keyCharactersJson
    )

    fun getStoredBaselineResult(bot: BotEntity): BaselineEmotionEngine.BaselineAnalysisResult =
        emotionAndTimeCoordinator.getStoredBaselineResult(bot)

    suspend fun runBaselineAnalysis(
        bot: BotEntity,
        forceReanalyze: Boolean = false,
        userEditedFields: Set<String> = emptySet()
    ): Pair<BotEntity, BaselineEmotionEngine.BaselineAnalysisResult> =
        emotionAndTimeCoordinator.runBaselineAnalysis(bot, forceReanalyze, userEditedFields)

    suspend fun persistBaselineTriggers(
        botId: String,
        triggers: List<SensitiveTriggerEntity>
    ) = emotionAndTimeCoordinator.persistBaselineTriggers(botId, triggers)

    suspend fun saveSensitiveTriggers(botId: String, triggers: List<SensitiveTriggerEntity>) =
        emotionAndTimeCoordinator.saveSensitiveTriggers(botId, triggers)

    suspend fun syncWizardCastMembers(bot: BotEntity) =
        emotionAndTimeCoordinator.syncWizardCastMembers(bot)

    suspend fun evaluateSensitiveTriggers(
        botId: String,
        userMessageText: String
    ): Double = emotionAndTimeCoordinator.evaluateSensitiveTriggers(botId, userMessageText)

    suspend fun evaluateSensitiveTriggersLive(
        bot: BotEntity,
        userMessageText: String,
        currentMessageIndex: Int,
        isOocMeta: Boolean = false,
        createReappraisal: Boolean = true
    ): SensitiveTriggerEvaluation = emotionAndTimeCoordinator.evaluateSensitiveTriggersLive(
        bot = bot,
        userMessageText = userMessageText,
        currentMessageIndex = currentMessageIndex,
        isOocMeta = isOocMeta,
        createReappraisal = createReappraisal
    )

    suspend fun recordPendingReappraisalIfEligible(
        botId: String,
        eventDescription: String,
        emotionStateJson: String,
        currentMessageIndex: Int,
        rawDelta: Int,
        storyDayCounter: Long? = null,
        forceFromTrigger: Boolean = false
    ) = emotionAndTimeCoordinator.recordPendingReappraisalIfEligible(
        botId = botId,
        eventDescription = eventDescription,
        emotionStateJson = emotionStateJson,
        currentMessageIndex = currentMessageIndex,
        rawDelta = rawDelta,
        storyDayCounter = storyDayCounter,
        forceFromTrigger = forceFromTrigger
    )

    suspend fun expireStaleReappraisals(
        botId: String,
        currentStoryDay: Long,
        regulationCapacity: Int = 50,
        elapsedJumpDays: Int = 0
    ): Int = emotionAndTimeCoordinator.expireStaleReappraisals(
        botId = botId,
        currentStoryDay = currentStoryDay,
        regulationCapacity = regulationCapacity,
        elapsedJumpDays = elapsedJumpDays
    )

    suspend fun getSensitiveTriggersForBot(botId: String): List<SensitiveTriggerEntity> =
        emotionAndTimeCoordinator.getSensitiveTriggersForBot(botId)

    suspend fun addSensitiveTrigger(
        botId: String,
        topic: String,
        sourceDescription: String = "",
        intensityMultiplier: Double = 2.0
    ): SensitiveTriggerEntity? = emotionAndTimeCoordinator.addSensitiveTrigger(
        botId = botId,
        topic = topic,
        sourceDescription = sourceDescription,
        intensityMultiplier = intensityMultiplier
    )

    suspend fun deleteSensitiveTrigger(botId: String, triggerId: Long) =
        emotionAndTimeCoordinator.deleteSensitiveTrigger(botId, triggerId)

    suspend fun getActivePendingReappraisalsForBot(botId: String): List<PendingReappraisalEntity> =
        emotionAndTimeCoordinator.getActivePendingReappraisalsForBot(botId)

    // ── CastMemberManager Delegations ────────────────────────────────────────

    fun cleanCharacterNameCandidate(raw: String): String =
        managers.castMemberManager.cleanCharacterNameCandidate(raw)

    fun isMainOrUserCharacter(candidateRaw: String, bot: BotEntity): Boolean =
        managers.castMemberManager.isMainOrUserCharacter(candidateRaw, bot)

    suspend fun ensureKeyCharacterMirroredAsCastMember(botId: String, keyChar: KeyCharacter) =
        managers.castMemberManager.ensureKeyCharacterMirroredAsCastMember(botId, keyChar)

    suspend fun ensureSideCharacterRegistered(
        botId: String,
        charName: String,
        role: String = "Yan Karakter",
        initialMood: String = "nötr",
        affectionDelta: Int = 0,
        cueSentence: String = "",
        bot: BotEntity? = null,
        confidence: Int? = null,
        pendingConfirmation: Boolean? = null
    ) = managers.castMemberManager.ensureSideCharacterRegistered(
        botId = botId,
        rawCharacterName = charName,
        role = role,
        initialMood = initialMood,
        affectionDelta = affectionDelta,
        cueSentence = cueSentence,
        bot = bot,
        confidence = confidence,
        pendingConfirmation = pendingConfirmation
    )

    suspend fun getBlacklistedCharacterNames(botId: String): Set<String> =
        managers.castMemberManager.getBlacklistedCharacterNames(botId)

    suspend fun detectAndRegisterCastMembers(
        botId: String,
        aiReplyText: String,
        userQuery: String = ""
    ) = managers.castMemberManager.detectAndRegisterCastMembers(
        botId = botId,
        aiReplyText = aiReplyText,
        userQuery = userQuery
    )

    suspend fun reEvaluateCastMemberRolesIfNeeded(
        botId: String,
        currentMessageCount: Int,
        sceneContext: String = ""
    ) = managers.castMemberManager.reEvaluateCastMemberRolesIfNeeded(
        botId = botId,
        currentMessageCount = currentMessageCount,
        sceneContext = sceneContext
    )

    suspend fun getCastMembersForBot(botId: String): List<CastMemberEntity> =
        managers.castMemberManager.getCastMembersForBot(botId)

    suspend fun getFirstPendingCastMember(botId: String): CastMemberEntity? =
        managers.castMemberManager.getFirstPendingCastMember(botId)

    suspend fun confirmPendingCastMember(botId: String, castMemberId: Long) =
        managers.castMemberManager.confirmPendingCastMember(botId, castMemberId)

    suspend fun dismissPendingCastMember(botId: String, castMemberId: Long) =
        managers.castMemberManager.dismissPendingCastMember(botId, castMemberId)

    suspend fun blacklistCastMember(botId: String, castMemberId: Long) =
        managers.castMemberManager.blacklistCastMember(botId, castMemberId)

    suspend fun deleteAutoAddedCastMemberById(botId: String, castMemberId: Long) =
        managers.castMemberManager.deleteAutoAddedCastMemberById(botId, castMemberId)

    suspend fun deleteCharacterAndBlacklist(botId: String, characterName: String) =
        managers.castMemberManager.deleteCharacterAndBlacklist(botId, characterName)

    suspend fun updateCastMembersAgeForBot(botId: String, currentStoryCalendarDateStr: String) =
        managers.castMemberManager.updateCastMembersAgeForBot(botId, currentStoryCalendarDateStr)

    suspend fun recalibrateCastFromAllMessages(
        botId: String
    ): CastRecalibrationResult? {
        val allMessages = messageDao.getMessagesForBotList(botId)
        val settings = getOrCreateSettings()
        val result = managers.castMemberManager.recalibrateCastFromAllMessages(
            botId = botId,
            allMessages = allMessages,
            utilityCaller = { sysPrompt, userPrompt, maxTokens, timeoutMs ->
                callUtilityLlm(
                    settings = settings,
                    systemPrompt = sysPrompt,
                    userMessage = userPrompt,
                    botId = botId,
                    maxTokens = maxTokens,
                    timeoutMs = timeoutMs
                )
            }
        )
        if (result != null) {
            managers.memoryRetrievalManager.invalidateBotCache(botId)
            autoBackupToStorage()
        }
        return result
    }

    // ── WorldStateManager Delegations ────────────────────────────────────────

    suspend fun getEntityRelationsForBot(botId: String): List<EntityRelationEntity> =
        managers.worldStateManager.getEntityRelationsForBot(botId)

    suspend fun upsertEntityRelation(
        botId: String,
        sourceName: String,
        relationType: String,
        targetName: String,
        currentMessageIndex: Int = 0,
        confidence: String = "certain"
    ): EntityRelationEntity? = managers.worldStateManager.upsertEntityRelation(
        botId = botId,
        sourceName = sourceName,
        relationType = relationType,
        targetName = targetName,
        currentMessageIndex = currentMessageIndex,
        confidence = confidence
    )

    suspend fun deleteEntityRelation(relationId: Long) =
        managers.worldStateManager.deleteEntityRelation(relationId)

    suspend fun extractAndSaveRoutinesFromBotPersonality(
        botId: String,
        personality: String,
        scenario: String
    ): List<RoutineEntity> = managers.worldStateManager.extractAndSaveRoutinesFromBotPersonality(
        botId = botId,
        personality = personality,
        scenario = scenario
    )

    fun getDayOfWeekTurkish(dateStr: String): String =
        managers.worldStateManager.getDayOfWeekTurkish(dateStr)

    fun resolveStoryDayName(currentStoryDate: String, storyDayCounter: Long = 1L): String =
        managers.worldStateManager.resolveStoryDayName(currentStoryDate, storyDayCounter)

    fun buildStoryDayKey(currentStoryDate: String, storyDayCounter: Long = 1L): String =
        managers.worldStateManager.buildStoryDayKey(currentStoryDate, storyDayCounter)

    suspend fun getActiveRoutineReminder(
        botId: String,
        currentStoryDate: String,
        storyDayCounter: Long = 1L,
        sceneTimeOfDay: String = ""
    ): RoutineEntity? = managers.worldStateManager.getActiveRoutineReminder(
        botId = botId,
        currentStoryDate = currentStoryDate,
        storyDayCounter = storyDayCounter,
        sceneTimeOfDay = sceneTimeOfDay
    )

    suspend fun markRoutineMentioned(routineId: Long, storyDate: String, botId: String) =
        managers.worldStateManager.markRoutineMentioned(routineId, storyDate, botId)

    suspend fun extractAndSaveEntityRelations(
        botId: String,
        text: String,
        currentMessageIndex: Int = 0,
        defaultConfidence: String = "certain"
    ): List<EntityRelationEntity> = managers.worldStateManager.extractAndSaveEntityRelations(
        botId = botId,
        text = text,
        currentMessageIndex = currentMessageIndex,
        defaultConfidence = defaultConfidence
    )

    suspend fun traverseRelationGraph(
        botId: String,
        startEntity: String,
        relationSteps: List<String>
    ): GraphTraversalResult? =
        managers.worldStateManager.traverseRelationGraph(botId, startEntity, relationSteps)

    suspend fun detectAndResolveGraphQuery(
        botId: String,
        query: String,
        castMembers: List<CastMemberEntity> = emptyList()
    ): GraphTraversalResult? =
        managers.worldStateManager.detectAndResolveGraphQuery(botId, query, castMembers)

    // ── MemoryRetrievalManager Delegations ───────────────────────────────────

    fun floatArrayToJson(arr: FloatArray): String =
        managers.memoryRetrievalManager.floatArrayToJson(arr)

    fun jsonToFloatArray(str: String): FloatArray =
        managers.memoryRetrievalManager.jsonToFloatArray(str)

    fun cosineSimilarity(v1: FloatArray, v2: FloatArray): Float =
        managers.memoryRetrievalManager.cosineSimilarity(v1, v2)

    suspend fun computeEmbedding(text: String, apiKey: String? = null): FloatArray =
        managers.memoryRetrievalManager.computeEmbedding(
            text = text,
            apiKey = apiKey ?: getBuildConfigKey()
        )

    suspend fun getRelevantMemoryFragments(
        bot: BotEntity,
        queryText: String
    ): List<MemoryFragmentEntity> = managers.memoryRetrievalManager.getRelevantMemoryFragments(
        bot = bot,
        queryText = queryText,
        apiKey = getBuildConfigKey()
    )

    suspend fun deleteMemoryFact(id: Long, botId: String? = null) {
        managers.memoryRetrievalManager.deleteMemoryFact(id, botId)
        if (!botId.isNullOrBlank()) invalidateMemoryCaches(botId)
    }

    suspend fun deleteMemoryEvent(id: Long, botId: String? = null) {
        managers.memoryRetrievalManager.deleteMemoryEvent(id, botId)
        if (!botId.isNullOrBlank()) invalidateMemoryCaches(botId)
    }

    suspend fun updateMemoryFact(fact: MemoryFactEntity) {
        managers.memoryRetrievalManager.updateMemoryFact(fact)
        invalidateMemoryCaches(fact.botId)
    }

    suspend fun updateMemoryEvent(event: MemoryEventEntity) {
        managers.memoryRetrievalManager.updateMemoryEvent(event)
        invalidateMemoryCaches(event.botId)
    }

    suspend fun deleteAllAutoMemories(botId: String) {
        memoryVaultCoordinator.lastLivingMemoryMsgCountMap.remove(botId)
        managers.memoryRetrievalManager.deleteAllAutoMemories(botId)
        invalidateMemoryCaches(botId)
    }

    // ── Phase 5 Delegations: ChatTurnCoordinator ─────────────────────────────

    fun clearFallbackLogs() = chatTurnCoordinator.clearFallbackLogs()
    fun clearClassificationCallFailureLogs() = chatTurnCoordinator.clearClassificationCallFailureLogs()
    fun getRegenerateCount(botId: String): Int = chatTurnCoordinator.getRegenerateCount(botId)
    fun incrementRegenerateCount(botId: String): Int = chatTurnCoordinator.incrementRegenerateCount(botId)
    fun resetRegenerateCount(botId: String) = chatTurnCoordinator.resetRegenerateCount(botId)

    fun getModelContextLimit(model: String): Int = chatTurnCoordinator.getModelContextLimit(model)
    fun estimateTokenCount(text: String): Int = chatTurnCoordinator.estimateTokenCount(text)
    fun estimateTotalTokens(systemPrompt: String, messages: List<MessageEntity>): Int =
        chatTurnCoordinator.estimateTotalTokens(systemPrompt, messages)

    internal fun trimMessagesToTokenBudget(
        messages: List<MessageEntity>,
        systemPrompt: String,
        maxBudgetTokens: Int,
        minKeepMessages: Int = 6
    ): List<MessageEntity> = chatTurnCoordinator.trimMessagesToTokenBudget(
        messages = messages,
        systemPrompt = systemPrompt,
        maxBudgetTokens = maxBudgetTokens,
        minKeepMessages = minKeepMessages
    )

    suspend fun evaluateCharacterSignificance(
        candidateName: String,
        sceneContext: String
    ): Quadruple<Boolean, String, Int, Double> =
        chatTurnCoordinator.evaluateCharacterSignificance(candidateName, sceneContext)

    suspend fun selectUtilityModelWithAi(
        providerKey: String,
        customProviderId: Long? = null,
        apiKeyOverride: String? = null
    ): ProviderFallbackManager.AiUtilityModelSelectionResult =
        chatTurnCoordinator.selectUtilityModelWithAi(providerKey, customProviderId, apiKeyOverride)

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
    ): String = chatTurnCoordinator.buildSystemPrompt(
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
        lastMessageTimestamp = lastMessageTimestamp,
        totalMessageCount = totalMessageCount,
        compactMode = compactMode,
        recentSceneText = recentSceneText,
        activeRoutineHint = activeRoutineHint,
        activeRoutineDayName = activeRoutineDayName,
        characterEmotions = characterEmotions,
        modelContextWindowTokens = modelContextWindowTokens,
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

    suspend fun executeModelRequestWithFallback(
        model: String,
        settings: UserSettingsEntity,
        systemPrompt: String,
        messages: List<MessageEntity>,
        botId: String? = null
    ): ModelResponseResult = chatTurnCoordinator.executeModelRequestWithFallback(
        model = model,
        settings = settings,
        systemPrompt = systemPrompt,
        messages = messages,
        botId = botId
    )

    suspend fun resolveEffectiveModelForProvider(settings: UserSettingsEntity): String =
        chatTurnCoordinator.resolveEffectiveModelForProvider(settings)

    internal suspend fun prepareNarrativeTurnContext(
        bot: BotEntity,
        messages: List<MessageEntity>,
        literaryFramingMode: Boolean,
        extraSystemDirective: String = "",
        skipDynamicDifficultyUpdate: Boolean = false
    ): PreparedNarrativeTurn = chatTurnCoordinator.prepareNarrativeTurnContext(
        bot = bot,
        messages = messages,
        literaryFramingMode = literaryFramingMode,
        extraSystemDirective = extraSystemDirective,
        skipDynamicDifficultyUpdate = skipDynamicDifficultyUpdate
    )

    suspend fun generateAiReply(
        bot: BotEntity,
        messages: List<MessageEntity>,
        literaryFramingMode: Boolean = false
    ): AiReplyResult = chatTurnCoordinator.generateAiReply(bot, messages, literaryFramingMode)

    suspend fun generateAiReplyStream(
        bot: BotEntity,
        messages: List<MessageEntity>,
        literaryFramingMode: Boolean = false,
        extraSystemDirective: String = "",
        skipDynamicDifficultyUpdate: Boolean = false,
        onVisibleDelta: suspend (visibleSnapshot: String, isThinking: Boolean) -> Unit,
        onFirstToken: () -> Unit = {},
        onResetVisibleStream: suspend () -> Unit = {}
    ): AiReplyResult = chatTurnCoordinator.generateAiReplyStream(
        bot = bot,
        messages = messages,
        literaryFramingMode = literaryFramingMode,
        extraSystemDirective = extraSystemDirective,
        skipDynamicDifficultyUpdate = skipDynamicDifficultyUpdate,
        onVisibleDelta = onVisibleDelta,
        onFirstToken = onFirstToken,
        onResetVisibleStream = onResetVisibleStream
    )

    suspend fun generateOpeningMessage(
        bot: BotEntity,
        forceRegenerate: Boolean = false,
        toneHint: String = ""
    ): String = chatTurnCoordinator.generateOpeningMessage(bot, forceRegenerate, toneHint)

    suspend fun updateMemorySummaries(bot: BotEntity, messages: List<MessageEntity>) =
        chatTurnCoordinator.updateMemorySummaries(bot, messages)

    suspend fun callUtilityLlm(
        settings: UserSettingsEntity,
        systemPrompt: String,
        userMessage: String,
        botId: String = "",
        maxTokens: Int = 420,
        timeoutMs: Long = 5000L
    ): String = chatTurnCoordinator.callUtilityLlm(
        settings = settings,
        systemPrompt = systemPrompt,
        userMessage = userMessage,
        botId = botId,
        maxTokens = maxTokens,
        timeoutMs = timeoutMs
    )

    suspend fun callLlmForAudit(
        settings: UserSettingsEntity,
        systemPrompt: String,
        userMessage: String,
        botId: String = ""
    ): String = chatTurnCoordinator.callLlmForAudit(settings, systemPrompt, userMessage, botId)

    // ── Provider Connection Tests ────────────────────────────────────────────

    suspend fun testLlm7Connection(): ProviderTestResult =
        chatTurnCoordinator.testLlm7Connection()

    suspend fun testPollinationsConnection(modelName: String = "openai"): ProviderTestResult =
        chatTurnCoordinator.testPollinationsConnection(modelName)

    suspend fun testOvhConnection(modelName: String = "Meta-Llama-3_3-70B-Instruct"): ProviderTestResult =
        chatTurnCoordinator.testOvhConnection(modelName)

    suspend fun fetchModelsFromEndpoint(baseUrl: String, apiKey: String): List<String> =
        chatTurnCoordinator.fetchModelsFromEndpoint(baseUrl, apiKey)

    suspend fun fetchNvidiaModels(apiKey: String): List<String> =
        chatTurnCoordinator.fetchNvidiaModels(apiKey)

    suspend fun simulateNvidiaRateLimitTest(
        apiKey: String,
        modelName: String = "deepseek-ai/deepseek-v4-flash"
    ): ProviderTestResult = chatTurnCoordinator.simulateNvidiaRateLimitTest(apiKey, modelName)

    suspend fun testCustomProviderConnection(
        baseUrl: String,
        apiKey: String,
        modelName: String,
        apiFormat: String = "openai"
    ): ProviderTestResult =
        chatTurnCoordinator.testCustomProviderConnection(baseUrl, apiKey, modelName, apiFormat)

    suspend fun testOpenRouterConnection(
        apiKey: String,
        modelName: String = "deepseek/deepseek-chat"
    ): ProviderTestResult = chatTurnCoordinator.testOpenRouterConnection(apiKey, modelName)

    suspend fun testNvidiaConnection(
        apiKey: String,
        modelName: String = ""
    ): ProviderTestResult = chatTurnCoordinator.testNvidiaConnection(apiKey, modelName)

    suspend fun testMistralConnection(
        apiKey: String,
        modelName: String = "mistral-large-latest"
    ): ProviderTestResult = chatTurnCoordinator.testMistralConnection(apiKey, modelName)

    // ── Backup Snapshot Delegations ──────────────────────────────────────────

    fun validateBackupJson(jsonStr: String): BackupSnapshotManager.BackupValidationResult =
        backupSnapshotManager.validateBackupJson(jsonStr)

    suspend fun exportDataSnapshot(includeApiKeys: Boolean = false): String =
        backupSnapshotManager.exportDataSnapshot(includeApiKeys = includeApiKeys)

    suspend fun importDataSnapshot(
        jsonStr: String,
        overwriteExisting: Boolean = false
    ): BackupImportSummary =
        backupSnapshotManager.importDataSnapshot(jsonStr = jsonStr, overwriteExisting = overwriteExisting)
}
