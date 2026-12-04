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
    const val MAX_UNANCHORED_AI_DAYS = 7
    const val STALE_SCENE_TURN_THRESHOLD = 8
    private val TR_LOCALE: Locale = Locale.forLanguageTag("tr-TR")
    private val UTC_TZ: TimeZone = TimeZone.getTimeZone("UTC")
    private val ISO_DATE_REGEX = Regex("""^\d{4}-\d{2}-\d{2}$""")

    private val TURKISH_MONTH_NAMES = arrayOf(
        "Ocak", "Şubat", "Mart", "Nisan", "Mayıs", "Haziran",
        "Temmuz", "Ağustos", "Eylül", "Ekim", "Kasım", "Aralık"
    )
    private val TURKISH_WEEKDAY_NAMES = arrayOf(
        "Pazar", "Pazartesi", "Salı", "Çarşamba", "Perşembe", "Cuma", "Cumartesi"
    )

    data class StoryTimeJumpResult(
        val daysToAdvance: Int = 0,
        val newSceneTime: String? = null
    )

    data class HybridTimeUpdate(
        val changed: Boolean = false,
        val daysPassed: Int = 0,
        val newSceneTime: String? = null,
        val reason: String = "",
        val isFlashbackOrPlan: Boolean = false
    )

    data class StoryTimeInfo(
        val storyCalendarDate: String,
        val storyDayCounter: Long = 1L,
        val currentAge: Int = 20,
        val sceneTime: String = "",
        val promptBlock: String = ""
    )

    private val VALID_SCENE_TIMES = setOf(
        "sabah",
        "öğle",
        "öğleden sonra",
        "akşam",
        "gece",
        "gece yarısı"
    )

    private val SCENE_TIME_ORDER = listOf(
        "sabah",
        "öğle",
        "öğleden sonra",
        "akşam",
        "gece",
        "gece yarısı"
    )

    fun validateSceneTime(raw: String?): String? {
        if (raw.isNullOrBlank() || raw.trim().equals("null", ignoreCase = true)) return null
        val lower = raw.lowercase(TR_LOCALE)
            .replace("\u0307", "")
            .trim()
            .replace(Regex("""\s+"""), " ")
        return when (lower) {
            "sabah", "gün doğumu", "gun dogumu", "şafak", "safak", "sabah erken",
            "sabahın ilk ışıkları", "sabahin ilk isiklari", "gün ağarırken", "gun agarirken",
            "morning", "dawn" -> "sabah"

            "öğle", "ogle", "öğlen", "oglen", "öğle vakti", "ogle vakti",
            "öğle saatleri", "öğle saatlerinde", "noon", "midday" -> "öğle"

            "öğleden sonra", "ogleden sonra", "ikindi", "ikindi vakti", "afternoon" -> "öğleden sonra"

            "akşam", "aksam", "akşamüstü", "aksamustu", "akşam üzeri", "aksam uzeri",
            "günbatımı", "gunbatimi", "gün batımı", "gun batimi", "akşam karanlığı",
            "evening", "sunset", "dusk" -> "akşam"

            "gece", "gece vakti", "gece geç saat", "gece gec saat", "night" -> "gece"

            "gece yarısı", "gece yarisi", "geceyarısı", "geceyarisi",
            "sabaha karşı", "sabaha karsi", "midnight", "late night" -> "gece yarısı"

            else -> if (lower in VALID_SCENE_TIMES) lower else null
        }
    }

    fun prettySceneTime(raw: String?): String {
        return when (validateSceneTime(raw)) {
            "sabah" -> "Sabah"
            "öğle" -> "Öğle"
            "öğleden sonra" -> "Öğleden Sonra"
            "akşam" -> "Akşam"
            "gece" -> "Gece"
            "gece yarısı" -> "Gece Yarısı"
            else -> raw?.trim().orEmpty()
        }
    }

    fun sceneTimeIndex(raw: String?): Int {
        val normalized = validateSceneTime(raw) ?: return -1
        return SCENE_TIME_ORDER.indexOf(normalized)
    }

    fun formatStoryCalendarDateTurkish(rawDateStr: String): String {
        val trimmed = rawDateStr.trim()
        if (trimmed.isBlank()) return ""
        val parsed = parseStrictIsoUtcDate(trimmed) ?: return trimmed
        val cal = Calendar.getInstance(UTC_TZ).apply { time = parsed }
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val monthIdx = cal.get(Calendar.MONTH).coerceIn(0, 11)
        val year = cal.get(Calendar.YEAR)
        val dowIdx = (cal.get(Calendar.DAY_OF_WEEK) - 1).coerceIn(0, 6)
        return "$day ${TURKISH_MONTH_NAMES[monthIdx]} $year, ${TURKISH_WEEKDAY_NAMES[dowIdx]}"
    }

    fun nextSceneTimeSlot(currentSceneTime: String?): Pair<String, Int>? {
        val normalized = validateSceneTime(currentSceneTime) ?: return null
        val idx = SCENE_TIME_ORDER.indexOf(normalized)
        if (idx < 0) return null
        val nextIdx = (idx + 1) % SCENE_TIME_ORDER.size
        val dayRollover = if (nextIdx == 0) 1 else 0
        return SCENE_TIME_ORDER[nextIdx] to dayRollover
    }

    fun advanceSceneTimeByHours(currentSceneTime: String?, hours: Int): StoryTimeJumpResult {
        val safeHours = hours.coerceIn(0, MAX_DAYS_PER_JUMP * 24)
        if (safeHours <= 0) return StoryTimeJumpResult()
        val fullDays = safeHours / 24
        val remHours = safeHours % 24
        val slotsToAdvance = if (remHours <= 0) 0 else ((remHours + 2) / 4).coerceAtLeast(1)
        if (slotsToAdvance == 0) {
            return StoryTimeJumpResult(daysToAdvance = fullDays, newSceneTime = null)
        }
        val curIdx = sceneTimeIndex(currentSceneTime)
        if (curIdx < 0) {
            return StoryTimeJumpResult(daysToAdvance = fullDays, newSceneTime = null)
        }
        val rawNext = curIdx + slotsToAdvance
        val rolloverDays = rawNext / SCENE_TIME_ORDER.size
        val nextSlot = SCENE_TIME_ORDER[rawNext % SCENE_TIME_ORDER.size]
        return StoryTimeJumpResult(
            daysToAdvance = clamp(fullDays + rolloverDays),
            newSceneTime = nextSlot
        )
    }

    fun shouldAutoRolloverDay(currentSceneTime: String?, targetSceneTime: String?): Boolean {
        val cur = validateSceneTime(currentSceneTime) ?: return false
        val target = validateSceneTime(targetSceneTime) ?: return false
        return (cur == "gece" || cur == "gece yarısı") && target == "sabah"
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

    fun isValidIsoCalendarDate(dateStr: String): Boolean =
        parseStrictIsoUtcDate(dateStr) != null

    /**
     * ISO yyyy-MM-dd tarihini pozitif veya negatif gün farkıyla kaydırır.
     * Geçersiz veya boş tarihlerde boş string döner.
     */
    fun shiftIsoCalendarDate(dateStr: String, deltaDays: Int): String {
        val parsed = parseStrictIsoUtcDate(dateStr) ?: return ""
        if (deltaDays == 0) return formatIsoUtcDate(parsed)
        val cal = Calendar.getInstance(UTC_TZ).apply {
            time = parsed
            add(Calendar.DAY_OF_MONTH, deltaDays.coerceIn(-36500, 36500))
        }
        return formatIsoUtcDate(cal.time)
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

    private val FUTURE_PROMISE_REGEX = Regex(
        """${WB_L}(yarın|yarin|haftaya|hafta\s*ya|gelecek\s+(?:ay|hafta|yıl|yil)|(?:buluşalım|gideriz|ararım|konuşuruz|görüşürüz|yapacağız|gideceğiz|edeceğiz|bakarız|kalırız|uyuruz|gelirim|geliriz|yaparız|yaparım|edeceğim|gideceğim|geleceğim))$WB_R"""
    )
    private val FUTURE_INTENT_SUFFIX_REGEX = Regex(
        """(?i)[a-zçğıöşü]{3,}(?:alım|elim|arız|eriz|arım|erim|acağız|eceğiz|acağım|eceğim|ırız|iriz|uruz|ürüz|ırım|irim|urum|ürüm)$WB_R"""
    )
    private val FORWARD_ANCHOR_REGEX = Regex("""${WB_L}(?:sonra|geçti|gecti|ardından|aradan|uyandığında|doğduğunda|atlatıp)$WB_R""")
    private val RETROSPECTIVE_PAST_REGEX = Regex(
        """${WB_L}(?:(?:$NUM_EXPR|yıllar|yillar|aylar|haftalar|günler|gunler)\s+(?:y[ıi]l|ay|hafta|g[üu]n)\s+[öo]nce|(?:yıllar|yillar|aylar|haftalar|günler|gunler)\s+[öo]nce|ge[çc]en\s+(?:y[ıi]l|ay|hafta|sen[e]|yaz|k[ıi][şs])|d[üu]n\s+gece|[çc]ocukken|gen[çc]ken|eskiden|bir\s+zamanlar|ge[çc]mi[şs]te|hat[ıi]rl[ıi]yorum|hat[ıi]rlad[ıi]|an[ıi]msad[ıi]|o\s+g[üu]n|r[üu]yas[ıi]nda)$WB_R"""
    )
    private val EXPLICIT_FORWARD_SKIP_ANCHOR_REGEX = Regex("""${WB_L}(?:aradan|günler\s+sonra|haftalar\s+sonra|aylar\s+sonra|yıllar\s+sonra)$WB_R""")
    private val HOUR_MIN_REGEX = Regex(
        """${WB_L}(?:(?:birkaç|birkac|bir|iki|üç|uc|yarım|yarim|\d+)\s+(?:saat|dakika|dk)\s*(?:sonra|geçti|gecti|ardından)|saatler\s+(?:geçtikten\s+sonra|sonra|geçti))$WB_R"""
    )
    private val SCENE_SHIFT_REGEX = Regex(
        """${WB_L}(öğleden\s+sonra|ogleden\s+sonra|ikindi(?:\s+vakti)?|öğle(?:\s+vakti|\s+saatlerinde)?|oglen|akşamüstü|akşama\s+doğru|akşam\s+(?:oldu|olduğunda)|aksam\s+(?:oldu|oldugunda)|akşam\s+karanlığı|hava\s+karardığında|hava\s+karardı|güneş\s+batarken|güneş\s+ufukta\s+(?:kaybol|bat)|gece\s+yarısı|gece\s+yarısında|gece\s+(?:oldu|çöktüğünde|ilerlediğinde)|sabah\s+(?:oldu|olduğunda)|sabahın\s+ilk\s+(?:ışıkları|ışığında)|sabaha\s+karşı|gün\s+ağarırken)$WB_R"""
    )
    private val DURATION_UNIT_PRESENCE_REGEX = Regex(
        """${WB_L}(?:\d+|bir|iki|üç|dört|beş|altı|yedi|sekiz|dokuz|on)\s+(?:g[üu]n|hafta|ay|y[ıi]l)$WB_R"""
    )
    private val LARGE_TIME_UNIT_REGEX = Regex(
        """${WB_L}(?:y[ıi]l(?:lar|d[ıi]r|da|l[ıi]k)?|ay(?:lar|d[ıi]r|da|l[ıi]k)?|hafta(?:lar|d[ıi]r|da|l[ıi]k)?)$WB_R"""
    )
    private val BACKWARD_META_COMMAND_REGEX = Regex(
        """${WB_L}(?:(?:\d+|bir|iki|üç|dört|beş)\s*(?:saat|g[üu]n|dakika)\s+[öo]ncesine\s+(?:d[öo]n|git|sar)|zaman[ıi]\s+geri\s*(?:sar|al)|vakti\s+geri\s*(?:al|sar)|geriye\s+sar)$WB_R"""
    )
    private val LITERARY_TIME_CUE_REGEX = Regex(
        """${WB_L}(?:sabah|öğle|ogle|öğlen|oglen|ikindi|akşam|aksam|gece|şafak|safak|güneş|gunes|ufuk|sokak\s+lamba|kahvaltı|kahvalti|uyand[ıi]|uykudan|ertesi|sonraki\s+gün|günler|hafta|aylar|yıllar|saatler|karard[ıi]|ağar[ıi]rken|batarken|doğarken|doğduğunda)$WB_R"""
    )
    private val ERTESI_SABAH_REGEX = Regex(
        """${WB_L}(?:ertesi\s+sabah|bir\s+sonraki\s+sabah|sabah\s+uyand[ıi](?:ğında|klarında|m|n)|sabah\s+gözlerini\s+açtığında|sabah\s+güneş\s+doğduğunda|geceyi\s+atlatıp\s+sabah)$WB_R"""
    )
    private val ERTESI_AKSAM_REGEX = Regex("""${WB_L}ertesi\s+ak[şs]am$WB_R""")
    private val ERTESI_GECE_REGEX = Regex("""${WB_L}ertesi\s+gece$WB_R""")
    private val ERTESI_GUN_REGEX = Regex("""${WB_L}(?:ertesi\s+g[üu]n|bir\s+sonraki\s+g[üu]n|sonraki\s+g[üu]n)$WB_R""")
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

    fun parseStoryTimeJump(text: String, currentSceneTime: String = ""): StoryTimeJumpResult {
        if (text.isBlank()) return StoryTimeJumpResult()

        // Tırnak içi diyalog ve OOC parantezleri çıkar
        val stripped = text
            .replace(QUOTE_DQ_REGEX, " ")
            .replace(QUOTE_GUILLEMET_REGEX, " ")
            .replace(PAREN_REGEX, " ")
            .replace(BRACKET_REGEX, " ")
        val lower = stripped.lowercase(TR_LOCALE).trim()
        if (lower.isBlank()) return StoryTimeJumpResult()

        // --- 1. Kesinlikle ATLAma olmayan söz/plan ifadeleri (Future-Promise Guard) ---
        val hasStageNarration = text.contains('*')
        val looksLikeFuturePromise = (FUTURE_PROMISE_REGEX.containsMatchIn(lower) ||
            (!hasStageNarration && FUTURE_INTENT_SUFFIX_REGEX.containsMatchIn(lower))) &&
            !FORWARD_ANCHOR_REGEX.containsMatchIn(lower)
        if (looksLikeFuturePromise) {
            return StoryTimeJumpResult()
        }

        // Retrospective past-reference guard (Flashback Guard)
        val isRetrospectiveFlashback = RETROSPECTIVE_PAST_REGEX.containsMatchIn(lower) &&
            !EXPLICIT_FORWARD_SKIP_ANCHOR_REGEX.containsMatchIn(lower)

        fun withRollover(days: Int, scene: String?): StoryTimeJumpResult {
            val rolloverDays = if (days == 0 && shouldAutoRolloverDay(currentSceneTime, scene)) 1 else days
            return StoryTimeJumpResult(daysToAdvance = rolloverDays, newSceneTime = scene)
        }

        // --- 2. Sadece saat bağlamı (gün artmaz, sceneTime güncellenir; gece -> sabah otomatik +1 gün) ---
        if (HOUR_MIN_REGEX.containsMatchIn(lower) && !isRetrospectiveFlashback) {
            val scene = detectSceneFromContext(lower) ?: nextSceneTimeSlot(currentSceneTime)?.first
            return withRollover(0, scene)
        }

        // Sahne geçişi ifadeleri
        val sceneShiftMatch = SCENE_SHIFT_REGEX.find(lower)
        if (sceneShiftMatch != null &&
            !isRetrospectiveFlashback &&
            !DURATION_UNIT_PRESENCE_REGEX.containsMatchIn(lower)) {
            val sceneWord = sceneShiftMatch.value
            val scene = when {
                sceneWord.contains("öğleden sonra") || sceneWord.contains("ogleden sonra") || sceneWord.contains("ikindi") -> "öğleden sonra"
                sceneWord.contains("öğle") || sceneWord.contains("oglen") -> "öğle"
                sceneWord.contains("gece yarısı") || sceneWord.contains("sabaha karşı") -> "gece yarısı"
                sceneWord.contains("gece") -> "gece"
                sceneWord.contains("sabah") || sceneWord.contains("ağarırken") -> "sabah"
                else -> "akşam"
            }
            return withRollover(0, scene)
        }

        // --- 3. "ertesi sabah" / "ertesi akşam" / "ertesi gece" / "ertesi gün" / "sabah uyandığında" → 1 gün ---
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
                val scene = detectSceneFromContext(lower)
                return StoryTimeJumpResult(daysToAdvance = 1, newSceneTime = scene)
            }
        }

        // --- 4. Gün atlamaları — Unicode kelime sınırlı, ZORUNLU atlama fiili ve Flashback korumalı ---
        if (!isRetrospectiveFlashback) {
            YEAR_JUMP_PATTERN.find(lower)?.let { m ->
                val num = parseTurkishNumber(m.groupValues[1]) ?: return@let
                if (num.exactValue <= 0.0) return@let
                val days = clamp((num.exactValue * 365.0).roundToInt())
                return StoryTimeJumpResult(daysToAdvance = days, newSceneTime = null)
            }

            MONTH_JUMP_PATTERN.find(lower)?.let { m ->
                val num = parseTurkishNumber(m.groupValues[1]) ?: return@let
                if (num.exactValue <= 0.0) return@let
                val days = clamp((num.exactValue * 30.0).roundToInt())
                return StoryTimeJumpResult(daysToAdvance = days, newSceneTime = null)
            }

            WEEK_JUMP_PATTERN.find(lower)?.let { m ->
                val num = parseTurkishNumber(m.groupValues[1]) ?: return@let
                if (num.exactValue <= 0.0) return@let
                val days = clamp((num.exactValue * 7.0).roundToInt())
                return StoryTimeJumpResult(daysToAdvance = days, newSceneTime = null)
            }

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
            lower.contains("gece yarısı") || lower.contains("gece yarisi") || lower.contains("sabaha karşı") -> "gece yarısı"
            lower.contains("öğleden sonra") || lower.contains("ogleden sonra") || lower.contains("ikindi") -> "öğleden sonra"
            lower.contains("sabah") || lower.contains("gün ağarırken") -> "sabah"
            lower.contains("öğle") || lower.contains("oglen") -> "öğle"
            lower.contains("akşam") || lower.contains("aksam") || lower.contains("güneş batarken") || lower.contains("hava karard") -> "akşam"
            lower.contains("gece") -> "gece"
            else -> null
        }
    }

    fun isExplicitBackwardMetaCommand(userText: String): Boolean {
        if (userText.isBlank()) return false
        val lower = userText.lowercase(TR_LOCALE).replace("\u0307", "").trim()
        return BACKWARD_META_COMMAND_REGEX.containsMatchIn(lower)
    }

    fun hasExplicitLargeTimeUnit(text: String): Boolean {
        if (text.isBlank()) return false
        val lower = text.lowercase(TR_LOCALE).replace("\u0307", "")
        return LARGE_TIME_UNIT_REGEX.containsMatchIn(lower)
    }

    fun containsPotentialTimeCue(text: String): Boolean {
        if (text.isBlank()) return false
        val lower = text.lowercase(TR_LOCALE).replace("\u0307", "")
        return LITERARY_TIME_CUE_REGEX.containsMatchIn(lower)
    }

    private fun hasExplicitForwardNarrativeAnchor(text: String): Boolean {
        if (text.isBlank()) return false
        val stripped = text
            .replace(QUOTE_DQ_REGEX, " ")
            .replace(QUOTE_GUILLEMET_REGEX, " ")
            .replace(PAREN_REGEX, " ")
            .replace(BRACKET_REGEX, " ")
        val lower = stripped.lowercase(TR_LOCALE).replace("\u0307", "").trim()
        if (lower.isBlank()) return false
        return ERTESI_SABAH_REGEX.containsMatchIn(lower) ||
            ERTESI_AKSAM_REGEX.containsMatchIn(lower) ||
            ERTESI_GECE_REGEX.containsMatchIn(lower) ||
            ERTESI_GUN_REGEX.containsMatchIn(lower) ||
            EXPLICIT_FORWARD_SKIP_ANCHOR_REGEX.containsMatchIn(lower) ||
            SCENE_SHIFT_REGEX.containsMatchIn(lower) ||
            HOUR_MIN_REGEX.containsMatchIn(lower) ||
            DAY_JUMP_PATTERN.containsMatchIn(lower) ||
            WEEK_JUMP_PATTERN.containsMatchIn(lower) ||
            MONTH_JUMP_PATTERN.containsMatchIn(lower) ||
            YEAR_JUMP_PATTERN.containsMatchIn(lower)
    }

    /**
     * Yerel Flashback / Gelecek Planı Negatif Filtresi:
     * Açık bir ileri anlatı geçişi olmadan yalnızca geçmiş anı (flashback) veya henüz
     * gerçekleşmemiş gelecek sözü/planı taşıyan turlarda AI kaynaklı yanlış pozitif
     * sıçramaları frenler.
     */
    fun isLikelyFlashbackOrFuturePlan(text: String): Boolean {
        if (text.isBlank()) return false
        if (hasExplicitForwardNarrativeAnchor(text)) return false
        val cleaned = com.example.util.ResponseSanitizer.stripAllInternalProtocolBlocks(text)
            .replace(STATE_JSON_STRIP_REGEX, " ")
            .replace(DOUBLE_BRACKET_STRIP_REGEX, " ")
        val lowerFull = cleaned.lowercase(TR_LOCALE).replace("\u0307", "").trim()
        if (lowerFull.isBlank()) return false

        val hasFlashbackCue = RETROSPECTIVE_PAST_REGEX.containsMatchIn(lowerFull) &&
            !EXPLICIT_FORWARD_SKIP_ANCHOR_REGEX.containsMatchIn(lowerFull)
        if (hasFlashbackCue) return true

        val stripped = cleaned
            .replace(QUOTE_DQ_REGEX, " ")
            .replace(QUOTE_GUILLEMET_REGEX, " ")
            .replace(PAREN_REGEX, " ")
            .replace(BRACKET_REGEX, " ")
            .lowercase(TR_LOCALE)
            .replace("\u0307", "")
            .trim()
        val hasFuturePlan = (FUTURE_PROMISE_REGEX.containsMatchIn(lowerFull) ||
            (stripped.isNotBlank() && !cleaned.contains('*') && FUTURE_INTENT_SUFFIX_REGEX.containsMatchIn(stripped))) &&
            !FORWARD_ANCHOR_REGEX.containsMatchIn(stripped)
        return hasFuturePlan
    }

    /**
     * Katman 1 / 2 / 3 ortak güvenlik kelepçesi (Sanity Clamp) ve mantık doğrulayıcısı:
     * 1. `aiMarkedFlashbackOrPlan == true` ise sıfırlar.
     * 2. Negatif gün değerlerini yok sayar.
     * 3. Metinde açıkça yıl/ay/hafta geçmiyorsa tek turda `days_passed > 7` değerini 7'ye kırpar.
     * 4. AI çıktılarında yerel flashback/plan negatif filtresi açık geçmiş/plan yakalarsa frenler.
     * 5. `Gece` / `Gece Yarısı` -> `Sabah` geçişinde otomatik `+1` gün devri uygular.
     * 6. Kullanıcı açık meta geriye sarma komutu vermedikçe aynı gün içinde vaktin geriye gitmesini engeller.
     */
    fun validateAndClampTimeAdvance(
        daysPassed: Int,
        rawNewSceneTime: String?,
        currentSceneTime: String,
        turnCombinedText: String = "",
        userMessageText: String = "",
        isFromAi: Boolean = true,
        aiMarkedFlashbackOrPlan: Boolean = false
    ): StoryTimeJumpResult {
        if (aiMarkedFlashbackOrPlan) return StoryTimeJumpResult()

        var days = daysPassed.coerceAtLeast(0)
        var targetScene = validateSceneTime(rawNewSceneTime)
        if (days == 0 && targetScene == null) return StoryTimeJumpResult()

        if (isFromAi && turnCombinedText.isNotBlank() && isLikelyFlashbackOrFuturePlan(turnCombinedText)) {
            return StoryTimeJumpResult()
        }

        if (days > MAX_UNANCHORED_AI_DAYS && !hasExplicitLargeTimeUnit(turnCombinedText)) {
            days = MAX_UNANCHORED_AI_DAYS
        }
        days = clamp(days)

        val curNorm = validateSceneTime(currentSceneTime)
        if (days == 0 && targetScene != null && curNorm != null) {
            if (shouldAutoRolloverDay(curNorm, targetScene)) {
                days = 1
            } else if (targetScene == curNorm) {
                targetScene = null
            } else {
                val curIdx = sceneTimeIndex(curNorm)
                val targetIdx = sceneTimeIndex(targetScene)
                if (curIdx >= 0 && targetIdx >= 0 && targetIdx < curIdx && !isExplicitBackwardMetaCommand(userMessageText)) {
                    targetScene = null
                }
            }
        }

        if (days == 0 && targetScene == null) return StoryTimeJumpResult()
        return StoryTimeJumpResult(daysToAdvance = days, newSceneTime = targetScene)
    }

    /**
     * Katman 2 — Birleşik Utility AI JSON yanıtındaki opsiyonel `"time_update"` nesnesini ayrıştırır.
     */
    fun parseUtilityTimeUpdateJson(rootObj: JSONObject): HybridTimeUpdate? {
        val tu = rootObj.optJSONObject("time_update") ?: return null
        val changed = tu.optBoolean("changed", false)
        val isFlashbackOrPlan = tu.optBoolean("is_flashback_or_plan", false) ||
            tu.optBoolean("is_flashback", false)
        val rawDays = when {
            tu.has("days_passed") && !tu.isNull("days_passed") -> tu.optInt("days_passed", 0)
            tu.has("days") && !tu.isNull("days") -> tu.optInt("days", 0)
            tu.has("skip_days") && !tu.isNull("skip_days") -> tu.optInt("skip_days", 0)
            else -> 0
        }.coerceAtLeast(0)
        val rawScene = safeOptString(tu, "new_scene_time").ifBlank { safeOptString(tu, "scene_time") }
        val validatedScene = validateSceneTime(rawScene)
        val reason = safeOptString(tu, "reason").take(180)
        return HybridTimeUpdate(
            changed = changed && !isFlashbackOrPlan,
            daysPassed = if (isFlashbackOrPlan) 0 else rawDays,
            newSceneTime = if (isFlashbackOrPlan) null else validatedScene,
            reason = reason,
            isFlashbackOrPlan = isFlashbackOrPlan
        )
    }

    private fun parseOptionalPositiveInt(raw: Any?): Int {
        return when (raw) {
            null, JSONObject.NULL -> 0
            is Number -> {
                val d = raw.toDouble()
                if (d.isFinite() && d > 0.0) d.toInt() else 0
            }
            is String -> raw.trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
            else -> 0
        }
    }

    /**
     * System #15 / Faz 4 + Hibrit 3 Katmanlı Zaman Algısı:
     * Öncelik: STATE_JSON `skip` / `skip_days` / `skip_hours` / `scene_time` → (opsiyonel) yerel anlatı yedeği.
     * `gece` / `gece yarısı` -> `sabah` geçişinde otomatik +1 gün devri uygular ve güvenlik kelepçesinden geçirir.
     */
    fun parseHybridSkip(
        rawSkipJson: Any? = null,
        legacyStorySkipObj: JSONObject? = null,
        narrativeText: String = "",
        rawSceneTimeJson: Any? = null,
        currentSceneTime: String = "",
        rawSkipDaysJson: Any? = null,
        rawSkipHoursJson: Any? = null,
        userMessageText: String = "",
        allowNarrativeFallback: Boolean = true
    ): StoryTimeJumpResult {
        var daysToSkip = 0
        var newSceneTime: String? = null
        val combinedTurnText = buildString {
            if (userMessageText.isNotBlank()) appendLine(userMessageText)
            if (narrativeText.isNotBlank()) append(narrativeText)
        }

        // Explicit STATE_JSON "scene_time" field
        if (rawSceneTimeJson is String && rawSceneTimeJson.isNotBlank()) {
            newSceneTime = validateSceneTime(rawSceneTimeJson)
        }

        // Explicit STATE_JSON "skip_days" field
        val explicitSkipDays = parseOptionalPositiveInt(rawSkipDaysJson)
        if (explicitSkipDays > 0) {
            daysToSkip = explicitSkipDays.coerceIn(0, MAX_DAYS_PER_JUMP)
        }

        // Explicit STATE_JSON "skip_hours" field
        val explicitSkipHours = parseOptionalPositiveInt(rawSkipHoursJson)
        if (explicitSkipHours > 0) {
            val hourJump = advanceSceneTimeByHours(newSceneTime ?: currentSceneTime, explicitSkipHours)
            daysToSkip = clamp(daysToSkip + hourJump.daysToAdvance)
            if (newSceneTime == null && hourJump.newSceneTime != null) {
                newSceneTime = hourJump.newSceneTime
            }
        }

        // Channel 1a: Compact "skip" (safely ignoring JSONObject.NULL / literal "null")
        when (rawSkipJson) {
            null, JSONObject.NULL -> {}
            is Number -> {
                val d = rawSkipJson.toDouble()
                if (d.isFinite() && d > 0.0) {
                    daysToSkip = maxOf(daysToSkip, d.toInt().coerceIn(0, MAX_DAYS_PER_JUMP))
                }
            }
            is String -> {
                val trimmed = rawSkipJson.trim()
                if (trimmed.isNotBlank() && !trimmed.equals("null", ignoreCase = true)) {
                    if (trimmed.contains("->")) {
                        val targetPart = trimmed.substringAfterLast("->").trim()
                        newSceneTime = validateSceneTime(targetPart) ?: newSceneTime
                        val parsedJump = parseStoryTimeJump(trimmed, currentSceneTime)
                        daysToSkip = maxOf(daysToSkip, parsedJump.daysToAdvance)
                    } else {
                        val asInt = trimmed.toIntOrNull()
                        if (asInt != null && asInt > 0) {
                            daysToSkip = maxOf(daysToSkip, asInt.coerceIn(0, MAX_DAYS_PER_JUMP))
                        } else {
                            val directScene = validateSceneTime(trimmed)
                            if (directScene != null) {
                                newSceneTime = newSceneTime ?: directScene
                            } else {
                                val parsedJump = parseStoryTimeJump(trimmed, currentSceneTime)
                                daysToSkip = maxOf(daysToSkip, parsedJump.daysToAdvance)
                                newSceneTime = newSceneTime ?: parsedJump.newSceneTime ?: validateSceneTime(trimmed)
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
            val parsedFromAmount = if (amountStr.isNotBlank()) parseStoryTimeJump(amountStr, currentSceneTime) else StoryTimeJumpResult()
            daysToSkip = if (daysFromJson > 0) daysFromJson.coerceIn(0, MAX_DAYS_PER_JUMP) else parsedFromAmount.daysToAdvance
            newSceneTime = validateSceneTime(safeOptString(legacyStorySkipObj, "scene_time")) ?: parsedFromAmount.newSceneTime
        }

        if (daysToSkip > 0 || newSceneTime != null) {
            return validateAndClampTimeAdvance(
                daysPassed = daysToSkip,
                rawNewSceneTime = newSceneTime,
                currentSceneTime = currentSceneTime,
                turnCombinedText = combinedTurnText,
                userMessageText = userMessageText,
                isFromAi = true
            )
        }

        // Channel 3: Safe non-quoted narrative fallback (excludes "..." dialogue, flashbacks & future promises)
        if (allowNarrativeFallback && narrativeText.isNotBlank()) {
            val cleanedNarrative = com.example.util.ResponseSanitizer.stripAllInternalProtocolBlocks(narrativeText)
                .replace(STATE_JSON_STRIP_REGEX, " ")
                .replace(DOUBLE_BRACKET_STRIP_REGEX, " ")
            val fallback = parseStoryTimeJump(cleanedNarrative, currentSceneTime)
            if (fallback.daysToAdvance > 0 || fallback.newSceneTime != null) {
                return validateAndClampTimeAdvance(
                    daysPassed = fallback.daysToAdvance,
                    rawNewSceneTime = fallback.newSceneTime,
                    currentSceneTime = currentSceneTime,
                    turnCombinedText = combinedTurnText,
                    userMessageText = userMessageText,
                    isFromAi = false
                )
            }
        }

        return StoryTimeJumpResult()
    }

    fun parseStoryTimeAdvance(
        rawSkipJson: Any? = null,
        legacyStorySkipObj: JSONObject? = null,
        rawSceneTimeJson: Any? = null,
        narrativeText: String = "",
        currentSceneTime: String = "",
        rawSkipDaysJson: Any? = null,
        rawSkipHoursJson: Any? = null,
        userMessageText: String = "",
        allowNarrativeFallback: Boolean = true
    ): StoryTimeJumpResult = parseHybridSkip(
        rawSkipJson = rawSkipJson,
        legacyStorySkipObj = legacyStorySkipObj,
        narrativeText = narrativeText,
        rawSceneTimeJson = rawSceneTimeJson,
        currentSceneTime = currentSceneTime,
        rawSkipDaysJson = rawSkipDaysJson,
        rawSkipHoursJson = rawSkipHoursJson,
        userMessageText = userMessageText,
        allowNarrativeFallback = allowNarrativeFallback
    )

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
        val prettySlot = if (validScene != null) prettySceneTime(validScene) else "Belirtilmedi"
        val formattedDate = if (hasExplicitStoryDate && storyCalendarDate.isNotBlank()) {
            formatStoryCalendarDateTurkish(storyCalendarDate)
        } else ""

        val parts = mutableListOf<String>()
        parts.add("Gün $storyDayCounter")
        if (formattedDate.isNotBlank()) {
            parts.add(formattedDate)
        }
        parts.add("Vakit: $prettySlot")
        if (currentAge > 0) {
            parts.add("Yaş: $currentAge")
        }

        val singleLine = parts.joinToString(" | ")

        return "\n[ZAMAN & TAKVİM GERÇEĞİ]\n" +
            "- Şu Anki Hikâye Zamanı: $singleLine\n" +
            "- Kural: Sahne betimlemelerini (ışık, hava, mekân kalabalığı, uyku/yemek düzeni) bu vakte uygun yaz.\n" +
            "- Sahne içinde belirgin bir zaman geçişi yaşanırsa [[STATE_JSON]] içinde \"scene_time\" (Sabah|Öğle|Öğleden Sonra|Akşam|Gece|Gece Yarısı) ve gerekirse \"skip\" bilgisini güncelle.\n"
    }
}
