package com.payam.mesh.data

import android.content.Context
import android.net.Uri
import com.payam.mesh.crypto.CryptoBox
import com.payam.mesh.crypto.Identity
import com.payam.mesh.crypto.SecureStore
import com.payam.mesh.crypto.SignalSessionManager
import com.payam.mesh.crypto.SignalWire
import com.payam.mesh.model.ContactCard
import com.payam.mesh.model.InviteLink
import com.payam.mesh.transport.SendTarget
import com.payam.mesh.transport.TransportRouter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.message.PreKeySignalMessage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

/** Result of trying to add a contact from a QR/link string. */
sealed class AddContactResult {
    data class Contact(val conversationId: String, val name: String) : AddContactResult()
    data class GroupInvite(val conversationId: String, val name: String) : AddContactResult()
    object Invalid : AddContactResult()
}

/** Local media chosen by the user; kept only in memory until it is encrypted and sent. */
data class OutgoingAttachment(val bytes: ByteArray, val mime: String, val name: String)

/**
 * Single entry point for conversations, messages, contacts, attachments and delivery.
 *
 * Security invariants held here:
 *  - Message text is encrypted with libsignal (pairwise session or group sender key)
 *    BEFORE it reaches any transport. Transports only ever see ciphertext envelopes.
 *  - Incoming payloads are dropped when signature, MAC, membership or role checks fail
 *    (channels accept posts only from admins; group updates only from admins).
 *  - Attachments are stored encrypted with AES-256-GCM under a key derived from a
 *    Keystore-sealed file key; the database only holds metadata and the attachment id.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MessageRepository(
    context: Context,
    private val databaseFlow: StateFlow<PayamDatabase?>,
    private val secure: SecureStore,
    private val identityProvider: () -> Identity?,
    private val signalProvider: () -> SignalSessionManager?,
    private val router: TransportRouter,
    private val settingsStore: SettingsStore,
    private val onOutboxQueued: () -> Unit = {},
    private val onTransportSettingsChanged: () -> Unit = {}
) {
    private val appContext = context.applicationContext
    private val processing = Mutex()

    @Volatile
    private var cachedFilesKey: ByteArray? = null

    val conversations: Flow<List<ConversationEntity>> =
        databaseFlow.filterNotNull().flatMapLatest { it.conversationDao().observeAll() }

    val contacts: Flow<List<ContactEntity>> =
        databaseFlow.filterNotNull().flatMapLatest { it.contactDao().observeAll() }

    val relays: Flow<List<RelayEntity>> =
        databaseFlow.filterNotNull().flatMapLatest { it.relayDao().observeAll() }

    fun messages(conversationId: String): Flow<List<MessageEntity>> =
        databaseFlow.filterNotNull().flatMapLatest { it.messageDao().observe(conversationId) }

    fun conversation(conversationId: String): Flow<ConversationEntity?> =
        databaseFlow.filterNotNull().flatMapLatest { it.conversationDao().observe(conversationId) }

    fun contact(peerId: String): Flow<ContactEntity?> =
        databaseFlow.filterNotNull().flatMapLatest { db ->
            db.contactDao().observeAll().map { list -> list.firstOrNull { it.peerId == peerId } }
        }

    // ---- Identity card ----

    /** Builds a fresh signed contact card with a new one-time prekey. */
    fun ownCard(): ContactCard? {
        val identity = identityProvider() ?: return null
        val signal = signalProvider() ?: return null
        return runCatching {
            ContactCard.create(identity, signal.newPreKeyMaterial(), identity.nostrPublicHex, settingsStore.relays)
        }.getOrNull()
    }

    fun ownCardLink(): String? = ownCard()?.toLink()

    // ---- Relays ----

    suspend fun seedRelaysIfEmpty() {
        val database = databaseFlow.value ?: return
        runCatching {
            if (database.relayDao().getAll().isEmpty()) {
                val now = System.currentTimeMillis()
                settingsStore.relays.forEach { url -> database.relayDao().upsert(RelayEntity(url, true, now)) }
            }
        }
    }

    suspend fun setRelays(urls: List<String>) {
        val database = databaseFlow.value ?: return
        val clean = urls.map { it.trim() }.filter { it.startsWith("wss://") || it.startsWith("ws://") }.distinct()
        database.relayDao().clear()
        val now = System.currentTimeMillis()
        clean.forEach { database.relayDao().upsert(RelayEntity(it, true, now)) }
        settingsStore.setRelays(clean)
        onTransportSettingsChanged()
    }

    suspend fun addRelay(url: String) {
        val trimmed = url.trim()
        if (!trimmed.startsWith("wss://") && !trimmed.startsWith("ws://")) return
        val database = databaseFlow.value ?: return
        database.relayDao().upsert(RelayEntity(trimmed, true, System.currentTimeMillis()))
        settingsStore.setRelays(settingsStore.relays + trimmed)
        onTransportSettingsChanged()
    }

    suspend fun removeRelay(url: String) {
        val database = databaseFlow.value ?: return
        database.relayDao().delete(url)
        settingsStore.setRelays(settingsStore.relays.filter { it != url })
        onTransportSettingsChanged()
    }

    // ---- Contacts and invites ----

    suspend fun addContact(card: ContactCard): ConversationEntity? {
        val database = databaseFlow.value ?: return null
        if (!card.verify()) return null
        val ownId = ownId()
        if (card.peerId == ownId) return null
        val existing = database.contactDao().get(card.peerId)
        val newIdentity = CryptoBox.b64(card.signalIdentity)
        val identityChanged = existing != null && existing.signalIdentity != newIdentity
        val safety = signalProvider()?.let {
            runCatching { it.safetyNumber(card.peerId, card.signalIdentity) }.getOrNull()
        } ?: ""
        val contact = ContactEntity(
            peerId = card.peerId,
            name = card.name,
            ed25519Public = CryptoBox.b64(card.ed25519Public),
            x25519Public = CryptoBox.b64(card.x25519Public),
            signalIdentity = newIdentity,
            nostrPubkey = card.nostrPubkey,
            relays = card.relays.joinToString(","),
            cardJson = card.toJson().toString(),
            safetyNumber = safety,
            verified = existing?.verified ?: false,
            identityChanged = existing?.identityChanged == true || identityChanged,
            addedAt = existing?.addedAt ?: System.currentTimeMillis()
        )
        database.contactDao().upsert(contact)
        if (identityChanged) {
            // A changed Signal identity means the old ratchet partner is gone. Drop the
            // old session so the next message starts a new X3DH handshake with the new
            // prekey bundle, and keep the warning flag for the UI.
            signalProvider()?.resetSession(card.peerId)
        }
        return ensureDirectConversation(contact)
    }

    suspend fun addContactFromText(text: String): AddContactResult {
        val trimmed = text.trim()
        ContactCard.fromLink(trimmed)?.let { card ->
            val conversation = addContact(card) ?: return AddContactResult.Invalid
            sendHello(card.peerId)
            return AddContactResult.Contact(conversation.id, card.name)
        }
        InviteLink.fromLink(trimmed)?.let { invite ->
            val conversation = acceptInvite(invite) ?: return AddContactResult.Invalid
            return AddContactResult.GroupInvite(conversation.id, invite.name)
        }
        return AddContactResult.Invalid
    }

    /** Tells a peer our signed card so they can start a Signal session with us. */
    private suspend fun sendHello(peerId: String) {
        val card = ownCard() ?: return
        sendControl(peerId, JSONObject().put("t", "hello").put("card", card.toJson()))
    }

    /** Joins a group/channel through payam://join/<token>: sends a signed join request to the inviter. */
    suspend fun acceptInvite(invite: InviteLink): ConversationEntity? {
        val database = databaseFlow.value ?: return null
        if (!invite.inviter.verify()) return null
        if (invite.inviter.peerId == ownId()) return null
        addContact(invite.inviter) ?: return null
        val now = System.currentTimeMillis()
        val conversationId = "group_${invite.groupId}"
        val type = if (invite.isChannel) "channel" else "group"
        val existing = database.conversationDao().get(conversationId)
        val conversation = existing?.copy(
            type = type,
            title = invite.name.ifBlank { existing.title },
            inviteToken = invite.token,
            updatedAt = now
        ) ?: ConversationEntity(
            id = conversationId,
            type = type,
            title = invite.name.ifBlank { if (invite.isChannel) "کانال" else "گروه" },
            members = "",
            admins = "",
            inviteToken = invite.token,
            invitedBy = invite.inviter.peerId,
            createdAt = now,
            updatedAt = now
        )
        database.conversationDao().upsert(conversation)
        val join = JSONObject().apply {
            put("t", "join")
            put("gid", invite.groupId)
            put("token", invite.token)
            put("card", ownCard()?.toJson())
        }
        sendControl(invite.inviter.peerId, join)
        return conversation
    }

    /** Creates a group or channel. Creator is the first admin; the invite link uses a random token. */
    suspend fun createGroup(title: String, channel: Boolean, memberPeerIds: List<String>): ConversationEntity? {
        val database = databaseFlow.value ?: return null
        val own = identityProvider() ?: return null
        val gid = UUID.randomUUID().toString()
        val token = CryptoBox.hex(CryptoBox.randomBytes(16))
        val now = System.currentTimeMillis()
        val members = (listOf(own.peerId) + memberPeerIds).distinct()
        val conversation = ConversationEntity(
            id = "group_$gid",
            type = if (channel) "channel" else "group",
            title = title.trim().ifEmpty { if (channel) "کانال" else "گروه" },
            members = members.joinToString(","),
            admins = own.peerId,
            inviteToken = token,
            invitedBy = own.peerId,
            createdAt = now,
            updatedAt = now
        )
        database.conversationDao().upsert(conversation)
        val signal = signalProvider()
        if (signal != null) {
            runCatching {
                // Fresh sender key for the new group, handed to members only through
                // their pairwise Signal sessions.
                val skdm = signal.rotateOwnSenderKey(UUID.fromString(gid))
                distributeSenderKey(conversation, gid, skdm)
            }
        }
        for (member in members) {
            if (member != own.peerId) runCatching { sendGroupInfo(conversation, member) }
        }
        return conversation
    }

    suspend fun setAdmin(conversationId: String, memberPeerId: String, admin: Boolean): Boolean {
        val database = databaseFlow.value ?: return false
        val ownId = ownId() ?: return false
        val conversation = database.conversationDao().get(conversationId) ?: return false
        if (conversation.type == "direct" || ownId !in conversation.adminList()) return false
        if (memberPeerId !in conversation.memberList()) return false
        val admins = conversation.adminList().toMutableList()
        if (admin) {
            if (memberPeerId !in admins) admins.add(memberPeerId)
        } else {
            if (memberPeerId == ownId) return false
            admins.remove(memberPeerId)
        }
        val updated = conversation.copy(admins = admins.joinToString(","), updatedAt = System.currentTimeMillis())
        database.conversationDao().upsert(updated)
        val gid = conversationId.removePrefix("group_")
        val signal = signalProvider()
        if (signal != null) {
            runCatching {
                // Role change = membership change for key purposes: rotate the sender key.
                val skdm = signal.rotateOwnSenderKey(UUID.fromString(gid))
                distributeSenderKey(updated, gid, skdm)
            }
        }
        for (member in updated.memberList()) runCatching { sendGroupInfo(updated, member) }
        return true
    }

    suspend fun setContactVerified(peerId: String, verified: Boolean) {
        val database = databaseFlow.value ?: return
        database.contactDao().setVerified(peerId, verified)
        if (verified) database.contactDao().setIdentityChanged(peerId, false)
    }

    suspend fun markIdentityChanged(peerId: String) {
        databaseFlow.value?.contactDao()?.setIdentityChanged(peerId, true)
    }

    private suspend fun ensureDirectConversation(contact: ContactEntity): ConversationEntity {
        val database = databaseFlow.value ?: error("Database is not open")
        val now = System.currentTimeMillis()
        val existing = database.conversationDao().findDirect(contact.peerId)
        val conversation = existing?.copy(title = contact.name, updatedAt = now) ?: ConversationEntity(
            id = "direct_${contact.peerId}",
            type = "direct",
            title = contact.name,
            peerId = contact.peerId,
            createdAt = now,
            updatedAt = now
        )
        database.conversationDao().upsert(conversation)
        return conversation
    }

    // ---- Sending ----

    /**
     * Sends a text/attachment/voice message. Returns false when the input is rejected
     * (for example a non-admin posting in a channel, or an attachment above the size cap).
     */
    suspend fun sendText(
        conversationId: String,
        text: String,
        kind: String = "text",
        attachment: OutgoingAttachment? = null,
        durationMs: Long = 0L
    ): Boolean {
        val database = databaseFlow.value ?: return false
        val own = identityProvider() ?: return false
        val conversation = database.conversationDao().get(conversationId) ?: return false
        if (attachment != null && attachment.bytes.size > MAX_ATTACHMENT_BYTES) return false
        if (kind == "channel") return false
        // Channels: only admins may post.
        if (conversation.type == "channel" && own.peerId !in conversation.adminList()) return false
        if (text.isBlank() && attachment == null) return false

        val now = System.currentTimeMillis()
        val messageId = UUID.randomUUID().toString()
        val selfDestruct = settingsStore.settings.value.selfDestructSeconds
        var attachmentId: String? = null
        if (attachment != null) attachmentId = storeAttachment(attachment.bytes)

        val entity = MessageEntity(
            id = messageId,
            conversationId = conversationId,
            senderId = own.peerId,
            senderName = own.displayName,
            outgoing = true,
            type = kind,
            body = text,
            attachmentId = attachmentId,
            attachmentMime = attachment?.mime,
            attachmentSize = attachment?.bytes?.size?.toLong() ?: 0L,
            durationMs = durationMs,
            timestamp = now,
            status = "queued",
            selfDestructSeconds = selfDestruct
        )
        database.messageDao().insert(entity)
        updateConversationSummary(database, conversation, summaryFor(kind, text), now)

        val payload = JSONObject().apply {
            put("v", 1)
            put("t", "msg")
            put("id", messageId)
            put("conv", conversationId)
            put("kind", kind)
            put("body", text)
            put("ts", now)
            put("sd", selfDestruct)
            put("dur", durationMs)
            if (attachment != null) {
                put("attMime", attachment.mime)
                put("attSize", attachment.bytes.size)
                put("attData", CryptoBox.b64(attachment.bytes))
            }
        }.toString()

        val route = deliver(conversation, payload, messageId)
        database.messageDao().updateStatus(messageId, if (route != null) "sent" else "queued", route)
        return true
    }

    /** Encrypts [payload] end to end and hands the ciphertext to the transport router. */
    private suspend fun deliver(conversation: ConversationEntity, payload: String, messageId: String): String? {
        val database = databaseFlow.value ?: return null
        val signal = signalProvider() ?: return null
        return try {
            when (conversation.type) {
                "direct" -> {
                    val peerId = conversation.peerId ?: return null
                    val contact = database.contactDao().get(peerId) ?: return null
                    ensureSignalSession(contact, signal)
                    val control = JSONObject().put("t", "msg").put("env", JSONObject(payload))
                    val wire = signal.encrypt(peerId, control.toString().toByteArray(Charsets.UTF_8))
                    router.send(targetFor(contact), signalWireBytes(wire))
                }
                else -> {
                    val gid = UUID.fromString(conversation.id.removePrefix("group_"))
                    if (!signal.hasOwnSenderKey(gid)) {
                        val skdm = signal.rotateOwnSenderKey(gid)
                        distributeSenderKey(conversation, gid.toString(), skdm)
                    }
                    val ciphertext = signal.encryptGroup(gid, payload.toByteArray(Charsets.UTF_8))
                    val wire = JSONObject()
                        .put("v", 1)
                        .put("t", "grp")
                        .put("gid", gid.toString())
                        .put("b", CryptoBox.b64(ciphertext))
                        .toString()
                        .toByteArray(Charsets.UTF_8)
                    var best: String? = null
                    for (member in conversation.memberList()) {
                        if (member == ownId()) continue
                        val contact = database.contactDao().get(member) ?: continue
                        val route = runCatching { router.send(targetFor(contact), wire) }.getOrNull()
                        if (route == TransportRouter.ROUTE_NOSTR) best = route
                        if (route == TransportRouter.ROUTE_MESH && best == null) best = route
                    }
                    best
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun sendControl(peerId: String, control: JSONObject): Boolean {
        val database = databaseFlow.value ?: return false
        val signal = signalProvider() ?: return false
        val contact = database.contactDao().get(peerId) ?: return false
        return try {
            ensureSignalSession(contact, signal)
            val wire = signal.encrypt(peerId, control.toString().toByteArray(Charsets.UTF_8))
            router.send(targetFor(contact), signalWireBytes(wire)) != null
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun ensureSignalSession(contact: ContactEntity, signal: SignalSessionManager) {
        if (signal.hasSession(contact.peerId)) return
        val card = contact.cardJson?.let { runCatching { ContactCard.fromJson(JSONObject(it)) }.getOrNull() } ?: return
        if (!card.verify()) return
        signal.processPreKeyBundle(card.preKeyMaterial())
    }

    private fun targetFor(contact: ContactEntity): SendTarget = SendTarget(
        peerId = contact.peerId,
        nostrPubkey = contact.nostrPubkey.takeIf { it.length == 64 },
        relays = contact.relays.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    )

    private fun signalWireBytes(wire: SignalWire): ByteArray = JSONObject()
        .put("v", 1)
        .put("t", "sig")
        .put("mt", wire.type)
        .put("b", CryptoBox.b64(wire.data))
        .toString()
        .toByteArray(Charsets.UTF_8)

    private suspend fun distributeSenderKey(conversation: ConversationEntity, gid: String, skdm: ByteArray) {
        val control = JSONObject().put("t", "skdm").put("gid", gid).put("d", CryptoBox.b64(skdm))
        for (member in conversation.memberList()) {
            if (member == ownId()) continue
            runCatching { sendControl(member, control) }
        }
    }

    private suspend fun sendGroupInfo(conversation: ConversationEntity, toPeerId: String) {
        val gid = conversation.id.removePrefix("group_")
        val control = JSONObject().apply {
            put("t", "group_info")
            put("gid", gid)
            put("title", conversation.title)
            put("channel", conversation.type == "channel")
            put("admins", JSONArray(conversation.adminList()))
            put("members", JSONArray(conversation.memberList()))
            put("invite", conversation.inviteToken ?: "")
        }
        runCatching { sendControl(toPeerId, control) }
    }

    // ---- Receiving ----

    suspend fun onIncomingMeshEnvelope(envelope: ByteArray) {
        val text = runCatching { String(envelope, Charsets.UTF_8) }.getOrNull() ?: return
        processWire(text)
    }

    suspend fun onIncomingNostr(fromNostrPubkey: String, payload: String) {
        val database = databaseFlow.value ?: return
        // Only contacts with a known signed card can be decrypted (we need their
        // prekey bundle to start a Signal session). Unknown senders are ignored.
        database.contactDao().findByNostr(fromNostrPubkey) ?: return
        processWire(payload)
    }

    private suspend fun processWire(text: String) = processing.withLock {
        val database = databaseFlow.value ?: return
        val signal = signalProvider() ?: return
        val wire = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (wire.optString("t")) {
            "sig" -> handleSignalWire(database, signal, wire)
            "grp" -> handleGroupWire(database, signal, wire)
            else -> Unit
        }
    }

    /**
     * Decrypts a pairwise Signal message without any sender id in the envelope.
     * PreKey messages carry the sender's Signal identity key, which we match against
     * contacts. Whisper messages carry no sender field, so we try sessions of known
     * contacts until one authenticates (failed MAC trials leave state untouched).
     */
    private suspend fun handleSignalWire(database: PayamDatabase, signal: SignalSessionManager, wire: JSONObject) {
        val type = wire.optInt("mt", -1)
        val data = runCatching { CryptoBox.b64Decode(wire.getString("b")) }.getOrNull() ?: return
        var senderId: String? = null
        var plaintext: ByteArray? = null

        if (type == CiphertextMessage.PREKEY_TYPE) {
            val identityB64 = runCatching {
                CryptoBox.b64(PreKeySignalMessage(data).identityKey.serialize())
            }.getOrNull() ?: return
            val contact = database.contactDao().findBySignalIdentity(identityB64) ?: return
            senderId = contact.peerId
            plaintext = runCatching { signal.decrypt(contact.peerId, SignalWire(type, data)) }.getOrNull()
        } else if (type == CiphertextMessage.WHISPER_TYPE) {
            for (contact in database.contactDao().getAll()) {
                if (!signal.hasSession(contact.peerId)) continue
                val result = runCatching { signal.decrypt(contact.peerId, SignalWire(type, data)) }.getOrNull()
                if (result != null) {
                    senderId = contact.peerId
                    plaintext = result
                    break
                }
            }
        }

        val sender = senderId ?: return
        val bytes = plaintext ?: return
        val control = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return
        handleControl(database, signal, sender, control)
    }

    private suspend fun handleGroupWire(database: PayamDatabase, signal: SignalSessionManager, wire: JSONObject) {
        val gid = wire.optString("gid")
        val conversation = database.conversationDao().get("group_$gid") ?: return
        val uuid = runCatching { UUID.fromString(gid) }.getOrNull() ?: return
        val data = runCatching { CryptoBox.b64Decode(wire.getString("b")) }.getOrNull() ?: return
        var senderId: String? = null
        var plaintext: ByteArray? = null
        val candidates = (conversation.memberList() + conversation.adminList() +
            database.contactDao().getAll().map { it.peerId }).distinct()
        for (candidate in candidates) {
            if (candidate == ownId()) continue
            val result = runCatching { signal.decryptGroup(candidate, uuid, data) }.getOrNull()
            if (result != null) {
                senderId = candidate
                plaintext = result
                break
            }
        }
        val sender = senderId ?: return
        val bytes = plaintext ?: return
        // Channel rule: only admins may post. Enforced on every receiver, not in the UI.
        if (conversation.type == "channel" && sender !in conversation.adminList()) return
        val payload = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return
        handleChatPayload(database, sender, payload, conversation)
    }

    private suspend fun handleControl(
        database: PayamDatabase,
        signal: SignalSessionManager,
        senderId: String,
        control: JSONObject
    ) {
        when (control.optString("t")) {
            "hello" -> {
                val card = control.optJSONObject("card")?.let {
                    runCatching { ContactCard.fromJson(it) }.getOrNull()
                } ?: return
                if (card.peerId != senderId) return
                if (card.verify()) addContact(card)
            }
            "msg" -> {
                val envelope = control.optJSONObject("env") ?: return
                handleChatPayload(database, senderId, envelope, null)
            }
            "ack" -> {
                val ids = control.optJSONArray("ids") ?: return
                val status = if (control.optString("kind") == "read") "read" else "delivered"
                for (i in 0 until ids.length()) database.messageDao().updateReceipt(ids.optString(i), status)
            }
            "skdm" -> {
                val gid = control.optString("gid")
                val data = control.optString("d")
                if (gid.isEmpty() || data.isEmpty()) return
                runCatching {
                    signal.processSenderKey(senderId, UUID.fromString(gid), CryptoBox.b64Decode(data))
                }
            }
            "group_info" -> handleGroupInfo(database, senderId, control)
            "join" -> handleJoinRequest(database, signal, senderId, control)
        }
    }

    private suspend fun handleGroupInfo(database: PayamDatabase, senderId: String, control: JSONObject) {
        val own = ownId() ?: return
        val gid = control.optString("gid")
        if (gid.isEmpty()) return
        val admins = control.optJSONArray("admins").toStringList()
        val members = control.optJSONArray("members").toStringList()
        if (own !in members || senderId !in admins) return
        val title = control.optString("title", "گروه").take(128)
        val channel = control.optBoolean("channel", false)
        val now = System.currentTimeMillis()
        val id = "group_$gid"
        val existing = database.conversationDao().get(id)
        if (existing == null) {
            database.conversationDao().upsert(
                ConversationEntity(
                    id = id,
                    type = if (channel) "channel" else "group",
                    title = title.ifBlank { if (channel) "کانال" else "گروه" },
                    members = members.distinct().joinToString(","),
                    admins = admins.distinct().joinToString(","),
                    inviteToken = control.optString("invite", "").takeIf { it.isNotEmpty() },
                    invitedBy = senderId,
                    createdAt = now,
                    updatedAt = now
                )
            )
        } else {
            // Only an existing admin may change group state.
            if (senderId !in existing.adminList()) return
            database.conversationDao().upsert(
                existing.copy(
                    type = if (channel) "channel" else "group",
                    title = title.ifBlank { existing.title },
                    members = members.distinct().joinToString(","),
                    admins = admins.distinct().joinToString(","),
                    updatedAt = now
                )
            )
        }
    }

    private suspend fun handleJoinRequest(
        database: PayamDatabase,
        signal: SignalSessionManager,
        senderId: String,
        control: JSONObject
    ) {
        val gid = control.optString("gid")
        val token = control.optString("token")
        if (gid.isEmpty() || token.isEmpty()) return
        val conversation = database.conversationDao().get("group_$gid") ?: return
        if (conversation.inviteToken.isNullOrEmpty() || conversation.inviteToken != token) return
        val card = control.optJSONObject("card")?.let { runCatching { ContactCard.fromJson(it) }.getOrNull() } ?: return
        if (card.peerId != senderId || !card.verify()) return
        addContact(card) ?: return
        val members = (conversation.memberList() + senderId).distinct()
        val updated = conversation.copy(members = members.joinToString(","), updatedAt = System.currentTimeMillis())
        database.conversationDao().upsert(updated)
        // Membership changed: rotate the group sender key and hand the new distribution
        // message to every member through their pairwise Signal sessions.
        runCatching {
            val skdm = signal.rotateOwnSenderKey(UUID.fromString(gid))
            distributeSenderKey(updated, gid, skdm)
        }
        for (member in updated.memberList()) runCatching { sendGroupInfo(updated, member) }
    }

    private suspend fun handleChatPayload(
        database: PayamDatabase,
        senderId: String,
        env: JSONObject,
        groupConversation: ConversationEntity?
    ) {
        val own = ownId() ?: return
        val messageId = env.optString("id").takeIf { it.isNotEmpty() } ?: return
        val kind = env.optString("kind", "text").let { if (it in setOf("text", "image", "file", "voice")) it else "text" }
        val now = System.currentTimeMillis()

        // In direct chats the conversation id is resolved locally from the sender; the
        // sender's own id for this chat would be the mirror image and must not be trusted.
        val conversation: ConversationEntity = if (groupConversation != null) {
            if (groupConversation.type == "channel" && senderId !in groupConversation.adminList()) return
            groupConversation
        } else {
            val contact = database.contactDao().get(senderId) ?: return
            ensureDirectConversation(contact)
        }
        if (database.messageDao().get(messageId) != null) return

        var attachmentId: String? = null
        var attachmentSize = env.optLong("attSize", 0)
        val attachmentData = env.optString("attData", "")
        if (attachmentData.isNotEmpty()) {
            val bytes = runCatching { CryptoBox.b64Decode(attachmentData) }.getOrNull()
            if (bytes != null && bytes.isNotEmpty() && bytes.size <= MAX_ATTACHMENT_BYTES) {
                attachmentId = storeAttachment(bytes)
                attachmentSize = bytes.size.toLong()
            }
        }

        val message = MessageEntity(
            id = messageId,
            conversationId = conversation.id,
            senderId = senderId,
            senderName = database.contactDao().get(senderId)?.name ?: senderId.take(8),
            outgoing = false,
            type = kind,
            body = env.optString("body", "").take(MAX_TEXT_LENGTH),
            attachmentId = attachmentId,
            attachmentMime = env.optString("attMime", "").takeIf { it.isNotEmpty() },
            attachmentSize = attachmentSize,
            durationMs = env.optLong("dur", 0L).coerceAtLeast(0L),
            timestamp = now,
            status = "delivered",
            selfDestructSeconds = env.optInt("sd", 0).coerceIn(0, MAX_SELF_DESTRUCT_SECONDS)
        )
        if (database.messageDao().insert(message) == -1L) return
        updateConversationSummary(database, conversation, summaryFor(kind, message.body), now, incrementUnread = true)

        // Delivery receipt for direct messages. Group receipts would multiply traffic.
        if (groupConversation == null && senderId != own) {
            runCatching {
                sendControl(senderId, JSONObject().put("t", "ack").put("ids", JSONArray().put(messageId)).put("kind", "delivered"))
            }
        }
    }

    // ---- Conversation helpers ----

    suspend fun markRead(conversationId: String) {
        val database = databaseFlow.value ?: return
        database.conversationDao().clearUnread(conversationId)
        // Self-destruct timers start when the chat is opened, not when the message arrives.
        database.messageDao().armSelfDestruct(conversationId, System.currentTimeMillis())
        cleanupExpired()
    }

    suspend fun cleanupExpired() {
        val database = databaseFlow.value ?: return
        runCatching { database.messageDao().deleteExpired(System.currentTimeMillis()) }
    }

    private suspend fun updateConversationSummary(
        database: PayamDatabase,
        conversation: ConversationEntity,
        summary: String,
        timestamp: Long,
        incrementUnread: Boolean = false
    ) {
        val current = database.conversationDao().get(conversation.id) ?: conversation
        database.conversationDao().upsert(
            current.copy(
                lastMessage = summary,
                lastMessageAt = timestamp,
                updatedAt = timestamp,
                unreadCount = if (incrementUnread) current.unreadCount + 1 else current.unreadCount
            )
        )
    }

    private fun summaryFor(kind: String, body: String): String = when (kind) {
        "image" -> "عکس"
        "file" -> if (body.isBlank()) "فایل" else "فایل: $body"
        "voice" -> "پیام صوتی"
        else -> body.lineSequence().firstOrNull().orEmpty().take(80)
    }

    // ---- Outbox ----

    suspend fun queueOutbox(peerId: String, payload: ByteArray) {
        val database = databaseFlow.value ?: return
        database.outboxDao().insert(
            OutboxEntity(peerId = peerId, payload = String(payload, Charsets.UTF_8), createdAt = System.currentTimeMillis())
        )
        onOutboxQueued()
    }

    /** Retries queued envelopes and returns how many were handed to a transport. */
    suspend fun flushOutbox(): Int {
        val database = databaseFlow.value ?: return 0
        val now = System.currentTimeMillis()
        runCatching { database.outboxDao().deleteOlderThan(now - OUTBOX_MAX_AGE_MS) }
        var delivered = 0
        for (item in database.outboxDao().nextBatch()) {
            val contact = database.contactDao().get(item.peerId)
            if (contact == null) {
                database.outboxDao().delete(item.id)
                continue
            }
            val route = try {
                router.trySend(targetFor(contact), item.payload.toByteArray(Charsets.UTF_8))
            } catch (_: Exception) {
                null
            }
            if (route != null) {
                database.outboxDao().delete(item.id)
                delivered++
            } else {
                val attempts = item.attempts + 1
                if (attempts >= MAX_OUTBOX_ATTEMPTS) database.outboxDao().delete(item.id)
                else database.outboxDao().markAttempt(item.id, now)
            }
        }
        return delivered
    }

    // ---- Encrypted attachments ----

    private val filesKey: ByteArray
        get() = cachedFilesKey ?: synchronized(this) {
            cachedFilesKey ?: (secure.getSealed(FILES_KEY) ?: CryptoBox.randomBytes(32).also {
                secure.putSealed(FILES_KEY, it)
            }).also { cachedFilesKey = it }
        }

    fun attachmentsDir(): File = File(appContext.filesDir, "attachments").apply { mkdirs() }

    /** Encrypts and stores media. Returns the random id used in messages. */
    suspend fun storeAttachment(bytes: ByteArray): String = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString()
        val key = CryptoBox.hkdf(filesKey, CryptoBox.sha256(id.toByteArray(Charsets.UTF_8)), "payam/att/1".toByteArray(Charsets.UTF_8), 32)
        val blob = CryptoBox.aesGcmEncrypt(key, bytes)
        File(attachmentsDir(), "$id.enc").writeBytes(blob)
        CryptoBox.wipe(key)
        id
    }

    /** Reads and decrypts media for display or saving. Returns null if missing or tampered. */
    suspend fun readAttachment(id: String): ByteArray? = withContext(Dispatchers.IO) {
        val file = File(attachmentsDir(), "$id.enc")
        if (!file.exists()) return@withContext null
        runCatching {
            val key = CryptoBox.hkdf(filesKey, CryptoBox.sha256(id.toByteArray(Charsets.UTF_8)), "payam/att/1".toByteArray(Charsets.UTF_8), 32)
            CryptoBox.aesGcmDecrypt(key, file.readBytes())
        }.getOrNull()
    }

    /** Reads a content:// Uri into memory with a hard size cap. Returns null if too large. */
    suspend fun readUriBytes(uri: Uri, maxBytes: Int = MAX_ATTACHMENT_BYTES): ByteArray? = withContext(Dispatchers.IO) {
        try {
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) return@use null
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
        } catch (_: Exception) {
            null
        }
    }

    fun deleteAllAttachments() {
        runCatching { File(appContext.filesDir, "attachments").deleteRecursively() }
    }

    fun clearCaches() {
        synchronized(this) { cachedFilesKey = null }
    }

    private fun ownId(): String? = identityProvider()?.peerId

    companion object {
        const val MAX_ATTACHMENT_BYTES = 40 * 1024
        const val MAX_TEXT_LENGTH = 16_000
        const val MAX_SELF_DESTRUCT_SECONDS = 30 * 24 * 60 * 60
        const val FILES_KEY = "files_key"
        private const val MAX_OUTBOX_ATTEMPTS = 40
        private const val OUTBOX_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    }
}

private fun JSONArray?.toStringList(): List<String> {
    if (this == null) return emptyList()
    val out = ArrayList<String>(length())
    for (i in 0 until length()) {
        val value = optString(i, "")
        if (value.isNotEmpty()) out.add(value)
    }
    return out
}
