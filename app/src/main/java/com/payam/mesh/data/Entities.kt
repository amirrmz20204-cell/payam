package com.payam.mesh.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room entities. On disk every table lives inside a SQLCipher database whose key is a
 * random 32-byte passphrase sealed by Android Keystore (see DatabaseFactory).
 * In RAM-only mode the same schema lives in an in-memory database and is never written.
 */

@Entity(tableName = "conversations")
data class ConversationEntity(
    @PrimaryKey val id: String,
    /** "direct", "group" or "channel". */
    val type: String,
    val title: String,
    /** Peer id of the other side for direct chats. */
    val peerId: String? = null,
    /** Comma-separated peer ids (group/channel members including us). */
    val members: String = "",
    /** Comma-separated peer ids with admin rights. Channels accept posts only from admins. */
    val admins: String = "",
    /** Random secret embedded in payam://join/<token> links. */
    val inviteToken: String? = null,
    /** Admin who invited us, kept for display. */
    val invitedBy: String? = null,
    val createdAt: Long,
    val updatedAt: Long = 0,
    val lastMessage: String = "",
    val lastMessageAt: Long = 0,
    val unreadCount: Int = 0,
    val muted: Boolean = false
) {
    fun memberList(): List<String> = members.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    fun adminList(): List<String> = admins.split(",").map { it.trim() }.filter { it.isNotEmpty() }
}

@Entity(tableName = "messages", indices = [Index("conversationId"), Index("expiresAt")])
data class MessageEntity(
    /** UUID shared by both sides; incoming duplicates are ignored by primary key. */
    @PrimaryKey val id: String,
    val conversationId: String,
    val senderId: String,
    val senderName: String = "",
    val outgoing: Boolean,
    /** "text", "image", "file", "voice", "system". */
    val type: String,
    val body: String,
    /** Encrypted attachment file id under filesDir/attachments, if any. */
    val attachmentId: String? = null,
    val attachmentMime: String? = null,
    val attachmentSize: Long = 0,
    val durationMs: Long = 0,
    val timestamp: Long,
    /** "queued", "sent", "delivered", "read", "failed". */
    val status: String,
    /** Last delivery path: "mesh", "nostr" or null. */
    val route: String? = null,
    val selfDestructSeconds: Int = 0,
    /** 0 = not armed; otherwise epoch millis when the message is deleted. */
    val expiresAt: Long = 0
)

@Entity(tableName = "contacts")
data class ContactEntity(
    @PrimaryKey val peerId: String,
    val name: String,
    val ed25519Public: String,
    val x25519Public: String,
    val signalIdentity: String,
    val nostrPubkey: String,
    /** Comma-separated relay URLs advertised in the contact's card. */
    val relays: String,
    /** Latest verified signed card JSON, used to start new Signal sessions. */
    val cardJson: String? = null,
    val safetyNumber: String = "",
    val verified: Boolean = false,
    /** True after libsignal reports a changed identity key; drives the warning banner. */
    val identityChanged: Boolean = false,
    val addedAt: Long
)

@Entity(tableName = "outbox")
data class OutboxEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val peerId: String,
    /** Already end-to-end encrypted wire JSON. */
    val payload: String,
    val createdAt: Long,
    val attempts: Int = 0,
    val lastAttemptAt: Long = 0
)

@Entity(tableName = "relays")
data class RelayEntity(
    @PrimaryKey val url: String,
    val enabled: Boolean = true,
    val addedAt: Long = 0
)
