package com.example.util

import java.util.Locale

/**
 * Katman 1 — Gerçek Zamanlı SSE Gizli Protokol & `<think>` Kalkanı (Yeniden Mimari).
 *
 * SSE akışından gelen 1-3 karakterlik parçalanmış token'ları canlı olarak süzer:
 * 1. `<think>`, `<reasoning>`, `<thought>`, `<scratchpad>`, `<internal>` bloklarını 0 karakter
 *    sızıntısıyla bastırır ve aktifken [isThinking] bayrağını `true` tutar.
 * 2. Boşluk & sarmalayıcı toleranslı önek algılama: `[[STATE_JSON`, `[[ STATE_JSON`, `[STATE_JSON`,
 *    `[ STATE_JSON`, `` `[[STATE_JSON...` ``, `**[[STATE_JSON...**`, `[[STATE `, `[STATE `,
 *    `[[MEMORY_SAVE`, `[MEMORY_SAVE`, `[CHARACTER_EMOTION`, `[CAST_MEMBER`, `[WORLD_ATMOSPHERE`,
 *    `[ACTIVE_MEMORY_CALL`, `[EMOTION_UPDATE`, satır başı `STATE_JSON {`, protokol anahtarlı
 *    ```` ```json ```` blokları ve satır başı çıplak `{"dom":...}` bloklarını 0 sızıntıyla yutar.
 * 3. Hem tek köşeli hem çift köşeli tüm gizli etiketlerde dengeli `braceDepth` + `bracketDepth`
 *    + `inJsonString` takibi yapar; iç JSON dizileri (`[...]`) yüzünden asla erken kapanmaz,
 *    etiket sonrası fazladan `]`, `}`, `` ` ``, `**` artıklarını sessizce yutar.
 * 4. `finish()` akış `[[`, `[S`, `<t`, `` ``` `` gibi yarım protokol parçalarında (uzunluk < 3
 *    olsa bile!) koptuğunda bunları ASLA ekrana sızdırmaz; sondaki yetim `---` ve fazla boş
 *    satırları temizler.
 */
class StreamingTextSanitizer {

    data class SanitizerDelta(
        val visibleDelta: String,
        val isThinking: Boolean
    )

    private enum class Mode {
        NORMAL,
        IN_THINK_TAG,
        IN_HIDDEN_TAG,
        IN_STATE_JSON_TAG,
        IN_CODE_FENCE_LOOKAHEAD,
        IN_CODE_FENCE_HIDDEN,
        IN_BARE_JSON_LOOKAHEAD,
        IN_BARE_JSON_HIDDEN
    }

    private companion object {
        val THINK_OPEN_TAGS = listOf("<think>", "<reasoning>", "<thought>", "<scratchpad>", "<internal>")
        val THINK_CLOSE_BY_OPEN = mapOf(
            "<think>" to "</think>",
            "<reasoning>" to "</reasoning>",
            "<thought>" to "</thought>",
            "<scratchpad>" to "</scratchpad>",
            "<internal>" to "</internal>"
        )
        val STATE_JSON_PREFIXES = listOf(
            "[[state_json",
            "[[/state_json",
            "[state_json",
            "[/state_json"
        )
        val HIDDEN_TAG_PREFIXES = listOf(
            "[[state ",
            "[state ",
            "[[memory_save",
            "[memory_save",
            "[[character_emotion",
            "[character_emotion",
            "[[cast_member",
            "[cast_member",
            "[[world_atmosphere",
            "[world_atmosphere",
            "[[active_memory_call",
            "[active_memory_call",
            "[[emotion_update",
            "[emotion_update"
        )
        val BARE_LINE_PREFIXES = listOf("state_json")
        val PROTOCOL_JSON_KEYS = listOf(
            "\"emo\"",
            "\"mood\"",
            "\"dom\"",
            "\"int\"",
            "\"aff\"",
            "\"trs\"",
            "\"skip\"",
            "\"reapp\"",
            "\"delta\"",
            "\"scene_time\"",
            "\"cast_emo\"",
            "\"cast_updates\"",
            "\"cast_new\"",
            "\"trust\"",
            "\"affection\"",
            "\"primary_emotions\"",
            "\"primary_emotion\"",
            "\"relationship_axes\"",
            "\"world_atmosphere\"",
            "\"story_skip\""
        )
        const val LOOKAHEAD_RELEASE_LIMIT = 56
    }

