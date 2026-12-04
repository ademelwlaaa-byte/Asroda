package com.example.util

/**
 * Merkezi iç protokol, düşünme etiketi ve ham JSON temizleyicisi.
 *
 * Katman 2 (merkezi sanitizer), Katman 3 (Room yazım öncesi) ve Katman 4 (UI güvenlik ağı)
 * için tek doğruluk kaynağıdır (Single Source of Truth).
 */
object ResponseSanitizer {

    private val reasoningBlockRegex = Regex(
        "(?is)<(?:think|reasoning|thought|scratchpad|internal)>.*?</(?:think|reasoning|thought|scratchpad|internal)>"
    )
    private val unclosedReasoningRegex = Regex(
        "(?is)<(?:think|reasoning|thought|scratchpad|internal)>.*$"
    )
    private val closedPairedStateJsonRegex = Regex(
        """(?is)\[{1,2}\s*STATE_JSON\s*\]{1,2}[\s\S]*?\[{1,2}\s*/\s*STATE_JSON\s*\]{1,2}"""
    )
    private val inlineStateJsonObjectRegex = Regex(
        """(?is)\[{1,2}\s*STATE_JSON\s*\{[\s\S]*?\}\s*\]{1,2}"""
    )
    private val unclosedStateJsonRegex = Regex(
        """(?is)\[{1,2}\s*/?\s*STATE_JSON\b[\s\S]*$"""
    )
    private val lineStartBareStateJsonRegex = Regex(
        """(?im)^[ \t]*STATE_JSON\s*:?[\s\S]*$"""
    )
    private val pairedInternalBlocksRegex = Regex(
        """(?is)\[{1,2}(?:CHARACTER_EMOTION|WORLD_ATMOSPHERE|EMOTION_UPDATE)[:\s][^\]]*\]{1,2}[\s\S]*?\[{1,2}/(?:CHARACTER_EMOTION|CHARACTER|WORLD_ATMOSPHERE|EMOTION_UPDATE)[^\]]*\]{1,2}"""
    )
    private val strayInternalTagsRegex = Regex(
        """(?is)(?:\[{1,2}/?(?:CHARACTER_EMOTION|CAST_MEMBER|CHARACTER|WORLD_ATMOSPHERE|EMOTION_UPDATE)(?::\s*[^\]\n]+)?\]{1,2}|\[\[STATE\s+affectionScore=.*?\]\]|\[\[STATE[\s\S]*?\]\]|\[\[MEMORY_SAVE[\s\S]*?\]\]|\[ACTIVE_MEMORY_CALL:[^\n\]]*\]|\[ACTIVE_MEMORY_CALL:[\s\S]*?\)\])"""
    )
    private val unclosedLegacyInternalRegex = Regex(
        """(?is)(?:\[\[STATE\b[\s\S]*$|\[\[?CHARACTER_EMOTION[\s\S]*$|\[ACTIVE_MEMORY_CALL[\s\S]*$|\[\[MEMORY_SAVE[\s\S]*$)"""
    )
    private val protocolJsonKeyRegex = Regex(
        """(?i)"(?:emo|mood|dom|aff|trs|skip|scene_time|cast_emo|cast_updates|cast_new|trust|affection|primary_emotions|primary_emotion|secondary_emotion|dominant_emotion|relationship_axes|world_atmosphere|story_skip|emotion_deltas)"\s*:"""
    )
    private val fencedCodeBlockRegex = Regex(
        """(?is)```(?:json)?\s*([\s\S]*?)```"""
    )
    private val unclosedTrailingFenceRegex = Regex(
        """(?is)```(?:json)?\s*\{[\s\S]*$"""
    )
    private val trailingBareJsonLineRegex = Regex(
        """(?is)(?:^|\n)[ \t]*(\{[\s\S]*\})[ \t]*$"""
    )
    private val unclosedTrailingBareJsonRegex = Regex(
        """(?is)(?:^|\n)[ \t]*\{\s*"(?:emo|mood|dom|aff|trs|skip|scene_time|cast_emo|primary_emotions|primary_emotion|relationship_axes|world_atmosphere|story_skip)"\s*:[\s\S]*$"""
    )
    private val leadingRolePrefixRegex = Regex(
        "^(?:assistant|asistan|model|ai|bot|yanıt|cevap)\\s*:\\s*",
        RegexOption.IGNORE_CASE
    )
    private val multiBlankLinesRegex = Regex("\\n{3,}")

