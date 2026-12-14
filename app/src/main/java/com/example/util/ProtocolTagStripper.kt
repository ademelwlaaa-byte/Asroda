package com.example.util

import java.util.Locale

/**
 * Tek Otoriter İç Protokol Temizleyici (Single Source of Truth — Katman 2, 3, 4).
 *
 * `[[STATE_JSON ...]]`, `[STATE_JSON ...]`, `[[ STATE_JSON ...]]`, `STATE_JSON {...}`,
 * backtick/yıldız sarmalı protokoller, markdown ```` ```json ```` state blokları, çıplak
 * sondaki kompakt/geniş JSON durum nesneleri, `<think>`/`<reasoning>`/`<thought>`/`<scratchpad>`/`<internal>`
 * blokları ve iç içe JSON dizisi (`[...]`) içeren `[ACTIVE_MEMORY_CALL:...]` / `[CHARACTER_EMOTION:...]`
 * etiketlerini anlatı paragrafına dokunmadan %100 temizler.
 */
object ProtocolTagStripper {

    private val REASONING_BLOCK_REGEX = Regex(
        "(?is)<(?:think|reasoning|thought|scratchpad|internal)>.*?</(?:think|reasoning|thought|scratchpad|internal)>"
    )
    private val UNCLOSED_REASONING_REGEX = Regex(
        "(?is)<(?:think|reasoning|thought|scratchpad|internal)>.*$"
    )
    private val ORPHAN_REASONING_TAG_REGEX = Regex(
        "(?i)</?(?:think|reasoning|thought|scratchpad|internal)>"
    )
    private val WRAPPED_PAIRED_STATE_JSON_REGEX = Regex(
        """(?is)(?:\*\*|`{1,3})?\s*\[{1,2}\s*STATE_JSON\s*\]{1,2}[\s\S]*?\[{1,2}\s*/\s*STATE_JSON\s*\]{1,2}\s*(?:\*\*|`{1,3})?"""
    )
    private val WRAPPED_INLINE_STATE_JSON_REGEX = Regex(
        """(?is)(?:\*\*|`{1,3})?\s*\[{1,2}\s*STATE_JSON\s*:?\s*\{[\s\S]*?\}\s*\]{1,3}\s*(?:\*\*|`{1,3})?"""
    )
    private val UNCLOSED_STATE_JSON_REGEX = Regex(
        """(?is)(?:\*\*|`{1,3})?\s*\[{1,2}\s*/?\s*STATE_JSON\b[\s\S]*$"""
    )
    private val LINE_START_BARE_STATE_JSON_REGEX = Regex(
        """(?im)^[ \t]*(?:\*\*|`{1,3})?\s*STATE_JSON\s*:?\s*[\{\[][\s\S]*$"""
    )
    private val LINE_START_STATE_JSON_WORD_ONLY_REGEX = Regex(
        """(?im)^[ \t]*(?:\*\*|`{1,3})?\s*STATE_JSON\s*:?[ \t]*$"""
    )
    private val PAIRED_INTERNAL_BLOCKS_REGEX = Regex(
        """(?is)\[{1,2}\s*(?:CHARACTER_EMOTION|WORLD_ATMOSPHERE|EMOTION_UPDATE|CAST_MEMBER|MEMORY_SAVE)[:\s][^\]]*\]{1,2}[\s\S]*?\[{1,2}\s*/\s*(?:CHARACTER_EMOTION|CHARACTER|WORLD_ATMOSPHERE|EMOTION_UPDATE|CAST_MEMBER|MEMORY_SAVE)[^\]]*\]{1,2}"""
    )
    private val UNCLOSED_LEGACY_INTERNAL_REGEX = Regex(
        """(?is)(?:\[{1,2}\s*STATE\b[\s\S]*$|\[{1,2}\s*CHARACTER_EMOTION[\s\S]*$|\[{1,2}\s*ACTIVE_MEMORY_CALL[\s\S]*$|\[{1,2}\s*MEMORY_SAVE[\s\S]*$|\[{1,2}\s*CAST_MEMBER[\s\S]*$|\[{1,2}\s*WORLD_ATMOSPHERE[\s\S]*$|\[{1,2}\s*EMOTION_UPDATE[\s\S]*$)"""
    )

    // Balanced bracketed internal tag headers scanned quote- & bracket-depth-aware
    private val BALANCED_TAG_HEADER_REGEX = Regex(
        """(?i)(?:\*\*|`)?\[{1,2}\s*/?\s*(?:STATE_JSON|STATE(?=\s)|MEMORY_SAVE|CHARACTER_EMOTION|CAST_MEMBER|WORLD_ATMOSPHERE|EMOTION_UPDATE|ACTIVE_MEMORY_CALL)\b"""
    )

