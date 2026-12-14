package com.example.data.managers

import android.content.Context
import androidx.room.withTransaction
import com.example.data.local.AppDatabase
import com.example.data.local.BotEntity
import com.example.data.local.BotLorebookLinkEntity
import com.example.data.local.CastMemberEntity
import com.example.data.local.CharacterEmotionEntity
import com.example.data.local.EmotionState
import com.example.data.local.LorebookEntity
import com.example.data.local.LorebookEntryEntity
import com.example.data.local.MemoryEventEntity
import com.example.data.local.MemoryFactEntity
import com.example.data.local.MessageEntity
import com.example.data.local.MessageVersionEntity
import com.example.data.local.SensitiveTriggerEntity
import com.example.data.local.TurnRollbackSnapshotEntity
import com.example.data.local.WorldState
import com.example.data.repository.BaselineEmotionEngine
import com.example.data.repository.EmochiRepository
import com.example.data.repository.KeyCharacter
import com.example.data.repository.TimePerceptionEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Faz 2 — Bot yaşam döngüsü, Lorebook CRUD, yıldızlı/tepki mesajları, yanıt sürüm geçişi,
 * paralel sohbet dallanması, atomik tur geri alma (`TurnRollbackSnapshot`) ve geri sarma (`rewindToMessage`)
 * sorumluluklarının tek merkezi.
 *
 * Single Source of Truth: [activeTurnBaselineMap] bu sınıfa aittir.
 */
