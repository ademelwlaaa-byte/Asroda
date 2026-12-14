package com.example.util

import android.content.Context

/**
 * Persistent local store for the Create Bot Wizard draft state.
 * Preserves progress across process death, back navigation, and app switches
 * using the existing `emochi_wizard_draft_v1` SharedPreferences file for 100% continuity.
 */
object WizardDraftStore {
    const val PREFS_NAME = "emochi_wizard_draft_v1"

    data class WizardDraftSnapshot(
        val draftBotId: String = "",
        val stepIdx: Int = 0,
        val mode: String = "personal",
        val aiName: String = "",
        val aiPersonality: String = "",
        val avatarUrl: String = "",
        val pinnedMemory: String = "",
        val scenario: String = "",
        val universeName: String = "",
        val userCharName: String = "",
        val userCharDesc: String = "",
        val openingMessage: String = "",
        val selectedOpeningTone: String = "dramatic",
        val writingStyle: String = "rp",
        val intensity: String = "normal",
        val isPublic: Boolean = false,
        val enableOoc: Boolean = true,
        val isNsfw: Boolean = true,
        val storyStartDate: String = "",
        val keyCharactersSerialized: String = "[]"
    ) {
        val hasMeaningfulContent: Boolean
            get() = aiName.isNotBlank() ||
                aiPersonality.isNotBlank() ||
                universeName.isNotBlank() ||
                scenario.isNotBlank() ||
                openingMessage.isNotBlank() ||
                avatarUrl.isNotBlank() ||
                pinnedMemory.isNotBlank()
    }

    fun hasSavedDraft(context: Context): Boolean {
        return load(context).hasMeaningfulContent
    }

    fun load(context: Context): WizardDraftSnapshot {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return WizardDraftSnapshot(
            draftBotId = prefs.getString("draftBotId", "").orEmpty(),
            stepIdx = prefs.getInt("stepIdx", 0).coerceIn(0, 5),
            mode = prefs.getString("mode", "personal") ?: "personal",
            aiName = prefs.getString("aiName", "").orEmpty(),
            aiPersonality = prefs.getString("aiPersonality", "").orEmpty(),
            avatarUrl = prefs.getString("avatarUrl", "").orEmpty(),
            pinnedMemory = prefs.getString("pinnedMemory", "").orEmpty(),
            scenario = prefs.getString("scenario", "").orEmpty(),
            universeName = prefs.getString("universeName", "").orEmpty(),
            userCharName = prefs.getString("userCharName", "").orEmpty(),
            userCharDesc = prefs.getString("userCharDesc", "").orEmpty(),
            openingMessage = prefs.getString("openingMessage", "").orEmpty(),
            selectedOpeningTone = prefs.getString("selectedOpeningTone", "dramatic") ?: "dramatic",
            writingStyle = prefs.getString("writingStyle", "rp") ?: "rp",
            intensity = prefs.getString("intensity", "normal") ?: "normal",
            isPublic = prefs.getBoolean("isPublic", false),
            enableOoc = prefs.getBoolean("enableOoc", true),
            isNsfw = prefs.getBoolean("isNsfw", true),
            storyStartDate = prefs.getString("storyStartDate", "").orEmpty(),
            keyCharactersSerialized = prefs.getString("keyCharactersSerialized", "[]") ?: "[]"
        )
    }

    fun save(context: Context, snapshot: WizardDraftSnapshot, flushSync: Boolean = false) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit()
            .putString("draftBotId", snapshot.draftBotId)
            .putInt("stepIdx", snapshot.stepIdx)
            .putString("mode", snapshot.mode)
            .putString("aiName", snapshot.aiName)
            .putString("aiPersonality", snapshot.aiPersonality)
            .putString("avatarUrl", snapshot.avatarUrl)
            .putString("pinnedMemory", snapshot.pinnedMemory)
            .putString("scenario", snapshot.scenario)
            .putString("universeName", snapshot.universeName)
            .putString("userCharName", snapshot.userCharName)
            .putString("userCharDesc", snapshot.userCharDesc)
            .putString("openingMessage", snapshot.openingMessage)
            .putString("selectedOpeningTone", snapshot.selectedOpeningTone)
            .putString("writingStyle", snapshot.writingStyle)
            .putString("intensity", snapshot.intensity)
            .putBoolean("isPublic", snapshot.isPublic)
            .putBoolean("enableOoc", snapshot.enableOoc)
            .putBoolean("isNsfw", snapshot.isNsfw)
            .putString("storyStartDate", snapshot.storyStartDate)
            .putString("keyCharactersSerialized", snapshot.keyCharactersSerialized)
        if (flushSync) editor.commit() else editor.apply()
    }

    fun clear(context: Context, flushSync: Boolean = false) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit().clear()
        if (flushSync) editor.commit() else editor.apply()
    }
}