    private val rawBuffer = StringBuilder()
    private val visibleBuffer = StringBuilder()
    private val pending = StringBuilder()

    private var mode: Mode = Mode.NORMAL
    private var atLineStart: Boolean = true
    private var expectedThinkClose: String = "</think>"
    private var swallowedAnyHiddenTag: Boolean = false

    // Post-tag stray closing punctuation absorber (e.g. extra `]`, `}`, `` ` ``, `*` right after tag close)
    private var absorbTrailingJunkBudget: Int = 0
    private var hiddenHadBoldWrapper: Boolean = false
    private var hiddenHadTickWrapper: Boolean = false

    // Balanced hidden tag tracking (BOTH single-bracket & double-bracket!)
    private var hiddenDoubleBracket: Boolean = false
    private var hiddenBraceDepth: Int = 0
    private var hiddenBracketDepth: Int = 0
    private var hiddenInJsonString: Boolean = false
    private var hiddenEscapeNext: Boolean = false
    private var hiddenTrailingBracket: Boolean = false

    // Dedicated STATE_JSON block tracking (`[[STATE_JSON {...}]]`, `[STATE_JSON {...}]`, `[[STATE_JSON]]{...}[[/STATE_JSON]]`)
    private var stateJsonSawOpeningBrace: Boolean = false
    private var stateJsonBraceDepth: Int = 0
    private var stateJsonBracketDepth: Int = 0
    private var stateJsonInString: Boolean = false
    private var stateJsonEscapeNext: Boolean = false
    private var stateJsonJsonCompleted: Boolean = false
    private val stateJsonTailBuf = StringBuilder()

    // Code fence & bare JSON lookahead tracking
    private val fenceLookaheadBuf = StringBuilder()
    private var fenceClosingTickCount: Int = 0
    private val bareJsonLookaheadBuf = StringBuilder()
    private var bareJsonBraceDepth: Int = 0
    private var bareJsonInString: Boolean = false
    private var bareJsonEscapeNext: Boolean = false

    private val thinkCloseMatchBuf = StringBuilder()

    val isThinking: Boolean
        get() = mode == Mode.IN_THINK_TAG

    val rawFullText: String
        get() = rawBuffer.toString()

    val visibleText: String
        get() = visibleBuffer.toString()

    fun append(chunk: String): SanitizerDelta {
        if (chunk.isEmpty()) {
            return SanitizerDelta(visibleDelta = "", isThinking = isThinking)
        }
        rawBuffer.append(chunk)
        val emitted = StringBuilder()

        for (ch in chunk) {
            when (mode) {
                Mode.IN_THINK_TAG -> processThinkChar(ch)
                Mode.IN_HIDDEN_TAG -> processHiddenTagChar(ch)
                Mode.IN_STATE_JSON_TAG -> processStateJsonChar(ch)
                Mode.IN_CODE_FENCE_LOOKAHEAD -> processCodeFenceLookaheadChar(ch, emitted)
                Mode.IN_CODE_FENCE_HIDDEN -> processCodeFenceHiddenChar(ch)
                Mode.IN_BARE_JSON_LOOKAHEAD -> processBareJsonLookaheadChar(ch, emitted)
                Mode.IN_BARE_JSON_HIDDEN -> processBareJsonHiddenChar(ch)
                Mode.NORMAL -> processNormalChar(ch, emitted)
            }
        }

        if (emitted.isNotEmpty()) {
            visibleBuffer.append(emitted)
        }
        return SanitizerDelta(
            visibleDelta = emitted.toString(),
            isThinking = isThinking
        )
    }

