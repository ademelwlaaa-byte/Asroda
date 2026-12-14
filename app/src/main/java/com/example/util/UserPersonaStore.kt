package com.example.util

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Centralized User Persona Profile Store (SharedPreferences JSON, zero destructive DB schema risk).
 * Allows users to create, edit, delete, set a default persona, and 1-tap apply across
 * CreateBotWizardScreen and BotSettingsModal, as well as export/import in BackupSnapshotManager.
 */
object UserPersonaStore {

    private const val PREFS_NAME = "asroda_user_personas_v1"
    private const val KEY_PERSONAS_JSON = "personas_json"
    private const val MAX_PERSONAS = 30

    data class UserPersona(
        val id: String,
        val name: String,
        val description: String,
        val ageOrRole: String = "",
        val isDefault: Boolean = false
    )

    fun loadPersonas(context: Context): List<UserPersona> {
        return try {
            val raw = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_PERSONAS_JSON, null)
            if (raw.isNullOrBlank()) return emptyList()
            parseJsonArray(JSONArray(raw))
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun getDefaultPersona(context: Context): UserPersona? {
        val list = loadPersonas(context)
        return list.firstOrNull { it.isDefault } ?: list.firstOrNull()
    }

    fun savePersona(
        context: Context,
        name: String,
        description: String,
        ageOrRole: String = "",
        isDefault: Boolean = false,
        existingId: String? = null
    ): List<UserPersona> {
        val cleanName = name.trim().take(50)
        val cleanDesc = description.trim().take(1200)
        val cleanRole = ageOrRole.trim().take(80)
        if (cleanName.isBlank()) return loadPersonas(context)

        val current = loadPersonas(context).toMutableList()
        val targetId = existingId?.takeIf { it.isNotBlank() } ?: "persona_${UUID.randomUUID().toString().take(10)}"
        val makeDefault = isDefault || current.isEmpty()

        val updatedList = current.map { p ->
            if (makeDefault && p.id != targetId) p.copy(isDefault = false) else p
        }.toMutableList()

        val existingIndex = updatedList.indexOfFirst { it.id == targetId }
        val newPersona = UserPersona(
            id = targetId,
            name = cleanName,
            description = cleanDesc,
            ageOrRole = cleanRole,
            isDefault = makeDefault
        )
        if (existingIndex >= 0) {
            updatedList[existingIndex] = newPersona
        } else {
            updatedList.add(0, newPersona)
        }

        val trimmed = updatedList.take(MAX_PERSONAS)
        persist(context, trimmed)
        return trimmed
    }

    fun setDefaultPersona(context: Context, personaId: String): List<UserPersona> {
        val updated = loadPersonas(context).map { p ->
            p.copy(isDefault = p.id == personaId)
        }
        persist(context, updated)
        return updated
    }

    fun deletePersona(context: Context, personaId: String): List<UserPersona> {
        val remaining = loadPersonas(context).filterNot { it.id == personaId }
        val normalized = if (remaining.isNotEmpty() && remaining.none { it.isDefault }) {
            remaining.mapIndexed { idx, p -> if (idx == 0) p.copy(isDefault = true) else p }
        } else {
            remaining
        }
        persist(context, normalized)
        return normalized
    }

    fun buildCombinedDescription(persona: UserPersona): String {
        val role = persona.ageOrRole.trim()
        val desc = persona.description.trim()
        return when {
            role.isNotBlank() && desc.isNotBlank() -> "$role — $desc"
            desc.isNotBlank() -> desc
            else -> role
        }
    }

    fun exportToJsonArray(context: Context): JSONArray {
        val arr = JSONArray()
        loadPersonas(context).forEach { p ->
            arr.put(
                JSONObject().apply {
                    put("id", p.id)
                    put("name", p.name)
                    put("description", p.description)
                    put("ageOrRole", p.ageOrRole)
                    put("isDefault", p.isDefault)
                }
            )
        }
        return arr
    }

    fun importFromJsonArray(context: Context, arr: JSONArray?, merge: Boolean = true): List<UserPersona> {
        if (arr == null || arr.length() == 0) return loadPersonas(context)
        val imported = parseJsonArray(arr)
        if (imported.isEmpty()) return loadPersonas(context)
        val combined = if (merge) {
            val existing = loadPersonas(context)
            val existingIds = existing.map { it.id }.toSet()
            val merged = (existing + imported.filterNot { it.id in existingIds }).take(MAX_PERSONAS)
            if (merged.none { it.isDefault } && merged.isNotEmpty()) {
                merged.mapIndexed { idx, p -> if (idx == 0) p.copy(isDefault = true) else p }
            } else {
                merged
            }
        } else {
            imported.take(MAX_PERSONAS)
        }
        persist(context, combined)
        return combined
    }

    private fun parseJsonArray(arr: JSONArray): List<UserPersona> {
        val out = mutableListOf<UserPersona>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id").trim().ifBlank { "persona_${UUID.randomUUID().toString().take(8)}" }
            val name = obj.optString("name").trim()
            if (name.isBlank()) continue
            out.add(
                UserPersona(
                    id = id,
                    name = name,
                    description = obj.optString("description").trim(),
                    ageOrRole = obj.optString("ageOrRole").trim(),
                    isDefault = obj.optBoolean("isDefault", false)
                )
            )
        }
        return out
    }

    private fun persist(context: Context, personas: List<UserPersona>) {
        try {
            val arr = JSONArray()
            personas.forEach { p ->
                arr.put(
                    JSONObject().apply {
                        put("id", p.id)
                        put("name", p.name)
                        put("description", p.description)
                        put("ageOrRole", p.ageOrRole)
                        put("isDefault", p.isDefault)
                    }
                )
            }
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_PERSONAS_JSON, arr.toString())
                .apply()
        } catch (_: Exception) {}
    }
}
