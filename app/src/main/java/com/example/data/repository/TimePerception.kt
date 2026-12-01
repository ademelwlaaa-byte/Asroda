package com.example.data.repository

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.roundToInt

/**
 * TimePerceptionEngine — Hikâye Takvimi Sistemi.
 * Gerçek dünya zamanından tamamen bağımsız; zaman yalnızca hikâye atlamalarıyla ilerler.
 */
object TimePerceptionEngine {

    private const val MAX_DAYS_PER_JUMP = 3650
    private val TR_LOCALE: Locale = Locale.forLanguageTag("tr-TR")
    private val UTC_TZ: TimeZone = TimeZone.getTimeZone("UTC")
    private val ISO_DATE_REGEX = Regex("""^\d{4}-\d{2}-\d{2}$""")

    data class StoryTimeJumpResult(
        val daysToAdvance: Int = 0,
        val newSceneTime: String? = null
    )

    data class StoryTimeInfo(
        val storyCalendarDate: String,
        val storyDayCounter: Long = 1L,
        val currentAge: Int = 20,
        val sceneTime: String = "",
        val promptBlock: String = ""
    )

    private val VALID_SCENE_TIMES = setOf("sabah", "öğle", "akşam", "gece")

    fun validateSceneTime(raw: String?): String? {
        if (raw.isNullOrBlank() || raw.trim().equals("null", ignoreCase = true)) return null
        val lower = raw.lowercase(TR_LOCALE).trim()
        return if (lower in VALID_SCENE_TIMES) lower else null
    }

    private fun safeOptString(obj: JSONObject, key: String): String {
        if (!obj.has(key) || obj.isNull(key)) return ""
        val v = obj.optString(key, "").trim()
        return if (v.equals("null", ignoreCase = true)) "" else v
    }