    fun finish(): SanitizerDelta {
        val emitted = StringBuilder()
        when (mode) {
            Mode.NORMAL -> {
                if (pending.isNotEmpty()) {
                    val remaining = pending.toString()
                    pending.setLength(0)
                    if (!ProtocolTagStripper.isLikelyDanglingProtocolPrefix(remaining)) {
                        emitted.append(remaining)
                        visibleBuffer.append(remaining)
                    } else {
                        swallowedAnyHiddenTag = true
                    }
                }
            }
            Mode.IN_CODE_FENCE_LOOKAHEAD -> {
                val buffered = fenceLookaheadBuf.toString()
                fenceLookaheadBuf.setLength(0)
                val trimmedStart = buffered.trimStart()
                if (!containsProtocolJsonKey(buffered) &&
                    !trimmedStart.startsWith("```json", ignoreCase = true) &&
                    trimmedStart != "```"
                ) {
                    emitted.append(buffered)
                    visibleBuffer.append(buffered)
                } else {
                    swallowedAnyHiddenTag = true
                }
                mode = Mode.NORMAL
            }
            Mode.IN_BARE_JSON_LOOKAHEAD -> {
                val buffered = bareJsonLookaheadBuf.toString()
                bareJsonLookaheadBuf.setLength(0)
                if (!containsProtocolJsonKey(buffered) && !looksLikePartialProtocolKey(buffered)) {
                    emitted.append(buffered)
                    visibleBuffer.append(buffered)
                } else {
                    swallowedAnyHiddenTag = true
                }
                mode = Mode.NORMAL
            }
            else -> {
                // Never flush unclosed think / state_json / hidden protocol blocks!
                swallowedAnyHiddenTag = true
                pending.setLength(0)
                thinkCloseMatchBuf.setLength(0)
                stateJsonTailBuf.setLength(0)
                fenceLookaheadBuf.setLength(0)
                bareJsonLookaheadBuf.setLength(0)
                if (mode == Mode.IN_THINK_TAG) {
                    mode = Mode.NORMAL
                }
            }
        }

        // Clean trailing orphaned `---` dividers and excess blank lines left behind by swallowed tags
        if (swallowedAnyHiddenTag && visibleBuffer.isNotEmpty()) {
            val cleaned = cleanTrailingArtifactsAfterSwallow(visibleBuffer.toString())
            if (cleaned != visibleBuffer.toString()) {
                visibleBuffer.setLength(0)
                visibleBuffer.append(cleaned)
            }
        }

        return SanitizerDelta(
            visibleDelta = emitted.toString(),
            isThinking = false
        )
    }

    private fun cleanTrailingArtifactsAfterSwallow(text: String): String {
        var result = text
        result = result.replace(Regex("""(?m)(?:\n[ \t]*(?:---+|___+|\*\*\*+)[ \t]*)+$"""), "")
        result = result.replace(Regex("""\n{3,}"""), "\n\n")
        return result.trimEnd()
    }

    private fun emitChar(ch: Char, emitted: StringBuilder) {
        emitted.append(ch)
        atLineStart = (ch == '\n' || ch == '\r')
    }

    private fun emitString(text: String, emitted: StringBuilder) {
        if (text.isEmpty()) return
        emitted.append(text)
        val last = text.last()
        atLineStart = (last == '\n' || last == '\r')
    }

    private fun processThinkChar(ch: Char) {
        thinkCloseMatchBuf.append(ch)
        val closeLen = expectedThinkClose.length
        if (thinkCloseMatchBuf.length > closeLen) {
            thinkCloseMatchBuf.delete(0, thinkCloseMatchBuf.length - closeLen)
        }
        if (thinkCloseMatchBuf.length == closeLen &&
            thinkCloseMatchBuf.toString().equals(expectedThinkClose, ignoreCase = true)
        ) {
            thinkCloseMatchBuf.setLength(0)
            mode = Mode.NORMAL
            atLineStart = true
        }
    }

