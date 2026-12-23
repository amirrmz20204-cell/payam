package com.payam.mesh.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface ConversationDao {
    @Query("SELECT * FROM conversations ORDER BY lastMessageAt DESC, createdAt DESC")
    fun observeAll(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE id = :id")
    suspend fun get(id: String): ConversationEntity?

    @Query("SELECT * FROM conversations WHERE id = :id")
    fun observe(id: String): Flow<ConversationEntity?>

    @Query("SELECT * FROM conversations WHERE type = 'direct' AND peerId = :peerId LIMIT 1")
    suspend fun findDirect(peerId: String): ConversationEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(conversation: ConversationEntity)

    @Update
    suspend fun update(conversation: ConversationEntity)

    @Query("UPDATE conversations SET unreadCount = 0 WHERE id = :id")
    suspend fun clearUnread(id: String)

    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM conversations")
    suspend fun clear()
}

@Dao
interface MessageDao {
    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY timestamp ASC")
    fun observe(conversationId: String): Flow<List<MessageEntity>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(message: MessageEntity): Long

    @Query("SELECT * FROM messages WHERE id = :id")
    suspend fun get(id: String): MessageEntity?

    @Query("UPDATE messages SET status = :status, route = :route WHERE id = :id")
    suspend fun updateStatus(id: String, status: String, route: String?)

    @Query("UPDATE messages SET status = :status WHERE id = :id AND outgoing = 1")
    suspend fun updateReceipt(id: String, status: String)

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM messages WHERE expiresAt > 0 AND expiresAt <= :now")
    suspend fun deleteExpired(now: Long): Int

    @Query("UPDATE messages SET expiresAt = :now + (selfDestructSeconds * 1000) WHERE conversationId = :conversationId AND expiresAt = 0 AND selfDestructSeconds > 0")
    suspend fun armSelfDestruct(conversationId: String, now: Long)

    @Query("DELETE FROM messages WHERE conversationId = :conversationId")
    suspend fun deleteForConversation(conversationId: String)

    @Query("DELETE FROM messages")
    suspend fun clear()
}

@Dao
interface ContactDao {
    @Query("SELECT * FROM contacts ORDER BY name ASC")
    fun observeAll(): Flow<List<ContactEntity>>

    @Query("SELECT * FROM contacts WHERE peerId = :peerId")
    suspend fun get(peerId: String): ContactEntity?

    @Query("SELECT * FROM contacts WHERE nostrPubkey = :pubkey LIMIT 1")
    suspend fun findByNostr(pubkey: String): ContactEntity?

    @Query("SELECT * FROM contacts WHERE signalIdentity = :identityB64 LIMIT 1")
    suspend fun findBySignalIdentity(identityB64: String): ContactEntity?

    @Query("SELECT * FROM contacts")
    suspend fun getAll(): List<ContactEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(contact: ContactEntity)

    @Query("UPDATE contacts SET identityChanged = :changed WHERE peerId = :peerId")
    suspend fun setIdentityChanged(peerId: String, changed: Boolean)

    @Query("UPDATE contacts SET verified = :verified WHERE peerId = :peerId")
    suspend fun setVerified(peerId: String, verified: Boolean)

    @Query("DELETE FROM contacts WHERE peerId = :peerId")
    suspend fun delete(peerId: String)

    @Query("DELETE FROM contacts")
    suspend fun clear()
}

@Dao
interface OutboxDao {
    @Query("SELECT * FROM outbox ORDER BY id ASC LIMIT 50")
    suspend fun nextBatch(): List<OutboxEntity>

    @Insert
    suspend fun insert(item: OutboxEntity): Long

    @Query("DELETE FROM outbox WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("UPDATE outbox SET attempts = attempts + 1, lastAttemptAt = :now WHERE id = :id")
    suspend fun markAttempt(id: Long, now: Long)

    @Query("SELECT COUNT(*) FROM outbox")
    suspend fun count(): Int

    @Query("DELETE FROM outbox WHERE createdAt < :cutoff")
    suspend fun deleteOlderThan(cutoff: Long)

    @Query("DELETE FROM outbox")
    suspend fun clear()
}

@Dao
interface RelayDao {
    @Query("SELECT * FROM relays ORDER BY url ASC")
    fun observeAll(): Flow<List<RelayEntity>>

    @Query("SELECT * FROM relays")
    suspend fun getAll(): List<RelayEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(relay: RelayEntity)

    @Query("DELETE FROM relays WHERE url = :url")
    suspend fun delete(url: String)

    @Query("DELETE FROM relays")
    suspend fun clear()
}
