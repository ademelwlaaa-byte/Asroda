package com.example.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update

/**
 * Stores every generated response version (0 = original reply, 1..9 = regenerated alternatives)
 * together with its post-turn emotion, world atmosphere, calendar, scene time, and cast snapshot
 * so switching versions restores state losslessly without horizontal swipe gestures.
 */
@Entity(
    tableName = "message_versions",
    foreignKeys = [
        ForeignKey(
            entity = MessageEntity::class,
            parentColumns = ["id"],
            childColumns = ["messageId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["messageId"]),
        Index(value = ["botId"])
    ]
)
data class MessageVersionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val messageId: String,
    val botId: String,
    val versionIndex: Int,
    val text: String,
    val provider: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val postEmotionStateJson: String = "",
    val postWorldAtmosphereJson: String = "",
    val postStoryDayCounter: Long = 1L,
    val postStoryCalendarDate: String = "",
    val postSceneTime: String = "",
    val postCastSnapshotJson: String = "{}"
)

@Dao
interface MessageVersionDao {
    @Query("SELECT * FROM message_versions WHERE messageId = :messageId ORDER BY versionIndex ASC")
    suspend fun getVersionsForMessage(messageId: String): List<MessageVersionEntity>

    @Query("SELECT * FROM message_versions WHERE messageId = :messageId AND versionIndex = :versionIndex LIMIT 1")
    suspend fun getVersion(messageId: String, versionIndex: Int): MessageVersionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertVersion(version: MessageVersionEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertVersions(versions: List<MessageVersionEntity>)

    @Update
    suspend fun updateVersion(version: MessageVersionEntity)

    @Query("DELETE FROM message_versions WHERE id = :id")
    suspend fun deleteVersionById(id: Long)

    @Query("DELETE FROM message_versions WHERE messageId = :messageId")
    suspend fun deleteVersionsForMessage(messageId: String)

    @Query("DELETE FROM message_versions WHERE botId = :botId")
    suspend fun deleteVersionsForBot(botId: String)

    @Query("SELECT * FROM message_versions WHERE botId = :botId ORDER BY createdAt ASC, versionIndex ASC")
    suspend fun getAllVersionsForBot(botId: String): List<MessageVersionEntity>
}