    /**
     * Tüm `[[STATE_JSON]]` türevlerini (kapalı/yarım/tek köşeli/etiketsiz/markdown fence/çıplak JSON),
     * `<think>`/`<reasoning>` bloklarını ve eski iç etiketleri kesin olarak temizler.
     * Normal hikâye anlatısına, parantez içi sahne betimlemelerine (`[gülümseyerek]`) ve
     * normal markdown vurgularına dokunmaz.
     */
    fun stripAllInternalProtocolBlocks(raw: String): String {
        if (raw.isBlank()) return ""
        var text = raw.replace("\r\n", "\n")

        // 1. Reasoning / thinking tags
        text = reasoningBlockRegex.replace(text, "")
        val unclosedThink = unclosedReasoningRegex.find(text)
        if (unclosedThink != null) {
            val beforeTag = text.substring(0, unclosedThink.range.first).trimEnd()
            text = if (beforeTag.isNotEmpty()) {
                beforeTag
            } else {
                text.replace(Regex("(?i)</?(?:think|reasoning|thought|scratchpad|internal)>"), "")
            }
        }

        // 2. Standard, paired, malformed, single-bracket, and unclosed STATE_JSON blocks
        text = closedPairedStateJsonRegex.replace(text, "")
        text = inlineStateJsonObjectRegex.replace(text, "")
        text = unclosedStateJsonRegex.replace(text, "")
        text = lineStartBareStateJsonRegex.replace(text, "")

        // 3. Legacy paired and standalone internal protocol tags
        text = pairedInternalBlocksRegex.replace(text, "")
        text = strayInternalTagsRegex.replace(text, "")
        text = unclosedLegacyInternalRegex.replace(text, "")

        // 4. Markdown ```json { ... } ``` code fences containing protocol keys
        text = fencedCodeBlockRegex.replace(text) { match ->
            val inner = match.groupValues.getOrElse(1) { "" }
            if (inner.trimStart().startsWith("{") && protocolJsonKeyRegex.containsMatchIn(inner)) {
                ""
            } else {
                match.value
            }
        }
        val unclosedFence = unclosedTrailingFenceRegex.find(text)
        if (unclosedFence != null && protocolJsonKeyRegex.containsMatchIn(unclosedFence.value)) {
            text = text.substring(0, unclosedFence.range.first)
        }

        // 5. Bare trailing JSON objects at end of message containing internal protocol keys
        // Loop defensively in case model appended two consecutive protocol JSON blocks.
        var safetyPasses = 0
        while (safetyPasses < 3) {
            safetyPasses++
            val bareMatch = trailingBareJsonLineRegex.find(text)
            if (bareMatch != null) {
                val jsonCandidate = bareMatch.groupValues.getOrElse(1) { "" }
                if (protocolJsonKeyRegex.containsMatchIn(jsonCandidate)) {
                    text = text.substring(0, bareMatch.range.first)
                    continue
                }
            }
            val unclosedBare = unclosedTrailingBareJsonRegex.find(text)
            if (unclosedBare != null) {
                text = text.substring(0, unclosedBare.range.first)
                continue
            }
            break
        }

        return text
            .replace(multiBlankLinesRegex, "\n\n")
            .trimEnd()
    }

    fun sanitizeForDisplay(raw: String): String {
        if (raw.isBlank()) return ""
        var text = stripAllInternalProtocolBlocks(raw).trim()
        text = leadingRolePrefixRegex.replaceFirst(text, "")
        text = multiBlankLinesRegex.replace(text, "\n\n")
        text = MarkdownEmphasisCleaner.clean(text)
        text = StoryDialoguePunctuationNormalizer.normalize(text)
        text = NarrativeTextFormatter.formatWallOfText(text)
        return text.trim()
    }
}
