package com.example.util

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.util.Locale

/**
 * Güvenli HTTPS-only Linkten Karakter / Bot İçe Aktarma Motoru.
 *
 * - Yalnızca HTTPS linklerini kabul eder (SSRF koruma: localhost, özel ağ, link-local, CGNAT, ULA engelli).
 * - OpenGraph, Twitter Card, JSON-LD ve `__NEXT_DATA__` yapılarını ayrıştırır.
 * - Cloudflare / giriş duvarı (403/429/JS challenge) durumunu temizce raporlar (`blockedOrProtected`).
 * - Bulunan avatar görselini güvenli HTTPS indirmesi ile `AvatarOptimizer` üzerinden Micro-WebP Base64'e çevirir.
 */
object BotLinkImporter {

    private const val MAX_HTML_BYTES = 1_536 * 1024 // 1.5 MB
    private const val MAX_IMAGE_BYTES = 5 * 1024 * 1024 // 5 MB
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 12_000
    private const val MAX_REDIRECTS = 3

    private val HTTPS_URL_REGEX = Regex("""https://[^\s<>"'\)\]]+""", RegexOption.IGNORE_CASE)
    private val TITLE_TAG_REGEX = Regex("""(?is)<title[^>]*>(.*?)</title>""")
    private val META_TAG_REGEX = Regex("""(?is)<meta\s+([^>]+?)/?>""")
    private val ATTR_REGEX = Regex("""([a-zA-Z0-9_:-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
    private val JSON_LD_REGEX = Regex("""(?is)<script[^>]+type=["']application/ld\+json["'][^>]*>(.*?)</script>""")
    private val NEXT_DATA_REGEX = Regex("""(?is)<script[^>]+id=["']__NEXT_DATA__["'][^>]*>(.*?)</script>""")
    private val HTML_TAG_STRIP_REGEX = Regex("""<[^>]+>""")
    private val NUMERIC_ENTITY_REGEX = Regex("""&#(\d+);""")
    private val HEX_ENTITY_REGEX = Regex("""&#x([0-9a-fA-F]+);""")
    private val WHITESPACE_REGEX = Regex("""\s+""")

    data class ExtractedBotProfile(
        val sourceUrl: String,
        val title: String = "",
        val description: String = "",
        val personality: String = "",
        val scenario: String = "",
        val greeting: String = "",
        val imageUrl: String = "",
        val blockedOrProtected: Boolean = false,
        val warningMessage: String? = null
    )

    data class ImportedBotDraft(
        val name: String,
        val personality: String,
        val scenario: String,
        val openingMessage: String,
        val avatarUrl: String,
        val sourceUrl: String,
        val usedAiEnrichment: Boolean = false,
        val blockedOrProtected: Boolean = false,
        val infoMessage: String? = null
    )

    /**
     * Extracts the first valid `https://` URL from shared text (e.g. "Şu karaktere bak: https://...").
     */
    fun extractFirstHttpsUrl(rawText: String?): String? {
        if (rawText.isNullOrBlank()) return null
        val match = HTTPS_URL_REGEX.find(rawText) ?: return null
        val cleaned = match.value.trim().trimEnd('.', ',', ';', '!', '?', ')', ']', '>', '"', '\'')
        return cleaned.takeIf { it.length > 10 }
    }

    /**
     * Validates that a URL is HTTPS-only and does NOT target localhost, loopback, private LAN,
     * link-local, CGNAT, or cloud metadata IP addresses (SSRF protection).
     */
    fun validatePublicHttpsUrl(urlStr: String): Result<URL> {
        return try {
            val trimmed = urlStr.trim()
            if (!trimmed.startsWith("https://", ignoreCase = true)) {
                return Result.failure(IllegalArgumentException("Yalnızca güvenli HTTPS bağlantıları desteklenir."))
            }
            val uri = URI(trimmed)
            if (!uri.scheme.equals("https", ignoreCase = true)) {
                return Result.failure(IllegalArgumentException("Yalnızca güvenli HTTPS bağlantıları desteklenir."))
            }
            val host = uri.host?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (host.isBlank()) {
                return Result.failure(IllegalArgumentException("Geçersiz bağlantı adresi."))
            }
            if (isBlockedHostname(host)) {
                return Result.failure(IllegalArgumentException("Yerel ağ veya özel sunucu adresleri güvenlik nedeniyle engellendi."))
            }
            val port = uri.port
            if (port != -1 && port != 443 && port != 8443) {
                return Result.failure(IllegalArgumentException("Desteklenmeyen bağlantı noktası."))
            }

            val resolved = InetAddress.getAllByName(host)
            if (resolved.isEmpty()) {
                return Result.failure(IllegalArgumentException("Sunucu adresi çözümlenemedi."))
            }
            for (addr in resolved) {
                if (isBlockedAddress(addr)) {
                    return Result.failure(IllegalArgumentException("Yerel ağ veya özel IP adresi güvenlik nedeniyle engellendi."))
                }
            }
            Result.success(uri.toURL())
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Result.failure(IllegalArgumentException("Geçersiz veya erişilemeyen bağlantı: ${e.message ?: "bilinmeyen hata"}"))
        }
    }

    private fun isBlockedHostname(host: String): Boolean {
        return host == "localhost" ||
            host.endsWith(".localhost") ||
            host.endsWith(".local") ||
            host.endsWith(".internal") ||
            host.endsWith(".home.arpa") ||
            host == "metadata.google.internal" ||
            host == "0.0.0.0" ||
            host == "[::1]" ||
            host == "::1"
    }

    private fun isBlockedAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress
        ) return true

        if (addr is Inet4Address) {
            val b = addr.address
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            if (b0 == 0) return true // 0.0.0.0/8
            if (b0 == 10) return true // 10.0.0.0/8
            if (b0 == 127) return true // 127.0.0.0/8
            if (b0 == 169 && b1 == 254) return true // 169.254.0.0/16 (link-local & cloud metadata)
            if (b0 == 172 && b1 in 16..31) return true // 172.16.0.0/12
            if (b0 == 192 && b1 == 168) return true // 192.168.0.0/16
            if (b0 == 100 && b1 in 64..127) return true // 100.64.0.0/10 (CGNAT)
            if (b0 >= 224) return true // Multicast / Reserved
        } else if (addr is Inet6Address) {
            val b = addr.address
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            // fc00::/7 (Unique Local Address)
            if ((b0 and 0xFE) == 0xFC) return true
            // fe80::/10 (Link Local)
            if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true
        }
        return false
    }

