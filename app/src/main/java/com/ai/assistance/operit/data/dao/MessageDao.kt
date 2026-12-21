package com.ai.assistance.operit.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.ai.assistance.operit.data.model.ChatMessageLocatorPreview
import com.ai.assistance.operit.data.model.MessageEntity

private const val SELECTED_TEXT = "CASE WHEN m.selectedVariantIndex = 0 THEN m.content ELSE v.content END"
// Missing variants in old archives still occupy a paging slot. Never show the unselected draft.
private const val NO_PREVIEW = "m.displayMode = 'HIDDEN_PLACEHOLDER' OR (m.selectedVariantIndex <> 0 AND v.variantId IS NULL)"
private const val MESSAGE_SOURCE = """
    FROM messages m LEFT JOIN message_variants v ON v.chatId = m.chatId
        AND v.messageTimestamp = m.timestamp AND v.variantIndex = m.selectedVariantIndex
"""
// Match ChatContentDao's (timestamp, messageId) ordering before filtering out any rows.
private const val OCCURRENCE = """(SELECT COUNT(*) FROM messages sameTime
    WHERE sameTime.chatId = m.chatId AND sameTime.timestamp = m.timestamp AND sameTime.messageId < m.messageId)"""
private const val TIMESTAMP_COUNT = """(SELECT COUNT(*) FROM messages peers
    WHERE peers.chatId = m.chatId AND peers.timestamp = m.timestamp)"""
private const val POSITION = """(SELECT COUNT(*) FROM messages earlier
    WHERE earlier.chatId = m.chatId AND earlier.timestamp < m.timestamp) + $OCCURRENCE"""

internal const val SEARCH_CHUNK_SIZE = 16_384
private const val SEARCH_COLUMNS = """
    m.messageId, m.chatId, m.timestamp, m.sender, m.isFavorite, m.selectedVariantIndex,
    $OCCURRENCE AS timestampOccurrence, $TIMESTAMP_COUNT AS timestampCount, SUBSTR($SELECTED_TEXT, 1, $SEARCH_CHUNK_SIZE) AS content,
    LENGTH($SELECTED_TEXT) AS characterCount
"""
private const val SEARCH_FILTER = """
    m.messageId > :afterId AND m.displayMode = 'NORMAL' AND m.sender IN ('user', 'ai', 'assistant')
    AND INSTR(LOWER($SELECTED_TEXT), LOWER(:needle)) > 0
    ORDER BY m.messageId LIMIT :limit
"""

data class ChatSearchCandidate(
    val messageId: Long,
    val chatId: String,
    val timestamp: Long,
    val sender: String,
    val isFavorite: Boolean,
    val selectedVariantIndex: Int,
    val timestampOccurrence: Int,
    val timestampCount: Int,
    val messageIndex: Int?,
    val content: String,
    val characterCount: Int,
)

/** 消息DAO接口，定义对消息表的数据访问方法 */
@Dao
interface MessageDao {
    /** 获取消息总数 */
    @Query("SELECT COUNT(*) FROM messages")
    suspend fun getTotalMessageCount(): Int

    @Query(
        "SELECT COUNT(*) FROM messages WHERE chatId = :chatId AND (:upToTimestampInclusive IS NULL OR timestamp <= :upToTimestampInclusive)"
    )
    suspend fun countMessagesForChatUpToTimestamp(
        chatId: String,
        upToTimestampInclusive: Long?,
    ): Int

    @Query(
        """
        SELECT
            $POSITION AS messageIndex,
            m.timestamp, m.sender,
            CASE
                WHEN $NO_PREVIEW THEN ''
                ELSE SUBSTR($SELECTED_TEXT, 1, :previewCharCount)
            END AS previewContent,
            CASE
                WHEN $NO_PREVIEW THEN 0
                ELSE LENGTH($SELECTED_TEXT)
            END AS contentLength,
            m.displayMode, m.isFavorite, m.selectedVariantIndex, $OCCURRENCE AS timestampOccurrence,
            $TIMESTAMP_COUNT AS timestampCount, NULL AS sourceHash
        $MESSAGE_SOURCE
        WHERE m.chatId = :chatId
        ORDER BY m.timestamp, m.messageId
        """
    )
    suspend fun getLocatorPreviewsForChat(
        chatId: String,
        previewCharCount: Int,
    ): List<ChatMessageLocatorPreview>

    // A separate scoped query lets SQLite seek by chatId even for a single common character.
    @Query("SELECT $POSITION AS messageIndex, $SEARCH_COLUMNS $MESSAGE_SOURCE " +
        "WHERE m.chatId = :chatId AND $SEARCH_FILTER")
    suspend fun searchChatCandidates(
        chatId: String,
        needle: String,
        afterId: Long,
        limit: Int,
    ): List<ChatSearchCandidate>

    // Cross-chat results need an address and an excerpt, not an absolute index in each chat.
    @Query("SELECT NULL AS messageIndex, $SEARCH_COLUMNS $MESSAGE_SOURCE WHERE $SEARCH_FILTER")
    suspend fun searchAllChatCandidates(
        needle: String,
        afterId: Long,
        limit: Int,
    ): List<ChatSearchCandidate>

    @Query("SELECT SUBSTR($SELECTED_TEXT, :start, $SEARCH_CHUNK_SIZE) $MESSAGE_SOURCE " +
        "WHERE m.messageId = :messageId AND m.selectedVariantIndex = :variantIndex AND m.displayMode = 'NORMAL'")
    suspend fun searchContentChunk(messageId: Long, variantIndex: Int, start: Int): String?

