package com.example.data.repository

import android.content.Context
import com.example.util.AppFeatureFlags
import com.squareup.moshi.Json
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * R8-safe DTO for Micro-AI (ExecutionMode.UTILITY) Cast Extraction & Validation.
 */
data class MicroAiCastMemberDto(
    @Json(name = "name") val name: String = "",
    @Json(name = "is_person") val isPerson: Boolean = true,
    @Json(name = "aliases") val aliases: List<String> = emptyList(),
    @Json(name = "role") val role: String = "Yan Karakter",
    @Json(name = "relation") val relation: String = "",
    @Json(name = "age") val age: Int? = null,
    @Json(name = "in_scene") val inScene: Boolean = true
)

data class MicroAiCastUpdateDto(
    @Json(name = "existing_name") val existingName: String = "",
    @Json(name = "full_name") val fullName: String = "",
    @Json(name = "aliases") val aliases: List<String> = emptyList(),
    @Json(name = "role") val role: String = "",
    @Json(name = "relation") val relation: String = "",
    @Json(name = "age") val age: Int? = null,
    @Json(name = "note") val note: String = ""
)

/**
 * R8-safe wrapper DTO for Micro-AI Cast Extraction JSON response.
 */
data class MicroAiCastResponse(
    @Json(name = "cast") val cast: List<MicroAiCastMemberDto> = emptyList(),
    @Json(name = "cast_updates") val castUpdates: List<MicroAiCastUpdateDto> = emptyList(),
    @Json(name = "rejected") val rejected: List<String> = emptyList()
)

data class CastExtractionResult(
    val members: List<MicroAiCastMemberDto>,
    val rejected: Set<String> = emptySet(),
    val usedMicroAi: Boolean = false,
    val castUpdates: List<MicroAiCastUpdateDto> = emptyList()
)

/**
 * Hybrid Cast Member Detection & Alias Resolution Engine (Sistem #16 — 10/10).
 *
 * Layer 1 (<1 ms local Turkish pre-filter & morphological stemmer):
 * - normalizeTurkishEntityName: "Leyla'nın", "Leyla'yla", "Leyla'ya" -> "Leyla"
 * - Title+Name, Kinship/Role+Name, Two-Word Full Name, Speech & Action cues
 * - Expanded Turkish blacklist (cities, landmarks, days, months, sentence-starter verbs/adverbs)
 * - Smart Micro-AI gate: shouldInvokeMicroAiCastExtraction() skips trivial short messages
 *
 * Layer 2 (Real Micro-AI / ExecutionMode.UTILITY validator, temperature=0.15, max_tokens=240):
 * - extractAndValidateCastWithMicroAi(): extracts indirect literary characters ("yaşlı saatçi Kadir")
 *   and filters false positives ("Galata", "Karanlık") with silent Layer 1 fallback on offline/error/off.
 * - filterActiveInSceneCastMembers(): strictly caps prompt injection to max 4 active in-scene characters.
 */
object CastDetectorEngine {

    private val TR_LOCALE = Locale.forLanguageTag("tr-TR")
    private const val ALIAS_PREFIX = "alias:"

