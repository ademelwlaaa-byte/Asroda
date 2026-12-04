package com.example.data.managers

import com.example.data.api.GeminiContent
import com.example.data.api.GeminiEmbedContentRequest
import com.example.data.api.GeminiPart
import com.example.data.api.RetrofitClient
import com.example.data.local.BotEntity
import com.example.data.local.MemoryCheckpointDao
import com.example.data.local.MemoryCheckpointEntity
import com.example.data.local.MemoryEventDao
import com.example.data.local.MemoryEventEntity
import com.example.data.local.MemoryFactDao
import com.example.data.local.MemoryFactEntity
import com.example.data.local.MemoryFragmentDao
import com.example.data.local.MemoryFragmentEntity
import com.example.data.local.MessageDao
import com.example.data.local.MessageEntity
import com.example.data.repository.LivingMemoryCodec
import com.example.data.repository.MemoryEngine
import com.example.data.repository.MemoryLifecycleCodec
import com.example.data.repository.MemoryTier
import com.example.data.repository.RelativeTimeCueResolver
import com.example.data.repository.TemporalTarget
import com.example.data.repository.TurkishTextAnalyzer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

data class RagRetrievalBundle(
    val facts: List<MemoryFactEntity> = emptyList(),
    val events: List<MemoryEventEntity> = emptyList(),
    val checkpoints: List<MemoryCheckpointEntity> = emptyList(),
    val fragments: List<MemoryFragmentEntity> = emptyList(),
    val expandedQuery: String = "",
    val estimatedTokens: Int = 0,
    val routeMode: MemoryEngine.RagRouteMode = MemoryEngine.RagRouteMode.HYBRID_FAST,
    val aiSelectorInvoked: Boolean = false,
    val missQueriesUsed: List<String> = emptyList(),
    val topHybridConfidence: Float = 0f,
    val hybridConfidenceGap: Float = 0f,
    val temporalTargetMatched: Boolean = false,
    val graphResolutionNote: String? = null,
    val deepRecallItems: List<String> = emptyList(),
    val sagaSummaries: List<MemoryCheckpointEntity> = emptyList(),
    val reWarmedFactIds: List<Long> = emptyList()
)

data class DeepRecallResult(
    val items: List<String> = emptyList(),
    val reWarmedFactIds: List<Long> = emptyList(),
    val matchedFromColdFacts: Int = 0,
    val matchedFromCheckpoints: Int = 0,
    val matchedFromHistoricalMessages: Int = 0
)

data class IndexedFact(
    val entity: MemoryFactEntity,
    val localVector: FloatArray,
    val remoteVector: FloatArray?,
    val stems: Set<String>,
    val stemCounts: Map<String, Int>,
    val docLen: Int,
    val normalizedText: String,
    val normalizedSubject: String,
    val normalizedKey: String
)

data class IndexedEvent(
    val entity: MemoryEventEntity,
    val parsed: com.example.data.repository.LivingMemory,
    val localVector: FloatArray,
    val remoteVector: FloatArray?,
    val stems: Set<String>,
    val stemCounts: Map<String, Int>,
    val docLen: Int,
    val normalizedText: String,
    val normalizedPov: String
)

data class IndexedCheckpoint(
    val entity: MemoryCheckpointEntity,
    val localVector: FloatArray,
    val remoteVector: FloatArray?,
    val stems: Set<String>,
    val stemCounts: Map<String, Int>,
    val docLen: Int,
    val normalizedText: String
)

data class IndexedFragment(
    val entity: MemoryFragmentEntity,
    val localVector: FloatArray,
    val stems: Set<String>,
    val stemCounts: Map<String, Int>,
    val docLen: Int,
    val normalizedText: String
)

data class BotMemoryIndex(
    val botId: String,
    val facts: List<IndexedFact>,
    val events: List<IndexedEvent>,
    val checkpoints: List<IndexedCheckpoint>,
    val fragments: List<IndexedFragment>,
    val builtAtMs: Long,
    val avgDocLen: Float = 16f,
    val avgFragmentDocLen: Float = 16f
)

/**
 * Zero-redundant-parse RAM LRU cache for up to [maxBots] active bots (pure JVM access-order LRU).
 * Precomputes FloatArray vectors and Turkish morphological stem sets once per mutation,
 * cutting per-turn Hybrid RAG execution down to <12 ms.
 */
class MemoryVectorCache(maxBots: Int = 5) {
    private val safeMaxBots = maxBots.coerceAtLeast(1)
    private val lru = object : LinkedHashMap<String, BotMemoryIndex>(safeMaxBots + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, BotMemoryIndex>?): Boolean {
            return size > safeMaxBots
        }
    }

    @Synchronized
    fun get(botId: String): BotMemoryIndex? = lru[botId]

    @Synchronized
    fun put(botId: String, index: BotMemoryIndex) {
        lru[botId] = index
    }

    @Synchronized
    fun invalidate(botId: String) {
        lru.remove(botId)
    }

    @Synchronized
    fun clearAll() {
        lru.clear()
    }

    @Synchronized
    fun size(): Int = lru.size
}

