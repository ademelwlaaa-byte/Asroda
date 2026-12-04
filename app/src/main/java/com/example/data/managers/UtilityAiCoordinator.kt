package com.example.data.managers

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Represents one completed user+AI chat turn queued for background Utility AI processing
 * (Memory Curator + Cast Updates + Relations + Checkpointing).
 */
data class PendingUtilityTurn(
    val userMsg: String,
    val aiReply: String,
    val messageIndex: Int,
    val sourceMessageId: String? = null,
    val isOocMeta: Boolean = false,
    val storyDayIndex: Long = 1L,
    val storySceneTime: String = "",
    val createdAtMs: Long = System.currentTimeMillis()
)

/**
 * Utility AI Coordinator (Section 4 — ExecutionMode.UTILITY Concurrency & Resilience Engine).
 *
 * Guarantees:
 * 1. **Per-Bot Serial Write Mutex** (`botWriteMutexes`): Background Utility AI writers for the same
 *    bot NEVER overlap or race against Room. Different bots execute independently without blocking.
 * 2. **Smart Turn Coalescing** (`pendingTurnBuffer`): If a background Utility AI job is already
 *    running for a bot when new turns finish, incoming turns are buffered and flushed together as
 *    ONE chronological merged batch once the active job finishes (zero race, 2-3x API quota saving).
 * 3. **Generation Lock** (`botGeneration`): `invalidateBot(botId)` increments the bot's generation,
 *    cancels its active job, and clears buffered turns. Every writer checks `isGenerationCurrent`
 *    inside the bot's Mutex right before DB writes so rewound/deleted turns write ZERO ghost rows.
 * 4. **60s Lightweight Circuit Breaker**: After 3 consecutive transient failures (429 / timeout /
 *    network), opens for 60s so callers fall back cleanly to 100% local engines, then auto-probes
 *    with a single attempt after 60s. [CancellationException] NEVER increments failure count and is
 *    ALWAYS rethrown.
 */
