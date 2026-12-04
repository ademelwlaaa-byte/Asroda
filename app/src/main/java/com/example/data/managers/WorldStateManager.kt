package com.example.data.managers

import com.example.data.local.BotDao
import com.example.data.local.CastMemberEntity
import com.example.data.local.EntityRegistryDao
import com.example.data.local.EntityRelationDao
import com.example.data.local.EntityRelationEntity
import com.example.data.local.RoutineDao
import com.example.data.local.RoutineEntity
import com.example.data.local.WorldState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

data class GraphTraversalResult(
    val finalTargetName: String,
    val isComplete: Boolean,
    val pathDescriptions: List<String>,
    val visitedNodes: List<String>,
    val missingRelationStep: String? = null,
    val promptExplanation: String = ""
)

class WorldStateManager(
    private val botDao: BotDao,
    private val routineDao: RoutineDao,
    private val entityRelationDao: EntityRelationDao,
    private val entityRegistryDao: EntityRegistryDao
) {
    private val turkishLocale = Locale.forLanguageTag("tr-TR")

    private val dayNameMap = linkedMapOf(
        "pazartesi" to "Pazartesi",
        "cumartesi" to "Cumartesi",
        "çarşamba" to "Çarşamba",
        "perşembe" to "Perşembe",
        "cuma" to "Cuma",
        "salı" to "Salı",
        "pazar" to "Pazar"
    )

    /** API 24+ safe (no java.time desugaring required) Turkish day-of-week resolver. */
    fun getDayOfWeekTurkish(dateStr: String): String {
        val clean = dateStr.trim().take(10)
        if (clean.length < 10) return ""
        return try {
            val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
                isLenient = false
            }
            val parsed = sdf.parse(clean) ?: return ""
            val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { time = parsed }
            when (cal.get(Calendar.DAY_OF_WEEK)) {
                Calendar.MONDAY -> "Pazartesi"
                Calendar.TUESDAY -> "Salı"
                Calendar.WEDNESDAY -> "Çarşamba"
                Calendar.THURSDAY -> "Perşembe"
                Calendar.FRIDAY -> "Cuma"
                Calendar.SATURDAY -> "Cumartesi"
                Calendar.SUNDAY -> "Pazar"
                else -> ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    private val orderedTurkishDays = listOf(
        "Pazartesi", "Salı", "Çarşamba", "Perşembe", "Cuma", "Cumartesi", "Pazar"
    )

    /**
     * Resolves the Turkish weekday for a story turn:
     * - If an explicit storyCalendarDate ("yyyy-MM-dd") is available, uses API 24+ Calendar.
     * - Otherwise maps storyDayCounter deterministically to Monday..Sunday.
     */
    fun resolveStoryDayName(currentStoryDate: String, storyDayCounter: Long = 1L): String {
        val fromDate = getDayOfWeekTurkish(currentStoryDate)
        if (fromDate.isNotBlank()) return fromDate
        val idx = ((storyDayCounter - 1L).coerceAtLeast(0L) % 7L).toInt()
        return orderedTurkishDays[idx]
    }

    /**
     * Canonical story-day key used for routine de-duplication ("2026-11-16" or "DAY_3").
     */
    fun buildStoryDayKey(currentStoryDate: String, storyDayCounter: Long = 1L): String {
        val clean = currentStoryDate.trim().take(10)
        return if (clean.length == 10) clean else "DAY_${storyDayCounter.coerceAtLeast(1L)}"
    }

    private fun normalizeRoutineText(raw: String): String = raw
        .trim()
        .lowercase(turkishLocale)
        .replace(NON_WORD_SPACE_REGEX, " ")
        .replace(MULTI_SPACE_REGEX, " ")
        .trim()

    suspend fun getWorldState(botId: String): WorldState? = withContext(Dispatchers.IO) {
        val bot = botDao.getBotById(botId) ?: return@withContext null
        WorldState.fromJson(bot.worldAtmosphere)
    }

    suspend fun updateWorldState(botId: String, state: WorldState) = withContext(Dispatchers.IO) {
        val bot = botDao.getBotById(botId) ?: return@withContext
        botDao.insertOrUpdate(bot.copy(worldAtmosphere = state.toJson()))
    }

    suspend fun extractAndSaveRoutinesFromBotPersonality(
        botId: String,
        personality: String,
        scenario: String
    ): List<RoutineEntity> = withContext(Dispatchers.IO) {
        val combinedText = "$personality\n$scenario".trim()
        if (combinedText.isBlank()) return@withContext emptyList()

        val existingRoutines = routineDao.getRoutinesForBot(botId)
        val existingByNorm = existingRoutines.associateBy { normalizeRoutineText(it.routineDescription) }.toMutableMap()
        val extracted = mutableListOf<RoutineEntity>()
        val seenNorms = mutableSetOf<String>()

        for (pattern in ROUTINE_PATTERNS) {
            for (match in pattern.findAll(combinedText)) {
                val sentence = match.groupValues[1].trim()
                if (sentence.length < 10) continue
                val normSentence = normalizeRoutineText(sentence.take(160))
                if (normSentence.isBlank() || !seenNorms.add(normSentence)) continue

                val existing = existingByNorm[normSentence]
                    ?: routineDao.findRoutineByDescription(botId, sentence.take(160))
                if (existing != null) {
                    extracted.add(existing)
                    continue
                }

                val lower = sentence.lowercase(turkishLocale)
                val matchedDayKey = dayNameMap.keys.firstOrNull { lower.contains(it) }
                val detectedDay = matchedDayKey?.let { dayNameMap[it] }
                val frequency = when {
                    detectedDay != null || lower.contains("her hafta") -> "weekly"
                    lower.contains("her sabah") || lower.contains("sabahları") -> "morning"
                    lower.contains("her akşam") || lower.contains("akşamları") ||
                        lower.contains("her gece") || lower.contains("geceleri") -> "evening"
                    else -> "daily"
                }

                val entity = RoutineEntity(
                    botId = botId,
                    routineDescription = sentence.take(160),
                    frequency = frequency,
                    dayOfWeek = detectedDay,
                    lastMentionedStoryDate = ""
                )
                val newId = routineDao.insertRoutine(entity)
                val saved = entity.copy(id = newId)
                existingByNorm[normSentence] = saved
                extracted.add(saved)
            }
        }
        extracted
    }

    suspend fun getActiveRoutineReminder(
        botId: String,
        currentStoryDate: String,
        storyDayCounter: Long = 1L,
        sceneTimeOfDay: String = ""
    ): RoutineEntity? = withContext(Dispatchers.IO) {
        val routines = routineDao.getRoutinesForBot(botId)
        if (routines.isEmpty()) return@withContext null

        val dayKey = buildStoryDayKey(currentStoryDate, storyDayCounter)
        val todayName = resolveStoryDayName(currentStoryDate, storyDayCounter)
        val normalizedScene = sceneTimeOfDay.trim().lowercase(turkishLocale)

        val candidates = routines.filter { routine ->
            if (routine.routineDescription.isBlank()) return@filter false
            if (routine.lastMentionedStoryDate.equals(dayKey, ignoreCase = true) ||
                (currentStoryDate.isNotBlank() && routine.lastMentionedStoryDate.equals(currentStoryDate.trim(), ignoreCase = true))
            ) {
                return@filter false
            }
            val routineDay = routine.dayOfWeek?.trim()
            val dayMatches = routineDay.isNullOrBlank() ||
                routineDay.equals(todayName, ignoreCase = true)

            when (routine.frequency.trim().lowercase(turkishLocale)) {
                "weekly" -> !routineDay.isNullOrBlank() &&
                    routineDay.equals(todayName, ignoreCase = true)
                "morning" -> dayMatches && (normalizedScene.isBlank() || normalizedScene == "sabah")
                "evening" -> dayMatches && (normalizedScene.isBlank() || normalizedScene == "akşam" || normalizedScene == "gece" || normalizedScene == "gece yarısı")
                "daily" -> dayMatches
                else -> false
            }
        }

        // Prioritize day-specific (weekly) routines over generic daily routines
        candidates.firstOrNull { it.frequency.equals("weekly", ignoreCase = true) }
            ?: candidates.firstOrNull()
    }

    suspend fun markRoutineMentioned(
        routineId: Long,
        storyDate: String,
        botId: String
    ) = withContext(Dispatchers.IO) {
        val existing = routineDao.getRoutinesForBot(botId).firstOrNull { it.id == routineId } ?: return@withContext
        routineDao.updateRoutine(existing.copy(lastMentionedStoryDate = storyDate))
    }

    private fun confidenceRank(conf: String): Int = when (conf.trim().lowercase(turkishLocale)) {
        "certain", "high" -> 3
        "inferred", "medium" -> 2
        "rumor", "low" -> 1
        else -> 1
    }

    companion object {
        const val MAX_GRAPH_DEPTH = 4

        private const val WB_L = """(?<![\p{L}\p{N}])"""
        private const val WB_R = """(?![\p{L}\p{N}])"""
        private const val NAME_EXPR = """(?:(?:Dr\.|Prof\.|Bay|Bayan|Komiser|Kaptan)\s+)?[A-ZÇĞİÖŞÜ][a-zçğıöşü]{1,22}(?:\s+[A-ZÇĞİÖŞÜ][a-zçğıöşü]{1,22})?"""

        private val NON_WORD_SPACE_REGEX = Regex("""[^\p{L}\p{N}\s]""")
        private val MULTI_SPACE_REGEX = Regex("""\s+""")
        private val TRAILING_ENTITY_PUNCT_REGEX = Regex("""[?.!,;:"'()]+$""")
        private val TRAILING_REL_PUNCT_REGEX = Regex("""[?.!,;:]+$""")
        private val NICK_REGEX = Regex("""[("«]([\p{L}\s]{2,24})[)"»]""")

        private val ROUTINE_PATTERNS = listOf(
            Regex("""(?iu)([^\n.!?]*?${WB_L}her\s+(?:pazartesi|salı|çarşamba|perşembe|cuma|cumartesi|pazar)${WB_R}[^\n.!?]*[.!?]?)"""),
            Regex("""(?iu)([^\n.!?]*?${WB_L}(?:pazartesi|salı|çarşamba|perşembe|cuma|cumartesi|pazar)\s+(?:günleri|sabahları|akşamları|geceleri)${WB_R}[^\n.!?]*[.!?]?)"""),
            Regex("""(?iu)([^\n.!?]*?${WB_L}(?:her\s+sabah|sabahları|her\s+akşam|akşamları|her\s+gece|geceleri|her\s+gün|her\s+hafta|düzenli\s+olarak|alışkanlık\s+olarak)${WB_R}[^\n.!?]*[.!?]?)""")
        )

        private val POSSESSIVE_REL_PATTERN = Regex(
            """${WB_L}($NAME_EXPR)['’](?:ın|in|un|ün|nın|nin|nun|nün)\s+((?:en\s+yakın\s+|eski\s+)?(?:kardeşi|ablası|abisi|babası|annesi|ortağı|avukatı|doktoru|arkadaşı|dostu|sevgilisi|düşmanı|rakibi|patronu|asistanı|hocası|eşi|müttefiki|kılıcı))\s+($NAME_EXPR)(?:['’][a-zçğıöşü]+)?"""
        )

        private val APPOSITIVE_REL_PATTERN = Regex(
            """${WB_L}($NAME_EXPR)(?:['’][a-zçğıöşü]+)?\s+($NAME_EXPR)\s+(?:adlı\s+)?((?:eski\s+)?(?:kardeşi|ablası|abisi|babası|annesi|ortağı|avukatı|doktoru|dostu|sevgilisi|düşmanı|rakibi|patronu|asistanı|müttefiki))${WB_R}"""
        )

        private val MUTUAL_REL_PATTERN = Regex(
            """${WB_L}($NAME_EXPR)\s+ile\s+($NAME_EXPR)\s+(kardeş|ortak|dost|arkadaş|müttefik|evli|sevgili|düşman|rakip)${WB_R}"""
        )

        private val POSSESSIVE_START_REGEX = Regex(
            """${WB_L}((?:(?:Dr\.|Prof\.|Bay|Bayan|Komiser|Kaptan)\s+)?[\p{L}]{2,24}(?:\s+[\p{L}]{2,24})?)['’](?:ın|in|un|ün|nın|nin|nun|nün)\s+(.+)""",
            RegexOption.IGNORE_CASE
        )

        private val QUESTION_TAIL_REGEX = Regex(
            """(?iu)${WB_L}(?:kimdir|kimdi|kim|nedir|neydi|ne|nerede|neredeydi|hangisi|var\s+mı|ilişkisi\s+var)${WB_R}.*$"""
        )

        private val STEP_REGEX = Regex(
            """(?iu)(en\s+yakın\s+arkadaş[\p{L}]+|eski\s+(?:patron|sevgili|eş)[\p{L}]*|yaşadığı\s+yer[\p{L}]*|sahip\s+olduğu[\p{L}]*|[\p{L}]{3,})"""
        )
    }

    /**
     * Normalizes a Turkish entity surface form (e.g. "Elif'in", "Aiden'la", "Vaelor'un")
     * to a clean lowercase canonical key for graph lookup & cycle detection.
     */
    fun normalizeGraphEntity(raw: String): String {
        var s = raw.trim()
            .replace("’", "'")
            .replace("`", "'")
            .replace(TRAILING_ENTITY_PUNCT_REGEX, "")
            .trim()
        if (s.isBlank()) return ""
        val apostropheIdx = s.indexOf('\'')
        if (apostropheIdx >= 2) {
            s = s.substring(0, apostropheIdx).trim()
        }
        return s.lowercase(turkishLocale).replace(MULTI_SPACE_REGEX, " ").trim()
    }

    private fun normalizeRelationStep(raw: String): String {
        var s = raw.trim().lowercase(turkishLocale)
            .replace("’", "'")
            .replace(TRAILING_REL_PUNCT_REGEX, "")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
        // Strip Turkish genitive/possessive chain suffixes: "kardeşinin" -> "kardeşi", "ortağının" -> "ortağı"
        s = when {
            s.endsWith("larının") -> s.removeSuffix("larının") + "ları"
            s.endsWith("lerinin") -> s.removeSuffix("lerinin") + "leri"
            s.endsWith("sının") -> s.removeSuffix("sının") + "sı"
            s.endsWith("sinin") -> s.removeSuffix("sinin") + "si"
            s.endsWith("sunun") -> s.removeSuffix("sunun") + "su"
            s.endsWith("sünün") -> s.removeSuffix("sünün") + "sü"
            s.endsWith("ının") -> s.removeSuffix("ının") + "ı"
            s.endsWith("inin") -> s.removeSuffix("inin") + "i"
            s.endsWith("unun") -> s.removeSuffix("unun") + "u"
            s.endsWith("ünün") -> s.removeSuffix("ünün") + "ü"
            s.endsWith("nın") && s.length > 4 -> s.removeSuffix("nın")
            s.endsWith("nin") && s.length > 4 -> s.removeSuffix("nin")
            s.endsWith("nun") && s.length > 4 -> s.removeSuffix("nun")
            s.endsWith("nün") && s.length > 4 -> s.removeSuffix("nün")
            else -> s
        }
        return when (s.trim()) {
            "eski sevgili", "ex sevgilisi", "eski kız arkadaşı", "eski erkek arkadaşı" -> "eski sevgilisi"
            "sevgili", "kız arkadaşı", "erkek arkadaşı" -> "sevgilisi"
            "eski patron" -> "eski patronu"
            "patron" -> "patronu"
            "düşman" -> "düşmanı"
            "müttefik" -> "müttefiki"
            "dost" -> "dostu"
            "arkadaş" -> "arkadaşı"
            "kardeş" -> "kardeşi"
            "abla" -> "ablası"
            "abi", "ağabey", "ağabeyi" -> "abisi"
            "baba" -> "babası"
            "anne" -> "annesi"
            "eş", "karısı", "kocası" -> "eşi"
            "eski eş", "eski karısı", "eski kocası" -> "eski eşi"
            "yaşadığı yer", "oturduğu yer", "ikametgahı", "memleketi", "evi" -> "yaşadığı yer"
            "sahip olduğu", "sahibi", "eşyası", "silahı", "kılıcı" -> if (s.trim() == "kılıcı") "kılıcı" else "sahip olduğu"
            else -> s.trim()
        }
    }

    private fun contradictoryRelationsFor(rel: String): Set<String> = when (normalizeRelationStep(rel)) {
        "sevgilisi" -> setOf("eski sevgilisi", "düşmanı")
        "eski sevgilisi" -> setOf("sevgilisi")
        "eşi" -> setOf("eski eşi", "düşmanı")
        "eski eşi" -> setOf("eşi")
        "müttefiki", "dostu", "arkadaşı", "en yakın arkadaşı" -> setOf("düşmanı", "rakibi")
        "düşmanı" -> setOf("müttefiki", "dostu", "arkadaşı", "en yakın arkadaşı", "sevgilisi", "eşi")
        "patronu" -> setOf("eski patronu")
        "eski patronu" -> setOf("patronu")
        else -> emptySet()
    }

    private fun isExclusiveRelation(rel: String): Boolean = normalizeRelationStep(rel) in setOf(
        "sevgilisi",
        "eşi",
        "patronu",
        "yaşadığı yer",
        "annesi",
        "babası"
    )

    private fun isSymmetricRelation(rel: String): Boolean = normalizeRelationStep(rel) in setOf(
        "kardeşi",
        "eşi",
        "eski eşi",
        "sevgilisi",
        "eski sevgilisi",
        "dostu",
        "arkadaşı",
        "en yakın arkadaşı",
        "yakın dostu",
        "müttefiki",
        "düşmanı",
        "rakibi",
        "ortağı",
        "komşusu",
        "iş arkadaşı"
    )

    suspend fun getEntityRelationsForBot(botId: String): List<EntityRelationEntity> = withContext(Dispatchers.IO) {
        entityRelationDao.getRelationsForBot(botId)
    }

    suspend fun deleteEntityRelation(relationId: Long) = withContext(Dispatchers.IO) {
        entityRelationDao.deleteRelation(relationId)
    }

    /**
     * System #20: Upserts a directed (source, relationType, target) edge into the Knowledge Graph.
     * - Deduplicates normalized (source, rel, target)
     * - Resolves contradictory edges between the same pair (e.g. sevgilisi -> eski sevgilisi, müttefiki -> düşmanı)
     * - Updates exclusive single-target edges (e.g. yaşadığı yer, patronu) when newer or higher confidence
     */
    suspend fun upsertEntityRelation(
        botId: String,
        sourceName: String,
        relationType: String,
        targetName: String,
        currentMessageIndex: Int = 0,
        confidence: String = "certain"
    ): EntityRelationEntity? = withContext(Dispatchers.IO) {
        val cleanSource = sourceName.trim().replace("’", "'").substringBefore("'").trim()
        val cleanTarget = targetName.trim().replace("’", "'").substringBefore("'").trim()
        val turkishRel = com.example.data.repository.TurkishLanguageGuard.normalizeTurkishRelation(relationType)
            .ifBlank { relationType }
        val cleanRel = normalizeRelationStep(turkishRel)
        if (cleanSource.length < 2 || cleanTarget.length < 2 || cleanRel.isBlank()) return@withContext null
        if (com.example.data.repository.TurkishLanguageGuard.isEnglishDominant(cleanRel)) return@withContext null
        val normSource = normalizeGraphEntity(cleanSource)
        val normTarget = normalizeGraphEntity(cleanTarget)
        if (normSource.isBlank() || normTarget.isBlank() || normSource == normTarget) return@withContext null

        val existingRelations = entityRelationDao.getRelationsForBot(botId).toMutableList()

        // 1. Exact duplicate check (normalized)
        val exact = existingRelations.firstOrNull {
            normalizeGraphEntity(it.sourceEntityName) == normSource &&
                normalizeGraphEntity(it.targetEntityName) == normTarget &&
                normalizeRelationStep(it.relationType) == cleanRel
        }
        if (exact != null) {
            val upgraded = exact.copy(
                confidence = if (confidenceRank(confidence) >= confidenceRank(exact.confidence)) confidence else exact.confidence,
                createdAtMessageIndex = maxOf(exact.createdAtMessageIndex, currentMessageIndex)
            )
            if (upgraded != exact) {
                entityRelationDao.updateRelation(upgraded)
            }
            return@withContext upgraded
        }

        // 2. Contradictory edge between SAME (source, target) pair (e.g., sevgilisi -> eski sevgilisi / düşmanı)
        val contradictions = contradictoryRelationsFor(cleanRel)
        if (contradictions.isNotEmpty()) {
            val opposing = existingRelations.filter {
                normalizeGraphEntity(it.sourceEntityName) == normSource &&
                    normalizeGraphEntity(it.targetEntityName) == normTarget &&
                    normalizeRelationStep(it.relationType) in contradictions
            }
            if (opposing.isNotEmpty()) {
                val primary = opposing.first()
                val updated = primary.copy(
                    relationType = cleanRel,
                    confidence = confidence,
                    createdAtMessageIndex = maxOf(primary.createdAtMessageIndex, currentMessageIndex)
                )
                entityRelationDao.updateRelation(updated)
                opposing.drop(1).forEach { entityRelationDao.deleteRelation(it.id) }
                return@withContext updated
            }
        }

        // 3. Exclusive single-target relation conflict check (e.g. sevgilisi, eşi, patronu, yaşadığı yer)
        // Multi-valued relations (arkadaşı, kardeşi, müttefiki, düşmanı, ortağı) preserve multiple distinct targets
        // while traverseRelationGraph still prefers the newest / highest-confidence edge first.
        if (isExclusiveRelation(cleanRel)) {
            val conflicting = existingRelations.firstOrNull {
                normalizeGraphEntity(it.sourceEntityName) == normSource &&
                    normalizeRelationStep(it.relationType) == cleanRel
            }
            if (conflicting != null &&
                (confidenceRank(confidence) > confidenceRank(conflicting.confidence) ||
                    (confidenceRank(confidence) == confidenceRank(conflicting.confidence) &&
                        currentMessageIndex >= conflicting.createdAtMessageIndex))
            ) {
                val targetEntity = entityRegistryDao.findByName(botId, cleanTarget)
                val updated = conflicting.copy(
                    targetEntityId = targetEntity?.id ?: conflicting.targetEntityId,
                    targetEntityName = cleanTarget,
                    confidence = confidence,
                    createdAtMessageIndex = currentMessageIndex
                )
                entityRelationDao.updateRelation(updated)
                return@withContext updated
            }
        }

        val sourceEntity = entityRegistryDao.findByName(botId, cleanSource)
        val targetEntity = entityRegistryDao.findByName(botId, cleanTarget)
        val entity = EntityRelationEntity(
            botId = botId,
            sourceEntityId = sourceEntity?.id ?: 0L,
            sourceEntityName = cleanSource,
            relationType = cleanRel,
            targetEntityId = targetEntity?.id ?: 0L,
            targetEntityName = cleanTarget,
            confidence = confidence,
            createdAtMessageIndex = currentMessageIndex
        )
        val id = entityRelationDao.insertRelation(entity)
        entity.copy(id = id)
    }

    suspend fun extractAndSaveEntityRelations(
        botId: String,
        text: String,
        currentMessageIndex: Int = 0,
        defaultConfidence: String = "certain"
    ): List<EntityRelationEntity> = withContext(Dispatchers.IO) {
        if (text.isBlank()) return@withContext emptyList()

        val saved = mutableListOf<EntityRelationEntity>()

        suspend fun saveEdge(sourceName: String, relType: String, targetName: String, conf: String) {
            upsertEntityRelation(
                botId = botId,
                sourceName = sourceName,
                relationType = relType,
                targetName = targetName,
                currentMessageIndex = currentMessageIndex,
                confidence = conf
            )?.let { saved.add(it) }
        }

        // Pattern 1: "Ahmet'in kardeşi Mehmet'tir." / "Dr. Kerem'in eski patronu Leyla Aydın'dır."
        for (match in POSSESSIVE_REL_PATTERN.findAll(text)) {
            saveEdge(
                sourceName = match.groupValues[1],
                relType = match.groupValues[2],
                targetName = match.groupValues[3],
                conf = defaultConfidence
            )
        }

        // Pattern 2: "Ahmet'in Mehmet adlı kardeşi"
        for (match in APPOSITIVE_REL_PATTERN.findAll(text)) {
            saveEdge(
                sourceName = match.groupValues[1],
                relType = match.groupValues[3],
                targetName = match.groupValues[2],
                conf = defaultConfidence
            )
        }

        // Pattern 3: "Ahmet ile Mehmet kardeş" -> canonical possessive form stored in BOTH directions!
        val mutualCanonical = mapOf(
            "kardeş" to "kardeşi",
            "ortak" to "ortağı",
            "dost" to "dostu",
            "arkadaş" to "arkadaşı",
            "müttefik" to "müttefiki",
            "evli" to "eşi",
            "sevgili" to "sevgilisi",
            "düşman" to "düşmanı",
            "rakip" to "rakibi"
        )
        for (match in MUTUAL_REL_PATTERN.findAll(text)) {
            val left = match.groupValues[1]
            val right = match.groupValues[2]
            val canonicalRel = mutualCanonical[match.groupValues[3].lowercase(turkishLocale)] ?: match.groupValues[3]
            saveEdge(sourceName = left, relType = canonicalRel, targetName = right, conf = defaultConfidence)
            saveEdge(sourceName = right, relType = canonicalRel, targetName = left, conf = defaultConfidence)
        }

        saved
    }

    /**
     * Atomically renames all Knowledge Graph edges referencing [oldName] to [newName]
     * without leaving duplicate edges or self-loops. Used when a cast member is promoted
     * from single-word name ("Ali") to full name ("Ali Yılmaz").
     */
    suspend fun renameEntityInGraph(
        botId: String,
        oldName: String,
        newName: String
    ): Int = withContext(Dispatchers.IO) {
        val cleanOld = oldName.trim()
        val cleanNew = newName.trim()
        val oldNorm = normalizeGraphEntity(cleanOld)
        val newNorm = normalizeGraphEntity(cleanNew)
        if (oldNorm.isBlank() || newNorm.isBlank() || oldNorm == newNorm) return@withContext 0

        val allRelations = entityRelationDao.getRelationsForBot(botId)
        if (allRelations.isEmpty()) return@withContext 0

        val existingKeys = HashSet<String>()
        allRelations.forEach { rel ->
            val srcNorm = normalizeGraphEntity(rel.sourceEntityName)
            val tgtNorm = normalizeGraphEntity(rel.targetEntityName)
            if (srcNorm != oldNorm && tgtNorm != oldNorm) {
                existingKeys.add("$srcNorm|${normalizeRelationStep(rel.relationType)}|$tgtNorm")
            }
        }

        var updatedCount = 0
        for (rel in allRelations) {
            val srcNorm = normalizeGraphEntity(rel.sourceEntityName)
            val tgtNorm = normalizeGraphEntity(rel.targetEntityName)
            if (srcNorm != oldNorm && tgtNorm != oldNorm) continue

            val newSrc = if (srcNorm == oldNorm) cleanNew else rel.sourceEntityName
            val newTgt = if (tgtNorm == oldNorm) cleanNew else rel.targetEntityName
            val newSrcNorm = normalizeGraphEntity(newSrc)
            val newTgtNorm = normalizeGraphEntity(newTgt)
            val relKey = "$newSrcNorm|${normalizeRelationStep(rel.relationType)}|$newTgtNorm"

            if (newSrcNorm == newTgtNorm || !existingKeys.add(relKey)) {
                entityRelationDao.deleteRelation(rel.id)
            } else {
                entityRelationDao.updateRelation(
                    rel.copy(
                        sourceEntityName = newSrc,
                        targetEntityName = newTgt
                    )
                )
            }
            updatedCount++
        }
        updatedCount
    }

    suspend fun traverseRelationGraph(
        botId: String,
        startEntity: String,
        relationSteps: List<String>,
        maxDepth: Int = MAX_GRAPH_DEPTH,
        castMembers: List<CastMemberEntity> = emptyList()
    ): GraphTraversalResult? = withContext(Dispatchers.IO) {
        val boundedSteps = relationSteps.take(maxDepth.coerceIn(1, MAX_GRAPH_DEPTH))
        if (startEntity.isBlank() || boundedSteps.isEmpty()) return@withContext null
        val allRelations = entityRelationDao.getRelationsForBot(botId)
        if (allRelations.isEmpty()) return@withContext null

        val resolvedStart = resolveAliasToCanonicalEntity(startEntity, castMembers)
        val normStart = normalizeGraphEntity(resolvedStart)
        val rawNormStart = normalizeGraphEntity(startEntity)
        if (normStart.isBlank()) return@withContext null

        // Resolve canonical casing from stored relations (checking resolved canonical alias first, then raw name)
        var current = allRelations.firstOrNull {
            normalizeGraphEntity(it.sourceEntityName) == normStart
        }?.sourceEntityName
            ?: allRelations.firstOrNull {
                normalizeGraphEntity(it.targetEntityName) == normStart
            }?.targetEntityName
            ?: allRelations.firstOrNull {
                normalizeGraphEntity(it.sourceEntityName) == rawNormStart
            }?.sourceEntityName
            ?: allRelations.firstOrNull {
                normalizeGraphEntity(it.targetEntityName) == rawNormStart
            }?.targetEntityName
            ?: resolvedStart.trim()

        val visited = mutableListOf(current)
        val visitedLower = mutableSetOf(normalizeGraphEntity(current))
        val pathDescriptions = mutableListOf<String>()

        for (rawStep in boundedSteps) {
            val step = normalizeRelationStep(rawStep)
            val currentNorm = normalizeGraphEntity(current)
            val allowReverse = isSymmetricRelation(step)
            val candidates = allRelations.mapNotNull { rel ->
                if (normalizeRelationStep(rel.relationType) != step) return@mapNotNull null
                val srcNorm = normalizeGraphEntity(rel.sourceEntityName)
                val tgtNorm = normalizeGraphEntity(rel.targetEntityName)
                when {
                    srcNorm == currentNorm && !visitedLower.contains(tgtNorm) ->
                        Triple(rel, rel.targetEntityName, false)
                    allowReverse && tgtNorm == currentNorm && !visitedLower.contains(srcNorm) ->
                        Triple(rel, rel.sourceEntityName, true)
                    else -> null
                }
            }
            val bestTuple = candidates.maxWithOrNull(
                compareBy<Triple<EntityRelationEntity, String, Boolean>>(
                    { if (it.third) 0 else 1 }, // prefer direct outgoing edges
                    { confidenceRank(it.first.confidence) },
                    { it.first.createdAtMessageIndex },
                    { it.first.id }
                )
            )
            if (bestTuple == null) {
                if (pathDescriptions.isEmpty()) return@withContext null
                val explanation = "Zincirin bir kısmını buldum: ${pathDescriptions.joinToString(" -> ")}. " +
                    "Ancak $current adlı kişinin '$step' bilgisini bilmiyorum."
                return@withContext GraphTraversalResult(
                    finalTargetName = current,
                    isComplete = false,
                    pathDescriptions = pathDescriptions,
                    visitedNodes = visited,
                    missingRelationStep = step,
                    promptExplanation = explanation
                )
            }
            val (best, nextTargetName, _) = bestTuple
            pathDescriptions.add("$current --[${best.relationType}]--> $nextTargetName")
            current = nextTargetName
            visited.add(current)
            visitedLower.add(normalizeGraphEntity(current))
        }

        GraphTraversalResult(
            finalTargetName = current,
            isComplete = true,
            pathDescriptions = pathDescriptions,
            visitedNodes = visited,
            missingRelationStep = null,
            promptExplanation = "İlişki zinciri çözüldü: ${pathDescriptions.joinToString(" -> ")}."
        )
    }

    /**
     * Cycle-safe BFS shortest path finder between two entities (depth <= MAX_GRAPH_DEPTH).
     * Used when user asks "Aiden ile Vaelor'un ne ilişkisi var?".
     */
    suspend fun findShortestRelationPath(
        botId: String,
        startEntity: String,
        targetEntity: String,
        maxDepth: Int = MAX_GRAPH_DEPTH
    ): GraphTraversalResult? = withContext(Dispatchers.IO) {
        val normStart = normalizeGraphEntity(startEntity)
        val normTarget = normalizeGraphEntity(targetEntity)
        if (normStart.isBlank() || normTarget.isBlank() || normStart == normTarget) return@withContext null
        val allRelations = entityRelationDao.getRelationsForBot(botId)
        if (allRelations.isEmpty()) return@withContext null

        val canonicalStart = allRelations.firstOrNull {
            normalizeGraphEntity(it.sourceEntityName) == normStart
        }?.sourceEntityName
            ?: allRelations.firstOrNull {
                normalizeGraphEntity(it.targetEntityName) == normStart
            }?.targetEntityName
            ?: startEntity.trim()

        data class BfsNode(
            val entityName: String,
            val visitedNodes: List<String>,
            val pathDescriptions: List<String>
        )

        val queue = ArrayDeque<BfsNode>()
        val visitedGlobal = mutableSetOf(normStart)
        queue.add(BfsNode(canonicalStart, listOf(canonicalStart), emptyList()))
        val depthLimit = maxDepth.coerceIn(1, MAX_GRAPH_DEPTH)

        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.pathDescriptions.size >= depthLimit) continue
            val currentNorm = normalizeGraphEntity(node.entityName)
            val neighbors = allRelations.mapNotNull { rel ->
                val srcNorm = normalizeGraphEntity(rel.sourceEntityName)
                val tgtNorm = normalizeGraphEntity(rel.targetEntityName)
                when {
                    srcNorm == currentNorm -> Triple(rel, rel.targetEntityName, false)
                    tgtNorm == currentNorm && isSymmetricRelation(rel.relationType) -> Triple(rel, rel.sourceEntityName, true)
                    else -> null
                }
            }.sortedWith(
                compareByDescending<Triple<EntityRelationEntity, String, Boolean>> { !it.third }
                    .thenByDescending { confidenceRank(it.first.confidence) }
                    .thenByDescending { it.first.createdAtMessageIndex }
            )

            for ((edge, nextName, _) in neighbors) {
                val nextNorm = normalizeGraphEntity(nextName)
                val nextPaths = node.pathDescriptions + "${node.entityName} --[${edge.relationType}]--> $nextName"
                val nextVisited = node.visitedNodes + nextName
                if (nextNorm == normTarget) {
                    return@withContext GraphTraversalResult(
                        finalTargetName = nextName,
                        isComplete = true,
                        pathDescriptions = nextPaths,
                        visitedNodes = nextVisited,
                        missingRelationStep = null,
                        promptExplanation = "İlişki zinciri çözüldü: ${nextPaths.joinToString(" -> ")}."
                    )
                }
                if (visitedGlobal.add(nextNorm)) {
                    queue.add(BfsNode(nextName, nextVisited, nextPaths))
                }
            }
        }
        null
    }

    private fun resolveAliasToCanonicalEntity(
        rawStart: String,
        castMembers: List<CastMemberEntity>
    ): String {
        val norm = normalizeGraphEntity(rawStart)
        if (norm.isBlank() || castMembers.isEmpty()) return rawStart.trim()
        for (member in castMembers) {
            val memberNorm = normalizeGraphEntity(member.name)
            if (memberNorm == norm) return member.name
            val firstWord = memberNorm.substringBefore(" ")
            if (firstWord.length >= 3 && firstWord == norm) return member.name
            // Check persisted multiRoleJson "alias:..." entries (e.g. "Kızıl Ajan" -> "Natasha Romanoff")
            val storedAliases = com.example.data.repository.CastDetectorEngine.extractStoredAliases(member.multiRoleJson)
            if (storedAliases.any { normalizeGraphEntity(it) == norm }) {
                return member.name
            }
            // Also check parenthesized/quoted nicknames inside member.description
            val descAliasMatch = NICK_REGEX.findAll(member.description)
                .any { normalizeGraphEntity(it.groupValues[1]) == norm }
            if (descAliasMatch) return member.name
        }
        return rawStart.trim()
    }

    private fun containsWholeEntityToken(haystackLower: String, entityNorm: String): Boolean {
        if (entityNorm.length < 2) return false
        var idx = haystackLower.indexOf(entityNorm)
        while (idx >= 0) {
            val leftOk = idx == 0 || !haystackLower[idx - 1].isLetterOrDigit()
            val afterIdx = idx + entityNorm.length
            val rightOk = if (entityNorm.length <= 3) {
                afterIdx >= haystackLower.length || !haystackLower[afterIdx].isLetterOrDigit()
            } else {
                true
            }
            if (leftOk && rightOk) return true
            idx = haystackLower.indexOf(entityNorm, idx + entityNorm.length)
        }
        return false
    }

    suspend fun detectAndResolveGraphQuery(
        botId: String,
        query: String,
        castMembers: List<CastMemberEntity> = emptyList()
    ): GraphTraversalResult? = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return@withContext null

        val allRelations = entityRelationDao.getRelationsForBot(botId)
        if (allRelations.isEmpty()) return@withContext null

        // 1. Possessive chain query: "Aiden'ın kardeşinin eski patronu kimdi?" / "elif'in ablası kim?"
        val startMatch = POSSESSIVE_START_REGEX.find(trimmed)
        if (startMatch != null) {
            val rawStart = startMatch.groupValues[1].trim()
            val startEntity = resolveAliasToCanonicalEntity(rawStart, castMembers)
            val remainder = startMatch.groupValues[2]
                .replace(QUESTION_TAIL_REGEX, "")
                .replace(TRAILING_REL_PUNCT_REGEX, "")
                .trim()
            if (remainder.isNotBlank()) {
                val steps = mutableListOf<String>()
                for (m in STEP_REGEX.findAll(remainder)) {
                    val token = normalizeRelationStep(m.value)
                    if (token.isNotBlank() && token !in setOf("ve", "ile", "bir", "bu", "şu", "o", "mi", "mı", "mu", "mü", "hakkında", "acaba", "peki")) {
                        steps.add(token)
                    }
                }
                if (steps.isNotEmpty()) {
                    val direct = traverseRelationGraph(
                        botId = botId,
                        startEntity = startEntity,
                        relationSteps = steps.take(MAX_GRAPH_DEPTH),
                        castMembers = castMembers
                    )
                    if (direct != null) return@withContext direct
                }
            }
        }

        // 2. General two-entity relation query: "Aiden ile Vaelor'un ne ilişkisi var?" (also supports stored cast aliases)
        val queryNorm = trimmed.lowercase(turkishLocale)
        val knownNodes = (allRelations.map { it.sourceEntityName } + allRelations.map { it.targetEntityName })
            .distinctBy { normalizeGraphEntity(it) }
        val mentionedNodes = mutableListOf<String>()
        val mentionedNorms = mutableSetOf<String>()
        for (node in knownNodes) {
            val norm = normalizeGraphEntity(node)
            if (containsWholeEntityToken(queryNorm, norm) && mentionedNorms.add(norm)) {
                mentionedNodes.add(node)
            }
        }
        // Also resolve cast aliases mentioned in query (e.g. "Kızıl Ajan" -> "Natasha Romanoff")
        if (mentionedNodes.size < 2 && castMembers.isNotEmpty()) {
            val knownByNorm = knownNodes.associateBy { normalizeGraphEntity(it) }
            for (member in castMembers) {
                val canonNorm = normalizeGraphEntity(member.name)
                val graphNode = knownByNorm[canonNorm] ?: continue
                if (canonNorm in mentionedNorms) continue
                val aliases = com.example.data.repository.CastDetectorEngine.extractStoredAliases(member.multiRoleJson)
                if (aliases.any { containsWholeEntityToken(queryNorm, normalizeGraphEntity(it)) }) {
                    mentionedNorms.add(canonNorm)
                    mentionedNodes.add(graphNode)
                }
            }
        }
        if (mentionedNodes.size >= 2 &&
            (queryNorm.contains("ilişki") || queryNorm.contains("kim") || queryNorm.contains("bağ") || queryNorm.contains("ne"))
        ) {
            val pathForward = findShortestRelationPath(botId, mentionedNodes[0], mentionedNodes[1])
            if (pathForward != null) return@withContext pathForward
            val pathReverse = findShortestRelationPath(botId, mentionedNodes[1], mentionedNodes[0])
            if (pathReverse != null) return@withContext pathReverse
        }

        null
    }
}