    private fun enterStateJsonMode() {
        swallowedAnyHiddenTag = true
        stateJsonSawOpeningBrace = false
        stateJsonBraceDepth = 0
        stateJsonBracketDepth = 0
        stateJsonInString = false
        stateJsonEscapeNext = false
        stateJsonJsonCompleted = false
        stateJsonTailBuf.setLength(0)
        pending.setLength(0)
        mode = Mode.IN_STATE_JSON_TAG
    }

    private fun processStateJsonChar(ch: Char) {
        if (!stateJsonJsonCompleted) {
            if (stateJsonInString) {
                if (stateJsonEscapeNext) {
                    stateJsonEscapeNext = false
                } else if (ch == '\\') {
                    stateJsonEscapeNext = true
                } else if (ch == '"') {
                    stateJsonInString = false
                }
                return
            }

            when (ch) {
                '"' -> if (stateJsonSawOpeningBrace) stateJsonInString = true
                '{' -> {
                    stateJsonSawOpeningBrace = true
                    stateJsonBraceDepth++
                }
                '}' -> {
                    if (stateJsonBraceDepth > 0) {
                        stateJsonBraceDepth--
                        if (stateJsonSawOpeningBrace && stateJsonBraceDepth == 0) {
                            stateJsonJsonCompleted = true
                            stateJsonTailBuf.setLength(0)
                        }
                    }
                }
                '[' -> if (stateJsonSawOpeningBrace) stateJsonBracketDepth++
                ']' -> if (stateJsonSawOpeningBrace && stateJsonBracketDepth > 0) stateJsonBracketDepth--
            }
            return
        }

        // [[STATE_JSON]] always appears at the end of a response; staying latched after JSON close
        // swallows closing `]]`, `]]]`, `[[/STATE_JSON]]`, trailing `` ` `` / `**`, and any duplicate JSON.
        stateJsonTailBuf.append(ch)
        if (stateJsonTailBuf.length > 32) {
            stateJsonTailBuf.delete(0, stateJsonTailBuf.length - 32)
        }
    }

    private fun processHiddenTagChar(ch: Char) {
        if (hiddenInJsonString) {
            if (hiddenEscapeNext) {
                hiddenEscapeNext = false
            } else if (ch == '\\') {
                hiddenEscapeNext = true
            } else if (ch == '"') {
                hiddenInJsonString = false
            }
            hiddenTrailingBracket = false
            return
        }

        when (ch) {
            '"' -> {
                hiddenInJsonString = true
                hiddenTrailingBracket = false
            }
            '{' -> {
                hiddenBraceDepth++
                hiddenTrailingBracket = false
            }
            '}' -> {
                if (hiddenBraceDepth > 0) hiddenBraceDepth--
                hiddenTrailingBracket = false
            }
            '[' -> {
                hiddenBracketDepth++
                hiddenTrailingBracket = false
            }
            ']' -> {
                if (hiddenBracketDepth > 0) {
                    hiddenBracketDepth--
                    hiddenTrailingBracket = false
                } else if (hiddenBraceDepth > 0) {
                    // Still inside a JSON object -> cannot be outer tag close
                    hiddenTrailingBracket = false
                } else if (hiddenDoubleBracket) {
                    if (hiddenTrailingBracket) {
                        exitHiddenTagCleanly()
                    } else {
                        hiddenTrailingBracket = true
                    }
                } else {
                    exitHiddenTagCleanly()
                }
            }
            '\n' -> {
                if (hiddenDoubleBracket && hiddenTrailingBracket && hiddenBraceDepth == 0 && hiddenBracketDepth == 0) {
                    // Model emitted malformed single `]` on a `[[TAG ...]` right before newline
                    exitHiddenTagCleanly()
                    atLineStart = true
                } else {
                    hiddenTrailingBracket = false
                }
            }
            else -> {
                hiddenTrailingBracket = false
            }
        }
    }