class BotLifecycleAndRollbackManager(
    private val db: AppDatabase,
    private val context: Context?,
    private val lorebookManager: LorebookManager,
    private val utilityAiCoordinator: UtilityAiCoordinator,
    private val parseKeyCharacters: (String) -> List<KeyCharacter>,
    private val serializeKeyCharacters: (List<KeyCharacter>) -> String,
    private val extractAndSaveRoutinesFromBotPersonality: suspend (botId: String, personality: String, scenario: String) -> Unit,
    private val ensureKeyCharacterMirroredAsCastMember: suspend (botId: String, keyChar: KeyCharacter) -> Unit,
    private val updateCastMembersAgeForBot: suspend (botId: String, currentStoryCalendarDateStr: String) -> Unit,
    private val persistBaselineTriggersInTx: suspend (botId: String, triggers: List<SensitiveTriggerEntity>) -> Unit,
    private val getStoredBaselineResult: (BotEntity) -> BaselineEmotionEngine.BaselineAnalysisResult,
    private val buildInputHash: (
        aiName: String,
        personality: String,
        scenario: String,
        userCharName: String,
        userCharDesc: String,
        mode: String,
        universeName: String,
        keyCharactersJson: String
    ) -> String,
    private val buildUpdatedBotFromBaseline: (
        bot: BotEntity,
        result: BaselineEmotionEngine.BaselineAnalysisResult,
        newHash: String,
        userEditedFields: Set<String>
    ) -> BotEntity,
    private val onClearBotRuntimeCaches: (botId: String, clearPersistedSummary: Boolean) -> Unit,
    private val onClearTurnRollbackCaches: (botId: String) -> Unit,
    private val onClearCloneCaches: (botId: String) -> Unit,
    private val invalidateMemoryCaches: (botId: String) -> Unit,
    private val autoBackupToStorage: () -> Unit
) {
    private val botDao = db.botDao()
    private val messageDao = db.messageDao()
    private val fragmentDao = db.memoryFragmentDao()
    private val emotionDao = db.characterEmotionDao()
    private val affectionEventDao = db.affectionEventDao()
    private val promptViolationLogDao = db.promptViolationLogDao()
    private val memoryFactDao = db.memoryFactDao()
    private val memoryEventDao = db.memoryEventDao()
    private val entityRegistryDao = db.entityRegistryDao()
    private val memoryCheckpointDao = db.memoryCheckpointDao()
    private val castMemberDao = db.castMemberDao()
    private val emotionHistoryDao = db.emotionHistoryDao()
    private val selfCheckFailureLogDao = db.selfCheckFailureLogDao()
    private val sensitiveTriggerDao = db.sensitiveTriggerDao()
    private val pendingReappraisalDao = db.pendingReappraisalDao()
    private val entityRelationDao = db.entityRelationDao()
    private val routineDao = db.routineDao()
    private val archivedMemoryDao = db.archivedMemoryDao()
    private val lorebookDao = db.lorebookDao()
    private val turnRollbackSnapshotDao = db.turnRollbackSnapshotDao()
    private val messageVersionDao = db.messageVersionDao()

    private data class TurnPreBaseline(
        val botId: String,
        val messageId: String,
        val userMessageId: String,
        val startedAt: Long,
        val preFactIds: Set<Long>,
        val preActiveFactMap: Map<Long, MemoryFactEntity>,
        val preEventIds: Set<Long>,
        val preActiveEventMap: Map<Long, MemoryEventEntity>,
        val preFragmentIds: Set<Long>,
        val preMilestoneIds: Set<String>,
        val preRelationIds: Set<Long>,
        val preCastIds: Set<Long>,
        val preArchiveIds: Set<Long>,
        val preEmotionHistoryIds: Set<Long>,
        val preAffectionEventIds: Set<Long>
    )

    private val activeTurnBaselineMap = ConcurrentHashMap<String, TurnPreBaseline>()

    fun resolveOpeningText(bot: BotEntity): String =
        bot.openingMessage.ifBlank {
            if (bot.mode == "universe") {
                "*Sahne başlar. Çevre sakin ve atmosferik bir havaya bürünmüştür.*\n\n\"Hikayemize nereden başlamak istersin?\""
            } else {
                "Merhaba! Seni seve seve dinliyorum, ne hakkında konuşmak istersin?"
            }
        }

    // ── Bot CRUD & Templates ──────────────────────────────────────────────────

    suspend fun saveBot(bot: BotEntity) {
        val safeBot = if (EmochiRepository.isBotPublishable(bot)) bot else bot.copy(isPublic = false)
        val previousBot = try { botDao.getBotById(safeBot.id) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
        botDao.insertOrUpdate(safeBot)
        if (previousBot != null && previousBot.chatBgUrl.isNotBlank() && previousBot.chatBgUrl != safeBot.chatBgUrl) {
            context?.let { ctx ->
                val stillReferencedByOtherBot = try {
                    botDao.getAllBotsList().any { it.id != safeBot.id && it.chatBgUrl == previousBot.chatBgUrl }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    true
                }
                if (!stillReferencedByOtherBot) {
                    com.example.util.ImageStorageManager.deleteLocalBackgroundIfOwned(ctx, previousBot.chatBgUrl)
                }
            }
        }
        try {
            extractAndSaveRoutinesFromBotPersonality(safeBot.id, safeBot.aiPersonality, safeBot.scenario)
        } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
        try {
            val keyChars = parseKeyCharacters(safeBot.keyCharactersJson)
            for (kc in keyChars) {
                if (!kc.id.startsWith("auto_")) {
                    ensureKeyCharacterMirroredAsCastMember(safeBot.id, kc)
                }
            }
        } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
        autoBackupToStorage()
    }

    suspend fun createBotAtomic(
        bot: BotEntity,
        baselineTriggers: List<SensitiveTriggerEntity> = emptyList(),
        createOpeningMessage: Boolean = true
    ): BotEntity = withContext(Dispatchers.IO) {
        val safeBot = if (EmochiRepository.isBotPublishable(bot)) bot else bot.copy(isPublic = false)
        db.withTransaction {
            botDao.insertOrUpdate(safeBot)

            if (baselineTriggers.isNotEmpty()) {
                persistBaselineTriggersInTx(safeBot.id, baselineTriggers)
            }

            try {
                extractAndSaveRoutinesFromBotPersonality(safeBot.id, safeBot.aiPersonality, safeBot.scenario)
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}

            try {
                val keyChars = parseKeyCharacters(safeBot.keyCharactersJson)
                for (kc in keyChars) {
                    if (!kc.id.startsWith("auto_")) {
                        ensureKeyCharacterMirroredAsCastMember(safeBot.id, kc)
                    }
                }
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}

            if (createOpeningMessage) {
                val existingMsgs = messageDao.getMessagesForBotList(safeBot.id)
                if (existingMsgs.isEmpty()) {
                    val openingText = resolveOpeningText(safeBot)
                    messageDao.insertMessage(
                        MessageEntity(
                            id = UUID.randomUUID().toString(),
                            botId = safeBot.id,
                            role = "assistant",
                            text = openingText,
                            timestamp = System.currentTimeMillis()
                        )
                    )
                }
            }
        }
        invalidateMemoryCaches(safeBot.id)
        autoBackupToStorage()
        safeBot
    }

    fun prepareBotFromTemplate(
        preset: BotEntity,
        targetId: String? = null
    ): Pair<BotEntity, List<SensitiveTriggerEntity>> {
        val resolvedId = targetId?.takeIf { it.isNotBlank() } ?: if (
            preset.id == "preset_aiden_mcu_cosmic" ||
            (preset.id.isNotBlank() && !preset.id.startsWith("preset_"))
        ) {
            preset.id
        } else {
            UUID.randomUUID().toString()
        }
        val now = System.currentTimeMillis()
        val draftBot = preset.copy(
            id = resolvedId,
            isPublic = false,
            isTemplate = false,
            totalPromptTokens = 0L,
            totalCandidateTokens = 0L,
            needsSummarization = false,
            storyNotes = "",
            memoryNotes = "",
            storyCalendarDate = if (preset.hasExplicitStoryDate) preset.storyCalendarDate else "",
            storyDayCounter = preset.storyDayCounter.coerceAtLeast(1L),
            updatedAt = now
        )
        val baselineResult = getStoredBaselineResult(draftBot)
        val inputHash = buildInputHash(
            draftBot.aiName,
            draftBot.aiPersonality,
            draftBot.scenario,
            draftBot.userCharName,
            draftBot.userCharDesc,
            draftBot.mode,
            draftBot.universeName,
            draftBot.keyCharactersJson
        )
        val enrichedBot = buildUpdatedBotFromBaseline(
            draftBot,
            baselineResult,
            inputHash,
            emptySet()
        ).copy(
            isPublic = false,
            isTemplate = false,
            storyCalendarDate = if (preset.hasExplicitStoryDate) preset.storyCalendarDate else "",
            storyDayCounter = preset.storyDayCounter.coerceAtLeast(1L),
            updatedAt = now
        )
        val anchoredTriggers = baselineResult.sensitiveTriggers.map { it.copy(botId = resolvedId) }
        return enrichedBot to anchoredTriggers
    }

    suspend fun createBotFromTemplateAtomic(
        preset: BotEntity,
        targetId: String? = null
    ): BotEntity {
        val (enrichedBot, triggers) = prepareBotFromTemplate(preset, targetId)
        com.example.util.AppFeatureFlags.markTemplateOriginBot(enrichedBot.id)
        return createBotAtomic(
            bot = enrichedBot,
            baselineTriggers = triggers,
            createOpeningMessage = true
        )
    }

    suspend fun getUnifiedCastMembers(botId: String): List<CastMemberEntity> {
        val bot = botDao.getBotById(botId)
        if (bot != null) {
            val keyChars = parseKeyCharacters(bot.keyCharactersJson)
            for (kc in keyChars) {
                if (!kc.id.startsWith("auto_")) {
                    ensureKeyCharacterMirroredAsCastMember(botId, kc)
                }
            }
        }
        return castMemberDao.getCastMembersForBot(botId)
    }

    suspend fun cloneBot(sourceBotId: String): BotEntity? {
        val original = botDao.getBotById(sourceBotId) ?: return null
        val newBotId = UUID.randomUUID().toString()
        val sourcePublishable = EmochiRepository.isBotPublishable(original)
        if (!sourcePublishable) {
            com.example.util.AppFeatureFlags.markTemplateOriginBot(newBotId)
        }

        val allKeyChars = parseKeyCharacters(original.keyCharactersJson)
        val manualKeyChars = allKeyChars.filterNot { it.id.startsWith("auto_") }
        val newKeyCharactersJson = serializeKeyCharacters(manualKeyChars)

        val calculatedBaseline = getStoredBaselineResult(original).baselineEmotionState.toJson()

        val birthAge = if (original.initialAge > 0) original.initialAge else original.currentAge.coerceAtLeast(1)
        val clonedCalendarDate = if (original.hasExplicitStoryDate) original.storyCalendarDate else ""
        val clonedBot = original.copy(
            id = newBotId,
            aiName = original.aiName,
            isPublic = if (sourcePublishable) original.isPublic else false,
            isTemplate = false,
            keyCharactersJson = newKeyCharactersJson,
            pinnedMemory = "",
            storyNotes = "",
            memoryNotes = "",
            totalPromptTokens = 0L,
            totalCandidateTokens = 0L,
            needsSummarization = false,
            emotionState = calculatedBaseline,
            previousEmotionState = calculatedBaseline,
            worldAtmosphere = "",
            sceneTime = "",
            storyCalendarDate = clonedCalendarDate,
            storyDayCounter = 1L,
            currentAge = birthAge,
            lastMessageTimestamp = System.currentTimeMillis(),
            lastTimeMismatchCorrectionNote = "",
            updatedAt = System.currentTimeMillis()
        )

        db.withTransaction {
            botDao.insertOrUpdate(clonedBot)

            try {
                val existingCast = castMemberDao.getCastMembersForBot(sourceBotId)
                val manualCast = existingCast.filter { !it.isAutoAdded }
                for (cm in manualCast) {
                    castMemberDao.insertCastMember(
                        cm.copy(
                            id = 0L,
                            botId = newBotId,
                            affectionScore = 50,
                            relationshipState = "Tanıdık",
                            firstAppearedAt = System.currentTimeMillis(),
                            appearanceCount = 1,
                            consecutivePositiveCount = 0,
                            dailyAffectionGain = 0,
                            lastGainResetDate = "",
                            peakAffectionScore = 50,
                            recoveryLockUntilMessageCount = 0,
                            currentAge = if (cm.initialAge > 0) cm.initialAge else cm.currentAge
                        )
                    )
                }
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}

            try {
                val existingRoutines = routineDao.getRoutinesForBot(sourceBotId)
                if (existingRoutines.isNotEmpty()) {
                    val clonedRoutines = existingRoutines.map { routine ->
                        routine.copy(
                            id = 0L,
                            botId = newBotId,
                            lastMentionedStoryDate = ""
                        )
                    }
                    routineDao.insertRoutines(clonedRoutines)
                } else {
                    extractAndSaveRoutinesFromBotPersonality(newBotId, clonedBot.aiPersonality, clonedBot.scenario)
                }
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}

            try {
                val existingTriggers = sensitiveTriggerDao.getTriggersForBot(sourceBotId)
                for (trigger in existingTriggers) {
                    sensitiveTriggerDao.insertOrUpdate(
                        trigger.copy(
                            id = 0L,
                            botId = newBotId,
                            recentTriggerCount = 0
                        )
                    )
                }
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}

            try {
                val linkedIds = lorebookDao.getLinkedLorebookIds(sourceBotId)
                for (lid in linkedIds) {
                    lorebookDao.linkBotToLorebook(
                        BotLorebookLinkEntity(botId = newBotId, lorebookId = lid)
                    )
                }
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}

            val openingText = resolveOpeningText(clonedBot)
            val openingMsg = MessageEntity(
                id = UUID.randomUUID().toString(),
                botId = newBotId,
                role = "assistant",
                text = openingText,
                timestamp = System.currentTimeMillis()
            )
            messageDao.insertMessage(openingMsg)
        }

        onClearCloneCaches(newBotId)
        invalidateMemoryCaches(newBotId)
        autoBackupToStorage()
        return clonedBot
    }

    // ── Lorebook CRUD Delegations ─────────────────────────────────────────────

    fun getAllLorebooksFlow() = lorebookDao.getAllLorebooksFlow()

    fun getEntriesForLorebookFlow(lorebookId: String) = lorebookDao.getEntriesForLorebookFlow(lorebookId)

    fun getLinkedLorebookIdsFlow(botId: String) = lorebookDao.getLinkedLorebookIdsFlow(botId)

    suspend fun getEntriesForLorebook(lorebookId: String) = lorebookDao.getEntriesForLorebook(lorebookId)

    suspend fun upsertLorebook(lorebook: LorebookEntity) {
        lorebookDao.upsertLorebook(lorebook.copy(updatedAt = System.currentTimeMillis()))
        autoBackupToStorage()
    }

    suspend fun deleteLorebook(lorebookId: String) {
        db.withTransaction {
            lorebookDao.deleteLinksForLorebook(lorebookId)
            lorebookDao.deleteEntriesForLorebook(lorebookId)
            lorebookDao.deleteLorebookById(lorebookId)
        }
        autoBackupToStorage()
    }

    suspend fun upsertLorebookEntry(entry: LorebookEntryEntity) {
        lorebookDao.upsertEntry(entry.copy(updatedAt = System.currentTimeMillis()))
        lorebookDao.getLorebookById(entry.lorebookId)?.let { lb ->
            lorebookDao.upsertLorebook(lb.copy(updatedAt = System.currentTimeMillis()))
        }
        autoBackupToStorage()
    }

    suspend fun deleteLorebookEntry(entryId: String) {
        lorebookDao.deleteEntryById(entryId)
        autoBackupToStorage()
    }

    suspend fun setLorebookLinkedToBot(botId: String, lorebookId: String, linked: Boolean) {
        if (linked) {
            lorebookDao.linkBotToLorebook(
                BotLorebookLinkEntity(botId = botId, lorebookId = lorebookId)
            )
        } else {
            lorebookDao.unlinkBotFromLorebook(botId, lorebookId)
        }
        autoBackupToStorage()
    }

    suspend fun exportLorebookToJson(lorebookId: String): String? {
        val lb = lorebookDao.getLorebookById(lorebookId) ?: return null
        val entries = lorebookDao.getEntriesForLorebook(lorebookId)
        return LorebookManager.exportLorebookJson(lb, entries)
    }

    suspend fun importLorebookFromJson(rawJson: String, linkToBotId: String? = null): LorebookEntity {
        val bundle = LorebookManager.importLorebookJson(rawJson)
        val saved = lorebookManager.saveImportedBundle(bundle, linkToBotId)
        autoBackupToStorage()
        return saved
    }

    suspend fun installNevermoreStarterLorebook(linkToBotId: String? = null): LorebookEntity {
        val existing = lorebookDao.getAllLorebooks().firstOrNull {
            it.name.equals("Nevermore & Blackwood Mirası", ignoreCase = true)
        }
        if (existing != null) {
            if (!linkToBotId.isNullOrBlank()) {
                lorebookDao.linkBotToLorebook(
                    BotLorebookLinkEntity(botId = linkToBotId, lorebookId = existing.id)
                )
            }
            return existing
        }
        val bundle = LorebookManager.createNevermoreStarterPack()
        val saved = lorebookManager.saveImportedBundle(bundle, linkToBotId)
        autoBackupToStorage()
        return saved
    }

    suspend fun backfillAidenPresetCharactersIfEmpty(botId: String): Boolean {
        val bot = botDao.getBotById(botId) ?: return false
        val existingChars = parseKeyCharacters(bot.keyCharactersJson)
        if (existingChars.isNotEmpty()) return false

        val matchedPreset = (com.example.ui.screens.getAidenPresetsList(false) +
            com.example.ui.screens.getAidenPresetsList(true)).firstOrNull { preset ->
            preset.keyCharactersJson.isNotBlank() &&
                preset.keyCharactersJson != "[]" && (
                    bot.universeName.equals(preset.universeName, ignoreCase = true) ||
                        bot.aiName.equals(preset.aiName, ignoreCase = true) ||
                        (preset.pinnedMemory.isNotBlank() && bot.pinnedMemory == preset.pinnedMemory)
                    )
        } ?: return false

        val presetChars = parseKeyCharacters(matchedPreset.keyCharactersJson)
        if (presetChars.isEmpty()) return false

        botDao.insertOrUpdate(bot.copy(keyCharactersJson = matchedPreset.keyCharactersJson))
        for (kc in presetChars) {
            try {
                ensureKeyCharacterMirroredAsCastMember(bot.id, kc)
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
        }
        return true
    }

    suspend fun deleteBot(id: String) {
        utilityAiCoordinator.invalidateBot(id)
        val existingBot = try { botDao.getBotById(id) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
        onClearBotRuntimeCaches(id, true)
        activeTurnBaselineMap.entries.removeIf { it.value.botId == id }
        db.withTransaction {
            messageDao.deleteMessagesForBot(id)
            emotionDao.deleteEmotionsForBot(id)
            fragmentDao.deleteFragmentsForBot(id)
            memoryFactDao.deleteAllFactsForBot(id)
            memoryEventDao.deleteAllEventsForBot(id)
            memoryCheckpointDao.deleteCheckpointsForBot(id)
            castMemberDao.getCastMembersForBot(id).forEach { castMemberDao.deleteCastMember(it.id) }
            sensitiveTriggerDao.deleteTriggersForBot(id)
            routineDao.deleteRoutinesForBot(id)
            entityRelationDao.getRelationsForBot(id).forEach { entityRelationDao.deleteRelation(it.id) }
            entityRegistryDao.getEntitiesForBot(id).forEach { entityRegistryDao.deleteEntity(it.id) }
            db.milestoneDao().deleteMilestonesForBot(id)
            pendingReappraisalDao.deleteForBot(id)
            emotionHistoryDao.deleteHistoryForBot(id)
            db.affectionEventDao().deleteEventsForBot(id)
            db.storyProgressDao().deleteForBot(id)
            lorebookDao.deleteLinksForBot(id)
            turnRollbackSnapshotDao.deleteForBot(id)
            messageVersionDao.deleteVersionsForBot(id)
            db.openHelper.writableDatabase.execSQL("DELETE FROM archived_memories WHERE botId = ?", arrayOf(id))
            val allOtherBots = botDao.getAllBotsList().filter { it.id != id }
            for (other in allOtherBots) {
                if (other.parentBotId == id || other.rootBotId == id) {
                    val newRootId = if (other.rootBotId == id) other.id else other.rootBotId
                    val newParentId = if (other.parentBotId == id) "" else other.parentBotId
                    botDao.insertOrUpdate(
                        other.copy(
                            parentBotId = newParentId,
                            rootBotId = newRootId,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                }
            }
            botDao.deleteBotById(id)
        }
        com.example.util.DynamicDifficultyCalibrator.clearLastCalibrationReason(id)
        invalidateMemoryCaches(id)
        context?.let { ctx ->
            com.example.util.ChatDraftStore.clearDraft(ctx, id)
            com.example.util.BotScratchpadStore.clearNote(ctx, id)
            com.example.util.BotDirectorNoteStore.clearRule(ctx, id)
            com.example.util.SceneImageGenerator.deleteSceneImagesForBot(ctx, id)
            val bgUrl = existingBot?.chatBgUrl
            if (!bgUrl.isNullOrBlank()) {
                val stillReferencedByOtherBot = try {
                    botDao.getAllBotsList().any { it.id != id && it.chatBgUrl == bgUrl }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    true
                }
                if (!stillReferencedByOtherBot) {
                    com.example.util.ImageStorageManager.deleteLocalBackgroundIfOwned(ctx, bgUrl)
                }
            }
        }
        autoBackupToStorage()
    }

    suspend fun resetBotMemoryAndEmotion(botId: String) {
        onClearBotRuntimeCaches(botId, false)
        activeTurnBaselineMap.entries.removeIf { it.value.botId == botId }
        db.withTransaction {
            emotionDao.deleteEmotionsForBot(botId)
            fragmentDao.deleteFragmentsForBot(botId)
            memoryFactDao.deleteAllFactsForBot(botId)
            memoryEventDao.deleteAllEventsForBot(botId)
            memoryCheckpointDao.deleteCheckpointsForBot(botId)
            entityRelationDao.getRelationsForBot(botId).forEach { entityRelationDao.deleteRelation(it.id) }
            entityRegistryDao.getEntitiesForBot(botId).forEach { entityRegistryDao.deleteEntity(it.id) }
            db.milestoneDao().deleteMilestonesForBot(botId)
            pendingReappraisalDao.deleteForBot(botId)
            emotionHistoryDao.deleteHistoryForBot(botId)
            db.affectionEventDao().deleteEventsForBot(botId)
            routineDao.deleteRoutinesForBot(botId)
            turnRollbackSnapshotDao.deleteForBot(botId)
            db.openHelper.writableDatabase.execSQL("DELETE FROM archived_memories WHERE botId = ?", arrayOf(botId))

            castMemberDao.getCastMembersForBot(botId).forEach { cm ->
                if (cm.isAutoAdded) {
                    castMemberDao.deleteCastMember(cm.id)
                } else {
                    castMemberDao.updateCastMember(
                        cm.copy(
                            affectionScore = 50,
                            relationshipState = "Tanıdık"
                        )
                    )
                }
            }
            sensitiveTriggerDao.getTriggersForBot(botId).forEach { tr ->
                if (tr.recentTriggerCount != 0) {
                    sensitiveTriggerDao.insertOrUpdate(tr.copy(recentTriggerCount = 0))
                }
            }

            val bot = botDao.getBotById(botId) ?: return@withTransaction
            val storedBaseline = if (bot.baselineEmotionAnalysisJson.isNotBlank()) {
                try {
                    getStoredBaselineResult(bot).baselineEmotionState.toJson()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
            val calculatedBaseline = storedBaseline ?: EmotionState.calculateBaselineEmotionState(
                aiName = bot.aiName,
                personality = bot.aiPersonality,
                scenario = bot.scenario,
                userCharName = bot.userCharName,
                userCharDesc = bot.userCharDesc
            ).toJson()

            val updatedBot = bot.copy(
                emotionState = calculatedBaseline,
                previousEmotionState = calculatedBaseline,
                worldAtmosphere = "",
                sceneTime = "",
                lastTimeMismatchCorrectionNote = "",
                storyNotes = "",
                memoryNotes = "",
                pinnedMemory = "",
                storyDayCounter = 1L,
                currentAge = bot.initialAge,
                storyCalendarDate = if (bot.hasExplicitStoryDate) bot.storyCalendarDate else "",
                needsSummarization = false,
                updatedAt = System.currentTimeMillis()
            )
            botDao.insertOrUpdate(updatedBot)
        }
        invalidateMemoryCaches(botId)
    }

    // ── Messages, Starred & Reactions ─────────────────────────────────────────

    suspend fun saveMessage(msg: MessageEntity) {
        val sanitizedMsg = if (msg.role == "assistant") {
            msg.copy(text = com.example.util.ResponseSanitizer.stripAllInternalProtocolBlocks(msg.text).trim())
        } else {
            msg
        }
        val isStreamingPlaceholder = sanitizedMsg.status == "streaming"
        if (sanitizedMsg.text.isBlank() && !isStreamingPlaceholder) return
        messageDao.insertMessage(sanitizedMsg)
        if (!isStreamingPlaceholder && sanitizedMsg.text.isNotBlank()) {
            try {
                val bot = botDao.getBotById(msg.botId)
                if (bot != null) {
                    val ts = maxOf(bot.lastMessageTimestamp, msg.timestamp)
                    if (ts != bot.lastMessageTimestamp) {
                        botDao.insertOrUpdate(bot.copy(lastMessageTimestamp = ts, updatedAt = System.currentTimeMillis()))
                    }
                }
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
            autoBackupToStorage()
        }
    }

    suspend fun deleteEmptyMessages() {
        messageDao.deleteEmptyMessages()
    }

    suspend fun deleteMessage(id: String) {
        val msg = try { messageDao.getMessageById(id) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
        if (msg != null) {
            rollbackMessageTurnData(
                botId = msg.botId,
                targetMessageId = id,
                deleteTargetMessage = true
            )
        } else {
            messageDao.deleteMessageById(id)
        }
        autoBackupToStorage()
    }

    suspend fun searchMessages(botId: String, query: String): List<MessageEntity> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return@withContext emptyList()
            val foldedNeedle = com.example.util.ChatSearchHelper.foldTurkish(trimmed)
            if (foldedNeedle.isEmpty()) return@withContext emptyList()
            val allMsgs = messageDao.getMessagesForBotList(botId)
            allMsgs.filter { msg ->
                if (msg.role != "user" && msg.role != "assistant") return@filter false
                val visible = com.example.data.repository.EmochiRepository.cleanEmotionTags(msg.text)
                visible.isNotBlank() && com.example.util.ChatSearchHelper.foldTurkish(visible).contains(foldedNeedle)
            }
        }

    suspend fun toggleMessageStar(msgId: String) {
        val msg = messageDao.getMessageById(msgId) ?: return
        messageDao.setMessageStarred(msgId, !msg.isStarred)
    }

    suspend fun setMessageReaction(msgId: String, reaction: String) {
        messageDao.setMessageReaction(msgId, reaction)
    }

    suspend fun getStarredMessages(botId: String): List<MessageEntity> =
        messageDao.getStarredMessages(botId)

    suspend fun resetMessagesForBot(botId: String) {
        utilityAiCoordinator.invalidateBot(botId)
        onClearBotRuntimeCaches(botId, true)
        messageDao.deleteMessagesForBot(botId)
        autoBackupToStorage()
    }

    // ── Turn Pre-Snapshot, Atomic Rollback & Cast Snapshot ────────────────────

    suspend fun captureTurnPreSnapshot(
        botId: String,
        messageId: String,
        userMessageId: String = ""
    ) = withContext(Dispatchers.IO) {
        try {
            val bot = botDao.getBotById(botId) ?: return@withContext
            val now = System.currentTimeMillis()
            val allFacts = try { memoryFactDao.getActiveFacts(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            val allEvents = try { memoryEventDao.getActiveEvents(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            val allFragments = try { fragmentDao.getRecentFragments(botId, 400) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            val allMilestones = try { db.milestoneDao().getMilestonesForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            val allRelations = try { entityRelationDao.getRelationsForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            val allCast = try { castMemberDao.getCastMembersForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            val allCharEmotions = try { emotionDao.getEmotionsForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            val allArchives = try { archivedMemoryDao.getArchivesForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            val allEmoHistory = try { emotionHistoryDao.getRecentHistoryForBot(botId, 200) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            val allAffEventIds = queryLongIdsForTable("affection_events", botId)

            val castJson = JSONObject().apply {
                val castArr = JSONArray()
                for (c in allCast) {
                    castArr.put(JSONObject().apply {
                        put("id", c.id)
                        put("name", c.name)
                        put("affectionScore", c.affectionScore)
                        put("relationshipState", c.relationshipState)
                        put("consecutivePositiveCount", c.consecutivePositiveCount)
                        put("dailyAffectionGain", c.dailyAffectionGain)
                        put("peakAffectionScore", c.peakAffectionScore)
                        put("recoveryLockUntilMessageCount", c.recoveryLockUntilMessageCount)
                        put("currentAge", c.currentAge)
                        put("importanceScore", c.importanceScore)
                    })
                }
                val emoArr = JSONArray()
                for (ce in allCharEmotions) {
                    emoArr.put(JSONObject().apply {
                        put("characterName", ce.characterName)
                        put("emotionState", ce.emotionState)
                    })
                }
                put("cast", castArr)
                put("charEmotions", emoArr)
            }.toString()

            activeTurnBaselineMap[messageId] = TurnPreBaseline(
                botId = botId,
                messageId = messageId,
                userMessageId = userMessageId,
                startedAt = now,
                preFactIds = allFacts.map { it.id }.toSet(),
                preActiveFactMap = allFacts.associateBy { it.id },
                preEventIds = allEvents.map { it.id }.toSet(),
                preActiveEventMap = allEvents.associateBy { it.id },
                preFragmentIds = allFragments.map { it.id }.toSet(),
                preMilestoneIds = allMilestones.map { it.id }.toSet(),
                preRelationIds = allRelations.map { it.id }.toSet(),
                preCastIds = allCast.map { it.id }.toSet(),
                preArchiveIds = allArchives.map { it.id }.toSet(),
                preEmotionHistoryIds = allEmoHistory.map { it.id }.toSet(),
                preAffectionEventIds = allAffEventIds
            )

            turnRollbackSnapshotDao.upsert(
                TurnRollbackSnapshotEntity(
                    messageId = messageId,
                    botId = botId,
                    userMessageId = userMessageId,
                    turnStartedAt = now,
                    turnCompletedAt = now,
                    preBotEmotionJson = bot.emotionState,
                    preBotPrevEmotionJson = bot.previousEmotionState,
                    preWorldAtmosphereJson = bot.worldAtmosphere,
                    preStoryDayCounter = bot.storyDayCounter,
                    preStoryCalendarDate = bot.storyCalendarDate,
                    preSceneTime = bot.sceneTime,
                    preCurrentAge = bot.currentAge,
                    preCastSnapshotJson = castJson,
                    preBaseAffectionDifficulty = bot.baseAffectionDifficulty
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {}
    }

    suspend fun finalizeTurnRollbackSnapshot(
        botId: String,
        messageId: String
    ) = withContext(Dispatchers.IO) {
        try {
            val baseline = activeTurnBaselineMap[messageId] ?: return@withContext
            val existingSnap = turnRollbackSnapshotDao.getByMessageId(messageId) ?: return@withContext

            val curActiveFacts = try { memoryFactDao.getActiveFacts(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            val curActiveEvents = try { memoryEventDao.getActiveEvents(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            val curFragments = try { fragmentDao.getRecentFragments(botId, 400) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            val curMilestones = try { db.milestoneDao().getMilestonesForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            val curRelations = try { entityRelationDao.getRelationsForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            val curCast = try { castMemberDao.getCastMembersForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            val curArchives = try { archivedMemoryDao.getArchivesForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            val curEmoHistory = try { emotionHistoryDao.getRecentHistoryForBot(botId, 200) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            val curAffEventIds = queryLongIdsForTable("affection_events", botId)

            fun mergeLongIds(existingJson: String, newIds: Iterable<Long>): String {
                val merged = LinkedHashSet<Long>()
                try {
                    val arr = JSONArray(existingJson)
                    for (i in 0 until arr.length()) merged.add(arr.getLong(i))
                } catch (_: Exception) {}
                merged.addAll(newIds)
                return JSONArray(merged.toList()).toString()
            }

            fun mergeStringIds(existingJson: String, newIds: Iterable<String>): String {
                val merged = LinkedHashSet<String>()
                try {
                    val arr = JSONArray(existingJson)
                    for (i in 0 until arr.length()) merged.add(arr.getString(i))
                } catch (_: Exception) {}
                merged.addAll(newIds)
                return JSONArray(merged.toList()).toString()
            }

            val createdFactIds = curActiveFacts.map { it.id }.filter { it !in baseline.preFactIds }
            val curActiveFactIds = curActiveFacts.map { it.id }.toSet()

            val supersededArr = try { JSONArray(existingSnap.supersededFactsBackupJson) } catch (_: Exception) { JSONArray() }
            val alreadyBackedUpFactIds = HashSet<Long>()
            for (i in 0 until supersededArr.length()) {
                alreadyBackedUpFactIds.add(supersededArr.optJSONObject(i)?.optLong("id", -1L) ?: -1L)
            }
            for ((oldId, oldFact) in baseline.preActiveFactMap) {
                if (oldId !in curActiveFactIds && oldId !in alreadyBackedUpFactIds) {
                    supersededArr.put(JSONObject().apply {
                        put("id", oldFact.id)
                        put("confidence", oldFact.confidence)
                        put("userCorrected", oldFact.userCorrected)
                        put("lastConfirmedAt", oldFact.lastConfirmedAt)
                    })
                    alreadyBackedUpFactIds.add(oldId)
                }
            }

            val createdEventIds = curActiveEvents.map { it.id }.filter { it !in baseline.preEventIds }

            val modEventsArr = try { JSONArray(existingSnap.modifiedEventsBackupJson) } catch (_: Exception) { JSONArray() }
            val alreadyBackedUpEventIds = HashSet<Long>()
            for (i in 0 until modEventsArr.length()) {
                alreadyBackedUpEventIds.add(modEventsArr.optJSONObject(i)?.optLong("id", -1L) ?: -1L)
            }
            val curEventById = curActiveEvents.associateBy { it.id }
            for ((oldId, oldEv) in baseline.preActiveEventMap) {
                val curEv = curEventById[oldId]
                if ((curEv == null || curEv.description != oldEv.description || curEv.importanceScore != oldEv.importanceScore) && oldId !in alreadyBackedUpEventIds) {
                    modEventsArr.put(JSONObject().apply {
                        put("id", oldEv.id)
                        put("description", oldEv.description)
                        put("importanceScore", oldEv.importanceScore)
                        put("timestamp", oldEv.timestamp)
                        put("embedding", oldEv.embedding)
                    })
                    alreadyBackedUpEventIds.add(oldId)
                }
            }

            val createdFragmentIds = curFragments.map { it.id }.filter { it !in baseline.preFragmentIds }
            val createdMilestoneIds = curMilestones.map { it.id }.filter { it !in baseline.preMilestoneIds }
            val createdRelationIds = curRelations.map { it.id }.filter { it !in baseline.preRelationIds }
            val createdCastIds = curCast.map { it.id }.filter { it !in baseline.preCastIds }
            val createdArchiveIds = curArchives.map { it.id }.filter { it !in baseline.preArchiveIds }
            val createdEmoHistoryIds = curEmoHistory.map { it.id }.filter { it !in baseline.preEmotionHistoryIds }
            val createdAffEventIds = curAffEventIds.filter { it !in baseline.preAffectionEventIds }

            turnRollbackSnapshotDao.upsert(
                existingSnap.copy(
                    turnCompletedAt = System.currentTimeMillis(),
                    createdFactIdsJson = mergeLongIds(existingSnap.createdFactIdsJson, createdFactIds),
                    supersededFactsBackupJson = supersededArr.toString(),
                    createdEventIdsJson = mergeLongIds(existingSnap.createdEventIdsJson, createdEventIds),
                    modifiedEventsBackupJson = modEventsArr.toString(),
                    createdFragmentIdsJson = mergeLongIds(existingSnap.createdFragmentIdsJson, createdFragmentIds),
                    createdMilestoneIdsJson = mergeStringIds(existingSnap.createdMilestoneIdsJson, createdMilestoneIds),
                    createdRelationIdsJson = mergeLongIds(existingSnap.createdRelationIdsJson, createdRelationIds),
                    createdCastIdsJson = mergeLongIds(existingSnap.createdCastIdsJson, createdCastIds),
                    createdArchiveIdsJson = mergeLongIds(existingSnap.createdArchiveIdsJson, createdArchiveIds),
                    createdEmotionHistoryIdsJson = mergeLongIds(existingSnap.createdEmotionHistoryIdsJson, createdEmoHistoryIds),
                    createdAffectionEventIdsJson = mergeLongIds(existingSnap.createdAffectionEventIdsJson, createdAffEventIds)
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {}
    }

    private fun queryLongIdsForTable(tableName: String, botId: String): Set<Long> {
        val out = HashSet<Long>()
        try {
            val cursor = db.openHelper.readableDatabase.query(
                "SELECT id FROM `$tableName` WHERE botId = ?",
                arrayOf<Any>(botId)
            )
            cursor.use {
                while (it.moveToNext()) {
                    out.add(it.getLong(0))
                }
            }
        } catch (_: Exception) {}
        return out
    }

    suspend fun rollbackMessageTurnData(
        botId: String,
        targetMessageId: String,
        deleteTargetMessage: Boolean = false,
        preservePreTurnSnapshot: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        utilityAiCoordinator.invalidateBot(botId)
        val result = db.withTransaction {
            val snapshot = turnRollbackSnapshotDao.getByMessageId(targetMessageId)
                ?: turnRollbackSnapshotDao.getByUserMessageId(targetMessageId)

            val targetMsg = try { messageDao.getMessageById(targetMessageId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
            val allMsgsBefore = try { messageDao.getMessagesForBotList(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            val targetIdx = allMsgsBefore.indexOfFirst { it.id == targetMessageId }

            fun parseLongIds(json: String): List<Long> {
                val out = mutableListOf<Long>()
                try {
                    val arr = JSONArray(json)
                    for (i in 0 until arr.length()) out.add(arr.getLong(i))
                } catch (_: Exception) {}
                return out
            }

            fun parseStringIds(json: String): List<String> {
                val out = mutableListOf<String>()
                try {
                    val arr = JSONArray(json)
                    for (i in 0 until arr.length()) out.add(arr.getString(i))
                } catch (_: Exception) {}
                return out
            }

            val sqlite = db.openHelper.writableDatabase

            if (snapshot != null) {
                for (id in parseLongIds(snapshot.createdFactIdsJson)) {
                    try { memoryFactDao.deleteFact(id) } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
                }
                for (id in parseLongIds(snapshot.createdEventIdsJson)) {
                    try { memoryEventDao.deleteEvent(id) } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
                }
                for (id in parseLongIds(snapshot.createdFragmentIdsJson)) {
                    try { sqlite.execSQL("DELETE FROM memory_fragments WHERE id = ?", arrayOf<Any>(id)) } catch (_: Exception) {}
                }
                for (mId in parseStringIds(snapshot.createdMilestoneIdsJson)) {
                    try { sqlite.execSQL("DELETE FROM milestones WHERE id = ?", arrayOf<Any>(mId)) } catch (_: Exception) {}
                }
                for (id in parseLongIds(snapshot.createdRelationIdsJson)) {
                    try { entityRelationDao.deleteRelation(id) } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
                }
                for (id in parseLongIds(snapshot.createdArchiveIdsJson)) {
                    try { sqlite.execSQL("DELETE FROM archived_memories WHERE id = ?", arrayOf<Any>(id)) } catch (_: Exception) {}
                }
                for (id in parseLongIds(snapshot.createdEmotionHistoryIdsJson)) {
                    try { sqlite.execSQL("DELETE FROM emotion_history WHERE id = ?", arrayOf<Any>(id)) } catch (_: Exception) {}
                }
                for (id in parseLongIds(snapshot.createdAffectionEventIdsJson)) {
                    try { sqlite.execSQL("DELETE FROM affection_events WHERE id = ?", arrayOf<Any>(id)) } catch (_: Exception) {}
                }

                val createdCastIds = parseLongIds(snapshot.createdCastIdsJson).toSet()
                if (createdCastIds.isNotEmpty()) {
                    val curCast = try { castMemberDao.getCastMembersForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
                    for (c in curCast) {
                        if (c.id in createdCastIds) {
                            try { emotionDao.deleteByCharacterName(botId, c.name) } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
                            try { castMemberDao.deleteCastMember(c.id) } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
                        }
                    }
                }

                try {
                    val supArr = JSONArray(snapshot.supersededFactsBackupJson)
                    for (i in 0 until supArr.length()) {
                        val obj = supArr.optJSONObject(i) ?: continue
                        val factId = obj.optLong("id", -1L)
                        if (factId <= 0L) continue
                        val fact = try { memoryFactDao.getFactById(factId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
                        if (fact != null) {
                            memoryFactDao.updateFact(
                                fact.copy(
                                    supersededBy = null,
                                    confidence = obj.optString("confidence", fact.confidence),
                                    userCorrected = obj.optBoolean("userCorrected", fact.userCorrected),
                                    lastConfirmedAt = obj.optLong("lastConfirmedAt", fact.lastConfirmedAt)
                                )
                            )
                        }
                    }
                } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}

                try {
                    val evArr = JSONArray(snapshot.modifiedEventsBackupJson)
                    for (i in 0 until evArr.length()) {
                        val obj = evArr.optJSONObject(i) ?: continue
                        val evId = obj.optLong("id", -1L)
                        if (evId <= 0L) continue
                        sqlite.execSQL(
                            "UPDATE memory_events SET description = ?, importanceScore = ?, timestamp = ?, embedding = ?, supersededBy = NULL WHERE id = ?",
                            arrayOf<Any>(
                                obj.optString("description", ""),
                                obj.optInt("importanceScore", 70),
                                obj.optLong("timestamp", System.currentTimeMillis()),
                                obj.optString("embedding", ""),
                                evId
                            )
                        )
                    }
                } catch (_: Exception) {}

                val bot = try { botDao.getBotById(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
                if (bot != null && snapshot.preBotEmotionJson.isNotBlank()) {
                    botDao.insertOrUpdate(
                        bot.copy(
                            emotionState = snapshot.preBotEmotionJson,
                            previousEmotionState = snapshot.preBotPrevEmotionJson.ifBlank { snapshot.preBotEmotionJson },
                            worldAtmosphere = snapshot.preWorldAtmosphereJson.ifBlank { bot.worldAtmosphere },
                            storyDayCounter = snapshot.preStoryDayCounter,
                            storyCalendarDate = snapshot.preStoryCalendarDate,
                            sceneTime = snapshot.preSceneTime,
                            currentAge = snapshot.preCurrentAge,
                            baseAffectionDifficulty = snapshot.preBaseAffectionDifficulty,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                }

                restoreCastSnapshotJson(botId, snapshot.preCastSnapshotJson)

                memoryFactDao.clearOrphanedSupersededBy(botId)
                memoryEventDao.clearOrphanedSupersededBy(botId)
                if (preservePreTurnSnapshot && !deleteTargetMessage) {
                    turnRollbackSnapshotDao.upsert(
                        snapshot.copy(
                            turnCompletedAt = System.currentTimeMillis(),
                            createdFactIdsJson = "[]",
                            supersededFactsBackupJson = "[]",
                            createdEventIdsJson = "[]",
                            modifiedEventsBackupJson = "[]",
                            createdFragmentIdsJson = "[]",
                            createdMilestoneIdsJson = "[]",
                            createdRelationIdsJson = "[]",
                            createdCastIdsJson = "[]",
                            createdArchiveIdsJson = "[]",
                            createdEmotionHistoryIdsJson = "[]",
                            createdAffectionEventIdsJson = "[]"
                        )
                    )
                    val cleanFacts = try { memoryFactDao.getActiveFacts(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
                    val cleanEvents = try { memoryEventDao.getActiveEvents(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
                    val cleanFragments = try { fragmentDao.getRecentFragments(botId, 400) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
                    val cleanMilestones = try { db.milestoneDao().getMilestonesForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
                    val cleanRelations = try { entityRelationDao.getRelationsForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
                    val cleanCast = try { castMemberDao.getCastMembersForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
                    val cleanArchives = try { archivedMemoryDao.getArchivesForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
                    val cleanEmoHist = try { emotionHistoryDao.getRecentHistoryForBot(botId, 200) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
                    val cleanAffIds = queryLongIdsForTable("affection_events", botId)
                    activeTurnBaselineMap[snapshot.messageId] = TurnPreBaseline(
                        botId = botId,
                        messageId = snapshot.messageId,
                        userMessageId = snapshot.userMessageId,
                        startedAt = snapshot.turnStartedAt,
                        preFactIds = cleanFacts.map { it.id }.toSet(),
                        preActiveFactMap = cleanFacts.associateBy { it.id },
                        preEventIds = cleanEvents.map { it.id }.toSet(),
                        preActiveEventMap = cleanEvents.associateBy { it.id },
                        preFragmentIds = cleanFragments.map { it.id }.toSet(),
                        preMilestoneIds = cleanMilestones.map { it.id }.toSet(),
                        preRelationIds = cleanRelations.map { it.id }.toSet(),
                        preCastIds = cleanCast.map { it.id }.toSet(),
                        preArchiveIds = cleanArchives.map { it.id }.toSet(),
                        preEmotionHistoryIds = cleanEmoHist.map { it.id }.toSet(),
                        preAffectionEventIds = cleanAffIds
                    )
                } else {
                    turnRollbackSnapshotDao.deleteByMessageId(snapshot.messageId)
                    activeTurnBaselineMap.remove(snapshot.messageId)
                }
            } else if (targetMsg != null) {
                val windowStart = (targetMsg.timestamp - 2000L).coerceAtLeast(0L)
                val nextMsgTs = if (targetIdx in 0 until (allMsgsBefore.size - 1)) {
                    allMsgsBefore[targetIdx + 1].timestamp - 500L
                } else {
                    System.currentTimeMillis() + 60_000L
                }
                val windowEnd = maxOf(targetMsg.timestamp + 15_000L, nextMsgTs)
                try { sqlite.execSQL("DELETE FROM memory_facts WHERE botId = ? AND isBotSaved = 1 AND userCorrected = 0 AND lastConfirmedAt >= ? AND lastConfirmedAt <= ?", arrayOf<Any>(botId, windowStart, windowEnd)) } catch (_: Exception) {}
                try { sqlite.execSQL("DELETE FROM memory_events WHERE botId = ? AND isBotSaved = 1 AND timestamp >= ? AND timestamp <= ?", arrayOf<Any>(botId, windowStart, windowEnd)) } catch (_: Exception) {}
                try { sqlite.execSQL("DELETE FROM memory_fragments WHERE botId = ? AND createdAt >= ? AND createdAt <= ?", arrayOf<Any>(botId, windowStart, windowEnd)) } catch (_: Exception) {}
                try { sqlite.execSQL("DELETE FROM milestones WHERE botId = ? AND reachedAt >= ? AND reachedAt <= ?", arrayOf<Any>(botId, windowStart, windowEnd)) } catch (_: Exception) {}
                try { sqlite.execSQL("DELETE FROM archived_memories WHERE botId = ? AND timestamp >= ? AND timestamp <= ?", arrayOf<Any>(botId, windowStart, windowEnd)) } catch (_: Exception) {}
                try { sqlite.execSQL("DELETE FROM emotion_history WHERE botId = ? AND timestamp >= ? AND timestamp <= ?", arrayOf<Any>(botId, windowStart, windowEnd)) } catch (_: Exception) {}
                try { sqlite.execSQL("DELETE FROM affection_events WHERE botId = ? AND timestamp >= ? AND timestamp <= ?", arrayOf<Any>(botId, windowStart, windowEnd)) } catch (_: Exception) {}
                try {
                    val autoCastInWindow = castMemberDao.getCastMembersForBot(botId)
                        .filter { it.isAutoAdded && it.firstAppearedAt in windowStart..windowEnd }
                    for (cm in autoCastInWindow) {
                        try { emotionDao.deleteByCharacterName(botId, cm.name) } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
                        try { castMemberDao.deleteCastMember(cm.id) } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
                    }
                } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}
                try { sqlite.execSQL("DELETE FROM pending_reappraisals WHERE botId = ? AND createdAt >= ? AND createdAt <= ?", arrayOf<Any>(botId, windowStart, windowEnd)) } catch (_: Exception) {}
                memoryFactDao.clearOrphanedSupersededBy(botId)
                memoryEventDao.clearOrphanedSupersededBy(botId)

                if (targetIdx == allMsgsBefore.lastIndex || targetIdx == allMsgsBefore.lastIndex - 1) {
                    val bot = try { botDao.getBotById(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
                    if (bot != null) {
                        val lastHist = try { emotionHistoryDao.getRecentHistoryForBot(botId, 1).firstOrNull() } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
                        val restoredEmo = lastHist?.fullVectorJson?.takeIf { it.isNotBlank() }
                            ?: bot.previousEmotionState.takeIf { it.isNotBlank() }
                            ?: getStoredBaselineResult(bot).baselineEmotionState.toJson()
                        botDao.insertOrUpdate(bot.copy(emotionState = restoredEmo, previousEmotionState = restoredEmo, updatedAt = System.currentTimeMillis()))
                    }
                }
            }

            if (deleteTargetMessage) {
                com.example.util.SceneImageGenerator.deleteSceneImageFile(targetMsg?.sceneImagePath)
                messageDao.deleteMessageById(targetMessageId)
            }
            true
        }
        invalidateMemoryCaches(botId)
        onClearTurnRollbackCaches(botId)
        result
    }

    internal suspend fun captureCurrentCastSnapshotJson(botId: String): String {
        val allCast = try { castMemberDao.getCastMembersForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        val allCharEmotions = try { emotionDao.getEmotionsForBot(botId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        return JSONObject().apply {
            val castArr = JSONArray()
            for (c in allCast) {
                castArr.put(JSONObject().apply {
                    put("id", c.id)
                    put("name", c.name)
                    put("affectionScore", c.affectionScore)
                    put("relationshipState", c.relationshipState)
                    put("consecutivePositiveCount", c.consecutivePositiveCount)
                    put("dailyAffectionGain", c.dailyAffectionGain)
                    put("peakAffectionScore", c.peakAffectionScore)
                    put("recoveryLockUntilMessageCount", c.recoveryLockUntilMessageCount)
                    put("currentAge", c.currentAge)
                    put("importanceScore", c.importanceScore)
                })
            }
            val emoArr = JSONArray()
            for (ce in allCharEmotions) {
                emoArr.put(JSONObject().apply {
                    put("characterName", ce.characterName)
                    put("emotionState", ce.emotionState)
                })
            }
            put("cast", castArr)
            put("charEmotions", emoArr)
        }.toString()
    }

    internal suspend fun restoreCastSnapshotJson(botId: String, castSnapshotJson: String) {
        if (castSnapshotJson.isBlank() || castSnapshotJson == "{}") return
        try {
            val castRoot = JSONObject(castSnapshotJson)
            val castArr = castRoot.optJSONArray("cast")
            if (castArr != null) {
                val currentCast = castMemberDao.getCastMembersForBot(botId)
                val currentCastById = currentCast.associateBy { it.id }
                val currentCastByName = currentCast.associateBy { CastMemberManager.turkishNameKey(it.name) }
                for (i in 0 until castArr.length()) {
                    val obj = castArr.optJSONObject(i) ?: continue
                    val cid = obj.optLong("id", -1L)
                    val cname = CastMemberManager.turkishNameKey(obj.optString("name", ""))
                    val cur = currentCastById[cid] ?: currentCastByName[cname] ?: continue
                    castMemberDao.updateCastMember(
                        cur.copy(
                            affectionScore = obj.optInt("affectionScore", cur.affectionScore),
                            relationshipState = obj.optString("relationshipState", cur.relationshipState),
                            consecutivePositiveCount = obj.optInt("consecutivePositiveCount", cur.consecutivePositiveCount),
                            dailyAffectionGain = obj.optInt("dailyAffectionGain", cur.dailyAffectionGain),
                            peakAffectionScore = obj.optInt("peakAffectionScore", cur.peakAffectionScore),
                            recoveryLockUntilMessageCount = obj.optInt("recoveryLockUntilMessageCount", cur.recoveryLockUntilMessageCount),
                            currentAge = obj.optInt("currentAge", cur.currentAge),
                            importanceScore = obj.optInt("importanceScore", cur.importanceScore)
                        )
                    )
                }
            }
            val emoArr = castRoot.optJSONArray("charEmotions")
            if (emoArr != null) {
                for (i in 0 until emoArr.length()) {
                    val obj = emoArr.optJSONObject(i) ?: continue
                    val name = obj.optString("characterName", "")
                    val emoJson = obj.optString("emotionState", "")
                    if (name.isNotBlank() && emoJson.isNotBlank()) {
                        val existingCe = emotionDao.getEmotionForCharacter(botId, name)
                        if (existingCe != null) {
                            emotionDao.insertOrUpdate(existingCe.copy(emotionState = emoJson))
                        } else {
                            emotionDao.insertOrUpdate(
                                CharacterEmotionEntity(
                                    botId = botId,
                                    characterName = name,
                                    emotionState = emoJson
                                )
                            )
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {}
    }

    // ── Non-Swipe Response Version Management (‹ 1 / N ›) ─────────────────────

    suspend fun getMessageVersions(messageId: String): List<MessageVersionEntity> =
        withContext(Dispatchers.IO) {
            try { messageVersionDao.getVersionsForMessage(messageId) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
        }

    suspend fun getMessageVersion(messageId: String, versionIndex: Int): MessageVersionEntity? =
        withContext(Dispatchers.IO) {
            try { messageVersionDao.getVersion(messageId, versionIndex) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
        }

    suspend fun ensureInitialMessageVersion(
        botId: String,
        message: MessageEntity
    ): MessageVersionEntity? = withContext(Dispatchers.IO) {
        val existing = messageVersionDao.getVersion(message.id, 0)
        if (existing != null) return@withContext existing
        val bot = botDao.getBotById(botId) ?: return@withContext null
        val castJson = captureCurrentCastSnapshotJson(botId)
        val cleanText = com.example.util.ResponseSanitizer.stripAllInternalProtocolBlocks(message.text).trim()
        val initial = MessageVersionEntity(
            messageId = message.id,
            botId = botId,
            versionIndex = 0,
            text = cleanText,
            provider = message.provider,
            createdAt = message.timestamp,
            postEmotionStateJson = bot.emotionState,
            postWorldAtmosphereJson = bot.worldAtmosphere,
            postStoryDayCounter = bot.storyDayCounter,
            postStoryCalendarDate = bot.storyCalendarDate,
            postSceneTime = bot.sceneTime,
            postCastSnapshotJson = castJson
        )
        messageVersionDao.insertVersion(initial)
        messageVersionDao.getVersion(message.id, 0) ?: initial
    }

    suspend fun appendAndActivateMessageVersion(
        botId: String,
        messageId: String,
        newText: String,
        newProvider: String,
        maxVersions: Int = 10
    ): MessageEntity? = withContext(Dispatchers.IO) {
        val updated = db.withTransaction {
            val msg = messageDao.getMessageById(messageId) ?: return@withTransaction null
            val bot = botDao.getBotById(botId) ?: return@withTransaction null
            val castJson = captureCurrentCastSnapshotJson(botId)

            val cleanNewText = com.example.util.ResponseSanitizer.stripAllInternalProtocolBlocks(newText).trim()
            if (cleanNewText.isBlank()) return@withTransaction null
            var versions = messageVersionDao.getVersionsForMessage(messageId).toMutableList()
            if (versions.none { it.versionIndex == 0 }) {
                val cleanV0Text = com.example.util.ResponseSanitizer.stripAllInternalProtocolBlocks(msg.text).trim()
                val v0 = MessageVersionEntity(
                    messageId = messageId,
                    botId = botId,
                    versionIndex = 0,
                    text = cleanV0Text,
                    provider = msg.provider,
                    createdAt = msg.timestamp,
                    postEmotionStateJson = bot.emotionState,
                    postWorldAtmosphereJson = bot.worldAtmosphere,
                    postStoryDayCounter = bot.storyDayCounter,
                    postStoryCalendarDate = bot.storyCalendarDate,
                    postSceneTime = bot.sceneTime,
                    postCastSnapshotJson = castJson
                )
                messageVersionDao.insertVersion(v0)
                versions = messageVersionDao.getVersionsForMessage(messageId).toMutableList()
            }

            if (versions.size >= maxVersions) {
                val oldestRemovable = versions.firstOrNull { it.versionIndex > 0 }
                if (oldestRemovable != null) {
                    messageVersionDao.deleteVersionById(oldestRemovable.id)
                    val remaining = messageVersionDao.getVersionsForMessage(messageId)
                        .sortedBy { it.versionIndex }
                    remaining.forEachIndexed { idx, ver ->
                        if (ver.versionIndex != idx) {
                            messageVersionDao.updateVersion(ver.copy(versionIndex = idx))
                        }
                    }
                    versions = messageVersionDao.getVersionsForMessage(messageId).toMutableList()
                }
            }

            val nextIndex = (versions.maxOfOrNull { it.versionIndex } ?: -1) + 1
            messageVersionDao.insertVersion(
                MessageVersionEntity(
                    messageId = messageId,
                    botId = botId,
                    versionIndex = nextIndex,
                    text = cleanNewText,
                    provider = newProvider,
                    createdAt = System.currentTimeMillis(),
                    postEmotionStateJson = bot.emotionState,
                    postWorldAtmosphereJson = bot.worldAtmosphere,
                    postStoryDayCounter = bot.storyDayCounter,
                    postStoryCalendarDate = bot.storyCalendarDate,
                    postSceneTime = bot.sceneTime,
                    postCastSnapshotJson = castJson
                )
            )

            val finalVersions = messageVersionDao.getVersionsForMessage(messageId)
            val newMsg = msg.copy(
                text = cleanNewText,
                provider = newProvider,
                status = "success",
                activeVersionIndex = nextIndex,
                versionCount = finalVersions.size.coerceAtLeast(1)
            )
            messageDao.insertMessage(newMsg)
            newMsg
        }
        autoBackupToStorage()
        updated
    }

    suspend fun switchLatestAssistantVersionAtomic(
        botId: String,
        messageId: String,
        targetVersionIndex: Int
    ): MessageVersionEntity? = withContext(Dispatchers.IO) {
        utilityAiCoordinator.invalidateBot(botId)
        val targetVersion = messageVersionDao.getVersion(messageId, targetVersionIndex) ?: return@withContext null
        rollbackMessageTurnData(
            botId = botId,
            targetMessageId = messageId,
            deleteTargetMessage = false,
            preservePreTurnSnapshot = true
        )

        db.withTransaction {
            val msg = messageDao.getMessageById(messageId) ?: return@withTransaction
            val versions = messageVersionDao.getVersionsForMessage(messageId)
            messageDao.insertMessage(
                msg.copy(
                    text = com.example.util.ResponseSanitizer.stripAllInternalProtocolBlocks(targetVersion.text).trim(),
                    provider = targetVersion.provider,
                    activeVersionIndex = targetVersion.versionIndex,
                    versionCount = versions.size.coerceAtLeast(1)
                )
            )
            val bot = botDao.getBotById(botId)
            if (bot != null) {
                val restoredDayCounter = if (targetVersion.postStoryDayCounter > 0L) {
                    targetVersion.postStoryDayCounter
                } else {
                    bot.storyDayCounter
                }
                val restoredCalDate = if (bot.hasExplicitStoryDate) {
                    targetVersion.postStoryCalendarDate.ifBlank { bot.storyCalendarDate }
                } else {
                    ""
                }
                val (_, _, restoredAge) = TimePerceptionEngine.advanceCalendarDateAndCheckAge(
                    currentCalendarDateStr = restoredCalDate,
                    currentDayCounter = restoredDayCounter,
                    elapsedDaysToAdd = 0,
                    birthDateStr = bot.birthDate,
                    initialAge = bot.initialAge
                )
                botDao.insertOrUpdate(
                    bot.copy(
                        emotionState = targetVersion.postEmotionStateJson.ifBlank { bot.emotionState },
                        worldAtmosphere = targetVersion.postWorldAtmosphereJson.ifBlank { bot.worldAtmosphere },
                        storyDayCounter = restoredDayCounter,
                        storyCalendarDate = restoredCalDate,
                        sceneTime = targetVersion.postSceneTime,
                        currentAge = restoredAge,
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }
            restoreCastSnapshotJson(botId, targetVersion.postCastSnapshotJson)
        }
        onClearTurnRollbackCaches(botId)
        invalidateMemoryCaches(botId)
        autoBackupToStorage()
        targetVersion
    }

    /**
     * Hibrit Katman 2 (Utility AI) veya Katman 3 (deterministik fallback) yanıt kaydedildikten
     * sonra hikaye gününü / sahne vaktini güncellediğinde aktif yanıt sürümünün
     * post-turn zaman ve atmosfer alanlarını anında eşitler.
     */
    suspend fun syncMessageVersionPostTimeState(
        botId: String,
        messageId: String
    ) = withContext(Dispatchers.IO) {
        if (messageId.isBlank()) return@withContext
        try {
            val bot = botDao.getBotById(botId) ?: return@withContext
            val msg = messageDao.getMessageById(messageId) ?: return@withContext
            val activeVersion = messageVersionDao.getVersion(messageId, msg.activeVersionIndex)
                ?: return@withContext
            messageVersionDao.updateVersion(
                activeVersion.copy(
                    postEmotionStateJson = bot.emotionState,
                    postWorldAtmosphereJson = bot.worldAtmosphere,
                    postStoryDayCounter = bot.storyDayCounter,
                    postStoryCalendarDate = bot.storyCalendarDate,
                    postSceneTime = bot.sceneTime
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {}
    }

    suspend fun updateMessageSceneImage(
        messageId: String,
        sceneImagePath: String,
        sceneImagePrompt: String
    ) = withContext(Dispatchers.IO) {
        val msg = messageDao.getMessageById(messageId) ?: return@withContext
        messageDao.insertMessage(
            msg.copy(
                sceneImagePath = sceneImagePath,
                sceneImagePrompt = sceneImagePrompt
            )
        )
        autoBackupToStorage()
    }

    suspend fun updateBotGuestIds(botId: String, guestIdsJson: String) = withContext(Dispatchers.IO) {
        val bot = botDao.getBotById(botId) ?: return@withContext
        val sanitized = MultiBotSceneCoordinator.serializeGuestBotIds(
            MultiBotSceneCoordinator.parseGuestBotIds(guestIdsJson),
            excludeBotId = botId
        )
        botDao.insertOrUpdate(
            bot.copy(
                activeGuestBotIdsJson = sanitized,
                updatedAt = System.currentTimeMillis()
            )
        )
        autoBackupToStorage()
    }

    suspend fun resetDynamicDifficulty(botId: String) = withContext(Dispatchers.IO) {
        val bot = botDao.getBotById(botId) ?: return@withContext
        com.example.util.DynamicDifficultyCalibrator.clearLastCalibrationReason(botId)
        botDao.insertOrUpdate(
            bot.copy(
                baseAffectionDifficulty = 1.0,
                updatedAt = System.currentTimeMillis()
            )
        )
        autoBackupToStorage()
    }

    // ── AAA Conversation Branching (Parallel Timelines) ───────────────────────

    suspend fun getBranchFamily(botId: String): List<BotEntity> = withContext(Dispatchers.IO) {
        val current = botDao.getBotById(botId) ?: return@withContext emptyList()
        val rootId = current.rootBotId.ifBlank { current.id }
        val allBots = botDao.getAllBotsList()
        allBots
            .filter { !it.isTemplate && (it.id == rootId || it.rootBotId == rootId) }
            .sortedWith(
                compareBy<BotEntity> { if (it.id == rootId || it.parentBotId.isBlank()) 0 else 1 }
                    .thenBy { it.branchCreatedAt }
                    .thenBy { it.updatedAt }
            )
    }

    suspend fun getMessageCountsForBots(botIds: List<String>): Map<String, Int> = withContext(Dispatchers.IO) {
        botIds.associateWith { id ->
            try { messageDao.getMessageCountForBot(id) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { 0 }
        }
    }

    suspend fun renameBranch(botId: String, newLabel: String): Boolean = withContext(Dispatchers.IO) {
        val bot = botDao.getBotById(botId) ?: return@withContext false
        botDao.insertOrUpdate(
            bot.copy(
                branchLabel = newLabel.trim().take(60),
                updatedAt = System.currentTimeMillis()
            )
        )
        autoBackupToStorage()
        true
    }

    suspend fun forkConversationAtMessage(
        sourceBotId: String,
        targetMessageId: String,
        customBranchLabel: String = "",
        overrideTargetAssistantVersionIndex: Int? = null
    ): BotEntity? = withContext(Dispatchers.IO) {
        val sourceBot = botDao.getBotById(sourceBotId) ?: return@withContext null
        val newBotId = UUID.randomUUID().toString()
        val sourcePublishable = EmochiRepository.isBotPublishable(sourceBot)

        val forkedBot = db.withTransaction {
            val allMsgs = messageDao.getMessagesForBotList(sourceBotId)
            val targetIdx = allMsgs.indexOfFirst { it.id == targetMessageId }
            if (targetIdx == -1) return@withTransaction null

            val sliceMessages = allMsgs.subList(0, targetIdx + 1)
            val targetMsg = sliceMessages.last()
            val targetTimestamp = targetMsg.timestamp
            val targetMsgCount = targetIdx + 1

            val resolvedRootId = sourceBot.rootBotId.ifBlank { sourceBot.id }
            if (sourceBot.rootBotId.isBlank()) {
                botDao.insertOrUpdate(sourceBot.copy(rootBotId = resolvedRootId))
            }

            val existingFamily = botDao.getAllBotsList().filter {
                !it.isTemplate && (it.id == resolvedRootId || it.rootBotId == resolvedRootId)
            }
            val defaultBranchNumber = existingFamily.size.coerceAtLeast(1)
            val resolvedLabel = customBranchLabel.trim().take(60)
                .ifBlank { "Dal #$defaultBranchNumber" }

            val overrideVersion = if (overrideTargetAssistantVersionIndex != null && targetMsg.role == "assistant") {
                messageVersionDao.getVersion(targetMessageId, overrideTargetAssistantVersionIndex)
            } else null

            val nextMsgAfterTarget = allMsgs.getOrNull(targetIdx + 1)
            val nextSnapshot = nextMsgAfterTarget?.let { nm ->
                turnRollbackSnapshotDao.getByMessageId(nm.id)
                    ?: turnRollbackSnapshotDao.getByUserMessageId(nm.id)
            } ?: turnRollbackSnapshotDao.getSnapshotsForBot(sourceBotId)
                .filter { it.turnStartedAt > targetTimestamp }
                .minByOrNull { it.turnStartedAt }

            val lastMainHistory = try {
                emotionHistoryDao.getLatestMainHistoryBeforeOrAt(sourceBotId, targetMsgCount)
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) { null }
            val activeEventsUpToTarget = try {
                memoryEventDao.getActiveEvents(sourceBotId).filter { it.timestamp <= targetTimestamp }
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) { emptyList() }
            val latestEventUpToTarget = activeEventsUpToTarget.maxByOrNull { it.timestamp }

            val restoredEmotionJson = when {
                overrideVersion != null && overrideVersion.postEmotionStateJson.isNotBlank() -> overrideVersion.postEmotionStateJson
                nextSnapshot != null && nextSnapshot.preBotEmotionJson.isNotBlank() -> nextSnapshot.preBotEmotionJson
                lastMainHistory != null && lastMainHistory.fullVectorJson.isNotBlank() -> lastMainHistory.fullVectorJson
                else -> sourceBot.emotionState
            }
            val restoredPrevEmotionJson = when {
                nextSnapshot != null && nextSnapshot.preBotPrevEmotionJson.isNotBlank() -> nextSnapshot.preBotPrevEmotionJson
                else -> restoredEmotionJson
            }
            val restoredWorldAtm = when {
                overrideVersion != null && overrideVersion.postWorldAtmosphereJson.isNotBlank() -> overrideVersion.postWorldAtmosphereJson
                nextSnapshot != null && nextSnapshot.preWorldAtmosphereJson.isNotBlank() -> nextSnapshot.preWorldAtmosphereJson
                else -> sourceBot.worldAtmosphere
            }
            val restoredDayCounter = when {
                overrideVersion != null && overrideVersion.postStoryDayCounter > 0L -> overrideVersion.postStoryDayCounter
                nextSnapshot != null && nextSnapshot.preStoryDayCounter > 0L -> nextSnapshot.preStoryDayCounter
                latestEventUpToTarget != null && latestEventUpToTarget.storyDayIndex > 0L -> latestEventUpToTarget.storyDayIndex
                targetMsgCount <= 1 -> 1L
                else -> sourceBot.storyDayCounter
            }
            val restoredCalDate = when {
                overrideVersion != null && overrideVersion.postStoryCalendarDate.isNotBlank() -> overrideVersion.postStoryCalendarDate
                nextSnapshot != null && nextSnapshot.preStoryCalendarDate.isNotBlank() -> nextSnapshot.preStoryCalendarDate
                latestEventUpToTarget != null && latestEventUpToTarget.storyCalendarDateStr.isNotBlank() -> latestEventUpToTarget.storyCalendarDateStr
                else -> sourceBot.storyCalendarDate
            }
            val restoredSceneTime = when {
                overrideVersion != null -> overrideVersion.postSceneTime
                nextSnapshot != null -> nextSnapshot.preSceneTime
                else -> sourceBot.sceneTime
            }
            val restoredAge = when {
                nextSnapshot != null && nextSnapshot.preCurrentAge > 0 -> nextSnapshot.preCurrentAge
                else -> sourceBot.currentAge
            }
            val restoredDifficulty = when {
                nextSnapshot != null -> nextSnapshot.preBaseAffectionDifficulty
                else -> sourceBot.baseAffectionDifficulty
            }
            val historicalCastSnapshotJson = when {
                overrideVersion != null && overrideVersion.postCastSnapshotJson.isNotBlank() && overrideVersion.postCastSnapshotJson != "{}" ->
                    overrideVersion.postCastSnapshotJson
                nextSnapshot != null && nextSnapshot.preCastSnapshotJson.isNotBlank() && nextSnapshot.preCastSnapshotJson != "{}" ->
                    nextSnapshot.preCastSnapshotJson
                else -> ""
            }

            val previewSource = overrideVersion?.text ?: targetMsg.text
            val branchPreview = previewSource
                .replace("\n", " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(80)

            val now = System.currentTimeMillis()
            val createdBot = sourceBot.copy(
                id = newBotId,
                isPublic = false,
                isTemplate = false,
                emotionState = restoredEmotionJson,
                previousEmotionState = restoredPrevEmotionJson,
                worldAtmosphere = restoredWorldAtm,
                storyDayCounter = restoredDayCounter,
                storyCalendarDate = restoredCalDate,
                sceneTime = restoredSceneTime,
                currentAge = restoredAge,
                baseAffectionDifficulty = restoredDifficulty,
                lastMessageTimestamp = targetTimestamp,
                updatedAt = now,
                parentBotId = sourceBotId,
                rootBotId = resolvedRootId,
                branchedFromMessageId = targetMessageId,
                branchPointPreview = branchPreview,
                branchLabel = resolvedLabel,
                branchCreatedAt = now
            )
            botDao.insertOrUpdate(createdBot)

            sliceMessages.forEachIndexed { idx, origMsg ->
                val isFinal = idx == sliceMessages.lastIndex
                val msgText = if (isFinal && overrideVersion != null) overrideVersion.text else origMsg.text
                val msgProvider = if (isFinal && overrideVersion != null) overrideVersion.provider else origMsg.provider
                messageDao.insertMessage(
                    origMsg.copy(
                        id = UUID.randomUUID().toString(),
                        botId = newBotId,
                        text = msgText,
                        provider = msgProvider,
                        activeVersionIndex = 0,
                        versionCount = 1,
                        sceneImagePath = "",
                        sceneImagePrompt = ""
                    )
                )
            }

            try {
                val facts = memoryFactDao.getActiveFacts(sourceBotId)
                    .filter { it.lastConfirmedAt <= targetTimestamp }
                    .map { it.copy(id = 0L, botId = newBotId, supersededBy = null) }
                if (facts.isNotEmpty()) memoryFactDao.insertFacts(facts)
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}

            try {
                val events = activeEventsUpToTarget
                    .map { it.copy(id = 0L, botId = newBotId, supersededBy = null) }
                if (events.isNotEmpty()) memoryEventDao.insertEvents(events)
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}

            try {
                val fragments = fragmentDao.getRecentFragments(sourceBotId, 5000)
                    .filter { it.createdAt <= targetTimestamp }
                    .map { it.copy(id = 0L, botId = newBotId) }
                if (fragments.isNotEmpty()) fragmentDao.insertFragments(fragments)
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}

            try {
                val checkpoints = memoryCheckpointDao.getCheckpointsForBot(sourceBotId)
                    .filter { it.messageRangeEnd <= targetMsgCount && it.timestamp <= targetTimestamp }
                for (cp in checkpoints) {
                    memoryCheckpointDao.insertCheckpoint(cp.copy(id = 0L, botId = newBotId))
                }
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}

            try {
                val sourceCast = castMemberDao.getCastMembersForBot(sourceBotId)
                    .filter { !it.isAutoAdded || it.firstAppearedAt <= targetTimestamp }
                for (cm in sourceCast) {
                    castMemberDao.insertCastMember(cm.copy(id = 0L, botId = newBotId))
                }
                val copiedNamesLower = sourceCast.map { CastMemberManager.turkishNameKey(it.name) }.toSet()
                if (historicalCastSnapshotJson.isNotBlank()) {
                    restoreCastSnapshotJson(newBotId, historicalCastSnapshotJson)
                } else {
                    val sourceEmotions = emotionDao.getEmotionsForBot(sourceBotId)
                        .filter { CastMemberManager.turkishNameKey(it.characterName) in copiedNamesLower }
                    for (ce in sourceEmotions) {
                        emotionDao.insertOrUpdate(ce.copy(id = 0L, botId = newBotId))
                    }
                }
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}

            try {
                val relations = entityRelationDao.getRelationsForBot(sourceBotId)
                    .filter { it.createdAtMessageIndex <= targetMsgCount }
                    .map { it.copy(id = 0L, botId = newBotId) }
                if (relations.isNotEmpty()) entityRelationDao.insertRelations(relations)
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}

            try {
                val milestones = db.milestoneDao().getMilestonesForBot(sourceBotId)
                    .filter { it.reachedAt <= targetTimestamp }
                for (ms in milestones) {
                    db.milestoneDao().insertMilestone(
                        ms.copy(
                            id = "${newBotId}_${ms.type}",
                            botId = newBotId
                        )
                    )
                }
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}

            try {
                val routines = routineDao.getRoutinesForBot(sourceBotId)
                    .map { it.copy(id = 0L, botId = newBotId) }
                if (routines.isNotEmpty()) routineDao.insertRoutines(routines)
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}

            try {
                val triggers = sensitiveTriggerDao.getTriggersForBot(sourceBotId)
                for (tr in triggers) {
                    sensitiveTriggerDao.insertOrUpdate(tr.copy(id = 0L, botId = newBotId))
                }
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}

            try {
                val pending = pendingReappraisalDao.getAllForBot(sourceBotId)
                    .filter {
                        !it.resolved && !it.expired &&
                            it.triggeredAtMessageIndex <= targetMsgCount &&
                            it.triggeredAtTimestamp <= targetTimestamp
                    }
                for (pr in pending) {
                    pendingReappraisalDao.insert(pr.copy(id = 0L, botId = newBotId))
                }
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}

            try {
                val linkedIds = lorebookDao.getLinkedLorebookIds(sourceBotId)
                for (lid in linkedIds) {
                    lorebookDao.linkBotToLorebook(
                        BotLorebookLinkEntity(botId = newBotId, lorebookId = lid)
                    )
                }
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}

            createdBot
        } ?: return@withContext null

        if (!sourcePublishable) {
            com.example.util.AppFeatureFlags.markTemplateOriginBot(newBotId)
        }
        context?.let { ctx ->
            val rule = com.example.util.BotDirectorNoteStore.loadRule(ctx, sourceBotId)
            if (rule.isNotBlank()) {
                com.example.util.BotDirectorNoteStore.saveRule(ctx, newBotId, rule)
            }
            val note = com.example.util.BotScratchpadStore.loadNote(ctx, sourceBotId)
            if (note.isNotBlank()) {
                com.example.util.BotScratchpadStore.saveNote(ctx, newBotId, note)
            }
        }
        invalidateMemoryCaches(newBotId)
        autoBackupToStorage()
        forkedBot
    }

    // ── Rewind To Message ─────────────────────────────────────────────────────

    suspend fun rewindToMessage(botId: String, targetMessageId: String): Boolean {
        utilityAiCoordinator.invalidateBot(botId)
        val rewound = db.withTransaction {
            val allMsgs = messageDao.getMessagesForBotList(botId)
            val targetIdx = allMsgs.indexOfFirst { it.id == targetMessageId }
            if (targetIdx == -1) return@withTransaction false

            val targetMsg = allMsgs[targetIdx]
            val targetTimestamp = targetMsg.timestamp
            val targetMsgCount = targetIdx + 1

            // Zaman & atmosfer restorasyonu için silmeden önce hedef sürümü ve bir sonraki turun
            // pre-turn snapshot'ını oku (forkConversationAtMessage ile birebir aynı doğruluk).
            val targetVersion = if (targetMsg.role == "assistant") {
                messageVersionDao.getVersion(targetMsg.id, targetMsg.activeVersionIndex)
            } else null
            val nextMsgAfterTarget = allMsgs.getOrNull(targetIdx + 1)
            val nextSnapshot = nextMsgAfterTarget?.let { nm ->
                turnRollbackSnapshotDao.getByMessageId(nm.id)
                    ?: turnRollbackSnapshotDao.getByUserMessageId(nm.id)
            } ?: turnRollbackSnapshotDao.getSnapshotsForBot(botId)
                .filter { it.turnStartedAt > targetTimestamp }
                .minByOrNull { it.turnStartedAt }

            for (i in (targetIdx + 1) until allMsgs.size) {
                com.example.util.SceneImageGenerator.deleteSceneImageFile(allMsgs[i].sceneImagePath)
                messageDao.deleteMessageById(allMsgs[i].id)
            }

            emotionHistoryDao.deleteHistoryAfterMessageIndex(botId, targetMsgCount)
            emotionHistoryDao.deleteHistoryAfterTimestamp(botId, targetTimestamp)

            selfCheckFailureLogDao.deleteLogsAfterMessageIndexOrTimestamp(botId, targetMsgCount, targetTimestamp)
            promptViolationLogDao.deleteLogsAfterTimestamp(botId, targetTimestamp)

            fragmentDao.deleteFragmentsAfterTimestamp(botId, targetTimestamp)
            memoryEventDao.deleteEventsAfterTimestamp(botId, targetTimestamp)
            memoryEventDao.clearOrphanedSupersededBy(botId)
            memoryFactDao.deleteFactsAfterTimestamp(botId, targetTimestamp)
            memoryFactDao.clearOrphanedSupersededBy(botId)
            memoryCheckpointDao.deleteCheckpointsAfterMessageIndexOrTimestamp(botId, targetMsgCount, targetTimestamp)
            affectionEventDao.deleteAffectionEventsAfterTimestamp(botId, targetTimestamp)
            db.milestoneDao().deleteMilestonesAfterTimestamp(botId, targetTimestamp)
            turnRollbackSnapshotDao.deleteAfterTimestamp(botId, targetTimestamp)

            val existingRelations = entityRelationDao.getRelationsForBot(botId)
            for (rel in existingRelations) {
                if (rel.createdAtMessageIndex > targetMsgCount) {
                    entityRelationDao.deleteRelation(rel.id)
                }
            }
            onClearBotRuntimeCaches(botId, true)
            try {
                db.openHelper.writableDatabase.execSQL(
                    "DELETE FROM archived_memories WHERE botId = ? AND timestamp > ?",
                    arrayOf<Any>(botId, targetTimestamp)
                )
            } catch (_: Exception) {}

            try {
                val allReappraisals = pendingReappraisalDao.getAllForBot(botId)
                for (pr in allReappraisals) {
                    if (pr.triggeredAtMessageIndex > targetMsgCount || pr.triggeredAtTimestamp > targetTimestamp) {
                        db.openHelper.writableDatabase.execSQL(
                            "DELETE FROM pending_reappraisals WHERE id = ?",
                            arrayOf<Any>(pr.id)
                        )
                    } else if (pr.resolved || pr.expired) {
                        pendingReappraisalDao.update(pr.copy(resolved = false, expired = false))
                    }
                }
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}

            castMemberDao.deleteAutoAddedCastMembersAfterTimestamp(botId, targetTimestamp)

            val bot = botDao.getBotById(botId) ?: return@withTransaction true
            val lastMainHistory = emotionHistoryDao.getLatestMainHistoryBeforeOrAt(botId, targetMsgCount)

            val remainingEvents = memoryEventDao.getActiveEventsBeforeOrAt(botId, targetTimestamp)
            val latestEvent = remainingEvents.firstOrNull()

            val restoredDayCounter = when {
                targetVersion != null && targetVersion.postStoryDayCounter > 0L -> targetVersion.postStoryDayCounter
                nextSnapshot != null && nextSnapshot.preStoryDayCounter > 0L -> nextSnapshot.preStoryDayCounter
                latestEvent != null && latestEvent.storyDayIndex > 0L -> latestEvent.storyDayIndex
                targetMsgCount <= 1 -> 1L
                else -> bot.storyDayCounter
            }

            val restoredCalDate = when {
                targetVersion != null && targetVersion.postStoryCalendarDate.isNotBlank() -> targetVersion.postStoryCalendarDate
                nextSnapshot != null && nextSnapshot.preStoryCalendarDate.isNotBlank() -> nextSnapshot.preStoryCalendarDate
                latestEvent != null && latestEvent.storyCalendarDateStr.isNotBlank() -> latestEvent.storyCalendarDateStr
                targetMsgCount <= 1 -> if (bot.hasExplicitStoryDate) bot.storyCalendarDate else ""
                else -> bot.storyCalendarDate
            }

            val restoredSceneTime = when {
                targetVersion != null -> targetVersion.postSceneTime
                nextSnapshot != null -> nextSnapshot.preSceneTime
                targetMsgCount <= 1 -> ""
                else -> bot.sceneTime
            }

            val baseRestoredWorldAtm = when {
                targetVersion != null && targetVersion.postWorldAtmosphereJson.isNotBlank() -> targetVersion.postWorldAtmosphereJson
                nextSnapshot != null && nextSnapshot.preWorldAtmosphereJson.isNotBlank() -> nextSnapshot.preWorldAtmosphereJson
                else -> bot.worldAtmosphere
            }
            val restoredWorldAtm = if (restoredSceneTime.isNotBlank()) {
                try {
                    val ws = WorldState.fromJson(baseRestoredWorldAtm)
                    val prettyTimeOfDay = TimePerceptionEngine.prettySceneTime(restoredSceneTime)
                        .ifBlank { ws.meso.timeOfDay }
                    ws.copy(meso = ws.meso.copy(timeOfDay = prettyTimeOfDay)).toJson()
                } catch (_: Exception) {
                    baseRestoredWorldAtm
                }
            } else {
                baseRestoredWorldAtm
            }

            val (_, _, computedAge) = TimePerceptionEngine.advanceCalendarDateAndCheckAge(
                currentCalendarDateStr = restoredCalDate,
                currentDayCounter = restoredDayCounter,
                elapsedDaysToAdd = 0,
                birthDateStr = bot.birthDate,
                initialAge = bot.initialAge
            )
            val restoredAge = when {
                nextSnapshot != null && nextSnapshot.preCurrentAge > 0 && restoredCalDate.isBlank() -> nextSnapshot.preCurrentAge
                else -> computedAge
            }

            if (lastMainHistory != null) {
                val restoredEmotionJson = lastMainHistory.fullVectorJson
                botDao.insertOrUpdate(
                    bot.copy(
                        emotionState = restoredEmotionJson,
                        previousEmotionState = restoredEmotionJson,
                        worldAtmosphere = restoredWorldAtm,
                        storyCalendarDate = restoredCalDate,
                        storyDayCounter = restoredDayCounter,
                        currentAge = restoredAge,
                        sceneTime = restoredSceneTime,
                        lastMessageTimestamp = targetTimestamp,
                        updatedAt = targetTimestamp
                    )
                )
            } else {
                val baseline = getStoredBaselineResult(bot).baselineEmotionState.toJson()
                botDao.insertOrUpdate(
                    bot.copy(
                        emotionState = baseline,
                        previousEmotionState = baseline,
                        worldAtmosphere = restoredWorldAtm,
                        storyCalendarDate = restoredCalDate,
                        storyDayCounter = restoredDayCounter,
                        currentAge = restoredAge,
                        sceneTime = restoredSceneTime,
                        lastMessageTimestamp = targetTimestamp,
                        updatedAt = targetTimestamp
                    )
                )
            }

            try {
                val existingRoutines = routineDao.getRoutinesForBot(botId)
                for (routine in existingRoutines) {
                    val lastKey = routine.lastMentionedStoryDate
                    val shouldReset = if (lastKey.isBlank()) {
                        false
                    } else if (lastKey.startsWith("DAY_", ignoreCase = true)) {
                        val mentionedDay = lastKey.substringAfter("_").toLongOrNull() ?: Long.MAX_VALUE
                        mentionedDay > restoredDayCounter || targetMsgCount <= 1
                    } else {
                        restoredCalDate.isBlank() || lastKey > restoredCalDate || targetMsgCount <= 1
                    }
                    if (shouldReset) {
                        routineDao.updateRoutine(routine.copy(lastMentionedStoryDate = ""))
                    }
                }
            } catch (ce: CancellationException) { throw ce } catch (_: Exception) {}

            val remainingCast = castMemberDao.getCastMembersForBot(botId)
            for (member in remainingCast) {
                val charHistory = emotionHistoryDao.getLatestCharacterHistoryBeforeOrAt(botId, member.name, targetMsgCount)
                if (charHistory != null) {
                    val restoredCharState = EmotionState.fromJson(charHistory.fullVectorJson)
                    castMemberDao.updateCastMember(
                        member.copy(
                            affectionScore = restoredCharState.affection,
                            consecutivePositiveCount = restoredCharState.consecutivePositiveCount,
                            dailyAffectionGain = restoredCharState.dailyAffectionGain,
                            lastGainResetDate = restoredCharState.lastGainResetDate,
                            peakAffectionScore = restoredCharState.peakAffectionScore,
                            recoveryLockUntilMessageCount = restoredCharState.recoveryLockUntilMessageCount
                        )
                    )
                    emotionDao.insertOrUpdate(
                        CharacterEmotionEntity(
                            botId = botId,
                            characterName = member.name,
                            emotionState = charHistory.fullVectorJson
                        )
                    )
                } else {
                    castMemberDao.updateCastMember(
                        member.copy(
                            affectionScore = 50,
                            consecutivePositiveCount = 0,
                            dailyAffectionGain = 0,
                            peakAffectionScore = 50,
                            recoveryLockUntilMessageCount = 0
                        )
                    )
                    emotionDao.deleteByCharacterName(botId, member.name)
                }
            }

            updateCastMembersAgeForBot(botId, restoredCalDate)
            true
        }

        if (rewound) {
            onClearCloneCaches(botId)
            invalidateMemoryCaches(botId)
            autoBackupToStorage()
        }
        return rewound
    }
}
