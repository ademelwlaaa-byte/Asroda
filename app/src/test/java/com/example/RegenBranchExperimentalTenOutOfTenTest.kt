package com.example

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.BotEntity
import com.example.data.local.EntityRelationEntity
import com.example.data.local.MemoryCheckpointEntity
import com.example.data.local.MemoryEventEntity
import com.example.data.local.MemoryFactEntity
import com.example.data.local.MessageEntity
import com.example.data.local.MilestoneEntity
import com.example.data.local.TurnRollbackSnapshotEntity
import com.example.data.managers.MultiBotSceneCoordinator
import com.example.data.repository.EmochiRepository
import com.example.ui.components.MemoryTimelineBuilder
import com.example.ui.components.TimelineEntryCategory
import com.example.ui.screens.formatCompactTokens
import com.example.ui.viewmodel.TokenContextMetrics
import com.example.util.AppFeatureFlags
import com.example.util.DynamicDifficultyCalibrator
import com.example.util.SceneImageGenerator
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RegenBranchExperimentalTenOutOfTenTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var repository: EmochiRepository

    private fun testBot(
        id: String,
        aiName: String = "Ayla",
        universeName: String = "",
        emotionState: String = """{"mood":"nötr","intensity":5,"affection":50,"trust":50,"tension":10}""",
        worldAtmosphere: String = """{"mood":"sakin","intensity":5,"currentEvent":""}""",
        storyDayCounter: Long = 1L,
        sceneTime: String = "",
        baseAffectionDifficulty: Double = 1.0,
        parentBotId: String = "",
        rootBotId: String = "",
        branchLabel: String = "",
        branchCreatedAt: Long = 0L
    ): BotEntity = BotEntity(
        id = id,
        mode = "personal",
        aiName = aiName,
        aiPersonality = "Sıcak, zeki ve meraklı",
        scenario = "Eski bir sahil kasabasında karşılaşma",
        universeName = universeName,
        keyCharactersJson = "[]",
        userCharName = "Sen",
        userCharDesc = "Gezgin",
        openingMessage = "Merhaba.",
        writingStyle = "rp",
        intensity = "normal",
        emotionState = emotionState,
        worldAtmosphere = worldAtmosphere,
        storyDayCounter = storyDayCounter,
        sceneTime = sceneTime,
        baseAffectionDifficulty = baseAffectionDifficulty,
        parentBotId = parentBotId,
        rootBotId = rootBotId,
        branchLabel = branchLabel,
        branchCreatedAt = branchCreatedAt
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AppFeatureFlags.init(context)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = EmochiRepository(db, context)
    }

    @After
    fun tearDown() {
        AppFeatureFlags.setSceneImage(false)
        AppFeatureFlags.setMultiBotScene(false)
        AppFeatureFlags.setDynamicDifficulty(false)
        AppFeatureFlags.setMemoryTimeline(false)
        AppFeatureFlags.setTokenCounter(false)
        db.close()
    }

    // -------------------------------------------------------------------------
    // GROUP 1: Room v50 -> v51 Safe Migration (Zero Data Loss, No Destructive)
    // -------------------------------------------------------------------------
    @Test
    fun migration50To51_preservesExistingDataAndCreatesVersionTableAndNewColumns() {
        assertEquals(51, AppDatabase.CURRENT_SCHEMA_VERSION)
        assertTrue(AppDatabase.validateMigrationChain())
        assertEquals(50, AppDatabase.MIGRATION_50_51.startVersion)
        assertEquals(51, AppDatabase.MIGRATION_50_51.endVersion)

        val dbName = "test_mig_50_51_${System.nanoTime()}.db"
        val dbFile = context.getDatabasePath(dbName)
        if (dbFile.exists()) dbFile.delete()

        val callback = object : SupportSQLiteOpenHelper.Callback(50) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `bots` (
                        `id` TEXT NOT NULL PRIMARY KEY,
                        `aiName` TEXT NOT NULL DEFAULT ''
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `messages` (
                        `id` TEXT NOT NULL PRIMARY KEY,
                        `botId` TEXT NOT NULL,
                        `role` TEXT NOT NULL,
                        `text` TEXT NOT NULL,
                        `timestamp` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `turn_rollback_snapshots` (
                        `messageId` TEXT NOT NULL PRIMARY KEY,
                        `botId` TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("INSERT INTO bots (id, aiName) VALUES ('bot_legacy', 'Ayla')")
                db.execSQL("INSERT INTO messages (id, botId, role, text, timestamp) VALUES ('m_legacy', 'bot_legacy', 'assistant', 'Eski mesaj', 12345)")
                db.execSQL("INSERT INTO turn_rollback_snapshots (messageId, botId) VALUES ('m_legacy', 'bot_legacy')")
            }

            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }

        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(callback)
                .build()
        )

        try {
            val writable = helper.writableDatabase
            AppDatabase.MIGRATION_50_51.migrate(writable)

            // Verify pre-existing bot row survived with defaults on new columns
            writable.query(
                "SELECT aiName, parentBotId, rootBotId, branchedFromMessageId, branchPointPreview, branchLabel, branchCreatedAt, activeGuestBotIdsJson FROM bots WHERE id = 'bot_legacy'"
            ).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Ayla", c.getString(0))
                assertEquals("", c.getString(1))
                assertEquals("", c.getString(2))
                assertEquals("", c.getString(3))
                assertEquals("", c.getString(4))
                assertEquals("", c.getString(5))
                assertEquals(0L, c.getLong(6))
                assertEquals("[]", c.getString(7))
            }

            // Verify pre-existing message survived with defaults on new columns
            writable.query(
                "SELECT text, activeVersionIndex, versionCount, speakerBotId, speakerName, sceneImagePath, sceneImagePrompt FROM messages WHERE id = 'm_legacy'"
            ).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Eski mesaj", c.getString(0))
                assertEquals(0, c.getInt(1))
                assertEquals(1, c.getInt(2))
                assertEquals("", c.getString(3))
                assertEquals("", c.getString(4))
                assertEquals("", c.getString(5))
                assertEquals("", c.getString(6))
            }

            // Verify turn_rollback_snapshots has preBaseAffectionDifficulty default 1.0
            writable.query("SELECT preBaseAffectionDifficulty FROM turn_rollback_snapshots WHERE messageId = 'm_legacy'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1.0, c.getDouble(0), 0.001)
            }

            // Verify message_versions table exists and accepts rows matching schema v51
            writable.execSQL(
                """
                INSERT INTO message_versions (
                    messageId, botId, versionIndex, text, provider, createdAt,
                    postEmotionStateJson, postWorldAtmosphereJson, postStoryDayCounter,
                    postStoryCalendarDate, postSceneTime, postCastSnapshotJson
                ) VALUES (
                    'm_legacy', 'bot_legacy', 0, 'Eski mesaj', 'test', 12345,
                    '{}', '{}', 1, '', '', '{}'
                )
                """.trimIndent()
            )
            writable.query("SELECT COUNT(*) FROM message_versions WHERE messageId = 'm_legacy'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1, c.getInt(0))
            }
        } finally {
            helper.close()
            dbFile.delete()
        }
    }

    // -------------------------------------------------------------------------
    // GROUP 2: Non-Swipe Response Version Switching & 10-Version Cap
    // -------------------------------------------------------------------------
    @Test
    fun responseVersionSwitching_preservesOriginalAndAtomicallyRestoresStateAcrossVersions() = runBlocking {
        val bot = testBot(
            id = "bot_ver_test",
            aiName = "Ayla",
            emotionState = """{"affection":55,"trust":50,"mood":"warm"}""",
            storyDayCounter = 2L,
            sceneTime = "Sabah",
            worldAtmosphere = "Sakin"
        )
        db.botDao().insertOrUpdate(bot)

        val userMsg = MessageEntity(
            id = "u1",
            botId = bot.id,
            role = "user",
            text = "Merhaba Ayla",
            timestamp = 1000L
        )
        val aiMsg = MessageEntity(
            id = "a1",
            botId = bot.id,
            role = "assistant",
            text = "İlk yanıt v0",
            provider = "Gemini",
            timestamp = 2000L
        )
        db.messageDao().insertMessage(userMsg)
        db.messageDao().insertMessage(aiMsg)

        // Seed v0
        val seeded = repository.ensureInitialMessageVersion(bot.id, aiMsg)
        assertNotNull(seeded)
        assertEquals(0, seeded!!.versionIndex)

        // Regenerate #1 -> v1 with updated bot state
        val botV1 = bot.copy(
            emotionState = """{"affection":70,"trust":65,"mood":"happy"}""",
            storyDayCounter = 3L,
            sceneTime = "Öğle",
            worldAtmosphere = "Neşeli"
        )
        db.botDao().insertOrUpdate(botV1)
        val msgAfterV1 = repository.appendAndActivateMessageVersion(
            botId = bot.id,
            messageId = aiMsg.id,
            newText = "İkinci yanıt v1",
            newProvider = "Gemini"
        )
        assertNotNull(msgAfterV1)
        assertEquals(1, msgAfterV1!!.activeVersionIndex)
        assertEquals(2, msgAfterV1.versionCount)

        // Regenerate #2 -> v2 with updated bot state
        val botV2 = bot.copy(
            emotionState = """{"affection":85,"trust":80,"mood":"excited"}""",
            storyDayCounter = 4L,
            sceneTime = "Gece",
            worldAtmosphere = "Gizemli"
        )
        db.botDao().insertOrUpdate(botV2)
        val msgAfterV2 = repository.appendAndActivateMessageVersion(
            botId = bot.id,
            messageId = aiMsg.id,
            newText = "Üçüncü yanıt v2",
            newProvider = "Gemini"
        )
        assertNotNull(msgAfterV2)
        assertEquals(2, msgAfterV2!!.activeVersionIndex)
        assertEquals(3, msgAfterV2.versionCount)
        assertEquals("Üçüncü yanıt v2", msgAfterV2.text)

        // Switch atomically back to v0
        val switchedTo0 = repository.switchLatestAssistantVersionAtomic(bot.id, aiMsg.id, 0)
        assertNotNull(switchedTo0)
        assertEquals("İlk yanıt v0", switchedTo0!!.text)
        assertEquals(0, switchedTo0.versionIndex)
        val msgAfterSwitch0 = db.messageDao().getMessageById(aiMsg.id)!!
        assertEquals("İlk yanıt v0", msgAfterSwitch0.text)
        assertEquals(0, msgAfterSwitch0.activeVersionIndex)
        assertEquals(3, msgAfterSwitch0.versionCount)
        val botAfterV0 = db.botDao().getBotById(bot.id)!!
        assertEquals(2L, botAfterV0.storyDayCounter)
        assertEquals("Sabah", botAfterV0.sceneTime)
        assertTrue(botAfterV0.emotionState.contains("55"))

        // Switch atomically forward to v2
        val switchedTo2 = repository.switchLatestAssistantVersionAtomic(bot.id, aiMsg.id, 2)
        assertNotNull(switchedTo2)
        assertEquals("Üçüncü yanıt v2", switchedTo2!!.text)
        assertEquals(2, switchedTo2.versionIndex)
        val msgAfterSwitch2 = db.messageDao().getMessageById(aiMsg.id)!!
        assertEquals("Üçüncü yanıt v2", msgAfterSwitch2.text)
        assertEquals(2, msgAfterSwitch2.activeVersionIndex)
        val botAfterV2 = db.botDao().getBotById(bot.id)!!
        assertEquals(4L, botAfterV2.storyDayCounter)
        assertEquals("Gece", botAfterV2.sceneTime)
        assertTrue(botAfterV2.emotionState.contains("85"))

        // Verify 10-version cap ALWAYS protects versionIndex == 0 ("İlk Yanıt")
        for (i in 3..12) {
            repository.appendAndActivateMessageVersion(
                botId = bot.id,
                messageId = aiMsg.id,
                newText = "Yanıt v$i",
                newProvider = "Gemini"
            )
        }
        val allVersions = repository.getMessageVersions(aiMsg.id)
        assertEquals(10, allVersions.size)
        assertEquals(0, allVersions.first().versionIndex)
        assertEquals("İlk yanıt v0", allVersions.first().text)
    }

    // -------------------------------------------------------------------------
    // GROUP 3: AAA Time-Sliced Conversation Branching (Zero Future Leakage)
    // -------------------------------------------------------------------------
    @Test
    fun forkConversationAtMessage_isStrictlyTimeSlicedAndLeavesOriginalUntouched() = runBlocking {
        val rootBot = testBot(
            id = "bot_root",
            aiName = "Aiden",
            storyDayCounter = 5L,
            emotionState = """{"affection":90,"trust":90,"mood":"romantic"}""",
            sceneTime = "Gece Yarısı",
            worldAtmosphere = "Fırtına"
        )
        db.botDao().insertOrUpdate(rootBot)

        val msgs = (1..10).map { i ->
            MessageEntity(
                id = "m_$i",
                botId = rootBot.id,
                role = if (i % 2 == 1) "user" else "assistant",
                text = "Mesaj #$i içeriği",
                timestamp = i * 1000L
            )
        }
        msgs.forEach { db.messageDao().insertMessage(it) }

        // Save historical pre-turn snapshot for message #6 (holds exact state right after message #5!)
        db.turnRollbackSnapshotDao().upsert(
            TurnRollbackSnapshotEntity(
                messageId = "m_6",
                botId = rootBot.id,
                userMessageId = "m_5",
                turnStartedAt = 6000L,
                turnCompletedAt = 6050L,
                preBotEmotionJson = """{"affection":52,"trust":48,"mood":"curious"}""",
                preBotPrevEmotionJson = """{"affection":50,"trust":45,"mood":"neutral"}""",
                preWorldAtmosphereJson = "Puslu",
                preStoryDayCounter = 2L,
                preSceneTime = "Akşamüstü",
                preBaseAffectionDifficulty = 1.15
            )
        )

        // Facts, events, checkpoints, relations, milestones split before (<= 5000 / <= idx 5) and after
        db.memoryFactDao().insertFact(
            MemoryFactEntity(
                botId = rootBot.id,
                subject = "Aiden",
                key = "geçmiş_sır",
                value = "Geçmiş bilgi",
                lastConfirmedAt = 3000L
            )
        )
        db.memoryFactDao().insertFact(
            MemoryFactEntity(
                botId = rootBot.id,
                subject = "Aiden",
                key = "gelecek_sır",
                value = "Gelecek spoiler",
                lastConfirmedAt = 8000L
            )
        )

        db.memoryEventDao().insertEvent(
            MemoryEventEntity(
                botId = rootBot.id,
                description = "Geçmiş olay",
                timestamp = 4000L,
                realWorldTimestamp = 4000L,
                storyDayIndex = 1L
            )
        )
        db.memoryEventDao().insertEvent(
            MemoryEventEntity(
                botId = rootBot.id,
                description = "Gelecek olay",
                timestamp = 9000L,
                realWorldTimestamp = 9000L,
                storyDayIndex = 4L
            )
        )

        db.memoryCheckpointDao().insertCheckpoint(
            MemoryCheckpointEntity(
                botId = rootBot.id,
                checkpointNumber = 1,
                summaryText = "İlk 4 mesaj",
                messageRangeStart = 1,
                messageRangeEnd = 4,
                timestamp = 4000L
            )
        )
        db.memoryCheckpointDao().insertCheckpoint(
            MemoryCheckpointEntity(
                botId = rootBot.id,
                checkpointNumber = 2,
                summaryText = "Sonraki mesajlar",
                messageRangeStart = 5,
                messageRangeEnd = 9,
                timestamp = 9000L
            )
        )

        db.entityRelationDao().insertRelation(
            EntityRelationEntity(
                botId = rootBot.id,
                sourceEntityName = "Aiden",
                relationType = "müttefik",
                targetEntityName = "Sen",
                confidence = "certain",
                createdAtMessageIndex = 3
            )
        )
        db.entityRelationDao().insertRelation(
            EntityRelationEntity(
                botId = rootBot.id,
                sourceEntityName = "Aiden",
                relationType = "düşman",
                targetEntityName = "Loki",
                confidence = "certain",
                createdAtMessageIndex = 8
            )
        )

        db.milestoneDao().insertMilestone(
            MilestoneEntity(
                id = "ms_past",
                botId = rootBot.id,
                type = "story_first_meet",
                title = "İlk Tanışma",
                emoji = "✨",
                affectionAtTime = 50,
                trustAtTime = 45,
                reachedAt = 2500L
            )
        )
        db.milestoneDao().insertMilestone(
            MilestoneEntity(
                id = "ms_future",
                botId = rootBot.id,
                type = "story_betrayal",
                title = "İhanet",
                emoji = "⚡",
                affectionAtTime = 20,
                trustAtTime = 10,
                reachedAt = 9500L
            )
        )

        // Fork at message #5 (ts = 5000L, idx = 5)
        val forkedBot = repository.forkConversationAtMessage(
            sourceBotId = rootBot.id,
            targetMessageId = "m_5",
            customBranchLabel = "Kaleden Kaçış"
        )
        assertNotNull(forkedBot)
        forkedBot!!

        // Verify lineage metadata
        assertEquals(rootBot.id, forkedBot.parentBotId)
        assertEquals(rootBot.id, forkedBot.rootBotId)
        assertEquals("m_5", forkedBot.branchedFromMessageId)
        assertEquals("Kaleden Kaçış", forkedBot.branchLabel)
        assertTrue(forkedBot.branchPointPreview.contains("Mesaj #5"))

        // Verify historical emotion & world state restored from snapshot at m_6
        assertEquals(2L, forkedBot.storyDayCounter)
        assertEquals("Akşamüstü", forkedBot.sceneTime)
        assertEquals("Puslu", forkedBot.worldAtmosphere)
        assertTrue(forkedBot.emotionState.contains("52"))
        assertEquals(1.15, forkedBot.baseAffectionDifficulty, 0.001)

        // Original conversation MUST remain 100% untouched
        assertEquals(10, db.messageDao().getMessagesForBotList(rootBot.id).size)
        assertEquals(2, db.memoryFactDao().getActiveFacts(rootBot.id).size)
        assertEquals(2, db.memoryEventDao().getActiveEvents(rootBot.id).size)

        // Forked branch MUST contain ONLY records <= msg #5 (ZERO future leakage!)
        val branchMsgs = db.messageDao().getMessagesForBotList(forkedBot.id)
        assertEquals(5, branchMsgs.size)
        assertTrue(branchMsgs.all { it.timestamp <= 5000L })

        val branchFacts = db.memoryFactDao().getActiveFacts(forkedBot.id)
        assertEquals(1, branchFacts.size)
        assertEquals("Geçmiş bilgi", branchFacts.first().value)

        val branchEvents = db.memoryEventDao().getActiveEvents(forkedBot.id)
        assertEquals(1, branchEvents.size)
        assertEquals("Geçmiş olay", branchEvents.first().description)

        val branchCheckpoints = db.memoryCheckpointDao().getCheckpointsForBot(forkedBot.id)
        assertEquals(1, branchCheckpoints.size)
        assertEquals(1, branchCheckpoints.first().checkpointNumber)

        val branchRelations = db.entityRelationDao().getRelationsForBot(forkedBot.id)
        assertEquals(1, branchRelations.size)
        assertEquals("müttefik", branchRelations.first().relationType)

        val branchMilestones = db.milestoneDao().getMilestonesForBot(forkedBot.id)
        assertEquals(1, branchMilestones.size)
        assertEquals("story_first_meet", branchMilestones.first().type)

        // Branch family lookup returns both root and child
        val family = repository.getBranchFamily(forkedBot.id)
        assertEquals(2, family.size)
        assertEquals(rootBot.id, family.first().id)
        assertEquals(forkedBot.id, family.last().id)
    }

    // -------------------------------------------------------------------------
    // GROUP 4: Scene Image Generator (URL, Fallback, LRU Cap, Strict OFF Guard)
    // -------------------------------------------------------------------------
    @Test
    fun sceneImageGenerator_respectsFeatureFlagOffAndEnforcesLruCacheCap() = runBlocking {
        val bot = testBot(
            id = "bot_scene_img",
            aiName = "Aria",
            universeName = "Kızıl Saat Kulesi",
            worldAtmosphere = "Yağmurlu gece",
            sceneTime = "Gece"
        )

        // 1. Pollinations URL format
        val url = SceneImageGenerator.buildPollinationsImageUrl(
            prompt = "rainy gothic clocktower night",
            seed = 4242
        )
        assertTrue(url.startsWith("https://image.pollinations.ai/prompt/"))
        assertTrue(url.contains("width=768"))
        assertTrue(url.contains("height=432"))
        assertTrue(url.contains("nologo=true"))
        assertTrue(url.contains("seed=4242"))

        // 2. Deterministic TR->EN fallback prompt
        val fallbackPrompt = SceneImageGenerator.buildDeterministicFallbackPrompt(
            bot = bot,
            messageText = "Yağmur altında eski şato kapısında bekliyordu."
        )
        assertTrue(fallbackPrompt.isNotBlank())
        assertTrue(fallbackPrompt.contains("rainy", ignoreCase = true) || fallbackPrompt.contains("gothic", ignoreCase = true))

        // 3. When flag is OFF -> ZERO network calls allowed!
        AppFeatureFlags.setSceneImage(false)
        val networkCalls = AtomicInteger(0)
        val blockedResult = SceneImageGenerator.generateAndCacheSceneImage(
            context = context,
            bot = bot,
            messageId = "msg_blocked",
            messageText = "Test sahnesi",
            imageFetcher = {
                networkCalls.incrementAndGet()
                ByteArray(128) { 1 }
            }
        )
        assertFalse(blockedResult.success)
        assertEquals(0, networkCalls.get())

        // 4. When flag is ON -> caches Micro-WebP and enforces LRU cap
        AppFeatureFlags.setSceneImage(true)
        SceneImageGenerator.deleteSceneImagesForBot(context, bot.id)
        val res1 = SceneImageGenerator.generateAndCacheSceneImage(
            context = context,
            bot = bot,
            messageId = "msg_1",
            messageText = "İlk sahne",
            maxCacheBytes = 1024L * 1024L,
            imageFetcher = {
                networkCalls.incrementAndGet()
                ByteArray(350) { 7 }
            }
        )
        assertTrue(res1.success)
        assertEquals(1, networkCalls.get())
        val f1 = File(res1.filePath)
        assertTrue(f1.exists())
        assertTrue(f1.length() > 0L)
        f1.setLastModified(System.currentTimeMillis() - 10_000L)

        // Cap strictly below 2 files so adding msg_2 MUST evict the older msg_1 regardless of WebP compression ratio
        val tightLruCapBytes = (f1.length() + 1L).coerceAtLeast(1L)
        val res2 = SceneImageGenerator.generateAndCacheSceneImage(
            context = context,
            bot = bot,
            messageId = "msg_2",
            messageText = "İkinci sahne",
            maxCacheBytes = tightLruCapBytes,
            imageFetcher = {
                networkCalls.incrementAndGet()
                ByteArray(350) { 9 }
            }
        )
        assertTrue(res2.success)
        val f2 = File(res2.filePath)
        assertTrue(f2.exists())
        assertFalse("Oldest file should be evicted by LRU cap", f1.exists())

        SceneImageGenerator.deleteSceneImagesForBot(context, bot.id)
    }

    // -------------------------------------------------------------------------
    // GROUP 5: Multi-Bot Scene Coordinator (@Mention, Max 2 Guests, Speaker Persistence)
    // -------------------------------------------------------------------------
    @Test
    fun multiBotSceneCoordinator_routesMentionsEnforcesMaxTwoAndPersistsSpeaker() = runBlocking {
        val host = testBot(id = "host_1", aiName = "Ayla")
        val guest1 = testBot(id = "guest_1", aiName = "Aiden")
        val guest2 = testBot(id = "guest_2", aiName = "Aria")
        val guest3 = testBot(id = "guest_3", aiName = "Loki")

        // Max 2 guest cap + self exclusion
        var json = MultiBotSceneCoordinator.addGuestBotId("[]", host.id, host.id)
        assertEquals(emptyList<String>(), MultiBotSceneCoordinator.parseGuestBotIds(json))
        json = MultiBotSceneCoordinator.addGuestBotId(json, host.id, guest1.id)
        json = MultiBotSceneCoordinator.addGuestBotId(json, host.id, guest2.id)
        json = MultiBotSceneCoordinator.addGuestBotId(json, host.id, guest3.id) // Should be rejected (>2)
        assertEquals(listOf("guest_1", "guest_2"), MultiBotSceneCoordinator.parseGuestBotIds(json))

        // @Mention routing targets only mentioned guest
        val mentionPlan = MultiBotSceneCoordinator.planTurnSpeakers(
            hostBot = host,
            guestBots = listOf(guest1, guest2),
            userMessageText = "@Aria bu konuda ne düşünüyorsun?"
        )
        assertEquals(listOf("guest_2"), mentionPlan.speakers.map { it.id })
        assertEquals("guest_2", mentionPlan.explicitlyMentionedBotId)

        // General turn plans sequential speakers: host -> guest1 -> guest2
        val generalPlan = MultiBotSceneCoordinator.planTurnSpeakers(
            hostBot = host,
            guestBots = listOf(guest1, guest2),
            userMessageText = "Herkes hazır mı?"
        )
        assertEquals(listOf("host_1", "guest_1", "guest_2"), generalPlan.speakers.map { it.id })

        // Speaker isolation directive explicitly forbids speaking for other participants
        val directive = MultiBotSceneCoordinator.buildMultiBotIsolationDirective(
            speakingBot = guest1,
            otherParticipants = listOf(host, guest2),
            isGuestTurn = true
        )
        assertTrue(directive.contains("Aiden"))
        assertTrue(directive.contains("Ayla"))
        assertTrue(directive.contains("Aria"))

        // Persist speakerBotId & speakerName on MessageEntity in Room
        db.botDao().insertOrUpdate(host)
        db.messageDao().insertMessage(
            MessageEntity(
                id = "guest_msg_1",
                botId = host.id,
                role = "assistant",
                text = "Ben hazırım!",
                timestamp = 5000L,
                speakerBotId = guest1.id,
                speakerName = guest1.aiName
            )
        )
        val saved = db.messageDao().getMessageById("guest_msg_1")!!
        assertEquals("guest_1", saved.speakerBotId)
        assertEquals("Aiden", saved.speakerName)
    }

    // -------------------------------------------------------------------------
    // GROUP 6: Memory Timeline, Token Counter, Dynamic Difficulty & Reactive Flags
    // -------------------------------------------------------------------------
    @Test
    fun timelineTokenCounterDynamicDifficultyAndReactiveFlags_workEndToEnd() {
        // 1. MemoryTimelineBuilder chronological grouping + filtering
        val events = listOf(
            MemoryEventEntity(id = 1L, botId = "b1", description = "Kalede gizli kapı bulundu", timestamp = 1000L, realWorldTimestamp = 1000L, storyDayIndex = 1L, importanceScore = 8),
            MemoryEventEntity(id = 2L, botId = "b1", description = "Limanda fırtına çıktı", timestamp = 5000L, realWorldTimestamp = 5000L, storyDayIndex = 3L, importanceScore = 7)
        )
        val checkpoints = listOf(
            MemoryCheckpointEntity(id = 1L, botId = "b1", checkpointNumber = 1, summaryText = "İlk bölüm özeti", messageRangeStart = 1, messageRangeEnd = 10, timestamp = 2000L)
        )
        val milestones = listOf(
            MilestoneEntity(id = "ms1", botId = "b1", type = "trust_50", title = "Güven Bağı", emoji = "💜", reachedAt = 5500L, affectionAtTime = 60, trustAtTime = 55)
        )
        val branches = listOf(
            testBot(id = "br1", parentBotId = "b1", rootBotId = "b1", branchLabel = "Liman Kaçışı", storyDayCounter = 3L, branchCreatedAt = 6000L)
        )

        val allGroups = MemoryTimelineBuilder.buildChronologicalGroups(
            events = events,
            checkpoints = checkpoints,
            milestones = milestones,
            childBranches = branches,
            filterCategory = TimelineEntryCategory.ALL,
            searchQuery = ""
        )
        assertEquals(2, allGroups.size)
        assertEquals(1L, allGroups[0].storyDay)
        assertEquals(3L, allGroups[1].storyDay)
        assertEquals(5, allGroups.sumOf { it.entries.size })

        val searchGroups = MemoryTimelineBuilder.buildChronologicalGroups(
            events = events,
            checkpoints = checkpoints,
            milestones = milestones,
            childBranches = branches,
            filterCategory = TimelineEntryCategory.MEMORY,
            searchQuery = "fırtına"
        )
        assertEquals(1, searchGroups.size)
        assertEquals(1, searchGroups.first().entries.size)
        assertTrue(searchGroups.first().entries.first().detail.contains("fırtına"))

        // 2. TokenContextMetrics fillFraction & compact formatting
        val metrics = TokenContextMetrics(
            systemTokens = 1000,
            memoryTokens = 1400,
            messagesTokens = 3600,
            contextWindowTokens = 10_000
        )
        assertEquals(6000, metrics.totalEstimatedTokens)
        assertEquals(0.6f, metrics.fillFraction, 0.001f)
        assertEquals(60, metrics.fillPercent)
        assertEquals("6.0K", formatCompactTokens(6000L))
        assertEquals("128.0K", formatCompactTokens(128_000L))

        // 3. DynamicDifficultyCalibrator Turkish tier labels & reason storage
        assertEquals("Yumuşak", DynamicDifficultyCalibrator.resolveTierLabelTr(1.65f))
        assertEquals("Dengeli", DynamicDifficultyCalibrator.resolveTierLabelTr(1.00f))
        assertEquals("Zorlu", DynamicDifficultyCalibrator.resolveTierLabelTr(0.80f))
        assertEquals("Çetin", DynamicDifficultyCalibrator.resolveTierLabelTr(0.60f))
        DynamicDifficultyCalibrator.recordLastCalibrationReason("b1", "Uzun ve duygusal yanıt → +0.05")
        assertEquals("Uzun ve duygusal yanıt → +0.05", DynamicDifficultyCalibrator.getLastCalibrationReason("b1"))
        DynamicDifficultyCalibrator.clearLastCalibrationReason("b1")
        assertEquals("", DynamicDifficultyCalibrator.getLastCalibrationReason("b1"))

        // 4. Reactive StateFlow flags toggle immediately with zero restart
        AppFeatureFlags.setSceneImage(true)
        AppFeatureFlags.setMultiBotScene(true)
        AppFeatureFlags.setDynamicDifficulty(true)
        AppFeatureFlags.setMemoryTimeline(true)
        AppFeatureFlags.setTokenCounter(true)

        assertTrue(AppFeatureFlags.sceneImage.value)
        assertTrue(AppFeatureFlags.multiBotScene.value)
        assertTrue(AppFeatureFlags.dynamicDifficulty.value)
        assertTrue(AppFeatureFlags.memoryTimeline.value)
        assertTrue(AppFeatureFlags.tokenCounter.value)

        AppFeatureFlags.setTokenCounter(false)
        assertFalse(AppFeatureFlags.tokenCounter.value)
    }
}