    private fun exitHiddenTagCleanly() {
        hiddenTrailingBracket = false
        hiddenDoubleBracket = false
        hiddenBraceDepth = 0
        hiddenBracketDepth = 0
        hiddenInJsonString = false
        hiddenEscapeNext = false
        absorbTrailingJunkBudget = if (hiddenHadBoldWrapper) 4 else if (hiddenHadTickWrapper) 3 else 2
        mode = Mode.NORMAL
    }

    private fun processCodeFenceLookaheadChar(ch: Char, emitted: StringBuilder) {
        fenceLookaheadBuf.append(ch)
        val text = fenceLookaheadBuf.toString()

        if (containsProtocolJsonKey(text)) {
            swallowedAnyHiddenTag = true
            fenceLookaheadBuf.setLength(0)
            fenceClosingTickCount = 0
            mode = Mode.IN_CODE_FENCE_HIDDEN
            return
        }

        if (text.length > 6 && text.endsWith("```")) {
            fenceLookaheadBuf.setLength(0)
            mode = Mode.NORMAL
            emitString(text, emitted)
            return
        }

        val firstNewline = text.indexOf('\n')
        if (firstNewline >= 0) {
            val header = text.substring(3, firstNewline).trim().lowercase(Locale.ROOT)
            val body = text.substring(firstNewline + 1)
            val isJsonOrPlainFence = header.isEmpty() || header == "json"
            val trimmedBody = body.trimStart()
            if (!isJsonOrPlainFence || (trimmedBody.isNotEmpty() && !trimmedBody.startsWith("{"))) {
                fenceLookaheadBuf.setLength(0)
                mode = Mode.NORMAL
                emitString(text, emitted)
                return
            }
            if (trimmedBody.length >= LOOKAHEAD_RELEASE_LIMIT && !looksLikePartialProtocolKey(trimmedBody)) {
                fenceLookaheadBuf.setLength(0)
                mode = Mode.NORMAL
                emitString(text, emitted)
                return
            }
        } else if (text.length > 16) {
            fenceLookaheadBuf.setLength(0)
            mode = Mode.NORMAL
            emitString(text, emitted)
        }
    }

    private fun processCodeFenceHiddenChar(ch: Char) {
        if (ch == '`') {
            fenceClosingTickCount++
            if (fenceClosingTickCount >= 3) {
                fenceClosingTickCount = 0
                absorbTrailingJunkBudget = 2
                mode = Mode.NORMAL
                atLineStart = false
            }
        } else {
            fenceClosingTickCount = 0
        }
    }

    private fun processBareJsonLookaheadChar(ch: Char, emitted: StringBuilder) {
        bareJsonLookaheadBuf.append(ch)
        val text = bareJsonLookaheadBuf.toString()

        if (containsProtocolJsonKey(text)) {
            swallowedAnyHiddenTag = true
            bareJsonBraceDepth = 0
            bareJsonInString = false
            bareJsonEscapeNext = false
            mode = Mode.IN_BARE_JSON_HIDDEN
            bareJsonLookaheadBuf.setLength(0)
            for (c in text) {
                if (mode == Mode.IN_BARE_JSON_HIDDEN) {
                    processBareJsonHiddenChar(c)
                }
            }
            return
        }

        val afterBrace = text.substring(1).trimStart()
        val invalidForJson = (afterBrace.isNotEmpty() && afterBrace[0] != '"') ||
            (text.length >= LOOKAHEAD_RELEASE_LIMIT && !looksLikePartialProtocolKey(text))

        if (invalidForJson) {
            bareJsonLookaheadBuf.setLength(0)
            mode = Mode.NORMAL
            emitString(text, emitted)
        }
    }

