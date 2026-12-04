package com.example.data.managers

import com.example.data.local.BotEntity
import org.json.JSONArray
import java.util.Locale

/**
 * Coordinates Multi-Bot Scene turns (main bot + up to 2 guest bots from the user's library).
 *
 * Responsibilities:
 * - Parses / serializes `bot.activeGuestBotIdsJson` with a strict max-2 guest cap.
 * - Resolves `@BotAdı` targeting in user messages.
 * - Plans sequential speaker execution order under `sendMutex` (main bot -> guests, or targeted guest).
 * - Generates strict speaker-isolation system prompt rules so each bot speaks ONLY as itself.
 */
object MultiBotSceneCoordinator {

    const val MAX_GUEST_BOTS = 2

    data class TurnPlan(
        val speakers: List<BotEntity>,
        val explicitlyMentionedBotId: String? = null
    )

    fun parseGuestBotIds(json: String?): List<String> {
        if (json.isNullOrBlank() || json == "[]") return emptyList()
        return try {
            val arr = JSONArray(json)
            val result = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val id = arr.optString(i, "").trim()
                if (id.isNotBlank() && id !in result) {
                    result.add(id)
                }
                if (result.size >= MAX_GUEST_BOTS) break
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun serializeGuestBotIds(ids: List<String>, excludeBotId: String = ""): String {
        val cleaned = ids
            .map { it.trim() }
            .filter { it.isNotBlank() && it != excludeBotId }
            .distinct()
            .take(MAX_GUEST_BOTS)
        val arr = JSONArray()
        cleaned.forEach { arr.put(it) }
        return arr.toString()
    }

    fun addGuestBotId(currentJson: String?, hostBotId: String, guestBotId: String): String {
        if (guestBotId.isBlank() || guestBotId == hostBotId) return serializeGuestBotIds(parseGuestBotIds(currentJson), hostBotId)
        val existing = parseGuestBotIds(currentJson).toMutableList()
        if (guestBotId !in existing) {
            if (existing.size >= MAX_GUEST_BOTS) {
                return serializeGuestBotIds(existing, hostBotId)
            }
            existing.add(guestBotId)
        }
        return serializeGuestBotIds(existing, hostBotId)
    }

    fun removeGuestBotId(currentJson: String?, hostBotId: String, guestBotId: String): String {
        val updated = parseGuestBotIds(currentJson).filterNot { it == guestBotId }
        return serializeGuestBotIds(updated, hostBotId)
    }

    /**
     * Resolves who speaks in this turn:
     * - If the user explicitly tags `@GuestName` (or `@MainBotName`), that bot speaks first;
     *   if a guest was explicitly targeted, ONLY that guest speaks unless the user also mentioned another bot.
     * - Otherwise, the host bot speaks first, followed by active guest bots in order (up to 2).
     */
    fun planTurnSpeakers(
        hostBot: BotEntity,
        guestBots: List<BotEntity>,
        userMessageText: String
    ): TurnPlan {
        val validGuests = guestBots
            .filter { it.id != hostBot.id }
            .distinctBy { it.id }
            .take(MAX_GUEST_BOTS)

        if (validGuests.isEmpty()) {
            return TurnPlan(speakers = listOf(hostBot))
        }

        val allParticipants = listOf(hostBot) + validGuests
        val mentioned = detectMentionedBots(userMessageText, allParticipants)
        if (mentioned.isNotEmpty()) {
            return TurnPlan(
                speakers = mentioned,
                explicitlyMentionedBotId = mentioned.first().id
            )
        }

        return TurnPlan(speakers = allParticipants)
    }

    /**
     * Plans a single "✨ Karakterleri Konuştur" (+1 mutual exchange) speaker order:
     * Picks the speaker who did NOT speak last, followed by the next participant (max 2 turns).
     */
    fun planCrossTalkSpeakers(
        hostBot: BotEntity,
        guestBots: List<BotEntity>,
        lastSpeakerBotId: String
    ): List<BotEntity> {
        val participants = (listOf(hostBot) + guestBots.filter { it.id != hostBot.id }.distinctBy { it.id }.take(MAX_GUEST_BOTS))
        if (participants.size < 2) return emptyList()
        val lastIdx = participants.indexOfFirst { it.id == lastSpeakerBotId }
        val nextSpeaker = participants[(lastIdx + 1) % participants.size]
        val followUpSpeaker = participants[(lastIdx + 2) % participants.size]
        return if (followUpSpeaker.id != nextSpeaker.id) {
            listOf(nextSpeaker, followUpSpeaker)
        } else {
            listOf(nextSpeaker)
        }
    }

    /**
     * Finds `@BotName` (or `@FirstToken`) mentions in user text, preserving mention order.
     */
    fun detectMentionedBots(
        userMessageText: String,
        participants: List<BotEntity>
    ): List<BotEntity> {
        if (!userMessageText.contains("@")) return emptyList()
        val trLocale = Locale.forLanguageTag("tr-TR")
        val lowerText = userMessageText.lowercase(trLocale).replace("\u0307", "")
        val matches = mutableListOf<Pair<Int, BotEntity>>()

        for (bot in participants) {
            val fullName = bot.aiName.trim().ifBlank { bot.universeName.trim() }
            if (fullName.isBlank()) continue
            val normalizedName = fullName.lowercase(trLocale).replace("\u0307", "")
            val candidates = buildList {
                add(normalizedName)
                val firstToken = normalizedName.split(Regex("\\s+")).firstOrNull().orEmpty()
                if (firstToken.length >= 2) add(firstToken)
                val compact = normalizedName.replace(Regex("\\s+"), "")
                if (compact.length >= 2) add(compact)
            }.distinct()

            var bestIdx = Int.MAX_VALUE
            for (cand in candidates) {
                val pattern = "@$cand"
                val idx = lowerText.indexOf(pattern)
                if (idx >= 0) {
                    val afterIdx = idx + pattern.length
                    val boundaryOk = afterIdx >= lowerText.length || !lowerText[afterIdx].isLetterOrDigit()
                    if (boundaryOk && idx < bestIdx) {
                        bestIdx = idx
                    }
                }
            }
            if (bestIdx != Int.MAX_VALUE) {
                matches.add(bestIdx to bot)
            }
        }

        return matches.sortedBy { it.first }.map { it.second }.distinctBy { it.id }
    }

    /**
     * Builds the strict speaker-isolation directive appended to the speaking bot's system prompt.
     */
    fun buildMultiBotIsolationDirective(
        speakingBot: BotEntity,
        otherParticipants: List<BotEntity>,
        isGuestTurn: Boolean
    ): String {
        val speakerName = speakingBot.aiName.ifBlank { speakingBot.universeName }.ifBlank { "Karakter" }
        val othersFormatted = otherParticipants
            .map { it.aiName.ifBlank { it.universeName }.trim() }
            .filter { it.isNotBlank() && !it.equals(speakerName, ignoreCase = true) }
            .distinct()
            .joinToString(", ")
        if (othersFormatted.isBlank()) return ""

        return buildString {
            append("\n\n[ÇOKLU BOT SAHNESİ — KONUŞMACI İZOLASYONU]: ")
            append("Bu sahnede seninle birlikte $othersFormatted da var. ")
            append("Yalnızca KENDİ karakterin ($speakerName) adına konuş ve hareket et; ")
            append("asla $othersFormatted yerine diyalog, düşünce veya aksiyon yazma! ")
            if (isGuestTurn) {
                append("Sahneye konuk karakter olarak katılıyorsun; kendi kişiliğini, üslubunu ve duygusal hafızanı koruyarak doğrudan son gelişmelere tepki ver.")
            } else {
                append("Diğer karakterlerin konuşmasına alan bırak; yanıtını kendi karakterinin perspektifiyle tamamla.")
            }
        }
    }
}