    private fun parseStrictIsoUtcDate(dateStr: String): Date? {
        val trimmed = dateStr.trim()
        if (!ISO_DATE_REGEX.matches(trimmed)) return null
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = UTC_TZ
            isLenient = false
        }
        return try {
            sdf.parse(trimmed)
        } catch (_: Exception) {
            null
        }
    }

    private fun formatIsoUtcDate(date: Date): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = UTC_TZ
            isLenient = false
        }
        return sdf.format(date)
    }

    // ---------------------------------------------------------------------------
    // Precompiled Unicode-aware regexes (zero per-turn regex allocations)
    // ---------------------------------------------------------------------------

    private const val WB_L = """(?<![\p{L}\p{N}])"""
    private const val WB_R = """(?![\p{L}\p{N}])"""
    private const val JUMP_VERB = """(?:sonra|geçti|gecti|geçmişti|gecmisti|ardından|sonrasında|geçip\s+gitti)"""
    private const val UNIT_DIGITS = """(?:bir|iki|üç|uc|dört|dort|beş|bes|altı|alti|yedi|sekiz|dokuz)"""
    private const val NUM_EXPR = """(?:\d+(?:[.,]5)?|(?:bir|iki)\s+buçuk|birka[çc]|(?:yirmi|otuz|kırk|elli|altmış|yetmiş|seksen|doksan|on)(?:\s+$UNIT_DIGITS)?|yüz|$UNIT_DIGITS)"""

    private val DECIMAL_HALF_REGEX = Regex("""${WB_L}(\d+)[.,](5)$WB_R""")
    private val DIGIT_REGEX = Regex("""${WB_L}(\d+)$WB_R""")
    private val BIR_BUCUK_REGEX = Regex("""${WB_L}bir\s+buçuk$WB_R""")
    private val IKI_BUCUK_REGEX = Regex("""${WB_L}iki\s+buçuk$WB_R""")
    private val YARIM_REGEX = Regex("""${WB_L}yar[ıi]m$WB_R""")
    private val BIRKAC_REGEX = Regex("""${WB_L}birka[çc]$WB_R""")

    private val COMPOSITE_NUMBER_PATTERNS: List<Pair<Regex, Int>> = listOf(
        "yirmi dokuz" to 29, "yirmi sekiz" to 28, "yirmi yedi" to 27,
        "yirmi altı" to 26, "yirmi beş" to 25, "yirmi dört" to 24,
        "yirmi üç" to 23, "yirmi iki" to 22, "yirmi bir" to 21,
        "otuz bir" to 31, "otuz iki" to 32, "otuz" to 30,
        "yirmi" to 20, "on dokuz" to 19, "on sekiz" to 18,
        "on yedi" to 17, "on altı" to 16, "on beş" to 15,
        "on dört" to 14, "on üç" to 13, "on iki" to 12,
        "on bir" to 11, "kırk beş" to 45, "kırk" to 40,
        "elli" to 50, "altmış" to 60, "yetmiş" to 70,
        "seksen" to 80, "doksan" to 90, "yüz" to 100
    ).map { (word, num) -> Regex("""${WB_L}${Regex.escape(word)}$WB_R""") to num }

    private val SINGLE_NUMBER_PATTERNS: List<Pair<Regex, Int>> = listOf(
        "on" to 10, "dokuz" to 9, "sekiz" to 8, "yedi" to 7,
        "altı" to 6, "alti" to 6, "beş" to 5, "bes" to 5,
        "dört" to 4, "dort" to 4, "üç" to 3, "uc" to 3,
        "iki" to 2, "bir" to 1
    ).map { (word, num) -> Regex("""${WB_L}${Regex.escape(word)}$WB_R""") to num }

    private val QUOTE_DQ_REGEX = Regex(""""[^"]*"""")
    private val QUOTE_GUILLEMET_REGEX = Regex("""«[^»]*»""")
    private val PAREN_REGEX = Regex("""\([^)]*\)""")
    private val BRACKET_REGEX = Regex("""\[[^\]]*\]""")
    private val STATE_JSON_STRIP_REGEX = Regex("""\[\[STATE_JSON[\s\S]*?\]\]""")
    private val DOUBLE_BRACKET_STRIP_REGEX = Regex("""\[\[[^\]]*\]\]""")

    private val FUTURE_PROMISE_REGEX = Regex("""${WB_L}(yarın|yarin|haftaya|hafta\s*ya|gelecek\s+(?:ay|hafta|yıl|yil))$WB_R""")
    private val FORWARD_ANCHOR_REGEX = Regex("""${WB_L}(?:sonra|geçti|gecti|ardından|aradan)$WB_R""")
    private val RETROSPECTIVE_PAST_REGEX = Regex(
        """${WB_L}(?:(?:$NUM_EXPR|yıllar|yillar|aylar|haftalar|günler|gunler)\s+(?:y[ıi]l|ay|hafta|g[üu]n)\s+[öo]nce|(?:yıllar|yillar|aylar|haftalar|günler|gunler)\s+[öo]nce|ge[çc]en\s+(?:y[ıi]l|ay|hafta|sen[e])|[çc]ocukken|gen[çc]ken|eskiden|ge[çc]mi[şs]te|hat[ıi]rlad[ıi]|an[ıi]msad[ıi])$WB_R"""
    )
    private val EXPLICIT_FORWARD_SKIP_ANCHOR_REGEX = Regex("""${WB_L}(?:aradan|günler\s+sonra|haftalar\s+sonra|aylar\s+sonra|yıllar\s+sonra)$WB_R""")
    private val HOUR_MIN_REGEX = Regex(
        """${WB_L}(?:birkaç|birkac|bir|iki|üç|uc|yarım|yarim|\d+)\s+(?:saat|dakika|dk)\s*(?:sonra|geçti|gecti|ardından)$WB_R"""
    )
    private val SCENE_SHIFT_REGEX = Regex(
        """${WB_L}(öğle(?:\s+vakti|den)?|oglen|akşamüstü|akşama\s+doğru|akşam\s+oldu|aksam\s+oldu|gece\s+oldu|gece\s+yarısı|gece\s+yarısında|sabah\s+oldu|sabaha\s+karşı|gün\s+ağarırken)$WB_R"""
    )
    private val DURATION_UNIT_PRESENCE_REGEX = Regex(
        """${WB_L}(?:\d+|bir|iki|üç|dört|beş|altı|yedi|sekiz|dokuz|on)\s+(?:g[üu]n|hafta|ay|y[ıi]l)$WB_R"""
    )
    private val ERTESI_SABAH_REGEX = Regex("""${WB_L}(?:ertesi\s+sabah|bir\s+sonraki\s+sabah)$WB_R""")
    private val ERTESI_AKSAM_REGEX = Regex("""${WB_L}ertesi\s+ak[şs]am$WB_R""")
    private val ERTESI_GECE_REGEX = Regex("""${WB_L}ertesi\s+gece$WB_R""")
    private val ERTESI_GUN_REGEX = Regex("""${WB_L}(?:ertesi\s+g[üu]n|sonraki\s+g[üu]n)$WB_R""")
    private val YEAR_JUMP_PATTERN = Regex("""${WB_L}($NUM_EXPR)\s+y[ıi]l\s+$JUMP_VERB$WB_R""")
    private val MONTH_JUMP_PATTERN = Regex("""${WB_L}($NUM_EXPR)\s+ay\s+$JUMP_VERB$WB_R""")
    private val WEEK_JUMP_PATTERN = Regex("""${WB_L}($NUM_EXPR)\s+hafta\s+$JUMP_VERB$WB_R""")
    private val DAY_JUMP_PATTERN = Regex("""${WB_L}($NUM_EXPR)\s+g[üu]n\s+$JUMP_VERB$WB_R""")
    private val BARE_DURATION_PATTERN = Regex("""^($NUM_EXPR)\s+(y[ıi]l|ay|hafta|g[üu]n)$""")

    private data class NumberResult(
        val intValue: Int,
        val isHalf: Boolean = false,
        val exactValue: Double = intValue.toDouble()
    )

    private fun parseTurkishNumber(text: String): NumberResult? {
        val lower = text.lowercase(TR_LOCALE).trim()
        if (lower.isBlank()) return null

        // Rakam ile başlıyorsa doğrudan al (örn. "1.5", "1,5", "12")
        val decimalMatch = DECIMAL_HALF_REGEX.find(lower)
        if (decimalMatch != null) {
            val whole = decimalMatch.groupValues[1].toIntOrNull() ?: return null
            return NumberResult(intValue = whole + 1, isHalf = true, exactValue = whole + 0.5)
        }
        val digitMatch = DIGIT_REGEX.find(lower)
        if (digitMatch != null) {
            val n = digitMatch.groupValues[1].toIntOrNull() ?: return null
            return NumberResult(n)
        }

        // "bir buçuk" → exact 1.5 (intValue = 2 for day rounding)
        if (BIR_BUCUK_REGEX.containsMatchIn(lower)) {
            return NumberResult(intValue = 2, isHalf = true, exactValue = 1.5)
        }
        if (IKI_BUCUK_REGEX.containsMatchIn(lower)) {
            return NumberResult(intValue = 3, isHalf = true, exactValue = 2.5)
        }
        // "yarım" → 0.5
        if (YARIM_REGEX.containsMatchIn(lower)) {
            return NumberResult(intValue = 0, isHalf = true, exactValue = 0.5)
        }
        // "birkaç" → 3
        if (BIRKAC_REGEX.containsMatchIn(lower)) return NumberResult(3)

        // Önce bileşik on-lu sayılar (uzundan kısaya eşleştir)
        for ((regex, num) in COMPOSITE_NUMBER_PATTERNS) {
            if (regex.containsMatchIn(lower)) return NumberResult(num)
        }

        // Tekli sayılar
        for ((regex, num) in SINGLE_NUMBER_PATTERNS) {
            if (regex.containsMatchIn(lower)) return NumberResult(num)
        }
        return null
    }

    // ---------------------------------------------------------------------------
    // parseStoryTimeJump — hikâye atlama tespiti
    // ---------------------------------------------------------------------------

    fun parseStoryTimeJump(text: String): StoryTimeJumpResult {
        if (text.isBlank()) return StoryTimeJumpResult()

        // Tırnak içi diyalog ve OOC parantezleri çıkar
        val stripped = text
            .replace(QUOTE_DQ_REGEX, " ")
            .replace(QUOTE_GUILLEMET_REGEX, " ")
            .replace(PAREN_REGEX, " ")
            .replace(BRACKET_REGEX, " ")
        val lower = stripped.lowercase(TR_LOCALE).trim()
        if (lower.isBlank()) return StoryTimeJumpResult()

        // --- 1. Kesinlikle ATLAma olmayan söz/plan ifadeler ---
        // "yarın" tek başına (söz), "haftaya", "gelecek ay/hafta" → ATLA
        if (FUTURE_PROMISE_REGEX.containsMatchIn(lower) &&
            !FORWARD_ANCHOR_REGEX.containsMatchIn(lower)) {
            return StoryTimeJumpResult()
        }

        // Retrospective past-reference guard (e.g. "5 yıl önce tanışmıştık, ertesi sabah ayrılmıştık")
        val isRetrospectiveFlashback = RETROSPECTIVE_PAST_REGEX.containsMatchIn(lower) &&
            !EXPLICIT_FORWARD_SKIP_ANCHOR_REGEX.containsMatchIn(lower)

        // --- 2. Sadece saat bağlamı (gün artmaz, sceneTime güncellenir) ---
        // "birkaç saat/dakika sonra"
        if (HOUR_MIN_REGEX.containsMatchIn(lower)) {
            val scene = detectSceneFromContext(lower)
            return StoryTimeJumpResult(daysToAdvance = 0, newSceneTime = scene)
        }

        // Sahne geçişi ifadeleri (gün artmaz)
        val sceneShiftMatch = SCENE_SHIFT_REGEX.find(lower)
        if (sceneShiftMatch != null &&
            !DURATION_UNIT_PRESENCE_REGEX.containsMatchIn(lower)) {
            val sceneWord = sceneShiftMatch.value
            val scene = when {
                sceneWord.contains("öğle") || sceneWord.contains("oglen") -> "öğle"
                sceneWord.contains("gece") -> "gece"
                sceneWord.contains("sabah") || sceneWord.contains("ağarırken") -> "sabah"
                else -> "akşam"
            }
            return StoryTimeJumpResult(daysToAdvance = 0, newSceneTime = scene)
        }

        // --- 3. "ertesi sabah" / "ertesi akşam" / "ertesi gece" / "ertesi gün" / "bir sonraki sabah" → 1 gün ---
        if (!isRetrospectiveFlashback) {
            if (ERTESI_SABAH_REGEX.containsMatchIn(lower)) {
                return StoryTimeJumpResult(daysToAdvance = 1, newSceneTime = "sabah")
            }
            if (ERTESI_AKSAM_REGEX.containsMatchIn(lower)) {
                return StoryTimeJumpResult(daysToAdvance = 1, newSceneTime = "akşam")
            }
            if (ERTESI_GECE_REGEX.containsMatchIn(lower)) {
                return StoryTimeJumpResult(daysToAdvance = 1, newSceneTime = "gece")
            }
            if (ERTESI_GUN_REGEX.containsMatchIn(lower)) {
                return StoryTimeJumpResult(daysToAdvance = 1, newSceneTime = null)
            }
        }

        // --- 4. Gün atlamaları — Unicode kelime sınırlı, ZORUNLU atlama fiili ve Flashback korumalı ---
        // "Yıllar önce...", "Geçen yıl...", "Çocukken...", "Eskiden..." gibi geçmişe atıf yapan
        // flashback anlatımları ASLA hikâye takvimini ileri sarmaz!
        if (!isRetrospectiveFlashback) {
            // Yıl
            YEAR_JUMP_PATTERN.find(lower)?.let { m ->
                val num = parseTurkishNumber(m.groupValues[1]) ?: return@let
                if (num.exactValue <= 0.0) return@let
                val days = clamp((num.exactValue * 365.0).roundToInt())
                return StoryTimeJumpResult(daysToAdvance = days, newSceneTime = null)
            }

            // Ay — kelime sınırı + zorunlu fiil
            MONTH_JUMP_PATTERN.find(lower)?.let { m ->
                val num = parseTurkishNumber(m.groupValues[1]) ?: return@let
                if (num.exactValue <= 0.0) return@let
                val days = clamp((num.exactValue * 30.0).roundToInt())
                return StoryTimeJumpResult(daysToAdvance = days, newSceneTime = null)
            }

            // Hafta — "bir buçuk hafta sonra" = round(1.5 * 7) = 11 gün
            WEEK_JUMP_PATTERN.find(lower)?.let { m ->
                val num = parseTurkishNumber(m.groupValues[1]) ?: return@let
                if (num.exactValue <= 0.0) return@let
                val days = clamp((num.exactValue * 7.0).roundToInt())
                return StoryTimeJumpResult(daysToAdvance = days, newSceneTime = null)
            }

            // Gün — zorunlu fiil
            DAY_JUMP_PATTERN.find(lower)?.let { m ->
                val num = parseTurkishNumber(m.groupValues[1]) ?: return@let
                if (num.intValue <= 0) return@let
                val days = clamp(num.intValue)
                val scene = detectSceneFromContext(lower)
                return StoryTimeJumpResult(daysToAdvance = days, newSceneTime = scene)
            }
        }

        // Yalın süre ifadesi desteği (yalnızca tüm metin "<sayı> <birim>" ise, örn. story_time_skip.amount = "3 gün")
        val bareDuration = BARE_DURATION_PATTERN.matchEntire(lower)
        if (bareDuration != null) {
            val num = parseTurkishNumber(bareDuration.groupValues[1])
            if (num != null && num.exactValue > 0.0) {
                val unit = bareDuration.groupValues[2]
                val mult = when {
                    unit.startsWith("y") -> 365.0
                    unit == "ay" -> 30.0
                    unit == "hafta" -> 7.0
                    else -> 1.0
                }
                return StoryTimeJumpResult(daysToAdvance = clamp((num.exactValue * mult).roundToInt()), newSceneTime = null)
            }
        }

        return StoryTimeJumpResult()
    }

    private fun detectSceneFromContext(lower: String): String? {
        return when {
            lower.contains("sabah") -> "sabah"
            lower.contains("öğle") || lower.contains("oglen") -> "öğle"
            lower.contains("akşam") || lower.contains("aksam") -> "akşam"
            lower.contains("gece") -> "gece"
            else -> null
        }
    }

    /**
     * System #15: Hybrid Dual-Channel Time Skip Detector.
     * - Channel 1 (Primary): [[STATE_JSON]] "skip" field (Int days or Turkish scene/jump string)
     *   or legacy "story_time_skip" JSON object.
     * - Channel 2 (Lightweight Local Fallback): If JSON omitted "skip", inspects non-quoted
     *   narrative text (*...* or prose outside "..." / «...» / (...) / [...]) for clear
     *   time-jump expressions while rejecting future promises ("Yarın sabah görüşürüz").
     */
    fun parseHybridSkip(
        rawSkipJson: Any? = null,
        legacyStorySkipObj: JSONObject? = null,
        narrativeText: String = ""
    ): StoryTimeJumpResult {
        var daysToSkip = 0
        var newSceneTime: String? = null

        // Channel 1a: Compact "skip" (safely ignoring JSONObject.NULL / literal "null")
        when (rawSkipJson) {
            null, JSONObject.NULL -> {}
            is Number -> {
                val d = rawSkipJson.toDouble()
                if (d.isFinite()) {
                    daysToSkip = d.toInt().coerceIn(0, MAX_DAYS_PER_JUMP)
                }
            }
            is String -> {
                val trimmed = rawSkipJson.trim()
                if (trimmed.isNotBlank() && !trimmed.equals("null", ignoreCase = true)) {
                    if (trimmed.contains("->")) {
                        val targetPart = trimmed.substringAfterLast("->").trim()
                        newSceneTime = validateSceneTime(targetPart)
                        val parsedJump = parseStoryTimeJump(trimmed)
                        daysToSkip = parsedJump.daysToAdvance
                    } else {
                        val asInt = trimmed.toIntOrNull()
                        if (asInt != null) {
                            daysToSkip = asInt.coerceIn(0, MAX_DAYS_PER_JUMP)
                        } else {
                            val directScene = validateSceneTime(trimmed)
                            if (directScene != null) {
                                newSceneTime = directScene
                            } else {
                                val parsedJump = parseStoryTimeJump(trimmed)
                                daysToSkip = parsedJump.daysToAdvance
                                newSceneTime = parsedJump.newSceneTime ?: validateSceneTime(trimmed)
                            }
                        }
                    }
                }
            }
        }

        // Channel 1b: Legacy "story_time_skip" JSON object
        if (daysToSkip <= 0 && newSceneTime == null && legacyStorySkipObj != null && legacyStorySkipObj.optBoolean("detected", false)) {
            val daysFromJson = legacyStorySkipObj.optInt("days", 0)
            val amountStr = safeOptString(legacyStorySkipObj, "amount")
            val parsedFromAmount = if (amountStr.isNotBlank()) parseStoryTimeJump(amountStr) else StoryTimeJumpResult()
            daysToSkip = if (daysFromJson > 0) daysFromJson.coerceIn(0, MAX_DAYS_PER_JUMP) else parsedFromAmount.daysToAdvance
            newSceneTime = validateSceneTime(safeOptString(legacyStorySkipObj, "scene_time")) ?: parsedFromAmount.newSceneTime
        }

        if (daysToSkip > 0 || newSceneTime != null) {
            return StoryTimeJumpResult(daysToAdvance = daysToSkip, newSceneTime = newSceneTime)
        }

        // Channel 2: Safe non-quoted narrative fallback (excludes "..." dialogue and future promises)
        if (narrativeText.isNotBlank()) {
            val cleanedNarrative = narrativeText
                .replace(STATE_JSON_STRIP_REGEX, " ")
                .replace(DOUBLE_BRACKET_STRIP_REGEX, " ")
            val fallback = parseStoryTimeJump(cleanedNarrative)
            if (fallback.daysToAdvance > 0 || fallback.newSceneTime != null) {
                return fallback
            }
        }

        return StoryTimeJumpResult()
    }

    // ---------------------------------------------------------------------------
    // formatStoryDuration — merkezi süre ifade fonksiyonu (4.3)
    // Gerçek takvim ayı sınırlarını, storyCalendarDate üzerinden hesaplar.
    // Parametre: gün sayısı (Long). Döndürür: Türkçe doğal dil ifadesi.
    // ---------------------------------------------------------------------------
    fun formatStoryDuration(days: Long, fromDateStr: String = ""): String {
        if (days <= 0L) return "bugün"
        if (days == 1L) return "dün"
        if (days < 7L) return "birkaç gün"

        // Gerçek takvim ayı hesabı: fromDate üzerinden geriye sar (Int taşma ve ay sınırı korumalı)
        if (fromDateStr.isNotBlank() && days <= 365_000L) {
            val fromDate = parseStrictIsoUtcDate(fromDateStr) ?: return formatStoryDurationSimple(days)
            return try {
                val calFrom = Calendar.getInstance(UTC_TZ).apply { time = fromDate }
                val calTo = Calendar.getInstance(UTC_TZ).apply {
                    time = fromDate
                    add(Calendar.DAY_OF_MONTH, -days.toInt())
                }
                var totalMonths = (calFrom.get(Calendar.YEAR) - calTo.get(Calendar.YEAR)) * 12 +
                    (calFrom.get(Calendar.MONTH) - calTo.get(Calendar.MONTH))
                var calCheck = Calendar.getInstance(UTC_TZ).apply {
                    time = calTo.time
                    add(Calendar.MONTH, totalMonths)
                }
                // Month-boundary overshoot guard (e.g., 15 days before 2024-03-01 is 0 months, not 1 month)
                if (calCheck.after(calFrom) && totalMonths > 0) {
                    totalMonths--
                    calCheck = Calendar.getInstance(UTC_TZ).apply {
                        time = calTo.time
                        add(Calendar.MONTH, totalMonths)
                    }
                }
                val totalYears = totalMonths / 12
                val remMonths = totalMonths % 12
                val remDays = ((calFrom.timeInMillis - calCheck.timeInMillis) / (1000L * 60 * 60 * 24))
                    .toInt()
                    .coerceAtLeast(0)
                when {
                    totalYears >= 1 -> {
                        val yearStr = "$totalYears yıl"
                        val monStr = if (remMonths > 0) " $remMonths ay" else ""
                        yearStr + monStr
                    }
                    totalMonths >= 1 -> {
                        val monStr = "$totalMonths ay"
                        val dayStr = if (remDays > 0) " $remDays gün" else ""
                        monStr + dayStr
                    }
                    else -> {
                        val weeks = days / 7
                        val rem = days % 7
                        val wStr = "$weeks hafta"
                        val dStr = if (rem > 0) " $rem gün" else ""
                        wStr + dStr
                    }
                }
            } catch (_: Exception) {
                formatStoryDurationSimple(days)
            }
        }
        return formatStoryDurationSimple(days)
    }

    // Takvim referansı olmadan basit yaklaşım
    private fun formatStoryDurationSimple(days: Long): String {
        if (days < 7L) return "birkaç gün"
        if (days < 30L) {
            val weeks = days / 7
            val rem = days % 7
            return if (rem > 0) "$weeks hafta $rem gün" else "$weeks hafta"
        }
        if (days < 365L) {
            val months = days / 30
            val rem = days % 30
            return if (rem > 0) "$months ay $rem gün" else "$months ay"
        }
        val years = days / 365
        val remMonths = (days % 365) / 30
        return if (remMonths > 0) "$years yıl $remMonths ay" else "$years yıl"
    }

    private fun clamp(days: Int): Int {
        return if (days > MAX_DAYS_PER_JUMP) {
            try {
                android.util.Log.w("TimePerception", "Atlama $days gün → $MAX_DAYS_PER_JUMP ile kırpıldı")
            } catch (_: Throwable) {}
            MAX_DAYS_PER_JUMP
        } else days
    }

    // ---------------------------------------------------------------------------
    // advanceCalendarDateAndCheckAge — Calendar tabanlı, UTC, strict ISO-8601
    // ---------------------------------------------------------------------------

    fun advanceCalendarDateAndCheckAge(
        currentCalendarDateStr: String,
        currentDayCounter: Long,
        elapsedDaysToAdd: Int,
        birthDateStr: String,
        initialAge: Int
    ): Triple<String, Long, Int> {
        val daysToAdd = elapsedDaysToAdd.coerceAtLeast(0)
        val newDayCounter = currentDayCounter + daysToAdd

        val currentDate = parseStrictIsoUtcDate(currentCalendarDateStr)
        val newCalendarDateStr = if (currentDate != null) {
            val cal = Calendar.getInstance(UTC_TZ)
            cal.time = currentDate
            if (daysToAdd > 0) cal.add(Calendar.DAY_OF_MONTH, daysToAdd)
            formatIsoUtcDate(cal.time)
        } else ""

        var newAge = initialAge
        if (birthDateStr.isNotBlank() && newCalendarDateStr.isNotBlank()) {
            val birthDate = parseStrictIsoUtcDate(birthDateStr)
            val newDate = parseStrictIsoUtcDate(newCalendarDateStr)
            if (birthDate != null && newDate != null && !birthDate.after(newDate)) {
                val calNew = Calendar.getInstance(UTC_TZ).apply { time = newDate }
                val calBirth = Calendar.getInstance(UTC_TZ).apply { time = birthDate }

                var age = calNew.get(Calendar.YEAR) - calBirth.get(Calendar.YEAR)
                // Doğum günü bu yıl henüz geçmediyse bir eksilt (ay/gün karşılaştırması)
                val newMM = calNew.get(Calendar.MONTH) * 100 + calNew.get(Calendar.DAY_OF_MONTH)
                val birthMM = calBirth.get(Calendar.MONTH) * 100 + calBirth.get(Calendar.DAY_OF_MONTH)
                if (newMM < birthMM) age--
                if (age > 0) newAge = age.coerceIn(1, 150)
            }
        } else if (birthDateStr.isBlank()) {
            val extraYears = ((newDayCounter - 1).coerceAtLeast(0L) / 365L).toInt()
            newAge = (initialAge + extraYears).coerceIn(1, 150)
        }

        return Triple(newCalendarDateStr, newDayCounter, newAge)
    }

    // ---------------------------------------------------------------------------
    // buildStoryTimePromptBlock — tek satır, koşullu, gerçek zaman yok
    // ---------------------------------------------------------------------------

    fun buildStoryTimePromptBlock(
        storyDayCounter: Long,
        storyCalendarDate: String,
        currentAge: Int,
        sceneTime: String = "",
        hasExplicitStoryDate: Boolean = false
    ): String {
        if (storyDayCounter <= 0L) return ""

        val validScene = validateSceneTime(sceneTime)

        val parts = mutableListOf<String>()
        parts.add("Gün #$storyDayCounter")
        if (hasExplicitStoryDate && storyCalendarDate.isNotBlank()) {
            parts.add("Tarih: $storyCalendarDate")
        }
        if (currentAge > 0) {
            parts.add("Yaş: $currentAge")
        }
        if (validScene != null) {
            parts.add("Sahne: $validScene")
        }

        val singleLine = parts.joinToString(" | ")

        val moodHint = when (validScene) {
            "sabah" -> " (sabah: sakin/mahmur ton)"
            "öğle"  -> " (öğle: canlı/odaklı ton)"
            "akşam" -> " (akşam: dinlenmiş/yumuşak ton)"
            "gece"  -> " (gece: uykulu/samimi ton)"
            else    -> ""
        }

        return "\n## HİKÂYE ZAMANI: $singleLine$moodHint\n" +
               "- KURAL: Gerçek dünya saati ve tarihi yoktur. Zaman yalnızca hikâyedeki zaman atlamalarıyla ilerler. Kullanıcı ara verse de sohbet kesintisiz devam eder.\n"
    }
}