    private fun processBareJsonHiddenChar(ch: Char) {
        if (bareJsonInString) {
            if (bareJsonEscapeNext) {
                bareJsonEscapeNext = false
            } else if (ch == '\\') {
                bareJsonEscapeNext = true
            } else if (ch == '"') {
                bareJsonInString = false
            }
            return
        }
        when (ch) {
            '"' -> bareJsonInString = true
            '{' -> bareJsonBraceDepth++
            '}' -> {
                if (bareJsonBraceDepth > 0) {
                    bareJsonBraceDepth--
                    if (bareJsonBraceDepth == 0) {
                        absorbTrailingJunkBudget = 2
                        mode = Mode.NORMAL
                        atLineStart = false
                    }
                }
            }
        }
    }

    private fun processNormalChar(ch: Char, emitted: StringBuilder) {
        // Swallow stray extra `]`, `}`, `` ` ``, `*` immediately after a closed hidden tag
        if (absorbTrailingJunkBudget > 0 && pending.isEmpty()) {
            val isStrayCloser = ch == ']' || ch == '}' ||
                (hiddenHadTickWrapper && ch == '`') ||
                (hiddenHadBoldWrapper && ch == '*')
            if (isStrayCloser) {
                absorbTrailingJunkBudget--
                return
            } else {
                absorbTrailingJunkBudget = 0
                hiddenHadBoldWrapper = false
                hiddenHadTickWrapper = false
            }
        }

        if (pending.isEmpty()) {
            when {
                ch == '<' || ch == '[' -> {
                    pending.append(ch)
                }
                ch == '`' -> {
                    // Catches both line-start ```json fences and inline `[[STATE_JSON...]]`
                    pending.append(ch)
                }
                ch == '*' && atLineStart -> {
                    // Catches line-start `**[[STATE_JSON...]]**` while releasing normal `*eylem*` immediately on char 2
                    pending.append(ch)
                }
                ch == '{' && atLineStart -> {
                    bareJsonLookaheadBuf.setLength(0)
                    bareJsonLookaheadBuf.append(ch)
                    mode = Mode.IN_BARE_JSON_LOOKAHEAD
                }
                (ch == 'S' || ch == 's') && atLineStart -> {
                    pending.append(ch)
                }
                ch == ' ' || ch == '\t' -> {
                    emitted.append(ch)
                }
                else -> {
                    emitChar(ch, emitted)
                }
            }
            return
        }

        pending.append(ch)
        val rawPending = pending.toString()

        // 0. Check markdown code fence start (` ``` `)
        if (rawPending == "```") {
            pending.setLength(0)
            fenceLookaheadBuf.setLength(0)
            fenceLookaheadBuf.append("```")
            mode = Mode.IN_CODE_FENCE_LOOKAHEAD
            return
        }
        if (rawPending.all { it == '`' } && rawPending.length < 3) {
            return
        }

        // Normalize optional bold (`**`), backtick (`` ` ``), and inner whitespace after `[` / `[[`
        val hadBold = rawPending.startsWith("**")
        val hadTick = rawPending.startsWith("`") && !rawPending.startsWith("``")
        val unwrapped = when {
            hadBold -> rawPending.substring(2)
            hadTick -> rawPending.substring(1)
            else -> rawPending
        }
        // Keep buffering `*` only if it can become `**[` or `**S`
        if (rawPending == "*" || rawPending == "**") {
            return
        }
        if (hadBold && unwrapped.isNotEmpty() && unwrapped[0] != '[' && unwrapped[0] != 'S' && unwrapped[0] != 's') {
            pending.setLength(0)
            emitString(rawPending, emitted)
            return
        }
        if (hadTick && unwrapped.isNotEmpty() && unwrapped[0] != '[' && unwrapped[0] != '`' && unwrapped[0] != 'S' && unwrapped[0] != 's') {
            pending.setLength(0)
            emitString(rawPending, emitted)
            return
        }

        // Collapse spaces right after `[` or `[[` so `[[ state_json` & `[ state_json` match seamlessly
        val normalizedLower = normalizeBracketWhitespace(unwrapped).lowercase(Locale.ROOT)

        // 1. Check exact think/reasoning open tag match
        for (openTag in THINK_OPEN_TAGS) {
            if (normalizedLower == openTag) {
                expectedThinkClose = THINK_CLOSE_BY_OPEN[openTag] ?: "</think>"
                thinkCloseMatchBuf.setLength(0)
                pending.setLength(0)
                mode = Mode.IN_THINK_TAG
                return
            }
        }

        // 2. Check exact STATE_JSON tag match (bracketed or line-start bare `STATE_JSON`)
        for (statePrefix in STATE_JSON_PREFIXES) {
            if (normalizedLower == statePrefix) {
                hiddenHadBoldWrapper = hadBold
                hiddenHadTickWrapper = hadTick
                enterStateJsonMode()
                return
            }
        }
        for (barePrefix in BARE_LINE_PREFIXES) {
            if (normalizedLower == barePrefix) {
                hiddenHadBoldWrapper = hadBold
                hiddenHadTickWrapper = hadTick
                enterStateJsonMode()
                return
            }
        }

        // 3. Check exact legacy/internal hidden tag prefix match
        for (hiddenPrefix in HIDDEN_TAG_PREFIXES) {
            if (normalizedLower == hiddenPrefix) {
                swallowedAnyHiddenTag = true
                hiddenHadBoldWrapper = hadBold
                hiddenHadTickWrapper = hadTick
                hiddenDoubleBracket = hiddenPrefix.startsWith("[[")
                hiddenBraceDepth = 0
                hiddenBracketDepth = 0
                hiddenInJsonString = false
                hiddenEscapeNext = false
                hiddenTrailingBracket = false
                pending.setLength(0)
                mode = Mode.IN_HIDDEN_TAG
                return
            }
        }

        // 4. Still a potential prefix of any think, state_json, bare line-start, or hidden tag? Keep buffering.
        val couldBeThink = !hadBold && !hadTick && THINK_OPEN_TAGS.any { it.startsWith(normalizedLower) }
        val couldBeState = STATE_JSON_PREFIXES.any { it.startsWith(normalizedLower) }
        val couldBeHidden = HIDDEN_TAG_PREFIXES.any { it.startsWith(normalizedLower) }
        val couldBeBare = BARE_LINE_PREFIXES.any { it.startsWith(normalizedLower) }
        if (couldBeThink || couldBeState || couldBeHidden || couldBeBare) {
            return
        }

        // 5. Prefix diverged (e.g. `[g` from `[gülümseyerek]`, `Se` from `Selam`, `<3`):
        // Release the safe prefix, re-checking if the last character itself starts a new tag.
        pending.setLength(0)
        if (ch == '<' || ch == '[') {
            emitString(rawPending.substring(0, rawPending.length - 1), emitted)
            pending.append(ch)
        } else {
            emitString(rawPending, emitted)
        }
    }

