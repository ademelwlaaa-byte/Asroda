package com.example.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.example.data.local.BotEntity
import com.example.data.local.MessageEntity
import com.example.data.repository.EmochiRepository
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Sohbet geçmişini bölüm başlıklı, OOC notlarından arındırılabilen edebi bir roman/hikâye
 * dosyasına (.md veya .txt) dönüştürür ve SAF / paylaşım sayfasıyla dışa aktarır.
 */
object StoryNovelExporter {

    enum class NovelFormat(val extension: String, val mimeType: String, val label: String) {
        MARKDOWN("md", "text/markdown", "Roman (.md)"),
        PLAIN_TEXT("txt", "text/plain", "Düz Metin (.txt)")
    }

    private val OOC_LINE_REGEX = Regex(
        """(?im)^\s*(?:\(\s*ooc\b[^)]*\)|\[\s*ooc\b[^\]]*\]|//\s*.*|ooc\s*:.*)\s*$"""
    )
    private val INLINE_OOC_REGEX = Regex(
        """(?i)(?:\(\s*ooc\b[^)]*\)|\[\s*ooc\b[^\]]*\])"""
    )
    private val EXCESS_BLANK_LINES = Regex("""\n{3,}""")

    fun stripOocContent(raw: String): String {
        if (raw.isBlank()) return ""
        return raw
            .replace(OOC_LINE_REGEX, "")
            .replace(INLINE_OOC_REGEX, "")
            .replace(EXCESS_BLANK_LINES, "\n\n")
            .trim()
    }

    fun suggestedFileName(bot: BotEntity, format: NovelFormat): String {
        val baseTitle = if (bot.mode == "universe") {
            bot.universeName.ifBlank { bot.aiName }
        } else {
            bot.aiName.ifBlank { bot.universeName }
        }.ifBlank { "Hikaye" }
        val slug = ChatSearchHelper.foldTurkish(baseTitle)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .take(36)
            .ifBlank { "hikaye" }
        return "${slug}_roman.${format.extension}"
    }

    fun buildNovelDocument(
        bot: BotEntity,
        messages: List<MessageEntity>,
        format: NovelFormat = NovelFormat.MARKDOWN,
        stripOoc: Boolean = true
    ): String {
        val trLocale = Locale.forLanguageTag("tr-TR")
        val dayKeyFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val dayTitleFmt = SimpleDateFormat("d MMMM yyyy", trLocale)
        val storyTitle = if (bot.mode == "universe") {
            bot.universeName.ifBlank { bot.aiName }
        } else {
            bot.aiName.ifBlank { bot.universeName }
        }.ifBlank { "Asroda Hikâyesi" }
        val userSpeaker = bot.userCharName.trim().ifBlank { "Sen" }
        val aiSpeaker = bot.aiName.trim().ifBlank { storyTitle }

        val validMessages = messages
            .filter { (it.role == "user" || it.role == "assistant") && it.text.isNotBlank() }
            .sortedBy { it.timestamp }

        val sb = StringBuilder()
        if (format == NovelFormat.MARKDOWN) {
            sb.append("# ").append(storyTitle).append("\n\n")
            if (bot.scenario.isNotBlank()) {
                sb.append("> ").append(bot.scenario.trim().replace("\n", "\n> ")).append("\n\n")
            }
            sb.append("---\n\n")
        } else {
            sb.append(storyTitle.uppercase(trLocale)).append("\n")
            sb.append("=".repeat(storyTitle.length.coerceIn(12, 48))).append("\n\n")
            if (bot.scenario.isNotBlank()) {
                sb.append(bot.scenario.trim()).append("\n\n")
                sb.append("-".repeat(32)).append("\n\n")
            }
        }

        if (validMessages.isEmpty()) {
            sb.append("(Bu hikâyede henüz dışa aktarılacak sahne bulunmuyor.)\n")
            return sb.toString()
        }

        // Group into chapters by calendar day (or significant time gap >= 6 hours)
        var chapterIndex = 0
        var lastDayKey = ""
        var lastMsgTs = 0L

        for (msg in validMessages) {
            var body = EmochiRepository.cleanEmotionTags(msg.text).trim()
            if (stripOoc) {
                body = stripOocContent(body)
            }
            if (body.isBlank()) continue

            val msgDate = Date(msg.timestamp.takeIf { it > 0L } ?: System.currentTimeMillis())
            val dayKey = dayKeyFmt.format(msgDate)
            val gapHours = if (lastMsgTs > 0L) (msg.timestamp - lastMsgTs) / (60L * 60L * 1000L) else 0L

            if (chapterIndex == 0 || dayKey != lastDayKey || gapHours >= 6L) {
                chapterIndex++
                lastDayKey = dayKey
                val chapterDateLabel = dayTitleFmt.format(msgDate)
                if (chapterIndex > 1) {
                    sb.append("\n")
                }
                if (format == NovelFormat.MARKDOWN) {
                    sb.append("## Bölüm ").append(chapterIndex).append(" — ").append(chapterDateLabel).append("\n\n")
                } else {
                    sb.append("BÖLÜM ").append(chapterIndex).append(" — ").append(chapterDateLabel).append("\n")
                    sb.append("-".repeat(28)).append("\n\n")
                }
            }
            lastMsgTs = msg.timestamp

            if (msg.role == "user") {
                if (format == NovelFormat.MARKDOWN) {
                    sb.append("**").append(userSpeaker).append(":**\n").append(body).append("\n\n")
                } else {
                    sb.append("[").append(userSpeaker).append("]\n").append(body).append("\n\n")
                }
            } else {
                if (format == NovelFormat.MARKDOWN) {
                    if (bot.mode != "universe") {
                        sb.append("### ").append(aiSpeaker).append("\n")
                    }
                    sb.append(body).append("\n\n")
                } else {
                    if (bot.mode != "universe") {
                        sb.append("[").append(aiSpeaker).append("]\n")
                    }
                    sb.append(body).append("\n\n")
                }
            }
        }

        return sb.toString().replace(EXCESS_BLANK_LINES, "\n\n").trimEnd() + "\n"
    }

    fun exportToUri(
        context: Context,
        uri: Uri,
        bot: BotEntity,
        messages: List<MessageEntity>,
        format: NovelFormat = NovelFormat.MARKDOWN,
        stripOoc: Boolean = true
    ): Boolean {
        return try {
            val content = buildNovelDocument(bot, messages, format, stripOoc)
            context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: return false
            true
        } catch (_: Exception) {
            false
        }
    }

    fun shareNovel(
        context: Context,
        bot: BotEntity,
        messages: List<MessageEntity>,
        format: NovelFormat = NovelFormat.MARKDOWN,
        stripOoc: Boolean = true
    ) {
        val content = buildNovelDocument(bot, messages, format, stripOoc)
        val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val file = File(exportDir, suggestedFileName(bot, format))
        file.writeText(content, Charsets.UTF_8)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = format.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, suggestedFileName(bot, format))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(shareIntent, "Hikâyeyi Roman Olarak Paylaş").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }
}
