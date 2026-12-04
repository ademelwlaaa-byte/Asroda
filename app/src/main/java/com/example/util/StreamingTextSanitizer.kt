package com.example.util

/**
 * Katman 1 — Gerçek Zamanlı SSE Gizli Protokol & `<think>` Kalkanı.
 *
 * SSE akışından gelen 1-3 karakterlik parçalanmış token'ları canlı olarak süzer:
 * 1. `<think>...</think>`, `<reasoning>...</reasoning>` vb. blokları 0 karakter sızıntısıyla
 *    bastırır ve aktifken [isThinking] bayrağını `true` tutar.
 * 2. `[[STATE_JSON]]{...}[[/STATE_JSON]]`, `[[STATE_JSON {...}]]`, `[STATE_JSON {...}]`,
 *    satır başı `STATE_JSON: {...}`, markdown ```` ```json ```` protokol blokları ve çıplak
 *    satır sonu `\n{"emo":...}` bloklarını ilk tetikleyici karakterden itibaren lookahead
 *    tamponuyla yakalar; 0 karakter sızıntısıyla yutar, ham yanıtı [rawFullText] içinde korur.
 * 3. Normal köşeli parantez ifadelerini (ör. `[gülümseyerek]`, `[fısıldayarak]`) ve normal
 *    hikâye metnini önek eşleşmesi bozulduğu anda ekrana anında serbest bırakır.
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
            "[[memory_save",
            "[[character_emotion",
            "[[cast_member",
            "[[world_atmosphere",
            "[character_emotion",
            "[cast_member",
            "[world_atmosphere",
            "[active_memory_call",
            "[emotion_update"
        )
        val BARE_LINE_PREFIXES = listOf("state_json")
        val PROTOCOL_JSON_KEYS = listOf(
            "\"emo\"",
            "\"mood\"",
            "\"dom\"",
            "\"aff\"",
            "\"trs\"",
            "\"skip\"",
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
        const val LOOKAHEAD_RELEASE_LIMIT = 48
    }

    private val rawBuffer = StringBuilder()
    private val visibleBuffer = StringBuilder()
    private val pending = StringBuilder()

    private var mode: Mode = Mode.NORMAL
    private var atLineStart: Boolean = true
    private var expectedThinkClose: String = "</think>"

    // Legacy hidden tag tracking
    private var hiddenDoubleBracket: Boolean = false
    private var hiddenBraceDepth: Int = 0
    private var hiddenInJsonString: Boolean = false
    private var hiddenEscapeNext: Boolean = false
    private var hiddenTrailingBracket: Boolean = false

    // Dedicated STATE_JSON block tracking (handles both `[[STATE_JSON {...}]]` and `[[STATE_JSON]]{...}[[/STATE_JSON]]`)
    private var stateJsonSawOpeningBrace: Boolean = false
    private var stateJsonBraceDepth: Int = 0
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

    private var thinkCloseMatchBuf = StringBuilder()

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
                    if (!looksLikeHiddenOrThinkStart(remaining)) {
                        emitted.append(remaining)
                        visibleBuffer.append(remaining)
                    }
                }
            }
            Mode.IN_CODE_FENCE_LOOKAHEAD -> {
                val buffered = fenceLookaheadBuf.toString()
                fenceLookaheadBuf.setLength(0)
                if (!containsProtocolJsonKey(buffered) && !buffered.trimStart().startsWith("```json", ignoreCase = true)) {
                    emitted.append(buffered)
                    visibleBuffer.append(buffered)
                }
                mode = Mode.NORMAL
            }
            Mode.IN_BARE_JSON_LOOKAHEAD -> {
                val buffered = bareJsonLookaheadBuf.toString()
                bareJsonLookaheadBuf.setLength(0)
                if (!containsProtocolJsonKey(buffered) && !looksLikePartialProtocolKey(buffered)) {
                    emitted.append(buffered)
                    visibleBuffer.append(buffered)
                }
                mode = Mode.NORMAL
            }
            else -> {
                // Never flush unclosed think / state_json / hidden protocol blocks!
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
        return SanitizerDelta(
            visibleDelta = emitted.toString(),
            isThinking = false
        )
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
        stateJsonSawOpeningBrace = false
        stateJsonBraceDepth = 0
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
                            // Balanced JSON payload finished; now keep swallowing closing `]]` or `[[/STATE_JSON]]`
                            // (or stay frozen through trailing whitespace/protocol end)
                            stateJsonJsonCompleted = true
                            stateJsonTailBuf.setLength(0)
                        }
                    }
                }
            }
            return
        }

        // After the JSON payload closed (`}`), consume closing `]]` or `[[/STATE_JSON]]` tags silently.
        // Because [[STATE_JSON]] is always at the end of a response, stay permanently latched inside
        // IN_STATE_JSON_TAG unless an explicit closing tag finishes and a fresh non-protocol narrative
        // line follows — wait: staying latched prevents ANY malformed duplicate trailing JSON or
        // stray `[[/STATE_JSON]]` from ever leaking!
        stateJsonTailBuf.append(ch)
        if (stateJsonTailBuf.length > 32) {
            stateJsonTailBuf.delete(0, stateJsonTailBuf.length - 32)
        }
    }

    private fun processHiddenTagChar(ch: Char) {
        if (hiddenDoubleBracket) {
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
                ']' -> {
                    if (hiddenBraceDepth <= 0) {
                        if (hiddenTrailingBracket) {
                            hiddenTrailingBracket = false
                            hiddenDoubleBracket = false
                            hiddenBraceDepth = 0
                            mode = Mode.NORMAL
                        } else {
                            hiddenTrailingBracket = true
                        }
                    } else {
                        hiddenTrailingBracket = false
                    }
                }
                else -> {
                    hiddenTrailingBracket = false
                }
            }
        } else {
            if (ch == ']') {
                mode = Mode.NORMAL
            }
        }
    }

    private fun processCodeFenceLookaheadChar(ch: Char, emitted: StringBuilder) {
        fenceLookaheadBuf.append(ch)
        val text = fenceLookaheadBuf.toString()

        if (containsProtocolJsonKey(text)) {
            fenceLookaheadBuf.setLength(0)
            fenceClosingTickCount = 0
            mode = Mode.IN_CODE_FENCE_HIDDEN
            return
        }

        // Check if this fence closed early without protocol keys
        if (text.length > 6 && text.endsWith("```")) {
            fenceLookaheadBuf.setLength(0)
            mode = Mode.NORMAL
            emitString(text, emitted)
            return
        }

        // Once we've read past the header line + enough body chars to decide:
        val firstNewline = text.indexOf('\n')
        if (firstNewline >= 0) {
            val header = text.substring(3, firstNewline).trim().lowercase(java.util.Locale.ROOT)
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
            // Switch to hidden bare JSON tracking, replaying brace state from buffered text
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

        // If clearly NOT JSON object key syntax (e.g. `{normal text}`), release immediately
        val afterBrace = text.substring(1).trimStart()
        val invalidForJson = (afterBrace.isNotEmpty() && afterBrace[0] != '"') ||
            text.length >= LOOKAHEAD_RELEASE_LIMIT && !looksLikePartialProtocolKey(text)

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
                        mode = Mode.NORMAL
                        atLineStart = false
                    }
                }
            }
        }
    }

    private fun processNormalChar(ch: Char, emitted: StringBuilder) {
        if (pending.isEmpty()) {
            when {
                ch == '<' || ch == '[' -> {
                    pending.append(ch)
                }
                ch == '`' && atLineStart -> {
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
                    // Keep atLineStart true across leading indentation so indented `{` or ` ``` ` is still caught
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
        val lower = rawPending.lowercase(java.util.Locale.ROOT)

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

        // 1. Check exact think/reasoning open tag match
        for (openTag in THINK_OPEN_TAGS) {
            if (lower == openTag) {
                expectedThinkClose = THINK_CLOSE_BY_OPEN[openTag] ?: "</think>"
                thinkCloseMatchBuf.setLength(0)
                pending.setLength(0)
                mode = Mode.IN_THINK_TAG
                return
            }
        }

        // 2. Check exact STATE_JSON tag match (bracketed or line-start bare `STATE_JSON`)
        for (statePrefix in STATE_JSON_PREFIXES) {
            if (lower == statePrefix) {
                enterStateJsonMode()
                return
            }
        }
        for (barePrefix in BARE_LINE_PREFIXES) {
            if (lower == barePrefix) {
                enterStateJsonMode()
                return
            }
        }

        // 3. Check exact legacy hidden tag prefix match
        for (hiddenPrefix in HIDDEN_TAG_PREFIXES) {
            if (lower == hiddenPrefix) {
                hiddenDoubleBracket = hiddenPrefix.startsWith("[[")
                hiddenBraceDepth = 0
                hiddenInJsonString = false
                hiddenEscapeNext = false
                hiddenTrailingBracket = false
                pending.setLength(0)
                mode = Mode.IN_HIDDEN_TAG
                return
            }
        }

        // 4. Still a potential prefix of any think, state_json, bare line-start, or hidden tag? Keep buffering.
        val couldBeThink = THINK_OPEN_TAGS.any { it.startsWith(lower) }
        val couldBeState = STATE_JSON_PREFIXES.any { it.startsWith(lower) }
        val couldBeHidden = HIDDEN_TAG_PREFIXES.any { it.startsWith(lower) }
        val couldBeBare = BARE_LINE_PREFIXES.any { it.startsWith(lower) }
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

    private fun containsProtocolJsonKey(text: String): Boolean {
        val lower = text.lowercase(java.util.Locale.ROOT)
        return PROTOCOL_JSON_KEYS.any { key ->
            val idx = lower.indexOf(key)
            idx >= 0 && lower.indexOf(':', idx + key.length).let { colonIdx ->
                colonIdx >= 0 && lower.substring(idx + key.length, colonIdx).isBlank()
            }
        }
    }

    private fun looksLikePartialProtocolKey(text: String): Boolean {
        val lower = text.lowercase(java.util.Locale.ROOT)
        val firstQuote = lower.indexOf('"')
        if (firstQuote < 0) return lower.trim().startsWith("{")
        val tail = lower.substring(firstQuote)
        return PROTOCOL_JSON_KEYS.any { key ->
            key.startsWith(tail) || tail.startsWith(key)
        }
    }

    private fun looksLikeHiddenOrThinkStart(text: String): Boolean {
        val lower = text.lowercase(java.util.Locale.ROOT)
        if (lower.length < 3) return false
        return THINK_OPEN_TAGS.any { it.startsWith(lower) } ||
            STATE_JSON_PREFIXES.any { it.startsWith(lower) } ||
            HIDDEN_TAG_PREFIXES.any { it.startsWith(lower) } ||
            BARE_LINE_PREFIXES.any { it.startsWith(lower) }
    }
}