    @Query(
        "SELECT EXISTS(SELECT 1 FROM messages WHERE chatId = :chatId AND timestamp < :beforeTimestampExclusive LIMIT 1)"
    )
    suspend fun existsMessagesBeforeTimestamp(
        chatId: String,
        beforeTimestampExclusive: Long,
    ): Boolean

    @Query(
        "SELECT EXISTS(SELECT 1 FROM messages WHERE chatId = :chatId AND timestamp > :afterTimestampExclusive LIMIT 1)"
    )
    suspend fun existsMessagesAfterTimestamp(
        chatId: String,
        afterTimestampExclusive: Long,
    ): Boolean

    @Query(
        "SELECT timestamp FROM messages WHERE chatId = :chatId AND sender = 'summary' ORDER BY timestamp DESC LIMIT 1"
    )
    suspend fun getLatestSummaryTimestamp(chatId: String): Long?

    @Query(
        "SELECT timestamp FROM messages WHERE chatId = :chatId AND sender = 'summary' AND timestamp < :beforeTimestampExclusive ORDER BY timestamp DESC LIMIT 1"
    )
    suspend fun getLatestSummaryTimestampBefore(
        chatId: String,
        beforeTimestampExclusive: Long,
    ): Long?

    @Query(
        "SELECT timestamp FROM messages WHERE chatId = :chatId AND sender = 'summary' AND timestamp <= :upToTimestampInclusive ORDER BY timestamp DESC LIMIT 1"
    )
    suspend fun getLatestSummaryTimestampUpTo(
        chatId: String,
        upToTimestampInclusive: Long,
    ): Long?

    @Query(
        "SELECT EXISTS(SELECT 1 FROM messages WHERE chatId = :chatId AND sender = 'user' LIMIT 1)"
    )
    suspend fun existsUserMessage(chatId: String): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM messages WHERE chatId = :chatId LIMIT 1)")
    suspend fun existsAnyMessage(chatId: String): Boolean

    @Query("SELECT chatId AS chatId, COUNT(*) AS count FROM messages GROUP BY chatId")
    suspend fun getMessageCountsByChatId(): List<ChatMessageCount>

    /** 插入单条消息并返回消息ID */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(message: MessageEntity): Long

    /** 批量插入消息 */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessages(messages: List<MessageEntity>)

    @Query(
        """
        INSERT INTO messages (
            chatId,
            sender,
            content,
            timestamp,
            orderIndex,
            roleName,
            selectedVariantIndex,
            provider,
            modelName,
            inputTokens,
            outputTokens,
            cachedInputTokens,
            sentAt,
            outputDurationMs,
            waitDurationMs,
            completedAt,
            displayMode,
            isFavorite
        )
        SELECT
            :targetChatId,
            sender,
            content,
            timestamp,
            orderIndex,
            roleName,
            selectedVariantIndex,
            provider,
            modelName,
            inputTokens,
            outputTokens,
            cachedInputTokens,
            sentAt,
            outputDurationMs,
            waitDurationMs,
            completedAt,
            displayMode,
            isFavorite
        FROM messages
        WHERE chatId = :sourceChatId
            AND (:upToTimestampInclusive IS NULL OR timestamp <= :upToTimestampInclusive)
        """
    )
    suspend fun copyMessagesToChat(
        sourceChatId: String,
        targetChatId: String,
        upToTimestampInclusive: Long?,
    )

    /** 更新消息内容 */
    @Query("UPDATE messages SET content = :content WHERE messageId = :messageId")
    suspend fun updateMessageContent(messageId: Long, content: String)

    /** 更新整条消息 */
    @Update
    suspend fun updateMessage(message: MessageEntity)

    /** 获取指定聊天中最大的序号 */
    @Query("SELECT MAX(orderIndex) FROM messages WHERE chatId = :chatId")
    suspend fun getMaxOrderIndex(chatId: String): Int?

    /** 删除指定聊天的所有消息 */
    @Query("DELETE FROM messages WHERE chatId = :chatId")
    suspend fun deleteAllMessagesForChat(chatId: String)

    /** 删除指定聊天中从某个时间戳开始的所有消息 */
    @Query("DELETE FROM messages WHERE chatId = :chatId AND timestamp >= :timestamp")
    suspend fun deleteMessagesFrom(chatId: String, timestamp: Long)

    @Query("DELETE FROM messages WHERE chatId = :chatId AND timestamp = :timestamp")
    suspend fun deleteMessageByTimestamp(chatId: String, timestamp: Long)

    @Query(
        "UPDATE messages SET selectedVariantIndex = :selectedVariantIndex WHERE chatId = :chatId AND timestamp = :timestamp"
    )
    suspend fun updateSelectedVariantIndex(
        chatId: String,
        timestamp: Long,
        selectedVariantIndex: Int,
    )

    @Query(
        "UPDATE messages SET isFavorite = :isFavorite WHERE chatId = :chatId AND timestamp = :timestamp"
    )
    suspend fun updateMessageFavorite(
        chatId: String,
        timestamp: Long,
        isFavorite: Boolean,
    )

    /** 批量重命名消息中的角色名 */
    @Query("UPDATE messages SET roleName = :newName WHERE roleName = :oldName")
    suspend fun renameRoleName(oldName: String, newName: String): Int
}
