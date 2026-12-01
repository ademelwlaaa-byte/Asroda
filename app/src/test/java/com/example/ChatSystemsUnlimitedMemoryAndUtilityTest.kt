package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.BotEntity
import com.example.data.local.CastMemberEntity
import com.example.data.local.CharacterEmotionEntity
import com.example.data.local.EmotionState
import com.example.data.local.MemoryCheckpointEntity
import com.example.data.local.MemoryFactEntity
import com.example.data.local.MessageEntity
import com.example.data.local.SensitiveTriggerEntity
import com.example.data.local.isArchived
import com.example.data.managers.PendingUtilityTurn
import com.example.data.managers.UtilityAiCoordinator
import com.example.data.repository.CastDetectorEngine
import com.example.data.repository.EmochiRepository
import com.example.data.repository.LivingMemoryPolicy
import com.example.data.repository.MemoryEngine
import com.example.data.repository.MemoryTier
import com.example.data.repository.TimePerceptionEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatSystemsUnlimitedMemoryAndUtilityTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var repo: EmochiRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = EmochiRepository(db, context)
    }

    @After
    fun tearDown() {
        repo.close()
        db.close()
    }

    private fun makeBot(botId: String = "bot_v2_test"): BotEntity = BotEntity(
        id = botId,
        mode = "personal",
        aiName = "Aiden",
        aiPersonality = "Kararlı, korumacı, keskin zekalı",
        scenario = "İstanbul'da yağmurlu bir gece operasyonu",
        universeName = "",
        keyCharactersJson = "[]",
        userCharName = "Eren",
        userCharDesc = "Stratejist",
        openingMessage = "Hazır mısın?",
        writingStyle = "novel",
        intensity = "normal",
        storyDayCounter = 1L
    )

    // ── Test 1: 4-Tier Unlimited Memory & Cold Archive Re-Warming ───────────

    @Test
    fun test1_fourTierMemoryColdArchivingAndReWarming() = runBlocking {
        val botId = "bot_tier_rewarm"
        val bot = makeBot(botId)
        repo.saveBot(bot)

        // Insert CORE (L1 permanent), EPHEMERAL (TTL=5d / 40 msgs), and ARC (TTL=14d)
        assertTrue(
            repo.upsertNeuralVaultFact(
                botId = botId,
                subject = "Eren",
                key = "kimlik",
                value = "Eren eski bir kriptografi uzmanıdır",
                tier = MemoryTier.CORE,
                importance = 9,
                storyDay = 1L,
                currentMessageCount = 10
            )
        )
        assertTrue(
            repo.upsertNeuralVaultFact(
                botId = botId,
                subject = "Eren",
                key = "eşya",
                value = "Babasından kalma altın cep saati taşıyor",
                tier = MemoryTier.EPHEMERAL,
                ttlDays = 5,
                importance = 5,
                storyDay = 1L,
                currentMessageCount = 10
            )
        )
        assertTrue(
            repo.upsertNeuralVaultFact(
                botId = botId,
                subject = "Aiden",
                key = "görev",
                value = "Kırık köprü planını gizli kasadan kurtarmalı",
                tier = MemoryTier.ARC,
                ttlDays = 14,
                importance = 7,
                storyDay = 1L,
                currentMessageCount = 10
            )
        )

        // 200 messages & 20 story days later: reapExpiredMemories must archive (L3), NEVER hard delete
        val reaped = repo.reapExpiredMemories(botId, currentStoryDay = 20L, currentMessageCount = 210)
        assertEquals("Both EPHEMERAL and ARC stale facts should move to L3 cold archive", 2, reaped)

        val activeAfterReap = db.memoryFactDao().getActiveFacts(botId)
        assertEquals("Only permanent CORE fact must remain active in L1", 1, activeAfterReap.size)
        assertTrue(activeAfterReap.first().value.contains("kriptografi"))

        val archivedFacts = db.memoryCheckpointDao().getArchivedFactsForBot(botId)
        assertEquals("Both aged facts must survive intact in L3 cold archive", 2, archivedFacts.size)
        assertTrue(archivedFacts.all { it.isArchived })

        val watchArchived = archivedFacts.first { it.value.contains("altın cep saati") }
        val oldTimestamp = watchArchived.lastConfirmedAt
        // Force an older timestamp so re-warming update is unmistakably observable
        db.memoryFactDao().updateFact(watchArchived.copy(lastConfirmedAt = oldTimestamp - 60_000L))
        val beforeReWarmTs = db.memoryCheckpointDao().getArchivedFactsForBot(botId)
            .first { it.id == watchArchived.id }.lastConfirmedAt

        // 200 messages later user asks about the old pocket watch -> deepRecallFromColdArchive + prompt injection + re-warming
        val msgs = listOf(
            MessageEntity(id = "m_q1", botId = botId, role = "user", text = "Eskiden bahsettiğimiz altın cep saati ne oldu hatırlıyor musun?", timestamp = 5000L)
        )
        val bundle = repo.managers.memoryRetrievalManager.retrieveCoPilotedContext(
            bot = bot.copy(storyDayCounter = 20L),
            recentMessages = msgs,
            activeCastNames = listOf("Eren", "Aiden"),
            apiKey = "",
            modelContextWindowTokens = 128_000
        )

        assertTrue(
            "Deep recall should retrieve cold-archived golden pocket watch",
            bundle.deepRecallItems.any { it.contains("altın cep saati", ignoreCase = true) }
        )
        val updatedWatch = db.memoryFactDao().getFactById(watchArchived.id)
        assertNotNull(updatedWatch)
        assertTrue(
            "Re-warmed cold archive fact must update lastConfirmedAt",
            updatedWatch!!.lastConfirmedAt > beforeReWarmTs
        )

        val sysPrompt = repo.buildSystemPrompt(
            bot = bot.copy(storyDayCounter = 20L),
            settings = repo.getOrCreateSettings(),
            relevantFacts = bundle.facts,
            deepRecallItems = bundle.deepRecallItems,
            sagaSummaries = bundle.sagaSummaries
        )
        assertTrue("Prompt must render [DERİN HAFIZA HATIRLAMASI] block", sysPrompt.contains("[DERİN HAFIZA HATIRLAMASI]"))
        assertTrue("Prompt must inject re-warmed cold fact content", sysPrompt.contains("altın cep saati"))
    }

    // ── Test 2: Hierarchical Saga Summary & Raw Historical Message Fallback ──

    @Test
    fun test2_hierarchicalSagaCompressionAndHistoricalMessageFallback() = runBlocking {
        val botId = "bot_saga_fallback"
        val bot = makeBot(botId)
        repo.saveBot(bot)

        // Seed 130 messages; message #2 holds an ultra-old raw detail absent from L1/L2/L3
        val allMessages = mutableListOf<MessageEntity>()
        for (i in 1..130) {
            val text = when (i) {
                2 -> "Eski istasyondaki mor şemsiyeli kurye bana gizli kasa kodu 7419 vermişti."
                else -> "Sıradan ilerleyiş mesajı #$i: operasyon hazırlıkları sürüyor."
            }
            val msg = MessageEntity(
                id = "msg_$i",
                botId = botId,
                role = if (i % 2 == 0) "user" else "assistant",
                text = text,
                timestamp = 1_000L + i * 1_000L
            )
            repo.saveMessage(msg)
            allMessages.add(msg)
        }

        // Generate 5 regular checkpoints at 25, 50, 75, 100, 125
        for (mark in listOf(25, 50, 75, 100, 125)) {
            repo.checkAndGenerateCheckpoint(botId, currentMessageCount = mark, intervalMessages = 25)
        }

        val regularAfter = db.memoryCheckpointDao().getRegularCheckpointsForBot(botId)
        val sagasAfter = db.memoryCheckpointDao().getSagaEpochSummaries(botId)

        assertEquals("5 regular checkpoints must compress and clear out into 1 Saga summary", 0, regularAfter.size)
        assertEquals("Exactly 1 Saga/Epoch summary must exist after 5 checkpoints", 1, sagasAfter.size)
        val saga = sagasAfter.first()
        assertTrue("Saga checkpoint must be flagged as epochSummary", saga.isEpochSummary)
        assertTrue("Saga epochSummary text must be populated", saga.epochSummary.isNotBlank())
        assertEquals(1, saga.messageRangeStart)
        assertEquals(125, saga.messageRangeEnd)

        // Verify prompt includes Saga summary and stays bounded O(1)
        val prompt = repo.buildSystemPrompt(
            bot = bot,
            settings = repo.getOrCreateSettings(),
            recentCheckpoints = regularAfter,
            sagaSummaries = sagasAfter
        )
        assertTrue("System prompt must include Saga block", prompt.contains("[HİKÂYE DÖNEM ÖZETLERİ (SAGA)]"))
        assertTrue("Saga summary content should appear in prompt", prompt.contains("Dönem #1"))

        // Verify raw historical Room fallback finds message #2 outside active window (last 36 msgs start at #95)
        val activeWindowStartTs = allMessages[94].timestamp
        val rawFallback = repo.managers.memoryRetrievalManager.searchHistoricalMessagesFallback(
            botId = botId,
            queryText = "mor şemsiyeli kurye kodu 7419 neydi hatırlıyor musun?",
            activeWindowOldestTimestamp = activeWindowStartTs,
            maxSnippets = 2
        )
        assertTrue(
            "Historical raw message fallback must rescue message #2 detail (7419)",
            rawFallback.any { it.contains("7419") && it.contains("şemsiyeli", ignoreCase = true) }
        )
    }

    // ── Test 3: L1 Neural Vault vs L2 Hidden RAG Upsert & MMR Dedup ─────────

    @Test
    fun test3_l1VsL2SeparationTopicPrefixedUpsertAndMmrDedup() = runBlocking {
        val botId = "bot_l1_l2_mmr"
        repo.saveBot(makeBot(botId))

        // Routing check: permanent identity -> L1; outfit ephemeral -> L2
        assertFalse("Permanent surname (CORE, imp 8) must stay in L1 Neural Vault", MemoryEngine.shouldRouteToHiddenRag(MemoryTier.CORE, 8))
        assertTrue("Temporary outfit (EPHEMERAL, imp 4) must route to L2 Hidden RAG", MemoryEngine.shouldRouteToHiddenRag(MemoryTier.EPHEMERAL, 4))

        // Save L1 fact
        assertTrue(
            repo.upsertNeuralVaultFact(
                botId = botId,
                subject = "Eren",
                key = "soyadı",
                value = "Soyadı Demir",
                tier = MemoryTier.CORE,
                importance = 8
            )
        )

        // Save L2 hidden RAG outfit, then change outfit -> must upsert in place (1 row, NOT 2)
        assertTrue(
            repo.saveHiddenRagFragment(
                botId = botId,
                content = "Eren (kıyafet): Siyah yağmurluk giydim",
                category = "RAG_EPHEMERAL"
            )
        )
        assertTrue(
            repo.saveHiddenRagFragment(
                botId = botId,
                content = "Eren (kıyafet): Kırmızı ceket giydim",
                category = "RAG_EPHEMERAL"
            )
        )

        val l1Facts = db.memoryFactDao().getActiveFacts(botId)
        assertEquals("L1 Neural Vault must contain ONLY the permanent surname fact", 1, l1Facts.size)
        assertTrue(l1Facts.first().value.contains("Demir"))

        val l2Fragments = repo.getHiddenRagFragments(botId)
        assertEquals("L2 Hidden RAG must upsert outfit in place without duplicating", 1, l2Fragments.size)
        assertTrue(l2Fragments.first().content.contains("Kırmızı ceket"))
        assertFalse(l2Fragments.first().content.contains("Siyah yağmurluk"))

        // MMR diversity filter eliminates >= 75% overlapping duplicates while keeping distinct candidates
        val candidates = listOf(
            "Eren yağmurlu çatı operasyonunda gizli anahtarı sakladı",
            "Eren yağmurlu çatı operasyonunda gizli anahtarı sakladı bugün",
            "Aiden eski saat kulesinde kırmızı dosyayı buldu"
        )
        val filtered = com.example.data.managers.MemoryRetrievalManager.applyMmrDiversityFilter(
            candidates = candidates,
            threshold = 0.75f,
            textSelector = { it }
        )
        assertEquals("MMR must remove >=75% overlapping duplicate candidate", 2, filtered.size)
        assertTrue(filtered.any { it.contains("gizli anahtarı") })
        assertTrue(filtered.any { it.contains("saat kulesinde") })
    }

    // ── Test 4: Multi-Value Bucket Protection & ★ Lock ──────────────────────

    @Test
    fun test4_multiValueProtectionSingleValueOverwriteAndStarLock() = runBlocking {
        val botId = "bot_multival_lock"
        repo.saveBot(makeBot(botId))

        // Multi-value bucket ("power_ability"): electric + teleportation must BOTH stay active
        assertTrue(repo.upsertNeuralVaultFact(botId, "Aiden", "güç", "Elektrik kontrolü yapabiliyor", tier = MemoryTier.CORE, importance = 9))
        assertTrue(repo.upsertNeuralVaultFact(botId, "Aiden", "güç", "Kısa mesafeli ışınlanma yeteneğine sahip", tier = MemoryTier.CORE, importance = 9))

        val powerFacts = db.memoryFactDao().getActiveFacts(botId).filter { it.key.contains("güç", ignoreCase = true) || it.value.contains("Elektrik") || it.value.contains("ışınlanma") }
        assertEquals("Both multi-value power facts must stay active simultaneously", 2, powerFacts.size)

        // Single-value bucket ("location"): Istanbul -> Ankara supersedes Istanbul
        assertTrue(repo.upsertNeuralVaultFact(botId, "Aiden", "konum", "Şu an İstanbul şehrinde yaşıyor", tier = MemoryTier.CORE, importance = 8))
        assertTrue(repo.upsertNeuralVaultFact(botId, "Aiden", "konum", "Şu an Ankara şehrine taşındı", tier = MemoryTier.CORE, importance = 8))

        val locationFacts = db.memoryFactDao().getActiveFacts(botId).filter { it.subject == "Aiden" && it.key.contains("konum", ignoreCase = true) }
        assertEquals("Single-value location must keep only the latest value active", 1, locationFacts.size)
        assertTrue(locationFacts.first().value.contains("Ankara"))

        // ★ User-locked fact must NEVER be silently overwritten by AI
        val lockedId = db.memoryFactDao().insertFact(
            MemoryFactEntity(
                botId = botId,
                subject = "Eren",
                key = "konum",
                value = "İzmir Karşıyaka'da oturuyor",
                confidence = "certain",
                lastConfirmedAt = System.currentTimeMillis(),
                userCorrected = true,
                supersededBy = null,
                isBotSaved = false
            )
        )
        val overwriteAttempt = repo.upsertNeuralVaultFact(
            botId = botId,
            subject = "Eren",
            key = "konum",
            value = "Bursa'ya taşındı",
            isBotSaved = true,
            explicitUserOverride = false,
            tier = MemoryTier.CORE,
            importance = 8
        )
        assertFalse("AI must be blocked from overwriting ★ user-locked single-value fact", overwriteAttempt)
        val lockedAfter = db.memoryFactDao().getFactById(lockedId)
        assertNotNull(lockedAfter)
        assertEquals(null, lockedAfter!!.supersededBy)
        assertTrue(lockedAfter.value.contains("İzmir"))
    }

    // ── Test 5: Short-Message Memory Retention & Living Memory Golden Ratio ─

    @Test
    fun test5_shortMessageMemoryRetentionAndLivingMemoryGoldenRatio() = runBlocking {
        val botId = "bot_short_golden"
        val bot = makeBot(botId)
        repo.saveBot(bot)

        // Populate CORE fact, Living Memory, Hidden RAG fragment, and Checkpoint
        repo.upsertNeuralVaultFact(botId, "Eren", "kimlik", "Eren ekibin lider stratejistidir", tier = MemoryTier.CORE, importance = 9)
        repo.commitLivingMemory(
            botId = botId,
            povCharacter = "Aiden",
            title = "Yağmurda Kurulan Güven",
            emotionTag = "Derin Güven",
            salience = 8,
            narrative = "Çatıda sırtımızı birbirimize yaslayıp bundan sonra hiçbir sırrı saklamamaya söz verdik.",
            innerThought = "İlk kez birine gerçekten güvendim.",
            storyDayIndex = 1L,
            currentMessageCount = 10
        )
        repo.saveHiddenRagFragment(botId, "Eren (kıyafet): Lacivert kaban giyiyor", "RAG_EPHEMERAL")
        db.memoryCheckpointDao().insertCheckpoint(
            MemoryCheckpointEntity(
                botId = botId,
                checkpointNumber = 1,
                messageRangeStart = 1,
                messageRangeEnd = 25,
                summaryText = "Sahne #1: İkili eski limanda buluşup plan yaptı.",
                timestamp = System.currentTimeMillis()
            )
        )

        val shortTurn = listOf(
            MessageEntity(id = "m_short", botId = botId, role = "user", text = "Devam et", timestamp = System.currentTimeMillis())
        )
        val bundle = repo.managers.memoryRetrievalManager.retrieveCoPilotedContext(
            bot = bot,
            recentMessages = shortTurn,
            activeCastNames = listOf("Eren", "Aiden"),
            apiKey = "",
            modelContextWindowTokens = 128_000
        )

        assertEquals(MemoryEngine.RagRouteMode.HYBRID_FAST, bundle.routeMode)
        assertTrue("Short 'Devam et' turn MUST include core Vault facts", bundle.facts.isNotEmpty())
        assertTrue("Short 'Devam et' turn MUST include latest Living Memories", bundle.events.isNotEmpty())
        assertTrue("Short 'Devam et' turn MUST include latest Hidden RAG fragments", bundle.fragments.isNotEmpty())
        assertTrue("Short 'Devam et' turn MUST include latest Checkpoint", bundle.checkpoints.isNotEmpty())

        // Golden-ratio Living Memory gate: salience=8 confession allowed after 4-message gap & 40s cooldown
        val gate = LivingMemoryPolicy.evaluateGate(
            salience = 8,
            currentMessageCount = 14,
            lastMemoryMessageCount = 10,
            nowMs = 140_000L,
            latestEventTimestampMs = 100_000L,
            sameStoryDayEventCount = 2
        )
        assertTrue("Salience 8 confession after 4 messages & 40s must be allowed (reason=${gate.reason})", gate.allowed)
    }

    // ── Test 6: UtilityAiCoordinator Serial Queue & Turn Coalescing ─────────

    @Test
    fun test6_utilityAiCoordinatorSerialQueueAndTurnCoalescing() = runBlocking {
        val coordinator = UtilityAiCoordinator()
        val botId = "bot_coalesce"

        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()

        val activeCount = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val recordedBatches = java.util.Collections.synchronizedList(mutableListOf<List<String>>())

        suspend fun processBatch(batch: List<PendingUtilityTurn>) {
            val nowActive = activeCount.incrementAndGet()
            maxConcurrent.accumulateAndGet(nowActive) { a, b -> maxOf(a, b) }
            try {
                recordedBatches.add(batch.map { it.userMsg })
                if (batch.firstOrNull()?.userMsg == "Tur 1") {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                } else {
                    delay(10L)
                }
            } finally {
                activeCount.decrementAndGet()
            }
        }

        val workerScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val j1 = coordinator.enqueuePostTurnWork(botId, PendingUtilityTurn("Tur 1", "Yanıt 1", 1), workerScope) { batch, _ ->
            processBatch(batch)
        }
        firstStarted.await()

        // While Turn 1 holds the per-bot mutex, enqueue Turn 2 and Turn 3 -> both must coalesce into 1 batch
        coordinator.enqueuePostTurnWork(botId, PendingUtilityTurn("Tur 2", "Yanıt 2", 2), workerScope) { batch, _ ->
            processBatch(batch)
        }
        coordinator.enqueuePostTurnWork(botId, PendingUtilityTurn("Tur 3", "Yanıt 3", 3), workerScope) { batch, _ ->
            processBatch(batch)
        }

        delay(40L)
        releaseFirst.complete(Unit)
        j1.join()

        assertEquals("Per-bot mutex must prevent any concurrent parallel overlap", 1, maxConcurrent.get())
        assertEquals("Turn 1 runs solo, then Turn 2 + Turn 3 coalesce into 1 merged batch (2 total runs)", 2, recordedBatches.size)
        assertEquals(listOf("Tur 1"), recordedBatches[0])
        assertEquals(listOf("Tur 2", "Tur 3"), recordedBatches[1])
    }

    // ── Test 7: UtilityAiCoordinator Generation Lock (Rewind) & Circuit Breaker

    @Test
    fun test7_utilityAiCoordinatorGenerationLockAndCircuitBreaker() = runBlocking {
        var fakeNowMs = 1_000_000L
        val coordinator = UtilityAiCoordinator(clockMs = { fakeNowMs })
        val botId = "bot_gen_cb"
        repo.saveBot(makeBot(botId))

        // 7a. Generation lock: rewind/invalidateBot during in-flight job -> 0 rows written to DB
        val jobEntered = CompletableDeferred<Unit>()
        val releaseJob = CompletableDeferred<Unit>()
        var committedValidFlag = true

        val workerScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val inFlight = coordinator.enqueuePostTurnWork(botId, PendingUtilityTurn("Eski tur", "Eski yanıt", 1), workerScope) { _, isStillValid ->
            jobEntered.complete(Unit)
            try {
                releaseJob.await()
            } catch (_: CancellationException) {
                committedValidFlag = isStillValid()
                return@enqueuePostTurnWork
            }
            committedValidFlag = isStillValid()
            if (isStillValid()) {
                repo.upsertNeuralVaultFact(botId, "Eren", "not", "Asla yazılmamalı", tier = MemoryTier.CORE, importance = 9)
            }
        }

        jobEntered.await()
        coordinator.invalidateBot(botId)
        releaseJob.complete(Unit)
        inFlight.join()

        assertFalse("Invalidated generation must report isStillValid() == false", committedValidFlag)
        assertEquals("Rewound background job MUST write 0 rows to DB", 0, db.memoryFactDao().getActiveFacts(botId).size)

        // 7b. CancellationException must NEVER be counted as a circuit breaker failure
        var cancellationPropagated = false
        try {
            coordinator.executeUtilityCall(onCircuitOpenFallback = { "fallback" }) {
                throw CancellationException("user cancelled")
            }
        } catch (_: CancellationException) {
            cancellationPropagated = true
        }
        assertTrue("CancellationException must propagate cleanly", cancellationPropagated)
        assertEquals("CancellationException must NOT increment consecutive failure count", 0, coordinator.getConsecutiveFailureCount())
        assertFalse(coordinator.isCircuitOpenReadOnly())

        // 7c. 3 consecutive errors open 60s circuit breaker -> 4th call bypasses block & returns local fallback
        repeat(3) {
            val res = coordinator.executeUtilityCall(onCircuitOpenFallback = { "LOCAL_FALLBACK" }) {
                throw IOException("HTTP 503")
            }
            assertEquals("LOCAL_FALLBACK", res)
        }
        assertTrue("Circuit breaker must be OPEN after 3 consecutive errors", coordinator.isCircuitOpenReadOnly())

        var fourthCallExecuted = false
        val skippedRes = coordinator.executeUtilityCall(onCircuitOpenFallback = { "FAST_LOCAL_FALLBACK" }) {
            fourthCallExecuted = true
            "REMOTE_OK"
        }
        assertFalse("Calls during 60s open circuit must bypass network immediately", fourthCallExecuted)
        assertEquals("FAST_LOCAL_FALLBACK", skippedRes)

        // Advance clock by 60_001ms -> half-open probe succeeds and closes circuit
        fakeNowMs += 60_001L
        assertFalse("Circuit must exit open state after 60s cooldown", coordinator.isCircuitOpenReadOnly())
        val recovered = coordinator.executeUtilityCall(onCircuitOpenFallback = { "FALLBACK" }) {
            "RECOVERED"
        }
        assertEquals("RECOVERED", recovered)
        assertEquals(0, coordinator.getConsecutiveFailureCount())
    }

    // ── Test 8: Auto Cast Surname Promotion & 3-Table Atomic Sync ───────────

    @Test
    fun test8_autoCastSurnamePromotionAndThreeTableSync() = runBlocking {
        val botId = "bot_cast_promote"
        val bot = makeBot(botId)
        repo.saveBot(bot)

        // Pre-quote self-intro & surname regex must detect "Ali Yılmaz"
        val detectedCandidates = CastDetectorEngine.detectCandidates(
            combinedText = "\"Merhaba, benim adım Ali Yılmaz,\" dedi güvenle.",
            blacklist = emptySet()
        )
        assertTrue(
            "Self-intro regex must capture full name 'Ali Yılmaz' even inside quotes",
            detectedCandidates.any { it.canonicalName.equals("Ali Yılmaz", ignoreCase = true) }
        )

        // Seed legacy single-word "Ali" across all 3 tables: cast_members, character_emotions, entity_relations
        db.castMemberDao().insertCastMember(
            CastMemberEntity(
                botId = botId,
                name = "Ali",
                description = "",
                role = "Yan Karakter",
                multiRoleJson = "[]",
                isAutoAdded = true,
                pendingUserConfirmation = false
            )
        )
        db.characterEmotionDao().insertOrUpdate(
            CharacterEmotionEntity(
                botId = botId,
                characterName = "Ali",
                emotionState = EmotionState().toJson()
            )
        )
        repo.managers.worldStateManager.upsertEntityRelation(
            botId = botId,
            sourceName = "Ali",
            relationType = "kardeşi",
            targetName = "Deniz",
            currentMessageIndex = 5
        )

        // Promote "Ali" -> "Ali Yılmaz" atomically across all 3 tables
        val promoted = repo.managers.castMemberManager.promoteCanonicalNameAcrossTables(
            botId = botId,
            existingName = "Ali",
            newFullName = "Ali Yılmaz",
            role = "Mühendis",
            relation = "eski dost",
            age = 28,
            messageIndex = 8
        )
        assertTrue("3-table canonical name promotion must succeed", promoted)

        val castList = db.castMemberDao().getCastMembersForBot(botId)
        assertEquals("Must NOT create duplicate cast card", 1, castList.size)
        val aliCard = castList.first()
        assertEquals("Ali Yılmaz", aliCard.name)
        val storedAliases = CastDetectorEngine.extractStoredAliases(aliCard.multiRoleJson)
        assertTrue("Old short name 'Ali' must be preserved in aliases ($storedAliases)", storedAliases.any { it.equals("Ali", ignoreCase = true) })
        assertEquals("Mühendis", aliCard.role)
        assertEquals("Age 28 should be updated on cast card", 28, aliCard.currentAge)

        val emotions = db.characterEmotionDao().getEmotionsForBot(botId)
        assertEquals("Must NOT create duplicate emotion row", 1, emotions.size)
        assertEquals("Ali Yılmaz", emotions.first().characterName)

        val relations = db.entityRelationDao().getRelationsForBot(botId)
        assertTrue("entity_relations must be renamed to 'Ali Yılmaz'", relations.any { it.sourceEntityName == "Ali Yılmaz" && it.targetEntityName == "Deniz" })
        assertFalse("Old 'Ali' edge must no longer remain orphaned", relations.any { it.sourceEntityName == "Ali" })

        // Graph query using old short alias "Ali" must resolve Deniz!
        val graphRes = repo.detectAndResolveGraphQuery(botId, "Ali'nin kardeşi kim?", castList)
        assertNotNull("Alias-aware graph query must resolve 'Ali'nin kardeşi kim?'", graphRes)
        assertTrue(
            "Graph resolution must return Deniz via Ali -> Ali Yılmaz alias",
            graphRes!!.promptExplanation.contains("Deniz", ignoreCase = true)
        )

        // Alias-aware cast_emo: incoming [[STATE_JSON]] referring to "Ali" updates "Ali Yılmaz" without duplicating
        repo.parseAndApplyEmotionUpdates(
            botId = botId,
            rawResponse = "Ali gülümsedi.\n[[STATE_JSON {\"dominant_emotion\":\"joy\",\"aff\":1,\"cast_emo\":[{\"n\":\"Ali\",\"d\":\"mutlu\",\"v\":4}]}]]"
        )
        val emotionsAfterState = db.characterEmotionDao().getEmotionsForBot(botId)
        assertEquals("Alias-aware cast_emo must update existing 'Ali Yılmaz' row, not duplicate", 1, emotionsAfterState.size)
        assertEquals("Ali Yılmaz", emotionsAfterState.first().characterName)
        assertEquals("mutlu", EmotionState.fromJson(emotionsAfterState.first().emotionState).dominantEmotion)
    }

    // ── Test 9: Parallel Turn Prep, Flashback Protection & Turkish Suffix Trigger

    @Test
    fun test9_parallelTurnPrepFlashbackProtectionAndTurkishSuffixTrigger() = runBlocking {
        // 9a. Flashback protection in TimePerceptionEngine
        val flashback1 = TimePerceptionEngine.parseStoryTimeJump("Yıllar önce bu sokakta koşardık, geçen yıl da buraya uğramıştım.")
        assertEquals("Retrospective 'Yıllar önce / geçen yıl' must NEVER advance story calendar", 0, flashback1.daysToAdvance)

        val flashback2 = TimePerceptionEngine.parseStoryTimeJump("Çocukken her yaz 2 hafta boyunca dedemin köyünde kalırdık.")
        assertEquals("Retrospective 'Çocukken' must NEVER advance story calendar", 0, flashback2.daysToAdvance)

        val forwardJump = TimePerceptionEngine.parseStoryTimeJump("3 gün sonra yeniden limanda buluştuk.")
        assertEquals("Genuine forward time jump must still advance 3 days", 3, forwardJump.daysToAdvance)

        // 9b. Turkish suffix-aware sensitive trigger + OOC isolation
        val botId = "bot_parallel_trigger"
        val bot = makeBot(botId)
        repo.saveBot(bot)
        db.sensitiveTriggerDao().insertOrUpdate(
            SensitiveTriggerEntity(
                botId = botId,
                triggerTopic = "ihanet",
                sourceDescription = "Geçmiş ihanet yarası",
                intensityMultiplier = 1.6,
                recentTriggerCount = 0
            )
        )

        val oocEval = repo.evaluateSensitiveTriggersLive(
            bot = bot,
            userMessageText = "((OOC: ihanetine dayanamıyorum temasını sonra işleyelim))",
            currentMessageIndex = 4,
            isOocMeta = true
        )
        assertTrue("Pure OOC turn must NEVER fire sensitive triggers", oocEval.matchedTriggers.isEmpty())

        val inSceneEval = repo.evaluateSensitiveTriggersLive(
            bot = bot,
            userMessageText = "Senin bu ihanetine artık dayanamıyorum!",
            currentMessageIndex = 5,
            isOocMeta = false
        )
        assertTrue(
            "Turkish-suffixed 'ihanetine' MUST match sensitive trigger 'ihanet'",
            inSceneEval.matchedTriggers.any { it.triggerTopic.equals("ihanet", ignoreCase = true) }
        )

        // 9c. Parallel prepareNarrativeTurnContext via coroutineScope + async
        repo.upsertNeuralVaultFact(botId, "Eren", "görev", "Gizli belgeleri sabaha kadar koruyacak", tier = MemoryTier.CORE, importance = 9)
        val turnMsgs = listOf(
            MessageEntity(id = "p1", botId = botId, role = "assistant", text = "Belgeler güvende mi?", timestamp = 1000L),
            MessageEntity(id = "p2", botId = botId, role = "user", text = "Evet, gizli belgeleri kasaya kilitledim.", timestamp = 2000L)
        )
        val prepared = repo.prepareNarrativeTurnContext(
            bot = bot,
            messages = turnMsgs,
            literaryFramingMode = false
        )
        assertTrue("Parallel prepareNarrativeTurnContext must produce rich system prompt", prepared.sysPrompt.length > 200)
        assertTrue("Prepared system prompt must include retrieved vault fact", prepared.sysPrompt.contains("Gizli belgeleri"))
    }
}
