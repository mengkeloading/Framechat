package com.simplechat.app.db

// [FLESH]

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction

@Dao
interface MessageInputProcessingDao {
    @Insert
    suspend fun insert(entity: MessageInputProcessingEntity)

    @Query("UPDATE message_input_processing SET isActive = 0 WHERE messageId = :messageId AND isActive = 1")
    suspend fun deactivate(messageId: String)

    @Query("SELECT * FROM message_input_processing WHERE messageId = :messageId AND isActive = 1 LIMIT 1")
    suspend fun activeOf(messageId: String): MessageInputProcessingEntity?

    @Query("SELECT * FROM message_input_processing WHERE messageId = :messageId ORDER BY version DESC")
    suspend fun allOf(messageId: String): List<MessageInputProcessingEntity>

    @Query("UPDATE message_input_processing SET isActive = (version = :version) WHERE messageId = :messageId")
    suspend fun activateVersion(messageId: String, version: Int)

    /** 同一 messageId 至多一条活跃行：先作废旧版本再插入，不依赖部分唯一索引是否存在。 */
    @Transaction
    suspend fun insertActive(entity: MessageInputProcessingEntity) {
        deactivate(entity.messageId)
        insert(entity)
    }
}
