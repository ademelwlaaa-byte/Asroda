package com.example.data.local

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

data class BotLastMessagePreview(
    val botId: String,
    val text: String
)

@Dao
interface MessageDao {
    @Query("SELECT * FROM messages WHERE botId = :botId AND LENGTH(TRIM(text)) > 0 ORDER BY timestamp ASC")
    fun getMessagesForBot(botId: String): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE botId = :botId AND LENGTH(TRIM(text)) > 0 ORDER BY timestamp ASC")
    suspend fun getMessagesForBotList(botId: String): List<MessageEntity>

    @Query(
        "SELECT m.botId AS botId, m.text AS text FROM messages m " +
            "INNER JOIN (" +
            "    SELECT botId, MAX(timestamp) AS maxTs FROM messages " +
            "    WHERE LENGTH(TRIM(text)) > 0 AND status != 'streaming' AND id NOT LIKE '%_ref_msg_%' " +
            "    GROUP BY botId" +
            ") latest ON m.botId = latest.botId AND m.timestamp = latest.maxTs " +
            "WHERE LENGTH(TRIM(m.text)) > 0 AND m.status != 'streaming' AND m.id NOT LIKE '%_ref_msg_%'"
    )
    fun getLatestMessagePreviews(): Flow<List<BotLastMessagePreview>>

    /** Returns only the latest [limit] messages in chronological ASC order without loading full chat history into RAM. */
    @Query(
        "SELECT * FROM (SELECT * FROM messages WHERE botId = :botId AND LENGTH(TRIM(text)) > 0 " +
            "ORDER BY timestamp DESC LIMIT :limit) ORDER BY timestamp ASC"
    )
    suspend fun getRecentMessagesForBot(botId: String, limit: Int): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE id = :id LIMIT 1")
    suspend fun getMessageById(id: String): MessageEntity?

    @Query("SELECT COUNT(*) FROM messages WHERE botId = :botId AND LENGTH(TRIM(text)) > 0")
    suspend fun getMessageCountForBot(botId: String): Int

    @Query("SELECT * FROM messages WHERE LENGTH(TRIM(text)) > 0")
    suspend fun getAllMessagesList(): List<MessageEntity>

    @Upsert
    suspend fun insertMessage(message: MessageEntity)

    @Upsert
    suspend fun insertAllMessages(messages: List<MessageEntity>)

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun deleteMessageById(id: String)

    @Query("DELETE FROM messages WHERE botId = :botId")
    suspend fun deleteMessagesForBot(botId: String)

    @Query("DELETE FROM messages WHERE text IS NULL OR LENGTH(TRIM(text)) = 0")
    suspend fun deleteEmptyMessages()

    @Query("DELETE FROM messages")
    suspend fun deleteAllMessages()

    @Query("SELECT * FROM messages WHERE botId = :botId AND LENGTH(TRIM(text)) > 0 AND text LIKE '%' || :query || '%' ORDER BY timestamp DESC")
    suspend fun searchMessages(botId: String, query: String): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE botId = :botId AND LENGTH(TRIM(text)) > 0 ORDER BY timestamp ASC LIMIT :limit OFFSET :offset")
    suspend fun getMessagesPaged(botId: String, limit: Int, offset: Int): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE botId = :botId AND isStarred = 1 AND LENGTH(TRIM(text)) > 0 ORDER BY timestamp DESC")
    suspend fun getStarredMessages(botId: String): List<MessageEntity>

    @Query("UPDATE messages SET isStarred = :starred WHERE id = :msgId")
    suspend fun setMessageStarred(msgId: String, starred: Boolean)

    @Query("UPDATE messages SET reaction = :reaction WHERE id = :msgId")
    suspend fun setMessageReaction(msgId: String, reaction: String)

    @Query(
        "SELECT * FROM messages WHERE botId = :botId AND timestamp < :beforeTimestamp " +
            "AND LENGTH(TRIM(text)) > 0 AND text LIKE '%' || :keyword || '%' " +
            "ORDER BY timestamp DESC LIMIT :limit"
    )
    suspend fun searchOlderMessages(
        botId: String,
        keyword: String,
        beforeTimestamp: Long,
        limit: Int = 6
    ): List<MessageEntity>

    @Query(
        "SELECT * FROM messages WHERE botId = :botId AND timestamp < :beforeTimestamp " +
            "AND LENGTH(TRIM(text)) > 0 ORDER BY timestamp DESC LIMIT :limit"
    )
    suspend fun getOlderMessagesSnapshot(
        botId: String,
        beforeTimestamp: Long,
        limit: Int = 300
    ): List<MessageEntity>
}
