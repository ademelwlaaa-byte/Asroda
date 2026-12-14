package com.example.util

import com.example.data.repository.TurkishTextAnalyzer
import java.util.Locale

/**
 * Detects repetitive phrases, Turkish-stemmed cliché loops, and repetitive turn-opening
 * patterns across recent assistant roleplay turns so the prompt engine can nudge LLMs
 * away from narrative ruts.
 */
object RepetitionDetector {

    private val trLocale = Locale.forLanguageTag("tr-TR")
    private val nonWordRegex = Regex("[^\\p{L}\\p{Nd}\\s]+")
    private val spaceRegex = Regex("\\s+")

    /** Common Turkish RP cliché gestures (canonical label -> stem/substring triggers). */
    private val CLICHE_GESTURE_PATTERNS: List<Pair<String, Regex>> = listOf(
        "derin bir nefes aldı" to Regex("""derin\s+bir\s+nefes\s+(?:al\p{L}*|ver\p{L}*)"""),
        "gözlerini kıstı" to Regex("""gözlerin\p{L}*\s+kıs\p{L}*"""),
        "çenesini sıktı" to Regex("""çenesin\p{L}*\s+sık\p{L}*"""),
        "hafifçe gülümsedi" to Regex("""hafifçe\s+(?:gülüms\p{L}*|sırıt\p{L}*)"""),
        "omuz silkti" to Regex("""omuz\s+silk\p{L}*"""),
        "kaşlarını çattı" to Regex("""kaşların\p{L}*\s+çat\p{L}*"""),
        "dudaklarını büktü" to Regex("""dudakların\p{L}*\s+(?:bük\p{L}*|ısır\p{L}*)"""),
        "başını salladı" to Regex("""başın\p{L}*\s+(?:hafifçe\s+)?salla\p{L}*"""),
        "iç çekti" to Regex("""(?:derin\s+)?iç\s+çek\p{L}*"""),
        "bakışlarını kaçırdı" to Regex("""bakışların\p{L}*\s+kaçır\p{L}*"""),
        "sessizce baktı" to Regex("""sessizce\s+(?:bak\p{L}*|süz\p{L}*)"""),
        "alaycı bir gülümseme" to Regex("""alaycı\s+bir\s+(?:gülümse\p{L}*|sırıt\p{L}*)"""),
        "yumruklarını sıktı" to Regex("""(?:ellerin\p{L}*|yumrukların\p{L}*)\s+sık\p{L}*""")
    )

    fun detectLoopingPhrases(
        recentAssistantReplies: List<String>,
        ngramSize: Int = 4,
        minMessageOccurrences: Int = 2,
        maxResults: Int = 6
    ): List<String> {
        if (recentAssistantReplies.size < minMessageOccurrences || ngramSize < 2) return emptyList()
        val window = recentAssistantReplies.takeLast(5)

        // Track surface phrase keyed by Turkish-stemmed signature so "gözlerini kıstı" and "gözlerini kısarak" group together
        val stemSigFreq = LinkedHashMap<String, Int>()
        val stemSigSurface = LinkedHashMap<String, String>()
        val openingFreq = LinkedHashMap<String, Int>()
        val openingSurface = LinkedHashMap<String, String>()
        val clichéGestureFreq = LinkedHashMap<String, Int>()

        for (reply in window) {
            val loweredReply = reply.lowercase(trLocale)

            // 0. Detect repeated Turkish RP cliché gestures (even across inflected verb forms)
            for ((label, regex) in CLICHE_GESTURE_PATTERNS) {
                if (regex.containsMatchIn(loweredReply)) {
                    clichéGestureFreq[label] = (clichéGestureFreq[label] ?: 0) + 1
                }
            }

            val words = nonWordRegex.replace(loweredReply, " ")
                .trim()
                .split(spaceRegex)
                .filter { it.length >= 2 }
            if (words.isEmpty()) continue

            // 1. Detect repetitive 2-word and 3-word opening clichés across consecutive turns
            if (words.size >= 2) {
                val open2Words = words.take(2)
                if (open2Words.any { it !in TurkishTextAnalyzer.STOP_WORDS }) {
                    val open2Raw = open2Words.joinToString(" ")
                    val open2Sig = "o2:" + open2Words.joinToString(" ") { TurkishTextAnalyzer.stemToken(it) }
                    openingFreq[open2Sig] = (openingFreq[open2Sig] ?: 0) + 1
                    openingSurface.putIfAbsent(open2Sig, open2Raw)
                }
            }
            if (words.size >= 3) {
                val open3Raw = words.take(3).joinToString(" ")
                val open3Sig = "o3:" + words.take(3).joinToString(" ") { TurkishTextAnalyzer.stemToken(it) }
                openingFreq[open3Sig] = (openingFreq[open3Sig] ?: 0) + 1
                openingSurface.putIfAbsent(open3Sig, open3Raw)
            }

            // 2. Detect repetitive Turkish-stemmed n-gram phrases (4-gram + 3-gram fallback for verb-inflected loops)
            val stems = words.map { TurkishTextAnalyzer.stemToken(it) }
            val effectiveSizes = if (ngramSize >= 4) listOf(ngramSize, 3) else listOf(ngramSize)
            for (sz in effectiveSizes) {
                if (words.size < sz) continue
                val seenSigInThisReply = HashSet<String>()
                for (i in 0..(words.size - sz)) {
                    val sliceWords = words.subList(i, i + sz)
                    // Require at least 2 content words so stopword-only 3-grams never false-trigger
                    if (sliceWords.count { it !in TurkishTextAnalyzer.STOP_WORDS } < 2) continue
                    val sig = "$sz:" + stems.subList(i, i + sz).joinToString(" ")
                    if (seenSigInThisReply.add(sig)) {
                        stemSigFreq[sig] = (stemSigFreq[sig] ?: 0) + 1
                        stemSigSurface.putIfAbsent(sig, sliceWords.joinToString(" "))
                    }
                }
            }
        }

        val combined = LinkedHashMap<String, Int>()
        for ((label, count) in clichéGestureFreq) {
            if (count >= minMessageOccurrences) {
                combined[label] = maxOf(combined[label] ?: 0, count + 2)
            }
        }
        for ((sig, count) in openingFreq) {
            if (count >= minMessageOccurrences) {
                val surface = openingSurface[sig] ?: continue
                combined[surface] = maxOf(combined[surface] ?: 0, count + 1)
            }
        }
        for ((sig, count) in stemSigFreq) {
            if (count >= minMessageOccurrences) {
                val surface = stemSigSurface[sig] ?: continue
                combined[surface] = maxOf(combined[surface] ?: 0, count)
            }
        }

        return combined.entries
            .sortedByDescending { it.value }
            .take(maxResults)
            .map { it.key }
    }
}