    private val MULTI_SPACE_REGEX = Regex("""\s+""")
    private val LETTERS_ONLY_REGEX = Regex("""[^A-Za-zÇĞİÖŞÜçğıöşü]""")
    private val APOSTROPHE_REGEX = Regex("""['‘’`]""")
    private val BRACKET_REGEX = Regex("""\[.*?\]""")
    private val PAREN_REGEX = Regex("""\(.*?\)""")
    private val QUOTE_PUNCT_REGEX = Regex("""["«»“”*`_~]""")
    private val STRIP_DQ_REGEX = Regex(""""[^"]{0,400}"""")
    private val STRIP_GUILLEMET_REGEX = Regex("""«[^»]{0,400}»""")
    private val STRIP_PAREN_SHORT_REGEX = Regex("""\([^)]{0,200}\)""")
    private val STRIP_BRACKET_SHORT_REGEX = Regex("""\[[^\]]{0,200}\]""")
    private val JSON_FENCE_REGEX = Regex("""```(?:json)?\s*""", RegexOption.IGNORE_CASE)

    private fun safeOptString(obj: JSONObject, key: String, default: String = ""): String {
        if (!obj.has(key) || obj.isNull(key)) return default
        val v = obj.optString(key, "").trim()
        return if (v.isBlank() || v.equals("null", ignoreCase = true)) default else v
    }

    private fun safeOptArrayString(arr: JSONArray, index: Int): String {
        if (arr.isNull(index)) return ""
        val v = arr.optString(index, "").trim()
        return if (v.isBlank() || v.equals("null", ignoreCase = true)) "" else v
    }

    private fun trKey(raw: String): String {
        return raw.trim()
            .lowercase(TR_LOCALE)
            .replace('\u0307', ' ')
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
    }

    private val DEFAULT_FALLBACK_BLACKLIST = setOf(
        "bugün", "yarın", "dün", "sabah", "akşam", "gece", "gündüz", "şimdi", "sonra", "önce", "burada", "orada", "şurada",
        "burası", "orası", "şurası", "çünkü", "sadece", "oysa", "lakin", "fakat", "ayrıca", "özellikle", "nitekim", "ancak",
        "belki", "böyle", "şöyle", "öyle", "peki", "tamam", "pekala", "lütfen", "efendim", "kullanıcı", "karakter", "insan",
        "adam", "kadın", "çocuk", "genç", "yaşlı", "polis", "garson", "hoca", "öğretmen", "müşteri", "sürücü", "asker", "kral",
        "kraliçe", "prens", "prenses", "profesör", "amiral", "komutan", "yüzbaşı", "kaptan", "komiser", "doktor",
        "istanbul", "ankara", "izmir", "türkiye", "bursa", "antalya", "adana", "konya", "gaziantep", "trabzon", "eskişehir",
        "mersin", "galata", "beyoğlu", "taksim", "kadıköy", "beşiktaş", "üsküdar", "karaköy", "ortaköy", "nişantaşı", "boğaz",
        "boğaziçi", "kapadokya", "karadeniz", "akdeniz", "ege", "marmara", "anadolu", "avrupa", "asya", "londra", "paris",
        "roma", "berlin", "viyana", "atina", "kahire", "tokyo", "moskova", "kuzey", "güney", "doğu", "batı",
        "dünya", "güneş", "ay", "yıldız", "sokak", "cadde", "oda", "masa", "sandalye", "kapı", "pencere", "araba", "telefon",
        "kitap", "kalem", "kılıç", "bıçak", "kalkan", "ateş", "su", "toprak", "hava", "ruh", "ışık", "karanlık", "ağaç",
        "orman", "deniz", "göl", "nehir", "dağ", "taş", "kaya", "ev", "saray", "şato", "kule", "zindan", "okul", "hastane",
        "otel", "meyhane", "restoran", "kafe", "dükkan", "pazar", "şehir", "köy", "ülke", "krallık", "imparatorluk",
        "lonca", "birlik", "takım", "grup", "sürü", "ordu", "donanma", "meclis", "sessizlik", "yağmur", "rüzgar", "fırtına",
        "sis", "gölge", "şafak", "alacakaranlık", "mehtap", "kış", "yaz", "sonbahar", "ilkbahar",
        "pazartesi", "salı", "çarşamba", "perşembe", "cuma", "cumartesi",
        "ocak", "şubat", "mart", "nisan", "mayıs", "haziran", "temmuz", "ağustos", "eylül", "ekim", "kasım", "aralık",
        "evvel", "ahir", "üstelik", "sanki", "hatta", "madem", "meğer", "güya", "zira", "aksi",
        "yine", "yeniden", "hemen", "derhal", "biraz", "çok", "fazla", "az", "hiç", "tüm", "bütün", "her", "kendi", "biri",
        "diğeri", "başka", "hangi", "nasıl", "neden", "niçin", "nere", "nerede", "nereden", "nereye", "kim", "kime", "kimden",
        "kimi", "gözü", "gözleri", "sesi", "yüzü", "adımları", "elleri", "bakışı", "dudakları", "başını", "elini", "arkası",
        "zorba", "soğuk", "sıcak", "büyük", "küçük", "uzun", "kısa", "sessiz", "hızlı", "yavaş", "güçlü", "zayıf",
        "evet", "hayır", "işte", "galiba", "sanırım", "bence", "sence", "zaten", "aslında", "gerçekten", "sonunda",
        "baktı", "geldi", "gitti", "dedi", "sordu", "durdu", "kalktı", "oturdu", "yürüdü", "koştu", "döndü", "gülümsedi",
        "fısıldadı", "bağırdı", "sus", "bekle", "bak", "gel", "git", "dinle", "bırak", "yapma", "olmaz", "yeter",
        "merhaba", "selam", "günaydın", "teşekkürler", "affedersin", "pardon", "özür", "keşke", "acaba", "nihayet",
        "asla", "kesinlikle", "muhtemelen", "herhalde", "elbette", "tabii", "haydi", "hadi", "aman", "vay", "hey"
    )

    private val GENERIC_EXTRAS_BLACKLIST = setOf(
        "garson", "zorba", "zorba çocuk", "okul zorbası", "sınıf zorbası", "lise zorbası", "zorba öğrenci",
        "çocuk", "adam", "kadın", "genç", "yaşlı", "kız", "oğlan", "delikanlı", "polis", "polis memuru",
        "müşteri", "yoldan geçen", "şoför", "taksici", "nöbetçi", "bekçi", "güvenlik", "güvenlik görevlisi",
        "biri", "herkes", "hizmetli", "tezgahtar", "kasiyer", "barmen", "muhabir", "paparazzi", "serseri",
        "öğrenci", "lise öğrencisi", "sınıf arkadaşı", "okul arkadaşı", "taraftar", "hayran", "seyirci",
        "yabancı", "figüran", "kalabalık", "grup", "çete üyesi", "koruma", "görevli", "memur", "kurye",
        "bully", "school bully", "random bully", "jock", "student", "classmate", "waiter", "waitress",
        "bartender", "cashier", "guard", "security guard", "officer", "cop", "driver", "reporter",
        "stranger", "passerby", "bystander", "thug", "goon", "crowd", "extra", "npc", "kid", "boy", "girl",
        "guy", "man", "woman"
    )

    private val GENERIC_EXTRA_ADJECTIVES = setOf(
        "zorba", "kaba", "sinirli", "öfkeli", "uzun", "kısa", "iri", "şişman", "zayıf", "genç", "yaşlı",
        "küçük", "büyük", "yabancı", "tanımadık", "bilinmeyen", "isimsiz", "rastgele", "sıradan", "kötü",
        "alaycı", "küstah", "sarhoş", "serseri", "esmer", "sarışın", "kızıl", "maskeli", "silahlı",
        "okul", "sınıf", "lise", "koridor", "sokak", "mahalle", "bar", "kulüp", "restoran", "kafe",
        "angry", "rude", "tall", "big", "random", "unnamed", "unknown", "generic", "minor", "school",
        "high", "hallway", "drunk", "masked", "armed", "passing", "background"
    )

    private val GENERIC_EXTRA_NOUNS = setOf(
        "zorba", "zorbası", "çocuk", "çocuğu", "öğrenci", "öğrencisi", "arkadaş", "arkadaşı",
        "adam", "kadın", "kız", "oğlan", "genç", "delikanlı", "garson", "barmen", "kasiyer",
        "şoför", "taksici", "polis", "memur", "memuru", "güvenlik", "görevli", "görevlisi",
        "bekçi", "nöbetçi", "koruma", "hizmetli", "tezgahtar", "müşteri", "muhabir", "paparazzi",
        "taraftar", "hayran", "seyirci", "yabancı", "serseri", "haydut", "çete", "figüran", "kurye",
        "bully", "kid", "boy", "girl", "guy", "man", "woman", "student", "classmate", "jock",
        "waiter", "waitress", "bartender", "guard", "officer", "cop", "driver", "stranger",
        "thug", "goon", "extra", "npc", "reporter", "fan", "customer", "clerk"
    )

    private val MINOR_ROLE_KEYWORDS = setOf(
        "figüran", "arka plan", "geçici figüran", "isimsiz", "rastgele", "yoldan geçen",
        "background", "unnamed", "extra", "random extra", "minor extra"
    )

    private val ENGLISH_NON_NAME_BLACKLIST = setOf(
        "however", "suddenly", "chapter", "scene", "system", "morning", "evening", "night",
        "today", "tomorrow", "yesterday", "silence", "shadow", "voice", "door", "window",
        "room", "street", "city", "tower", "academy", "office", "hospital", "coffee", "rain",
        "maybe", "actually", "anyway", "nothing", "something", "someone", "everyone", "nobody",
        "finally", "quietly", "softly", "slowly", "really", "always", "never", "still", "already",
        "because", "although", "between", "through", "without", "assistant", "narrator", "character",
        "memory", "secret", "trust", "promise", "moment", "story", "world", "universe", "flashback",
        "epilogue", "prologue", "part", "section", "note", "update", "status", "mood", "emotion",
        "hello", "sorry", "please", "thanks", "thank", "welcome", "goodbye", "listen", "wait",
        "shield", "hydra", "avengers", "nevermore", "jericho", "manhattan", "brooklyn", "queens",
        "new york", "central park", "times square", "stark tower", "avengers tower"
    )

    private val NON_PERSON_SUFFIX_WORDS = setOf(
        // Turkish place, building, institution & organization suffixes
        "kulesi", "kule", "akademisi", "akademi", "lisesi", "üniversitesi", "hastanesi", "kliniği",
        "sokağı", "caddesi", "bulvarı", "meydanı", "köprüsü", "parkı", "bahçesi", "sarayı", "kalesi",
        "malikanesi", "malikânesi", "köşkü", "konağı", "sarnıcı", "konseyi", "teşkilatı", "örgütü",
        "birliği", "bakanlığı", "binası", "merkezi", "üssü", "laboratuvarı", "odası", "salonu",
        "mahzeni", "kripti", "ormanı", "dağı", "denizi", "nehri", "gölü", "adası", "körfezi",
        "limanı", "iskelesi", "istasyonu", "havaalanı", "oteli", "kafesi", "restoranı", "barı",
        "kulübü", "vakfı", "şirketi", "holdingi", "dairesi", "bölümü", "komitesi", "meclisi",
        "derneği", "imparatorluğu", "krallığı", "cumhuriyeti", "devleti", "eyaleti", "ilçesi",
        "mahallesi", "semti", "çarşısı", "pazarı", "tesisi", "protokolü", "programı", "projesi",
        "dosyası", "defteri", "kolyesi", "yüzüğü", "kılıcı", "taşı", "mührü", "nokta", "noktası",
        // English place, building & organization suffixes
        "tower", "academy", "hall", "park", "street", "avenue", "road", "boulevard", "building",
        "center", "centre", "base", "lab", "laboratory", "agency", "council", "order", "guild",
        "kingdom", "empire", "city", "town", "village", "island", "bridge", "hotel", "cafe",
        "station", "airport", "hospital", "school", "university", "college", "square", "plaza",
        "mansion", "castle", "palace", "room", "house", "corp", "corporation", "industries",
        "foundation", "institute", "protocol", "project", "program", "department", "division",
        "cistern", "fortress", "citadel", "sanctuary", "temple", "church", "cathedral", "library"
    )

    private val CAST_ROLE_EN_TO_TR: Map<String, String> = mapOf(
        "side character" to "Yan Karakter",
        "supporting character" to "Yan Karakter",
        "character" to "Yan Karakter",
        "friend" to "Arkadaş",
        "best friend" to "En Yakın Dost",
        "close friend" to "Yakın Dost",
        "ally" to "Müttefik",
        "enemy" to "Düşman",
        "rival" to "Rakip",
        "villain" to "Düşman",
        "antagonist" to "Rakip / Düşman",
        "stranger" to "Yabancı",
        "acquaintance" to "Tanıdık",
        "doctor" to "Doktor",
        "physician" to "Doktor",
        "healer" to "Şifacı",
        "nurse" to "Hemşire",
        "detective" to "Dedektif",
        "investigator" to "Müfettiş",
        "agent" to "Ajan",
        "spy" to "Casus",
        "captain" to "Kaptan",
        "commander" to "Komutan",
        "leader" to "Lider",
        "director" to "Direktör",
        "boss" to "Patron",
        "mentor" to "Akıl Hocası",
        "teacher" to "Öğretmen",
        "professor" to "Profesör",
        "headmaster" to "Müdür",
        "principal" to "Müdür",
        "partner" to "Ortak",
        "colleague" to "İş Arkadaşı",
        "neighbor" to "Komşu",
        "lover" to "Sevgili",
        "ex-lover" to "Eski Sevgili",
        "ex" to "Eski Sevgili",
        "spouse" to "Eş",
        "wife" to "Eş",
        "husband" to "Eş",
        "sibling" to "Kardeş",
        "brother" to "Erkek Kardeş",
        "sister" to "Kız Kardeş",
        "mother" to "Anne",
        "father" to "Baba",
        "guardian" to "Vasi",
        "caretaker" to "Bakıcı",
        "bodyguard" to "Koruma",
        "assistant" to "Yardımcı",
        "scientist" to "Bilim İnsanı",
        "engineer" to "Mühendis",
        "inventor" to "Mucit",
        "journalist" to "Gazeteci",
        "lawyer" to "Avukat",
        "merchant" to "Tüccar",
        "warrior" to "Savaşçı",
        "knight" to "Şövalye",
        "mage" to "Büyücü",
        "witch" to "Cadı",
        "prince" to "Prens",
        "princess" to "Prenses",
        "king" to "Kral",
        "queen" to "Kraliçe"
    )

    /**
     * Returns true when [candidateName] clearly refers to a place, building, organization,
     * institution, artifact, or English non-name token (e.g., "Galata Kulesi", "Nevermore Akademisi",
     * "Stark Tower", "Kurucular Konseyi", "Kör Nokta", "However").
     */
    fun isNonPersonPlaceOrOrganization(candidateName: String): Boolean {
        val clean = normalizeTurkishEntityName(candidateName).ifBlank { candidateName.trim() }
        if (clean.count { it.isLetter() } < 2) return true
        val lowerTr = trKey(clean)
        val lowerRoot = clean.lowercase(Locale.ROOT).replace(MULTI_SPACE_REGEX, " ").trim()
        if (lowerTr.length < 2) return true
        if (lowerTr in ENGLISH_NON_NAME_BLACKLIST || lowerRoot in ENGLISH_NON_NAME_BLACKLIST) return true
        if (lowerTr.any { it.isDigit() }) return true // e.g. "Denek 7-A", "Bölüm 3", "Kat 4"

        val tokensTr = lowerTr.split(" ").filter { it.isNotBlank() }
        val tokensRoot = lowerRoot.split(" ").filter { it.isNotBlank() }
        if (tokensTr.isEmpty() || tokensTr.size > 4) return true
        if (tokensTr.size == 1 && (
            tokensTr[0] in ENGLISH_NON_NAME_BLACKLIST ||
                tokensRoot[0] in ENGLISH_NON_NAME_BLACKLIST ||
                tokensTr[0] in NON_PERSON_SUFFIX_WORDS ||
                tokensRoot[0] in NON_PERSON_SUFFIX_WORDS
            )
        ) {
            return true
        }
        // Multi-word candidate ending in a place/building/org/artifact noun -> NOT a person!
        if (tokensTr.size >= 2 && (
            tokensTr.last() in NON_PERSON_SUFFIX_WORDS ||
                tokensTr.first() in NON_PERSON_SUFFIX_WORDS ||
                tokensRoot.last() in NON_PERSON_SUFFIX_WORDS ||
                tokensRoot.first() in NON_PERSON_SUFFIX_WORDS
            )
        ) {
            return true
        }
        // Pure abbreviation / acronym (e.g. "S.H.I.E.L.D.", "FBI", "CIA", "NATO")
        val lettersOnly = clean.replace(LETTERS_ONLY_REGEX, "")
        if (lettersOnly.length in 2..8 && lettersOnly.all { it.isUpperCase() } && clean.contains('.')) {
            return true
        }
        return false
    }

    /** Normalizes any leaked English cast role into crisp Turkish. */
    fun normalizeTurkishCastRole(rawRole: String, fallback: String = "Yan Karakter"): String {
        val clean = rawRole.trim().replace(MULTI_SPACE_REGEX, " ")
        if (clean.isBlank() || clean.equals("null", ignoreCase = true)) return fallback
        val low = clean.lowercase(Locale.ROOT)
        CAST_ROLE_EN_TO_TR[low]?.let { return it }
        if (TurkishLanguageGuard.isEnglishDominant(clean)) return fallback
        return clean.take(40)
    }

    /** Normalizes any leaked English cast relation into crisp Turkish. */
    fun normalizeTurkishCastRelation(rawRelation: String): String {
        val clean = rawRelation.trim().replace(MULTI_SPACE_REGEX, " ")
        if (clean.isBlank() || clean.equals("null", ignoreCase = true)) return ""
        val fromRel = TurkishLanguageGuard.normalizeTurkishRelation(clean)
        if (fromRel.isNotBlank()) return fromRel
        val low = clean.lowercase(Locale.ROOT)
        CAST_ROLE_EN_TO_TR[low]?.let { return it }
        return if (TurkishLanguageGuard.isEnglishDominant(clean)) "" else clean.take(40)
    }

    /**
     * Returns true when [candidateName] (or its [role]) represents an unnamed generic/background extra
     * such as "Zorba Çocuk", "Okul Zorbası", "Garson", "Sınıf Arkadaşı", "School Bully", etc.
     * Named story characters (e.g., "Gwen Stacy", "Flash Thompson", "Kadir") return false so the
     * cast list can organically grow as meaningful named characters enter the chat.
     */
    fun isGenericBackgroundExtra(candidateName: String, role: String = ""): Boolean {
        val clean = normalizeTurkishEntityName(candidateName).ifBlank { candidateName.trim() }
        val lowerTr = trKey(clean)
        val lowerRoot = clean.lowercase(Locale.ROOT).replace(MULTI_SPACE_REGEX, " ").trim()
        if (lowerTr.length < 2) return true
        if (lowerTr in GENERIC_EXTRAS_BLACKLIST || lowerRoot in GENERIC_EXTRAS_BLACKLIST) return true

        val roleLowerTr = trKey(role)
        val roleLowerRoot = role.trim().lowercase(Locale.ROOT)
        if (roleLowerTr.isNotBlank() && MINOR_ROLE_KEYWORDS.any { roleLowerTr.contains(it) || roleLowerRoot.contains(it) }) {
            return true
        }

        val tokensTr = lowerTr.split(" ").filter { it.isNotBlank() }
        val tokensRoot = lowerRoot.split(" ").filter { it.isNotBlank() }
        if (tokensTr.isEmpty()) return true

        fun isGenericToken(tokTr: String, tokRoot: String): Boolean =
            tokTr in GENERIC_EXTRAS_BLACKLIST || tokRoot in GENERIC_EXTRAS_BLACKLIST ||
                tokTr in GENERIC_EXTRA_ADJECTIVES || tokRoot in GENERIC_EXTRA_ADJECTIVES ||
                tokTr in GENERIC_EXTRA_NOUNS || tokRoot in GENERIC_EXTRA_NOUNS ||
                tokTr in DEFAULT_FALLBACK_BLACKLIST

        // Multi-word generic phrases like "zorba çocuk", "kaba lise öğrencisi", "angry school bully"
        val allGenericTokens = tokensTr.indices.all { i ->
            isGenericToken(tokensTr[i], tokensRoot.getOrElse(i) { tokensTr[i] })
        }
        val containsGenericNoun = tokensTr.indices.any { i ->
            val tTr = tokensTr[i]
            val tRoot = tokensRoot.getOrElse(i) { tTr }
            tTr in GENERIC_EXTRA_NOUNS || tRoot in GENERIC_EXTRA_NOUNS ||
                tTr in GENERIC_EXTRAS_BLACKLIST || tRoot in GENERIC_EXTRAS_BLACKLIST
        }
        if (allGenericTokens && containsGenericNoun) return true

        // Single-word generic archetype
        if (tokensTr.size == 1 && (
            tokensTr[0] in GENERIC_EXTRA_NOUNS || tokensRoot[0] in GENERIC_EXTRA_NOUNS ||
                tokensTr[0] in GENERIC_EXTRA_ADJECTIVES || tokensRoot[0] in GENERIC_EXTRA_ADJECTIVES
            )
        ) {
            return true
        }
        return false
    }

    private val HONORIFICS = listOf(
        "Bey", "Hanım", "Efendi", "Ağa", "Usta", "Abi", "Abla", "Komutan",
        "Kaptan", "Doktor", "Hazretleri", "Paşa", "Hoca", "Teyze", "Amca", "Dayı", "Yenge", "Dede", "Peder"
    )

    private val TITLES = listOf(
        "Bay", "Bayan", "Doktor", "Prof", "Profesör", "Dr.", "Komiser", "Başkomiser", "Yüzbaşı", "Kaptan", "Amiral",
        "Komutan", "Lord", "Prens", "Prenses", "Kral", "Kraliçe", "Usta", "Hoca", "Savaşçı",
        "Büyücü", "Şövalye", "Mimar", "Aziz", "Üstat", "Gözcü", "Dedektif", "Ajan", "Müfettiş",
        "Savcı", "Hâkim", "Teğmen", "Binbaşı", "Albay", "General", "Sultan", "Paşa", "Dük", "Kont",
        "Baron", "Barones", "Rahip", "Cadı", "Gölge", "Muhafız", "Hizmetkar", "Tüccar", "Eczacı", "Leydi",
        "Avukat", "Hemşire"
    )

    private val DIALOGUE_ACTION_VERBS = listOf(
        "dedi", "sordu", "fısıldadı", "bağırdı", "haykırdı", "mırıldandı",
        "yanıtladı", "ekledi", "güldü", "sırıttı", "iç geçirdi", "kaşlarını çattı",
        "omuz silkti", "seslendi", "atıldı", "cevap verdi"
    )

    private val KINSHIP_OR_ROLE_CUES = listOf(
        "kardeşim", "kardeşi", "abim", "abisi", "ablam", "ablası", "kuzenim", "kuzeni",
        "amcam", "amcası", "dayım", "dayısı", "teyzem", "teyzesi", "halam", "halası",
        "annem", "annesi", "babam", "babası", "dedem", "dedesi", "ninem", "ninesi",
        "arkadaşım", "arkadaşı", "dostum", "dostu", "komşum", "komşusu",
        "sevgilim", "sevgilisi", "eski sevgilim", "eski sevgilisi", "nişanlım", "nişanlısı",
        "eşim", "eşi", "patronum", "patronu", "ortağım", "ortağı", "saatçi", "terzi",
        "fırıncı", "avukat", "komiser", "doktor", "kaptan", "yardımcım", "yardımcısı"
    )

    @Volatile
    private var cachedBlacklist: Set<String>? = null
    private val blacklistLock = Any()

    fun getBlacklist(context: Context? = null): Set<String> {
        cachedBlacklist?.let { return it }
        if (context == null) return DEFAULT_FALLBACK_BLACKLIST

        return synchronized(blacklistLock) {
            cachedBlacklist?.let { return@synchronized it }
            try {
                val jsonStr = context.assets.open("cast_blacklist.json").bufferedReader().use { it.readText() }
                val arr = JSONArray(jsonStr)
                val set = mutableSetOf<String>()
                for (i in 0 until arr.length()) {
                    val item = trKey(safeOptArrayString(arr, i))
                    if (item.isNotBlank()) set.add(item)
                }
                val result = set + DEFAULT_FALLBACK_BLACKLIST
                cachedBlacklist = result
                result
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                DEFAULT_FALLBACK_BLACKLIST
            }
        }
    }

    fun addToBlacklist(context: Context? = null, name: String) {
        val clean = trKey(normalizeTurkishEntityName(name).ifBlank { name.trim() })
        if (clean.isBlank()) return
        synchronized(blacklistLock) {
            val current = getBlacklist(context)
            cachedBlacklist = current + clean + trKey(name)
        }
    }

    // Türkçe hâl/iyelik eklerinin listesi — apostrof sonrası parça için
    private val TURKISH_INFLECTION_SUFFIXES = setOf(
        "nın", "nin", "nun", "nün", "ın", "in", "un", "ün",
        "a", "e", "ya", "ye",
        "da", "de", "ta", "te",
        "dan", "den", "tan", "ten",
        "nda", "nde", "ndan", "nden",
        "yla", "yle", "la", "le",
        "ı", "i", "u", "ü", "yı", "yi", "yu", "yü",
        "m", "ım", "im", "um", "üm",
        "n", "s", "si", "sı", "su", "sü",
        "lar", "ler", "ları", "leri",
        "lara", "lere", "lardan", "lerden", "larda", "lerde",
        "ca", "ce", "ça", "çe"
    )

    private const val WB_L = """(?<![\p{L}\p{N}])"""
    private const val WB_R = """(?![\p{L}\p{N}])"""

    private val KINSHIP_CUE_REGEXES: List<Regex> = KINSHIP_OR_ROLE_CUES.map { cue ->
        Regex("""${WB_L}${Regex.escape(cue)}$WB_R""")
    }

    /**
     * Proper name stemmer: apostrof varsa Türkçe hal/iyelik eklerini doğrular ve soyar.
     * Örnek: "Leyla'nın" / "Leyla’yla" / "Leyla'ya" -> "Leyla", "Zar'thul" -> "Zar'thul".
     */
    fun stemTurkishProperName(rawName: String): String {
        val clean = rawName
            .trim()
            .removeSurrounding("\"")
            .removeSurrounding("«", "»")
            .removeSurrounding("“", "”")
            .trimEnd('.', ',', ';', ':', '!', '?')
            .trim()
        if (clean.isBlank()) return ""

        if (APOSTROPHE_REGEX.containsMatchIn(clean)) {
            // Support multi-word names where last token carries the suffix: "Aiden Blackwood'un" -> "Aiden Blackwood"
            val tokens = clean.split(MULTI_SPACE_REGEX).filter { it.isNotBlank() }
            if (tokens.size > 1 && APOSTROPHE_REGEX.containsMatchIn(tokens.last())) {
                val stemmedLast = stemSingleToken(tokens.last())
                return (tokens.dropLast(1) + stemmedLast).joinToString(" ").trim()
            }
            return stemSingleToken(clean)
        }
        return clean
    }

    private fun stemSingleToken(token: String): String {
        val parts = token.split(APOSTROPHE_REGEX, limit = 2)
        val base = parts[0].trim()
        val suffix = if (parts.size > 1) parts[1].trim().lowercase(TR_LOCALE) else ""
        return if (suffix in TURKISH_INFLECTION_SUFFIXES && base.length >= 2) base else token
    }

    /**
     * Canonical Turkish entity normalizer (Sistem #16):
     * Strips brackets/quotes, removes prefix titles & suffix honorifics, and stems Turkish
     * apostrophe case/possessive suffixes ("Leyla'nın", "Leyla'yla", "Leyla'ya" -> "Leyla").
     */
    fun normalizeTurkishEntityName(raw: String): String {
        val stripped = raw
            .replace(BRACKET_REGEX, " ")
            .replace(PAREN_REGEX, " ")
            .replace(QUOTE_PUNCT_REGEX, "")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
            .trimEnd('.', ',', ';', ':', '!', '?')
        if (stripped.isBlank() || stripped.equals("null", ignoreCase = true)) return ""
        val (canonical, _) = extractCanonicalNameAndRole(stripped)
        return stemTurkishProperName(canonical).replace(MULTI_SPACE_REGEX, " ").trim()
    }

    /**
     * Normalizes aliases such as "Doktor Kerem", "Kerem Bey", "Kerem" to root candidate name.
     */
    fun extractCanonicalNameAndRole(rawCandidate: String): Pair<String, String?> {
        val trimmed = rawCandidate.trim()
        val trimmedKey = trKey(trimmed)
        var roleFromTitle: String? = null

        for (title in TITLES) {
            val titleKey = trKey(title)
            if (trimmedKey.startsWith("$titleKey ") && trimmed.length > title.length) {
                val root = trimmed.substring(title.length).trim()
                roleFromTitle = when {
                    titleKey.contains("doktor") || titleKey.contains("dr.") -> "Doktor"
                    titleKey.contains("komutan") || titleKey.contains("kaptan") -> "Komutan"
                    titleKey.contains("komiser") -> "Komiser"
                    else -> title
                }
                return Pair(stemTurkishProperName(root), roleFromTitle)
            }
        }

        for (hon in HONORIFICS) {
            val honKey = trKey(hon)
            if (trimmedKey.endsWith(" $honKey") && trimmed.length > hon.length) {
                val root = trimmed.substring(0, trimmed.length - hon.length).trim()
                roleFromTitle = when (hon) {
                    "Doktor" -> "Doktor"
                    "Komutan", "Kaptan" -> "Komutan"
                    else -> null
                }
                return Pair(stemTurkishProperName(root), roleFromTitle)
            }
        }

        return Pair(stemTurkishProperName(trimmed), null)
    }

    data class CandidateScore(
        val isSignificant: Boolean,
        val role: String,
        val confidence: Int,
        val difficultyMultiplier: Double,
        val reason: String
    )

    enum class CastDecision { PROMOTE, BUFFER_PENDING, REJECT }

    data class NarrativeSignificanceResult(
        val score: Int,
        val decision: CastDecision,
        val hasDirectDialogue: Boolean,
        val hasUserAddress: Boolean,
        val hasRoleOrKinship: Boolean,
        val hasHighImpactPlot: Boolean,
        val isSimileOrDistantAnecdote: Boolean,
        val reason: String
    )

    private val UNNAMED_EXTRA_HARD_BLOCK = setOf(
        "garson", "taksici", "şoför", "sofor", "koruma", "bekçi", "bekci", "kasiyer",
        "hemşire", "hemsire", "polis", "asker", "müşteri", "musteri", "adam", "kadın", "kadin",
        "çocuk", "cocuk", "yaşlı adam", "yasli adam", "genç kız", "genc kiz", "sekreter",
        "yabancı", "yabanci", "zorba", "zorba çocuk", "öğrenci", "ogrenci", "güvenlik",
        "güvenlik görevlisi", "kapıcı", "resepsiyonist", "tezgahtar", "kurye", "barmen",
        "gardiyan", "maskeli saldırgan", "saldırgan", "konsey üyesi", "konsey uyesi",
        "ses", "gölge", "golge", "figür", "figur", "siluet", "kalabalık", "kalabalik",
        "nevermore", "ana malikane", "malikane", "üçüncü form", "ucuncu form", "kırmızı gözler", "kirmizi gozler",
        "sürücü", "driver", "waiter", "guard", "stranger", "customer", "man", "woman", "boy", "girl"
    )

    private val CELEBRITY_OR_HISTORICAL_SIMILE_NAMES = setOf(
        "einstein", "messi", "ronaldo", "newton", "tesla", "shakespeare", "napolyon",
        "mozart", "beethoven", "picasso", "davinci", "aristoteles", "platon", "sokrates",
        "batman", "superman", "spiderman", "sherlock", "joker", "voldemort", "darth",
        "thor", "zeus", "herkül", "kleopatra", "sezar", "machiavelli", "freud"
    )

    private val HIGH_IMPACT_PLOT_CUES = listOf(
        "kurtar", "ihanet", "sır", "yemin", "tehdit", "öldür", "yarala", "öptü", "sarıldı",
        "ağla", "itiraf", "anlaşma", "kavga", "barış", "yardım", "emanet", "saldır",
        "koru", "suçla", "aşık", "sevgili", "nişanlı", "evli", "düşman", "ortak", "patron",
        "kardeş", "anne", "baba", "kanıt", "dosya", "tuzak", "kaçır", "gizli"
    )

    private val DISTANT_ANECDOTE_CUES = listOf(
        "öyle derdi", "derdi", "anlatırdı", "bir zamanlar", "çocukken",
        "geçen yıl", "yıllar önce", "teyze de", "amca da", "komşu da"
    )

    /**
     * Anlatısal Önem Puanlayıcı (Faz 3.1):
     * 0..100 arası puan üretir:
     * - >= 55: PROMOTE (cast_members'a doğrudan al)
     * - 35..54: BUFFER_PENDING (ikinci kez geçince yükselt)
     * - < 35: REJECT (figüran, benzetme veya uzak anekdot)
     */
    fun scoreNarrativeSignificance(
        candidateName: String,
        fullTurnText: String,
        userQuery: String = "",
        appearanceCount: Int = 1,
        inferredRole: String = "Yan Karakter",
        priorPendingHits: Int = 0,
        context: Context? = null
    ): NarrativeSignificanceResult {
        val (canonical, titleRole) = extractCanonicalNameAndRole(candidateName)
        val clean = canonical.ifBlank { candidateName.trim() }
        val lower = trKey(clean)
        val rawLower = trKey(candidateName)
        val blacklist = getBlacklist(context)

        // Hard block: unnamed extras, places/orgs, blacklist
        if (clean.length < 2 ||
            lower in UNNAMED_EXTRA_HARD_BLOCK ||
            rawLower in UNNAMED_EXTRA_HARD_BLOCK ||
            isGenericBackgroundExtra(clean, inferredRole) ||
            isNonPersonPlaceOrOrganization(clean) ||
            blacklist.contains(lower)
        ) {
            return NarrativeSignificanceResult(
                score = 0,
                decision = CastDecision.REJECT,
                hasDirectDialogue = false,
                hasUserAddress = false,
                hasRoleOrKinship = false,
                hasHighImpactPlot = false,
                isSimileOrDistantAnecdote = false,
                reason = "İsimsiz figüran, mekan/kurum veya kara liste (-50)."
            )
        }

        val escapedClean = Regex.escape(lower)
        val lowerTurn = fullTurnText.lowercase(TR_LOCALE)
        val lowerUser = userQuery.lowercase(TR_LOCALE)

        // +35: Direct dialogue attribution or self-introduction
        val hasDirectDialogue = DIALOGUE_ACTION_VERBS.any { verb ->
            val v = Regex.escape(verb)
            Regex("""${WB_L}$escapedClean(?:['‘’`][a-zçğıöşü]+)?\s+$v$WB_R""").containsMatchIn(lowerTurn) ||
                Regex("""${WB_L}$v\s+$escapedClean$WB_R""").containsMatchIn(lowerTurn)
        } || Regex("""["»”]\s*,?\s*$escapedClean$WB_R""").containsMatchIn(lowerTurn) ||
            Regex("""${WB_L}(?:ben|adım|ismim)\s+$escapedClean$WB_R""").containsMatchIn(lowerTurn)

        // +30: Direct address or intro by the user
        val hasUserAddress = lowerUser.isNotBlank() &&
            Regex("""${WB_L}$escapedClean(?:['‘’`][a-zçğıöşü]+)?$WB_R""").containsMatchIn(lowerUser)

        // +25: Explicit role / kinship / title
        val hasExplicitRole = titleRole != null ||
            (inferredRole.isNotBlank() &&
                inferredRole != "Yan Karakter" &&
                inferredRole != "Sahnede Konuşan Karakter" &&
                inferredRole != "Sahnede Eyleme Geçen Karakter") ||
            KINSHIP_CUE_REGEXES.any { it.containsMatchIn(lowerTurn) && lowerTurn.contains(lower) }

        // +20: Multi-sentence / multi-turn recurrence
        val sentenceMentions = fullTurnText
            .split(Regex("""[.!?\n]+"""))
            .count { sent -> Regex("""${WB_L}$escapedClean(?:['‘’`][a-zçğıöşü]+)?$WB_R""").containsMatchIn(sent.lowercase(TR_LOCALE)) }
        val hasRecurrence = appearanceCount >= 2 || priorPendingHits >= 1 || sentenceMentions >= 2

        // +20: High-impact plot / emotional context in same sentence or nearby window
        val candidateSentences = fullTurnText
            .split(Regex("""[.!?\n]+"""))
            .filter { sent -> Regex("""${WB_L}$escapedClean(?:['‘’`][a-zçğıöşü]+)?$WB_R""").containsMatchIn(sent.lowercase(TR_LOCALE)) }
        val relevantSnippet = candidateSentences.joinToString(" ").lowercase(TR_LOCALE).ifBlank { lowerTurn }
        val hasHighImpactPlot = HIGH_IMPACT_PLOT_CUES.any { cue -> relevantSnippet.contains(cue) }

        // -40: Simile, celebrity metaphor, or distant non-active anecdote
        val isSimile = Regex(
            """(?:tıpkı|sanki|adeta|sanırsın)\s+$escapedClean$WB_R|${WB_L}$escapedClean(?:['‘’`][a-zçğıöşü]+)?(?:\s+\S+){0,2}\s+(?:gibi|kadar|misali)$WB_R"""
        ).containsMatchIn(relevantSnippet)
        val isCelebrityWithoutDialogue = !hasDirectDialogue && !hasUserAddress &&
            lower.split(MULTI_SPACE_REGEX).any { it in CELEBRITY_OR_HISTORICAL_SIMILE_NAMES }
        val isDistantAnecdote = !hasDirectDialogue && !hasUserAddress &&
            DISTANT_ANECDOTE_CUES.any { cue -> relevantSnippet.contains(cue) }
        val isSimileOrDistantAnecdote = isSimile || isCelebrityWithoutDialogue || isDistantAnecdote

        var score = 0
        if (hasDirectDialogue) score += 35
        if (hasUserAddress) score += 30
        if (hasExplicitRole) score += 25
        if (hasRecurrence) score += 20
        if (hasHighImpactPlot) score += 20
        // Proper two-word full name ("Ali Yılmaz") gets a small specificity bonus (+10)
        val tokens = clean.split(MULTI_SPACE_REGEX).filter { it.isNotBlank() }
        if (tokens.size in 2..3 && tokens.all { it.firstOrNull()?.isUpperCase() == true }) {
            score += 10
        }
        // Single clean proper-case mention in active scene without simile gets base 20 so role/recurrence pushes it cleanly
        if (score == 0 && clean.firstOrNull()?.isUpperCase() == true && clean.length in 3..25) {
            score += 20
        }
        if (isSimileOrDistantAnecdote) {
            score -= 40
        }

        val clamped = score.coerceIn(0, 100)
        val decision = when {
            clamped >= 65 -> CastDecision.PROMOTE
            clamped >= 35 -> CastDecision.BUFFER_PENDING
            else -> CastDecision.REJECT
        }
        val reason = when {
            isSimileOrDistantAnecdote -> "Benzetme/ünlü veya sahne dışı uzak anekdot (-40)"
            hasDirectDialogue -> "Aktif diyalog sahibi karakter"
            hasUserAddress -> "Kullanıcı doğrudan hitap etti/tanıttı"
            hasRecurrence -> "Tekrarlı görünen hikâye karakteri"
            hasExplicitRole -> "Belirgin rol/akrabalık ilişkisi"
            else -> "Tekil/zayıf sahne geçişi"
        }
        return NarrativeSignificanceResult(
            score = clamped,
            decision = decision,
            hasDirectDialogue = hasDirectDialogue,
            hasUserAddress = hasUserAddress,
            hasRoleOrKinship = hasExplicitRole,
            hasHighImpactPlot = hasHighImpactPlot,
            isSimileOrDistantAnecdote = isSimileOrDistantAnecdote,
            reason = reason
        )
    }

    fun scoreCandidate(
        candidateName: String,
        sceneContext: String,
        appearanceCount: Int = 1,
        inferredRole: String = "Yan Karakter",
        context: Context? = null
    ): CandidateScore {
        val (canonical, titleRole) = extractCanonicalNameAndRole(candidateName)
        val clean = canonical.ifBlank { candidateName.trim() }
        val sig = scoreNarrativeSignificance(
            candidateName = candidateName,
            fullTurnText = sceneContext,
            userQuery = "",
            appearanceCount = appearanceCount,
            inferredRole = inferredRole,
            context = context
        )
        if (sig.decision == CastDecision.REJECT && sig.score == 0) {
            return CandidateScore(
                isSignificant = false,
                role = "Figüran",
                confidence = 15,
                difficultyMultiplier = 1.0,
                reason = sig.reason
            )
        }
        val role = titleRole ?: inferredRole
        val mult = when {
            role.contains("Doktor", ignoreCase = true) || role.contains("Komutan", ignoreCase = true) || role.contains("Müdür", ignoreCase = true) -> 0.75
            role.contains("Düşman", ignoreCase = true) || role.contains("Rakip", ignoreCase = true) -> 0.50
            role.contains("Arkadaş", ignoreCase = true) || role.contains("Dost", ignoreCase = true) -> 1.15
            else -> 1.0
        }
        return CandidateScore(
            isSignificant = sig.decision == CastDecision.PROMOTE,
            role = if (role.isNotBlank() && role != "Yan Karakter") role else "Yan Karakter",
            confidence = sig.score,
            difficultyMultiplier = mult,
            reason = sig.reason
        )
    }

    val AMBIGUOUS_PROPER_NAMES = setOf(
        "deniz", "yıldız", "ay", "güneş", "ateş", "ışık", "kaya", "su", "umut", "gül",
        "bulut", "duman", "çiçek", "rüya", "ece", "nur", "nar", "dağ"
    )

    enum class SignalStrength { STRONG, WEAK }

    data class CandidateHit(
        val rawName: String,
        val canonicalName: String,
        val role: String,
        val signalStrength: SignalStrength,
        val cueSnippet: String
    )

    private const val NAME_PATTERN = """[\p{Lu}\p{Lt}][\p{L}\p{M}'‘’`-]{1,29}"""
    private const val SPEECH_VERBS_PATTERN = """(?:dedi|sordu|fısıldadı|bağırdı|güldü|mırıldandı|haykırdı|söyledi|yanıtladı|ekledi|çıkıştı|karşılık\s+verdi|seslendi|atıldı|cevap\s+verdi|cevapladı)"""
    private const val ACTION_VERBS_PATTERN = """(?:içeri\s+girdi|kapıyı\s+çaldı|masaya\s+oturdu|elini\s+uzattı|gülümsedi|arkasını\s+döndü|ayağa\s+kalktı|bize\s+katıldı|yaklaştı|konuşmaya\s+başladı|yanımıza\s+geldi|bize\s+baktı|odaya\s+girdi|kapıdan\s+çıktı)"""

    private val TAG_REGEX = Regex("""(?is)\[\[?(?:CHARACTER_EMOTION|CAST_MEMBER|CHARACTER):\s*([^\]\n|,]+)(?:[|\s,]([^\]\n]*))?]]?""")
    private val TITLE_PATTERN = Regex(
        """${WB_L}(Bay|Bayan|Doktor|Prof|Profesör|Dr\.|Komiser|Başkomiser|Yüzbaşı|Kaptan|Amiral|Komutan|Lord|Prens|Prenses|Kral|Kraliçe|Usta|Hoca|Savaşçı|Büyücü|Şövalye|Mimar|Aziz|Üstat|Gözcü|Dedektif|Ajan|Müfettiş|Savcı|Hâkim|Teğmen|Binbaşı|Albay|General|Sultan|Paşa|Dük|Kont|Baron|Barones|Rahip|Cadı|Gölge|Muhafız|Hizmetkar|Tüccar|Eczacı|Yargıç|Bakan|Başkan|Reis|Çavuş|Efe|Kethüda|Seyis|Avukat|Hemşire)\s+($NAME_PATTERN)$WB_R"""
    )
    private val KINSHIP_PATTERN = Regex(
        """(?i)${WB_L}(eski\s+sevgilisi|eski\s+sevgilim|kardeşi|kardeşim|abisi|abim|ablası|ablam|kuzeni|kuzenim|amcası|dayısı|teyzesi|halası|annesi|babası|dedesi|arkadaşı|dostu|komşusu|patronu|ortağı|sevgilisi|nişanlısı|eşi|saatçi|terzi|fırıncı|yardımcısı|koruması)\s+($NAME_PATTERN)$WB_R"""
    )
    private val FULL_NAME_PATTERN = Regex("""(?<=[\s,;:–—-])($NAME_PATTERN)\s+($NAME_PATTERN)$WB_R""")
    private val HONORIFIC_PATTERN = Regex(
        """${WB_L}($NAME_PATTERN)\s+(Bey|Hanım|Efendi|Ağa|Usta|Abi|Abla|Komutan|Kaptan|Doktor|Hazretleri|Paşa|Hoca|Teyze|Amca|Dayı|Yenge|Dede|Peder)$WB_R"""
    )
    private val INTRO_PATTERN = Regex(
        """${WB_L}($NAME_PATTERN)\s+(adında|isminde|adlı|denen|diye\s+çağrılan|isimli|adındaki|ismindeki|arkadaşım|doktorum|yardımcım|sekreterim|muhafızım)$WB_R"""
    )
    private val SPEECH_POST_REGEX = Regex("""(?:"[^"]{3,300}"|«[^»]{3,300}»)\s*,?\s*$SPEECH_VERBS_PATTERN\s+($NAME_PATTERN)$WB_R""")
    private val SPEECH_PRE_REGEX = Regex("""${WB_L}($NAME_PATTERN)\s*,\s*(?:"[^"]{3,300}"|«[^»]{3,300}»)""")
    private val SPEECH_DIRECT_REGEX = Regex("""${WB_L}($NAME_PATTERN)\s+$SPEECH_VERBS_PATTERN$WB_R""")
    private val ACTION_PATTERN = Regex("""${WB_L}($NAME_PATTERN)\s+$ACTION_VERBS_PATTERN$WB_R""")
    private val APOSTROPHE_NAME_PATTERN = Regex(
        """${WB_L}([\p{L}]{2,25})['‘’`](${TURKISH_INFLECTION_SUFFIXES.joinToString("|") { Regex.escape(it) }})$WB_R"""
    )
    private val MID_SENTENCE_CAP_REGEX = Regex("""(?<=[\s,;:–—"'«“*])($NAME_PATTERN)$WB_R""")
    // Run BEFORE STRIP_DQ_REGEX so quoted dialogue like `"Ben Ali Yılmaz"`, `"Adım Leyla"` or `"Ali'nin soyadı Yılmaz"` is captured!
    private val SELF_INTRO_FULL_NAME_REGEX = Regex(
        """${WB_L}(?i:ben|adım|adim|ismim|benim\s+adım|benim\s+adim|benim\s+ismim)\s+($NAME_PATTERN)\s+($NAME_PATTERN)$WB_R"""
    )
    private val SELF_INTRO_SINGLE_NAME_REGEX = Regex(
        """${WB_L}(?i:adım|adim|ismim|benim\s+adım|benim\s+adim|benim\s+ismim)\s+($NAME_PATTERN)$WB_R"""
    )
    private val SURNAME_DECLARE_REGEX = Regex(
        """${WB_L}($NAME_PATTERN)(?:['‘’`](?:n?[ıiuü]n))?\s+(?i:soyad[ıi]|soyismi)\s+($NAME_PATTERN)$WB_R"""
    )

    /**
     * Detects character name candidates from combined text with signal strength classification.
     * Supports Turkish suffixes, titles, kinship/role intros, two-word full names, speech & action cues.
     */
    fun detectCandidates(
        combinedText: String,
        blacklist: Set<String>,
        newCharsJson: String = ""
    ): List<CandidateHit> {
        val candidates = mutableMapOf<String, CandidateHit>()

        fun addCandidate(rawName: String, role: String, strength: SignalStrength, cue: String) {
            val canonical = normalizeTurkishEntityName(rawName)
            if (canonical.isBlank() || canonical.length < 2) return
            if (strength == SignalStrength.WEAK && canonical.length <= 2) return
            val lower = trKey(canonical)
            val normalizedRole = normalizeTurkishCastRole(role)
            if (isGenericBackgroundExtra(canonical, normalizedRole)) return
            if (isNonPersonPlaceOrOrganization(canonical)) return
            if (lower in AMBIGUOUS_PROPER_NAMES && strength == SignalStrength.WEAK) return
            if (lower in blacklist && lower !in AMBIGUOUS_PROPER_NAMES) return
            if (lower in blacklist && lower in AMBIGUOUS_PROPER_NAMES && strength == SignalStrength.WEAK) return
            val tokens = lower.split(MULTI_SPACE_REGEX).filter { it.isNotBlank() }
            if (tokens.isNotEmpty() && tokens.all { it in blacklist }) return

            val existing = candidates[lower]
            if (existing == null || (existing.signalStrength == SignalStrength.WEAK && strength == SignalStrength.STRONG)) {
                candidates[lower] = CandidateHit(rawName, canonical, normalizedRole, strength, cue)
            }
        }

        // 00. Diyalog içi kendini tanıtma & soyad kalıpları (STRIP_DQ_REGEX uygulanmadan ÖNCE ham metinde çalışır!)
        SELF_INTRO_FULL_NAME_REGEX.findAll(combinedText).forEach { m ->
            val first = stemTurkishProperName(m.groupValues[1])
            val second = stemTurkishProperName(m.groupValues[2])
            val fLower = trKey(first)
            val sLower = trKey(second)
            if (first.length >= 2 && second.length >= 2 && fLower !in blacklist && sLower !in blacklist) {
                addCandidate("$first $second", "Yan Karakter", SignalStrength.STRONG, m.value.take(120))
            }
        }
        SELF_INTRO_SINGLE_NAME_REGEX.findAll(combinedText).forEach { m ->
            val first = stemTurkishProperName(m.groupValues[1])
            val fLower = trKey(first)
            if (first.length >= 2 && fLower !in blacklist) {
                addCandidate(first, "Yan Karakter", SignalStrength.STRONG, m.value.take(120))
            }
        }
        SURNAME_DECLARE_REGEX.findAll(combinedText).forEach { m ->
            val first = stemTurkishProperName(m.groupValues[1])
            val second = stemTurkishProperName(m.groupValues[2])
            val fLower = trKey(first)
            val sLower = trKey(second)
            if (first.length >= 2 && second.length >= 2 && fLower !in blacklist && sLower !in blacklist) {
                addCandidate("$first $second", "Yan Karakter", SignalStrength.STRONG, m.value.take(120))
            }
        }

        val stripped = combinedText
            .replace(STRIP_DQ_REGEX, " ")
            .replace(STRIP_GUILLEMET_REGEX, " ")
            .replace(STRIP_PAREN_SHORT_REGEX, " ")
            .replace(STRIP_BRACKET_SHORT_REGEX, " ")

        // 0. newChars JSON (STRONG)
        if (newCharsJson.isNotBlank()) {
            try {
                val arr = JSONArray(newCharsJson)
                val limit = minOf(arr.length(), 5)
                for (i in 0 until limit) {
                    val item = arr.opt(i)
                    val name: String?
                    val role: String
                    when (item) {
                        is JSONObject -> {
                            name = safeOptString(item, "n").ifBlank { safeOptString(item, "name") }.ifBlank { null }
                            role = safeOptString(item, "r").ifBlank { safeOptString(item, "role", "Yan Karakter") }.ifBlank { "Yan Karakter" }
                        }
                        is String -> {
                            val s = item.trim()
                            name = if (s.isBlank() || s.equals("null", ignoreCase = true)) null else s
                            role = "Yan Karakter"
                        }
                        else -> continue
                    }
                    if (!name.isNullOrBlank()) addCandidate(name, role, SignalStrength.STRONG, "newChars:$name")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}
        }

        // 1. Açık etiketler [CHARACTER_EMOTION: Ad | Rol] (STRONG)
        TAG_REGEX.findAll(combinedText).forEach { m ->
            val name = m.groupValues[1].trim()
            val role = m.groupValues[2].trim().ifBlank { "Yan Karakter" }
            if (name.isNotBlank()) addCandidate(name, role, SignalStrength.STRONG, m.value.take(120))
        }

        // 2. Unvan + İsim  "Doktor Elif", "Komiser Hakan", "Kaptan Voss" (STRONG)
        TITLE_PATTERN.findAll(stripped).forEach { m ->
            addCandidate(m.groupValues[2], m.groupValues[1], SignalStrength.STRONG, m.value.take(120))
        }

        // 2b. Akrabalık / Meslek / Rol + İsim: "kardeşi Mehmet", "eski sevgilisi Deniz", "saatçi Kadir", "kuzeni Mira" (STRONG)
        KINSHIP_PATTERN.findAll(stripped).forEach { m ->
            val rawName = m.groupValues[2]
            if (rawName.firstOrNull()?.isUpperCase() == true) {
                addCandidate(rawName, m.groupValues[1].trim().replaceFirstChar { it.titlecase(TR_LOCALE) }, SignalStrength.STRONG, m.value.take(120))
            }
        }

        // 2c. İki kelimeli tam ad: "Aiden Blackwood" (STRONG if mid-sentence and both tokens proper-cased & non-blacklisted)
        FULL_NAME_PATTERN.findAll(stripped).forEach { m ->
            val first = stemTurkishProperName(m.groupValues[1])
            val second = stemTurkishProperName(m.groupValues[2])
            val fLower = trKey(first)
            val sLower = trKey(second)
            val isTitle = TITLES.any { trKey(it) == fLower }
            val isHon = HONORIFICS.any { trKey(it) == sLower }
            if (!isTitle && !isHon &&
                first.length >= 3 && second.length >= 3 &&
                fLower !in blacklist && sLower !in blacklist &&
                fLower !in AMBIGUOUS_PROPER_NAMES
            ) {
                addCandidate("$first $second", "Yan Karakter", SignalStrength.STRONG, m.value.take(120))
            }
        }

        // 3. İsim + Hitap  "Kerem Bey" (STRONG)
        HONORIFIC_PATTERN.findAll(stripped).forEach { m ->
            val name = m.groupValues[1].trim()
            addCandidate(name, m.groupValues[2], SignalStrength.STRONG, m.value.take(120))
        }

        // 4. Açık tanıtma  "X adında / X adlı" (STRONG)
        INTRO_PATTERN.findAll(stripped).forEach { m ->
            addCandidate(m.groupValues[1], "Yan Karakter", SignalStrength.STRONG, m.value.take(120))
        }

        // 5. Konuşma atfı (STRONG)
        SPEECH_POST_REGEX.findAll(combinedText).forEach { m -> addCandidate(m.groupValues[1], "Sahnede Konuşan Karakter", SignalStrength.STRONG, m.value.take(120)) }
        SPEECH_PRE_REGEX.findAll(combinedText).forEach { m -> addCandidate(m.groupValues[1], "Sahnede Konuşan Karakter", SignalStrength.STRONG, m.value.take(120)) }
        SPEECH_DIRECT_REGEX.findAll(stripped).forEach { m -> addCandidate(m.groupValues[1], "Sahnede Konuşan Karakter", SignalStrength.STRONG, m.value.take(120)) }

        // 6. Eylem kalıpları (STRONG)
        ACTION_PATTERN.findAll(stripped).forEach { m -> addCandidate(m.groupValues[1], "Sahnede Eyleme Geçen Karakter", SignalStrength.STRONG, m.value.take(120)) }

        // 7. Apostroflu özel isim (WEAK)
        APOSTROPHE_NAME_PATTERN.findAll(combinedText).forEach { m ->
            val base = m.groupValues[1]
            val capitalized = base.replaceFirstChar { if (it.isLowerCase()) it.titlecase(TR_LOCALE) else it.toString() }
            addCandidate(capitalized, "Yan Karakter", SignalStrength.WEAK, m.value.take(80))
        }

        return candidates.values.toList()
    }

    /**
     * Fast (<1 ms) gate deciding whether Micro-AI (ExecutionMode.UTILITY) cast extraction
     * should be invoked for this turn.
     * Skips trivial short turns ("Tamam geliyorum") to save latency and tokens.
     */
    fun shouldInvokeMicroAiCastExtraction(
        text: String,
        botName: String = "",
        userCharName: String = "",
        knownNames: Set<String> = emptySet(),
        blacklist: Set<String> = getBlacklist()
    ): Boolean {
        val clean = text.trim()
        if (clean.length < 24) return false
        val words = clean.split(MULTI_SPACE_REGEX).filter { it.isNotBlank() }
        if (words.size < 4) return false

        val excludedLower = buildSet {
            addAll(blacklist)
            if (botName.isNotBlank()) add(trKey(normalizeTurkishEntityName(botName)))
            if (userCharName.isNotBlank()) add(trKey(normalizeTurkishEntityName(userCharName)))
            knownNames.forEach { n ->
                val norm = trKey(normalizeTurkishEntityName(n))
                if (norm.isNotBlank()) add(norm)
            }
        }

        // 1. Check for role/kinship/literary intro or surname cues
        val lowerText = clean.lowercase(TR_LOCALE)
        if (lowerText.contains("soyad") || lowerText.contains("soyisim") || lowerText.contains("soyismi")) {
            return true
        }
        val hasRoleCue = KINSHIP_CUE_REGEXES.any { it.containsMatchIn(lowerText) }
        if (hasRoleCue) return true

        // 1b. Check if any known single-word cast name now appears adjacent to a new capitalized surname ("Ali Yılmaz")
        // OR preceded by a title ("Müdür Weems", "Doktor Kerem") revealing role/full identity.
        val singleWordKnown = knownNames
            .map { normalizeTurkishEntityName(it) }
            .filter { it.length >= 2 && !it.contains(' ') }
        if (singleWordKnown.isNotEmpty()) {
            val titleAlternation = TITLES.joinToString("|") { Regex.escape(it) }
            for (kn in singleWordKnown) {
                val escapedKn = Regex.escape(kn)
                val surnameRegex = Regex("""${WB_L}$escapedKn\s+($NAME_PATTERN)$WB_R""")
                val match = surnameRegex.find(clean)
                if (match != null) {
                    val nextWordLower = trKey(stemTurkishProperName(match.groupValues[1]))
                    if (nextWordLower.length >= 2 && nextWordLower !in blacklist && HONORIFICS.none { trKey(it) == nextWordLower }) {
                        return true
                    }
                }
                if (titleAlternation.isNotBlank()) {
                    val titlePrefixRegex = Regex("""(?i)${WB_L}(?:$titleAlternation)\s+$escapedKn$WB_R""")
                    if (titlePrefixRegex.containsMatchIn(clean)) {
                        return true
                    }
                }
            }
        }

        // 2. Check for any mid-sentence capitalized proper noun not already known/blacklisted
        val hasNewProperNoun = MID_SENTENCE_CAP_REGEX.findAll(clean).any { m ->
            val norm = normalizeTurkishEntityName(m.groupValues[1])
            val low = trKey(norm)
            norm.length >= 3 && low !in excludedLower
        }
        if (hasNewProperNoun) return true

        // 3. Check if local detector found any candidate needing validation/disambiguation
        val localHits = detectCandidates(clean, blacklist)
        return localHits.any { hit ->
            val low = trKey(hit.canonicalName)
            low !in excludedLower
        }
    }

    /**
     * Layer 2 — Micro-AI Cast Extractor & Validator (ExecutionMode.UTILITY, temp=0.15, max_tokens=240).
     * Extracts indirect literary characters ("yaşlı saatçi Kadir") and filters false positives
     * ("Galata", "Karanlık"). Silently falls back to Layer 1 local detection if disabled, offline,
     * or if the utility caller fails/returns invalid JSON.
     */
    suspend fun extractAndValidateCastWithMicroAi(
        recentTwoMessagesText: String,
        botName: String,
        userCharName: String,
        knownNames: Set<String> = emptySet(),
        blacklistedDbNames: Set<String> = emptySet(),
        context: Context? = null,
        forceMicroAi: Boolean = false,
        utilityCaller: (suspend (systemPrompt: String, userPrompt: String, maxTokens: Int) -> String)? = null
    ): CastExtractionResult {
        val baseBlacklist = getBlacklist(context) + blacklistedDbNames.map { it.lowercase(TR_LOCALE) }
        val excludedMain = buildSet {
            if (botName.isNotBlank()) add(normalizeTurkishEntityName(botName).lowercase(TR_LOCALE))
            if (userCharName.isNotBlank()) add(normalizeTurkishEntityName(userCharName).lowercase(TR_LOCALE))
        }

        val localHits = detectCandidates(recentTwoMessagesText, baseBlacklist)
            .filter { hit ->
                val low = hit.canonicalName.lowercase(TR_LOCALE)
                low !in excludedMain && blacklistedDbNames.none { isLikelyAlias(hit.canonicalName, it) }
            }

        fun buildLocalFallback(): CastExtractionResult {
            val strongLocal = localHits
                .filter { it.signalStrength == SignalStrength.STRONG }
                .map { hit ->
                    MicroAiCastMemberDto(
                        name = hit.canonicalName,
                        isPerson = true,
                        aliases = if (trKey(hit.rawName) != trKey(hit.canonicalName)) listOf(hit.rawName) else emptyList(),
                        role = hit.role,
                        relation = "",
                        age = null,
                        inScene = true
                    )
                }
            return CastExtractionResult(members = strongLocal, rejected = emptySet(), usedMicroAi = false)
        }

        if (!AppFeatureFlags.isMicroAiCastSentimentEnabled || utilityCaller == null) {
            return buildLocalFallback()
        }

        if (!forceMicroAi && !shouldInvokeMicroAiCastExtraction(
                text = recentTwoMessagesText,
                botName = botName,
                userCharName = userCharName,
                knownNames = knownNames,
                blacklist = baseBlacklist
            )
        ) {
            return buildLocalFallback()
        }

        val systemPrompt = """
Sen Asroda'nın hikâye karakteri çıkarıcı ve figüran/yanlış pozitif eleyici yardımcı motorusun.
Yalnızca GEÇERLİ tek JSON nesnesi üret; markdown veya açıklama YAZMA.
Kurallar:
1. Yalnızca GERÇEK ÖZEL İSMİ olan ve hikâyede/olay örgüsünde aktif rolü veya tekrar eden önemi bulunan karakterleri "cast_new" dizisine al ("is_person": true).
2. Ana bot ($botName) ve kullanıcı karakterini ($userCharName) ASLA ekleme.
3. İsimsiz, tek sahnelik figüranları ("garson", "taksici", "şoför", "koruma", "bekçi", "kasiyer", "hemşire", "polis", "asker", "müşteri", "adam", "kadın", "çocuk", "sekreter", "zorba çocuk"), benzetme/ünlü adlarını ("Einstein gibi", "Messi'nin golü gibi"), uzak anekdotlardaki önemsiz isimleri ("Annemin arkadaşı Ayşe teyze de öyle derdi") ve şehir/mekan/kurum adlarını ("Galata", "Nevermore", "Stark Tower") ASLA cast_new'e alma; doğrudan "rejected" dizisine koy.
4. Türkçe çekim eklerini soyup kanonik ad yaz ("Leyla'nın" -> "Leyla").
5. "role" ve "relation" alanları KESİNLİKLE %100 DOĞAL TÜRKÇE olmalıdır ("Friend", "Enemy", "Doctor" gibi İngilizce etiketler YASAKTIR!).
6. Şu anda fiziksel olarak sahnede aktif olanlar için "in_scene": true, sadece geçmişten anılan önemli karakterler için false yaz.
7. MEVCUT KAYITLI KADRO'daki tek kelimeli bir karakterin soyadı, yeni lakabı, mesleği/rolü, yaşı veya ilişkisi ortaya çıktıysa "cast_updates" dizisine yaz.
JSON ŞEMASI:
{"cast_new":[{"name":"Kadir","is_person":true,"aliases":["yaşlı saatçi"],"role":"saat ustası","relation":"mahalle tanıdığı","age":62,"in_scene":true}],"cast_updates":[{"old_name":"Ali","new_name":"Ali Yılmaz","aliases":["Komiser Ali"],"role":"Komiser","relation":"eski dost","age":34,"note":"..."}],"rejected":["Galata","garson"]}
        """.trimIndent()

        val suspiciousCandidates = localHits.map { it.canonicalName }.distinct().take(8)
        val userPrompt = buildString {
            appendLine("ANA BOT: $botName | KULLANICI: $userCharName")
            if (knownNames.isNotEmpty()) appendLine("MEVCUT KAYITLI KADRO: ${knownNames.take(20).joinToString(", ")}")
            if (suspiciousCandidates.isNotEmpty()) appendLine("YEREL ŞÜPHELİ ADAYLAR: ${suspiciousCandidates.joinToString(", ")}")
            appendLine("SON SAHNE METNİ:")
            append(recentTwoMessagesText.take(1200))
        }

        val raw = try {
            utilityCaller(systemPrompt, userPrompt, 240)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            return buildLocalFallback()
        }

        val parsed = parseMicroAiCastResponse(raw) ?: return buildLocalFallback()
        return sanitizeMicroAiCastResponse(
            response = parsed,
            botName = botName,
            userCharName = userCharName,
            blacklist = baseBlacklist,
            blacklistedDbNames = blacklistedDbNames
        )
    }

    /**
     * Parses a Micro-AI JSON string (either standalone or embedded in unified curator JSON)
     * into [MicroAiCastResponse]. Returns null if JSON is invalid.
     */
    fun parseMicroAiCastResponse(rawJson: String, maxItems: Int = 8): MicroAiCastResponse? {
        if (rawJson.isBlank()) return null
        val cleaned = rawJson.trim()
            .replace(JSON_FENCE_REGEX, "")
            .replace("```", "")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            val obj = JSONObject(cleaned.substring(start, end + 1))
            parseMicroAiCastFromJsonObject(obj, maxItems = maxItems)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    fun parseMicroAiCastFromJsonObject(obj: JSONObject, maxItems: Int = 8): MicroAiCastResponse? {
        val safeMax = maxItems.coerceIn(1, 40)
        val castArr = obj.optJSONArray("cast") ?: obj.optJSONArray("cast_new")
        val updatesArr = obj.optJSONArray("cast_updates")
        val rejArr = obj.optJSONArray("rejected")
        if (castArr == null && updatesArr == null && rejArr == null) return null

        val members = mutableListOf<MicroAiCastMemberDto>()
        if (castArr != null) {
            for (i in 0 until minOf(castArr.length(), safeMax)) {
                val item = castArr.optJSONObject(i) ?: continue
                val name = safeOptString(item, "name")
                if (name.isBlank()) continue
                val isPerson = item.optBoolean("is_person", true)
                val aliases = mutableListOf<String>()
                val aliasArr = item.optJSONArray("aliases")
                if (aliasArr != null) {
                    for (a in 0 until minOf(aliasArr.length(), 6)) {
                        val al = safeOptArrayString(aliasArr, a)
                        if (al.length >= 2) aliases.add(al)
                    }
                }
                val role = safeOptString(item, "role", "Yan Karakter").ifBlank { "Yan Karakter" }
                val relation = safeOptString(item, "relation")
                val age = if (item.has("age") && !item.isNull("age")) {
                    item.optInt("age", -1).takeIf { it in 1..150 }
                } else null
                val inScene = item.optBoolean("in_scene", true)
                members.add(
                    MicroAiCastMemberDto(
                        name = name,
                        isPerson = isPerson,
                        aliases = aliases,
                        role = role,
                        relation = relation,
                        age = age,
                        inScene = inScene
                    )
                )
            }
        }

        val updates = mutableListOf<MicroAiCastUpdateDto>()
        if (updatesArr != null) {
            for (i in 0 until minOf(updatesArr.length(), safeMax)) {
                val item = updatesArr.optJSONObject(i) ?: continue
                val existingName = safeOptString(item, "existing_name")
                    .ifBlank { safeOptString(item, "old_name") }
                    .ifBlank { safeOptString(item, "name") }
                val fullName = safeOptString(item, "full_name")
                    .ifBlank { safeOptString(item, "new_name") }
                if (existingName.isBlank() && fullName.isBlank()) continue
                val aliases = mutableListOf<String>()
                val aliasArr = item.optJSONArray("aliases")
                if (aliasArr != null) {
                    for (a in 0 until minOf(aliasArr.length(), 6)) {
                        val al = safeOptArrayString(aliasArr, a)
                        if (al.length >= 2) aliases.add(al)
                    }
                }
                val role = safeOptString(item, "role")
                val relation = safeOptString(item, "relation")
                val age = if (item.has("age") && !item.isNull("age")) {
                    item.optInt("age", -1).takeIf { it in 1..150 }
                } else null
                val note = safeOptString(item, "note")
                    .ifBlank { safeOptString(item, "description") }
                updates.add(
                    MicroAiCastUpdateDto(
                        existingName = existingName.ifBlank { fullName },
                        fullName = fullName.ifBlank { existingName },
                        aliases = aliases,
                        role = role,
                        relation = relation,
                        age = age,
                        note = note
                    )
                )
            }
        }

        val rejected = mutableListOf<String>()
        if (rejArr != null) {
            for (i in 0 until minOf(rejArr.length(), safeMax * 2)) {
                val r = safeOptArrayString(rejArr, i)
                if (r.isNotBlank()) rejected.add(r)
            }
        }
        return MicroAiCastResponse(cast = members, castUpdates = updates, rejected = rejected)
    }

    fun sanitizeMicroAiCastResponse(
        response: MicroAiCastResponse,
        botName: String,
        userCharName: String,
        blacklist: Set<String> = getBlacklist(),
        blacklistedDbNames: Set<String> = emptySet()
    ): CastExtractionResult {
        val rejectedNormalized = response.rejected
            .map { trKey(normalizeTurkishEntityName(it)) }
            .filter { it.isNotBlank() }
            .toMutableSet()

        val excludedMain = buildSet {
            if (botName.isNotBlank()) add(trKey(normalizeTurkishEntityName(botName)))
            if (userCharName.isNotBlank()) add(trKey(normalizeTurkishEntityName(userCharName)))
        }

        val deduped = linkedMapOf<String, MicroAiCastMemberDto>()
        for (rawMember in response.cast) {
            val normalizedName = normalizeTurkishEntityName(rawMember.name)
            val lower = trKey(normalizedName)
            if (!rawMember.isPerson) {
                if (lower.isNotBlank()) rejectedNormalized.add(lower)
                continue
            }
            if (normalizedName.length < 2) continue
            if (lower in excludedMain || lower in rejectedNormalized) continue
            val normalizedRole = normalizeTurkishCastRole(rawMember.role)
            val normalizedRelation = normalizeTurkishCastRelation(rawMember.relation)
            if (isGenericBackgroundExtra(normalizedName, normalizedRole) ||
                isNonPersonPlaceOrOrganization(normalizedName)
            ) {
                rejectedNormalized.add(lower)
                continue
            }
            if (lower in blacklist && lower !in AMBIGUOUS_PROPER_NAMES) {
                rejectedNormalized.add(lower)
                continue
            }
            val cleanedAliases = rawMember.aliases
                .map { it.trim() }
                .filter { it.length >= 2 && !it.equals("null", ignoreCase = true) && trKey(it) != lower }
                .distinctBy { trKey(it) }

            val hitsBlacklistedDb = blacklistedDbNames.any { bl ->
                isLikelyAlias(normalizedName, bl) ||
                    cleanedAliases.any { al -> isLikelyAlias(al, bl) }
            }
            if (hitsBlacklistedDb) {
                rejectedNormalized.add(lower)
                continue
            }

            // Merge with an existing entry if exact match OR alias match (e.g., "Natasha" & "Natasha Romanoff")
            val aliasKey = deduped.entries.firstOrNull { (k, dto) ->
                k == lower ||
                    isLikelyAlias(normalizedName, dto.name) ||
                    cleanedAliases.any { isLikelyAlias(it, dto.name) } ||
                    dto.aliases.any { isLikelyAlias(normalizedName, it) }
            }?.key
            val existing = aliasKey?.let { deduped[it] }
            if (existing == null) {
                deduped[lower] = rawMember.copy(
                    name = normalizedName,
                    role = normalizedRole,
                    relation = normalizedRelation,
                    aliases = cleanedAliases
                )
            } else {
                // Prefer the fuller canonical name (e.g., "Natasha Romanoff" over "Natasha") and retain the shorter as alias
                val preferNewName = normalizedName.split(' ').size > existing.name.split(' ').size &&
                    isLikelyAlias(existing.name, normalizedName)
                val finalName = if (preferNewName) normalizedName else existing.name
                val finalKey = trKey(finalName)
                val extraAlias = if (preferNewName) existing.name else normalizedName
                val mergedAliases = (existing.aliases + cleanedAliases + extraAlias)
                    .filter { it.length >= 2 && !it.equals("null", ignoreCase = true) && trKey(it) != finalKey }
                    .distinctBy { trKey(it) }
                val mergedDto = existing.copy(
                    name = finalName,
                    aliases = mergedAliases,
                    role = if (existing.role == "Yan Karakter" && normalizedRole.isNotBlank()) normalizedRole else existing.role,
                    relation = existing.relation.ifBlank { normalizedRelation },
                    age = existing.age ?: rawMember.age,
                    inScene = existing.inScene || rawMember.inScene
                )
                if (preferNewName) {
                    deduped.remove(aliasKey!!)
                    deduped[finalKey] = mergedDto
                } else {
                    deduped[aliasKey!!] = mergedDto
                }
            }
        }

        val sanitizedUpdates = response.castUpdates.mapNotNull { upd ->
            val normExisting = normalizeTurkishEntityName(upd.existingName)
            val normFull = normalizeTurkishEntityName(upd.fullName).ifBlank { normExisting }
            val fullKey = trKey(normFull)
            if (normFull.length < 2 || fullKey in excludedMain) return@mapNotNull null
            if (blacklistedDbNames.any { isLikelyAlias(normFull, it) || (normExisting.isNotBlank() && isLikelyAlias(normExisting, it)) }) {
                return@mapNotNull null
            }
            val cleanedAliases = upd.aliases
                .map { it.trim() }
                .filter { it.length >= 2 && !it.equals("null", ignoreCase = true) && trKey(it) != fullKey }
                .distinctBy { trKey(it) }
            upd.copy(
                existingName = normExisting.ifBlank { normFull },
                fullName = normFull,
                aliases = cleanedAliases,
                role = if (upd.role.isNotBlank()) normalizeTurkishCastRole(upd.role) else "",
                relation = if (upd.relation.isNotBlank()) normalizeTurkishCastRelation(upd.relation) else ""
            )
        }

        return CastExtractionResult(
            members = deduped.values.toList(),
            rejected = rejectedNormalized,
            usedMicroAi = true,
            castUpdates = sanitizedUpdates
        )
    }

    /**
     * Extracts persisted aliases stored in CastMemberEntity.multiRoleJson with "alias:" prefix.
     * Preserves Room v48 schema with zero column changes.
     */
    fun extractStoredAliases(multiRoleJson: String): Set<String> {
        if (multiRoleJson.isBlank() || multiRoleJson == "[]") return emptySet()
        return try {
            val arr = JSONArray(multiRoleJson)
            buildSet {
                for (i in 0 until arr.length()) {
                    val item = safeOptArrayString(arr, i)
                    if (item.startsWith(ALIAS_PREFIX, ignoreCase = true)) {
                        val alias = item.substring(ALIAS_PREFIX.length).trim()
                        if (alias.length >= 2 && !alias.equals("null", ignoreCase = true)) add(alias)
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptySet()
        }
    }

    /**
     * Merges new aliases into CastMemberEntity.multiRoleJson without disturbing existing roles.
     */
    fun mergeStoredAliases(existingMultiRoleJson: String, newAliases: Collection<String>, canonicalName: String = ""): String {
        val entries = linkedSetOf<String>()
        if (existingMultiRoleJson.isNotBlank() && existingMultiRoleJson != "[]") {
            try {
                val arr = JSONArray(existingMultiRoleJson)
                for (i in 0 until arr.length()) {
                    val item = safeOptArrayString(arr, i)
                    if (item.isNotBlank()) entries.add(item)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {}
        }
        val canonicalLower = trKey(canonicalName)
        for (raw in newAliases) {
            val clean = raw.trim()
            if (clean.length >= 2 && !clean.equals("null", ignoreCase = true) && trKey(clean) != canonicalLower) {
                val cleanKey = trKey("$ALIAS_PREFIX$clean")
                val alreadyPresent = entries.any { trKey(it) == cleanKey }
                if (!alreadyPresent) entries.add("$ALIAS_PREFIX$clean")
            }
        }
        val out = JSONArray()
        entries.forEach { out.put(it) }
        return out.toString()
    }

    private val UNAPOSTROPHIZED_NAME_SUFFIXES = setOf(
        "a", "e", "ı", "i", "u", "ü", "ya", "ye", "yı", "yi", "yu", "yü",
        "da", "de", "ta", "te", "dan", "den", "tan", "ten",
        "la", "le", "yla", "yle", "ın", "in", "un", "ün", "nın", "nin", "nun", "nün"
    )

    /**
     * Unicode word-boundary aware name mention check, with both apostrophe (`Natasha'nın`)
     * and casual unapostrophized (`Natashayla`, `Kadire`) Turkish case-suffix tolerance.
     */
    fun isNameMentionedInText(name: String, text: String): Boolean {
        if (name.isBlank() || text.isBlank()) return false
        val lowerText = text.lowercase(TR_LOCALE)
        val nameLower = name.lowercase(TR_LOCALE).trim()
        val stem = stemTurkishProperName(name).lowercase(TR_LOCALE).trim()

        val candidates = setOfNotNull(
            nameLower.takeIf { it.length >= 2 },
            stem.takeIf { it.length >= 2 && it != nameLower }
        )
        for (c in candidates) {
            val esc = Regex.escape(c)
            if (Regex("""${WB_L}$esc$WB_R""").containsMatchIn(lowerText)) return true
            if (Regex("""${WB_L}$esc['‘’`][\p{L}]+$WB_R""").containsMatchIn(lowerText)) return true
            // Casual Turkish typing without apostrophe for names >= 4 chars (e.g., "Natashayla", "Kadirle", "Elifi")
            if (c.length >= 4 && !c.contains(' ')) {
                val m = Regex("""${WB_L}$esc([\p{L}]{1,3})$WB_R""").find(lowerText)
                if (m != null && m.groupValues[1] in UNAPOSTROPHIZED_NAME_SUFFIXES) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Token-subset & Turkish-normalized alias check:
     * "Doktor Elif" <-> "Elif", "Leyla'nın" <-> "Leyla", "Kerem" <-> "Kerem Aydın".
     */
    fun isLikelyAlias(candidate: String, existingName: String): Boolean {
        val c = trKey(normalizeTurkishEntityName(candidate))
        val e = trKey(normalizeTurkishEntityName(existingName))
        if (c.isBlank() || e.isBlank()) return false
        if (c == e) return true
        val cTokens = c.split(MULTI_SPACE_REGEX).filter { it.length >= 2 }.toSet()
        val eTokens = e.split(MULTI_SPACE_REGEX).filter { it.length >= 2 }.toSet()
        return (cTokens.isNotEmpty() && eTokens.containsAll(cTokens)) ||
            (eTokens.isNotEmpty() && cTokens.containsAll(eTokens))
    }

    fun matchesMemberOrAlias(
        candidateName: String,
        candidateAliases: Collection<String>,
        member: com.example.data.local.CastMemberEntity
    ): Boolean {
        val storedAliases = extractStoredAliases(member.multiRoleJson)
        val allMemberTokens = storedAliases + member.name
        val allCandidateTokens = candidateAliases + candidateName
        return allCandidateTokens.any { cand ->
            allMemberTokens.any { existing -> isLikelyAlias(cand, existing) }
        }
    }

    /**
     * Active in-scene cast filter (Sistem #16):
     * Returns at most [maxActive] (default & capped at 4) non-blacklisted characters that are
     * explicitly in-scene, mentioned by name/alias in the last 6 messages, or high-importance (>=90) core cast.
     */
    fun filterActiveInSceneCastMembers(
        allCastMembers: List<com.example.data.local.CastMemberEntity>,
        recentMessagesText: String,
        maxActive: Int = 4,
        explicitInSceneNames: Set<String> = emptySet()
    ): List<com.example.data.local.CastMemberEntity> {
        if (allCastMembers.isEmpty()) return emptyList()
        val limit = maxActive.coerceIn(1, 4)
        val normalizedExplicit = explicitInSceneNames
            .map { normalizeTurkishEntityName(it).lowercase(TR_LOCALE) }
            .filter { it.isNotBlank() }
            .toSet()

        val activeScored = allCastMembers
            .filter { !it.isBlacklisted }
            .mapNotNull { member ->
                val storedAliases = extractStoredAliases(member.multiRoleJson)
                val memberLower = normalizeTurkishEntityName(member.name).lowercase(TR_LOCALE)
                val isExplicitInScene = memberLower in normalizedExplicit ||
                    storedAliases.any { normalizeTurkishEntityName(it).lowercase(TR_LOCALE) in normalizedExplicit }
                val isMentioned = isNameMentionedInText(member.name, recentMessagesText) ||
                    storedAliases.any { isNameMentionedInText(it, recentMessagesText) }
                val isCore = member.importanceScore >= 90

                if (!isExplicitInScene && !isMentioned && !isCore) {
                    null
                } else {
                    val priority = (if (isExplicitInScene) 1000 else 0) +
                        (if (isMentioned) 500 else 0) +
                        member.importanceScore +
                        member.appearanceCount.coerceAtMost(50)
                    member to priority
                }
            }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }

        return activeScored
    }
}