    private val FENCED_CODE_BLOCK_REGEX = Regex(
        """(?is)```(?:json)?\s*([\s\S]*?)```"""
    )
    private val UNCLOSED_TRAILING_FENCE_REGEX = Regex(
        """(?is)```(?:json)?\s*\{[\s\S]*$"""
    )
    private val TRAILING_BARE_JSON_LINE_REGEX = Regex(
        """(?is)(?:^|\n)[ \t]*(?:\*\*|`)?(\{[\s\S]*\})(?:\*\*|`)?[ \t]*$"""
    )
    private val UNCLOSED_TRAILING_BARE_JSON_REGEX = Regex(
        """(?is)(?:^|\n)[ \t]*\{\s*"(?:emo|mood|dom|int|aff|trs|skip|reapp|delta|scene_time|cast_emo|cast_updates|cast_new|primary_emotions|primary_emotion|relationship_axes|world_atmosphere|story_skip|emotion_deltas)"\s*:[\s\S]*$"""
    )

    // Strict protocol JSON fingerprint:
    // - Strong unambiguous protocol keys, OR
    // - Compact P5 `"dom"` paired with any companion state key (`int`/`aff`/`trs`/`cast_emo`/`skip`/`reapp`/`delta`/`scene_time`)
    private val STRONG_PROTOCOL_JSON_KEY_REGEX = Regex(
        """(?i)"(?:emo|cast_emo|cast_updates|cast_new|scene_time|reapp|primary_emotions|primary_emotion|secondary_emotion|dominant_emotion|relationship_axes|world_atmosphere|story_skip|emotion_deltas|affection_delta|trust_delta)"\s*:"""
    )
    private val COMPACT_DOM_KEY_REGEX = Regex("""(?i)"dom"\s*:""")
    private val COMPACT_COMPANION_KEY_REGEX = Regex(
        """(?i)"(?:int|aff|trs|skip|reapp|delta|cast_emo|mood|trust|affection|hurt|tension)"\s*:"""
    )
    private val COMPACT_AFF_TRS_PAIR_REGEX = Regex(
        """(?is)(?:"aff"\s*:[\s\S]*"trs"\s*:|"trs"\s*:[\s\S]*"aff"\s*:|"aff"\s*:[\s\S]*"dom"\s*:|"trs"\s*:[\s\S]*"dom"\s*:)"""
    )

    // Dangling protocol tails left when a stream cuts off mid-tag (e.g. `[[`, `[STATE`, `{"dom":`)
    private val DANGLING_PROTOCOL_TAIL_REGEX = Regex(
        """(?is)(?:^|\s)(?:\[\[\s*(?:S(?:T(?:A(?:T(?:E(?:_(?:J(?:S(?:O(?:N)?)?)?)?)?)?)?)?)?)?|\[\s*(?:STATE(?:_J(?:S(?:O(?:N)?)?)?)?|ACTIVE_MEMORY_CALL|CHARACTER_EMOTION|CAST_MEMBER|MEMORY_SAVE|WORLD_ATMOSPHERE|EMOTION_UPDATE)|```(?:json)?|\{\s*"(?:dom|emo|aff|trs|cast_emo|skip|reapp)"\s*:?)[ \t]*$"""
    )
    private val TRAILING_ORPHAN_DIVIDER_REGEX = Regex("""(?m)(?:\n[ \t]*(?:---+|___+|\*\*\*+)[ \t]*)+$""")
    private val MULTI_BLANK_LINES_REGEX = Regex("""\n{3,}""")

    internal fun containsProtocolJsonSignature(candidate: String): Boolean {
        if (candidate.isBlank()) return false
        if (STRONG_PROTOCOL_JSON_KEY_REGEX.containsMatchIn(candidate)) return true
        if (COMPACT_DOM_KEY_REGEX.containsMatchIn(candidate) &&
            COMPACT_COMPANION_KEY_REGEX.containsMatchIn(candidate)
        ) {
            return true
        }
        return COMPACT_AFF_TRS_PAIR_REGEX.containsMatchIn(candidate)
    }

