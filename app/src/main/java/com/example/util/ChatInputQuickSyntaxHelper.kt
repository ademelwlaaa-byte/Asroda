package com.example.util

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue

/**
 * Wraps or inserts roleplay formatting (*action*, "dialogue", (OOC) / [OOC: ...]) cleanly
 * without producing duplicate delimiters, placing the cursor inside the delimiters when empty.
 */
object ChatInputQuickSyntaxHelper {

    fun wrapAction(input: String): String {
        val t = input.trim()
        if (t.isEmpty()) return "**"
        if (t.startsWith("*") && t.endsWith("*") && t.length >= 2) return t
        return "*$t*"
    }

    fun wrapDialogue(input: String): String {
        val t = input.trim()
        if (t.isEmpty()) return "\"\""
        if (t.startsWith("\"") && t.endsWith("\"") && t.length >= 2) return t
        return "\"$t\""
    }

    fun wrapOoc(input: String): String {
        val t = input.trim()
        if (t.isEmpty()) return "[OOC: ]"
        if (t.startsWith("[OOC:", ignoreCase = true) && t.endsWith("]")) return t
        return "[OOC: $t]"
    }

    fun applyAction(value: TextFieldValue): TextFieldValue =
        wrapSelectionOrInsert(value, prefix = "*", suffix = "*")

    fun applyDialogue(value: TextFieldValue): TextFieldValue =
        wrapSelectionOrInsert(value, prefix = "\"", suffix = "\"")

    fun applyOoc(value: TextFieldValue): TextFieldValue =
        wrapSelectionOrInsert(value, prefix = "(OOC: ", suffix = ")")

    private fun wrapSelectionOrInsert(
        value: TextFieldValue,
        prefix: String,
        suffix: String
    ): TextFieldValue {
        val text = value.text
        val start = value.selection.min.coerceIn(0, text.length)
        val end = value.selection.max.coerceIn(start, text.length)
        val before = text.substring(0, start)
        val selected = text.substring(start, end)
        val after = text.substring(end)

        if (selected.isNotEmpty()) {
            val wrapped = "$prefix$selected$suffix"
            val newText = before + wrapped + after
            val cursor = before.length + wrapped.length
            return TextFieldValue(text = newText, selection = TextRange(cursor))
        }

        val needsSpace = before.isNotEmpty() && !before.last().isWhitespace()
        val spacer = if (needsSpace) " " else ""
        val insertion = "$spacer$prefix$suffix"
        val newText = before + insertion + after
        val cursorInside = before.length + spacer.length + prefix.length
        return TextFieldValue(text = newText, selection = TextRange(cursorInside))
    }
}
