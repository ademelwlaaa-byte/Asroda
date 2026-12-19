package com.example.data.managers

import com.example.data.local.BotDao
import com.example.data.local.BotEntity
import com.example.data.local.CastMemberDao
import com.example.data.local.CastMemberEntity
import com.example.data.local.CharacterEmotionDao
import com.example.data.local.CharacterEmotionEntity
import com.example.data.local.EmotionState
import com.example.data.local.PersonalityProfile
import com.example.data.repository.CastDetectorEngine
import com.example.data.repository.EmochiRepository
import com.example.data.repository.KeyCharacter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class CastMemberManager(
    private val castMemberDao: CastMemberDao,
    private val emotionDao: CharacterEmotionDao,
    private val botDao: BotDao,
    private val worldStateManager: WorldStateManager? = null,
    private val memoryCheckpointDao: com.example.data.local.MemoryCheckpointDao? = null
) {
    companion object {
        private val TURKISH_LOCALE: Locale = Locale.forLanguageTag("tr-TR")
        private val BRACKET_REGEX = Regex("""\[.*?\]""")
        private val PAREN_REGEX = Regex("""\(.*?\)""")
        private val QUOTE_PUNCT_REGEX = Regex("""["'«»“”‘’*`_~]""")
        private val WHITESPACE_SPLIT_REGEX = Regex("""\s+""")
        private val CAST_TAG_REGEX = Regex("""\[CAST_MEMBER:\s*([^|\]]+?)(?:\s*\|\s*([^\]]+))?\]""", RegexOption.IGNORE_CASE)
        private val YEAR_REGEX = Regex("""\b(19\d{2}|20\d{2}|21\d{2})\b""")

        /**
         * Canonical Turkish-locale comparison key (safely folds İ/i and I/ı and stray combining dots).
         */
        fun turkishNameKey(raw: String): String {
            return raw.trim()
                .lowercase(TURKISH_LOCALE)
                .replace("\u0307", "")
                .replace(WHITESPACE_SPLIT_REGEX, " ")
                .trim()
        }

        fun sanitizeAffectionScore(score: Int, delta: Int = 0): Int =
            (score + delta.coerceIn(-15, 15)).coerceIn(0, 100)

        /**
         * Pure UTC month/day-aware birthday age calculator (falls back to 4-digit year difference).
         * Returns null when inputs are invalid or birthDate is after currentDate.
         */
        fun computeExactAge(birthDateStr: String, currentDateStr: String): Int? {
            if (birthDateStr.isBlank() || currentDateStr.isBlank()) return null
            val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
                isLenient = false
            }
            val currentFullDate = try {
                val iso = currentDateStr.trim().take(10)
                if (iso.length == 10) sdf.parse(iso) else null
            } catch (_: Exception) {
                null
            }
            val birthFullDate = try {
                val iso = birthDateStr.trim().take(10)
                if (iso.length == 10) sdf.parse(iso) else null
            } catch (_: Exception) {
                null
            }
            if (currentFullDate != null && birthFullDate != null) {
                if (birthFullDate.after(currentFullDate)) return null
                val calCur = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { time = currentFullDate }
                val calBirth = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { time = birthFullDate }
                var age = calCur.get(Calendar.YEAR) - calBirth.get(Calendar.YEAR)
                val curMd = calCur.get(Calendar.MONTH) * 100 + calCur.get(Calendar.DAY_OF_MONTH)
                val birthMd = calBirth.get(Calendar.MONTH) * 100 + calBirth.get(Calendar.DAY_OF_MONTH)
                if (curMd < birthMd) age--
                return if (age >= 0) age.coerceIn(1, 150) else null
            }
            val currentYear = YEAR_REGEX.find(currentDateStr)?.value?.toIntOrNull() ?: return null
            val birthYear = YEAR_REGEX.find(birthDateStr)?.value?.toIntOrNull() ?: return null
            return if (currentYear >= birthYear) (currentYear - birthYear).coerceIn(1, 150) else null
        }
    }

    private val turkishLocale: Locale get() = TURKISH_LOCALE

    private data class PendingCastMention(
        val canonicalName: String,
        val role: String,
        val hitCount: Int,
        val lastSnippet: String,
        val lastSeenAtMs: Long
    )

    // Faz 3.2: 35..54 puanlı borderline adaylar ilk geçişte hemen kadroya dolmaz;
    // ikinci kez anılıp veya etkileşime girince anında gerçek karakter olarak yükseltilir.
    private val pendingCastMentions = java.util.concurrent.ConcurrentHashMap<String, MutableMap<String, PendingCastMention>>()

    fun clearPendingMentions(botId: String) {
        pendingCastMentions.remove(botId)
    }

    fun cleanCharacterNameCandidate(raw: String): String {
        val cleaned = raw
            .replace(BRACKET_REGEX, "")
            .replace(PAREN_REGEX, "")
            .replace(QUOTE_PUNCT_REGEX, "")
            .trim()
        val firstPart = cleaned.split(":", "-", "—", "|", "/").firstOrNull()?.trim() ?: cleaned
        return firstPart.take(45).trim()
    }

    fun isMainOrUserCharacter(candidateRaw: String, bot: BotEntity): Boolean {
        val clean = cleanCharacterNameCandidate(candidateRaw).lowercase(turkishLocale)
        if (clean.isBlank() || clean.length < 2) return true

        val mainNames = listOf(
            bot.aiName,
            bot.userCharName,
            bot.universeName,
            "kullanıcı",
            "user",
            "anlatıcı",
            "narrator",
            "sistem",
            "system",
            "ana karakter",
            "sen",
            "ben"
        ).map { it.trim().lowercase(turkishLocale) }.filter { it.isNotBlank() }

        return mainNames.any { main ->
            clean == main ||
                (main.length >= 3 && clean.startsWith("$main ")) ||
                (clean.length >= 3 && main.startsWith("$clean "))
        }
    }

    suspend fun ensureKeyCharacterMirroredAsCastMember(botId: String, keyChar: KeyCharacter) = withContext(Dispatchers.IO) {
        val cleanName = cleanCharacterNameCandidate(keyChar.name)
        if (cleanName.length < 2) return@withContext

        val blacklistedTokens = getBlacklistedAliasTokensForBot(botId)
        val cleanKey = turkishNameKey(CastDetectorEngine.normalizeTurkishEntityName(cleanName))
        if (blacklistedTokens.contains(cleanKey) ||
            blacklistedTokens.contains(turkishNameKey(cleanName)) ||
            blacklistedTokens.any { bl -> CastDetectorEngine.isLikelyAlias(cleanName, bl) }
        ) {
            return@withContext
        }

        val allExisting = castMemberDao.getCastMembersForBot(botId)
        val existing = castMemberDao.findByName(botId, cleanName)
            ?: allExisting.firstOrNull { member ->
                turkishNameKey(member.name) == turkishNameKey(cleanName) ||
                    CastDetectorEngine.matchesMemberOrAlias(cleanName, listOf(keyChar.name), member)
            }
        val baseMult = EmochiRepository.calculateCastMemberDifficultyMultiplier(
            role = keyChar.desc.ifBlank { "Anahtar Karakter" },
            characterName = cleanName,
            cueSentence = keyChar.desc
        )
        if (existing == null) {
            val personalityJson = PersonalityProfile.deriveFromPersonality(cleanName, keyChar.desc, "").toJson()
            castMemberDao.insertCastMember(
                CastMemberEntity(
                    botId = botId,
                    name = cleanName,
                    description = keyChar.desc,
                    role = keyChar.desc.take(40).ifBlank { "Anahtar Karakter" },
                    affectionScore = 50,
                    relationshipState = "Tanıdık",
                    importanceScore = 90, // 0-100 scale: core manual cast always passes >= 90 filter
                    isAutoAdded = false,
                    isBlacklisted = false,
                    detectionConfidence = 100,
                    pendingUserConfirmation = false,
                    baseAffectionDifficultyMultiplier = baseMult,
                    personalityJson = personalityJson
                )
            )
        } else if (!existing.isBlacklisted && existing.description.isBlank() && keyChar.desc.isNotBlank()) {
            castMemberDao.updateCastMember(
                existing.copy(
                    description = keyChar.desc,
                    importanceScore = maxOf(existing.importanceScore, 90),
                    pendingUserConfirmation = false
                )
            )
        }
    }

    suspend fun getBlacklistedAliasTokensForBot(botId: String): Set<String> = withContext(Dispatchers.IO) {
        val blacklistedRows = try {
            castMemberDao.getBlacklistedCastMembersForBot(botId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList()
        }
        val namesFromQuery = try {
            castMemberDao.getBlacklistedNamesForBot(botId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList()
        }
        buildSet {
            namesFromQuery.forEach { n ->
                val norm = turkishNameKey(CastDetectorEngine.normalizeTurkishEntityName(n))
                if (norm.isNotBlank()) add(norm)
                val raw = turkishNameKey(n)
                if (raw.isNotBlank()) add(raw)
            }
            blacklistedRows.forEach { row ->
                val norm = turkishNameKey(CastDetectorEngine.normalizeTurkishEntityName(row.name))
                if (norm.isNotBlank()) add(norm)
                CastDetectorEngine.extractStoredAliases(row.multiRoleJson).forEach { alias ->
                    val alNorm = turkishNameKey(CastDetectorEngine.normalizeTurkishEntityName(alias))
                    if (alNorm.isNotBlank()) add(alNorm)
                }
            }
        }
    }

    suspend fun ensureSideCharacterRegistered(
        botId: String,
        rawCharacterName: String,
        role: String = "Yan Karakter",
        initialMood: String = "nötr",
        affectionDelta: Int = 0,
        cueSentence: String = "",
        bot: BotEntity? = null,
        confidence: Int? = null,
        pendingConfirmation: Boolean? = null,
        aliases: List<String> = emptyList(),
        relation: String = "",
        age: Int? = null,
        currentMessageIndex: Int? = null
    ) = withContext(Dispatchers.IO) {
        val rawClean = cleanCharacterNameCandidate(rawCharacterName)
        val (canonicalName, titleRole) = CastDetectorEngine.extractCanonicalNameAndRole(rawClean)
        val cleanName = CastDetectorEngine.normalizeTurkishEntityName(canonicalName.ifBlank { rawClean })
        if (cleanName.length < 2) return@withContext
        // Hard gate: never register unnamed/generic background extras OR places/organizations/English non-names
        if (CastDetectorEngine.isGenericBackgroundExtra(rawClean, role) ||
            CastDetectorEngine.isGenericBackgroundExtra(cleanName, titleRole ?: role) ||
            CastDetectorEngine.isNonPersonPlaceOrOrganization(rawClean) ||
            CastDetectorEngine.isNonPersonPlaceOrOrganization(cleanName)
        ) {
            return@withContext
        }

        val targetBot = bot ?: botDao.getBotById(botId)
        if (targetBot != null && isMainOrUserCharacter(cleanName, targetBot)) return@withContext

        val blacklistedTokens = getBlacklistedAliasTokensForBot(botId)
        val candidateCheckTokens = aliases + listOf(rawClean, cleanName)
        val isBlacklistedCandidate = candidateCheckTokens.any { token ->
            val low = CastDetectorEngine.normalizeTurkishEntityName(token).lowercase(turkishLocale)
            low.isNotBlank() && (
                blacklistedTokens.contains(low) ||
                    blacklistedTokens.any { bl -> CastDetectorEngine.isLikelyAlias(token, bl) }
                )
        }
        if (isBlacklistedCandidate) return@withContext

        // Alias-aware lookup: "Doktor Elif" <-> "Elif", Turkish İ/ı case fold, stored aliases in multiRoleJson
        val allExisting = castMemberDao.getCastMembersForBot(botId)
        val cleanKey = turkishNameKey(cleanName)
        val existing = castMemberDao.findByName(botId, cleanName)
            ?: allExisting.firstOrNull { member ->
                turkishNameKey(member.name) == cleanKey ||
                    CastDetectorEngine.matchesMemberOrAlias(cleanName, aliases + rawClean, member)
            }

        val candidateScore = CastDetectorEngine.scoreCandidate(
            candidateName = rawClean,
            sceneContext = cueSentence.ifBlank { role },
            appearanceCount = (existing?.appearanceCount ?: 0) + 1,
            inferredRole = titleRole ?: role
        )
        val effectiveConfidence = confidence ?: candidateScore.confidence
        val normalizedRoleInput = CastDetectorEngine.normalizeTurkishCastRole(role)
        val normalizedRelation = CastDetectorEngine.normalizeTurkishCastRelation(relation)
        val resolvedRole = when {
            normalizedRoleInput.isNotBlank() && normalizedRoleInput != "Yan Karakter" -> normalizedRoleInput
            !titleRole.isNullOrBlank() -> CastDetectorEngine.normalizeTurkishCastRole(titleRole)
            else -> CastDetectorEngine.normalizeTurkishCastRole(candidateScore.role)
        }
        val difficultyMult = EmochiRepository.calculateCastMemberDifficultyMultiplier(
            role = resolvedRole,
            characterName = cleanName,
            cueSentence = cueSentence
        )

        val aliasesToPersist = buildList {
            addAll(aliases)
            if (rawClean.isNotBlank() && turkishNameKey(rawClean) != cleanKey) {
                add(rawClean)
            }
        }
        val enrichedDesc = buildString {
            if (normalizedRelation.isNotBlank()) append(normalizedRelation.trim())
            if (cueSentence.isNotBlank()) {
                if (isNotEmpty()) append(" — ")
                append(cueSentence.take(200))
            }
        }.take(240)

        var canonicalForEmotion = cleanName
        if (existing == null) {
            if (confidence == null && !candidateScore.isSignificant && effectiveConfidence < 45) return@withContext
            val roleLower = "$resolvedRole $normalizedRelation $cueSentence".lowercase(turkishLocale)
            val calibratedBaseAffection = when {
                roleLower.contains("düşman") || roleLower.contains("rakip") || roleLower.contains("hasım") || roleLower.contains("tehdit") -> 10
                roleLower.contains("müdür") || roleLower.contains("komutan") || roleLower.contains("soğuk") || roleLower.contains("yabancı") || roleLower.contains("mesafeli") -> 30
                roleLower.contains("arkadaş") || roleLower.contains("dost") || roleLower.contains("müttefik") || roleLower.contains("kardeş") -> 46
                else -> 40
            }
            val initialAffection = sanitizeAffectionScore(calibratedBaseAffection, affectionDelta)
            val resolvedPending = pendingConfirmation ?: (effectiveConfidence in 50..70)
            val initialImportance = when {
                effectiveConfidence >= 85 -> 75
                effectiveConfidence >= 70 -> 65
                else -> 55
            }
            val personalityJson = PersonalityProfile.deriveFromPersonality(cleanName, resolvedRole, cueSentence).toJson()
            val multiRoleWithAliases = CastDetectorEngine.mergeStoredAliases("[]", aliasesToPersist, cleanName)
            val resolvedAge = age?.coerceIn(1, 150) ?: 20
            castMemberDao.insertCastMember(
                CastMemberEntity(
                    botId = botId,
                    name = cleanName,
                    description = enrichedDesc,
                    role = resolvedRole,
                    affectionScore = initialAffection,
                    relationshipState = initialMood.ifBlank { "Tanıdık" },
                    importanceScore = initialImportance,
                    isAutoAdded = true,
                    isBlacklisted = false,
                    currentAge = resolvedAge,
                    initialAge = resolvedAge,
                    detectionConfidence = effectiveConfidence,
                    pendingUserConfirmation = resolvedPending,
                    appearanceCount = 1,
                    lastSceneContext = cueSentence.take(200),
                    baseAffectionDifficultyMultiplier = difficultyMult,
                    secondaryRole = normalizedRelation.take(40),
                    multiRoleJson = multiRoleWithAliases,
                    lastRoleEvaluationIndex = currentMessageIndex ?: 0,
                    personalityJson = personalityJson
                )
            )
        } else if (!existing.isBlacklisted) {
            val newCount = existing.appearanceCount + 1
            val updatedAffection = sanitizeAffectionScore(existing.affectionScore, affectionDelta)
            val promotedImportance = when {
                newCount >= 6 -> maxOf(existing.importanceScore, 90)
                newCount >= 3 -> maxOf(existing.importanceScore, 80)
                else -> maxOf(existing.importanceScore, 60)
            }.coerceIn(0, 100)
            // Canonical full-name promotion (works for BOTH auto-added and manual cards):
            // if a card was "Ali" and now "Ali Yılmaz" appears as a strict superset, promote
            // canonical name across cast_members + character_emotions + entity_relations while
            // preserving "Ali" in aliases!
            val existingTokens = existing.name.trim().split(WHITESPACE_SPLIT_REGEX).filter { it.isNotBlank() }
            val newTokens = cleanName.trim().split(WHITESPACE_SPLIT_REGEX).filter { it.isNotBlank() }
            val shouldPromoteFullName = newTokens.size in 2..3 &&
                newTokens.size > existingTokens.size &&
                CastDetectorEngine.isLikelyAlias(existing.name, cleanName) &&
                allExisting.none { it.id != existing.id && turkishNameKey(it.name) == cleanKey }
            val finalCanonicalName = if (shouldPromoteFullName) cleanName else existing.name
            canonicalForEmotion = finalCanonicalName
            val combinedAliases = buildList {
                addAll(aliasesToPersist)
                if (shouldPromoteFullName) add(existing.name)
            }
            val ensuredPersonality = existing.personalityJson.ifBlank {
                PersonalityProfile.deriveFromPersonality(finalCanonicalName, resolvedRole, cueSentence).toJson()
            }
            val mergedMultiRole = CastDetectorEngine.mergeStoredAliases(
                existingMultiRoleJson = existing.multiRoleJson,
                newAliases = combinedAliases,
                canonicalName = finalCanonicalName
            )
            val updatedAge = if (age != null && age in 1..150 && (existing.currentAge == 20 || existing.currentAge <= 0)) {
                age
            } else {
                existing.currentAge
            }
            val autoConfirmedOnRecurrence = existing.isAutoAdded && existing.pendingUserConfirmation && newCount >= 2
            val currentRoleClean = CastDetectorEngine.normalizeTurkishCastRole(existing.role)
            castMemberDao.updateCastMember(
                existing.copy(
                    name = finalCanonicalName,
                    role = if (currentRoleClean.isBlank() || currentRoleClean == "Yan Karakter") resolvedRole else currentRoleClean,
                    description = if (existing.description.isBlank() && enrichedDesc.isNotBlank()) enrichedDesc else existing.description,
                    secondaryRole = if (existing.secondaryRole.isBlank() && normalizedRelation.isNotBlank()) normalizedRelation.take(40) else existing.secondaryRole,
                    currentAge = updatedAge,
                    initialAge = if (existing.initialAge == 20 && updatedAge != 20) updatedAge else existing.initialAge,
                    affectionScore = updatedAffection,
                    importanceScore = promotedImportance,
                    appearanceCount = newCount,
                    pendingUserConfirmation = if (autoConfirmedOnRecurrence) false else existing.pendingUserConfirmation,
                    multiRoleJson = mergedMultiRole,
                    lastRoleEvaluationIndex = currentMessageIndex?.let { maxOf(existing.lastRoleEvaluationIndex, it) } ?: existing.lastRoleEvaluationIndex,
                    lastSceneContext = if (cueSentence.isNotBlank()) cueSentence.take(200) else existing.lastSceneContext,
                    personalityJson = ensuredPersonality
                )
            )
            // Keep CharacterEmotionEntity & Knowledge Graph synchronized if canonical name was promoted
            if (shouldPromoteFullName && finalCanonicalName != existing.name) {
                val oldEmo = emotionDao.getEmotionForCharacter(botId, existing.name)
                if (oldEmo != null) {
                    if (emotionDao.getEmotionForCharacter(botId, finalCanonicalName) == null) {
                        emotionDao.insertOrUpdate(oldEmo.copy(id = 0L, characterName = finalCanonicalName))
                    }
                    emotionDao.deleteByCharacterName(botId, existing.name)
                }
                worldStateManager?.renameEntityInGraph(botId, existing.name, finalCanonicalName)
                try {
                    memoryCheckpointDao?.renameSubjectForBot(botId, existing.name, finalCanonicalName)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {}
            }
        } else {
            return@withContext
        }

        val existingEmotion = emotionDao.getEmotionForCharacter(botId, canonicalForEmotion)
        if (existingEmotion == null) {
            val baseState = EmotionState.calculateBaselineEmotionState(
                aiName = canonicalForEmotion,
                personality = resolvedRole,
                scenario = cueSentence
            ).copy(dominantEmotion = initialMood.ifBlank { "nötr" })
            emotionDao.insertOrUpdate(
                CharacterEmotionEntity(
                    botId = botId,
                    characterName = canonicalForEmotion,
                    emotionState = baseState.toJson()
                )
            )
        }
    }

    /**
     * Atomic 3-table canonical full-name & detail promotion (Section 5.4):
     * 1. Updates `cast_members` (promotes single-word name like "Ali" -> "Ali Yılmaz" for BOTH
     *    auto-added and manual cards, preserves old name in `aliases`, enriches blank role/age/description).
     * 2. Migrates `character_emotions` to the promoted full name without creating duplicates.
     * 3. Renames all `entity_relations` edges via `WorldStateManager.renameEntityInGraph` and
     *    optionally records a newly revealed `relation` edge in the graph.
     */
    suspend fun promoteCanonicalNameAcrossTables(
        botId: String,
        existingName: String,
        newFullName: String,
        aliases: List<String> = emptyList(),
        role: String = "",
        relation: String = "",
        age: Int? = null,
        note: String = "",
        worldStateManagerOverride: WorldStateManager? = null,
        messageIndex: Int = 0
    ): Boolean = withContext(Dispatchers.IO) {
        val cleanExisting = CastDetectorEngine.normalizeTurkishEntityName(existingName)
        val cleanNew = CastDetectorEngine.normalizeTurkishEntityName(newFullName).ifBlank { cleanExisting }
        if (cleanExisting.length < 2 && cleanNew.length < 2) return@withContext false

        val allExisting = castMemberDao.getCastMembersForBot(botId)
        val existing = allExisting.firstOrNull { member ->
            !member.isBlacklisted && (
                turkishNameKey(member.name) == turkishNameKey(cleanExisting) ||
                    CastDetectorEngine.matchesMemberOrAlias(cleanExisting, aliases, member) ||
                    (cleanNew.isNotBlank() && CastDetectorEngine.matchesMemberOrAlias(cleanNew, aliases, member))
                )
        } ?: return@withContext false

        val oldCanonical = existing.name
        val oldTokens = oldCanonical.trim().split(WHITESPACE_SPLIT_REGEX).filter { it.isNotBlank() }
        val newTokens = cleanNew.trim().split(WHITESPACE_SPLIT_REGEX).filter { it.isNotBlank() }
        val targetKey = turkishNameKey(cleanNew)
        val canPromoteName = cleanNew.isNotBlank() &&
            turkishNameKey(oldCanonical) != targetKey &&
            newTokens.size in 2..3 &&
            newTokens.size > oldTokens.size &&
            CastDetectorEngine.isLikelyAlias(oldCanonical, cleanNew) &&
            allExisting.none { it.id != existing.id && turkishNameKey(it.name) == targetKey }

        val finalCanonical = if (canPromoteName) cleanNew else oldCanonical
        val combinedAliases = buildList {
            addAll(aliases)
            if (canPromoteName) add(oldCanonical)
            if (cleanExisting.isNotBlank() && turkishNameKey(cleanExisting) != turkishNameKey(finalCanonical)) {
                add(cleanExisting)
            }
        }
        val mergedMultiRole = CastDetectorEngine.mergeStoredAliases(
            existingMultiRoleJson = existing.multiRoleJson,
            newAliases = combinedAliases,
            canonicalName = finalCanonical
        )

        val currentRoleClean = CastDetectorEngine.normalizeTurkishCastRole(existing.role)
        val incomingRoleClean = if (role.isNotBlank()) CastDetectorEngine.normalizeTurkishCastRole(role) else ""
        val finalRole = when {
            (currentRoleClean.isBlank() || currentRoleClean == "Yan Karakter") && incomingRoleClean.isNotBlank() -> incomingRoleClean
            else -> currentRoleClean.ifBlank { "Yan Karakter" }
        }
        val normalizedRel = com.example.data.repository.TurkishLanguageGuard.normalizeTurkishRelation(relation)
        val finalSecondary = if (existing.secondaryRole.isBlank() && normalizedRel.isNotBlank()) {
            normalizedRel.take(40)
        } else {
            existing.secondaryRole
        }
        val finalAge = if (age != null && age in 1..150 && (existing.currentAge == 20 || existing.currentAge <= 0)) {
            age
        } else {
            existing.currentAge
        }
        val finalInitialAge = if (existing.initialAge == 20 && finalAge != 20) finalAge else existing.initialAge
        val cleanNote = note.trim()
        val finalDesc = when {
            existing.description.isBlank() && cleanNote.isNotBlank() -> cleanNote.take(260)
            cleanNote.isNotBlank() && !existing.description.contains(cleanNote, ignoreCase = true) && existing.description.length < 180 ->
                "${existing.description.trim()} ${cleanNote}".take(260)
            else -> existing.description
        }

        // 1) Update cast_members
        castMemberDao.updateCastMember(
            existing.copy(
                name = finalCanonical,
                role = finalRole,
                secondaryRole = finalSecondary,
                description = finalDesc,
                currentAge = finalAge,
                initialAge = finalInitialAge,
                multiRoleJson = mergedMultiRole
            )
        )

        // 2) Migrate character_emotions cleanly (zero duplicates)
        if (canPromoteName && finalCanonical != oldCanonical) {
            val oldEmo = emotionDao.getEmotionForCharacter(botId, oldCanonical)
            if (oldEmo != null) {
                if (emotionDao.getEmotionForCharacter(botId, finalCanonical) == null) {
                    emotionDao.insertOrUpdate(oldEmo.copy(id = 0L, characterName = finalCanonical))
                }
                emotionDao.deleteByCharacterName(botId, oldCanonical)
            }
        }

        // 3) Rename edges in entity_relations & optionally insert newly discovered relation
        val ws = worldStateManagerOverride ?: worldStateManager
        if (ws != null) {
            if (canPromoteName && finalCanonical != oldCanonical) {
                ws.renameEntityInGraph(botId, oldCanonical, finalCanonical)
            }
            if (normalizedRel.isNotBlank()) {
                val targetBot = botDao.getBotById(botId)
                val anchorName = targetBot?.userCharName?.trim()?.takeIf { it.isNotBlank() }
                    ?: targetBot?.aiName?.trim()?.takeIf { it.isNotBlank() }
                if (!anchorName.isNullOrBlank() && turkishNameKey(anchorName) != turkishNameKey(finalCanonical)) {
                    ws.upsertEntityRelation(
                        botId = botId,
                        sourceName = anchorName,
                        relationType = normalizedRel,
                        targetName = finalCanonical,
                        confidence = "certain",
                        currentMessageIndex = messageIndex
                    )
                }
            }
        }

        // 4) Sync memory_facts.subject across active & cold-archived facts
        if (canPromoteName && finalCanonical != oldCanonical) {
            try {
                memoryCheckpointDao?.renameSubjectForBot(botId, oldCanonical, finalCanonical)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}
        }

        true
    }

    /**
     * Applies validated Micro-AI (ExecutionMode.UTILITY) cast extraction results to Room.
     * Strictly enforces blacklist lock (even across aliases) and deduplicates/enriches existing entries.
     * Returns the set of active in-scene canonical character names extracted in this turn.
     */
    suspend fun applyMicroAiCastExtractionResult(
        botId: String,
        result: com.example.data.repository.CastExtractionResult,
        bot: BotEntity? = null,
        sceneContext: String = "",
        currentMessageIndex: Int? = null
    ): Set<String> = withContext(Dispatchers.IO) {
        val targetBot = bot ?: botDao.getBotById(botId)
        val activeInScene = mutableSetOf<String>()
        for (update in result.castUpdates) {
            promoteCanonicalNameAcrossTables(
                botId = botId,
                existingName = update.existingName,
                newFullName = update.fullName,
                aliases = update.aliases,
                role = update.role,
                relation = update.relation,
                age = update.age,
                note = update.note,
                messageIndex = currentMessageIndex ?: 0
            )
            val promotedName = CastDetectorEngine.normalizeTurkishEntityName(update.fullName.ifBlank { update.existingName })
            if (promotedName.length >= 2) activeInScene.add(promotedName)
        }
        for (member in result.members) {
            if (!member.isPerson) continue
            val canonical = CastDetectorEngine.normalizeTurkishEntityName(member.name)
            if (canonical.length < 2) continue
            if (targetBot != null && isMainOrUserCharacter(canonical, targetBot)) continue
            ensureSideCharacterRegistered(
                botId = botId,
                rawCharacterName = canonical,
                role = member.role.ifBlank { "Yan Karakter" },
                cueSentence = sceneContext.take(200),
                bot = targetBot,
                confidence = if (result.usedMicroAi) 88 else null,
                pendingConfirmation = if (result.usedMicroAi) false else null,
                aliases = member.aliases,
                relation = member.relation,
                age = member.age,
                currentMessageIndex = currentMessageIndex
            )
            if (member.inScene) {
                activeInScene.add(canonical)
            }
        }
        activeInScene
    }

    suspend fun getBlacklistedCharacterNames(botId: String): Set<String> = withContext(Dispatchers.IO) {
        getBlacklistedAliasTokensForBot(botId)
    }

    suspend fun detectAndRegisterCastMembers(
        botId: String,
        aiReplyText: String,
        userQuery: String = ""
    ) = withContext(Dispatchers.IO) {
        val bot = botDao.getBotById(botId)
        val dbBlacklisted = getBlacklistedAliasTokensForBot(botId)
        val mergedBlacklist = CastDetectorEngine.getBlacklist() + dbBlacklisted
        val handledNames = mutableSetOf<String>()

        // 1) Explicit [CAST_MEMBER: Name | Role] tag (high confidence, auto-confirmed)
        for (match in CAST_TAG_REGEX.findAll(aiReplyText)) {
            val name = CastDetectorEngine.normalizeTurkishEntityName(cleanCharacterNameCandidate(match.groupValues[1]))
            val role = match.groupValues.getOrNull(2)?.trim().orEmpty().ifBlank { "Yan Karakter" }
            if (name.length < 2) continue
            val lower = name.lowercase(turkishLocale)
            if (dbBlacklisted.contains(lower) || dbBlacklisted.any { CastDetectorEngine.isLikelyAlias(name, it) }) continue
            if (bot != null && isMainOrUserCharacter(name, bot)) continue
            handledNames.add(lower)
            ensureSideCharacterRegistered(
                botId = botId,
                rawCharacterName = name,
                role = role,
                cueSentence = aiReplyText.take(200),
                bot = bot,
                confidence = 90,
                pendingConfirmation = false
            )
        }

        // 2) Full CastDetectorEngine Layer 1 scan over BOTH userQuery AND aiReplyText
        val combinedScanText = listOf(userQuery.trim(), aiReplyText.trim())
            .filter { it.isNotBlank() }
            .joinToString("\n")
        val existingCast = try { castMemberDao.getCastMembersForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        val detectedHits = CastDetectorEngine.detectCandidates(
            combinedText = combinedScanText,
            blacklist = mergedBlacklist
        )
        val botPending = pendingCastMentions.computeIfAbsent(botId) { java.util.concurrent.ConcurrentHashMap() }
        val nowMs = System.currentTimeMillis()

        for (hit in detectedHits) {
            val name = CastDetectorEngine.normalizeTurkishEntityName(cleanCharacterNameCandidate(hit.canonicalName))
            if (name.length < 2) continue
            val lower = turkishNameKey(name)
            if (handledNames.contains(lower)) continue
            if (dbBlacklisted.contains(lower) || dbBlacklisted.any { CastDetectorEngine.isLikelyAlias(name, it) }) continue
            if (bot != null && isMainOrUserCharacter(name, bot)) continue

            // Check if this candidate is already in cast_members (including single-name -> full-name surname upgrade!)
            val matchedExisting = existingCast.firstOrNull { member ->
                !member.isBlacklisted && (
                    turkishNameKey(member.name) == lower ||
                        CastDetectorEngine.matchesMemberOrAlias(name, listOf(hit.rawName), member)
                    )
            }
            if (matchedExisting != null) {
                handledNames.add(lower)
                val existingTokens = matchedExisting.name.trim().split(WHITESPACE_SPLIT_REGEX).filter { it.isNotBlank() }
                val newTokens = name.trim().split(WHITESPACE_SPLIT_REGEX).filter { it.isNotBlank() }
                if (newTokens.size in 2..3 && newTokens.size > existingTokens.size && CastDetectorEngine.isLikelyAlias(matchedExisting.name, name)) {
                    promoteCanonicalNameAcrossTables(
                        botId = botId,
                        existingName = matchedExisting.name,
                        newFullName = name,
                        role = if (hit.role == "Sahnede Konuşan Karakter" || hit.role == "Sahnede Eyleme Geçen Karakter") "" else hit.role,
                        note = hit.cueSnippet.take(160)
                    )
                } else {
                    ensureSideCharacterRegistered(
                        botId = botId,
                        rawCharacterName = name,
                        role = if (hit.role == "Sahnede Konuşan Karakter" || hit.role == "Sahnede Eyleme Geçen Karakter") "Yan Karakter" else hit.role,
                        cueSentence = hit.cueSnippet.ifBlank { aiReplyText.take(200) },
                        bot = bot
                    )
                }
                botPending.remove(lower)
                continue
            }

            if (hit.signalStrength != CastDetectorEngine.SignalStrength.STRONG) continue
            val priorPending = botPending[lower]
            val sig = CastDetectorEngine.scoreNarrativeSignificance(
                candidateName = name,
                fullTurnText = combinedScanText,
                userQuery = userQuery,
                appearanceCount = 1 + (priorPending?.hitCount ?: 0),
                inferredRole = hit.role,
                priorPendingHits = priorPending?.hitCount ?: 0
            )
            val resolvedRole = if (hit.role == "Sahnede Konuşan Karakter" || hit.role == "Sahnede Eyleme Geçen Karakter") "Yan Karakter" else hit.role

            when (sig.decision) {
                CastDetectorEngine.CastDecision.REJECT -> {
                    // Extras, similes ("Einstein gibi"), or distant anecdotes never enter cast_members
                    continue
                }
                CastDetectorEngine.CastDecision.BUFFER_PENDING -> {
                    val newHits = (priorPending?.hitCount ?: 0) + 1
                    if (newHits >= 2) {
                        botPending.remove(lower)
                        handledNames.add(lower)
                        ensureSideCharacterRegistered(
                            botId = botId,
                            rawCharacterName = name,
                            role = resolvedRole,
                            cueSentence = hit.cueSnippet.ifBlank { aiReplyText.take(200) },
                            bot = bot,
                            confidence = maxOf(sig.score + 15, 65).coerceAtMost(95),
                            pendingConfirmation = false
                        )
                    } else if (sig.hasDirectDialogue) {
                        // Sahnede doğrudan konuşan ancak tek geçişli sınırda karakter -> UI onay diyaloğuna (50..70) kuyruklanır
                        botPending.remove(lower)
                        handledNames.add(lower)
                        ensureSideCharacterRegistered(
                            botId = botId,
                            rawCharacterName = name,
                            role = resolvedRole,
                            cueSentence = hit.cueSnippet.ifBlank { aiReplyText.take(200) },
                            bot = bot,
                            confidence = (sig.score + 20).coerceIn(50, 68),
                            pendingConfirmation = true
                        )
                    } else {
                        botPending[lower] = PendingCastMention(
                            canonicalName = name,
                            role = resolvedRole,
                            hitCount = newHits,
                            lastSnippet = hit.cueSnippet.ifBlank { aiReplyText.take(160) },
                            lastSeenAtMs = nowMs
                        )
                        // Cap pending buffer per bot to avoid unbounded growth
                        if (botPending.size > 40) {
                            botPending.entries
                                .sortedBy { it.value.lastSeenAtMs }
                                .take(botPending.size - 30)
                                .forEach { botPending.remove(it.key) }
                        }
                    }
                }
                CastDetectorEngine.CastDecision.PROMOTE -> {
                    botPending.remove(lower)
                    handledNames.add(lower)
                    ensureSideCharacterRegistered(
                        botId = botId,
                        rawCharacterName = name,
                        role = resolvedRole,
                        cueSentence = hit.cueSnippet.ifBlank { aiReplyText.take(200) },
                        bot = bot,
                        confidence = sig.score.coerceIn(55, 95),
                        pendingConfirmation = sig.score < 70
                    )
                }
            }
        }
    }

    suspend fun reEvaluateCastMemberRolesIfNeeded(
        botId: String,
        currentMessageCount: Int,
        sceneContext: String = ""
    ) = withContext(Dispatchers.IO) {
        if (sceneContext.isBlank()) return@withContext
        val members = castMemberDao.getConfirmedCastMembersForBot(botId)
        val lowerScene = sceneContext.lowercase(turkishLocale)
        val hasMajorBetrayalEvent = lowerScene.contains("ihanet") ||
            lowerScene.contains("düşman saf") ||
            lowerScene.contains("arkadan bıçakla") ||
            lowerScene.contains("sattı")

        for (member in members) {
            val isPeriodicDue = currentMessageCount > 0 &&
                (currentMessageCount - member.lastRoleEvaluationIndex >= 30 ||
                    (currentMessageCount % 30 == 0 && currentMessageCount > member.lastRoleEvaluationIndex))
            // Word-boundary mention check prevents "Ali" matching "Alışveriş"
            val mentionsMember = CastDetectorEngine.isNameMentionedInText(member.name, sceneContext)
            if (!isPeriodicDue && !(hasMajorBetrayalEvent && mentionsMember)) continue

            // Major story event (betrayal / enemy turn): ONLY flip characters actually mentioned in the betrayal scene!
            if (hasMajorBetrayalEvent && mentionsMember) {
                castMemberDao.updateCastMember(
                    member.copy(
                        role = "Rakip / Düşman",
                        baseAffectionDifficultyMultiplier = 0.5,
                        lastRoleEvaluationIndex = currentMessageCount,
                        lastSceneContext = sceneContext.take(200)
                    )
                )
                continue
            }

            // Periodic 30-message relationship evolution (e.g., Yabancı with affection >= 80 -> Yakın Dost, 1.3)
            if (isPeriodicDue && turkishNameKey(member.role) == turkishNameKey("Yabancı") && member.affectionScore >= 80) {
                castMemberDao.updateCastMember(
                    member.copy(
                        role = "Yakın Dost",
                        baseAffectionDifficultyMultiplier = 1.3,
                        lastRoleEvaluationIndex = currentMessageCount,
                        lastSceneContext = sceneContext.take(200)
                    )
                )
                continue
            }

            if (!mentionsMember) continue

            val (_, inferredRole, _, newMult) = EmochiRepository.evaluateCharacterSignificance(
                candidateName = member.name,
                sceneContext = sceneContext
            )
            val updatedSecondary = if (inferredRole != member.role && inferredRole != "Yan Karakter") {
                inferredRole
            } else {
                member.secondaryRole
            }
            val rolesSet = linkedSetOf<String>()
            if (member.role.isNotBlank()) rolesSet.add(member.role)
            if (updatedSecondary.isNotBlank()) rolesSet.add(updatedSecondary)
            val rolesOnlyArr = JSONArray()
            rolesSet.forEach { rolesOnlyArr.put(it) }
            // Preserve all previously stored alias:... entries inside multiRoleJson!
            val preservedAliases = CastDetectorEngine.extractStoredAliases(member.multiRoleJson)
            val mergedMultiRoleJson = CastDetectorEngine.mergeStoredAliases(
                existingMultiRoleJson = rolesOnlyArr.toString(),
                newAliases = preservedAliases,
                canonicalName = member.name
            )

            castMemberDao.updateCastMember(
                member.copy(
                    secondaryRole = updatedSecondary,
                    multiRoleJson = mergedMultiRoleJson,
                    lastRoleEvaluationIndex = currentMessageCount,
                    lastSceneContext = sceneContext.take(200),
                    baseAffectionDifficultyMultiplier = if (member.baseAffectionDifficultyMultiplier > 0.0) {
                        member.baseAffectionDifficultyMultiplier
                    } else {
                        newMult
                    }
                )
            )
        }
    }

    suspend fun getCastMembersForBot(botId: String): List<CastMemberEntity> = withContext(Dispatchers.IO) {
        castMemberDao.getCastMembersForBot(botId).filter { !it.isBlacklisted }
    }

    suspend fun getFirstPendingCastMember(botId: String): CastMemberEntity? = withContext(Dispatchers.IO) {
        castMemberDao.getPendingCastMembersForBot(botId).firstOrNull { !it.isBlacklisted }
    }

    suspend fun confirmPendingCastMember(botId: String, castMemberId: Long) = withContext(Dispatchers.IO) {
        val member = castMemberDao.getCastMembersForBot(botId).firstOrNull { it.id == castMemberId } ?: return@withContext
        castMemberDao.updateCastMember(
            member.copy(
                pendingUserConfirmation = false,
                isBlacklisted = false,
                detectionConfidence = maxOf(member.detectionConfidence, 90)
            )
        )
    }

    suspend fun dismissPendingCastMember(botId: String, castMemberId: Long) = withContext(Dispatchers.IO) {
        val member = castMemberDao.getCastMembersForBot(botId).firstOrNull { it.id == castMemberId } ?: return@withContext
        castMemberDao.updateCastMember(member.copy(pendingUserConfirmation = false))
    }

    suspend fun blacklistCastMember(botId: String, castMemberId: Long) = withContext(Dispatchers.IO) {
        val member = castMemberDao.getCastMembersForBot(botId).firstOrNull { it.id == castMemberId }
        castMemberDao.blacklistCastMember(castMemberId)
        if (member != null) {
            emotionDao.deleteByCharacterName(botId, member.name)
            CastDetectorEngine.extractStoredAliases(member.multiRoleJson).forEach { alias ->
                if (alias.isNotBlank()) emotionDao.deleteByCharacterName(botId, alias)
            }
        }
    }

    suspend fun deleteAutoAddedCastMemberById(botId: String, castMemberId: Long) = withContext(Dispatchers.IO) {
        val member = castMemberDao.getCastMembersForBot(botId).firstOrNull { it.id == castMemberId }
        castMemberDao.deleteCastMember(castMemberId)
        if (member != null) {
            emotionDao.deleteByCharacterName(botId, member.name)
            CastDetectorEngine.extractStoredAliases(member.multiRoleJson).forEach { alias ->
                if (alias.isNotBlank()) emotionDao.deleteByCharacterName(botId, alias)
            }
        }
    }

    suspend fun deleteCharacterAndBlacklist(botId: String, characterName: String) = withContext(Dispatchers.IO) {
        val cleanName = cleanCharacterNameCandidate(characterName)
        if (cleanName.isBlank() && characterName.isBlank()) return@withContext
        val cleanKey = turkishNameKey(cleanName)
        val existing = castMemberDao.findByName(botId, cleanName)
            ?: castMemberDao.findByName(botId, characterName)
            ?: castMemberDao.getCastMembersForBot(botId).firstOrNull { member ->
                (cleanKey.isNotBlank() && turkishNameKey(member.name) == cleanKey) ||
                    (cleanName.length >= 2 && CastDetectorEngine.matchesMemberOrAlias(cleanName, listOf(characterName), member))
            }
        if (existing != null) {
            castMemberDao.updateCastMember(
                existing.copy(
                    isBlacklisted = true,
                    pendingUserConfirmation = false
                )
            )
            emotionDao.deleteByCharacterName(botId, existing.name)
            CastDetectorEngine.extractStoredAliases(existing.multiRoleJson).forEach { alias ->
                if (alias.isNotBlank()) emotionDao.deleteByCharacterName(botId, alias)
            }
        } else if (cleanName.isNotBlank()) {
            castMemberDao.insertCastMember(
                CastMemberEntity(
                    botId = botId,
                    name = cleanName,
                    description = "",
                    isAutoAdded = true,
                    isBlacklisted = true,
                    pendingUserConfirmation = false
                )
            )
        }
        if (characterName.isNotBlank()) {
            emotionDao.deleteByCharacterName(botId, characterName)
        }
        if (cleanName.isNotBlank() && cleanName != characterName) {
            emotionDao.deleteByCharacterName(botId, cleanName)
        }
    }

    /**
     * Exact month/day-aware birthday age calculation (matches TimePerceptionEngine).
     * Falls back to year-only difference only when full yyyy-MM-dd is unavailable.
     */
    suspend fun updateCastMembersAgeForBot(botId: String, currentStoryCalendarDateStr: String) = withContext(Dispatchers.IO) {
        if (currentStoryCalendarDateStr.isBlank()) return@withContext
        val members = castMemberDao.getCastMembersForBot(botId)
        for (member in members) {
            if (member.birthDate.isBlank()) continue
            val computedAge = computeExactAge(member.birthDate, currentStoryCalendarDateStr)
            if (computedAge != null && computedAge != member.currentAge) {
                castMemberDao.updateCastMember(member.copy(currentAge = computedAge))
            }
        }
    }

    data class CastCleanupReport(
        val removedFalsePositives: Int = 0,
        val mergedDuplicates: Int = 0,
        val normalizedTurkishRoles: Int = 0
    )

    /**
     * Audits and self-heals a bot's auto-added cast roster:
     * 1. Removes auto-added false positives (generic extras, places, buildings, organizations, English non-names, corrupt names).
     * 2. Merges duplicate alias & Turkish case-colliding cards (e.g. "Natasha" + "Natasha Romanoff", "İrem" + "irem").
     * 3. Normalizes any leaked English role/secondaryRole labels into crisp Turkish and clamps scores.
     */
    suspend fun auditAndCleanCastForBot(botId: String): CastCleanupReport = withContext(Dispatchers.IO) {
        val all = castMemberDao.getCastMembersForBot(botId).filter { !it.isBlacklisted }
        if (all.isEmpty()) return@withContext CastCleanupReport()

        var removed = 0
        var merged = 0
        var normalizedRoles = 0

        val survivors = mutableListOf<CastMemberEntity>()
        // Prioritize manual cards & fuller names & higher appearance counts
        val ordered = all.sortedWith(
            compareBy<CastMemberEntity> { it.isAutoAdded }
                .thenByDescending { it.name.trim().split(WHITESPACE_SPLIT_REGEX).size }
                .thenByDescending { it.appearanceCount }
                .thenByDescending { it.importanceScore }
        )

        for (member in ordered) {
            val cleanedName = cleanCharacterNameCandidate(member.name)
            if (member.isAutoAdded && (
                cleanedName.length < 2 ||
                    cleanedName.count { it.isLetter() } < 2 ||
                    CastDetectorEngine.isGenericBackgroundExtra(member.name, member.role) ||
                    CastDetectorEngine.isNonPersonPlaceOrOrganization(member.name)
                )
            ) {
                castMemberDao.deleteCastMember(member.id)
                emotionDao.deleteByCharacterName(botId, member.name)
                removed++
                continue
            }

            val memberKey = turkishNameKey(member.name)
            val existingMatchIdx = survivors.indexOfFirst { kept ->
                turkishNameKey(kept.name) == memberKey ||
                    CastDetectorEngine.matchesMemberOrAlias(
                        candidateName = member.name,
                        candidateAliases = CastDetectorEngine.extractStoredAliases(member.multiRoleJson),
                        member = kept
                    )
            }
            if (existingMatchIdx >= 0 && member.isAutoAdded) {
                val kept = survivors[existingMatchIdx]
                val mergedAliases = CastDetectorEngine.mergeStoredAliases(
                    existingMultiRoleJson = kept.multiRoleJson,
                    newAliases = CastDetectorEngine.extractStoredAliases(member.multiRoleJson) + member.name,
                    canonicalName = kept.name
                )
                val upgradedKept = kept.copy(
                    appearanceCount = kept.appearanceCount + member.appearanceCount,
                    importanceScore = maxOf(kept.importanceScore, member.importanceScore).coerceIn(0, 100),
                    affectionScore = kept.affectionScore.coerceIn(0, 100),
                    description = kept.description.ifBlank { member.description },
                    secondaryRole = kept.secondaryRole.ifBlank { member.secondaryRole },
                    multiRoleJson = mergedAliases
                )
                castMemberDao.updateCastMember(upgradedKept)
                castMemberDao.deleteCastMember(member.id)
                emotionDao.deleteByCharacterName(botId, member.name)
                survivors[existingMatchIdx] = upgradedKept
                merged++
                continue
            }

            val cleanRole = CastDetectorEngine.normalizeTurkishCastRole(member.role)
            val cleanSecondary = CastDetectorEngine.normalizeTurkishCastRelation(member.secondaryRole)
            val clampedAffection = member.affectionScore.coerceIn(0, 100)
            val clampedImportance = member.importanceScore.coerceIn(0, 100)
            if (cleanRole != member.role ||
                cleanSecondary != member.secondaryRole ||
                clampedAffection != member.affectionScore ||
                clampedImportance != member.importanceScore
            ) {
                val updated = member.copy(
                    role = cleanRole,
                    secondaryRole = cleanSecondary,
                    affectionScore = clampedAffection,
                    importanceScore = clampedImportance
                )
                castMemberDao.updateCastMember(updated)
                survivors.add(updated)
                if (cleanRole != member.role || cleanSecondary != member.secondaryRole) {
                    normalizedRoles++
                }
            } else {
                survivors.add(member)
            }
        }

        CastCleanupReport(
            removedFalsePositives = removed,
            mergedDuplicates = merged,
            normalizedTurkishRoles = normalizedRoles
        )
    }

    private data class AggregatedCastCandidate(
        var canonicalName: String,
        var role: String,
        var mentionCount: Int,
        var strongHitCount: Int,
        var hasDirectDialogue: Boolean,
        var bestCueSnippet: String,
        var lastMessageIndex: Int,
        val aliases: MutableSet<String> = linkedSetOf(),
        var fromExplicitTag: Boolean = false
    )

    /**
     * Tüm sohbet mesajlarını (mesaj #1'den son mesaja) kronolojik olarak tarayıp:
     * 1. Eski sürümlerin kaçırdığı önemli yan karakterleri algılar ve kadroya ekler.
     * 2. Yarım kalan tek kelimeli isimleri tam ada yükseltir, eksik rol/ilişki/yaş/açıklamaları doldurur.
     * 3. Otomatik eklenmiş figüran, mekan/kurum yanlış pozitiflerini ve yinelenen kopyaları temizler.
     * 4. Kullanıcı tarafından manuel eklenen kartları ve kara listeye alınan karakterleri %100 korur.
     *
     * Katman 1 (Deterministik tüm geçmiş taraması) her zaman çalışır; çevrimiçi Utility AI
     * mevcutsa Katman 2 derin bağlamsal denetim ile karakterleri, rollerini ve ilişkilerini iyileştirir.
     */
    suspend fun recalibrateCastFromAllMessages(
        botId: String,
        allMessages: List<com.example.data.local.MessageEntity>,
        utilityCaller: (suspend (systemPrompt: String, userPrompt: String, maxTokens: Int, timeoutMs: Long) -> String)? = null
    ): EmochiRepository.CastRecalibrationResult? = withContext(Dispatchers.IO) {
        val bot = botDao.getBotById(botId) ?: return@withContext null
        clearPendingMentions(botId)

        val validMessages = allMessages
            .filter { it.status != "error" && it.text.isNotBlank() }
            .sortedBy { it.timestamp }

        // Başlangıç kadro anlık görüntüsü (eklenen / güncellenen sayısını doğru ölçmek için)
        val beforeActive = castMemberDao.getCastMembersForBot(botId).filter { !it.isBlacklisted }
        val beforeById = beforeActive.associateBy { it.id }
        val beforeKeys = beforeActive.map { turkishNameKey(it.name) }.toSet()

        // 0) Bot'un manuel keyCharactersJson listesindeki karakterleri aynala (kara listeye saygılı)
        if (bot.keyCharactersJson.isNotBlank() && bot.keyCharactersJson.trim() != "[]") {
            try {
                val arr = JSONArray(bot.keyCharactersJson)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val name = obj.optString("name", "").trim()
                    val desc = obj.optString("desc", "").trim()
                    if (name.length >= 2) {
                        ensureKeyCharacterMirroredAsCastMember(botId, KeyCharacter(name = name, desc = desc))
                    }
                }
            } catch (_: Exception) {}
        }

        val dbBlacklisted = getBlacklistedAliasTokensForBot(botId)
        val mergedBlacklist = CastDetectorEngine.getBlacklist() + dbBlacklisted

        // ── PASS 1: Mesaj #1 -> Son Mesaj kronolojik kümülatif deterministik tarama ──
        val aggregated = linkedMapOf<String, AggregatedCastCandidate>()

        fun mergeCandidate(
            rawName: String,
            role: String,
            cueSnippet: String,
            isStrong: Boolean,
            hasDialogue: Boolean,
            msgIdx: Int,
            fromExplicitTag: Boolean
        ) {
            val cleanName = CastDetectorEngine.normalizeTurkishEntityName(cleanCharacterNameCandidate(rawName))
            if (cleanName.length < 2) return
            if (isMainOrUserCharacter(cleanName, bot)) return
            if (CastDetectorEngine.isGenericBackgroundExtra(cleanName, role) ||
                CastDetectorEngine.isNonPersonPlaceOrOrganization(cleanName)
            ) {
                return
            }
            val key = turkishNameKey(cleanName)
            if (dbBlacklisted.contains(key) || dbBlacklisted.any { CastDetectorEngine.isLikelyAlias(cleanName, it) }) {
                return
            }

            val cleanRole = when {
                role.isBlank() || role == "Sahnede Konuşan Karakter" || role == "Sahnede Eyleme Geçen Karakter" -> "Yan Karakter"
                else -> CastDetectorEngine.normalizeTurkishCastRole(role)
            }

            // Mevcut bir aday veya takma ad/tam ad eşleşmesi var mı?
            val matchedKey = aggregated.entries.firstOrNull { (k, cand) ->
                k == key ||
                    CastDetectorEngine.isLikelyAlias(cleanName, cand.canonicalName) ||
                    cand.aliases.any { CastDetectorEngine.isLikelyAlias(cleanName, it) }
            }?.key

            if (matchedKey == null) {
                aggregated[key] = AggregatedCastCandidate(
                    canonicalName = cleanName,
                    role = cleanRole,
                    mentionCount = 1,
                    strongHitCount = if (isStrong) 1 else 0,
                    hasDirectDialogue = hasDialogue,
                    bestCueSnippet = cueSnippet.take(200),
                    lastMessageIndex = msgIdx,
                    fromExplicitTag = fromExplicitTag
                )
            } else {
                val cur = aggregated[matchedKey]!!
                cur.mentionCount += 1
                if (isStrong) cur.strongHitCount += 1
                if (hasDialogue) cur.hasDirectDialogue = true
                if (fromExplicitTag) cur.fromExplicitTag = true
                if (msgIdx > cur.lastMessageIndex) cur.lastMessageIndex = msgIdx
                if (cur.role == "Yan Karakter" && cleanRole != "Yan Karakter") {
                    cur.role = cleanRole
                }
                if (cueSnippet.length > cur.bestCueSnippet.length) {
                    cur.bestCueSnippet = cueSnippet.take(200)
                }

                // Tek kelimeli ismi tam ada terfi ettir ("Ali" -> "Ali Yılmaz")
                val oldTokens = cur.canonicalName.split(WHITESPACE_SPLIT_REGEX).filter { it.isNotBlank() }
                val newTokens = cleanName.split(WHITESPACE_SPLIT_REGEX).filter { it.isNotBlank() }
                if (newTokens.size in 2..3 && newTokens.size > oldTokens.size && CastDetectorEngine.isLikelyAlias(cur.canonicalName, cleanName)) {
                    cur.aliases.add(cur.canonicalName)
                    cur.canonicalName = cleanName
                    if (key != matchedKey) {
                        aggregated.remove(matchedKey)
                        aggregated[key] = cur
                    }
                } else if (turkishNameKey(cleanName) != turkishNameKey(cur.canonicalName)) {
                    cur.aliases.add(cleanName)
                }
            }
        }

        var lastUserClean = ""
        validMessages.forEachIndexed { idx, msg ->
            // Ham asistan yanıtında açık [CAST_MEMBER: ...] etiketlerini yakala
            if (msg.role == "assistant") {
                for (match in CAST_TAG_REGEX.findAll(msg.text)) {
                    val tagName = match.groupValues[1]
                    val tagRole = match.groupValues.getOrNull(2)?.trim().orEmpty().ifBlank { "Yan Karakter" }
                    mergeCandidate(
                        rawName = tagName,
                        role = tagRole,
                        cueSnippet = com.example.util.ResponseSanitizer
                            .stripAllInternalProtocolBlocks(msg.text)
                            .trim()
                            .take(200),
                        isStrong = true,
                        hasDialogue = true,
                        msgIdx = idx,
                        fromExplicitTag = true
                    )
                }
            }

            val cleanText = com.example.util.ResponseSanitizer
                .stripAllInternalProtocolBlocks(msg.text)
                .trim()
            if (cleanText.isBlank()) return@forEachIndexed
            if (com.example.util.UserSentimentAnalyzer.isPureOocMessage(cleanText)) return@forEachIndexed

            if (msg.role == "user") {
                lastUserClean = cleanText
            }
            val scanContext = if (msg.role == "assistant" && lastUserClean.isNotBlank()) {
                "$lastUserClean\n$cleanText"
            } else {
                cleanText
            }
            val hits = CastDetectorEngine.detectCandidates(
                combinedText = cleanText,
                blacklist = mergedBlacklist
            )
            for (hit in hits) {
                val isStrong = hit.signalStrength == CastDetectorEngine.SignalStrength.STRONG
                val sig = if (isStrong) {
                    CastDetectorEngine.scoreNarrativeSignificance(
                        candidateName = hit.canonicalName,
                        fullTurnText = scanContext,
                        userQuery = if (msg.role == "user") cleanText else lastUserClean,
                        appearanceCount = 1,
                        inferredRole = hit.role
                    )
                } else null
                if (sig != null && sig.decision == CastDetectorEngine.CastDecision.REJECT && !sig.hasDirectDialogue) {
                    continue
                }
                mergeCandidate(
                    rawName = hit.canonicalName,
                    role = hit.role,
                    cueSnippet = hit.cueSnippet.ifBlank { cleanText.take(200) },
                    isStrong = isStrong,
                    hasDialogue = sig?.hasDirectDialogue == true || hit.role == "Sahnede Konuşan Karakter",
                    msgIdx = idx,
                    fromExplicitTag = false
                )
            }
        }

        // Kümülatif önemi geçen yerel adayları kaydet / yükselt
        val existingCastPass1 = castMemberDao.getCastMembersForBot(botId).filter { !it.isBlacklisted }
        for (cand in aggregated.values) {
            val matchedExisting = existingCastPass1.firstOrNull { member ->
                turkishNameKey(member.name) == turkishNameKey(cand.canonicalName) ||
                    CastDetectorEngine.matchesMemberOrAlias(cand.canonicalName, cand.aliases.toList(), member)
            }
            val qualifies = cand.fromExplicitTag ||
                matchedExisting != null ||
                cand.strongHitCount >= 2 ||
                cand.mentionCount >= 3 ||
                (cand.strongHitCount >= 1 && cand.hasDirectDialogue && cand.mentionCount >= 2) ||
                (cand.strongHitCount >= 1 && cand.hasDirectDialogue && cand.role != "Yan Karakter")

            if (!qualifies) continue

            if (matchedExisting != null) {
                val existingTokens = matchedExisting.name.trim().split(WHITESPACE_SPLIT_REGEX).filter { it.isNotBlank() }
                val newTokens = cand.canonicalName.trim().split(WHITESPACE_SPLIT_REGEX).filter { it.isNotBlank() }
                if (newTokens.size in 2..3 &&
                    newTokens.size > existingTokens.size &&
                    CastDetectorEngine.isLikelyAlias(matchedExisting.name, cand.canonicalName)
                ) {
                    promoteCanonicalNameAcrossTables(
                        botId = botId,
                        existingName = matchedExisting.name,
                        newFullName = cand.canonicalName,
                        aliases = cand.aliases.toList(),
                        role = if (cand.role == "Yan Karakter") "" else cand.role,
                        note = cand.bestCueSnippet.take(160),
                        messageIndex = cand.lastMessageIndex
                    )
                } else {
                    val mergedMultiRole = CastDetectorEngine.mergeStoredAliases(
                        existingMultiRoleJson = matchedExisting.multiRoleJson,
                        newAliases = cand.aliases.toList(),
                        canonicalName = matchedExisting.name
                    )
                    val curRoleClean = CastDetectorEngine.normalizeTurkishCastRole(matchedExisting.role)
                    val upgradedRole = if ((curRoleClean.isBlank() || curRoleClean == "Yan Karakter") && cand.role != "Yan Karakter") {
                        cand.role
                    } else {
                        curRoleClean.ifBlank { "Yan Karakter" }
                    }
                    val targetCount = maxOf(matchedExisting.appearanceCount, cand.mentionCount)
                    val upgradedImp = when {
                        targetCount >= 6 -> maxOf(matchedExisting.importanceScore, 90)
                        targetCount >= 3 -> maxOf(matchedExisting.importanceScore, 80)
                        else -> maxOf(matchedExisting.importanceScore, 65)
                    }.coerceIn(0, 100)
                    castMemberDao.updateCastMember(
                        matchedExisting.copy(
                            role = upgradedRole,
                            appearanceCount = targetCount,
                            importanceScore = upgradedImp,
                            pendingUserConfirmation = if (targetCount >= 2 || cand.fromExplicitTag) false else matchedExisting.pendingUserConfirmation,
                            multiRoleJson = mergedMultiRole,
                            lastSceneContext = matchedExisting.lastSceneContext.ifBlank { cand.bestCueSnippet.take(200) }
                        )
                    )
                }
            } else {
                val computedConfidence = when {
                    cand.fromExplicitTag -> 92
                    cand.strongHitCount >= 3 || cand.mentionCount >= 4 -> 90
                    cand.strongHitCount >= 2 || cand.mentionCount >= 3 -> 82
                    else -> 76
                }
                ensureSideCharacterRegistered(
                    botId = botId,
                    rawCharacterName = cand.canonicalName,
                    role = cand.role,
                    cueSentence = cand.bestCueSnippet,
                    bot = bot,
                    confidence = computedConfidence,
                    pendingConfirmation = false,
                    aliases = cand.aliases.toList(),
                    currentMessageIndex = cand.lastMessageIndex
                )
                // Gerçek kümülatif görünme sayısını da yansıt
                val inserted = castMemberDao.findByName(botId, cand.canonicalName)
                if (inserted != null && cand.mentionCount > inserted.appearanceCount) {
                    val imp = when {
                        cand.mentionCount >= 6 -> maxOf(inserted.importanceScore, 90)
                        cand.mentionCount >= 3 -> maxOf(inserted.importanceScore, 80)
                        else -> inserted.importanceScore
                    }.coerceIn(0, 100)
                    castMemberDao.updateCastMember(
                        inserted.copy(
                            appearanceCount = cand.mentionCount,
                            importanceScore = imp,
                            pendingUserConfirmation = false
                        )
                    )
                }
            }
        }

        // ── PASS 2: Çevrimiçi Hibrit Utility AI Derin Karakter Denetimi & Zenginleştirme ──
        var usedAi = false
        var aiRemovedCount = 0
        var aiSummaryNote = ""

        if (utilityCaller != null && validMessages.isNotEmpty()) {
            try {
                val currentCastSnapshot = castMemberDao.getCastMembersForBot(botId).filter { !it.isBlacklisted }
                val localTopCandidates = aggregated.values
                    .sortedByDescending { it.mentionCount * 3 + it.strongHitCount * 2 }
                    .take(20)
                    .map { "${it.canonicalName} (${it.mentionCount}x)" }

                val digest = buildCastAuditDigest(
                    bot = bot,
                    messages = validMessages,
                    currentCast = currentCastSnapshot,
                    localCandidates = localTopCandidates
                )
                val systemPrompt = buildString {
                    appendLine("Sen Asroda'nın tüm sohbet geçmişi karakter kadrosu denetçisi ve tamir motorusun.")
                    appendLine("Sana verilen sohbetin tamamını (başlangıç, orta ve son sahneler) inceleyip eksik kalmış önemli karakterleri ekle, mevcut karakterlerin tam adını/rolünü/ilişkisini/yaşını düzelt ve yanlış eklenmiş figüran veya mekan adlarını ayıkla.")
                    appendLine("KRİTİK KURALLAR:")
                    appendLine("1. Yalnızca GERÇEK ÖZEL İSMİ olan, hikâyede doğrudan etkileşime giren, tekrar anılan veya olay örgüsü için önemli yan karakterleri \"cast_new\" dizisine al (\"is_person\": true).")
                    appendLine("2. Ana bot (${bot.aiName.ifBlank { bot.universeName }}) ve kullanıcı karakterini (${bot.userCharName.ifBlank { "Kullanıcı" }}) ASLA ekleme.")
                    appendLine("3. Tek sahnelik isimsiz figüranları (garson, taksici, polis, bekçi, koruma, şoför, kasiyer, adam, kadın), benzetmeleri ('Einstein gibi'), şehir/okul/bina/kurum adlarını ve nesneleri ASLA cast_new'e alma; mevcut kadroda yanlışlıkla yer alanları \"rejected\" dizisine yaz.")
                    appendLine("4. Türkçe çekim eklerini soyup kanonik ad yaz ('Leyla'nın' -> 'Leyla', 'Kerem'i' -> 'Kerem').")
                    appendLine("5. \"role\", \"relation\" ve \"note\" alanları KESİNLİKLE %100 DOĞAL TÜRKÇE olmalıdır (İngilizce etiket YASAK).")
                    appendLine("6. Mevcut kadroda tek adla duran karakterin tam adı/soyadı, mesleği/rolü, ilişkisi, yaşı veya kısa özelliği geçmişte geçtiyse \"cast_updates\" dizisine yaz.")
                    appendLine("SADECE geçerli tek bir JSON nesnesi döndür, başka hiçbir açıklama veya markdown ekleme:")
                    append("""{"cast_new":[{"name":"Ali Yılmaz","is_person":true,"aliases":["Komiser Ali"],"role":"Komiser","relation":"eski dost","age":34,"in_scene":true}],"cast_updates":[{"old_name":"Selin","new_name":"Selin Kaya","aliases":[],"role":"Doktor","relation":"yakın arkadaş","age":27,"note":"Kısa Türkçe özet"}],"rejected":["Galata","garson"],"summary":"Kısa Türkçe özet"}""")
                }

                val rawAi = utilityCaller(systemPrompt, digest, 950, 18_000L)
                val parsed = CastDetectorEngine.parseMicroAiCastResponse(rawAi, maxItems = 24)
                if (parsed != null) {
                    // Özet notu varsa al
                    try {
                        val cleanedRaw = rawAi.trim()
                        val s = cleanedRaw.indexOf('{')
                        val e = cleanedRaw.lastIndexOf('}')
                        if (s >= 0 && e > s) {
                            aiSummaryNote = org.json.JSONObject(cleanedRaw.substring(s, e + 1))
                                .optString("summary", "")
                                .trim()
                                .take(140)
                        }
                    } catch (_: Exception) {}

                    val sanitized = CastDetectorEngine.sanitizeMicroAiCastResponse(
                        response = parsed,
                        botName = bot.aiName.ifBlank { bot.universeName },
                        userCharName = bot.userCharName,
                        blacklist = mergedBlacklist,
                        blacklistedDbNames = dbBlacklisted
                    )
                    applyMicroAiCastExtractionResult(
                        botId = botId,
                        result = sanitized,
                        bot = bot,
                        sceneContext = validMessages.lastOrNull()?.text.orEmpty().take(200),
                        currentMessageIndex = validMessages.size
                    )

                    // AI tarafından açıkça "rejected" olarak işaretlenen SADECE otomatik ekli yanlış pozitifleri temizle
                    if (sanitized.rejected.isNotEmpty()) {
                        val postAiCast = castMemberDao.getCastMembersForBot(botId).filter { !it.isBlacklisted }
                        for (member in postAiCast) {
                            if (!member.isAutoAdded) continue // Manuel kartlara ASLA dokunma!
                            val memberKey = turkishNameKey(member.name)
                            val isRejectedByAi = memberKey in sanitized.rejected
                            // Tekrar tekrar güçlü biçimde geçen (appearanceCount >= 4) veya açık etiketten gelen gerçek karakterleri korumaya al
                            val clearlyNonPerson = CastDetectorEngine.isGenericBackgroundExtra(member.name, member.role) ||
                                CastDetectorEngine.isNonPersonPlaceOrOrganization(member.name)
                            if (isRejectedByAi && (clearlyNonPerson || member.appearanceCount <= 2)) {
                                castMemberDao.deleteCastMember(member.id)
                                emotionDao.deleteByCharacterName(botId, member.name)
                                aiRemovedCount++
                            }
                        }
                    }
                    usedAi = true
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Çevrimdışı veya sağlayıcı hatası -> Katman 1 deterministik sonuç korunur
                usedAi = false
            }
        }

        // ── PASS 3: Öz-Onarım Denetimi, Tekilleştirme, Duygu & Yaş Senkronizasyonu ──
        val cleanupReport = auditAndCleanCastForBot(botId)

        // Tüm aktif karakterlerin duygu kaydı olduğundan ve yüksek güvenli eski karakterlerin onay beklememesinden emin ol
        val afterActive = castMemberDao.getCastMembersForBot(botId).filter { !it.isBlacklisted }
        for (member in afterActive) {
            if (member.isAutoAdded && member.pendingUserConfirmation &&
                (member.appearanceCount >= 2 || member.detectionConfidence >= 75)
            ) {
                castMemberDao.updateCastMember(member.copy(pendingUserConfirmation = false))
            }
            val emo = emotionDao.getEmotionForCharacter(botId, member.name)
            if (emo == null) {
                val baseState = EmotionState.calculateBaselineEmotionState(
                    aiName = member.name,
                    personality = member.role,
                    scenario = member.description.ifBlank { member.lastSceneContext }
                )
                emotionDao.insertOrUpdate(
                    CharacterEmotionEntity(
                        botId = botId,
                        characterName = member.name,
                        emotionState = baseState.toJson()
                    )
                )
            }
        }

        if (bot.hasExplicitStoryDate && bot.storyCalendarDate.isNotBlank()) {
            updateCastMembersAgeForBot(botId, bot.storyCalendarDate)
        }

        val finalActive = castMemberDao.getCastMembersForBot(botId).filter { !it.isBlacklisted }
        val addedCount = finalActive.count { member ->
            member.id !in beforeById && turkishNameKey(member.name) !in beforeKeys
        }
        val updatedCount = finalActive.count { member ->
            val prev = beforeById[member.id] ?: return@count false
            prev.name != member.name ||
                prev.role != member.role ||
                prev.secondaryRole != member.secondaryRole ||
                prev.description != member.description ||
                prev.currentAge != member.currentAge ||
                prev.pendingUserConfirmation != member.pendingUserConfirmation
        }

        EmochiRepository.CastRecalibrationResult(
            scannedMessageCount = validMessages.size,
            addedCount = addedCount,
            updatedCount = updatedCount,
            removedFalsePositives = cleanupReport.removedFalsePositives + aiRemovedCount,
            mergedDuplicates = cleanupReport.mergedDuplicates,
            normalizedRoles = cleanupReport.normalizedTurkishRoles,
            totalActiveCastCount = finalActive.size,
            usedAi = usedAi,
            summaryNote = aiSummaryNote
        )
    }

    private fun buildCastAuditDigest(
        bot: BotEntity,
        messages: List<com.example.data.local.MessageEntity>,
        currentCast: List<CastMemberEntity>,
        localCandidates: List<String>
    ): String {
        val sb = StringBuilder()
        sb.appendLine("BOT: ${bot.aiName.ifBlank { bot.universeName }} | MOD: ${bot.mode} | KULLANICI: ${bot.userCharName.ifBlank { "Kullanıcı" }}")
        if (bot.scenario.isNotBlank()) {
            sb.appendLine("SENARYO ÖZETİ: ${bot.scenario.trim().take(420)}")
        }
        if (currentCast.isNotEmpty()) {
            val castSummary = currentCast.take(30).joinToString("; ") { m ->
                val tag = if (m.isAutoAdded) "oto" else "manuel"
                val rel = if (m.secondaryRole.isNotBlank()) "/${m.secondaryRole}" else ""
                "${m.name} [${m.role}$rel, ${m.appearanceCount}x, $tag]"
            }
            sb.appendLine("MEVCUT KADRO: $castSummary")
        }
        if (localCandidates.isNotEmpty()) {
            sb.appendLine("YEREL TARAMA ADAYLARI: ${localCandidates.joinToString(", ")}")
        }

        // Mesajları kronolojik olarak akıllı örnekle: başlangıç + orta + son sahneler (~6200 karakter bütçe)
        val total = messages.size
        val selectedIndices = linkedSetOf<Int>()
        if (total <= 40) {
            for (i in 0 until total) selectedIndices.add(i)
        } else {
            // İlk 8 mesaj (tanıtım/açılış)
            for (i in 0 until minOf(8, total)) selectedIndices.add(i)
            // Son 14 mesaj (güncel sahne)
            for (i in (total - 14).coerceAtLeast(0) until total) selectedIndices.add(i)
            // Orta aralıktan eşit aralıklı + diyalog/isim yoğunluklu 18 mesaj
            val midStart = 8
            val midEnd = (total - 14).coerceAtLeast(midStart)
            val midCount = midEnd - midStart
            if (midCount > 0) {
                val step = maxOf(1, midCount / 18)
                var i = midStart
                while (i < midEnd && selectedIndices.size < 40) {
                    selectedIndices.add(i)
                    i += step
                }
            }
        }

        sb.appendLine("SOHBET ÖZETİ (Toplam $total mesaj):")
        val maxBodyChars = 6400
        for (idx in selectedIndices.sorted()) {
            if (sb.length >= maxBodyChars) break
            val msg = messages[idx]
            val clean = com.example.util.ResponseSanitizer
                .stripAllInternalProtocolBlocks(msg.text)
                .replace(Regex("""\s+"""), " ")
                .trim()
            if (clean.isBlank() || com.example.util.UserSentimentAnalyzer.isPureOocMessage(clean)) continue
            val speaker = if (msg.role == "user") "K" else "A"
            sb.appendLine("#${idx + 1}[$speaker]: ${clean.take(240)}")
        }
        return sb.toString()
    }
}
