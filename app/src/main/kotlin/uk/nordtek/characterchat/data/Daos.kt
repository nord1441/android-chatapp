package uk.nordtek.characterchat.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface CharacterDao {
    @Query("SELECT * FROM characters ORDER BY id")
    fun observeAll(): Flow<List<CharacterEntity>>

    @Query("SELECT * FROM characters WHERE id = :id")
    suspend fun get(id: Long): CharacterEntity?

    @Upsert
    suspend fun upsert(entity: CharacterEntity): Long

    @Query("DELETE FROM characters WHERE id = :id")
    suspend fun delete(id: Long)
}

@Dao
interface ChatDao {
    @Insert
    suspend fun insertSession(s: SessionEntity): Long

    @Insert
    suspend fun insertMessage(m: MessageEntity): Long

    @Query("SELECT * FROM sessions WHERE id = :id")
    suspend fun getSession(id: Long): SessionEntity?

    @Query("SELECT * FROM sessions WHERE deletedLocally = 0 ORDER BY lastActivityAt DESC, id DESC")
    fun observeSessions(): Flow<List<SessionEntity>>

    @Query("SELECT * FROM messages WHERE sessionId = :sessionId ORDER BY createdAt, id")
    fun observeMessages(sessionId: Long): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE sessionId = :sessionId ORDER BY createdAt, id")
    suspend fun getMessages(sessionId: Long): List<MessageEntity>

    /** Returns rows touched (0 when unknown or deleted). */
    @Query("UPDATE sessions SET lastActivityAt = :at WHERE id = :id AND deletedLocally = 0")
    suspend fun touch(id: Long, at: Long): Int

    @Query("UPDATE sessions SET notionPageId = :pageId WHERE id = :id")
    suspend fun setNotionPage(id: Long, pageId: String)

    @Query("UPDATE sessions SET title = :title WHERE id = :id")
    suspend fun setTitle(id: Long, title: String)

    @Query("UPDATE sessions SET deletedLocally = 1 WHERE id = :id")
    suspend fun markDeleted(id: Long)

    @Query("DELETE FROM messages WHERE sessionId = :id")
    suspend fun deleteMessages(id: Long)

    @Query("SELECT * FROM sessions WHERE id = :id AND deletedLocally = 0")
    suspend fun getLiveSession(id: Long): SessionEntity?

    @Transaction
    suspend fun appendAndTouch(m: MessageEntity) {
        if (touch(m.sessionId, m.createdAt) == 0) return
        insertMessage(m)
    }

    @Transaction
    suspend fun softDelete(id: Long) {
        markDeleted(id)
        deleteMessages(id)
    }

    @Transaction
    suspend fun resume(id: Long, at: Long): SessionEntity? {
        if (touch(id, at) == 0) return null
        return getLiveSession(id)
    }
}