    /**
     * Fetches a public HTTPS character page, parses metadata (OG, JSON-LD, __NEXT_DATA__),
     * downloads and compresses any avatar image into Micro-WebP Base64, and builds an [ImportedBotDraft].
     * Optionally runs [aiEnrich] to turn extracted raw metadata into a fluent Turkish character draft.
     */
    suspend fun importFromLink(
        context: Context,
        rawInput: String,
        useAiEnrichment: Boolean = false,
        aiEnrich: (suspend (ExtractedBotProfile) -> ImportedBotDraft?)? = null
    ): Result<ImportedBotDraft> = withContext(Dispatchers.IO) {
        val extractedUrl = extractFirstHttpsUrl(rawInput)
            ?: return@withContext Result.failure(IllegalArgumentException("Geçerli bir HTTPS bağlantısı bulunamadı."))

        val validated = validatePublicHttpsUrl(extractedUrl)
            .getOrElse { return@withContext Result.failure(it) }

        val fetchResult = fetchHtmlSafe(validated)
        val extracted = fetchResult.getOrElse { err ->
            return@withContext Result.failure(err)
        }

        if (extracted.blockedOrProtected && extracted.title.isBlank() && extracted.description.isBlank()) {
            return@withContext Result.success(
                ImportedBotDraft(
                    name = "",
                    personality = "",
                    scenario = "",
                    openingMessage = "",
                    avatarUrl = "",
                    sourceUrl = extracted.sourceUrl,
                    blockedOrProtected = true,
                    infoMessage = extracted.warningMessage
                        ?: "Bu sayfa Cloudflare veya giriş koruması arkasında. Bilgileri manuel yapıştırarak devam edebilirsin."
                )
            )
        }

        // Download & optimize avatar if found
        val avatarBase64 = if (extracted.imageUrl.isNotBlank()) {
            downloadAndOptimizeAvatar(context, extracted.imageUrl, extracted.sourceUrl)
        } else ""

        if (useAiEnrichment && aiEnrich != null) {
            try {
                val enriched = aiEnrich(extracted)
                if (enriched != null && enriched.name.isNotBlank()) {
                    return@withContext Result.success(
                        enriched.copy(
                            avatarUrl = enriched.avatarUrl.ifBlank { avatarBase64 },
                            sourceUrl = extracted.sourceUrl,
                            usedAiEnrichment = true,
                            blockedOrProtected = extracted.blockedOrProtected
                        )
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Gracefully fall back to manual parsed draft
            }
        }

        Result.success(buildManualDraft(extracted, avatarBase64))
    }

    fun buildManualDraft(extracted: ExtractedBotProfile, avatarBase64: String = ""): ImportedBotDraft {
        val cleanName = extracted.title
            .substringBefore(" | ")
            .substringBefore(" - ")
            .substringBefore(" — ")
            .trim()
            .take(60)
        val combinedPersonality = buildString {
            if (extracted.personality.isNotBlank()) {
                append(extracted.personality.trim())
            }
            if (extracted.description.isNotBlank() &&
                !extracted.personality.contains(extracted.description.take(40), ignoreCase = true)
            ) {
                if (isNotEmpty()) append("\n\n")
                append(extracted.description.trim())
            }
        }.take(2_500)

        return ImportedBotDraft(
            name = cleanName,
            personality = combinedPersonality,
            scenario = extracted.scenario.trim().take(1_800),
            openingMessage = extracted.greeting.trim().take(1_500),
            avatarUrl = avatarBase64,
            sourceUrl = extracted.sourceUrl,
            usedAiEnrichment = false,
            blockedOrProtected = extracted.blockedOrProtected,
            infoMessage = extracted.warningMessage
        )
    }

    private fun fetchHtmlSafe(initialUrl: URL): Result<ExtractedBotProfile> {
        var currentUrl = initialUrl
        var redirects = 0
        while (redirects <= MAX_REDIRECTS) {
            var conn: HttpURLConnection? = null
            try {
                conn = (currentUrl.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    requestMethod = "GET"
                    setRequestProperty(
                        "User-Agent",
                        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
                    )
                    setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    setRequestProperty("Accept-Language", "tr-TR,tr;q=0.9,en-US;q=0.8,en;q=0.7")
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location").orEmpty().trim()
                    conn.disconnect()
                    if (loc.isBlank()) break
                    val resolved = URL(currentUrl, loc).toString()
                    currentUrl = validatePublicHttpsUrl(resolved)
                        .getOrElse { return Result.failure(it) }
                    redirects++
                    continue
                }

                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val html = stream?.use { readCappedUtf8(it, MAX_HTML_BYTES) }.orEmpty()
                conn.disconnect()

                val isProtected = code == 401 || code == 403 || code == 429 || code == 503 ||
                    looksLikeChallengeOrLoginWall(html)
                val parsed = parseHtmlMetadata(currentUrl.toString(), html)
                return Result.success(
                    parsed.copy(
                        blockedOrProtected = isProtected,
                        warningMessage = if (isProtected) {
                            "Bu site bot koruması veya giriş duvarı kullanıyor (HTTP $code). Alınabilen bilgiler dolduruldu; eksik alanları elle düzenleyebilirsin."
                        } else null
                    )
                )
            } catch (ce: CancellationException) {
                conn?.disconnect()
                throw ce
            } catch (e: Exception) {
                conn?.disconnect()
                return Result.failure(IllegalStateException("Sayfa okunamadı: ${e.message ?: "bağlantı hatası"}"))
            }
        }
        return Result.failure(IllegalStateException("Çok fazla yönlendirme nedeniyle sayfa açılamadı."))
    }

    private fun readCappedUtf8(stream: java.io.InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (total < maxBytes) {
            val read = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (read <= 0) break
            out.write(buf, 0, read)
            total += read
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun looksLikeChallengeOrLoginWall(html: String): Boolean {
        if (html.isBlank()) return true
        val lower = html.lowercase(Locale.ROOT)
        return lower.contains("cf-browser-verification") ||
            lower.contains("attention required! | cloudflare") ||
            lower.contains("just a moment...") ||
            lower.contains("enable javascript and cookies to continue") ||
            lower.contains("challenge-platform")
    }

    internal fun parseHtmlMetadata(sourceUrl: String, html: String): ExtractedBotProfile {
        if (html.isBlank()) return ExtractedBotProfile(sourceUrl = sourceUrl)

        val metaMap = LinkedHashMap<String, String>()
        META_TAG_REGEX.findAll(html).forEach { match ->
            val attrs = LinkedHashMap<String, String>()
            ATTR_REGEX.findAll(match.groupValues[1]).forEach { attr ->
                val key = attr.groupValues[1].lowercase(Locale.ROOT)
                val value = attr.groupValues[2].ifEmpty { attr.groupValues[3] }
                attrs[key] = value
            }
            val metaKey = (attrs["property"] ?: attrs["name"] ?: "").lowercase(Locale.ROOT)
            val content = attrs["content"]?.trim().orEmpty()
            if (metaKey.isNotBlank() && content.isNotBlank() && metaKey !in metaMap) {
                metaMap[metaKey] = unescapeHtml(content)
            }
        }

        var title = metaMap["og:title"]
            ?: metaMap["twitter:title"]
            ?: TITLE_TAG_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { cleanText(it) }
            ?: ""
        var description = metaMap["og:description"]
            ?: metaMap["twitter:description"]
            ?: metaMap["description"]
            ?: ""
        var imageUrl = metaMap["og:image"] ?: metaMap["twitter:image"] ?: ""
        var personality = ""
        var scenario = ""
        var greeting = ""

        // Parse JSON-LD
        JSON_LD_REGEX.findAll(html).forEach { match ->
            val raw = match.groupValues[1].trim()
            if (raw.isNotEmpty()) {
                try {
                    val jsonObj = if (raw.startsWith("[")) JSONArray(raw).optJSONObject(0) else JSONObject(raw)
                    if (jsonObj != null) {
                        if (title.isBlank()) title = cleanText(jsonObj.optString("name", ""))
                        if (description.isBlank()) description = cleanText(jsonObj.optString("description", ""))
                        if (imageUrl.isBlank()) {
                            val imgVal = jsonObj.opt("image")
                            imageUrl = when (imgVal) {
                                is String -> imgVal
                                is JSONObject -> imgVal.optString("url", "")
                                is JSONArray -> imgVal.optString(0, "")
                                else -> ""
                            }.trim()
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }

        // Parse __NEXT_DATA__ for structured RP character fields
        NEXT_DATA_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()?.let { rawNext ->
            try {
                val root = JSONObject(rawNext)
                val found = mutableMapOf<String, String>()
                extractNextDataCharacterFields(root, found, depth = 0)
                found["name"]?.takeIf { it.isNotBlank() }?.let { title = it }
                found["personality"]?.takeIf { it.isNotBlank() }?.let { personality = it }
                found["description"]?.takeIf { it.length > description.length }?.let { description = it }
                found["scenario"]?.takeIf { it.isNotBlank() }?.let { scenario = it }
                found["greeting"]?.takeIf { it.isNotBlank() }?.let { greeting = it }
                found["avatar"]?.takeIf { it.startsWith("https://", ignoreCase = true) && imageUrl.isBlank() }?.let {
                    imageUrl = it
                }
            } catch (_: Exception) {
            }
        }

        return ExtractedBotProfile(
            sourceUrl = sourceUrl,
            title = title.trim(),
            description = description.trim(),
            personality = personality.trim(),
            scenario = scenario.trim(),
            greeting = greeting.trim(),
            imageUrl = imageUrl.trim()
        )
    }

    private fun extractNextDataCharacterFields(obj: Any?, out: MutableMap<String, String>, depth: Int) {
        if (obj == null || depth > 7) return
        when (obj) {
            is JSONObject -> {
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.opt(k)
                    if (v is String && v.isNotBlank()) {
                        val lower = k.lowercase(Locale.ROOT)
                        val cleaned = cleanText(v)
                        when {
                            lower in setOf("participant__name", "char_name", "character_name") && "name" !in out ->
                                out["name"] = cleaned.take(80)
                            lower == "name" && cleaned.length in 2..60 && "name" !in out &&
                                (obj.has("greeting") || obj.has("first_mes") || obj.has("personality") || obj.has("description")) ->
                                out["name"] = cleaned
                            lower in setOf("personality", "char_persona", "definition", "system_prompt") && cleaned.length > (out["personality"]?.length ?: 0) ->
                                out["personality"] = cleaned.take(2_400)
                            lower in setOf("description", "title", "tagline", "bio") && cleaned.length > (out["description"]?.length ?: 0) ->
                                out["description"] = cleaned.take(1_600)
                            lower in setOf("scenario", "world_scenario", "setting") && cleaned.length > (out["scenario"]?.length ?: 0) ->
                                out["scenario"] = cleaned.take(1_600)
                            lower in setOf("greeting", "first_mes", "first_message", "opening_message") && cleaned.length > (out["greeting"]?.length ?: 0) ->
                                out["greeting"] = cleaned.take(1_400)
                            lower in setOf("avatar_url", "avatar", "image_url") && cleaned.startsWith("https://", ignoreCase = true) && "avatar" !in out ->
                                out["avatar"] = cleaned
                        }
                    } else if (v is JSONObject || v is JSONArray) {
                        extractNextDataCharacterFields(v, out, depth + 1)
                    }
                }
            }
            is JSONArray -> {
                val limit = minOf(obj.length(), 15)
                for (i in 0 until limit) {
                    extractNextDataCharacterFields(obj.opt(i), out, depth + 1)
                }
            }
        }
    }

    private suspend fun downloadAndOptimizeAvatar(
        context: Context,
        rawImageUrl: String,
        baseUrl: String
    ): String {
        val resolvedUrl = try {
            URL(URL(baseUrl), rawImageUrl).toString()
        } catch (_: Exception) {
            rawImageUrl
        }
        val safeUrl = validatePublicHttpsUrl(resolvedUrl).getOrNull() ?: return ""
        var conn: HttpURLConnection? = null
        var tempFile: File? = null
        return try {
            conn = (safeUrl.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 8_000
                readTimeout = 10_000
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) Chrome/126.0.0.0 Mobile Safari/537.36")
            }
            if (conn.responseCode !in 200..299) return ""
            val contentType = conn.contentType.orEmpty().lowercase(Locale.ROOT)
            if (contentType.isNotBlank() && !contentType.startsWith("image/")) return ""

            tempFile = File.createTempFile("asroda_import_avatar_", ".img", context.cacheDir)
            conn.inputStream.use { input ->
                tempFile.outputStream().use { output ->
                    val buf = ByteArray(8192)
                    var total = 0
                    while (total < MAX_IMAGE_BYTES) {
                        val n = input.read(buf, 0, minOf(buf.size, MAX_IMAGE_BYTES - total))
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        total += n
                    }
                }
            }
            if (tempFile.length() <= 0L) return ""
            AvatarOptimizer.processAvatarToMicroWebPBase64(context, Uri.fromFile(tempFile)).getOrDefault("")
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            ""
        } finally {
            conn?.disconnect()
            try { tempFile?.delete() } catch (_: Exception) {}
        }
    }

    private fun cleanText(raw: String): String {
        return unescapeHtml(raw)
            .replace(HTML_TAG_STRIP_REGEX, " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    private fun unescapeHtml(input: String): String {
        if (!input.contains('&')) return input
        var s = input
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", " ")
        s = NUMERIC_ENTITY_REGEX.replace(s) { m ->
            val cp = m.groupValues[1].toIntOrNull()
            if (cp != null && cp in 32..0x10FFFF) String(Character.toChars(cp)) else m.value
        }
        s = HEX_ENTITY_REGEX.replace(s) { m ->
            val cp = m.groupValues[1].toIntOrNull(16)
            if (cp != null && cp in 32..0x10FFFF) String(Character.toChars(cp)) else m.value
        }
        return s
    }
}
