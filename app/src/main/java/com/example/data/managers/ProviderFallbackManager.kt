package com.example.data.managers

import com.example.data.api.LLMAdapterFactory
import com.example.data.api.MemoryToolDefinition
import com.example.data.api.MemoryToolRegistry
import com.example.data.api.ModelResponseResult
import com.example.data.api.RetrofitClient
import com.example.data.local.CustomProviderDao
import com.example.data.local.CustomProviderEntity
import com.example.data.local.MessageEntity
import com.example.data.local.UserSettingsEntity
import com.example.data.repository.EmochiRepository
import com.example.data.repository.ProviderFallbackLogEntry
import com.example.util.AppFeatureFlags
import com.example.util.SecureApiKeyVault
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

import com.example.util.SseStreamParser
import com.example.util.StreamingTextSanitizer

class ProviderFallbackManager(
    private val customProviderDao: CustomProviderDao,
    private val onLogFallback: (ProviderFallbackLogEntry) -> Unit,
    private val customExecutor: (suspend (
        providerKey: String,
        resolvedModel: String,
        systemPrompt: String,
        messages: List<MessageEntity>,
        tools: List<MemoryToolDefinition>
    ) -> ModelResponseResult)? = null,
    private val customStreamExecutor: (suspend (
        providerKey: String,
        resolvedModel: String,
        systemPrompt: String,
        messages: List<MessageEntity>,
        onToken: suspend (String) -> Unit,
        onReasoning: suspend (String) -> Unit
    ) -> ModelResponseResult)? = null
) {
    enum class ExecutionMode {
        NARRATIVE,
        UTILITY
    }

    data class ResolvedTimeoutConfig(
        val readTimeoutMs: Long,
        val callTimeoutMs: Long,
        val maxFallbackAttempts: Int,
        val strictEnabled: Boolean
    )

    data class StreamResult(
        val response: ModelResponseResult,
        val visibleText: String,
        val usedStreaming: Boolean,
        val finishReason: String = "",
        val isIncomplete: Boolean = false
    )

    data class AiUtilityModelSelectionResult(
        val providerKey: String,
        val selectedModel: String,
        val source: String, // "ai" | "auto_fallback"
        val availableCount: Int,
        val reasoning: String = ""
    )

    companion object {
        const val STRICT_UTILITY_TIMEOUT_MS = 18_000L
        const val STRICT_UTILITY_MAX_ATTEMPTS = 2
        const val STRICT_NARRATIVE_TIMEOUT_MS = 60_000L
        const val UNLIMITED_SAFETY_CALL_TIMEOUT_MS = 300_000L
        const val STREAM_FIRST_TOKEN_STRICT_MS = 35_000L
        const val STREAM_FIRST_TOKEN_RELAXED_MS = 120_000L
        const val STREAM_INTER_CHUNK_STALL_MS = 28_000L
        const val EARLY_CUT_MIN_CHARS = 120

        private val INCOMPLETE_FINISH_REASONS = setOf(
            "MAX_TOKENS", "LENGTH", "MAX_OUTPUT_TOKENS", "INCOMPLETE", "MODEL_LENGTH"
        )
        private val SENTENCE_TERMINATORS = setOf('.', '!', '?', '…', '"', '»', '”', '*', ')', '—', ':')

        /**
         * Resolves generous output token budget based on model family (thinking/reasoning vs standard)
         * and bot's custom length preference so long literary replies + `[[STATE_JSON]]` never get cut off.
         */
        fun resolveNarrativeMaxOutputTokens(model: String, customLengthHint: String = ""): Int {
            val lowerModel = model.trim().lowercase(Locale.ROOT)
            val isThinkingOrReasoning = lowerModel.contains("r1") ||
                lowerModel.contains("thinking") ||
                lowerModel.contains("qwq") ||
                lowerModel.contains("2.5-pro") ||
                lowerModel.contains("2.5-flash") ||
                lowerModel.contains("gemini-3") ||
                lowerModel.contains("gemini-4") ||
                lowerModel.contains("reasoner") ||
                lowerModel.substringAfterLast('/').let { bare ->
                    bare == "o1" || bare.startsWith("o1-") ||
                        bare == "o3" || bare.startsWith("o3-") ||
                        bare == "o4" || bare.startsWith("o4-") ||
                        bare == "gpt-5" || bare.startsWith("gpt-5-")
                }
            if (isThinkingOrReasoning) return 8192

            val lowerLen = customLengthHint.lowercase(Locale.forLanguageTag("tr-TR"))
            val isLongMode = lowerLen.contains("uzun") ||
                lowerLen.contains("long") ||
                lowerLen.contains("roman") ||
                lowerLen.contains("detay") ||
                lowerLen.contains("geniş") ||
                lowerLen.contains("genis")
            return if (isLongMode) 6144 else 4096
        }

        /**
         * Determines whether a cleaned narrative response was truncated mid-sentence or hit token/network limits.
         */
        fun isMessageIncomplete(
            visibleText: String,
            finishReason: String = "",
            streamInterrupted: Boolean = false
        ): Boolean {
            if (streamInterrupted) return true
            val normalizedReason = finishReason.trim().uppercase(Locale.ROOT)
            if (normalizedReason in INCOMPLETE_FINISH_REASONS) return true

            val trimmed = visibleText.trim()
            if (trimmed.length < 80) return false
            val lastChar = trimmed.last()
            if (lastChar !in SENTENCE_TERMINATORS) {
                return true
            }
            // Check unclosed double quotes (exclude escaped quotes)
            val doubleQuoteCount = trimmed.count { it == '"' }
            if (doubleQuoteCount % 2 != 0 && lastChar != '"') {
                return true
            }
            // Check unclosed single-asterisk italics (ignoring bold `**`)
            val singleAsteriskCount = trimmed.replace("**", "").count { it == '*' }
            if (singleAsteriskCount % 2 != 0 && lastChar != '*') {
                return true
            }
            return false
        }

        /**
         * Seamlessly joins a truncated narrative [prefix] with a continuation [suffix]:
         * - Removes accidental overlapping prefix/word repetition emitted by the model.
         * - Prevents double spaces or glued words across the seam.
         */
        fun joinSeamlessContinuation(prefix: String, suffix: String): String {
            val left = prefix.trimEnd()
            var right = suffix.trimStart()
            if (left.isEmpty()) return right
            if (right.isEmpty()) return left

            // Strip any accidental leading ellipsis or quotes echoed as continuation marker
            if (right.startsWith("...") && !left.endsWith("...")) {
                right = right.removePrefix("...").trimStart()
            }
            if (right.isEmpty()) return left

            // 1. Exact character-level overlap check (up to 96 chars)
            val maxOverlap = minOf(left.length, right.length, 96)
            var overlapLen = 0
            for (len in maxOverlap downTo 8) {
                if (left.regionMatches(left.length - len, right, 0, len, ignoreCase = true)) {
                    overlapLen = len
                    break
                }
            }
            if (overlapLen > 0) {
                right = right.substring(overlapLen)
            } else {
                // 2. Word-level tail overlap check (last 2..6 words repeated at start of suffix)
                val leftWords = left.split(Regex("""\s+""")).filter { it.isNotEmpty() }
                val rightTokens = right.split(Regex("""\s+""")).filter { it.isNotEmpty() }
                val maxW = minOf(6, leftWords.size, rightTokens.size)
                var matchedWords = 0
                for (w in maxW downTo 2) {
                    val leftTail = leftWords.takeLast(w).joinToString(" ")
                    val rightHead = rightTokens.take(w).joinToString(" ")
                    if (leftTail.equals(rightHead, ignoreCase = true)) {
                        matchedWords = w
                        break
                    }
                }
                if (matchedWords > 0) {
                    var cutPos = 0
                    var remaining = matchedWords
                    val len = right.length
                    while (cutPos < len && remaining > 0) {
                        while (cutPos < len && right[cutPos].isWhitespace()) cutPos++
                        while (cutPos < len && !right[cutPos].isWhitespace()) cutPos++
                        remaining--
                    }
                    right = right.substring(cutPos).trimStart()
                }
            }

            if (right.isEmpty()) return left

            val leftLast = left.last()
            val rightFirst = right.first()
            val noSpaceBefore = rightFirst in setOf('.', ',', '!', '?', ';', ':', '…', ')', '»', '”', '\'')
            val noSpaceAfter = leftLast in setOf('(', '«', '“', '\n', '-', '—')
            val isMidWordContinuation = leftLast.isLetter() && rightFirst.isLetter() && rightFirst.isLowerCase() &&
                !left.endsWith(" ") && left.substringAfterLast(' ').length <= 12 &&
                right.substringBefore(' ').length <= 10 &&
                !prefix.endsWith(" ")

            val separator = when {
                noSpaceBefore || noSpaceAfter -> ""
                rightFirst == '\n' -> ""
                isMidWordContinuation && !isStandaloneTurkishStartWord(right.substringBefore(' ')) -> ""
                else -> " "
            }
            return left + separator + right
        }

        private fun isStandaloneTurkishStartWord(word: String): Boolean {
            val w = word.lowercase(Locale.forLanguageTag("tr-TR")).trim('.', ',', '!', '?', '"', '*')
            return w in setOf(
                "ve", "ama", "fakat", "ancak", "lakin", "bir", "bu", "şu", "o", "ben", "sen", "biz", "siz",
                "de", "da", "ki", "ile", "için", "gibi", "daha", "çok", "sonra", "önce", "hem", "ya", "veya"
            )
        }

        internal fun parseActiveChatModelsFromJson(rawBody: String): List<String> {
            val body = rawBody.trim()
            if (body.isBlank()) return emptyList()

            val arr: JSONArray = when {
                body.startsWith("[") -> JSONArray(body)
                body.startsWith("{") -> {
                    val obj = JSONObject(body)
                    obj.optJSONArray("data")
                        ?: obj.optJSONArray("models")
                        ?: return emptyList()
                }
                else -> return emptyList()
            }

            val inactiveStatuses = setOf("inactive", "deprecated", "disabled", "archived", "deleted", "offline", "decommissioned")
            val nonChatTypes = setOf("embedding", "embeddings", "image", "audio", "speech", "tts", "stt", "whisper", "rerank", "moderation", "video")
            val nonChatIdTokens = listOf(
                "whisper", "tts", "dall-e", "dalle", "embed", "embedding", "bge-", "e5-",
                "rerank", "moderation", "omni-moderation", "llama-guard", "prompt-guard", "shieldgemma",
                "realtime", "transcribe", "speech", "imagen", "veo-", "sora", "flux", "sdxl",
                "stable-diffusion", "babbage-002", "davinci-002", "text-davinci", "text-curie",
                "text-babbage", "text-ada", "ocr", "clip-", "lyria", "music-", "audio-preview",
                "playai-tts", "distil-whisper", "canopylabs/orpheus"
            )

            val result = LinkedHashSet<String>()
            for (i in 0 until arr.length()) {
                val item = arr.opt(i) ?: continue
                if (item is String) {
                    val id = item.trim()
                    if (id.isNotBlank() && nonChatIdTokens.none { id.lowercase(Locale.ROOT).contains(it) }) {
                        result.add(id)
                    }
                    continue
                }
                val obj = item as? JSONObject ?: continue
                val rawId = (obj.optString("id").ifBlank { obj.optString("name") }).trim()
                    .removePrefix("models/")
                if (rawId.isBlank()) continue

                // 1. Exclude explicitly inactive / deprecated / decommissioned models
                if (obj.has("active") && !obj.optBoolean("active", true)) continue
                if (obj.has("enabled") && !obj.optBoolean("enabled", true)) continue
                if (obj.optBoolean("deprecated", false)) continue
                if (obj.optString("deprecation").isNotBlank()) continue
                val status = obj.optString("status").lowercase(Locale.ROOT).trim()
                if (status in inactiveStatuses) continue

                // 2. Exclude non-chat model types (embeddings, image, audio, rerank, moderation)
                val modelType = obj.optString("type").lowercase(Locale.ROOT).trim()
                if (modelType in nonChatTypes) continue
                val arch = obj.optJSONObject("architecture")
                val outMods = arch?.optJSONArray("output_modalities")
                if (outMods != null && outMods.length() > 0) {
                    var hasTextOut = false
                    for (m in 0 until outMods.length()) {
                        if (outMods.optString(m).equals("text", ignoreCase = true)) {
                            hasTextOut = true
                            break
                        }
                    }
                    if (!hasTextOut) continue
                }

                // 3. Exclude non-chat model IDs (whisper, tts, embedding, guard, image, audio, legacy)
                val lowerId = rawId.lowercase(Locale.ROOT)
                if (nonChatIdTokens.any { lowerId.contains(it) }) continue

                result.add(rawId)
            }
            return result.sorted()
        }

        /**
         * Resolves effective per-call timeout & fallback limits based on [AppFeatureFlags.isStrictApiTimeoutEnabled].
         * - When `true`: UTILITY = 18s (max 2 fallback attempts), NARRATIVE = 60s (full chain).
         * - When `false`: readTimeout = 0 (unlimited), generous 300s safety cap so reasoning/local models finish cleanly.
         */
        fun resolveTimeoutConfig(
            mode: ExecutionMode,
            requestedTimeoutMs: Long? = null,
            strictOverride: Boolean? = null
        ): ResolvedTimeoutConfig {
            val strict = strictOverride ?: AppFeatureFlags.isStrictApiTimeoutEnabled
            if (!strict) {
                return ResolvedTimeoutConfig(
                    readTimeoutMs = 0L,
                    callTimeoutMs = UNLIMITED_SAFETY_CALL_TIMEOUT_MS,
                    maxFallbackAttempts = Int.MAX_VALUE,
                    strictEnabled = false
                )
            }
            return when (mode) {
                ExecutionMode.UTILITY -> {
                    val effectiveMs = if (requestedTimeoutMs != null && requestedTimeoutMs > 0L) {
                        minOf(requestedTimeoutMs, STRICT_UTILITY_TIMEOUT_MS)
                    } else {
                        STRICT_UTILITY_TIMEOUT_MS
                    }
                    ResolvedTimeoutConfig(
                        readTimeoutMs = effectiveMs,
                        callTimeoutMs = effectiveMs,
                        maxFallbackAttempts = STRICT_UTILITY_MAX_ATTEMPTS,
                        strictEnabled = true
                    )
                }
                ExecutionMode.NARRATIVE -> {
                    val effectiveMs = if (requestedTimeoutMs != null && requestedTimeoutMs > 0L) {
                        minOf(requestedTimeoutMs, STRICT_NARRATIVE_TIMEOUT_MS)
                    } else {
                        STRICT_NARRATIVE_TIMEOUT_MS
                    }
                    ResolvedTimeoutConfig(
                        readTimeoutMs = effectiveMs,
                        callTimeoutMs = effectiveMs,
                        maxFallbackAttempts = Int.MAX_VALUE,
                        strictEnabled = true
                    )
                }
            }
        }
        internal fun sanitizeFallbackLogEntry(entry: ProviderFallbackLogEntry): ProviderFallbackLogEntry {
            val cleanErr = entry.errorMessage?.let { SecureApiKeyVault.redactSecrets(it).take(260) }
            return if (cleanErr == entry.errorMessage) entry else entry.copy(errorMessage = cleanErr)
        }
    }

    private fun emitFallbackLog(entry: ProviderFallbackLogEntry) {
        onLogFallback(sanitizeFallbackLogEntry(entry))
    }

    /** Coroutine-cooperative OkHttp execution: cancels the underlying socket immediately on timeout/cancellation. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation {
            try {
                cancel()
            } catch (_: Throwable) {}
        }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) {
                    cont.resume(response) { _, value, _ ->
                        try {
                            value.close()
                        } catch (_: Throwable) {}
                    }
                } else {
                    try {
                        response.close()
                    } catch (_: Throwable) {}
                }
            }
        })
    }

    fun buildProviderChain(
        settings: UserSettingsEntity,
        customProviders: Map<Long, CustomProviderEntity>,
        buildConfigGeminiKey: String
    ): List<String> {
        val freeFirst = ApiPriorityCodec.isFreeFirst(settings.fallbackChainOrder)
        val hasBuildGemini = buildConfigGeminiKey.isNotBlank() && buildConfigGeminiKey != "MY_GEMINI_API_KEY"

        fun isConfigured(providerKey: String): Boolean = when (providerKey) {
            "gemini" -> settings.customApiKey.isNotBlank() || hasBuildGemini
            "groq" -> settings.groqApiKey.isNotBlank()
            "openai" -> settings.openaiApiKey.isNotBlank()
            "claude" -> settings.claudeApiKey.isNotBlank()
            "openrouter" -> settings.openRouterApiKey.isNotBlank()
            "nvidia" -> settings.nvidiaApiKey.isNotBlank()
            "mistral" -> settings.mistralApiKey.isNotBlank()
            "llm7" -> settings.enableLlm7 && settings.llm7Enabled
            "pollinations" -> settings.enablePollinations && settings.pollinationsEnabled
            "ovh" -> settings.enableOvh && settings.ovhEnabled
            else -> if (providerKey.startsWith("custom_")) {
                val id = providerKey.removePrefix("custom_").toLongOrNull()
                id != null && customProviders.containsKey(id)
            } else false
        }

        // 1. User-ordered keyed & custom APIs (#1 = first preference, #2 = second, ...)
        val keyedOrdered = linkedSetOf<String>()
        val resolvedKeyed = ApiPriorityCodec.resolveOrderedConfiguredKeyedProviders(
            settings = settings,
            customProviders = customProviders.values.toList()
        )
        for (k in resolvedKeyed) {
            if (isConfigured(k)) keyedOrdered.add(k)
        }
        // Fallback if BuildConfig provides Gemini key even without user-entered key
        if (keyedOrdered.isEmpty() && hasBuildGemini) {
            keyedOrdered.add("gemini")
        }

        // 2. Enabled free keyless providers
        val freeEnabled = ApiProviderCatalog.FREE_KEYLESS_IDS.filter { isConfigured(it) }

        val finalChain = linkedSetOf<String>()
        if (freeFirst) {
            finalChain.addAll(freeEnabled)
            if (settings.enableAutoFallback || freeEnabled.isEmpty()) {
                finalChain.addAll(keyedOrdered)
            }
        } else {
            finalChain.addAll(keyedOrdered)
            if (settings.enableAutoFallback || keyedOrdered.isEmpty()) {
                finalChain.addAll(freeEnabled)
            }
        }

        if (finalChain.isEmpty()) {
            finalChain.add("pollinations")
            finalChain.add("llm7")
        }
        return finalChain.toList()
    }

    suspend fun executeWithFallback(
        model: String,
        settings: UserSettingsEntity,
        systemPrompt: String,
        messages: List<MessageEntity>,
        buildConfigGeminiKey: String,
        tools: List<MemoryToolDefinition> = emptyList(),
        callType: String = com.example.EmochiApplication.CALL_TYPE_NARRATIVE,
        executionMode: ExecutionMode? = null
    ): ModelResponseResult {
        val resolvedCallType = when (executionMode) {
            ExecutionMode.UTILITY -> com.example.EmochiApplication.CALL_TYPE_UTILITY
            ExecutionMode.NARRATIVE -> com.example.EmochiApplication.CALL_TYPE_NARRATIVE
            null -> callType
        }
        return com.example.EmochiApplication.withCallType(resolvedCallType) {
            withContext(Dispatchers.IO) {
                val customList = try {
                    customProviderDao.getAllProviders()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    emptyList()
                }
                val customMap = customList.associateBy { it.id }
                val rawChain = buildProviderChain(settings, customMap, buildConfigGeminiKey)
                val effectiveChain = if (settings.enableAutoFallback) {
                    rawChain
                } else {
                    rawChain.take(1)
                }

                // Circuit breaker ordering: bypass cooled-down providers unless ALL are in cooldown
                val candidates = ProviderHealthTracker.selectOrderedCandidates(effectiveChain)
                val skippedSet = effectiveChain.filter { it !in candidates }
                for (skippedKey in skippedSet) {
                    val remSec = (ProviderHealthTracker.remainingCooldownMs(skippedKey) / 1000L).coerceAtLeast(1L)
                    emitFallbackLog(
                        ProviderFallbackLogEntry(
                            providerName = skippedKey,
                            status = "COOLDOWN_SKIP",
                            errorMessage = "Devre kesici aktif (${remSec}s kaldı)",
                            layer = effectiveChain.indexOf(skippedKey) + 1
                        )
                    )
                }

                val primarySelected = settings.selectedProvider.lowercase(Locale.ROOT).trim()
                val isUtility = resolvedCallType.equals(com.example.EmochiApplication.CALL_TYPE_UTILITY, ignoreCase = true)
                val effectiveMode = if (isUtility) ExecutionMode.UTILITY else ExecutionMode.NARRATIVE
                val timeoutCfg = resolveTimeoutConfig(effectiveMode)
                val boundedCandidates = if (timeoutCfg.maxFallbackAttempts < candidates.size) {
                    candidates.take(timeoutCfg.maxFallbackAttempts)
                } else {
                    candidates
                }
                val refusalGuardEnabled = !isUtility && AppFeatureFlags.isRefusalAutoFallbackEnabled

                var lastError: Exception? = null
                var lastRefusalResult: ModelResponseResult? = null
                val latestUserText = messages.lastOrNull { it.role == "user" }?.text.orEmpty()
                val isPureOocTurn = !isUtility && com.example.util.UserSentimentAnalyzer.isPureOocMessage(latestUserText)
                var activeSystemPrompt = systemPrompt

                fun isSafetyOrEmptyException(message: String?): Boolean {
                    val m = message.orEmpty().lowercase(Locale.ROOT)
                    return m.contains("candidates boş") ||
                        m.contains("filtre engelledi") ||
                        m.contains("safety") ||
                        m.contains("prohibited_content") ||
                        m.contains("blocklist") ||
                        m.contains("content_filter") ||
                        m.contains("içerik filtresi") ||
                        m.contains("choices boş") ||
                        m.contains("boş yanıt") ||
                        m.contains("malformed_function_call")
                }

                for ((idx, providerKey) in boundedCandidates.withIndex()) {
                    val layer = idx + 1
                    val customEntity = if (providerKey.startsWith("custom_")) {
                        providerKey.removePrefix("custom_").toLongOrNull()?.let { customMap[it] }
                    } else null

                    val resolvedModel = when {
                        isUtility -> {
                            val utilRaw = EmochiRepository.resolveUtilityModel(providerKey, settings, customEntity)
                            if (customEntity != null) utilRaw.trim() else EmochiRepository.sanitizeModelName(utilRaw)
                        }
                        customEntity != null -> customEntity.modelName.trim().ifBlank {
                            EmochiRepository.sanitizeModelName(model)
                        }
                        idx == 0 && providerKey == primarySelected && model.isNotBlank() ->
                            EmochiRepository.sanitizeModelName(model)
                        providerKey == "groq" -> EmochiRepository.sanitizeModelName(settings.groqModel.ifBlank { "openai/gpt-oss-120b" })
                        providerKey == "openai" -> settings.openaiModel.ifBlank { "gpt-4o" }
                        providerKey == "gemini" -> EmochiRepository.sanitizeModelName(settings.geminiModel.ifBlank { "gemini-2.0-flash" })
                        providerKey == "claude" -> settings.claudeModel.ifBlank { "claude-3-5-sonnet-20241022" }
                        providerKey == "openrouter" -> settings.openRouterModel.ifBlank { "deepseek/deepseek-chat" }
                        providerKey == "nvidia" -> settings.nvidiaModel.ifBlank { "meta/llama-3.3-70b-instruct" }
                        providerKey == "mistral" -> settings.mistralModel.ifBlank { "mistral-large-latest" }
                        providerKey == "pollinations" -> settings.pollinationsModel.ifBlank { "openai" }
                        providerKey == "ovh" -> settings.ovhModel.ifBlank { "Meta-Llama-3_3-70B-Instruct" }
                        providerKey == "llm7" -> "default"
                        else -> "gemini-2.0-flash"
                    }

                    emitFallbackLog(
                        ProviderFallbackLogEntry(
                            providerName = "$providerKey ($resolvedModel)",
                            status = "TRYING",
                            layer = layer
                        )
                    )

                    val startMs = System.currentTimeMillis()
                    try {
                        suspend fun invokeOnce(
                            requestTools: List<MemoryToolDefinition>,
                            promptToUse: String = activeSystemPrompt
                        ): ModelResponseResult {
                            val callBlock: suspend () -> ModelResponseResult = {
                                if (customExecutor != null) {
                                    customExecutor.invoke(providerKey, resolvedModel, promptToUse, messages, requestTools)
                                } else {
                                    val adapter = LLMAdapterFactory.createAdapter(
                                        providerKey,
                                        resolvedModel,
                                        settings,
                                        customEntity,
                                        buildConfigGeminiKey
                                    )
                                    val effectiveTools = if (!isUtility && adapter.supportsFunctionCalling()) requestTools else emptyList()
                                    val llmResp = adapter.sendMessage(promptToUse, messages, effectiveTools)
                                    ModelResponseResult(
                                        text = llmResp.text,
                                        toolCalls = llmResp.toolCalls ?: emptyList(),
                                        promptTokens = llmResp.usage?.promptTokens ?: 0L,
                                        candidateTokens = llmResp.usage?.candidateTokens ?: 0L,
                                        usedProvider = llmResp.usedProvider.ifBlank { providerKey }
                                    )
                                }
                            }
                            return if (timeoutCfg.callTimeoutMs > 0L) {
                                try {
                                    withTimeout(timeoutCfg.callTimeoutMs) { callBlock() }
                                } catch (tce: TimeoutCancellationException) {
                                    // Convert provider timeout into a normal SocketTimeoutException so
                                    // the fallback loop records the timeout and advances to the next provider
                                    // instead of aborting the entire chain as a user CancellationException.
                                    throw SocketTimeoutException(
                                        "Sağlayıcı zaman aşımı ($providerKey, ${timeoutCfg.callTimeoutMs}ms): ${tce.message ?: "timeout"}"
                                    )
                                }
                            } else {
                                callBlock()
                            }
                        }

                        fun extractVisibleNarrative(raw: String): String {
                            val trimmedRaw = raw.trim()
                            if (trimmedRaw.isBlank() || trimmedRaw.equals("null", ignoreCase = true)) return ""
                            val withoutThink = trimmedRaw
                                .replace(Regex("""(?is)<think>.*?</think>"""), "")
                                .replace(Regex("""(?is)<reasoning>.*?</reasoning>"""), "")
                                .replace(Regex("""(?is)<think>.*$"""), "")
                                .replace(Regex("""(?is)<reasoning>.*$"""), "")
                                .trim()
                            if (withoutThink.isBlank()) return ""
                            return EmochiRepository.cleanEmotionTags(withoutThink).trim()
                        }

                        // On pure-OOC setup messages (e.g. long parenthesized worldbuilding blocks),
                        // omit native memory tools during the narrative reply so models don't return
                        // tool-calls-only empty content (post-turn Neural Vault Curator saves all facts).
                        val initialTools = if (!isUtility && !isPureOocTurn) tools else emptyList()
                        var candidateResult: ModelResponseResult? = null
                        var firstCallException: Exception? = null
                        try {
                            candidateResult = invokeOnce(initialTools, activeSystemPrompt)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: Exception) {
                            if (!isUtility && isSafetyOrEmptyException(e.message)) {
                                firstCallException = e
                            } else {
                                throw e
                            }
                        }

                        var cleanText = candidateResult?.let { extractVisibleNarrative(it.text) }.orEmpty()

                        // Multi-stage recovery:
                        // If Call 1 returned blank/think-only/tag-only/tool-only OR threw a safety/empty filter error,
                        // sanitize the prompt (removing +18/NSFW & ACTIVE_MEMORY_CALL triggers, adding explicit
                        // Turkish narrative recovery instructions) and retry ONCE on the same provider without tools.
                        if (!isUtility && cleanText.isBlank()) {
                            val preservedTools = candidateResult?.toolCalls.orEmpty()
                            val safePrompt = com.example.data.repository.SystemPromptBuilder.sanitizeForSafeRetry(
                                systemPrompt = activeSystemPrompt,
                                isPureOoc = isPureOocTurn
                            )
                            activeSystemPrompt = safePrompt
                            val followUp = try {
                                invokeOnce(emptyList(), safePrompt)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (retryErr: Exception) {
                                if (firstCallException == null) firstCallException = retryErr
                                null
                            }
                            if (followUp != null) {
                                val followClean = extractVisibleNarrative(followUp.text)
                                if (followClean.isNotBlank()) {
                                    candidateResult = followUp.copy(
                                        toolCalls = if (followUp.toolCalls.isNotEmpty()) followUp.toolCalls else preservedTools,
                                        promptTokens = (candidateResult?.promptTokens ?: 0L) + followUp.promptTokens,
                                        candidateTokens = (candidateResult?.candidateTokens ?: 0L) + followUp.candidateTokens
                                    )
                                    cleanText = followClean
                                }
                            }
                        }

                        val latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)

                        if (cleanText.isBlank() || candidateResult == null) {
                            ProviderHealthTracker.recordFailure(
                                providerKey = providerKey,
                                failureType = ProviderFailureType.EMPTY_RESPONSE,
                                errorMessage = firstCallException?.message ?: "Boş veya yalnızca etiket içeren yanıt döndü"
                            )
                            throw firstCallException ?: IllegalStateException("Sağlayıcı ($providerKey) boş yanıt döndürdü.")
                        }

                        // Configurable OOC Censorship / Moralizing Protection (0s lockout, current-turn only)
                        if (refusalGuardEnabled && cleanText.isNotBlank()) {
                            val refusalCheck = RefusalDetector.detectOocRefusal(cleanText)
                            if (refusalCheck.isRefusal) {
                                ProviderHealthTracker.recordFailure(
                                    providerKey = providerKey,
                                    failureType = ProviderFailureType.CONTENT_REFUSAL,
                                    errorMessage = refusalCheck.matchedReason
                                )
                                lastRefusalResult = candidateResult
                                val hasNextProvider = idx < boundedCandidates.lastIndex
                                emitFallbackLog(
                                    ProviderFallbackLogEntry(
                                        providerName = "$providerKey ($resolvedModel)",
                                        status = "OOC_REFUSAL_FALLBACK",
                                        errorMessage = refusalCheck.matchedReason,
                                        layer = layer
                                    )
                                )
                                if (hasNextProvider) {
                                    continue
                                } else {
                                    return@withContext candidateResult
                                }
                            }
                        }

                        ProviderHealthTracker.recordSuccess(providerKey, latencyMs)
                        emitFallbackLog(
                            ProviderFallbackLogEntry(
                                providerName = candidateResult.usedProvider,
                                status = "SUCCESS",
                                layer = layer
                            )
                        )
                        return@withContext candidateResult
                    } catch (ce: CancellationException) {
                        // CRITICAL: User/scope cancellation must NEVER penalize provider health or trigger cooldown
                        throw ce
                    } catch (e: Exception) {
                        lastError = e
                        val failureType = ProviderHealthTracker.classifyFailure(errorMessage = e.message)
                        if (failureType != ProviderFailureType.EMPTY_RESPONSE) {
                            ProviderHealthTracker.recordFailure(
                                providerKey = providerKey,
                                failureType = failureType,
                                errorMessage = e.message ?: "Bilinmeyen hata"
                            )
                        }
                        emitFallbackLog(
                            ProviderFallbackLogEntry(
                                providerName = providerKey,
                                status = "FAILED",
                                errorMessage = e.message ?: "Bilinmeyen hata",
                                layer = layer
                            )
                        )
                    }
                }

                // If every remaining provider errored after an earlier refusal, return the refusal rather than crashing
                lastRefusalResult?.let { return@withContext it }

                throw lastError ?: IllegalStateException("Tüm AI sağlayıcıları yanıt vermekte başarısız oldu.")
            }
        }
    }

    /**
     * Sistem #23: Gerçek Zamanlı Akış (SSE Streaming) + Akıllı Fallback + Gizli Etiket Kalkanı.
     *
     * - [AppFeatureFlags.isSseStreamingEnabled] == false ise doğrudan klasik tek-parça [executeWithFallback] yoluna düşer.
     * - [AppFeatureFlags.isStrictApiTimeoutEnabled] bayrağına tam uyar (kapalıysa sınırsız okuma beklemesi).
     * - İlk tokendan önce oluşan 401/403/429/5xx veya ağ hatalarında kullanıcıya yarım metin göstermeden
     *   sıradaki yedek sağlayıcıya geçer; 400 stream reddinde aynı sağlayıcıyı non-stream dener.
     * - Kullanıcı iptalinde ([CancellationException]) OkHttp soketini anında kapatır ve
     *   [ProviderHealthTracker]'a 0 ceza yazar.
     */
    suspend fun executeChatStream(
        model: String,
        settings: UserSettingsEntity,
        systemPrompt: String,
        messages: List<MessageEntity>,
        buildConfigGeminiKey: String,
        tools: List<MemoryToolDefinition> = emptyList(),
        customLengthHint: String = "",
        allowAutoContinuation: Boolean = true,
        onVisibleDelta: suspend (visibleSnapshot: String, isThinking: Boolean) -> Unit,
        onFirstToken: () -> Unit = {},
        onResetVisibleStream: suspend () -> Unit = {}
    ): StreamResult {
        if (!AppFeatureFlags.isSseStreamingEnabled) {
            val nonStream = executeWithFallback(
                model = model,
                settings = settings,
                systemPrompt = systemPrompt,
                messages = messages,
                buildConfigGeminiKey = buildConfigGeminiKey,
                tools = tools,
                executionMode = ExecutionMode.NARRATIVE
            )
            val clean = com.example.util.ProtocolTagStripper.stripAllInternalProtocols(
                EmochiRepository.cleanEmotionTags(nonStream.text)
            ).trim()
            val incomplete = isMessageIncomplete(clean, nonStream.finishReason, streamInterrupted = false)
            onFirstToken()
            onVisibleDelta(clean, false)
            return StreamResult(
                response = nonStream.copy(isIncomplete = incomplete),
                visibleText = clean,
                usedStreaming = false,
                finishReason = nonStream.finishReason,
                isIncomplete = incomplete
            )
        }

        return com.example.EmochiApplication.withCallType(com.example.EmochiApplication.CALL_TYPE_NARRATIVE) {
            withContext(Dispatchers.IO) {
                val customList = try {
                    customProviderDao.getAllProviders()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    emptyList()
                }
                val customMap = customList.associateBy { it.id }
                val rawChain = buildProviderChain(settings, customMap, buildConfigGeminiKey)
                val effectiveChain = if (settings.enableAutoFallback) rawChain else rawChain.take(1)
                val candidates = ProviderHealthTracker.selectOrderedCandidates(effectiveChain)
                val skippedSet = effectiveChain.filter { it !in candidates }
                for (skippedKey in skippedSet) {
                    val remSec = (ProviderHealthTracker.remainingCooldownMs(skippedKey) / 1000L).coerceAtLeast(1L)
                    emitFallbackLog(
                        ProviderFallbackLogEntry(
                            providerName = skippedKey,
                            status = "COOLDOWN_SKIP",
                            errorMessage = "Devre kesici aktif (${remSec}s kaldı)",
                            layer = effectiveChain.indexOf(skippedKey) + 1
                        )
                    )
                }

                val primarySelected = settings.selectedProvider.lowercase(Locale.ROOT).trim()
                val timeoutCfg = resolveTimeoutConfig(ExecutionMode.NARRATIVE)
                val refusalGuardEnabled = AppFeatureFlags.isRefusalAutoFallbackEnabled
                val latestUserText = messages.lastOrNull { it.role == "user" }?.text.orEmpty()
                val isPureOocTurn = com.example.util.UserSentimentAnalyzer.isPureOocMessage(latestUserText)

                // Smart timeout separation:
                // - Never kill an actively streaming long narrative with a hard callTimeout (`0L`)!
                // - Initial wait for first token: 35s (strict) / 120s (relaxed for reasoning models).
                // - Inter-chunk stall read timeout: 28s once tokens are actively flowing.
                val firstTokenTimeoutMs = if (timeoutCfg.strictEnabled) STREAM_FIRST_TOKEN_STRICT_MS else STREAM_FIRST_TOKEN_RELAXED_MS
                val interChunkTimeoutMs = STREAM_INTER_CHUNK_STALL_MS
                val streamClient = RetrofitClient.okHttpClient.newBuilder()
                    .connectTimeout(30_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .writeTimeout(30_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .readTimeout(maxOf(firstTokenTimeoutMs, interChunkTimeoutMs), java.util.concurrent.TimeUnit.MILLISECONDS)
                    .callTimeout(0L, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .build()

                var lastError: Exception? = null
                var lastRefusalResult: StreamResult? = null
                var activeSystemPrompt = systemPrompt

                for ((idx, providerKey) in candidates.withIndex()) {
                    val layer = idx + 1
                    val customEntity = if (providerKey.startsWith("custom_")) {
                        providerKey.removePrefix("custom_").toLongOrNull()?.let { customMap[it] }
                    } else null

                    val resolvedModel = when {
                        customEntity != null -> customEntity.modelName.trim().ifBlank {
                            EmochiRepository.sanitizeModelName(model)
                        }
                        idx == 0 && providerKey == primarySelected && model.isNotBlank() ->
                            EmochiRepository.sanitizeModelName(model)
                        providerKey == "groq" -> EmochiRepository.sanitizeModelName(settings.groqModel.ifBlank { "openai/gpt-oss-120b" })
                        providerKey == "openai" -> settings.openaiModel.ifBlank { "gpt-4o" }
                        providerKey == "gemini" -> EmochiRepository.sanitizeModelName(settings.geminiModel.ifBlank { "gemini-2.0-flash" })
                        providerKey == "claude" -> settings.claudeModel.ifBlank { "claude-3-5-sonnet-20241022" }
                        providerKey == "openrouter" -> settings.openRouterModel.ifBlank { "deepseek/deepseek-chat" }
                        providerKey == "nvidia" -> settings.nvidiaModel.ifBlank { "meta/llama-3.3-70b-instruct" }
                        providerKey == "mistral" -> settings.mistralModel.ifBlank { "mistral-large-latest" }
                        providerKey == "pollinations" -> settings.pollinationsModel.ifBlank { "openai" }
                        providerKey == "ovh" -> settings.ovhModel.ifBlank { "Meta-Llama-3_3-70B-Instruct" }
                        providerKey == "llm7" -> "default"
                        else -> "gemini-2.0-flash"
                    }

                    emitFallbackLog(
                        ProviderFallbackLogEntry(
                            providerName = "$providerKey ($resolvedModel) [SSE]",
                            status = "TRYING",
                            layer = layer
                        )
                    )

                    val startMs = System.currentTimeMillis()
                    var firstTokenFired = false
                    val sanitizer = StreamingTextSanitizer()
                    var lastThinkingReported = false
                    var refusalEarlyDetected = false
                    var refusalReason = ""
                    var totalPromptTokens = 0L
                    var totalCandidateTokens = 0L
                    var lastFinishReason = ""

                    suspend fun handleRawToken(rawToken: String) {
                        if (rawToken.isEmpty()) return
                        val delta = sanitizer.append(rawToken)
                        if (delta.visibleDelta.isNotEmpty()) {
                            if (!firstTokenFired) {
                                firstTokenFired = true
                                onFirstToken()
                            }
                            lastThinkingReported = delta.isThinking
                            onVisibleDelta(sanitizer.visibleText, delta.isThinking)

                            if (refusalGuardEnabled &&
                                idx < candidates.lastIndex &&
                                !refusalEarlyDetected &&
                                sanitizer.visibleText.length in 90..260
                            ) {
                                val earlyCheck = RefusalDetector.detectOocRefusal(sanitizer.visibleText)
                                if (earlyCheck.isRefusal) {
                                    refusalEarlyDetected = true
                                    refusalReason = earlyCheck.matchedReason
                                    throw StreamRefusalAbortException(earlyCheck.matchedReason)
                                }
                            }
                        } else if (delta.isThinking != lastThinkingReported) {
                            lastThinkingReported = delta.isThinking
                            onVisibleDelta(sanitizer.visibleText, delta.isThinking)
                        }
                    }

                    suspend fun handleReasoningToken(reasoningToken: String) {
                        if (reasoningToken.isEmpty()) return
                        if (!lastThinkingReported) {
                            lastThinkingReported = true
                            onVisibleDelta(sanitizer.visibleText, true)
                        }
                    }

                    try {
                        val streamResponse: ModelResponseResult = if (customStreamExecutor != null) {
                            val res = customStreamExecutor.invoke(
                                providerKey,
                                resolvedModel,
                                activeSystemPrompt,
                                messages,
                                { tok -> handleRawToken(tok) },
                                { reas -> handleReasoningToken(reas) }
                            )
                            val finalRaw = if (sanitizer.rawFullText.isNotEmpty()) sanitizer.rawFullText else res.text
                            res.copy(text = finalRaw)
                        } else {
                            val reqPair = buildNarrativeStreamHttpRequest(
                                providerKey = providerKey,
                                model = resolvedModel,
                                settings = settings,
                                customEntity = customEntity,
                                buildConfigGeminiKey = buildConfigGeminiKey,
                                systemPrompt = activeSystemPrompt,
                                messages = messages,
                                customLengthHint = customLengthHint
                            )

                            if (reqPair == null) {
                                // Provider without SSE support (e.g. Anthropic) -> clean single-shot fallback for this provider
                                val single = executeSingleProviderNonStream(
                                    providerKey = providerKey,
                                    resolvedModel = resolvedModel,
                                    settings = settings,
                                    customEntity = customEntity,
                                    buildConfigGeminiKey = buildConfigGeminiKey,
                                    systemPrompt = activeSystemPrompt,
                                    messages = messages,
                                    tools = if (!isPureOocTurn) tools else emptyList()
                                )
                                handleRawToken(single.text)
                                single
                            } else {
                                val (httpRequest, sseFormat) = reqPair
                                collectSseWithSmartTimeouts(
                                    streamClient = streamClient,
                                    httpRequest = httpRequest,
                                    sseFormat = sseFormat,
                                    firstTokenTimeoutMs = firstTokenTimeoutMs,
                                    interChunkTimeoutMs = interChunkTimeoutMs
                                ) { chunk ->
                                    if (chunk.promptTokens > 0L) totalPromptTokens = chunk.promptTokens
                                    if (chunk.candidateTokens > 0L) totalCandidateTokens = chunk.candidateTokens
                                    if (chunk.finishReason.isNotEmpty()) lastFinishReason = chunk.finishReason
                                    if (chunk.reasoningToken.isNotEmpty()) {
                                        handleReasoningToken(chunk.reasoningToken)
                                    }
                                    if (chunk.token.isNotEmpty()) {
                                        handleRawToken(chunk.token)
                                    }
                                }
                                ModelResponseResult(
                                    text = sanitizer.rawFullText,
                                    toolCalls = emptyList(),
                                    promptTokens = totalPromptTokens,
                                    candidateTokens = totalCandidateTokens,
                                    usedProvider = providerKey,
                                    finishReason = lastFinishReason
                                )
                            }
                        }

                        // Finalize sanitizer lookahead buffer
                        val finishDelta = sanitizer.finish()
                        if (finishDelta.visibleDelta.isNotEmpty() || lastThinkingReported) {
                            if (finishDelta.visibleDelta.isNotEmpty() && !firstTokenFired) {
                                firstTokenFired = true
                                onFirstToken()
                            }
                            lastThinkingReported = false
                            onVisibleDelta(sanitizer.visibleText, false)
                        }

                        val visibleClean = EmochiRepository.cleanEmotionTags(sanitizer.visibleText)
                            .ifBlank { EmochiRepository.cleanEmotionTags(streamResponse.text) }
                            .trim()
                        val isSafetyTruncated = lastFinishReason.uppercase(Locale.ROOT) in setOf(
                            "SAFETY", "PROHIBITED_CONTENT", "CONTENT_FILTER", "RECITATION", "BLOCKLIST"
                        ) && visibleClean.length < 40

                        if (visibleClean.isBlank() || isSafetyTruncated) {
                            if (isSafetyTruncated) onResetVisibleStream()
                            // Empty/think-only stream -> try one non-stream safe retry on same provider
                            val safePrompt = com.example.data.repository.SystemPromptBuilder.sanitizeForSafeRetry(
                                systemPrompt = activeSystemPrompt,
                                isPureOoc = isPureOocTurn
                            )
                            activeSystemPrompt = safePrompt
                            val retryRes = try {
                                executeSingleProviderNonStream(
                                    providerKey = providerKey,
                                    resolvedModel = resolvedModel,
                                    settings = settings,
                                    customEntity = customEntity,
                                    buildConfigGeminiKey = buildConfigGeminiKey,
                                    systemPrompt = safePrompt,
                                    messages = messages,
                                    tools = emptyList()
                                )
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Exception) {
                                null
                            }
                            val retryClean = retryRes?.let { EmochiRepository.cleanEmotionTags(it.text).trim() }.orEmpty()
                            if (retryRes != null && retryClean.isNotBlank()) {
                                val latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                                if (!firstTokenFired) {
                                    firstTokenFired = true
                                    onFirstToken()
                                }
                                onVisibleDelta(retryClean, false)
                                ProviderHealthTracker.recordSuccess(providerKey, latencyMs)
                                return@withContext StreamResult(
                                    response = retryRes,
                                    visibleText = retryClean,
                                    usedStreaming = false
                                )
                            }
                            ProviderHealthTracker.recordFailure(
                                providerKey = providerKey,
                                failureType = ProviderFailureType.EMPTY_RESPONSE,
                                errorMessage = "SSE akışı boş yanıt döndürdü"
                            )
                            throw IllegalStateException("SSE sağlayıcısı ($providerKey) boş yanıt döndürdü.")
                        }

                        // End-of-stream refusal_auto_fallback check
                        if (refusalGuardEnabled) {
                            val refusalCheck = RefusalDetector.detectOocRefusal(visibleClean)
                            if (refusalCheck.isRefusal) {
                                ProviderHealthTracker.recordFailure(
                                    providerKey = providerKey,
                                    failureType = ProviderFailureType.CONTENT_REFUSAL,
                                    errorMessage = refusalCheck.matchedReason
                                )
                                val refusedResult = StreamResult(
                                    response = streamResponse,
                                    visibleText = visibleClean,
                                    usedStreaming = true
                                )
                                lastRefusalResult = refusedResult
                                emitFallbackLog(
                                    ProviderFallbackLogEntry(
                                        providerName = "$providerKey ($resolvedModel) [SSE]",
                                        status = "OOC_REFUSAL_FALLBACK",
                                        errorMessage = refusalCheck.matchedReason,
                                        layer = layer
                                    )
                                )
                                if (idx < candidates.lastIndex) {
                                    onResetVisibleStream()
                                    continue
                                } else {
                                    return@withContext refusedResult
                                }
                            }
                        }

                        var finalVisibleClean = visibleClean
                        var finalRawCombined = streamResponse.text
                        var finalFinishReason = lastFinishReason.ifBlank { streamResponse.finishReason }
                        var finalPromptTokens = totalPromptTokens.coerceAtLeast(streamResponse.promptTokens)
                        var finalCandidateTokens = totalCandidateTokens.coerceAtLeast(streamResponse.candidateTokens)
                        var finalIncomplete = isMessageIncomplete(
                            visibleText = finalVisibleClean,
                            finishReason = finalFinishReason,
                            streamInterrupted = false
                        )

                        // Late-cut auto-continuation: if truncated after >= 120 chars, silently run 1 seamless continuation
                        if (allowAutoContinuation && finalIncomplete && finalVisibleClean.length >= EARLY_CUT_MIN_CHARS) {
                            val cont = tryExecuteSeamlessContinuation(
                                streamClient = streamClient,
                                providerKey = providerKey,
                                resolvedModel = resolvedModel,
                                settings = settings,
                                customEntity = customEntity,
                                buildConfigGeminiKey = buildConfigGeminiKey,
                                systemPrompt = activeSystemPrompt,
                                messages = messages,
                                existingVisiblePrefix = finalVisibleClean,
                                customLengthHint = customLengthHint,
                                firstTokenTimeoutMs = firstTokenTimeoutMs,
                                interChunkTimeoutMs = interChunkTimeoutMs,
                                onVisibleJoined = { joined -> onVisibleDelta(joined, false) }
                            )
                            if (cont != null && cont.appendedVisible.isNotBlank()) {
                                finalVisibleClean = cont.joinedVisible
                                finalRawCombined = cont.combinedRaw
                                finalFinishReason = cont.finishReason.ifBlank { finalFinishReason }
                                finalPromptTokens += cont.promptTokens
                                finalCandidateTokens += cont.candidateTokens
                                finalIncomplete = isMessageIncomplete(
                                    visibleText = finalVisibleClean,
                                    finishReason = finalFinishReason,
                                    streamInterrupted = false
                                )
                                onVisibleDelta(finalVisibleClean, false)
                            }
                        }

                        val latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                        ProviderHealthTracker.recordSuccess(providerKey, latencyMs)
                        emitFallbackLog(
                            ProviderFallbackLogEntry(
                                providerName = streamResponse.usedProvider.ifBlank { providerKey },
                                status = "SUCCESS",
                                layer = layer
                            )
                        )
                        return@withContext StreamResult(
                            response = streamResponse.copy(
                                text = finalRawCombined,
                                promptTokens = finalPromptTokens,
                                candidateTokens = finalCandidateTokens,
                                usedProvider = streamResponse.usedProvider.ifBlank { providerKey },
                                finishReason = finalFinishReason,
                                isIncomplete = finalIncomplete
                            ),
                            visibleText = finalVisibleClean,
                            usedStreaming = true,
                            finishReason = finalFinishReason,
                            isIncomplete = finalIncomplete
                        )
                    } catch (tce: TimeoutCancellationException) {
                        val timeoutErr = SocketTimeoutException("SSE akışı zaman aşımına uğradı ($providerKey)")
                        lastError = timeoutErr
                        if (firstTokenFired) {
                            sanitizer.finish()
                            val partialClean = EmochiRepository.cleanEmotionTags(sanitizer.visibleText).trim()
                            if (partialClean.length >= EARLY_CUT_MIN_CHARS) {
                                // Late timeout: try 1 seamless continuation before returning incomplete
                                val cont = if (allowAutoContinuation) {
                                    tryExecuteSeamlessContinuation(
                                        streamClient = streamClient,
                                        providerKey = providerKey,
                                        resolvedModel = resolvedModel,
                                        settings = settings,
                                        customEntity = customEntity,
                                        buildConfigGeminiKey = buildConfigGeminiKey,
                                        systemPrompt = activeSystemPrompt,
                                        messages = messages,
                                        existingVisiblePrefix = partialClean,
                                        customLengthHint = customLengthHint,
                                        firstTokenTimeoutMs = firstTokenTimeoutMs,
                                        interChunkTimeoutMs = interChunkTimeoutMs,
                                        onVisibleJoined = { joined -> onVisibleDelta(joined, false) }
                                    )
                                } else null
                                val finalVis = cont?.joinedVisible ?: partialClean
                                val finalRaw = cont?.combinedRaw ?: sanitizer.rawFullText.ifBlank { partialClean }
                                val stillIncomplete = cont == null || isMessageIncomplete(finalVis, cont.finishReason, false)
                                onVisibleDelta(finalVis, false)
                                return@withContext StreamResult(
                                    response = ModelResponseResult(
                                        text = finalRaw,
                                        promptTokens = totalPromptTokens + (cont?.promptTokens ?: 0L),
                                        candidateTokens = totalCandidateTokens + (cont?.candidateTokens ?: 0L),
                                        usedProvider = providerKey,
                                        finishReason = cont?.finishReason?.ifBlank { "INCOMPLETE" } ?: "INCOMPLETE",
                                        isIncomplete = stillIncomplete
                                    ),
                                    visibleText = finalVis,
                                    usedStreaming = true,
                                    finishReason = cont?.finishReason?.ifBlank { "INCOMPLETE" } ?: "INCOMPLETE",
                                    isIncomplete = stillIncomplete
                                )
                            } else {
                                // Early cut (< 120 chars): NEVER treat as SUCCESS — reset & try next fallback provider!
                                onResetVisibleStream()
                            }
                        }
                        ProviderHealthTracker.recordFailure(
                            providerKey = providerKey,
                            failureType = ProviderFailureType.SERVER_OR_TIMEOUT,
                            errorMessage = timeoutErr.message ?: "SSE zaman aşımı"
                        )
                        emitFallbackLog(
                            ProviderFallbackLogEntry(
                                providerName = "$providerKey [SSE]",
                                status = "FAILED",
                                errorMessage = timeoutErr.message ?: "SSE zaman aşımı",
                                layer = layer
                            )
                        )
                    } catch (ce: CancellationException) {
                        // CRITICAL: User stop / coroutine cancel MUST NEVER penalize provider health!
                        throw ce
                    } catch (refusalAbort: StreamRefusalAbortException) {
                        ProviderHealthTracker.recordFailure(
                            providerKey = providerKey,
                            failureType = ProviderFailureType.CONTENT_REFUSAL,
                            errorMessage = refusalAbort.reason
                        )
                        emitFallbackLog(
                            ProviderFallbackLogEntry(
                                providerName = "$providerKey ($resolvedModel) [SSE]",
                                status = "OOC_REFUSAL_FALLBACK",
                                errorMessage = refusalAbort.reason,
                                layer = layer
                            )
                        )
                        onResetVisibleStream()
                        lastError = refusalAbort
                        continue
                    } catch (e: Exception) {
                        // HTTP 400/422 before first token: model may reject `stream: true` -> retry same provider non-stream once
                        if (!firstTokenFired && e is SseStreamParser.SseHttpException && (e.httpCode == 400 || e.httpCode == 422)) {
                            val nonStreamFallback = try {
                                executeSingleProviderNonStream(
                                    providerKey = providerKey,
                                    resolvedModel = resolvedModel,
                                    settings = settings,
                                    customEntity = customEntity,
                                    buildConfigGeminiKey = buildConfigGeminiKey,
                                    systemPrompt = activeSystemPrompt,
                                    messages = messages,
                                    tools = if (!isPureOocTurn) tools else emptyList()
                                )
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Exception) {
                                null
                            }
                            val fallbackClean = nonStreamFallback?.let {
                                EmochiRepository.cleanEmotionTags(it.text).trim()
                            }.orEmpty()
                            if (nonStreamFallback != null && fallbackClean.isNotBlank()) {
                                val latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                                val fbIncomplete = isMessageIncomplete(fallbackClean, nonStreamFallback.finishReason, false)
                                onFirstToken()
                                onVisibleDelta(fallbackClean, false)
                                ProviderHealthTracker.recordSuccess(providerKey, latencyMs)
                                emitFallbackLog(
                                    ProviderFallbackLogEntry(
                                        providerName = nonStreamFallback.usedProvider.ifBlank { providerKey },
                                        status = "SUCCESS",
                                        layer = layer
                                    )
                                )
                                return@withContext StreamResult(
                                    response = nonStreamFallback.copy(isIncomplete = fbIncomplete),
                                    visibleText = fallbackClean,
                                    usedStreaming = false,
                                    finishReason = nonStreamFallback.finishReason,
                                    isIncomplete = fbIncomplete
                                )
                            }
                        }

                        // Post-first-token disconnect:
                        // - Early cut (< 120 chars): NEVER return SUCCESS; reset & advance to next provider!
                        // - Late cut (>= 120 chars): try 1 silent seamless continuation before preserving as incomplete.
                        if (firstTokenFired) {
                            sanitizer.finish()
                            val partialClean = EmochiRepository.cleanEmotionTags(sanitizer.visibleText).trim()
                            if (partialClean.length >= EARLY_CUT_MIN_CHARS) {
                                val cont = if (allowAutoContinuation) {
                                    tryExecuteSeamlessContinuation(
                                        streamClient = streamClient,
                                        providerKey = providerKey,
                                        resolvedModel = resolvedModel,
                                        settings = settings,
                                        customEntity = customEntity,
                                        buildConfigGeminiKey = buildConfigGeminiKey,
                                        systemPrompt = activeSystemPrompt,
                                        messages = messages,
                                        existingVisiblePrefix = partialClean,
                                        customLengthHint = customLengthHint,
                                        firstTokenTimeoutMs = firstTokenTimeoutMs,
                                        interChunkTimeoutMs = interChunkTimeoutMs,
                                        onVisibleJoined = { joined -> onVisibleDelta(joined, false) }
                                    )
                                } else null
                                val finalVis = cont?.joinedVisible ?: partialClean
                                val finalRaw = cont?.combinedRaw ?: sanitizer.rawFullText.ifBlank { partialClean }
                                val stillIncomplete = cont == null || isMessageIncomplete(finalVis, cont.finishReason, false)
                                onVisibleDelta(finalVis, false)
                                return@withContext StreamResult(
                                    response = ModelResponseResult(
                                        text = finalRaw,
                                        promptTokens = totalPromptTokens + (cont?.promptTokens ?: 0L),
                                        candidateTokens = totalCandidateTokens + (cont?.candidateTokens ?: 0L),
                                        usedProvider = providerKey,
                                        finishReason = cont?.finishReason?.ifBlank { "INCOMPLETE" } ?: "INCOMPLETE",
                                        isIncomplete = stillIncomplete
                                    ),
                                    visibleText = finalVis,
                                    usedStreaming = true,
                                    finishReason = cont?.finishReason?.ifBlank { "INCOMPLETE" } ?: "INCOMPLETE",
                                    isIncomplete = stillIncomplete
                                )
                            } else {
                                onResetVisibleStream()
                            }
                        }

                        lastError = e
                        val httpCode = (e as? SseStreamParser.SseHttpException)?.httpCode
                        val retryAfter = (e as? SseStreamParser.SseHttpException)?.retryAfterSeconds
                        val failureType = ProviderHealthTracker.classifyFailure(
                            httpCode = httpCode,
                            errorMessage = e.message
                        )
                        if (failureType != ProviderFailureType.EMPTY_RESPONSE) {
                            ProviderHealthTracker.recordFailure(
                                providerKey = providerKey,
                                failureType = failureType,
                                errorMessage = e.message ?: "SSE hatası",
                                retryAfterSeconds = retryAfter
                            )
                        }
                        emitFallbackLog(
                            ProviderFallbackLogEntry(
                                providerName = "$providerKey [SSE]",
                                status = "FAILED",
                                errorMessage = e.message ?: "SSE hatası",
                                layer = layer
                            )
                        )
                    }
                }

                lastRefusalResult?.let { return@withContext it }
                throw lastError ?: IllegalStateException("Tüm AI sağlayıcıları akış başlatmakta başarısız oldu.")
            }
        }
    }

    private class StreamRefusalAbortException(val reason: String) : IllegalStateException(reason)

    private suspend fun executeSingleProviderNonStream(
        providerKey: String,
        resolvedModel: String,
        settings: UserSettingsEntity,
        customEntity: CustomProviderEntity?,
        buildConfigGeminiKey: String,
        systemPrompt: String,
        messages: List<MessageEntity>,
        tools: List<MemoryToolDefinition>
    ): ModelResponseResult {
        if (customExecutor != null) {
            return customExecutor.invoke(providerKey, resolvedModel, systemPrompt, messages, tools)
        }
        val adapter = LLMAdapterFactory.createAdapter(
            providerKey,
            resolvedModel,
            settings,
            customEntity,
            buildConfigGeminiKey
        )
        val effectiveTools = if (adapter.supportsFunctionCalling()) tools else emptyList()
        val llmResp = adapter.sendMessage(systemPrompt, messages, effectiveTools)
        return ModelResponseResult(
            text = llmResp.text,
            toolCalls = llmResp.toolCalls ?: emptyList(),
            promptTokens = llmResp.usage?.promptTokens ?: 0L,
            candidateTokens = llmResp.usage?.candidateTokens ?: 0L,
            usedProvider = llmResp.usedProvider.ifBlank { providerKey }
        )
    }

    private data class SeamlessContinuationResult(
        val joinedVisible: String,
        val appendedVisible: String,
        val combinedRaw: String,
        val finishReason: String,
        val promptTokens: Long,
        val candidateTokens: Long
    )

    /**
     * Collects an SSE flow using smart timeout separation:
     * - Before first chunk (token/reasoning): allows [firstTokenTimeoutMs] (35s strict / 120s relaxed).
     * - Between subsequent chunks: enforces [interChunkTimeoutMs] (28s stall guard) with NO total callTimeout cap.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun collectSseWithSmartTimeouts(
        streamClient: okhttp3.OkHttpClient,
        httpRequest: Request,
        sseFormat: SseStreamParser.SseFormat,
        firstTokenTimeoutMs: Long,
        interChunkTimeoutMs: Long,
        onChunk: suspend (SseStreamParser.StreamChunk) -> Unit
    ) {
        kotlinx.coroutines.coroutineScope {
            val channel = kotlinx.coroutines.channels.Channel<SseStreamParser.StreamChunk>(capacity = 32)
            val producerJob = launch(Dispatchers.IO) {
                try {
                    SseStreamParser.stream(streamClient, httpRequest, sseFormat).collect { chunk ->
                        channel.send(chunk)
                    }
                    channel.close()
                } catch (t: Throwable) {
                    channel.close(t)
                }
            }
            try {
                var receivedAny = false
                while (true) {
                    val waitMs = if (!receivedAny) firstTokenTimeoutMs else interChunkTimeoutMs
                    val result = withTimeout(waitMs) { channel.receiveCatching() }
                    if (result.isClosed) {
                        result.exceptionOrNull()?.let { throw it }
                        break
                    }
                    val chunk = result.getOrNull() ?: break
                    receivedAny = true
                    onChunk(chunk)
                    if (chunk.isDone) break
                }
            } finally {
                producerJob.cancel()
                channel.close()
            }
        }
    }

    /**
     * Runs a single silent seamless continuation pass feeding the tail (~700 chars) of [existingVisiblePrefix]
     * so truncated narratives finish naturally in the exact same bubble without repeating earlier sentences.
     */
    private suspend fun tryExecuteSeamlessContinuation(
        streamClient: okhttp3.OkHttpClient,
        providerKey: String,
        resolvedModel: String,
        settings: UserSettingsEntity,
        customEntity: CustomProviderEntity?,
        buildConfigGeminiKey: String,
        systemPrompt: String,
        messages: List<MessageEntity>,
        existingVisiblePrefix: String,
        customLengthHint: String,
        firstTokenTimeoutMs: Long,
        interChunkTimeoutMs: Long,
        onVisibleJoined: suspend (String) -> Unit
    ): SeamlessContinuationResult? {
        return try {
            val tailSnippet = existingVisiblePrefix.takeLast(700)
            val continuationInstruction = MessageEntity(
                id = "seamless_continue_${System.currentTimeMillis()}",
                botId = messages.firstOrNull()?.botId.orEmpty(),
                role = "user",
                text = "[KESİNTİSİZ DEVAM KOMUTU]: Önceki yanıtın tam şu noktada yarıda kesildi:\n\"\"\"$tailSnippet\"\"\"\n" +
                    "Önceki cümleleri veya kelimeleri ASLA tekrar etme. Kaldığın kelimeden/noktadan itibaren aynı üslup ve ritimle dikişsiz devam ederek mevcut sahneyi doğal bir cümle sonuyla tamamla ve yalnızca en sona tek satır [[STATE_JSON {...}]] ekle.",
                timestamp = System.currentTimeMillis()
            )
            val assistantSoFar = MessageEntity(
                id = "seamless_partial_${System.currentTimeMillis()}",
                botId = messages.firstOrNull()?.botId.orEmpty(),
                role = "assistant",
                text = existingVisiblePrefix,
                timestamp = System.currentTimeMillis() - 1L
            )
            val contMessages = messages + assistantSoFar + continuationInstruction

            val reqPair = buildNarrativeStreamHttpRequest(
                providerKey = providerKey,
                model = resolvedModel,
                settings = settings,
                customEntity = customEntity,
                buildConfigGeminiKey = buildConfigGeminiKey,
                systemPrompt = systemPrompt,
                messages = contMessages,
                customLengthHint = customLengthHint
            ) ?: return null

            val contSanitizer = StreamingTextSanitizer()
            var contPromptTok = 0L
            var contCandTok = 0L
            var contFinishReason = ""

            collectSseWithSmartTimeouts(
                streamClient = streamClient,
                httpRequest = reqPair.first,
                sseFormat = reqPair.second,
                firstTokenTimeoutMs = firstTokenTimeoutMs.coerceAtMost(35_000L),
                interChunkTimeoutMs = interChunkTimeoutMs
            ) { chunk ->
                if (chunk.promptTokens > 0L) contPromptTok = chunk.promptTokens
                if (chunk.candidateTokens > 0L) contCandTok = chunk.candidateTokens
                if (chunk.finishReason.isNotEmpty()) contFinishReason = chunk.finishReason
                if (chunk.token.isNotEmpty()) {
                    val delta = contSanitizer.append(chunk.token)
                    if (delta.visibleDelta.isNotEmpty()) {
                        val liveJoined = joinSeamlessContinuation(existingVisiblePrefix, contSanitizer.visibleText)
                        onVisibleJoined(liveJoined)
                    }
                }
            }
            contSanitizer.finish()
            val appendedVisible = EmochiRepository.cleanEmotionTags(contSanitizer.visibleText).trim()
            if (appendedVisible.isBlank()) return null

            val joinedVisible = joinSeamlessContinuation(existingVisiblePrefix, appendedVisible)
            val rawTailSuffix = contSanitizer.rawFullText.trim()
            // Preserve any [[STATE_JSON]] emitted at the end of continuation so emotion/time parsing still receives it
            val combinedRaw = if (rawTailSuffix.contains("STATE_JSON", ignoreCase = true) ||
                com.example.util.ProtocolTagStripper.containsProtocolJsonSignature(rawTailSuffix)
            ) {
                val strippedTail = com.example.util.ProtocolTagStripper.stripAllInternalProtocols(rawTailSuffix)
                val protocolTail = rawTailSuffix.removePrefix(strippedTail).trim()
                if (protocolTail.isNotBlank()) "$joinedVisible\n$protocolTail" else joinedVisible
            } else {
                joinedVisible
            }
            SeamlessContinuationResult(
                joinedVisible = joinedVisible,
                appendedVisible = appendedVisible,
                combinedRaw = combinedRaw,
                finishReason = contFinishReason,
                promptTokens = contPromptTok,
                candidateTokens = contCandTok
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    internal fun buildNarrativeStreamHttpRequest(
        providerKey: String,
        model: String,
        settings: UserSettingsEntity,
        customEntity: CustomProviderEntity?,
        buildConfigGeminiKey: String,
        systemPrompt: String,
        messages: List<MessageEntity>,
        customLengthHint: String = ""
    ): Pair<Request, SseStreamParser.SseFormat>? {
        val jsonMedia = "application/json; charset=utf-8".toMediaType()
        val maxOutTokens = resolveNarrativeMaxOutputTokens(model, customLengthHint)
        val format: SseStreamParser.SseFormat
        val url: String
        val apiKey: String

        when {
            providerKey == "gemini" -> {
                apiKey = settings.customApiKey.ifBlank { buildConfigGeminiKey }.trim()
                if (apiKey.isBlank() || apiKey == "MY_GEMINI_API_KEY") return null
                format = SseStreamParser.SseFormat.GEMINI
                url = "https://generativelanguage.googleapis.com/v1beta/models/$model:streamGenerateContent?alt=sse"
            }
            providerKey == "claude" -> {
                apiKey = settings.claudeApiKey.trim()
                if (apiKey.isBlank()) return null
                format = SseStreamParser.SseFormat.CLAUDE
                url = "https://api.anthropic.com/v1/messages"
            }
            providerKey == "groq" -> {
                apiKey = settings.groqApiKey.trim()
                if (apiKey.isBlank()) return null
                format = SseStreamParser.SseFormat.OPENAI
                url = "https://api.groq.com/openai/v1/chat/completions"
            }
            providerKey == "openai" -> {
                apiKey = settings.openaiApiKey.trim()
                if (apiKey.isBlank()) return null
                format = SseStreamParser.SseFormat.OPENAI
                url = "https://api.openai.com/v1/chat/completions"
            }
            providerKey == "openrouter" -> {
                apiKey = settings.openRouterApiKey.trim()
                if (apiKey.isBlank()) return null
                format = SseStreamParser.SseFormat.OPENAI
                url = "https://openrouter.ai/api/v1/chat/completions"
            }
            providerKey == "nvidia" -> {
                apiKey = settings.nvidiaApiKey.trim()
                if (apiKey.isBlank()) return null
                format = SseStreamParser.SseFormat.OPENAI
                url = "https://integrate.api.nvidia.com/v1/chat/completions"
            }
            providerKey == "mistral" -> {
                apiKey = settings.mistralApiKey.trim()
                if (apiKey.isBlank()) return null
                format = SseStreamParser.SseFormat.OPENAI
                url = "https://api.mistral.ai/v1/chat/completions"
            }
            providerKey == "llm7" -> {
                apiKey = ""
                format = SseStreamParser.SseFormat.OPENAI
                url = "https://api.llm7.io/v1/chat/completions"
            }
            providerKey == "pollinations" -> {
                apiKey = ""
                format = SseStreamParser.SseFormat.OPENAI
                url = "https://text.pollinations.ai/openai/chat/completions"
            }
            providerKey == "ovh" -> {
                apiKey = ""
                format = SseStreamParser.SseFormat.OPENAI
                url = "https://oai.endpoints.kepler.ai.cloud.ovh.net/v1/chat/completions"
            }
            customEntity != null -> {
                val cleanBase = customEntity.baseUrl.trim().trimEnd('/')
                apiKey = decryptCustomApiKey(customEntity.apiKeyEncrypted)
                val fmt = customEntity.apiFormat.lowercase(Locale.ROOT).trim()
                when {
                    fmt == "anthropic" || cleanBase.contains("anthropic.com") -> {
                        format = SseStreamParser.SseFormat.CLAUDE
                        url = resolveAnthropicMessagesUrl(cleanBase)
                    }
                    fmt == "gemini" || cleanBase.contains("generativelanguage.googleapis.com") -> {
                        format = SseStreamParser.SseFormat.GEMINI
                        url = resolveGeminiEndpointUrl(cleanBase, model, stream = true)
                    }
                    else -> {
                        format = SseStreamParser.SseFormat.OPENAI
                        url = resolveOpenAiChatCompletionsUrl(cleanBase)
                    }
                }
            }
            else -> return null
        }

        val reqBuilder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .header("Cache-Control", "no-cache")
            .header(
                com.example.EmochiApplication.HEADER_CALL_TYPE,
                com.example.EmochiApplication.CALL_TYPE_NARRATIVE
            )

        if (url.contains("openrouter.ai", ignoreCase = true)) {
            reqBuilder.header("HTTP-Referer", com.example.EmochiApplication.OPENROUTER_REFERER)
            reqBuilder.header("X-Title", com.example.EmochiApplication.OPENROUTER_TITLE)
        }

        val payload = when (format) {
            SseStreamParser.SseFormat.GEMINI -> {
                if (apiKey.isNotBlank()) reqBuilder.header("x-goog-api-key", apiKey)
                val contents = JSONArray()
                var lastRole: String? = null
                var lastParts: JSONArray? = null
                for (msg in messages) {
                    if (msg.text.isBlank()) continue
                    val role = if (msg.role == "user") "user" else "model"
                    if (role == lastRole && lastParts != null) {
                        lastParts.put(JSONObject().put("text", msg.text))
                    } else {
                        val parts = JSONArray().put(JSONObject().put("text", msg.text))
                        contents.put(JSONObject().put("role", role).put("parts", parts))
                        lastRole = role
                        lastParts = parts
                    }
                }
                if (contents.length() == 0) {
                    contents.put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", "...")))
                    )
                }
                JSONObject().apply {
                    if (systemPrompt.isNotBlank()) {
                        put(
                            "system_instruction",
                            JSONObject().put(
                                "parts",
                                JSONArray().put(JSONObject().put("text", systemPrompt))
                            )
                        )
                    }
                    put("contents", contents)
                    put(
                        "generationConfig",
                        JSONObject()
                            .put("temperature", 0.90)
                            .put("topP", 0.95)
                            .put("maxOutputTokens", maxOutTokens)
                    )
                    put(
                        "safetySettings",
                        JSONArray().apply {
                            listOf(
                                "HARM_CATEGORY_HARASSMENT",
                                "HARM_CATEGORY_HATE_SPEECH",
                                "HARM_CATEGORY_SEXUALLY_EXPLICIT",
                                "HARM_CATEGORY_DANGEROUS_CONTENT",
                                "HARM_CATEGORY_CIVIC_INTEGRITY"
                            ).forEach { cat ->
                                put(JSONObject().put("category", cat).put("threshold", "BLOCK_NONE"))
                            }
                        }
                    )
                }
            }
            SseStreamParser.SseFormat.CLAUDE -> {
                reqBuilder.header("anthropic-version", "2023-06-01")
                if (apiKey.isNotBlank()) reqBuilder.header("x-api-key", apiKey)
                val msgsArr = buildAnthropicAlternatingMessages(messages)
                JSONObject().apply {
                    put("model", model)
                    if (systemPrompt.isNotBlank()) put("system", systemPrompt)
                    put("max_tokens", maxOutTokens.coerceAtMost(8192))
                    put("temperature", 0.90)
                    put("stream", true)
                    put("messages", msgsArr)
                }
            }
            else -> {
                if (apiKey.isNotBlank()) reqBuilder.header("Authorization", "Bearer $apiKey")
                val msgsArr = JSONArray()
                if (systemPrompt.isNotBlank()) {
                    msgsArr.put(JSONObject().put("role", "system").put("content", systemPrompt))
                }
                for (msg in messages) {
                    if (msg.text.isBlank()) continue
                    val role = if (msg.role == "user") "user" else "assistant"
                    msgsArr.put(JSONObject().put("role", role).put("content", msg.text))
                }
                val isReasoning = isOpenAiReasoningModel(model)
                JSONObject().apply {
                    put("model", model)
                    put("messages", msgsArr)
                    if (!isReasoning) {
                        put("temperature", 0.90)
                        put("top_p", 0.95)
                        put("max_tokens", maxOutTokens)
                    } else {
                        put("max_completion_tokens", maxOutTokens)
                    }
                    put("stream", true)
                }
            }
        }

        return Pair(reqBuilder.post(payload.toString().toRequestBody(jsonMedia)).build(), format)
    }

    /**
     * Executes a low-token, low-temperature (0.15) utility request strictly routed through
     * EmochiRepository.resolveUtilityModel() with internal header X-Emochi-Call-Type: utility
     * stripped by EmochiApplication.createTemperatureInterceptor() before network transmission.
     * Used by: Co-Piloted AI RAG picker, post-turn Neural Vault Curator, 50-msg Checkpoint summarizer,
     * Baseline Emotion Engine, BackgroundEmotionAuditWorker, and BackgroundMemoryMergeWorker.
     */
    suspend fun executeUtilityRequest(
        settings: UserSettingsEntity,
        systemPrompt: String,
        userMessage: String,
        buildConfigGeminiKey: String,
        maxTokens: Int = 420,
        timeoutMs: Long = STRICT_UTILITY_TIMEOUT_MS
    ): ModelResponseResult = withContext(Dispatchers.IO) {
        val customList = try {
            customProviderDao.getAllProviders()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList()
        }
        val customMap = customList.associateBy { it.id }
        val chain = buildProviderChain(settings, customMap, buildConfigGeminiKey)
        val timeoutCfg = resolveTimeoutConfig(ExecutionMode.UTILITY, timeoutMs)
        val rawCandidates = ProviderHealthTracker.selectOrderedCandidates(chain)
        val candidates = if (timeoutCfg.maxFallbackAttempts < rawCandidates.size) {
            rawCandidates.take(timeoutCfg.maxFallbackAttempts)
        } else {
            rawCandidates
        }

        // Share RetrofitClient's singleton ConnectionPool & Dispatcher via newBuilder() — zero pool leaks
        val connectMs = if (timeoutCfg.strictEnabled) timeoutCfg.readTimeoutMs else 30_000L
        val clientBuilder = RetrofitClient.okHttpClient.newBuilder()
            .connectTimeout(connectMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            .readTimeout(timeoutCfg.readTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            .writeTimeout(connectMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            .callTimeout(timeoutCfg.callTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)

        val tempInterceptor = com.example.EmochiApplication.installedTemperatureInterceptor
        if (clientBuilder.interceptors().none { it === tempInterceptor }) {
            clientBuilder.interceptors().add(0, com.example.EmochiApplication.createTemperatureInterceptor())
        }
        val externalInterceptor = RetrofitClient.customInterceptor
        if (externalInterceptor != null &&
            externalInterceptor !== tempInterceptor &&
            clientBuilder.interceptors().none { it === externalInterceptor }
        ) {
            clientBuilder.addInterceptor(externalInterceptor)
        }
        val utilityClient = clientBuilder.build()

        var lastError: Exception? = null
        for (providerKey in candidates) {
            val customEntity = if (providerKey.startsWith("custom_")) {
                providerKey.removePrefix("custom_").toLongOrNull()?.let { customMap[it] }
            } else null

            val rawUtilityModel = EmochiRepository.resolveUtilityModel(providerKey, settings, customEntity)
            val utilityModel = if (customEntity != null) rawUtilityModel.trim() else EmochiRepository.sanitizeModelName(rawUtilityModel)
            val mainModelFallback = resolveMainModelForUtilityFallback(providerKey, settings, customEntity)

            val startMs = System.currentTimeMillis()
            try {
                val (request, format) = buildUtilityHttpRequest(
                    providerKey = providerKey,
                    model = utilityModel,
                    settings = settings,
                    customEntity = customEntity,
                    buildConfigGeminiKey = buildConfigGeminiKey,
                    systemPrompt = systemPrompt,
                    userMessage = userMessage,
                    maxTokens = maxTokens
                ) ?: continue

                var needsMainModelRetry = false
                utilityClient.newCall(request).awaitResponse().use { resp ->
                    val rawBody = resp.body?.string().orEmpty()
                    val latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                    if (!resp.isSuccessful) {
                        if (isUtilityModelMismatchError(resp.code, rawBody)) {
                            // Utility-only model mismatch MUST NOT poison main chat ProviderHealthTracker cooldown!
                            val utilSource = com.example.util.AppFeatureFlags.getAiUtilityModelSource(providerKey)
                            if (utilSource != "manual") {
                                com.example.util.AppFeatureFlags.clearAiUtilityModel(providerKey)
                            }
                            if (mainModelFallback.isNotBlank() && !mainModelFallback.equals(utilityModel, ignoreCase = true)) {
                                needsMainModelRetry = true
                            } else {
                                throw IllegalStateException("Utility model mismatch HTTP ${resp.code} ($providerKey/$utilityModel): ${rawBody.take(160)}")
                            }
                        } else {
                            val retryAfterSec = resp.header("Retry-After")?.trim()?.toLongOrNull()
                            val failureType = ProviderHealthTracker.classifyFailure(
                                httpCode = resp.code,
                                errorMessage = rawBody.take(160)
                            )
                            ProviderHealthTracker.recordFailure(
                                providerKey = providerKey,
                                failureType = failureType,
                                errorMessage = "HTTP ${resp.code}: ${rawBody.take(160)}",
                                retryAfterSeconds = retryAfterSec
                            )
                            throw IllegalStateException("Utility HTTP ${resp.code} ($providerKey): ${rawBody.take(160)}")
                        }
                    } else {
                        val parsed = parseUtilityHttpResponse(rawBody, format, providerKey)
                        if (parsed.text.isNotBlank()) {
                            ProviderHealthTracker.recordSuccess(providerKey, latencyMs)
                            return@withContext parsed
                        }
                    }
                }

                if (needsMainModelRetry) {
                    val retryStartMs = System.currentTimeMillis()
                    val (retryReq, retryFormat) = buildUtilityHttpRequest(
                        providerKey = providerKey,
                        model = mainModelFallback,
                        settings = settings,
                        customEntity = customEntity,
                        buildConfigGeminiKey = buildConfigGeminiKey,
                        systemPrompt = systemPrompt,
                        userMessage = userMessage,
                        maxTokens = maxTokens
                    ) ?: continue
                    utilityClient.newCall(retryReq).awaitResponse().use { retryResp ->
                        val retryBody = retryResp.body?.string().orEmpty()
                        val retryLatencyMs = (System.currentTimeMillis() - retryStartMs).coerceAtLeast(1L)
                        if (!retryResp.isSuccessful) {
                            if (!isUtilityModelMismatchError(retryResp.code, retryBody)) {
                                val retryAfterSec = retryResp.header("Retry-After")?.trim()?.toLongOrNull()
                                val failureType = ProviderHealthTracker.classifyFailure(
                                    httpCode = retryResp.code,
                                    errorMessage = retryBody.take(160)
                                )
                                ProviderHealthTracker.recordFailure(
                                    providerKey = providerKey,
                                    failureType = failureType,
                                    errorMessage = "HTTP ${retryResp.code}: ${retryBody.take(160)}",
                                    retryAfterSeconds = retryAfterSec
                                )
                            }
                            throw IllegalStateException("Utility HTTP ${retryResp.code} ($providerKey/$mainModelFallback): ${retryBody.take(160)}")
                        }
                        val parsed = parseUtilityHttpResponse(retryBody, retryFormat, providerKey)
                        if (parsed.text.isNotBlank()) {
                            ProviderHealthTracker.recordSuccess(providerKey, retryLatencyMs)
                            return@withContext parsed
                        }
                    }
                }
            } catch (tce: TimeoutCancellationException) {
                val timeoutErr = SocketTimeoutException("Utility çağrısı zaman aşımına uğradı ($providerKey)")
                lastError = timeoutErr
                ProviderHealthTracker.recordFailure(
                    providerKey = providerKey,
                    failureType = ProviderFailureType.SERVER_OR_TIMEOUT,
                    errorMessage = timeoutErr.message ?: "Utility zaman aşımı"
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                lastError = e
                val msg = e.message.orEmpty()
                if (!msg.startsWith("Utility HTTP ") && !msg.startsWith("Utility model mismatch HTTP ")) {
                    val failureType = ProviderHealthTracker.classifyFailure(errorMessage = msg)
                    ProviderHealthTracker.recordFailure(
                        providerKey = providerKey,
                        failureType = failureType,
                        errorMessage = msg.ifBlank { "Utility call error" }
                    )
                }
            }
        }
        throw lastError ?: IllegalStateException("Utility model çağrısı başarısız oldu.")
    }

    internal fun isUtilityModelMismatchError(httpCode: Int, rawBody: String): Boolean {
        if (httpCode !in setOf(400, 404, 422)) return false
        val lower = rawBody.lowercase(Locale.ROOT)
        return httpCode == 404 ||
            lower.contains("model_not_found") ||
            lower.contains("invalid_model") ||
            lower.contains("does not exist") ||
            lower.contains("unknown model") ||
            lower.contains("unsupported model") ||
            lower.contains("is not found for api version") ||
            (lower.contains("model") && lower.contains("not found"))
    }

    private fun resolveMainModelForUtilityFallback(
        providerKey: String,
        settings: UserSettingsEntity,
        customEntity: CustomProviderEntity?
    ): String {
        if (customEntity != null) return customEntity.modelName.trim()
        return when (providerKey.lowercase(Locale.ROOT)) {
            "gemini" -> settings.geminiModel.ifBlank { "gemini-2.0-flash" }
            "openai" -> settings.openaiModel.ifBlank { "gpt-4o-mini" }
            "claude" -> settings.claudeModel.ifBlank { "claude-3-5-sonnet-20241022" }
            "groq" -> settings.groqModel.ifBlank { "llama-3.3-70b-versatile" }
            "openrouter" -> settings.openRouterModel.ifBlank { "deepseek/deepseek-chat" }
            "nvidia" -> settings.nvidiaModel.ifBlank { "meta/llama-3.3-70b-instruct" }
            "mistral" -> settings.mistralModel.ifBlank { "mistral-small-latest" }
            "pollinations" -> settings.pollinationsModel.ifBlank { "openai" }
            "ovh" -> settings.ovhModel.ifBlank { "Meta-Llama-3_3-70B-Instruct" }
            "llm7" -> "default"
            else -> ""
        }.trim()
    }

    private fun buildUtilityHttpRequest(
        providerKey: String,
        model: String,
        settings: UserSettingsEntity,
        customEntity: CustomProviderEntity?,
        buildConfigGeminiKey: String,
        systemPrompt: String,
        userMessage: String,
        maxTokens: Int
    ): Pair<Request, String>? {
        val jsonMedia = "application/json; charset=utf-8".toMediaType()
        val format: String
        val url: String
        val apiKey: String

        when {
            providerKey == "gemini" -> {
                apiKey = settings.customApiKey.ifBlank { buildConfigGeminiKey }.trim()
                if (apiKey.isBlank() || apiKey == "MY_GEMINI_API_KEY") return null
                format = "gemini"
                url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
            }
            providerKey == "claude" -> {
                apiKey = settings.claudeApiKey.trim()
                if (apiKey.isBlank()) return null
                format = "anthropic"
                url = "https://api.anthropic.com/v1/messages"
            }
            providerKey == "groq" -> {
                apiKey = settings.groqApiKey.trim()
                if (apiKey.isBlank()) return null
                format = "openai"
                url = "https://api.groq.com/openai/v1/chat/completions"
            }
            providerKey == "openai" -> {
                apiKey = settings.openaiApiKey.trim()
                if (apiKey.isBlank()) return null
                format = "openai"
                url = "https://api.openai.com/v1/chat/completions"
            }
            providerKey == "openrouter" -> {
                apiKey = settings.openRouterApiKey.trim()
                if (apiKey.isBlank()) return null
                format = "openai"
                url = "https://openrouter.ai/api/v1/chat/completions"
            }
            providerKey == "nvidia" -> {
                apiKey = settings.nvidiaApiKey.trim()
                if (apiKey.isBlank()) return null
                format = "openai"
                url = "https://integrate.api.nvidia.com/v1/chat/completions"
            }
            providerKey == "mistral" -> {
                apiKey = settings.mistralApiKey.trim()
                if (apiKey.isBlank()) return null
                format = "openai"
                url = "https://api.mistral.ai/v1/chat/completions"
            }
            providerKey == "llm7" -> {
                apiKey = ""
                format = "openai"
                url = "https://api.llm7.io/v1/chat/completions"
            }
            providerKey == "pollinations" -> {
                apiKey = ""
                format = "openai"
                url = "https://text.pollinations.ai/openai/chat/completions"
            }
            providerKey == "ovh" -> {
                apiKey = ""
                format = "openai"
                url = "https://oai.endpoints.kepler.ai.cloud.ovh.net/v1/chat/completions"
            }
            customEntity != null -> {
                val cleanBase = customEntity.baseUrl.trim().trimEnd('/')
                apiKey = decryptCustomApiKey(customEntity.apiKeyEncrypted)
                val fmt = customEntity.apiFormat.lowercase(Locale.ROOT).trim()
                if (fmt == "anthropic" || cleanBase.contains("anthropic.com")) {
                    format = "anthropic"
                    url = resolveAnthropicMessagesUrl(cleanBase)
                } else if (fmt == "gemini" || cleanBase.contains("generativelanguage.googleapis.com")) {
                    format = "gemini"
                    url = resolveGeminiEndpointUrl(cleanBase, model, stream = false)
                } else {
                    format = "openai"
                    url = resolveOpenAiChatCompletionsUrl(cleanBase)
                }
            }
            else -> return null
        }

        val reqBuilder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header(
                com.example.EmochiApplication.HEADER_CALL_TYPE,
                com.example.EmochiApplication.CALL_TYPE_UTILITY
            )

        if (url.contains("openrouter.ai", ignoreCase = true)) {
            reqBuilder.header("HTTP-Referer", com.example.EmochiApplication.OPENROUTER_REFERER)
            reqBuilder.header("X-Title", com.example.EmochiApplication.OPENROUTER_TITLE)
        }

        val payload = when (format) {
            "gemini" -> {
                if (apiKey.isNotBlank()) reqBuilder.header("x-goog-api-key", apiKey)
                JSONObject().apply {
                if (systemPrompt.isNotBlank()) {
                    put(
                        "system_instruction",
                        JSONObject().put(
                            "parts",
                            JSONArray().put(JSONObject().put("text", systemPrompt))
                        )
                    )
                }
                put(
                    "contents",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", userMessage)))
                    )
                )
                put(
                    "generationConfig",
                    JSONObject()
                        .put("temperature", com.example.EmochiApplication.UTILITY_TEMPERATURE)
                        .put("topP", com.example.EmochiApplication.UTILITY_TOP_P)
                        .put("maxOutputTokens", maxTokens)
                )
            }
            }
            "anthropic" -> {
                reqBuilder.header("anthropic-version", "2023-06-01")
                if (apiKey.isNotBlank()) reqBuilder.header("x-api-key", apiKey)
                JSONObject().apply {
                    put("model", model)
                    if (systemPrompt.isNotBlank()) put("system", systemPrompt)
                    put("max_tokens", maxTokens)
                    put("temperature", com.example.EmochiApplication.UTILITY_TEMPERATURE)
                    put(
                        "messages",
                        JSONArray().put(
                            JSONObject()
                                .put("role", "user")
                                .put("content", userMessage)
                        )
                    )
                }
            }
            else -> {
                if (apiKey.isNotBlank()) reqBuilder.header("Authorization", "Bearer $apiKey")
                val isReasoning = isOpenAiReasoningModel(model)
                JSONObject().apply {
                    put("model", model)
                    if (isReasoning) {
                        put("max_completion_tokens", maxTokens)
                    } else {
                        put("temperature", com.example.EmochiApplication.UTILITY_TEMPERATURE)
                        put("top_p", com.example.EmochiApplication.UTILITY_TOP_P)
                        put("max_tokens", maxTokens)
                    }
                    val msgsArr = JSONArray()
                    if (systemPrompt.isNotBlank()) {
                        msgsArr.put(JSONObject().put("role", "system").put("content", systemPrompt))
                    }
                    msgsArr.put(JSONObject().put("role", "user").put("content", userMessage))
                    put("messages", msgsArr)
                }
            }
        }

        return Pair(reqBuilder.post(payload.toString().toRequestBody(jsonMedia)).build(), format)
    }

    private fun parseUtilityHttpResponse(
        rawBody: String,
        format: String,
        providerKey: String
    ): ModelResponseResult {
        val root = JSONObject(rawBody)
        return when (format) {
            "gemini" -> {
                val text = root.optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?.let { parts ->
                        buildString {
                            for (i in 0 until parts.length()) {
                                val t = parts.optJSONObject(i)?.optString("text").orEmpty()
                                if (t.isNotBlank()) append(t)
                            }
                        }
                    }
                    .orEmpty()
                    .trim()
                val usage = root.optJSONObject("usageMetadata")
                ModelResponseResult(
                    text = text,
                    promptTokens = usage?.optLong("promptTokenCount", 0L) ?: 0L,
                    candidateTokens = usage?.optLong("candidatesTokenCount", 0L) ?: 0L,
                    usedProvider = providerKey
                )
            }
            "anthropic" -> {
                val arr = root.optJSONArray("content")
                val text = buildString {
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            if (obj.optString("type") == "text") {
                                append(obj.optString("text"))
                            }
                        }
                    }
                }.trim()
                val usage = root.optJSONObject("usage")
                ModelResponseResult(
                    text = text,
                    promptTokens = usage?.optLong("input_tokens", 0L) ?: 0L,
                    candidateTokens = usage?.optLong("output_tokens", 0L) ?: 0L,
                    usedProvider = providerKey
                )
            }
            else -> {
                val text = root.optJSONArray("choices")
                    ?.optJSONObject(0)
                    ?.optJSONObject("message")
                    ?.optString("content", "")
                    .orEmpty()
                    .trim()
                val usage = root.optJSONObject("usage")
                ModelResponseResult(
                    text = text,
                    promptTokens = usage?.optLong("prompt_tokens", 0L) ?: 0L,
                    candidateTokens = usage?.optLong("completion_tokens", 0L) ?: 0L,
                    usedProvider = providerKey
                )
            }
        }
    }

    suspend fun testEndpointConnection(
        url: String,
        apiKey: String = "",
        modelName: String = "gpt-4o-mini",
        apiFormat: String = "openai",
        testTools: Boolean = false
    ): EmochiRepository.ProviderTestResult = withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()
        try {
            val cleanUrl = url.trim().trimEnd('/')
            val format = apiFormat.lowercase(Locale.ROOT).trim()

            // 1. Google Gemini native REST test
            if (format == "gemini" || cleanUrl.contains("generativelanguage.googleapis.com")) {
                val safeModel = EmochiRepository.sanitizeModelName(modelName.ifBlank { "gemini-2.0-flash" })
                val geminiUrl = resolveGeminiEndpointUrl(cleanUrl, safeModel, stream = false)
                val payload = JSONObject().apply {
                    put(
                        "contents",
                        JSONArray().apply {
                            put(JSONObject().apply {
                                put("role", "user")
                                put(
                                    "parts",
                                    JSONArray().apply {
                                        put(JSONObject().apply {
                                            put("text", "Bağlantı testi için tek kelimeyle 'aktif' yaz.")
                                        })
                                    }
                                )
                            })
                        }
                    )
                    put(
                        "generationConfig",
                        JSONObject().apply { put("maxOutputTokens", 16) }
                    )
                }
                val reqBuilder = Request.Builder()
                    .url(geminiUrl)
                    .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .header("Content-Type", "application/json")
                if (apiKey.isNotBlank()) {
                    reqBuilder.header("x-goog-api-key", apiKey.trim())
                }
                val req = reqBuilder.build()

                RetrofitClient.okHttpClient.newCall(req).awaitResponse().use { resp ->
                    val bodyStr = resp.body?.string().orEmpty()
                    val latency = System.currentTimeMillis() - startMs
                    return@withContext if (resp.isSuccessful) {
                        ProviderHealthTracker.recordSuccess("gemini", latency)
                        EmochiRepository.ProviderTestResult(
                            isSuccess = true,
                            supportsFunctionCalling = true,
                            errorMessage = "",
                            rawResponse = bodyStr.take(300),
                            latencyMs = latency
                        )
                    } else {
                        EmochiRepository.ProviderTestResult(
                            isSuccess = false,
                            supportsFunctionCalling = false,
                            errorMessage = SecureApiKeyVault.redactSecrets(
                                com.example.util.ApiErrorFormatter.formatHttpError(resp.code, bodyStr)
                            ),
                            rawResponse = SecureApiKeyVault.redactSecrets(bodyStr).take(300),
                            latencyMs = latency
                        )
                    }
                }
            }

            // 2. Anthropic Messages API test
            if (format == "anthropic" || cleanUrl.contains("anthropic.com")) {
                val endpoint = resolveAnthropicMessagesUrl(cleanUrl)
                val payload = JSONObject().apply {
                    put("model", modelName.ifBlank { "claude-3-5-sonnet-20241022" })
                    put("max_tokens", 24)
                    put(
                        "messages",
                        JSONArray().apply {
                            put(JSONObject().apply {
                                put("role", "user")
                                put("content", "Bağlantı testi için tek kelimeyle 'aktif' yaz.")
                            })
                        }
                    )
                }
                val reqBuilder = Request.Builder()
                    .url(endpoint)
                    .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .header("Content-Type", "application/json")
                    .header("anthropic-version", "2023-06-01")
                if (apiKey.isNotBlank()) {
                    reqBuilder.header("x-api-key", apiKey.trim())
                }
                RetrofitClient.okHttpClient.newCall(reqBuilder.build()).awaitResponse().use { resp ->
                    val bodyStr = resp.body?.string().orEmpty()
                    val latency = System.currentTimeMillis() - startMs
                    return@withContext if (resp.isSuccessful) {
                        if (cleanUrl.contains("anthropic.com")) {
                            ProviderHealthTracker.recordSuccess("claude", latency)
                        }
                        EmochiRepository.ProviderTestResult(
                            isSuccess = true,
                            supportsFunctionCalling = true,
                            errorMessage = "",
                            rawResponse = bodyStr.take(300),
                            latencyMs = latency
                        )
                    } else {
                        EmochiRepository.ProviderTestResult(
                            isSuccess = false,
                            supportsFunctionCalling = false,
                            errorMessage = SecureApiKeyVault.redactSecrets(
                                com.example.util.ApiErrorFormatter.formatHttpError(resp.code, bodyStr)
                            ),
                            rawResponse = SecureApiKeyVault.redactSecrets(bodyStr).take(300),
                            latencyMs = latency
                        )
                    }
                }
            }

            // 3. OpenAI-compatible Chat Completions test (OpenAI, Groq, OpenRouter, DeepSeek, OVH, Pollinations, LLM7, Ollama, etc.)
            val endpoint = resolveOpenAiChatCompletionsUrl(cleanUrl)

            val safeModel = modelName.ifBlank { "openai" }
            val isReasoning = isOpenAiReasoningModel(safeModel)
            val payload = JSONObject().apply {
                put("model", safeModel)
                put(
                    "messages",
                    JSONArray().apply {
                        put(JSONObject().apply {
                            put("role", "user")
                            put("content", "Merhaba, bağlantı testi için tek kelimeyle 'aktif' yaz.")
                        })
                    }
                )
                if (isReasoning) {
                    put("max_completion_tokens", 24)
                } else {
                    put("max_tokens", 24)
                }
                if (testTools) {
                    put("tools", MemoryToolRegistry.toOpenAiToolsJsonArray())
                }
            }

            val reqBuilder = Request.Builder()
                .url(endpoint)
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .header("Content-Type", "application/json")

            if (endpoint.contains("openrouter.ai", ignoreCase = true)) {
                reqBuilder.header("HTTP-Referer", com.example.EmochiApplication.OPENROUTER_REFERER)
                reqBuilder.header("X-Title", com.example.EmochiApplication.OPENROUTER_TITLE)
            }

            if (apiKey.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${apiKey.trim()}")
            }

            RetrofitClient.okHttpClient.newCall(reqBuilder.build()).awaitResponse().use { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                val latency = System.currentTimeMillis() - startMs
                if (!resp.isSuccessful) {
                    if (testTools && (resp.code == 400 || resp.code == 422)) {
                        val basicRes = testEndpointConnection(
                            url = url,
                            apiKey = apiKey,
                            modelName = modelName,
                            apiFormat = apiFormat,
                            testTools = false
                        )
                        return@withContext basicRes.copy(supportsFunctionCalling = false)
                    }
                    return@withContext EmochiRepository.ProviderTestResult(
                        isSuccess = false,
                        supportsFunctionCalling = false,
                        errorMessage = SecureApiKeyVault.redactSecrets(
                            com.example.util.ApiErrorFormatter.formatHttpError(resp.code, bodyStr)
                        ),
                        rawResponse = SecureApiKeyVault.redactSecrets(bodyStr).take(300),
                        latencyMs = latency
                    )
                }
                inferKnownProviderKey(endpoint)?.let { knownKey ->
                    ProviderHealthTracker.recordSuccess(knownKey, latency)
                }
                return@withContext EmochiRepository.ProviderTestResult(
                    isSuccess = true,
                    supportsFunctionCalling = testTools,
                    errorMessage = "",
                    rawResponse = SecureApiKeyVault.redactSecrets(bodyStr).take(300),
                    latencyMs = latency
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            EmochiRepository.ProviderTestResult(
                isSuccess = false,
                supportsFunctionCalling = false,
                errorMessage = SecureApiKeyVault.redactSecrets(
                    com.example.util.ApiErrorFormatter.formatException(e)
                ),
                latencyMs = System.currentTimeMillis() - startMs
            )
        }
    }

    private fun decryptCustomApiKey(encrypted: String): String {
        val raw = encrypted.trim()
        if (raw.isBlank()) return ""
        return try {
            com.example.util.SecureApiKeyVault.decryptFlexible(raw).trim()
        } catch (_: Exception) {
            ""
        }
    }

    internal fun resolveOpenAiChatCompletionsUrl(baseUrl: String): String {
        val cleanUrl = baseUrl.trim().substringBefore('?').trimEnd('/')
        return when {
            cleanUrl.endsWith("/chat/completions") -> cleanUrl
            cleanUrl.contains("pollinations.ai", ignoreCase = true) -> {
                if (cleanUrl.endsWith("/openai", ignoreCase = true)) {
                    "$cleanUrl/chat/completions"
                } else {
                    "$cleanUrl/openai/chat/completions"
                }
            }
            cleanUrl.endsWith("/v1") ||
                cleanUrl.endsWith("/v2") ||
                cleanUrl.endsWith("/v3") ||
                cleanUrl.endsWith("/v4") ||
                cleanUrl.endsWith("/openai") ||
                cleanUrl.contains("models.inference.ai.azure.com") ||
                cleanUrl.contains("api.perplexity.ai") -> "$cleanUrl/chat/completions"
            else -> "$cleanUrl/v1/chat/completions"
        }
    }

    internal fun resolveAnthropicMessagesUrl(baseUrl: String): String {
        val cleanBase = baseUrl.trim().substringBefore('?').trimEnd('/')
        if (cleanBase.isBlank()) return "https://api.anthropic.com/v1/messages"
        return when {
            cleanBase.endsWith("/messages", ignoreCase = true) -> cleanBase
            cleanBase.endsWith("/v1", ignoreCase = true) -> "$cleanBase/messages"
            else -> "$cleanBase/v1/messages"
        }
    }

    internal fun resolveGeminiEndpointUrl(baseUrl: String, model: String, stream: Boolean): String {
        val cleanBase = baseUrl.trim().substringBefore('?').trimEnd('/')
        val suffix = if (stream) ":streamGenerateContent?alt=sse" else ":generateContent"
        val cleanModel = model.trim().removePrefix("models/")
        if (cleanBase.isBlank() || cleanBase.contains("generativelanguage.googleapis.com", ignoreCase = true)) {
            return "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel$suffix"
        }
        return when {
            cleanBase.contains(":generateContent") || cleanBase.contains(":streamGenerateContent") -> cleanBase
            cleanBase.endsWith("/models", ignoreCase = true) -> "$cleanBase/$cleanModel$suffix"
            cleanBase.endsWith("/v1beta", ignoreCase = true) || cleanBase.endsWith("/v1", ignoreCase = true) -> "$cleanBase/models/$cleanModel$suffix"
            else -> "$cleanBase/v1beta/models/$cleanModel$suffix"
        }
    }

    internal fun isOpenAiReasoningModel(model: String): Boolean {
        val bare = model.trim().lowercase(Locale.ROOT).substringAfterLast('/')
        return bare == "o1" ||
            bare.startsWith("o1-") ||
            bare == "o3" ||
            bare.startsWith("o3-") ||
            bare == "o4" ||
            bare.startsWith("o4-") ||
            bare == "gpt-5" ||
            bare.startsWith("gpt-5-")
    }

    internal fun buildAnthropicAlternatingMessages(messages: List<MessageEntity>): JSONArray {
        val merged = mutableListOf<Pair<String, StringBuilder>>()
        for (msg in messages) {
            val text = msg.text.trim()
            if (text.isEmpty()) continue
            val role = if (msg.role == "user") "user" else "assistant"
            if (merged.isEmpty() && role == "assistant") {
                // Anthropic Messages API requires the conversation array to begin with a "user" turn
                merged.add("user" to StringBuilder("..."))
            }
            val last = merged.lastOrNull()
            if (last != null && last.first == role) {
                last.second.append("\n\n").append(text)
            } else {
                merged.add(role to StringBuilder(text))
            }
        }
        if (merged.isEmpty()) {
            merged.add("user" to StringBuilder("..."))
        }
        val arr = JSONArray()
        for ((role, sb) in merged) {
            arr.put(JSONObject().put("role", role).put("content", sb.toString()))
        }
        return arr
    }

    internal fun inferKnownProviderKey(url: String): String? {
        val lower = url.trim().lowercase(Locale.ROOT)
        return when {
            lower.contains("generativelanguage.googleapis.com") -> "gemini"
            lower.contains("api.anthropic.com") -> "claude"
            lower.contains("api.groq.com") -> "groq"
            lower.contains("api.openai.com") -> "openai"
            lower.contains("openrouter.ai") -> "openrouter"
            lower.contains("integrate.api.nvidia.com") -> "nvidia"
            lower.contains("api.mistral.ai") -> "mistral"
            lower.contains("pollinations.ai") -> "pollinations"
            lower.contains("llm7.io") -> "llm7"
            lower.contains("ovh.net") -> "ovh"
            else -> null
        }
    }

    suspend fun fetchModelsFromOpenAiCompatibleEndpoint(
        baseUrl: String,
        apiKey: String
    ): List<String> = withContext(Dispatchers.IO) {
        try {
            val cleanBase = com.example.util.CustomApiUrlNormalizer.normalizeBaseUrl(baseUrl)
            if (cleanBase.isBlank()) return@withContext emptyList<String>()
            val modelsUrl = when {
                cleanBase.endsWith("/models") -> cleanBase
                cleanBase.endsWith("/v1") || cleanBase.endsWith("/v4") || cleanBase.endsWith("/openai") || cleanBase.endsWith("/v1beta") -> "$cleanBase/models"
                else -> "$cleanBase/v1/models"
            }
            val reqBuilder = Request.Builder().url(modelsUrl).get()
            if (modelsUrl.contains("openrouter.ai", ignoreCase = true)) {
                reqBuilder.header("HTTP-Referer", com.example.EmochiApplication.OPENROUTER_REFERER)
                reqBuilder.header("X-Title", com.example.EmochiApplication.OPENROUTER_TITLE)
            }
            if (apiKey.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${apiKey.trim()}")
            }
            RetrofitClient.okHttpClient.newCall(reqBuilder.build()).awaitResponse().use { resp ->
                if (!resp.isSuccessful) return@withContext emptyList<String>()
                val body = resp.body?.string().orEmpty().trim()
                parseActiveChatModelsFromJson(body)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList<String>()
        }
    }

    /**
     * Fetches the live model list for ANY built-in or custom provider, falling back to curated
     * text/chat models when a provider does not expose a `/models` endpoint (e.g. Anthropic).
     */
    suspend fun fetchModelsForProvider(
        providerKey: String,
        settings: UserSettingsEntity,
        customEntity: CustomProviderEntity?,
        buildConfigGeminiKey: String
    ): List<String> = withContext(Dispatchers.IO) {
        val key = providerKey.lowercase(Locale.ROOT).trim()
        val live: List<String> = when {
            key == "gemini" -> fetchGeminiModels(settings.customApiKey.ifBlank { buildConfigGeminiKey })
            key == "groq" -> fetchModelsFromOpenAiCompatibleEndpoint("https://api.groq.com/openai/v1", settings.groqApiKey)
            key == "openai" -> fetchModelsFromOpenAiCompatibleEndpoint("https://api.openai.com/v1", settings.openaiApiKey)
            key == "openrouter" -> fetchModelsFromOpenAiCompatibleEndpoint("https://openrouter.ai/api/v1", settings.openRouterApiKey)
            key == "nvidia" -> fetchModelsFromOpenAiCompatibleEndpoint("https://integrate.api.nvidia.com/v1", settings.nvidiaApiKey)
            key == "mistral" -> fetchModelsFromOpenAiCompatibleEndpoint("https://api.mistral.ai/v1", settings.mistralApiKey)
            key == "pollinations" -> fetchModelsFromOpenAiCompatibleEndpoint("https://text.pollinations.ai/openai", "")
            key == "ovh" -> fetchModelsFromOpenAiCompatibleEndpoint("https://oai.endpoints.kepler.ai.cloud.ovh.net/v1", "")
            key == "llm7" -> fetchModelsFromOpenAiCompatibleEndpoint("https://api.llm7.io/v1", "")
            customEntity != null -> {
                val decrypted = decryptCustomApiKey(customEntity.apiKeyEncrypted)
                if (customEntity.apiFormat.equals("gemini", ignoreCase = true) ||
                    customEntity.baseUrl.contains("generativelanguage.googleapis.com", ignoreCase = true)
                ) {
                    fetchGeminiModels(decrypted)
                } else {
                    fetchModelsFromOpenAiCompatibleEndpoint(customEntity.baseUrl, decrypted)
                }
            }
            else -> emptyList()
        }

        val cleaned = filterTextChatCandidates(live)
        if (cleaned.isNotEmpty()) return@withContext cleaned

        // Curated catalog fallback so AI still chooses the optimal small model even if /models is restricted
        curatedCatalogForProvider(key, settings, customEntity)
    }

    private suspend fun fetchGeminiModels(apiKey: String): List<String> {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank() || cleanKey == "MY_GEMINI_API_KEY") return emptyList()
        return try {
            val req = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models?pageSize=100")
                .header("x-goog-api-key", cleanKey)
                .get()
                .build()
            RetrofitClient.okHttpClient.newCall(req).awaitResponse().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val body = resp.body?.string().orEmpty()
                val arr = JSONObject(body).optJSONArray("models") ?: return emptyList()
                val list = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val methods = obj.optJSONArray("supportedGenerationMethods")
                    var supportsGenerate = false
                    if (methods != null) {
                        for (m in 0 until methods.length()) {
                            if (methods.optString(m).equals("generateContent", ignoreCase = true)) {
                                supportsGenerate = true
                                break
                            }
                        }
                    }
                    if (!supportsGenerate) continue
                    val name = obj.optString("name", "").removePrefix("models/").trim()
                    if (name.isNotBlank()) list.add(name)
                }
                list.sorted()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun filterTextChatCandidates(raw: List<String>): List<String> {
        val excluded = listOf(
            "embed", "embedding", "whisper", "tts", "audio", "transcribe", "moderation",
            "dall-e", "imagen", "flux", "sdxl", "stable-diffusion", "rerank", "bge-",
            "clip", "vision-only", "guard", "shield", "aqa", "gecko", "bison"
        )
        return raw.filter { id ->
            val lower = id.lowercase(Locale.ROOT)
            excluded.none { bad -> lower.contains(bad) }
        }.distinct()
    }

    private fun curatedCatalogForProvider(
        providerKey: String,
        settings: UserSettingsEntity,
        customEntity: CustomProviderEntity?
    ): List<String> = when (providerKey) {
        "gemini" -> listOf("gemini-2.5-flash-lite", "gemini-2.0-flash-lite", "gemini-2.0-flash", "gemini-2.5-flash")
        "groq" -> listOf("llama-3.1-8b-instant", "gemma2-9b-it", "llama-3.3-70b-versatile", "openai/gpt-oss-20b", "openai/gpt-oss-120b")
        "openai" -> listOf("gpt-4.1-nano", "gpt-4o-mini", "gpt-4.1-mini", "gpt-4o")
        "claude" -> listOf("claude-3-5-haiku-latest", "claude-3-5-haiku-20241022", "claude-3-haiku-20240307", "claude-3-5-sonnet-20241022")
        "openrouter" -> listOf(
            "google/gemini-2.0-flash-lite-001",
            "openai/gpt-4o-mini",
            "meta-llama/llama-3.1-8b-instruct:free",
            "mistralai/mistral-small-3.1-24b-instruct:free",
            "deepseek/deepseek-chat"
        )
        "nvidia" -> listOf("meta/llama-3.1-8b-instruct", "google/gemma-2-9b-it", "mistralai/mistral-7b-instruct-v0.3", "meta/llama-3.3-70b-instruct")
        "mistral" -> listOf("ministral-8b-latest", "mistral-small-latest", "open-mistral-nemo", "mistral-large-latest")
        "pollinations" -> listOf("openai-fast", "mistral", "openai", "llama")
        "ovh" -> listOf("Llama-3.2-3B-Instruct", "Meta-Llama-3_1-8B-Instruct", "Mistral-7B-Instruct-v0.3", "Meta-Llama-3_3-70B-Instruct")
        "llm7" -> listOf("gpt-4o-mini", "default", "mistral-small")
        else -> if (providerKey.startsWith("custom_") || customEntity != null) {
            listOfNotNull(
                customEntity?.utilityModel?.takeIf { it.isNotBlank() },
                customEntity?.modelName?.takeIf { it.isNotBlank() }
            ).distinct()
        } else {
            listOfNotNull(settings.selectedModel.takeIf { it.isNotBlank() }).distinct()
        }
    }

    /**
     * Asks the AI itself to choose the best fast, low-cost, JSON-capable small utility/support model
     * for ANY built-in or custom provider, and persists the choice in [AppFeatureFlags] (plus Room for custom providers).
     */
    suspend fun selectUtilityModelWithAi(
        providerKey: String,
        settings: UserSettingsEntity,
        customEntity: CustomProviderEntity?,
        buildConfigGeminiKey: String,
        candidateModelsOverride: List<String>? = null,
        aiChooserOverride: (suspend (systemPrompt: String, userPrompt: String) -> String)? = null
    ): AiUtilityModelSelectionResult = withContext(Dispatchers.IO) {
        val key = providerKey.lowercase(Locale.ROOT).trim()
        val candidates = (candidateModelsOverride ?: fetchModelsForProvider(key, settings, customEntity, buildConfigGeminiKey))
            .filter { it.isNotBlank() }
            .distinct()

        if (candidates.isEmpty()) {
            val fallback = EmochiRepository.resolveUtilityModel(key, settings, customEntity)
            return@withContext AiUtilityModelSelectionResult(
                providerKey = key,
                selectedModel = fallback,
                source = "auto_fallback",
                availableCount = 0,
                reasoning = "Model listesi alınamadı, varsayılan destek modeli kullanıldı."
            )
        }

        // Prioritize small/fast candidates at the top of the prompt list (max 45 models to stay ultra-cheap)
        val promptPool = candidates
            .sortedByDescending { scoreSmallUtilityCandidate(it) }
            .take(45)

        val sysPrompt = """
Sen bir LLM model seçicisisin. Görevin, verilen sağlayıcı model listesi içinden arka plan yardımcı görevleri (hafıza çıkarma, duygu analizi, RAG seçimi, kısa JSON üretimi) için EN İYİ küçük, hızlı, düşük maliyetli ve JSON uyumlu destek modelini seçmek.
KURALLAR:
- Büyük/yavaş/pahalı/reasoning-only modelleri (örn. 70b+, pro, opus, r1, o1, o3, large) mümkünse seçme; varsa flash-lite, mini, nano, haiku, 3b, 7b, 8b, 9b, instant, small, fast gibi modelleri tercih et.
- YALNIZCA listedeki birebir model adını seç.
- SADECE geçerli tek satır JSON döndür: {"model":"<birebir_model_id>","reason":"<kısa Türkçe neden>"}
        """.trimIndent()

        val userPrompt = buildString {
            appendLine("Sağlayıcı: $key")
            appendLine("Mevcut Modeller:")
            promptPool.forEach { appendLine("- $it") }
        }

        var chosenModel: String? = null
        var chosenReason = ""
        var source = "auto_fallback"

        val aiRaw = try {
            if (aiChooserOverride != null) {
                aiChooserOverride(sysPrompt, userPrompt)
            } else {
                // Prefer calling the provider itself first using its main/default model, else fallback chain
                val directResult = callProviderDirectlyForModelPick(
                    providerKey = key,
                    settings = settings,
                    customEntity = customEntity,
                    buildConfigGeminiKey = buildConfigGeminiKey,
                    systemPrompt = sysPrompt,
                    userPrompt = userPrompt
                )
                directResult ?: executeUtilityRequest(
                    settings = settings,
                    systemPrompt = sysPrompt,
                    userMessage = userPrompt,
                    buildConfigGeminiKey = buildConfigGeminiKey,
                    maxTokens = 140,
                    timeoutMs = 12_000L
                ).text
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }

        if (!aiRaw.isNullOrBlank()) {
            val parsed = parseAiUtilityModelSelection(aiRaw, candidates)
            if (parsed != null) {
                chosenModel = parsed.first
                chosenReason = parsed.second
                source = "ai"
            }
        }

        val finalModel = chosenModel ?: promptPool.first()
        val finalReason = chosenReason.ifBlank {
            if (source == "ai") "AI tarafından hızlı ve düşük maliyetli destek modeli olarak seçildi."
            else "Hızlı küçük model profili otomatik seçildi."
        }

        AppFeatureFlags.setAiUtilityModel(key, finalModel, source)
        if (customEntity != null) {
            try {
                val smallJson = JSONArray(promptPool.take(10)).toString()
                customProviderDao.updateProvider(
                    customEntity.copy(
                        utilityModel = finalModel,
                        utilityModelSource = if (source == "ai") "ai_selected" else "auto_detected",
                        detectedSmallModels = smallJson
                    )
                )
            } catch (_: Exception) {}
        }

        AiUtilityModelSelectionResult(
            providerKey = key,
            selectedModel = finalModel,
            source = source,
            availableCount = candidates.size,
            reasoning = finalReason
        )
    }

    private suspend fun callProviderDirectlyForModelPick(
        providerKey: String,
        settings: UserSettingsEntity,
        customEntity: CustomProviderEntity?,
        buildConfigGeminiKey: String,
        systemPrompt: String,
        userPrompt: String
    ): String? {
        val mainModel = when (providerKey) {
            "gemini" -> EmochiRepository.sanitizeModelName(settings.geminiModel.ifBlank { "gemini-2.0-flash" })
            "groq" -> EmochiRepository.sanitizeModelName(settings.groqModel.ifBlank { "llama-3.1-8b-instant" })
            "openai" -> settings.openaiModel.ifBlank { "gpt-4o-mini" }
            "claude" -> settings.claudeModel.ifBlank { "claude-3-5-haiku-latest" }
            "openrouter" -> settings.openRouterModel.ifBlank { "deepseek/deepseek-chat" }
            "nvidia" -> settings.nvidiaModel.ifBlank { "meta/llama-3.1-8b-instruct" }
            "mistral" -> settings.mistralModel.ifBlank { "mistral-small-latest" }
            "pollinations" -> settings.pollinationsModel.ifBlank { "openai" }
            "ovh" -> settings.ovhModel.ifBlank { "Meta-Llama-3_3-70B-Instruct" }
            "llm7" -> "default"
            else -> customEntity?.modelName.orEmpty().ifBlank { return null }
        }
        val (req, format) = buildUtilityHttpRequest(
            providerKey = providerKey,
            model = mainModel,
            settings = settings,
            customEntity = customEntity,
            buildConfigGeminiKey = buildConfigGeminiKey,
            systemPrompt = systemPrompt,
            userMessage = userPrompt,
            maxTokens = 140
        ) ?: return null

        return try {
            val client = RetrofitClient.okHttpClient.newBuilder()
                .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
                .callTimeout(14, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            client.newCall(req).awaitResponse().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string().orEmpty()
                parseUtilityHttpResponse(body, format, providerKey).text.takeIf { it.isNotBlank() }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    private fun parseAiUtilityModelSelection(
        raw: String,
        candidates: List<String>
    ): Pair<String, String>? {
        val cleaned = raw
            .replace(Regex("```(?:json)?|```", RegexOption.IGNORE_CASE), "")
            .trim()
        val candidateByLower = candidates.associateBy { it.lowercase(Locale.ROOT) }

        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start >= 0 && end > start) {
            try {
                val obj = JSONObject(cleaned.substring(start, end + 1))
                val picked = obj.optString("model", "").trim()
                val reason = obj.optString("reason", "").trim()
                val exact = candidateByLower[picked.lowercase(Locale.ROOT)]
                    ?: candidates.firstOrNull { it.equals(picked.removePrefix("models/"), ignoreCase = true) }
                if (exact != null) return exact to reason
            } catch (_: Exception) {}
        }

        // Plain-text rescue if the model replied with a bare model ID
        val matched = candidates.firstOrNull { cand ->
            cleaned.contains(cand, ignoreCase = true)
        }
        return matched?.let { it to "" }
    }

    private fun scoreSmallUtilityCandidate(modelId: String): Int {
        val m = modelId.lowercase(Locale.ROOT)
        var score = 0
        if (m.contains("flash-lite")) score += 120
        if (m.contains("nano")) score += 110
        if (m.contains("mini")) score += 100
        if (m.contains("haiku")) score += 100
        if (m.contains("instant")) score += 95
        if (m.contains("fast")) score += 90
        if (m.contains("flash")) score += 85
        if (m.contains("small") || m.contains("ministral")) score += 85
        if (m.contains("8b") || m.contains("9b") || m.contains("7b") || m.contains("3b") || m.contains("4b")) score += 80
        if (m.contains(":free")) score += 25
        if (m.contains("70b") || m.contains("120b") || m.contains("405b")) score -= 60
        if (m.contains("opus") || m.contains("pro") || m.contains("large") || m.contains("ultra")) score -= 45
        if (m.contains("thinking") || m.contains("-r1") || m.contains("reasoner") || m.contains("o1") || m.contains("o3")) score -= 70
        return score
    }
}