class UtilityAiCoordinator(
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val CIRCUIT_FAILURE_THRESHOLD = 3
        const val CIRCUIT_OPEN_DURATION_MS = 60_000L
    }

    private val botWriteMutexes = ConcurrentHashMap<String, Mutex>()
    private val botGeneration = ConcurrentHashMap<String, AtomicLong>()
    private val pendingTurnBuffer = ConcurrentHashMap<String, ArrayDeque<PendingUtilityTurn>>()
    private val queueLocks = ConcurrentHashMap<String, Any>()
    private val activeJobs = ConcurrentHashMap<String, Job>()

    private val consecutiveFailures = AtomicInteger(0)
    private val circuitOpenUntilMs = AtomicLong(0L)
    private val halfOpenProbeInFlight = AtomicBoolean(false)

    fun mutexForBot(botId: String): Mutex =
        botWriteMutexes.computeIfAbsent(botId) { Mutex() }

    fun currentGeneration(botId: String): Long =
        botGeneration.computeIfAbsent(botId) { AtomicLong(0L) }.get()

    fun isGenerationCurrent(botId: String, capturedGeneration: Long): Boolean =
        currentGeneration(botId) == capturedGeneration

    /**
     * Immediately invalidates all in-flight and queued background Utility AI work for [botId].
     * Must be invoked on rewindToMessage, regenerate, clearChat/resetMessagesForBot, and deleteBot.
     */
    fun invalidateBot(botId: String): Long {
        val newGen = botGeneration.computeIfAbsent(botId) { AtomicLong(0L) }.incrementAndGet()
        val lock = queueLocks.computeIfAbsent(botId) { Any() }
        synchronized(lock) {
            pendingTurnBuffer[botId]?.clear()
        }
        activeJobs.remove(botId)?.cancel()
        return newGen
    }

    fun getPendingTurnCount(botId: String): Int {
        val lock = queueLocks.computeIfAbsent(botId) { Any() }
        return synchronized(lock) { pendingTurnBuffer[botId]?.size ?: 0 }
    }

    /**
     * Runs an arbitrary background write operation (summarization, saga compression, etc.)
     * serially under [botId]'s write mutex with generation protection.
     * Returns `false` if aborted because [botId] was invalidated.
     */
    suspend fun runSerializedBotWrite(
        botId: String,
        capturedGeneration: Long = currentGeneration(botId),
        block: suspend (isStillValid: () -> Boolean) -> Unit
    ): Boolean {
        if (!isGenerationCurrent(botId, capturedGeneration)) return false
        return mutexForBot(botId).withLock {
            if (!isGenerationCurrent(botId, capturedGeneration)) return@withLock false
            block { isGenerationCurrent(botId, capturedGeneration) }
            isGenerationCurrent(botId, capturedGeneration)
        }
    }

    /**
     * Enqueues a completed turn for background post-turn Utility AI analysis with Turn Coalescing.
     * - If no worker is currently draining [botId], starts a single worker immediately.
     * - If a worker IS active for [botId], appends [turn] into `pendingTurnBuffer` without spawning
     *   a parallel coroutine; the active worker drains all buffered turns in one merged batch next.
     */
    fun enqueuePostTurnWork(
        botId: String,
        turn: PendingUtilityTurn,
        scope: CoroutineScope,
        processor: suspend (batch: List<PendingUtilityTurn>, isStillValid: () -> Boolean) -> Unit
    ): Job {
        val lock = queueLocks.computeIfAbsent(botId) { Any() }
        return synchronized(lock) {
            val deque = pendingTurnBuffer.computeIfAbsent(botId) { ArrayDeque() }
            deque.addLast(turn)

            val existing = activeJobs[botId]
            if (existing != null && existing.isActive) {
                return@synchronized existing
            }

            val capturedGen = currentGeneration(botId)
            val job = scope.launch {
                val selfJob = kotlin.coroutines.coroutineContext[Job]
                try {
                    while (true) {
                        if (!isGenerationCurrent(botId, capturedGen)) break

                        val batch: List<PendingUtilityTurn> = synchronized(lock) {
                            val q = pendingTurnBuffer[botId]
                            if (q == null || q.isEmpty()) {
                                emptyList()
                            } else {
                                val drained = q.toList()
                                q.clear()
                                drained
                            }
                        }
                        if (batch.isEmpty()) break

                        mutexForBot(botId).withLock {
                            if (!isGenerationCurrent(botId, capturedGen)) return@withLock
                            processor(batch) { isGenerationCurrent(botId, capturedGen) }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } finally {
                    synchronized(lock) {
                        val q = pendingTurnBuffer[botId]
                        if ((q == null || q.isEmpty() || !isGenerationCurrent(botId, capturedGen)) &&
                            activeJobs[botId] === selfJob
                        ) {
                            activeJobs.remove(botId)
                        }
                    }
                }
            }
            activeJobs[botId] = job
            job
        }
    }

    // ── 60-Second Lightweight Circuit Breaker ─────────────────────────────────────

    /**
     * Pure read-only status check (does not consume the half-open probe slot).
     */
    fun isCircuitOpenReadOnly(): Boolean {
        val openUntil = circuitOpenUntilMs.get()
        return openUntil > 0L && clockMs() < openUntil
    }

    /**
     * Checks whether Utility AI calls should currently skip remote execution and fall back locally.
     * Automatically transitions to a single half-open probe once the 60s window expires.
     */
    fun shouldShortCircuitUtilityCall(): Boolean {
        val openUntil = circuitOpenUntilMs.get()
        if (openUntil <= 0L) return false
        val now = clockMs()
        if (now < openUntil) return true
        // Cooldown expired: allow exactly ONE half-open probe; other concurrent callers keep falling back
        return !halfOpenProbeInFlight.compareAndSet(false, true)
    }

    fun getConsecutiveFailureCount(): Int = consecutiveFailures.get()

    fun recordUtilitySuccess() {
        consecutiveFailures.set(0)
        circuitOpenUntilMs.set(0L)
        halfOpenProbeInFlight.set(false)
    }

    /**
     * Records a transient Utility AI failure (429 / timeout / network / empty error).
     * [CancellationException] is explicitly ignored and NEVER increments the failure counter.
     */
    fun recordUtilityFailure(throwable: Throwable? = null) {
        if (throwable is CancellationException) return
        halfOpenProbeInFlight.set(false)
        val count = consecutiveFailures.incrementAndGet()
        if (count >= CIRCUIT_FAILURE_THRESHOLD) {
            circuitOpenUntilMs.set(clockMs() + CIRCUIT_OPEN_DURATION_MS)
        }
    }

    fun resetCircuitBreaker() {
        consecutiveFailures.set(0)
        circuitOpenUntilMs.set(0L)
        halfOpenProbeInFlight.set(false)
    }

    /**
     * Executes a remote Utility AI call wrapped with the 60-second circuit breaker.
     * - Returns [onCircuitOpenFallback] immediately when the circuit is open.
     * - Always rethrows [CancellationException] without counting it as a failure.
     * - Opens the circuit for 60s after 3 consecutive failures or null/blank results when
     *   [treatNullAsFailure] is true.
     */
    suspend fun <T> executeUtilityCall(
        treatNullAsFailure: Boolean = false,
        onCircuitOpenFallback: (suspend () -> T?)? = null,
        block: suspend () -> T?
    ): T? {
        if (shouldShortCircuitUtilityCall()) {
            return onCircuitOpenFallback?.invoke()
        }
        return try {
            val result = block()
            if (result == null && treatNullAsFailure) {
                recordUtilityFailure(null)
                onCircuitOpenFallback?.invoke()
            } else {
                recordUtilitySuccess()
                result
            }
        } catch (ce: CancellationException) {
            halfOpenProbeInFlight.set(false)
            throw ce
        } catch (t: Throwable) {
            recordUtilityFailure(t)
            onCircuitOpenFallback?.invoke()
        }
    }
}
