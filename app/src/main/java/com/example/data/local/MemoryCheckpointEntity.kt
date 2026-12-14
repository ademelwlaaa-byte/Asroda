package com.example.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query

@Entity(
    tableName = "memory_checkpoints",
    indices = [Index(value = ["botId"])]
)
data class MemoryCheckpointEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val botId: String,
    val checkpointNumber: Int,
    val messageRangeStart: Int,
    val messageRangeEnd: Int,
    val summaryText: String,
    val embedding: String = "",
    val timestamp: Long = System.currentTimeMillis(),
    val isTemporary: Boolean = false   // true = kesit yedek, özet gelince yerinde güncellenir
) {
    companion object {
        const val SAGA_EPOCH_PREFIX = "[SAGA_EPOCH] "
    }

    val isEpochSummary: Boolean
        get() = checkpointNumber < 0 || summaryText.startsWith(SAGA_EPOCH_PREFIX)

    val epochSummary: String
        get() = summaryText.removePrefix(SAGA_EPOCH_PREFIX).trim()
}

/** Convenience L3 Cold Archive flag backed by existing Room column `supersededBy == -1L` (zero schema migration). */
val MemoryFactEntity.isArchived: Boolean
    get() = supersededBy == -1L

@Dao
interface MemoryCheckpointDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCheckpoint(checkpoint: MemoryCheckpointEntity): Long

    @Query("SELECT * FROM memory_checkpoints WHERE botId = :botId ORDER BY checkpointNumber DESC")
    suspend fun getCheckpointsForBot(botId: String): List<MemoryCheckpointEntity>

    @Query("SELECT * FROM memory_checkpoints WHERE botId = :botId AND checkpointNumber > 0 ORDER BY checkpointNumber DESC")
    suspend fun getRegularCheckpointsForBot(botId: String): List<MemoryCheckpointEntity>

    @Query("SELECT * FROM memory_checkpoints WHERE botId = :botId AND checkpointNumber < 0 ORDER BY checkpointNumber ASC")
    suspend fun getSagaEpochSummaries(botId: String): List<MemoryCheckpointEntity>

    @Query("SELECT * FROM memory_checkpoints WHERE botId = :botId AND checkpointNumber > 0 ORDER BY checkpointNumber DESC LIMIT :limit")
    suspend fun getRecentCheckpoints(botId: String, limit: Int = 3): List<MemoryCheckpointEntity>

    @Query("SELECT MAX(checkpointNumber) FROM memory_checkpoints WHERE botId = :botId AND checkpointNumber > 0")
    suspend fun getMaxCheckpointNumber(botId: String): Int?

    @Query("SELECT MAX(messageRangeEnd) FROM memory_checkpoints WHERE botId = :botId")
    suspend fun getMaxMessageRangeEnd(botId: String): Int?

    @Query("DELETE FROM memory_checkpoints WHERE id = :id")
    suspend fun deleteCheckpointById(id: Long)

    @Query("DELETE FROM memory_checkpoints WHERE botId = :botId AND (messageRangeStart > :messageIndex OR timestamp > :timestamp)")
    suspend fun deleteCheckpointsAfterMessageIndexOrTimestamp(botId: String, messageIndex: Int, timestamp: Long)

    @Query("DELETE FROM memory_checkpoints WHERE botId = :botId")
    suspend fun deleteCheckpointsForBot(botId: String)

    @Query("SELECT * FROM memory_checkpoints WHERE botId = :botId AND isTemporary = 1 ORDER BY checkpointNumber DESC LIMIT 1")
    suspend fun getLatestTemporaryCheckpoint(botId: String): MemoryCheckpointEntity?

    @Query("UPDATE memory_checkpoints SET summaryText = :summaryText, embedding = :embedding, isTemporary = 0 WHERE id = :id")
    suspend fun upgradeTemporaryCheckpoint(id: Long, summaryText: String, embedding: String)

    // ── L3 Cold Archive & L2 Hidden RAG management queries (JAR-locked DAOs remain untouched) ──

    @Query("SELECT * FROM memory_facts WHERE botId = :botId AND supersededBy = -1 ORDER BY lastConfirmedAt DESC")
    suspend fun getArchivedFactsForBot(botId: String): List<MemoryFactEntity>

    @Query("SELECT COUNT(*) FROM memory_facts WHERE botId = :botId AND supersededBy = -1")
    suspend fun countArchivedFactsForBot(botId: String): Int

    @Query("UPDATE memory_fragments SET content = :content, createdAt = :createdAt WHERE id = :id")
    suspend fun updateMemoryFragmentContent(id: Long, content: String, createdAt: Long)

    @Query("DELETE FROM memory_fragments WHERE id = :id")
    suspend fun deleteMemoryFragmentById(id: Long)

    @Query("SELECT * FROM memory_fragments WHERE botId = :botId ORDER BY createdAt DESC LIMIT :limit")
    suspend fun getAllFragmentsForBot(botId: String, limit: Int = 500): List<MemoryFragmentEntity>

    @Query("DELETE FROM archived_memories WHERE id = :id")
    suspend fun deleteArchivedMemoryById(id: Long)

    @Query("UPDATE memory_facts SET subject = :newSubject WHERE botId = :botId AND LOWER(TRIM(subject)) = LOWER(TRIM(:oldSubject)) AND (supersededBy IS NULL OR supersededBy = -1)")
    suspend fun renameSubjectForBot(botId: String, oldSubject: String, newSubject: String)
}
