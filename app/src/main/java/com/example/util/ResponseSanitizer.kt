package com.example.util

/**
 * Merkezi iç protokol, düşünme etiketi ve ham JSON temizleyicisi.
 *
 * Katman 2 (merkezi sanitizer), Katman 3 (Room yazım öncesi) ve Katman 4 (UI güvenlik ağı)
 * için [ProtocolTagStripper] üzerinden tek doğruluk kaynağıdır (Single Source of Truth).
 */
object ResponseSanitizer {

    private val leadingRolePrefixRegex = Regex(
        "^(?:assistant|asistan|model|ai|bot|yanıt|cevap)\\s*:\\s*",
        RegexOption.IGNORE_CASE
    )
    private val multiBlankLinesRegex = Regex("\\n{3,}")

    /**
     * Tüm `[[STATE_JSON]]` türevlerini (kapalı/yarım/tek köşeli/boşluklu/sarmalı/markdown fence/çıplak JSON),
     * `<think>`/`<reasoning>` bloklarını ve iç protokol etiketlerini [ProtocolTagStripper] ile temizler.
     */
    fun stripAllInternalProtocolBlocks(raw: String): String {
        return ProtocolTagStripper.stripAllInternalProtocols(raw)
    }

    fun sanitizeForDisplay(raw: String): String {
        if (raw.isBlank()) return ""
        var text = ProtocolTagStripper.stripAllInternalProtocols(raw).trim()
        text = leadingRolePrefixRegex.replaceFirst(text, "")
        text = multiBlankLinesRegex.replace(text, "\n\n")
        text = MarkdownEmphasisCleaner.clean(text)
        text = StoryDialoguePunctuationNormalizer.normalize(text)
        text = NarrativeTextFormatter.formatWallOfText(text)
        return text.trim()
    }
}