    /**
     * Checks whether a short pending buffer at EOF looks like an incomplete protocol prefix
     * (`[`, `[[`, `[S`, `[[S`, `<t`, `` ` ``, `` ``` ``, `**[`, etc.) that must NEVER be flushed.
     */
    fun isLikelyDanglingProtocolPrefix(pendingText: String): Boolean {
        if (pendingText.isEmpty()) return false
        val trimmed = pendingText.trimStart()
        if (trimmed.isEmpty()) return false
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower == "[" || lower == "[[" || lower == "<" || lower == "`" || lower == "``" || lower == "```") {
            return true
        }
        if (lower == "*" || lower == "**" || lower == "**[" || lower == "**[[" || lower == "`[" || lower == "`[[") {
            return true
        }
        val compact = lower
            .removePrefix("**")
            .removePrefix("`")
            .replace(Regex("""^(\[{1,2})\s+"""), "$1")
        val prefixes = listOf(
            "<think>", "<reasoning>", "<thought>", "<scratchpad>", "<internal>",
            "[[state_json", "[[/state_json", "[state_json", "[/state_json",
            "[[state ", "[state ", "[[memory_save", "[memory_save",
            "[[character_emotion", "[character_emotion",
            "[[cast_member", "[cast_member",
            "[[world_atmosphere", "[world_atmosphere",
            "[active_memory_call", "[[active_memory_call",
            "[emotion_update", "[[emotion_update",
            "state_json", "```json"
        )
        return prefixes.any { it.startsWith(compact) || compact.startsWith(it) }
    }

    /**
     * Strips all internal protocol tags, reasoning blocks, fenced protocol JSON blocks,
     * bare trailing protocol JSON objects, and truncated protocol tails from [raw].
     */
    fun stripAllInternalProtocols(raw: String): String {
        if (raw.isBlank()) return ""
        var text = raw.replace("\r\n", "\n")
        val hadProtocolMarkers = text.contains('[') || text.contains('<') || text.contains('{') ||
            text.contains('`') || text.contains("STATE_JSON", ignoreCase = true)
        if (!hadProtocolMarkers) {
            return text.replace(MULTI_BLANK_LINES_REGEX, "\n\n").trimEnd()
        }

        // 1. Reasoning / thinking tags
        text = REASONING_BLOCK_REGEX.replace(text, "")
        val unclosedThink = UNCLOSED_REASONING_REGEX.find(text)
        if (unclosedThink != null) {
            val beforeTag = text.substring(0, unclosedThink.range.first).trimEnd()
            text = if (beforeTag.isNotEmpty()) {
                beforeTag
            } else {
                ORPHAN_REASONING_TAG_REGEX.replace(text, "")
            }
        }

        // 2. Paired & inline STATE_JSON (single/double brackets, optional spaces, backtick/bold wrappers)
        text = WRAPPED_PAIRED_STATE_JSON_REGEX.replace(text, "")
        text = WRAPPED_INLINE_STATE_JSON_REGEX.replace(text, "")

        // 3. Balanced quote/brace/bracket-aware stripping for all internal bracketed tags
        //    (handles nested JSON arrays `[...]` inside `[ACTIVE_MEMORY_CALL:...]` and `[CHARACTER_EMOTION:...]`)
        text = stripBalancedInternalBracketTags(text)

        // 4. Legacy paired & unclosed STATE_JSON / internal blocks
        text = PAIRED_INTERNAL_BLOCKS_REGEX.replace(text, "")
        text = UNCLOSED_STATE_JSON_REGEX.replace(text, "")
        text = LINE_START_BARE_STATE_JSON_REGEX.replace(text, "")
        text = LINE_START_STATE_JSON_WORD_ONLY_REGEX.replace(text, "")
        text = UNCLOSED_LEGACY_INTERNAL_REGEX.replace(text, "")

        // 5. Markdown ```json { ... } ``` code fences containing protocol keys
        text = FENCED_CODE_BLOCK_REGEX.replace(text) { match ->
            val inner = match.groupValues.getOrElse(1) { "" }
            if (inner.trimStart().startsWith("{") && containsProtocolJsonSignature(inner)) {
                ""
            } else {
                match.value
            }
        }
        val unclosedFence = UNCLOSED_TRAILING_FENCE_REGEX.find(text)
        if (unclosedFence != null && containsProtocolJsonSignature(unclosedFence.value)) {
            text = text.substring(0, unclosedFence.range.first)
        }

        // 6. Bare trailing JSON objects at end of message containing internal protocol keys
        var safetyPasses = 0
        while (safetyPasses < 4) {
            safetyPasses++
            val bareMatch = TRAILING_BARE_JSON_LINE_REGEX.find(text)
            if (bareMatch != null) {
                val jsonCandidate = bareMatch.groupValues.getOrElse(1) { "" }
                if (containsProtocolJsonSignature(jsonCandidate)) {
                    text = text.substring(0, bareMatch.range.first)
                    continue
                }
            }
            val unclosedBare = UNCLOSED_TRAILING_BARE_JSON_REGEX.find(text)
            if (unclosedBare != null) {
                text = text.substring(0, unclosedBare.range.first)
                continue
            }
            break
        }

        // 7. Truncated trailing protocol prefixes (`[[`, `[STATE`, `{"dom":`)
        val beforeTailStrip = text
        text = DANGLING_PROTOCOL_TAIL_REGEX.replace(text, "")

        // 8. Clean up orphaned `---` dividers left right above a stripped tag
        if (text.length < raw.length) {
            text = TRAILING_ORPHAN_DIVIDER_REGEX.replace(text, "")
        }

        // Preserve behavior when nothing was stripped vs something was stripped
        if (text.isEmpty() && beforeTailStrip.isNotEmpty() && !isLikelyDanglingProtocolPrefix(beforeTailStrip)) {
            text = beforeTailStrip
        }

        return text
            .replace(MULTI_BLANK_LINES_REGEX, "\n\n")
            .trimEnd()
    }

    /**
     * Scans and removes any bracketed internal tag (`[ACTIVE_MEMORY_CALL: ...]`, `[CHARACTER_EMOTION: ...]`,
     * `[[STATE_JSON {...}]]`, `[STATE_JSON {...}]`, `[[MEMORY_SAVE ...]]`, etc.) using quote-aware
     * balanced `braceDepth` and `bracketDepth` so inner JSON arrays `[...]` never cause tail leakage.
     */
    private fun stripBalancedInternalBracketTags(input: String): String {
        if (!input.contains('[')) return input
        var current = input
        var guard = 0
        while (guard < 24) {
            guard++
            val match = BALANCED_TAG_HEADER_REGEX.find(current) ?: break
            val startIdx = match.range.first
            val matchedText = match.value
            val doubleBracket = matchedText.contains("[[")
            val hadBoldWrapper = matchedText.startsWith("**")
            val hadTickWrapper = matchedText.startsWith("`")

            var i = match.range.last + 1
            var braceDepth = 0
            var bracketDepth = 0
            var inString = false
            var escapeNext = false
            var endIdx = -1

            while (i < current.length) {
                val ch = current[i]
                if (inString) {
                    if (escapeNext) {
                        escapeNext = false
                    } else if (ch == '\\') {
                        escapeNext = true
                    } else if (ch == '"') {
                        inString = false
                    }
                    i++
                    continue
                }
                when (ch) {
                    '"' -> inString = true
                    '{' -> braceDepth++
                    '}' -> if (braceDepth > 0) braceDepth--
                    '[' -> bracketDepth++
                    ']' -> {
                        if (bracketDepth > 0) {
                            bracketDepth--
                        } else if (braceDepth == 0) {
                            if (doubleBracket) {
                                // Consume closing `]]` (and any accidental extra `]` like `]]]`)
                                var closeEnd = i + 1
                                if (closeEnd < current.length && current[closeEnd] == ']') {
                                    closeEnd++
                                    while (closeEnd < current.length && current[closeEnd] == ']') {
                                        closeEnd++
                                    }
                                    endIdx = closeEnd
                                    break
                                } else {
                                    // Tolerate malformed single `]` closing a `[[STATE_JSON ...]` at end or newline
                                    val nextNonSpace = skipSpaces(current, closeEnd)
                                    if (nextNonSpace >= current.length || current[nextNonSpace] == '\n') {
                                        endIdx = closeEnd
                                        break
                                    }
                                }
                            } else {
                                // Single bracket tag closed cleanly
                                var closeEnd = i + 1
                                while (closeEnd < current.length && current[closeEnd] == ']') {
                                    closeEnd++
                                }
                                endIdx = closeEnd
                                break
                            }
                        }
                    }
                }
                i++
            }

            if (endIdx < 0) {
                // Unclosed internal tag running to end of text -> cut from startIdx
                endIdx = current.length
            } else {
                // Absorb trailing wrapper `**` or `` ` `` if it wrapped this tag
                if (hadBoldWrapper && current.startsWith("**", endIdx)) {
                    endIdx += 2
                } else if (hadTickWrapper && endIdx < current.length && current[endIdx] == '`') {
                    endIdx += 1
                }
            }

            current = current.substring(0, startIdx) + current.substring(endIdx)
        }
        return current
    }

    private fun skipSpaces(text: String, from: Int): Int {
        var idx = from
        while (idx < text.length && (text[idx] == ' ' || text[idx] == '\t' || text[idx] == '\r')) {
            idx++
        }
        return idx
    }
}
