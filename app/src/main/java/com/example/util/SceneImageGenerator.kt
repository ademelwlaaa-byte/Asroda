package com.example.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import com.example.data.local.BotEntity
import com.example.data.local.MessageEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Generates atmospheric 16:9 scene illustrations for chat turns via keyless HTTPS Pollinations.ai
 * and caches them locally as compressed Micro-WebP files under `filesDir/scene_images/<botId>/<messageId>.webp`
 * with a strict 40 MB LRU disk cap.
 *
 * Strictly gated by [AppFeatureFlags.isSceneImageEnabled] (zero network requests when disabled).
 */
object SceneImageGenerator {

    private const val ROOT_DIR_NAME = "scene_images"
    const val DEFAULT_WIDTH = 768
    const val DEFAULT_HEIGHT = 432
    const val MAX_CACHE_BYTES: Long = 40L * 1024L * 1024L // 40 MB LRU cap
    const val WEBP_QUALITY = 82
    private const val MIN_MESSAGES_BETWEEN_AUTO_TRIGGERS = 4

    data class GenerationResult(
        val success: Boolean,
        val filePath: String = "",
        val promptUsed: String = "",
        val errorMessage: String = ""
    )

    private val defaultHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /**
     * Builds the deterministic, keyless HTTPS Pollinations.ai image URL.
     */
    fun buildPollinationsImageUrl(
        prompt: String,
        seed: Int,
        width: Int = DEFAULT_WIDTH,
        height: Int = DEFAULT_HEIGHT
    ): String {
        val cleaned = prompt
            .replace("\n", " ")
            .replace("\r", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(420)
            .ifBlank { "cinematic moody dark fantasy scene, atmospheric volumetric lighting, detailed digital painting" }
        val encoded = URLEncoder.encode(cleaned, "UTF-8").replace("+", "%20")
        val positiveSeed = abs(seed.toLong() % 999_999L).toInt().coerceAtLeast(1)
        return "https://image.pollinations.ai/prompt/$encoded?width=$width&height=$height&nologo=true&enhance=false&seed=$positiveSeed"
    }

    /**
     * Deterministic seed from botId + messageId + optional retryNonce so redraws produce fresh variations
     * while initial renders remain stable.
     */
    fun computeSeed(botId: String, messageId: String, retryNonce: Int = 0): Int {
        val raw = "$botId|$messageId|$retryNonce".hashCode()
        return abs(raw.toLong() % 999_999L).toInt().coerceAtLeast(1)
    }

    /**
     * Deterministic TR->EN visual prompt fallback when Utility AI is unavailable or times out.
     */
    fun buildDeterministicFallbackPrompt(
        bot: BotEntity,
        messageText: String,
        worldAtmosphere: String = bot.worldAtmosphere,
        sceneTime: String = bot.sceneTime
    ): String {
        val combined = listOf(
            bot.universeName,
            bot.aiName,
            bot.scenario.take(180),
            worldAtmosphere,
            sceneTime,
            messageText.take(360)
        ).joinToString(" ").lowercase(Locale.forLanguageTag("tr-TR")).replace("\u0307", "")

        val settingKeywords = mutableListOf<String>()
        val trEnMappings = listOf(
            listOf("orman", "ağaç", "koru", "forest") to "misty ancient forest",
            listOf("yağmur", "fırtına", "şimşek", "rain", "storm") to "rainy stormy night with wet reflections",
            listOf("şato", "kale", "konak", "malikane", "nevermore", "academy", "castle", "manor") to "gothic candlelit stone manor hall",
            listOf("kafe", "kahve", "restoran", "bar", "pub", "tavern") to "cozy dimly lit cafe interior with warm bokeh",
            listOf("deniz", "sahil", "okyanus", "plaj", "gemi", "sea", "beach") to "moonlit coastal shoreline and crashing waves",
            listOf("şehir", "sokak", "cadde", "neon", "cyber", "kule", "tower", "city") to "cinematic city skyline at twilight",
            listOf("oda", "yatak", "salon", "kütüphane", "ofis", "room", "library") to "atmospheric interior room with dramatic window light",
            listOf("kar", "kış", "buz", "snow", "winter") to "snowfall twilight landscape with cold blue mist",
            listOf("çöl", "kum", "güneş", "desert") to "golden sunlit dunes at sunset",
            listOf("uzay", "yıldız", "galaksi", "kozmik", "space", "star") to "cosmic starfield nebula vista"
        )
        for ((triggers, enPhrase) in trEnMappings) {
            if (triggers.any { combined.contains(it) }) {
                settingKeywords.add(enPhrase)
                if (settingKeywords.size >= 2) break
            }
        }
        if (settingKeywords.isEmpty()) {
            settingKeywords.add("cinematic atmospheric fantasy storytelling scene")
        }

        val timeLighting = when {
            combined.contains("gece") || combined.contains("midnight") || combined.contains("night") -> "moonlit night lighting, deep indigo shadows"
            combined.contains("sabah") || combined.contains("şafak") || combined.contains("morning") || combined.contains("dawn") -> "soft golden dawn light, gentle mist"
            combined.contains("akşam") || combined.contains("gün batımı") || combined.contains("sunset") || combined.contains("dusk") -> "amber sunset glow, long dramatic shadows"
            else -> "dramatic volumetric rim lighting, soft purple-gold glow"
        }

        val moodTone = when {
            combined.contains("gerilim") || combined.contains("korku") || combined.contains("tehlike") || combined.contains("tense") -> "tense mysterious noir atmosphere"
            combined.contains("romantik") || combined.contains("aşk") || combined.contains("öp") || combined.contains("sıcak") -> "intimate romantic warm cinematic tone"
            combined.contains("hüzün") || combined.contains("ağla") || combined.contains("yalnız") || combined.contains("sad") -> "melancholic poetic blue-violet mood"
            combined.contains("savaş") || combined.contains("dövüş") || combined.contains("saldır") || combined.contains("fight") -> "dynamic high-contrast action composition"
            else -> "rich immersive storytelling mood"
        }

        val styleDescriptor = if (bot.mode == "universe") {
            "wide-angle cinematic concept art, epic environment, painterly digital illustration"
        } else {
            "cinematic visual novel scene illustration, evocative environmental storytelling, ultra detailed digital art"
        }

        return listOf(
            settingKeywords.joinToString(", "),
            timeLighting,
            moodTone,
            styleDescriptor,
            "no text, no watermark, no speech bubbles, 16:9 composition"
        ).joinToString(", ")
    }

    /**
     * Generates an English visual prompt via Utility AI (maxTokens = 90, timeout = 3500ms)
     * with automatic deterministic TR->EN fallback.
     */
    suspend fun buildScenePrompt(
        bot: BotEntity,
        messageText: String,
        utilityPromptCaller: (suspend (systemPrompt: String, userMessage: String) -> String)? = null
    ): String {
        val fallback = buildDeterministicFallbackPrompt(bot, messageText)
        if (utilityPromptCaller == null) return fallback
        val systemPrompt =
            "You convert a roleplay scene excerpt into ONE concise English image-generation prompt (max 45 words). " +
                "Focus ONLY on setting, lighting, weather, mood, composition, and visual atmosphere. " +
                "Never include UI, text, watermarks, real celebrities, or explicit content. Output ONLY the prompt."
        val userPayload = buildString {
            append("World: ").append(bot.universeName.ifBlank { bot.aiName }).append('\n')
            if (bot.sceneTime.isNotBlank()) append("Time: ").append(bot.sceneTime).append('\n')
            if (bot.worldAtmosphere.isNotBlank()) append("Atmosphere: ").append(bot.worldAtmosphere.take(180)).append('\n')
            append("Scene excerpt:\n").append(messageText.take(500))
        }
        return try {
            val raw = utilityPromptCaller(systemPrompt, userPayload)
                .replace("\"", "")
                .replace("\n", " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (raw.length >= 16) {
                "$raw, cinematic atmospheric lighting, no text, no watermark"
            } else {
                fallback
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            fallback
        }
    }

    /**
     * Heuristic deciding whether an automatic scene illustration should trigger after a turn
     * (only when location/time/atmosphere shifted meaningfully and at least 4 messages elapsed
     * since the previous generated scene image).
     */
    fun shouldAutoTriggerSceneImage(
        messages: List<MessageEntity>,
        previousAtmosphere: String,
        currentAtmosphere: String,
        previousSceneTime: String,
        currentSceneTime: String,
        latestAssistantText: String
    ): Boolean {
        if (!AppFeatureFlags.isSceneImageEnabled) return false
        if (latestAssistantText.trim().length < 40) return false
        val lastImageIndex = messages.indexOfLast { it.sceneImagePath.isNotBlank() }
        if (lastImageIndex >= 0 && (messages.size - 1 - lastImageIndex) < MIN_MESSAGES_BETWEEN_AUTO_TRIGGERS) {
            return false
        }
        val atmosphereShifted = previousAtmosphere.isNotBlank() &&
            currentAtmosphere.isNotBlank() &&
            !previousAtmosphere.equals(currentAtmosphere, ignoreCase = true)
        val timeShifted = previousSceneTime.isNotBlank() &&
            currentSceneTime.isNotBlank() &&
            !previousSceneTime.equals(currentSceneTime, ignoreCase = true)
        val lower = latestAssistantText.lowercase(Locale.forLanguageTag("tr-TR")).replace("\u0307", "")
        val locationTransitionCues = listOf(
            "vardılar", "girdiler", "kapıdan içeri", "yeni bir mekan", "gökyüzü karardı",
            "fırtına koptu", "şafak söktü", "gece çöktü", "salona adım", "ormana doğru",
            "arrived at", "entered the", "night fell", "dawn broke", "storm erupted"
        )
        val hasSceneShiftCue = locationTransitionCues.any { lower.contains(it) }
        return atmosphereShifted || timeShifted || hasSceneShiftCue
    }

    /**
     * Full end-to-end scene illustration generation:
     * 1. Guards on [AppFeatureFlags.isSceneImageEnabled] (0 network calls when disabled).
     * 2. Builds English visual prompt (Utility AI + deterministic fallback).
     * 3. Downloads image bytes via OkHttp from Pollinations.ai (or injected [imageFetcher] for tests).
     * 4. Re-encodes as compressed Micro-WebP (max 768x432, quality=82) and enforces 40 MB LRU cache.
     */
    suspend fun generateAndCacheSceneImage(
        context: Context,
        bot: BotEntity,
        messageId: String,
        messageText: String,
        retryNonce: Int = 0,
        customPromptOverride: String? = null,
        utilityPromptCaller: (suspend (systemPrompt: String, userMessage: String) -> String)? = null,
        imageFetcher: (suspend (url: String) -> ByteArray?)? = null,
        maxCacheBytes: Long = MAX_CACHE_BYTES
    ): GenerationResult = withContext(Dispatchers.IO) {
        if (!AppFeatureFlags.isSceneImageEnabled) {
            return@withContext GenerationResult(
                success = false,
                errorMessage = "Sahne Görseli Üretimi deneysel özelliği kapalı."
            )
        }
        val prompt = customPromptOverride?.trim()?.takeIf { it.isNotBlank() }
            ?: buildScenePrompt(bot, messageText, utilityPromptCaller)
        val seed = computeSeed(bot.id, messageId, retryNonce)
        val url = buildPollinationsImageUrl(prompt, seed)

        val rawBytes = try {
            if (imageFetcher != null) {
                imageFetcher(url)
            } else {
                downloadBytes(url)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            return@withContext GenerationResult(
                success = false,
                promptUsed = prompt,
                errorMessage = "Sahne görseli indirilemedi: ${e.message ?: "ağ hatası"}"
            )
        }

        if (rawBytes == null || rawBytes.isEmpty()) {
            return@withContext GenerationResult(
                success = false,
                promptUsed = prompt,
                errorMessage = "Sahne görseli boş yanıt döndürdü."
            )
        }

        val targetFile = saveAsMicroWebp(
            context = context,
            botId = bot.id,
            messageId = messageId,
            rawBytes = rawBytes,
            maxCacheBytes = maxCacheBytes
        ) ?: return@withContext GenerationResult(
            success = false,
            promptUsed = prompt,
            errorMessage = "Sahne görseli dosyaya kaydedilemedi."
        )

        GenerationResult(
            success = true,
            filePath = targetFile.absolutePath,
            promptUsed = prompt
        )
    }

    private suspend fun downloadBytes(url: String): ByteArray? = kotlinx.coroutines.suspendCancellableCoroutine { cont ->
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Asroda-Android/1.0")
            .header("Accept", "image/*")
            .get()
            .build()
        val call = defaultHttpClient.newCall(request)
        cont.invokeOnCancellation {
            try { call.cancel() } catch (_: Throwable) {}
        }
        call.enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                if (cont.isActive) {
                    cont.resumeWith(Result.failure(e))
                }
            }

            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                response.use { resp ->
                    if (!resp.isSuccessful) {
                        if (cont.isActive) cont.resumeWith(Result.success(null))
                        return
                    }
                    val contentType = resp.header("Content-Type")?.lowercase(Locale.ROOT).orEmpty()
                    if (contentType.isNotBlank() && !contentType.startsWith("image/")) {
                        if (cont.isActive) cont.resumeWith(Result.success(null))
                        return
                    }
                    val bytes = try {
                        resp.body?.bytes()
                    } catch (_: Exception) {
                        null
                    }
                    if (cont.isActive) cont.resumeWith(Result.success(bytes))
                }
            }
        })
    }

    /**
     * Decodes/scales to max 768x432 and compresses to WebP (quality 82) under
     * `filesDir/scene_images/<botId>/<messageId>.webp`. Falls back to writing raw bytes if bitmap
     * decoding returns null in headless JVM environments while still enforcing LRU cache cap.
     */
    fun saveAsMicroWebp(
        context: Context,
        botId: String,
        messageId: String,
        rawBytes: ByteArray,
        maxCacheBytes: Long = MAX_CACHE_BYTES
    ): File? {
        return try {
            val rootDir = getRootDir(context)
            val safeBotDir = File(rootDir, sanitizePathSegment(botId))
            if (!safeBotDir.exists()) safeBotDir.mkdirs()
            val outFile = File(safeBotDir, "${sanitizePathSegment(messageId)}.webp")

            val encodedBytes = encodeBitmapToMicroWebp(rawBytes) ?: rawBytes
            FileOutputStream(outFile).use { fos ->
                fos.write(encodedBytes)
                fos.flush()
            }
            outFile.setLastModified(System.currentTimeMillis())
            enforceLruCacheLimit(rootDir, maxCacheBytes, protectedFile = outFile)
            outFile
        } catch (_: Exception) {
            null
        }
    }

    private fun encodeBitmapToMicroWebp(rawBytes: ByteArray): ByteArray? {
        val decoded = try {
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
        } catch (_: Throwable) {
            null
        } ?: return null

        return try {
            val scaled = if (decoded.width > DEFAULT_WIDTH || decoded.height > DEFAULT_HEIGHT) {
                val scale = minOf(
                    DEFAULT_WIDTH.toFloat() / decoded.width.coerceAtLeast(1),
                    DEFAULT_HEIGHT.toFloat() / decoded.height.coerceAtLeast(1)
                )
                val targetW = (decoded.width * scale).toInt().coerceAtLeast(1)
                val targetH = (decoded.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
            } else {
                decoded
            }
            val baos = ByteArrayOutputStream()
            val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
            val ok = scaled.compress(format, WEBP_QUALITY, baos)
            if (scaled !== decoded) scaled.recycle()
            decoded.recycle()
            if (ok && baos.size() > 0) baos.toByteArray() else null
        } catch (_: Throwable) {
            try { decoded.recycle() } catch (_: Throwable) {}
            null
        }
    }

    /**
     * Evicts oldest cached scene images (by lastModified ascending) until total size <= [maxCacheBytes].
     */
    fun enforceLruCacheLimit(
        rootDir: File,
        maxCacheBytes: Long = MAX_CACHE_BYTES,
        protectedFile: File? = null
    ): Int {
        if (!rootDir.exists()) return 0
        val allFiles = rootDir.walkTopDown()
            .filter { it.isFile }
            .sortedBy { it.lastModified() }
            .toMutableList()

        var totalBytes = allFiles.sumOf { it.length() }
        var evictedCount = 0
        for (file in allFiles) {
            if (totalBytes <= maxCacheBytes) break
            if (protectedFile != null && file.absolutePath == protectedFile.absolutePath) continue
            val len = file.length()
            if (file.delete()) {
                totalBytes -= len
                evictedCount++
            }
        }
        return evictedCount
    }

    fun deleteSceneImagesForBot(context: Context?, botId: String) {
        val ctx = context ?: return
        try {
            val botDir = File(getRootDir(ctx), sanitizePathSegment(botId))
            if (botDir.exists()) botDir.deleteRecursively()
        } catch (_: Exception) {}
    }

    fun deleteSceneImageFile(filePath: String?) {
        if (filePath.isNullOrBlank()) return
        try {
            val file = File(filePath)
            if (file.exists() && file.isFile) file.delete()
        } catch (_: Exception) {}
    }

    fun getRootDir(context: Context): File = File(context.filesDir, ROOT_DIR_NAME).apply {
        if (!exists()) mkdirs()
    }

    private fun sanitizePathSegment(raw: String): String {
        val sanitized = raw.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(96)
        return sanitized.ifBlank { "default" }
    }
}