    private fun normalizeBracketWhitespace(text: String): String {
        if (text.isEmpty() || text[0] != '[') return text
        var idx = 0
        while (idx < text.length && idx < 2 && text[idx] == '[') idx++
        val brackets = text.substring(0, idx)
        var restStart = idx
        while (restStart < text.length && (text[restStart] == ' ' || text[restStart] == '\t')) {
            restStart++
        }
        return brackets + text.substring(restStart)
    }

    private fun containsProtocolJsonKey(text: String): Boolean {
        val lower = text.lowercase(Locale.ROOT)
        return PROTOCOL_JSON_KEYS.any { key ->
            val idx = lower.indexOf(key)
            idx >= 0 && lower.indexOf(':', idx + key.length).let { colonIdx ->
                colonIdx >= 0 && lower.substring(idx + key.length, colonIdx).isBlank()
            }
        }
    }

    private fun looksLikePartialProtocolKey(text: String): Boolean {
        val lower = text.lowercase(Locale.ROOT)
        val firstQuote = lower.indexOf('"')
        if (firstQuote < 0) return lower.trim().startsWith("{")
        val tail = lower.substring(firstQuote)
        return PROTOCOL_JSON_KEYS.any { key ->
            key.startsWith(tail) || tail.startsWith(key)
        }
    }
}