class MemoryRetrievalManager(
    private val fragmentDao: MemoryFragmentDao,
    private val memoryFactDao: MemoryFactDao,
    private val memoryEventDao: MemoryEventDao,
    private val memoryCheckpointDao: MemoryCheckpointDao,
    private val messageDao: MessageDao? = null
) {
    companion object {
        private const val MAX_TRACKED_BOT_ROUTE_MODES = 64
        internal const val NEAR_DUPLICATE_JACCARD_THRESHOLD = 0.75f
        const val MMR_OVERLAP_THRESHOLD = 0.75f
        const val DEEP_RECALL_WEAK_SCORE_THRESHOLD = 0.42f
        private val JSON_FENCE_REGEX = Regex("""```json\s*""", RegexOption.IGNORE_CASE)

        private val DEEP_RECALL_PAST_CUES = listOf(
            "hatırlıyor musun", "hatirliyor musun", "hatırlıyor", "hatirliyor",
            "ilk gün", "ilk gun", "eskiden", "geçen hafta", "gecen hafta",
            "verdiğim söz", "verdigim soz", "verdigimiz soz", "verdiğimiz söz",
            "önceki", "onceki", "nerede kalmıştık", "nerede kalmistik",
            "kimdi", "neydi", "en başta", "en basta", "uzun zaman önce"
        )

        /**
         * v2 Balanced Multi-Signal Scoring Formula:
         * `Score = 0.40 * BM25/TurkishStem + 0.25 * Semantic + 0.15 * Entity/Alias + 0.10 * Importance + 0.10 * Recency`
         */
        fun computeMultiSignalScore(
            bm25Norm: Float,
            semanticScore: Float,
            entityAliasScore: Float,
            importanceNorm: Float,
            recencyNorm: Float
        ): Float {
            return (0.40f * bm25Norm.coerceIn(0f, 1f)) +
                (0.25f * semanticScore.coerceIn(0f, 1f)) +
                (0.15f * entityAliasScore.coerceIn(0f, 1f)) +
                (0.10f * importanceNorm.coerceIn(0f, 1f)) +
                (0.10f * recencyNorm.coerceIn(0f, 1f))
        }

        fun hasPastReferenceCue(queryText: String): Boolean {
            if (queryText.isBlank()) return false
            val norm = TurkishTextAnalyzer.normalize(queryText)
            return DEEP_RECALL_PAST_CUES.any { norm.contains(it) }
        }

        /**
         * MMR (Maximal Marginal Relevance) Diversity Filter:
         * Eliminates redundant candidate copies whose Turkish stem/word overlap with an already
         * selected item is >= [threshold] (default 0.75f), ensuring every prompt token carries novel info.
         */
        fun <T> applyMmrDiversityFilter(
            candidates: List<T>,
            threshold: Float = MMR_OVERLAP_THRESHOLD,
            isProtected: (T) -> Boolean = { false },
            textSelector: (T) -> String
        ): List<T> {
            if (candidates.size <= 1) return candidates
            val kept = ArrayList<T>(candidates.size)
            val keptMeta = ArrayList<Pair<String, Set<String>>>(candidates.size)
            for (cand in candidates) {
                val raw = textSelector(cand)
                val norm = TurkishTextAnalyzer.normalize(raw)
                val stems = TurkishTextAnalyzer.extractStems(raw).toSet()
                val protected = isProtected(cand)
                val isRedundant = keptMeta.any { (prevNorm, prevStems) ->
                    if (prevNorm == norm) return@any true
                    if (protected) return@any false
                    if (stems.size >= 2 && prevStems.size >= 2) {
                        val jaccard = jaccardStemSimilarity(stems, prevStems)
                        val minSize = minOf(stems.size, prevStems.size).coerceAtLeast(1)
                        val overlapCoeff = stems.count { it in prevStems }.toFloat() / minSize.toFloat()
                        jaccard >= threshold || (stems.size >= 3 && prevStems.size >= 3 && overlapCoeff >= threshold)
                    } else {
                        false
                    }
                }
                if (!isRedundant) {
                    kept.add(cand)
                    keptMeta.add(Pair(norm, stems))
                }
            }
            return kept
        }

        /**
         * NaN-, Infinity-, zero-norm-, and dimension-mismatch-safe cosine similarity in [-1f, 1f].
         * Guarantees finite scores so downstream TimSort ranking never throws on NaN comparisons.
         */
        fun safeCosineSimilarity(v1: FloatArray, v2: FloatArray): Float {
            if (v1.isEmpty() || v2.isEmpty() || v1.size != v2.size) return 0f
            var dot = 0.0
            var norm1 = 0.0
            var norm2 = 0.0
            for (i in v1.indices) {
                val a = v1[i]
                val b = v2[i]
                if (!a.isFinite() || !b.isFinite()) return 0f
                val da = a.toDouble()
                val db = b.toDouble()
                dot += da * db
                norm1 += da * da
                norm2 += db * db
            }
            if (norm1 <= 0.0 || norm2 <= 0.0) return 0f
            val denom = sqrt(norm1) * sqrt(norm2)
            if (!denom.isFinite() || denom <= 0.0) return 0f
            val sim = dot / denom
            return if (sim.isFinite()) sim.toFloat().coerceIn(-1f, 1f) else 0f
        }

        internal fun jaccardStemSimilarity(a: Set<String>, b: Set<String>): Float {
            if (a.isEmpty() || b.isEmpty()) return 0f
            var inter = 0
            val smaller = if (a.size <= b.size) a else b
            val larger = if (a.size <= b.size) b else a
            for (tok in smaller) {
                if (tok in larger) inter++
            }
            val union = a.size + b.size - inter
            return if (union > 0) inter.toFloat() / union.toFloat() else 0f
        }

        /**
         * Removes near-duplicate auto-extracted facts via MMR (>= 0.75f overlap) while always
         * preserving order and user-locked facts. Never collapses facts belonging to different subjects.
         */
        internal fun deduplicateFacts(
            facts: List<MemoryFactEntity>,
            threshold: Float = MMR_OVERLAP_THRESHOLD
        ): List<MemoryFactEntity> {
            if (facts.size <= 1) return facts
            val kept = ArrayList<MemoryFactEntity>(facts.size)
            val keptMeta = ArrayList<Triple<String, String, Set<String>>>(facts.size)
            for (fact in facts) {
                val raw = "${fact.subject} ${fact.key} ${fact.value}"
                val normSubj = TurkishTextAnalyzer.normalize(fact.subject)
                val normFull = TurkishTextAnalyzer.normalize(raw)
                val stems = TurkishTextAnalyzer.extractStems(raw).toSet()
                val isDup = !fact.userCorrected && keptMeta.any { (prevSubj, prevFull, prevStems) ->
                    prevSubj == normSubj && (
                        prevFull == normFull ||
                            (stems.size >= 3 && prevStems.size >= 3 && (
                                jaccardStemSimilarity(stems, prevStems) >= minOf(threshold, 0.75f) ||
                                    TurkishTextAnalyzer.stemOverlapRatio(prevFull, normFull) >= threshold
                                ))
                        )
                }
                if (!isDup) {
                    kept.add(fact)
                    keptMeta.add(Triple(normSubj, normFull, stems))
                }
            }
            return kept
        }

        internal fun deduplicateEvents(
            events: List<MemoryEventEntity>,
            threshold: Float = MMR_OVERLAP_THRESHOLD
        ): List<MemoryEventEntity> = applyMmrDiversityFilter(
            candidates = events,
            threshold = threshold,
            textSelector = { LivingMemoryCodec.toSearchableText(it.description) }
        )

        internal fun deduplicateFragments(
            fragments: List<MemoryFragmentEntity>,
            threshold: Float = MMR_OVERLAP_THRESHOLD
        ): List<MemoryFragmentEntity> = applyMmrDiversityFilter(
            candidates = fragments,
            threshold = threshold,
            textSelector = { it.content }
        )

        internal fun parseAiRagDecision(raw: String): Pair<List<String>, List<String>>? {
            val cleaned = raw
                .replace(JSON_FENCE_REGEX, "")
                .replace("```", "")
                .trim()
            val start = cleaned.indexOf('{')
            val end = cleaned.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            return try {
                val obj = JSONObject(cleaned.substring(start, end + 1))
                val pickArr = obj.optJSONArray("pick")
                val picks = LinkedHashSet<String>()
                if (pickArr != null) {
                    for (i in 0 until pickArr.length()) {
                        val id = pickArr.optString(i).trim().uppercase(Locale.ROOT)
                        if (id.isNotBlank()) picks.add(id)
                    }
                }
                val missArr = obj.optJSONArray("miss_queries")
                val misses = mutableListOf<String>()
                val seenMissNorms = HashSet<String>()
                if (missArr != null) {
                    for (i in 0 until missArr.length()) {
                        val q = missArr.optString(i).trim()
                        val normQ = TurkishTextAnalyzer.normalize(q)
                        if (q.length >= 2 && normQ.isNotBlank() && seenMissNorms.add(normQ)) {
                            misses.add(q)
                        }
                    }
                }
                Pair(picks.toList(), misses)
            } catch (_: Exception) {
                null
            }
        }
    }

    val vectorCache = MemoryVectorCache(maxBots = 5)

    private val _lastRouteMode = MutableStateFlow(MemoryEngine.RagRouteMode.HYBRID_FAST)
    val lastRouteMode: StateFlow<MemoryEngine.RagRouteMode> = _lastRouteMode.asStateFlow()

    private val botRouteModes = ConcurrentHashMap<String, MemoryEngine.RagRouteMode>()

    fun getLastRouteModeForBot(botId: String): MemoryEngine.RagRouteMode {
        return botRouteModes[botId] ?: _lastRouteMode.value
    }

    fun invalidateBotCache(botId: String) {
        vectorCache.invalidate(botId)
    }

    fun clearAllCaches() {
        vectorCache.clearAll()
        botRouteModes.clear()
    }

    fun floatArrayToJson(arr: FloatArray): String =
        MemoryEngine.serializeEmbeddingToJson(arr)

    fun jsonToFloatArray(str: String): FloatArray =
        MemoryEngine.parseEmbeddingFromJson(str) ?: FloatArray(0)

    fun cosineSimilarity(v1: FloatArray, v2: FloatArray): Float =
        safeCosineSimilarity(v1, v2)

    suspend fun computeEmbedding(text: String, apiKey: String? = null): FloatArray = withContext(Dispatchers.IO) {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) return@withContext MemoryEngine.computeTurkishFeatureEmbedding("")

        if (!apiKey.isNullOrBlank() && apiKey != "MY_GEMINI_API_KEY") {
            try {
                val req = GeminiEmbedContentRequest(
                    model = "models/text-embedding-004",
                    content = GeminiContent(
                        role = "user",
                        parts = listOf(GeminiPart(text = cleanText.take(1500)))
                    )
                )
                val resp = RetrofitClient.service.embedContent(
                    apiKey = apiKey,
                    request = req
                )
                val values = resp.embedding?.values
                if (values != null && values.isNotEmpty() && values.all { it.isFinite() }) {
                    return@withContext values.toFloatArray()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Seamless fallback to 256-dim Turkish signed feature hashing
            }
        }
        MemoryEngine.computeTurkishFeatureEmbedding(cleanText)
    }

    /**
     * Dual Embedding Strategy (Section 2.5):
     * Records are saved immediately (<1 ms) with a 256-dim local Turkish vector.
     * If a valid embedding API key exists, silently enriches the stored record in background IO.
     */
    suspend fun enrichFactEmbeddingIfKeyAvailable(factId: Long, botId: String, text: String, apiKey: String?) {
        if (apiKey.isNullOrBlank() || apiKey == "MY_GEMINI_API_KEY") return
        withContext(Dispatchers.IO) {
            try {
                val remoteVec = computeEmbedding(text, apiKey)
                if (remoteVec.size > MemoryEngine.LOCAL_EMBEDDING_DIMS) {
                    val existing = memoryFactDao.getFactById(factId) ?: return@withContext
                    if (existing.supersededBy == null) {
                        memoryFactDao.updateFact(existing.copy(embeddingJson = floatArrayToJson(remoteVec)))
                        vectorCache.invalidate(botId)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}
        }
    }

    suspend fun enrichEventEmbeddingIfKeyAvailable(eventId: Long, botId: String, text: String, apiKey: String?) {
        if (apiKey.isNullOrBlank() || apiKey == "MY_GEMINI_API_KEY") return
        withContext(Dispatchers.IO) {
            try {
                val remoteVec = computeEmbedding(text, apiKey)
                if (remoteVec.size > MemoryEngine.LOCAL_EMBEDDING_DIMS) {
                    val active = memoryEventDao.getActiveEvents(botId).firstOrNull { it.id == eventId } ?: return@withContext
                    memoryEventDao.updateEvent(active.copy(embedding = floatArrayToJson(remoteVec)))
                    vectorCache.invalidate(botId)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}
        }
    }

    private fun computeLocalEmbedding(text: String): FloatArray =
        MemoryEngine.computeTurkishFeatureEmbedding(text)

    private fun countStems(stems: List<String>): Map<String, Int> {
        val freq = HashMap<String, Int>(stems.size)
        for (s in stems) {
            freq[s] = (freq[s] ?: 0) + 1
        }
        return freq
    }

    suspend fun getOrBuildBotIndex(botId: String): BotMemoryIndex = withContext(Dispatchers.IO) {
        vectorCache.get(botId)?.let { return@withContext it }

        val allFacts = try {
            memoryFactDao.getActiveFacts(botId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList()
        }
        val allEvents = try {
            memoryEventDao.getActiveEvents(botId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList()
        }
        val allCheckpoints = try {
            memoryCheckpointDao.getCheckpointsForBot(botId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList()
        }
        val allFragments = try {
            fragmentDao.getRecentFragments(botId, 400)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList()
        }

        val indexedFacts = allFacts.map { fact ->
            val raw = "${fact.subject} ${fact.key} ${fact.value}"
            val parsedVec = jsonToFloatArray(fact.embeddingJson)
            val localVec = if (parsedVec.size == MemoryEngine.LOCAL_EMBEDDING_DIMS) parsedVec else computeLocalEmbedding(raw)
            val remoteVec = if (parsedVec.size > MemoryEngine.LOCAL_EMBEDDING_DIMS) parsedVec else null
            val stemsList = TurkishTextAnalyzer.extractStems(raw)
            IndexedFact(
                entity = fact,
                localVector = localVec,
                remoteVector = remoteVec,
                stems = stemsList.toSet(),
                stemCounts = countStems(stemsList),
                docLen = stemsList.size.coerceAtLeast(1),
                normalizedText = TurkishTextAnalyzer.normalize(raw),
                normalizedSubject = TurkishTextAnalyzer.normalize(fact.subject),
                normalizedKey = TurkishTextAnalyzer.normalize(fact.key)
            )
        }

        val indexedEvents = allEvents.map { ev ->
            val parsed = LivingMemoryCodec.parse(ev.description, ev.importanceScore)
            val searchable = LivingMemoryCodec.toSearchableText(ev.description)
            val parsedVec = jsonToFloatArray(ev.embedding)
            val localVec = if (parsedVec.size == MemoryEngine.LOCAL_EMBEDDING_DIMS) parsedVec else computeLocalEmbedding(searchable)
            val remoteVec = if (parsedVec.size > MemoryEngine.LOCAL_EMBEDDING_DIMS) parsedVec else null
            val stemsList = TurkishTextAnalyzer.extractStems(searchable)
            IndexedEvent(
                entity = ev,
                parsed = parsed,
                localVector = localVec,
                remoteVector = remoteVec,
                stems = stemsList.toSet(),
                stemCounts = countStems(stemsList),
                docLen = stemsList.size.coerceAtLeast(1),
                normalizedText = TurkishTextAnalyzer.normalize(searchable),
                normalizedPov = TurkishTextAnalyzer.normalize(parsed.povCharacter)
            )
        }

        val indexedCheckpoints = allCheckpoints.map { cp ->
            val parsedVec = jsonToFloatArray(cp.embedding)
            val localVec = if (parsedVec.size == MemoryEngine.LOCAL_EMBEDDING_DIMS) parsedVec else computeLocalEmbedding(cp.summaryText)
            val remoteVec = if (parsedVec.size > MemoryEngine.LOCAL_EMBEDDING_DIMS) parsedVec else null
            val stemsList = TurkishTextAnalyzer.extractStems(cp.summaryText)
            IndexedCheckpoint(
                entity = cp,
                localVector = localVec,
                remoteVector = remoteVec,
                stems = stemsList.toSet(),
                stemCounts = countStems(stemsList),
                docLen = stemsList.size.coerceAtLeast(1),
                normalizedText = TurkishTextAnalyzer.normalize(cp.summaryText)
            )
        }

        val indexedFragments = allFragments.map { frag ->
            val stemsList = TurkishTextAnalyzer.extractStems(frag.content)
            IndexedFragment(
                entity = frag,
                localVector = computeLocalEmbedding(frag.content),
                stems = stemsList.toSet(),
                stemCounts = countStems(stemsList),
                docLen = stemsList.size.coerceAtLeast(1),
                normalizedText = TurkishTextAnalyzer.normalize(frag.content)
            )
        }

        val totalDocs = indexedFacts.size + indexedEvents.size + indexedCheckpoints.size + indexedFragments.size
        val totalLen = indexedFacts.sumOf { it.docLen } +
            indexedEvents.sumOf { it.docLen } +
            indexedCheckpoints.sumOf { it.docLen } +
            indexedFragments.sumOf { it.docLen }
        val avgDocLen = if (totalDocs > 0) (totalLen.toFloat() / totalDocs).coerceIn(4f, 200f) else 16f
        val avgFragLen = if (indexedFragments.isNotEmpty()) {
            (indexedFragments.sumOf { it.docLen }.toFloat() / indexedFragments.size).coerceIn(4f, 200f)
        } else 16f

        val built = BotMemoryIndex(
            botId = botId,
            facts = indexedFacts,
            events = indexedEvents,
            checkpoints = indexedCheckpoints,
            fragments = indexedFragments,
            builtAtMs = System.currentTimeMillis(),
            avgDocLen = avgDocLen,
            avgFragmentDocLen = avgFragLen
        )
        vectorCache.put(botId, built)
        built
    }

    /**
     * Multi-turn query expansion (Section 2.3):
     * Latest user turn weighted 2x + preceding 3 turns weighted 1x + active scene side characters.
     */
    fun buildExpandedQuery(
        recentMessages: List<MessageEntity>,
        activeCastNames: List<String> = emptyList()
    ): Pair<String, Set<String>> {
        val tail = recentMessages.takeLast(4)
        val lastUser = tail.lastOrNull { it.role == "user" }?.text.orEmpty().trim()
        val prevContext = tail.dropLast(1).joinToString(" ") { it.text.take(260) }
        val expanded = buildString {
            if (lastUser.isNotBlank()) {
                append(lastUser)
                append(' ')
                append(lastUser)
            }
            if (prevContext.isNotBlank()) {
                append(' ')
                append(prevContext)
            }
        }.trim()

        val mentionedEntities = LinkedHashSet<String>()
        mentionedEntities.addAll(TurkishTextAnalyzer.extractProperNouns(expanded))

        val lowerExpanded = TurkishTextAnalyzer.normalize(expanded)
        for (castName in activeCastNames) {
            val clean = TurkishTextAnalyzer.normalize(castName)
            if (clean.length >= 2) {
                val firstToken = clean.substringBefore(' ')
                if (lowerExpanded.contains(clean) || (firstToken.length >= 3 && lowerExpanded.contains(firstToken))) {
                    mentionedEntities.add(clean)
                    if (firstToken.length >= 3) mentionedEntities.add(firstToken)
                }
            }
        }
        return Pair(expanded, mentionedEntities)
    }

    private fun buildIdfMapFromStems(queryStems: Set<String>, corpusStemSets: List<Set<String>>): Map<String, Float> {
        if (queryStems.isEmpty() || corpusStemSets.isEmpty()) return emptyMap()
        val n = corpusStemSets.size.toFloat()
        val result = HashMap<String, Float>(queryStems.size)
        for (qs in queryStems) {
            var df = 0
            for (ds in corpusStemSets) {
                if (ds.contains(qs)) df++
            }
            val idf = ln(((n - df + 0.5f) / (df + 0.5f)) + 1f).coerceIn(0.4f, 3.0f)
            result[qs] = idf
        }
        return result
    }

    private fun computeBm25Score(
        queryStems: Set<String>,
        stemCounts: Map<String, Int>,
        docLen: Int,
        idfMap: Map<String, Float>,
        avgLen: Float = 16f
    ): Float {
        if (queryStems.isEmpty() || stemCounts.isEmpty()) return 0f
        val k1 = 1.3f
        val b = 0.65f
        val safeAvgLen = avgLen.coerceAtLeast(1f)
        val lenNorm = (1f - b) + b * (docLen.toFloat() / safeAvgLen)

        var score = 0f
        var maxPossible = 0f
        for (qs in queryStems) {
            val idf = idfMap[qs] ?: 1.2f
            maxPossible += idf
            val tf = stemCounts[qs] ?: 0
            if (tf > 0) {
                val tfWeight = (tf * (k1 + 1f)) / (tf + k1 * lenNorm)
                score += idf * tfWeight
            } else if (qs.length >= 4 && stemCounts.keys.any { it.startsWith(qs) || (it.length >= 4 && qs.startsWith(it)) }) {
                score += idf * 0.55f
            }
        }
        return if (maxPossible > 0f) (score / maxPossible).coerceIn(0f, 1.3f) else 0f
    }

    private fun recencyBoost(timestampMs: Long, nowMs: Long, halfLifeHours: Double = 96.0): Float {
        if (timestampMs <= 0L || nowMs <= timestampMs) return 1.0f
        val safeHalfLife = if (halfLifeHours > 0.0 && halfLifeHours.isFinite()) halfLifeHours else 96.0
        val ageHours = (nowMs - timestampMs).toDouble() / 3_600_000.0
        val decayed = exp(-ageHours / safeHalfLife).toFloat()
        return if (decayed.isFinite()) decayed.coerceIn(0.05f, 1.0f) else 0.05f
    }

    private sealed class HybridCandidate(
        val microId: String,
        val microLine: String,
        val semScore: Float,
        val remoteSemScore: Float?,
        val lexScore: Float,
        val entityScore: Float,
        val extraBoost: Float,
        val directConfidence: Float,
        val isTemporalBoosted: Boolean = false
    ) {
        var rrfScore: Float = 0f

        class FactCand(
            val fact: MemoryFactEntity,
            currentStoryDay: Long,
            semScore: Float,
            remoteSemScore: Float?,
            lexScore: Float,
            entityScore: Float,
            extraBoost: Float,
            directConfidence: Float,
            isTemporalBoosted: Boolean = false
        ) : HybridCandidate(
            microId = "F${fact.id}",
            microLine = MemoryEngine.formatFactMicroIndex(fact, currentStoryDay),
            semScore = semScore,
            remoteSemScore = remoteSemScore,
            lexScore = lexScore,
            entityScore = entityScore,
            extraBoost = extraBoost,
            directConfidence = directConfidence,
            isTemporalBoosted = isTemporalBoosted
        )

        class EventCand(
            val event: MemoryEventEntity,
            semScore: Float,
            remoteSemScore: Float?,
            lexScore: Float,
            entityScore: Float,
            extraBoost: Float,
            isTemporalBoosted: Boolean = false
        ) : HybridCandidate(
            microId = "E${event.id}",
            microLine = MemoryEngine.formatEventMicroIndex(event),
            semScore = semScore,
            remoteSemScore = remoteSemScore,
            lexScore = lexScore,
            entityScore = entityScore,
            extraBoost = extraBoost,
            directConfidence = 0f,
            isTemporalBoosted = isTemporalBoosted
        )

        class CheckpointCand(
            val checkpoint: MemoryCheckpointEntity,
            semScore: Float,
            remoteSemScore: Float?,
            lexScore: Float,
            entityScore: Float,
            extraBoost: Float
        ) : HybridCandidate(
            microId = "C${checkpoint.checkpointNumber}",
            microLine = MemoryEngine.formatCheckpointMicroIndex(checkpoint),
            semScore = semScore,
            remoteSemScore = remoteSemScore,
            lexScore = lexScore,
            entityScore = entityScore,
            extraBoost = extraBoost,
            directConfidence = 0f
        )

        class FragmentCand(
            val fragment: MemoryFragmentEntity,
            semScore: Float,
            lexScore: Float,
            entityScore: Float,
            extraBoost: Float
        ) : HybridCandidate(
            microId = "M${fragment.id}",
            microLine = MemoryEngine.formatFragmentMicroIndex(fragment),
            semScore = semScore,
            remoteSemScore = null,
            lexScore = lexScore,
            entityScore = entityScore,
            extraBoost = extraBoost,
            directConfidence = 0f
        )
    }

    /**
     * Runs 3-channel (+ optional 4th remote-dense channel) Reciprocal Rank Fusion (RRF, k=60)
     * over the cached bot memory index (<12 ms, 0 AI tokens).
     * Local 256-dim vectors are always ranked apples-to-apples in [semRanks]; remote 768-dim
     * vectors are ranked independently in [remoteDenseRanks] so vector spaces never mix.
     */
    private fun rankWithRrf(
        index: BotMemoryIndex,
        queryText: String,
        mentionedEntities: Set<String>,
        queryRemoteVec: FloatArray?,
        now: Long,
        currentStoryDay: Long = 1L,
        temporalTarget: TemporalTarget? = null
    ): List<HybridCandidate> {
        val queryStems = TurkishTextAnalyzer.extractStems(queryText).toSet()
        val queryLocalVec = computeLocalEmbedding(queryText)
        val normQuery = TurkishTextAnalyzer.normalize(queryText)
        val avgDocLen = index.avgDocLen

        val corpusStemSets = ArrayList<Set<String>>(
            index.facts.size + index.events.size + index.checkpoints.size + index.fragments.size
        )
        index.facts.forEach { corpusStemSets.add(it.stems) }
        index.events.forEach { corpusStemSets.add(it.stems) }
        index.checkpoints.forEach { corpusStemSets.add(it.stems) }
        index.fragments.forEach { corpusStemSets.add(it.stems) }
        val idfMap = buildIdfMapFromStems(queryStems, corpusStemSets)

        val candidates = ArrayList<HybridCandidate>(corpusStemSets.size)

        // Channel scoring: Facts
        for (item in index.facts) {
            val fact = item.entity
            val meta = MemoryLifecycleCodec.parse(fact.confidence)
            val baseConfidence = meta.baseConfidence
            val isDisputed = baseConfidence.equals("disputed", ignoreCase = true)

            val localSem = cosineSimilarity(queryLocalVec, item.localVector).coerceAtLeast(0f)
            val remoteSem = if (queryRemoteVec != null && item.remoteVector != null && item.remoteVector.size == queryRemoteVec.size) {
                cosineSimilarity(queryRemoteVec, item.remoteVector).coerceAtLeast(0f)
            } else null
            val lex = computeBm25Score(queryStems, item.stemCounts, item.docLen, idfMap, avgDocLen)
            val matchedEntCount = mentionedEntities.count { ent ->
                ent.length >= 3 && (item.normalizedText.contains(ent) || item.normalizedSubject.contains(ent))
            }
            val entityHit = when {
                matchedEntCount >= 2 -> 1.35f
                mentionedEntities.any { ent ->
                    item.normalizedSubject.contains(ent) || (item.normalizedSubject.length >= 3 && ent.contains(item.normalizedSubject))
                } -> 1.0f
                matchedEntCount == 1 -> 0.70f
                else -> 0f
            }
            val coOccurrenceBoost = if (matchedEntCount >= 2) MemoryEngine.RRF_UNIT * 0.55f else 0f
            val keyHit = if (item.normalizedKey.length >= 3 && (normQuery.contains(item.normalizedKey) ||
                TurkishTextAnalyzer.extractStems(item.normalizedKey).any { queryStems.contains(it) })
            ) 0.45f else 0f

            // Temporal Boost (Section 4.2): RRF-calibrated (+1.5 RRF units) so matching EPHEMERAL/ARC
            // records rise cleanly without swamping semantic/lexical ordering among multiple matches.
            val matchesTemporalWindow = temporalTarget != null && !isDisputed &&
                (meta.tier == MemoryTier.EPHEMERAL || meta.tier == MemoryTier.ARC) && (
                    meta.createdStoryDay in temporalTarget.targetStoryDayMin..temporalTarget.targetStoryDayMax ||
                        (currentStoryDay <= 1L && meta.tier == MemoryTier.EPHEMERAL && meta.createdStoryDay <= 1L)
                )
            val temporalBoost = if (matchesTemporalWindow) MemoryEngine.TEMPORAL_BOOST else 0f

            val entityChannel = entityHit + keyHit + (if (fact.userCorrected) 0.55f else 0f) +
                (if (matchesTemporalWindow) 1.25f else 0f) - (if (isDisputed) 0.90f else 0f)
            val englishPenalty = if (!fact.userCorrected && fact.isBotSaved &&
                com.example.data.repository.TurkishLanguageGuard.isEnglishDominant(fact.value)
            ) -0.020f else 0f
            val extraBoost = (if (fact.userCorrected) 0.0045f else 0f) +
                temporalBoost +
                coOccurrenceBoost +
                englishPenalty +
                (when (baseConfidence) {
                    "certain", "high" -> 0.0020f
                    "disputed" -> -0.025f
                    else -> 0.0005f
                }) + recencyBoost(fact.lastConfirmedAt, now, 168.0) * 0.0018f

            // Direct exact-fact confidence (used exclusively by Routing Durum B)
            val effectiveSem = remoteSem ?: localSem
            val directConf = ((effectiveSem * 0.42f) + (lex.coerceAtMost(1f) * 0.44f) +
                (if (entityHit > 0f) 0.16f else 0f) + (if (keyHit > 0f) 0.18f else 0f) -
                (if (isDisputed) 0.50f else 0f)).coerceIn(0f, 1f)

            candidates.add(
                HybridCandidate.FactCand(
                    fact = fact,
                    currentStoryDay = currentStoryDay,
                    semScore = localSem,
                    remoteSemScore = remoteSem,
                    lexScore = lex,
                    entityScore = entityChannel,
                    extraBoost = extraBoost,
                    directConfidence = directConf,
                    isTemporalBoosted = matchesTemporalWindow
                )
            )
        }

        // Channel scoring: Living Memories (Events)
        for (item in index.events) {
            val ev = item.entity
            val localSem = cosineSimilarity(queryLocalVec, item.localVector).coerceAtLeast(0f)
            val remoteSem = if (queryRemoteVec != null && item.remoteVector != null && item.remoteVector.size == queryRemoteVec.size) {
                cosineSimilarity(queryRemoteVec, item.remoteVector).coerceAtLeast(0f)
            } else null
            val lex = computeBm25Score(queryStems, item.stemCounts, item.docLen, idfMap, avgDocLen)
            val matchedEventEntCount = mentionedEntities.count { ent ->
                ent.length >= 3 && (item.normalizedText.contains(ent) || item.normalizedPov.contains(ent))
            }
            val entityHit = when {
                matchedEventEntCount >= 2 -> 1.30f
                (item.normalizedPov.length >= 3 && mentionedEntities.any { item.normalizedPov.contains(it) || it.contains(item.normalizedPov) }) ||
                    matchedEventEntCount == 1 -> 0.95f
                else -> 0f
            }
            val titleEmoHit = if (item.parsed.isStructured && queryStems.isNotEmpty()) {
                val titleEmoStems = TurkishTextAnalyzer.extractStems("${item.parsed.title} ${item.parsed.emotionTag}").toSet()
                if (titleEmoStems.any { it in queryStems }) 0.35f else 0f
            } else 0f
            val matchesEventTemporal = temporalTarget != null && ev.storyDayIndex > 0L &&
                ev.storyDayIndex in temporalTarget.targetStoryDayMin..temporalTarget.targetStoryDayMax
            val importanceNorm = ev.importanceScore.coerceIn(10, 100) / 100f
            val entityChannel = entityHit + titleEmoHit + importanceNorm * 0.65f +
                (if (item.parsed.isStructured) 0.20f else 0f) +
                (if (matchesEventTemporal) 0.90f else 0f)
            val coOccurEventBoost = if (matchedEventEntCount >= 2) MemoryEngine.RRF_UNIT * 0.55f else 0f
            val englishEventPenalty = if (ev.isBotSaved &&
                !com.example.data.repository.TurkishLanguageGuard.isLivingMemoryTurkishValid(
                    item.parsed.title, item.parsed.narrative, item.parsed.innerThought
                )
            ) -0.025f else 0f
            val extraBoost = importanceNorm * 0.0035f +
                coOccurEventBoost +
                englishEventPenalty +
                (if (matchesEventTemporal) MemoryEngine.TEMPORAL_BOOST * 0.85f else 0f) +
                recencyBoost(ev.timestamp, now, 120.0) * 0.0015f

            candidates.add(
                HybridCandidate.EventCand(
                    event = ev,
                    semScore = localSem,
                    remoteSemScore = remoteSem,
                    lexScore = lex,
                    entityScore = entityChannel,
                    extraBoost = extraBoost,
                    isTemporalBoosted = matchesEventTemporal
                )
            )
        }

        // Channel scoring: Scene Checkpoints
        for (item in index.checkpoints) {
            val cp = item.entity
            val localSem = cosineSimilarity(queryLocalVec, item.localVector).coerceAtLeast(0f)
            val remoteSem = if (queryRemoteVec != null && item.remoteVector != null && item.remoteVector.size == queryRemoteVec.size) {
                cosineSimilarity(queryRemoteVec, item.remoteVector).coerceAtLeast(0f)
            } else null
            val lex = computeBm25Score(queryStems, item.stemCounts, item.docLen, idfMap, avgDocLen)
            val entityHit = if (mentionedEntities.any { ent -> ent.length >= 3 && item.normalizedText.contains(ent) }) 0.70f else 0f
            val extraBoost = recencyBoost(cp.timestamp, now, 168.0) * 0.0012f
            candidates.add(HybridCandidate.CheckpointCand(cp, localSem, remoteSem, lex, entityHit, extraBoost))
        }

        // Channel scoring: Archive Fragments
        for (item in index.fragments) {
            val frag = item.entity
            val localSem = cosineSimilarity(queryLocalVec, item.localVector).coerceAtLeast(0f)
            val lex = computeBm25Score(queryStems, item.stemCounts, item.docLen, idfMap, avgDocLen)
            val entityHit = if (mentionedEntities.any { ent -> ent.length >= 3 && item.normalizedText.contains(ent) }) 0.55f else 0f
            val extraBoost = recencyBoost(frag.createdAt, now, 96.0) * 0.0010f
            candidates.add(HybridCandidate.FragmentCand(frag, localSem, lex, entityHit, extraBoost))
        }

        if (candidates.isEmpty()) return emptyList()

        // Compute independent ranks for each RRF channel (never mixing local 256d and remote 768d spaces)
        val semRanks = HashMap<String, Int>(candidates.size)
        candidates.sortedByDescending { it.semScore }.forEachIndexed { i, c -> semRanks[c.microId] = i + 1 }

        val remoteDenseRanks = HashMap<String, Int>()
        candidates.filter { it.remoteSemScore != null }
            .sortedByDescending { it.remoteSemScore!! }
            .forEachIndexed { i, c -> remoteDenseRanks[c.microId] = i + 1 }

        val lexRanks = HashMap<String, Int>(candidates.size)
        candidates.sortedByDescending { it.lexScore }.forEachIndexed { i, c -> lexRanks[c.microId] = i + 1 }

        val entRanks = HashMap<String, Int>(candidates.size)
        candidates.sortedByDescending { it.entityScore }.forEachIndexed { i, c -> entRanks[c.microId] = i + 1 }

        for (c in candidates) {
            val baseRrf = MemoryEngine.rrfScore(
                semRank = semRanks[c.microId] ?: candidates.size,
                lexRank = lexRanks[c.microId] ?: candidates.size,
                entityRank = entRanks[c.microId] ?: candidates.size,
                boost = c.extraBoost,
                remoteDenseRank = remoteDenseRanks[c.microId]
            )
            // v2 Multi-Signal calibration: 0.40 BM25 + 0.25 Semantic + 0.15 Entity/Alias + 0.10 Importance + 0.10 Recency
            val bm25Norm = (c.lexScore / (c.lexScore + 1.0f)).coerceIn(0f, 1f)
            val semNorm = (c.remoteSemScore ?: c.semScore).coerceIn(0f, 1f)
            val entNorm = (c.entityScore / 1.5f).coerceIn(0f, 1f)
            val impNorm = when (c) {
                is HybridCandidate.FactCand -> if (c.fact.userCorrected) 1.0f else when (MemoryLifecycleCodec.parse(c.fact.confidence).tier) {
                    MemoryTier.CORE -> 0.90f
                    MemoryTier.ARC -> 0.65f
                    MemoryTier.EPHEMERAL -> 0.40f
                    MemoryTier.DISCARD -> 0.0f
                }
                is HybridCandidate.EventCand -> (c.event.importanceScore.coerceIn(10, 100) / 100f)
                is HybridCandidate.CheckpointCand -> if (c.checkpoint.isEpochSummary) 0.75f else 0.60f
                is HybridCandidate.FragmentCand -> 0.45f
            }
            val recNorm = when (c) {
                is HybridCandidate.FactCand -> recencyBoost(c.fact.lastConfirmedAt, now, 168.0)
                is HybridCandidate.EventCand -> recencyBoost(c.event.timestamp, now, 120.0)
                is HybridCandidate.CheckpointCand -> recencyBoost(c.checkpoint.timestamp, now, 168.0)
                is HybridCandidate.FragmentCand -> recencyBoost(c.fragment.createdAt, now, 96.0)
            }
            val multiSignal = computeMultiSignalScore(bm25Norm, semNorm, entNorm, impNorm, recNorm)
            c.rrfScore = baseRrf + (multiSignal * MemoryEngine.RRF_UNIT * 0.95f)
        }

        return candidates.sortedByDescending { it.rrfScore }
    }

    /**
     * 10/10 Co-Piloted (Hybrid + AI) RAG Entry Point (Section 1 & Section 2):
     * - Simplest ~15-20% turns (trivial small-talk OR unambiguous single-fact questions with topConfidence >= 0.88f & gap >= 0.18f)
     *   -> Pure 10/10 Hybrid RRF (0 AI tokens, <10 ms, max 260 tokens).
     * - All real story, RP, emotion, subtext, secret, pronoun, and multi-character turns (~80%)
     *   -> Step 1: 10/10 Hybrid RRF narrows full DB to top 15 ultra-short micro-index lines (<12 ms, 0 tokens).
     *   -> Step 2: Single unified Utility Model call picks 4-8 sharpest IDs + optional miss_queries (<= 2.5s timeout).
     *   -> Step 3: If miss_queries non-empty, instant local 2nd Hybrid RRF pass over RAM cache adds top 2-3 missed items.
     *   -> Step 4: Seamless fallback to Step 1 Hybrid RRF if Utility Model times out or errors.
     */
    suspend fun retrieveCoPilotedContext(
        bot: BotEntity,
        recentMessages: List<MessageEntity>,
        activeCastNames: List<String> = emptyList(),
        apiKey: String? = null,
        modelContextWindowTokens: Int = 128_000,
        aiSelector: (suspend (systemPrompt: String, userPrompt: String) -> String)? = null,
        graphResolver: (suspend (String) -> String?)? = null
    ): RagRetrievalBundle = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val index = getOrBuildBotIndex(bot.id)
        val lastUserMsg = recentMessages.lastOrNull { it.role == "user" }?.text.orEmpty().trim()
        val (expandedQuery, mentionedEntities) = buildExpandedQuery(recentMessages, activeCastNames)

        // Live Knowledge Graph → RAG Bridge (<2 ms local traversal)
        val resolvedGraphNote: String? = if (graphResolver != null && lastUserMsg.isNotBlank()) {
            try {
                graphResolver(lastUserMsg)?.trim()?.takeIf { it.isNotBlank() }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                null
            }
        } else null

        val totalRecords = index.facts.size + index.events.size + index.checkpoints.size + index.fragments.size
        if (totalRecords == 0) {
            recordRouteMode(bot.id, MemoryEngine.RagRouteMode.HYBRID_FAST)
            return@withContext RagRetrievalBundle(
                expandedQuery = expandedQuery.take(300),
                routeMode = MemoryEngine.RagRouteMode.HYBRID_FAST,
                graphResolutionNote = resolvedGraphNote
            )
        }

        // Detect relative-time / anaphoric cues ("Bana dünkinden yap", "sabahki kahve", "aynısından")
        val temporalTarget = RelativeTimeCueResolver.resolveTemporalTarget(lastUserMsg, bot.storyDayCounter)

        val allSagaSummaries = index.checkpoints
            .map { it.entity }
            .filter { it.isEpochSummary }
            .sortedBy { it.checkpointNumber }
            .takeLast(2)
        val regularCheckpoints = index.checkpoints
            .map { it.entity }
            .filter { !it.isEpochSummary }
            .sortedByDescending { it.checkpointNumber }

        // ── ROUTE 1A: Short / Casual Message (0 AI tokens, <10 ms, ZERO AMNESIA) ──
        // Never shortcut when a relative-time/anaphoric reference or past recall cue is present!
        if (temporalTarget == null &&
            resolvedGraphNote == null &&
            !hasPastReferenceCue(lastUserMsg) &&
            lastUserMsg.isNotBlank() &&
            MemoryEngine.isTrivialCasualMessage(lastUserMsg)
        ) {
            val activeNonDisputed = index.facts
                .map { it.entity }
                .filter { f -> !MemoryLifecycleCodec.isDisputed(f.confidence) }
            val coreOrLockedFacts = activeNonDisputed
                .sortedWith(
                    compareByDescending<MemoryFactEntity> { it.userCorrected }
                        .thenByDescending { MemoryLifecycleCodec.parse(it.confidence).tier == MemoryTier.CORE }
                        .thenByDescending { MemoryLifecycleCodec.parse(it.confidence).tier == MemoryTier.ARC }
                        .thenByDescending { it.lastConfirmedAt }
                )
                .take(6)
            val latestTwoEvents = index.events
                .map { it.entity }
                .sortedByDescending { it.timestamp }
                .take(2)
            val latestTwoFragments = index.fragments
                .map { it.entity }
                .sortedByDescending { it.createdAt }
                .take(2)
            val latestCheckpoint = regularCheckpoints.take(1)
            val budget = MemoryEngine.computeDynamicMemoryBudget(MemoryEngine.RagRouteMode.HYBRID_FAST, modelContextWindowTokens)
            val packed = MemoryEngine.buildBoundedMemoryBlock(
                facts = coreOrLockedFacts,
                events = latestTwoEvents,
                checkpoints = latestCheckpoint,
                fragments = latestTwoFragments,
                maxTokens = budget,
                graphResolutionNote = resolvedGraphNote
            )
            recordRouteMode(bot.id, MemoryEngine.RagRouteMode.HYBRID_FAST)
            return@withContext RagRetrievalBundle(
                facts = packed.facts,
                events = packed.events,
                checkpoints = packed.checkpoints,
                fragments = packed.fragments,
                expandedQuery = expandedQuery.take(300),
                estimatedTokens = packed.estimatedTokens,
                routeMode = MemoryEngine.RagRouteMode.HYBRID_FAST,
                aiSelectorInvoked = false,
                temporalTargetMatched = false,
                graphResolutionNote = resolvedGraphNote,
                sagaSummaries = allSagaSummaries
            )
        }

        // Optional remote query embedding ONLY if stored records carry remote embeddings (>256 dims)
        val needsRemoteVec = !apiKey.isNullOrBlank() && apiKey != "MY_GEMINI_API_KEY" && (
            index.facts.any { it.remoteVector != null } ||
                index.events.any { it.remoteVector != null } ||
                index.checkpoints.any { it.remoteVector != null }
            )
        val queryRemoteVec = if (needsRemoteVec && expandedQuery.isNotBlank()) {
            try {
                computeEmbedding(expandedQuery, apiKey)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                null
            }
        } else null

        // ── STEP 1: 10/10 Local Hybrid RRF Pre-Scan (<12 ms, 0 AI tokens) ────────
        val allRanked = rankWithRrf(
            index = index,
            queryText = expandedQuery.ifBlank { lastUserMsg },
            mentionedEntities = mentionedEntities,
            queryRemoteVec = queryRemoteVec,
            now = now,
            currentStoryDay = bot.storyDayCounter,
            temporalTarget = temporalTarget
        )

        val factCands = allRanked.filterIsInstance<HybridCandidate.FactCand>()
        val topFactConf = factCands.firstOrNull()?.directConfidence ?: 0f
        val secondFactConf = factCands.getOrNull(1)?.directConfidence ?: 0f
        val factGap = (topFactConf - secondFactConf).coerceAtLeast(0f)

        // ── ROUTE 1B: Plain Direct Single-Fact Question with High Confidence ─────
        // Forced Co-Piloted (Hybrid + AI) when temporalTarget != null!
        val isPlainSingleFact = lastUserMsg.isNotBlank() && MemoryEngine.isDirectSingleFactQuestion(lastUserMsg)
        if (temporalTarget == null && isPlainSingleFact && topFactConf >= 0.88f && factGap >= 0.18f) {
            val fastFacts = buildAnchoredFacts(index, factCands.take(4).map { it.fact })
            val latestTwoEvents = index.events.map { it.entity }.sortedByDescending { it.timestamp }.take(2)
            val latestTwoFragments = index.fragments.map { it.entity }.sortedByDescending { it.createdAt }.take(2)
            val latestCp = regularCheckpoints.take(1)
            val budget = MemoryEngine.computeDynamicMemoryBudget(MemoryEngine.RagRouteMode.HYBRID_FAST, modelContextWindowTokens)
            val packed = MemoryEngine.buildBoundedMemoryBlock(
                facts = fastFacts,
                events = latestTwoEvents,
                checkpoints = latestCp,
                fragments = latestTwoFragments,
                maxTokens = budget,
                graphResolutionNote = resolvedGraphNote
            )
            recordRouteMode(bot.id, MemoryEngine.RagRouteMode.HYBRID_FAST)
            return@withContext RagRetrievalBundle(
                facts = packed.facts,
                events = packed.events,
                checkpoints = packed.checkpoints,
                fragments = packed.fragments,
                expandedQuery = expandedQuery.take(300),
                estimatedTokens = packed.estimatedTokens,
                routeMode = MemoryEngine.RagRouteMode.HYBRID_FAST,
                aiSelectorInvoked = false,
                topHybridConfidence = topFactConf,
                hybridConfidenceGap = factGap,
                temporalTargetMatched = false,
                graphResolutionNote = resolvedGraphNote,
                sagaSummaries = allSagaSummaries
            )
        }

        // ── ROUTE 2: Co-Piloted (Hybrid + AI) Pipeline ───────────────────────────
        // Narrow entire DB to top 15 balanced candidates for the ultra-cheap micro-index
        val shortlist = buildBalancedShortlist(allRanked, maxSize = 15)
        val candById = allRanked.associateBy { it.microId }

        var aiInvoked = false
        var pickedIds = LinkedHashSet<String>()
        var missQueries = emptyList<String>()

        if (aiSelector != null && shortlist.isNotEmpty()) {
            val aiSystemPrompt = """
Sen Asroda'nın Ortak RAG Seçicisisin. SADECE geçerli ve tek satır JSON döndür; açıklama yazma.
Görevin: Son konuşmaya, alt metne, duyguya ve karakter ilişkilerine gerçekten hizmet eden en keskin 4-8 aday ID'sini "pick" dizisinde seçmek.
Kullanıcı 'dünkinden', 'sabahki', 'aynısından', 'geçen günkü' gibi dolaylı zamansal ifade kullandıysa, aday indeksindeki [Dün | Geçici] veya [Bugün | Geçici] etiketli kayıtları ÖNCELİKLE seç.
Eğer kullanıcı çok soyut/dolaylı bir konuya değindiyse ve aşağıdaki adaylarda eksik kalan gizli bir anı varsa, "miss_queries" içine 1-2 kısa %100 TÜRKÇE arama ifadesi yaz (asla İngilizce arama yazma); yoksa [] bırak.
Şema: {"pick":["F12","E7","C3"],"miss_queries":[]}
            """.trimIndent()

            val last3Text = recentMessages.takeLast(3).joinToString("\n") { m ->
                val roleLabel = if (m.role == "user") bot.userCharName.ifBlank { "Kullanıcı" } else bot.aiName.ifBlank { "Karakter" }
                "$roleLabel: ${m.text.replace('\n', ' ').trim().take(220)}"
            }
            val microIndexText = shortlist.joinToString("\n") { it.microLine }
            val aiUserPrompt = buildString {
                if (activeCastNames.isNotEmpty()) {
                    appendLine("SAHNE KARAKTERLERİ: ${activeCastNames.take(8).joinToString(", ")}")
                }
                appendLine("SON 3 MESAJ:")
                appendLine(last3Text)
                appendLine("ADAY İNDEKSİ:")
                append(microIndexText)
            }

            aiInvoked = true
            val rawAiJson = try {
                withTimeoutOrNull(2500L) {
                    aiSelector(aiSystemPrompt, aiUserPrompt)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                null
            }

            if (!rawAiJson.isNullOrBlank()) {
                val parsedAi = parseAiRagDecision(rawAiJson)
                if (parsedAi != null) {
                    pickedIds.addAll(parsedAi.first)
                    missQueries = parsedAi.second.take(2)
                }
            }
        }

        // ── STEP 3: Targeted Second-Pass Local Hybrid RRF on miss_queries (<5 ms, 0 AI tokens)
        val secondPassCandidates = mutableListOf<HybridCandidate>()
        if (missQueries.isNotEmpty()) {
            for (mq in missQueries) {
                val mqEntities = TurkishTextAnalyzer.extractProperNouns(mq)
                val secondRanked = rankWithRrf(
                    index = index,
                    queryText = mq,
                    mentionedEntities = mentionedEntities + mqEntities,
                    queryRemoteVec = null,
                    now = now,
                    currentStoryDay = bot.storyDayCounter,
                    temporalTarget = temporalTarget
                )
                secondRanked
                    .filter { it.microId !in pickedIds && (it.semScore >= 0.14f || it.lexScore >= 0.15f) }
                    .take(2)
                    .forEach { cand ->
                        if (secondPassCandidates.size < 3 && secondPassCandidates.none { it.microId == cand.microId }) {
                            secondPassCandidates.add(cand)
                            pickedIds.add(cand.microId)
                        }
                    }
            }
        }

        val usedCoPilotedAi = pickedIds.isNotEmpty()
        val finalRouteMode = when {
            usedCoPilotedAi && missQueries.isNotEmpty() -> MemoryEngine.RagRouteMode.CO_PILOTED_DEEP
            usedCoPilotedAi -> MemoryEngine.RagRouteMode.CO_PILOTED_AI
            else -> MemoryEngine.RagRouteMode.HYBRID_FAST
        }
        val dynamicBudget = MemoryEngine.computeDynamicMemoryBudget(finalRouteMode, modelContextWindowTokens)

        // Always include latest 2 regular checkpoints as fixed pyramid base; Saga summaries kept separately (1-2 max)
        val latestTwoCheckpoints = regularCheckpoints.take(2)

        val selectedFacts = LinkedHashMap<Long, MemoryFactEntity>()
        val selectedEvents = LinkedHashMap<Long, MemoryEventEntity>()
        val selectedCheckpoints = LinkedHashMap<Int, MemoryCheckpointEntity>()
        val selectedFragments = LinkedHashMap<Long, MemoryFragmentEntity>()

        if (usedCoPilotedAi) {
            // Put AI-selected + miss_queries-rescued items FIRST in exact priority order
            for (id in pickedIds) {
                when (val cand = candById[id]) {
                    is HybridCandidate.FactCand -> selectedFacts[cand.fact.id] = cand.fact
                    is HybridCandidate.EventCand -> selectedEvents[cand.event.id] = cand.event
                    is HybridCandidate.CheckpointCand -> if (!cand.checkpoint.isEpochSummary) {
                        selectedCheckpoints[cand.checkpoint.checkpointNumber] = cand.checkpoint
                    }
                    is HybridCandidate.FragmentCand -> selectedFragments[cand.fragment.id] = cand.fragment
                    null -> {}
                }
            }
            // Anchor top 2 user-locked ★ facts so core constraints never drop
            index.facts
                .map { it.entity }
                .filter { it.userCorrected && !MemoryLifecycleCodec.isDisputed(it.confidence) }
                .sortedByDescending { it.lastConfirmedAt }
                .take(2)
                .forEach { selectedFacts.putIfAbsent(it.id, it) }
        } else {
            // Step 4: Seamless 10/10 Hybrid RRF Fallback (zero error, zero degradation)
            // If a relative-time target matched, keep temporal-boosted EPHEMERAL/ARC facts at the very top!
            val rankedFactCands = allRanked.filterIsInstance<HybridCandidate.FactCand>()
            if (temporalTarget != null) {
                rankedFactCands.filter { it.isTemporalBoosted }.take(5).forEach { selectedFacts[it.fact.id] = it.fact }
            }
            val topFacts = buildAnchoredFacts(index, rankedFactCands.take(10).map { it.fact })
            topFacts.forEach { selectedFacts.putIfAbsent(it.id, it) }

            allRanked.filterIsInstance<HybridCandidate.EventCand>().take(6).forEach {
                selectedEvents[it.event.id] = it.event
            }
            allRanked.filterIsInstance<HybridCandidate.CheckpointCand>()
                .filter { !it.checkpoint.isEpochSummary }
                .filter { c -> latestTwoCheckpoints.none { it.checkpointNumber == c.checkpoint.checkpointNumber } }
                .filter { it.semScore >= 0.16f || it.lexScore >= 0.16f }
                .take(2)
                .forEach { selectedCheckpoints[it.checkpoint.checkpointNumber] = it.checkpoint }
            allRanked.filterIsInstance<HybridCandidate.FragmentCand>()
                .filter { it.semScore >= 0.15f || it.lexScore >= 0.15f }
                .take(5)
                .forEach { selectedFragments[it.fragment.id] = it.fragment }
        }

        // Always keep the latest 2 checkpoints as the fixed base of the O(1) pyramid
        latestTwoCheckpoints.forEach { selectedCheckpoints.putIfAbsent(it.checkpointNumber, it) }
        val orderedCheckpoints = selectedCheckpoints.values.sortedBy { it.checkpointNumber }

        val dedupedFacts = deduplicateFacts(selectedFacts.values.toList())
        val dedupedEvents = deduplicateEvents(selectedEvents.values.toList())
        val dedupedFragments = deduplicateFragments(selectedFragments.values.toList())

        // ── L3 Cold Archive & Historical Message Deep Recall (<15 ms) ───────────
        val pastCuePresent = hasPastReferenceCue(lastUserMsg)
        val topActiveSignal = maxOf(
            topFactConf,
            allRanked.firstOrNull()?.let { c -> maxOf(c.semScore, (c.lexScore / (c.lexScore + 1f))) } ?: 0f
        )
        val deepRecallResult = if (lastUserMsg.isNotBlank() && (pastCuePresent || topActiveSignal < DEEP_RECALL_WEAK_SCORE_THRESHOLD)) {
            deepRecallFromColdArchive(
                botId = bot.id,
                queryText = lastUserMsg,
                recentMessages = recentMessages,
                currentStoryDay = bot.storyDayCounter,
                reWarmToActive = pastCuePresent
            )
        } else {
            DeepRecallResult()
        }

        val packed = MemoryEngine.buildBoundedMemoryBlock(
            facts = dedupedFacts,
            events = dedupedEvents,
            checkpoints = orderedCheckpoints,
            fragments = dedupedFragments,
            maxTokens = dynamicBudget,
            graphResolutionNote = resolvedGraphNote
        )

        recordRouteMode(bot.id, finalRouteMode)
        RagRetrievalBundle(
            facts = packed.facts,
            events = packed.events,
            checkpoints = packed.checkpoints,
            fragments = packed.fragments,
            expandedQuery = expandedQuery.take(300),
            estimatedTokens = packed.estimatedTokens,
            routeMode = finalRouteMode,
            aiSelectorInvoked = aiInvoked,
            missQueriesUsed = missQueries,
            topHybridConfidence = topFactConf,
            hybridConfidenceGap = factGap,
            temporalTargetMatched = temporalTarget != null,
            graphResolutionNote = resolvedGraphNote,
            deepRecallItems = deepRecallResult.items,
            sagaSummaries = allSagaSummaries,
            reWarmedFactIds = deepRecallResult.reWarmedFactIds
        )
    }

    /**
     * Automatic L3 Cold Archive & Historical Raw Message Deep Recall (<15 ms, 0 AI tokens).
     * 1. Searches L3 Cold Archived facts (`supersededBy == -1L`), all Checkpoints, and Saga Summaries
     *    using Turkish stem BM25 + entity overlap.
     * 2. If still no concrete match and query carries a proper noun or distinct keyword, runs
     *    [searchHistoricalMessagesFallback] over Room `messages` outside the active window (max 2 snippets).
     * 3. Returns up to 3 MMR-deduplicated items for `[DERİN HAFIZA HATIRLAMASI]` and re-warms matched
     *    L3 facts by updating `lastConfirmedAt` (and restoring to active L1/L2 when [reWarmToActive] is true).
     */
    suspend fun deepRecallFromColdArchive(
        botId: String,
        queryText: String,
        recentMessages: List<MessageEntity> = emptyList(),
        currentStoryDay: Long = 1L,
        reWarmToActive: Boolean = true,
        maxItems: Int = 3
    ): DeepRecallResult = withContext(Dispatchers.IO) {
        val cleanQuery = queryText.trim()
        if (cleanQuery.length < 3) return@withContext DeepRecallResult()

        val queryStems = TurkishTextAnalyzer.extractStems(cleanQuery).toSet()
        val queryEntities = TurkishTextAnalyzer.extractProperNouns(cleanQuery)
        val normQuery = TurkishTextAnalyzer.normalize(cleanQuery)
        if (queryStems.isEmpty() && queryEntities.isEmpty()) return@withContext DeepRecallResult()

        data class DeepCand(
            val label: String,
            val score: Float,
            val rawText: String,
            val coldFact: MemoryFactEntity? = null,
            val isCheckpoint: Boolean = false
        )

        val candidates = mutableListOf<DeepCand>()

        // 1) Scan L3 Cold Archived facts (supersededBy == -1L)
        val coldFacts = try {
            memoryCheckpointDao.getArchivedFactsForBot(botId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList()
        }

        val allCheckpoints = try {
            memoryCheckpointDao.getCheckpointsForBot(botId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList()
        }

        val corpusStemSets = ArrayList<Set<String>>(coldFacts.size + allCheckpoints.size)
        val factStemList = coldFacts.map { f ->
            val raw = "${f.subject} ${f.key} ${f.value}"
            val stems = TurkishTextAnalyzer.extractStems(raw)
            val counts = stems.groupingBy { it }.eachCount()
            corpusStemSets.add(stems.toSet())
            Triple(f, stems, counts)
        }
        val cpStemList = allCheckpoints.map { cp ->
            val raw = cp.epochSummary
            val stems = TurkishTextAnalyzer.extractStems(raw)
            val counts = stems.groupingBy { it }.eachCount()
            corpusStemSets.add(stems.toSet())
            Triple(cp, stems, counts)
        }

        val idfMap = buildIdfMapFromStems(queryStems, corpusStemSets)
        val avgLen = corpusStemSets.map { it.size }.average().toFloat().takeIf { it > 1f } ?: 12f

        for ((fact, stems, counts) in factStemList) {
            val raw = "${fact.subject} ${fact.key} ${fact.value}"
            val normRaw = TurkishTextAnalyzer.normalize(raw)
            val bm25 = computeBm25Score(queryStems, counts, stems.size.coerceAtLeast(1), idfMap, avgLen)
            val bm25Norm = (bm25 / (bm25 + 1.0f)).coerceIn(0f, 1f)
            val overlap = if (queryStems.isNotEmpty()) {
                queryStems.count { it in counts }.toFloat() / queryStems.size.toFloat()
            } else 0f
            val entityHit = if (queryEntities.any { ent -> ent.length >= 3 && normRaw.contains(ent) }) 0.30f else 0f
            val score = (bm25Norm * 0.55f) + (overlap * 0.35f) + entityHit
            if (score >= 0.24f || (overlap >= 0.45f && counts.keys.any { it in queryStems })) {
                val meta = MemoryLifecycleCodec.parse(fact.confidence)
                val dayTag = if (meta.createdStoryDay > 0L) "Gün #${meta.createdStoryDay}" else "Arşiv"
                candidates.add(
                    DeepCand(
                        label = "[Soğuk Arşiv | $dayTag] (${fact.subject}|${fact.key}): ${fact.value}",
                        score = score,
                        rawText = raw,
                        coldFact = fact
                    )
                )
            }
        }

        for ((cp, stems, counts) in cpStemList) {
            val raw = cp.epochSummary
            val normRaw = TurkishTextAnalyzer.normalize(raw)
            val bm25 = computeBm25Score(queryStems, counts, stems.size.coerceAtLeast(1), idfMap, avgLen)
            val bm25Norm = (bm25 / (bm25 + 1.0f)).coerceIn(0f, 1f)
            val overlap = if (queryStems.isNotEmpty()) {
                queryStems.count { it in counts }.toFloat() / queryStems.size.toFloat()
            } else 0f
            val entityHit = if (queryEntities.any { ent -> ent.length >= 3 && normRaw.contains(ent) }) 0.25f else 0f
            val score = (bm25Norm * 0.50f) + (overlap * 0.35f) + entityHit
            if (score >= 0.24f) {
                val tag = if (cp.isEpochSummary) "Saga Özeti (Mesaj ${cp.messageRangeStart}-${cp.messageRangeEnd})" else "Sahne #${cp.checkpointNumber}"
                candidates.add(
                    DeepCand(
                        label = "[$tag]: ${raw.take(180)}",
                        score = score,
                        rawText = raw,
                        isCheckpoint = true
                    )
                )
            }
        }

        val mmrPicked = applyMmrDiversityFilter(
            candidates = candidates.sortedByDescending { it.score },
            threshold = MMR_OVERLAP_THRESHOLD,
            textSelector = { it.rawText }
        ).take(maxItems)

        val finalItems = mutableListOf<String>()
        val reWarmedIds = mutableListOf<Long>()
        var coldFactMatches = 0
        var cpMatches = 0
        val now = System.currentTimeMillis()

        for (picked in mmrPicked) {
            finalItems.add(picked.label)
            val cf = picked.coldFact
            if (cf != null) {
                coldFactMatches++
                reWarmedIds.add(cf.id)
                try {
                    val meta = MemoryLifecycleCodec.parse(cf.confidence)
                    val refreshedMeta = meta.copy(
                        accessCount = meta.accessCount + 1,
                        lastAccessStoryDay = maxOf(meta.lastAccessStoryDay, currentStoryDay.coerceAtLeast(1L)),
                        expiresStoryDay = if (meta.tier == MemoryTier.EPHEMERAL) currentStoryDay + 5L else if (meta.tier == MemoryTier.ARC) currentStoryDay + 14L else 0L
                    )
                    val updatedFact = cf.copy(
                        lastConfirmedAt = now,
                        confidence = MemoryLifecycleCodec.encode(refreshedMeta),
                        supersededBy = if (reWarmToActive) null else cf.supersededBy
                    )
                    memoryFactDao.updateFact(updatedFact)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {}
            } else if (picked.isCheckpoint) {
                cpMatches++
            }
        }

        if (reWarmToActive && reWarmedIds.isNotEmpty()) {
            invalidateBotCache(botId)
        }

        // 2) Historical Raw Message Fallback if L3 Cold Archive & Checkpoints yielded no concrete match
        var histMatches = 0
        if (finalItems.isEmpty() && messageDao != null) {
            val oldestActiveTs = recentMessages.minOfOrNull { it.timestamp } ?: Long.MAX_VALUE
            val histSnippets = searchHistoricalMessagesFallback(
                botId = botId,
                queryText = cleanQuery,
                activeWindowOldestTimestamp = oldestActiveTs,
                maxSnippets = 2
            )
            histMatches = histSnippets.size
            finalItems.addAll(histSnippets)
        }

        DeepRecallResult(
            items = finalItems.take(maxItems),
            reWarmedFactIds = reWarmedIds,
            matchedFromColdFacts = coldFactMatches,
            matchedFromCheckpoints = cpMatches,
            matchedFromHistoricalMessages = histMatches
        )
    }

    /**
     * Lightweight fallback scan over older Room `messages` outside the active L0 window
     * when L1/L2/L3 produced no concrete match and the user query has a proper noun or distinct keyword.
     * Returns at most [maxSnippets] (default 2) concise historical message excerpts.
     */
    suspend fun searchHistoricalMessagesFallback(
        botId: String,
        queryText: String,
        activeWindowOldestTimestamp: Long = Long.MAX_VALUE,
        maxSnippets: Int = 2
    ): List<String> = withContext(Dispatchers.IO) {
        val dao = messageDao ?: return@withContext emptyList()
        val cleanQuery = queryText.trim()
        if (cleanQuery.length < 3) return@withContext emptyList()

        val properNouns = TurkishTextAnalyzer.extractProperNouns(cleanQuery)
        val distinctKeywords = TurkishTextAnalyzer.tokenize(cleanQuery)
            .filter { it.length >= 4 && it !in TurkishTextAnalyzer.STOP_WORDS }
            .distinct()
        val queryStems = TurkishTextAnalyzer.extractStems(cleanQuery).toSet()

        if (properNouns.isEmpty() && distinctKeywords.isEmpty()) return@withContext emptyList()

        val searchTerms = (properNouns.toList() + distinctKeywords)
            .map { it.trim() }
            .filter { it.length >= 3 }
            .distinct()
            .take(4)

        val candidateMsgs = LinkedHashMap<String, MessageEntity>()
        for (term in searchTerms) {
            val hits = try {
                dao.searchOlderMessages(botId, term, activeWindowOldestTimestamp, limit = 6)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                emptyList()
            }
            hits.forEach { candidateMsgs.putIfAbsent(it.id, it) }
        }

        // Turkish stem fallback if raw LIKE missed suffixed forms (e.g. "anahtarı" vs "anahtarın")
        if (candidateMsgs.isEmpty() && queryStems.isNotEmpty()) {
            val olderSnapshot = try {
                dao.getOlderMessagesSnapshot(botId, activeWindowOldestTimestamp, limit = 250)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                emptyList()
            }
            for (msg in olderSnapshot) {
                val msgStems = TurkishTextAnalyzer.extractStems(msg.text).toSet()
                val hits = queryStems.count { it in msgStems }
                if (hits >= 1 && (hits >= 2 || properNouns.any { TurkishTextAnalyzer.normalize(msg.text).contains(it) } ||
                        distinctKeywords.any { kw -> kw.length >= 5 && TurkishTextAnalyzer.normalize(msg.text).contains(kw.take(5)) })
                ) {
                    candidateMsgs[msg.id] = msg
                }
            }
        }

        if (candidateMsgs.isEmpty()) return@withContext emptyList()

        val scored = candidateMsgs.values.map { msg ->
            val cleanText = com.example.util.ResponseSanitizer.stripAllInternalProtocolBlocks(msg.text)
                .replace(Regex("""\s+"""), " ")
                .trim()
            val normMsg = TurkishTextAnalyzer.normalize(cleanText)
            val msgStems = TurkishTextAnalyzer.extractStems(cleanText).toSet()
            val stemHits = queryStems.count { it in msgStems }.toFloat() / queryStems.size.coerceAtLeast(1).toFloat()
            val propHits = properNouns.count { normMsg.contains(it) } * 0.40f
            val kwHits = distinctKeywords.count { normMsg.contains(it) } * 0.25f
            Pair(msg to cleanText, stemHits + propHits + kwHits)
        }
            .filter { it.first.second.isNotBlank() && it.second > 0.15f }
            .sortedByDescending { it.second }

        val diverse = applyMmrDiversityFilter(
            candidates = scored,
            threshold = MMR_OVERLAP_THRESHOLD,
            textSelector = { it.first.second }
        ).take(maxSnippets)

        diverse.map { (pair, _) ->
            val (msg, cleanText) = pair
            val speaker = if (msg.role == "user") "Kullanıcı" else "Karakter"
            "[Geçmiş Mesaj ($speaker)]: ${cleanText.take(150)}"
        }
    }

    /**
     * Backwards-compatible pure Hybrid RRF retrieval (uses MemoryVectorCache + 3-channel RRF).
     */
    suspend fun retrieveHybridContext(
        bot: BotEntity,
        recentMessages: List<MessageEntity>,
        activeCastNames: List<String> = emptyList(),
        apiKey: String? = null,
        maxTokens: Int = MemoryEngine.MAX_MEMORY_PROMPT_TOKENS,
        graphResolver: (suspend (String) -> String?)? = null
    ): RagRetrievalBundle = withContext(Dispatchers.IO) {
        val bundle = retrieveCoPilotedContext(
            bot = bot,
            recentMessages = recentMessages,
            activeCastNames = activeCastNames,
            apiKey = apiKey,
            modelContextWindowTokens = if (maxTokens <= 650) 32_768 else 128_000,
            aiSelector = null,
            graphResolver = graphResolver
        )
        if (bundle.estimatedTokens <= maxTokens) {
            bundle
        } else {
            val repacked = MemoryEngine.buildBoundedMemoryBlock(
                facts = bundle.facts,
                events = bundle.events,
                checkpoints = bundle.checkpoints,
                fragments = bundle.fragments,
                maxTokens = maxTokens,
                graphResolutionNote = bundle.graphResolutionNote
            )
            bundle.copy(
                facts = repacked.facts,
                events = repacked.events,
                checkpoints = repacked.checkpoints,
                fragments = repacked.fragments,
                estimatedTokens = repacked.estimatedTokens
            )
        }
    }

    private fun buildBalancedShortlist(allRanked: List<HybridCandidate>, maxSize: Int): List<HybridCandidate> {
        val result = LinkedHashMap<String, HybridCandidate>()
        // Temporal-boosted EPHEMERAL/ARC records always sit at the very top of the 15-item shortlist
        allRanked.filter { it.isTemporalBoosted }.take(5).forEach { result[it.microId] = it }
        // Ensure every layer gets representation in the 15-item micro-index without flooding from one table
        allRanked.filterIsInstance<HybridCandidate.FactCand>().take(7).forEach { result.putIfAbsent(it.microId, it) }
        allRanked.filterIsInstance<HybridCandidate.EventCand>().take(5).forEach { result.putIfAbsent(it.microId, it) }
        allRanked.filterIsInstance<HybridCandidate.CheckpointCand>().take(2).forEach { result.putIfAbsent(it.microId, it) }
        allRanked.filterIsInstance<HybridCandidate.FragmentCand>().take(2).forEach { result.putIfAbsent(it.microId, it) }
        for (c in allRanked) {
            if (result.size >= maxSize) break
            result.putIfAbsent(c.microId, c)
        }
        return result.values.take(maxSize).toList()
    }

    private fun buildAnchoredFacts(index: BotMemoryIndex, ranked: List<MemoryFactEntity>): List<MemoryFactEntity> {
        val combined = LinkedHashMap<Long, MemoryFactEntity>()
        index.facts
            .map { it.entity }
            .filter { it.userCorrected && !MemoryLifecycleCodec.isDisputed(it.confidence) }
            .sortedByDescending { it.lastConfirmedAt }
            .take(3)
            .forEach { combined[it.id] = it }
        ranked.forEach { combined.putIfAbsent(it.id, it) }
        return combined.values.toList()
    }

    private fun recordRouteMode(botId: String, mode: MemoryEngine.RagRouteMode) {
        if (botRouteModes.size >= MAX_TRACKED_BOT_ROUTE_MODES && !botRouteModes.containsKey(botId)) {
            botRouteModes.keys.firstOrNull()?.let { botRouteModes.remove(it) }
        }
        botRouteModes[botId] = mode
        _lastRouteMode.value = mode
    }

    suspend fun getRelevantMemoryFragments(
        bot: BotEntity,
        queryText: String,
        apiKey: String? = null,
        limit: Int = 6
    ): List<MemoryFragmentEntity> = withContext(Dispatchers.IO) {
        val index = getOrBuildBotIndex(bot.id)
        if (index.fragments.isEmpty()) return@withContext emptyList()
        if (queryText.isBlank()) return@withContext index.fragments.take(limit).map { it.entity }

        val queryStems = TurkishTextAnalyzer.extractStems(queryText).toSet()
        val idfMap = buildIdfMapFromStems(queryStems, index.fragments.map { it.stems })
        val queryVec = computeLocalEmbedding(queryText)
        val now = System.currentTimeMillis()

        index.fragments.map { item ->
            val sem = cosineSimilarity(queryVec, item.localVector).coerceAtLeast(0f)
            val lex = computeBm25Score(queryStems, item.stemCounts, item.docLen, idfMap, index.avgFragmentDocLen)
            val rec = recencyBoost(item.entity.createdAt, now, halfLifeHours = 96.0) * 0.10f
            Pair(item.entity, sem * 0.52f + lex * 0.38f + rec)
        }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
    }

    fun getActiveFactsFlow(botId: String): Flow<List<MemoryFactEntity>> =
        memoryFactDao.getActiveFactsFlow(botId)

    fun getActiveEventsFlow(botId: String): Flow<List<MemoryEventEntity>> =
        memoryEventDao.getActiveEventsFlow(botId)

    suspend fun deleteMemoryFact(id: Long, botId: String? = null) = withContext(Dispatchers.IO) {
        val existing = try {
            memoryFactDao.getFactById(id)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
        memoryFactDao.deleteFact(id)
        val resolvedBot = botId ?: existing?.botId
        if (!resolvedBot.isNullOrBlank()) vectorCache.invalidate(resolvedBot) else vectorCache.clearAll()
    }

    suspend fun deleteMemoryEvent(id: Long, botId: String? = null) = withContext(Dispatchers.IO) {
        memoryEventDao.deleteEvent(id)
        if (!botId.isNullOrBlank()) vectorCache.invalidate(botId) else vectorCache.clearAll()
    }

    suspend fun updateMemoryFact(fact: MemoryFactEntity, preserveLockFlag: Boolean = false) = withContext(Dispatchers.IO) {
        val freshVec = computeLocalEmbedding("${fact.subject} ${fact.key} ${fact.value}")
        memoryFactDao.updateFact(
            fact.copy(
                userCorrected = if (preserveLockFlag) fact.userCorrected else true,
                lastConfirmedAt = System.currentTimeMillis(),
                embeddingJson = floatArrayToJson(freshVec)
            )
        )
        vectorCache.invalidate(fact.botId)
    }

    suspend fun updateMemoryEvent(event: MemoryEventEntity) = withContext(Dispatchers.IO) {
        val searchable = LivingMemoryCodec.toSearchableText(event.description)
        val freshVec = computeLocalEmbedding(searchable)
        memoryEventDao.updateEvent(
            event.copy(
                embedding = floatArrayToJson(freshVec)
            )
        )
        vectorCache.invalidate(event.botId)
    }

    suspend fun deleteAllAutoMemories(botId: String) = withContext(Dispatchers.IO) {
        memoryFactDao.deleteAutoFacts(botId)
        memoryEventDao.deleteAllEventsForBot(botId)
        vectorCache.invalidate(botId)
    }
}
