package com.example.data.local

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "messages",
    foreignKeys = [
        ForeignKey(
            entity = BotEntity::class,
            parentColumns = ["id"],
            childColumns = ["botId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["botId"]),
        Index(value = ["botId", "timestamp"])
    ]
)
data class MessageEntity(
    @PrimaryKey val id: String,
    val botId: String,
    val role: String, // "user" or "assistant"
    val text: String,
    val timestamp: Long = System.currentTimeMillis(),
    val status: String = "success", // "success", "failed", "pending"
    val provider: String = "",
    val isStarred: Boolean = false,
    val reaction: String = "",
    val activeVersionIndex: Int = 0,
    val versionCount: Int = 1,
    val speakerBotId: String = "",
    val speakerName: String = "",
    val sceneImagePath: String = "",
    val sceneImagePrompt: String = ""
)
