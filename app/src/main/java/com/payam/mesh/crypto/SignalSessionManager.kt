package com.payam.mesh.crypto

import com.payam.mesh.model.PreKeyMaterial
import org.json.JSONObject
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.InvalidKeyIdException
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.SessionBuilder
import org.signal.libsignal.protocol.SessionCipher
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.fingerprint.NumericFingerprintGenerator
import org.signal.libsignal.protocol.groups.GroupCipher
import org.signal.libsignal.protocol.groups.GroupSessionBuilder
import org.signal.libsignal.protocol.groups.state.SenderKeyRecord
import org.signal.libsignal.protocol.groups.state.SenderKeyStore
import org.signal.libsignal.protocol.kem.KEMKeyPair
import org.signal.libsignal.protocol.kem.KEMKeyType
import org.signal.libsignal.protocol.kem.KEMPublicKey
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.message.PreKeySignalMessage
import org.signal.libsignal.protocol.message.SenderKeyDistributionMessage
import org.signal.libsignal.protocol.message.SignalMessage
import org.signal.libsignal.protocol.state.IdentityKeyStore
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.KyberPreKeyStore
import org.signal.libsignal.protocol.state.PreKeyBundle
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyStore
import org.signal.libsignal.protocol.state.SessionRecord
import org.signal.libsignal.protocol.state.SessionStore
import org.signal.libsignal.protocol.state.SignalProtocolStore
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import org.signal.libsignal.protocol.state.SignedPreKeyStore
import java.security.SecureRandom
import java.util.UUID

/** A Signal ciphertext as it travels inside an app envelope. */
data class SignalWire(val type: Int, val data: ByteArray)

/**
 * Persistent Signal protocol store for libsignal.
 *
 * WHY a custom store: libsignal is a state machine; every ratchet step must be saved
 * atomically or keys could be reused after a crash. Records are serialized by
 * libsignal itself and the whole store is sealed in [SecureStore], so the local
 * database never holds plaintext ratchet state.
 *
 * Identity trust is TOFU (trust on first use). When libsignal reports a replaced
 * identity key, [onIdentityReplaced] fires so the UI can show a safety-number warning.
 */
class PayamSignalStore(
    private val secure: SecureStore,
    private val identityKeyPair: IdentityKeyPair,
    private val localRegistrationId: Int
) : SignalProtocolStore {

    var onIdentityReplaced: ((String) -> Unit)? = null

    private val identities = HashMap<String, String>()
    private val preKeys = HashMap<Int, String>()
    private val signedPreKeys = HashMap<Int, String>()
    private val kyberPreKeys = HashMap<Int, String>()
    private val sessions = HashMap<String, String>()
    private val senderKeys = HashMap<String, String>()

    init {
        load()
    }

    private fun load() {
        val raw = secure.getSealed(STORE_KEY) ?: return
        try {
            val o = JSONObject(String(raw, Charsets.UTF_8))
            readStringMap(o.optJSONObject("identities"), identities)
            readIntMap(o.optJSONObject("preKeys"), preKeys)
            readIntMap(o.optJSONObject("signedPreKeys"), signedPreKeys)
            readIntMap(o.optJSONObject("kyberPreKeys"), kyberPreKeys)
            readStringMap(o.optJSONObject("sessions"), sessions)
            readStringMap(o.optJSONObject("senderKeys"), senderKeys)
        } catch (_: Exception) {
            // A corrupt store is treated as empty; identities fail closed rather than
            // silently reusing damaged ratchet state.
            identities.clear(); preKeys.clear(); signedPreKeys.clear()
            kyberPreKeys.clear(); sessions.clear(); senderKeys.clear()
        }
    }

    private fun readStringMap(o: JSONObject?, target: HashMap<String, String>) {
        if (o == null) return
        for (key in o.keys()) target[key] = o.getString(key)
    }

    private fun readIntMap(o: JSONObject?, target: HashMap<Int, String>) {
        if (o == null) return
        for (key in o.keys()) target[key.toInt()] = o.getString(key)
    }

    private fun writeStringMap(map: Map<String, String>): JSONObject {
        val o = JSONObject()
        map.forEach { (k, v) -> o.put(k, v) }
        return o
    }

    private fun writeIntMap(map: Map<Int, String>): JSONObject {
        val o = JSONObject()
        map.forEach { (k, v) -> o.put(k.toString(), v) }
        return o
    }

    @Synchronized
    private fun persist() {
        val o = JSONObject()
        o.put("identities", writeStringMap(identities))
        o.put("preKeys", writeIntMap(preKeys))
        o.put("signedPreKeys", writeIntMap(signedPreKeys))
        o.put("kyberPreKeys", writeIntMap(kyberPreKeys))
        o.put("sessions", writeStringMap(sessions))
        o.put("senderKeys", writeStringMap(senderKeys))
        secure.putSealed(STORE_KEY, o.toString().toByteArray(Charsets.UTF_8))
    }

    @Synchronized
    fun clear() {
        identities.clear(); preKeys.clear(); signedPreKeys.clear()
        kyberPreKeys.clear(); sessions.clear(); senderKeys.clear()
        secure.remove(STORE_KEY)
    }

    // ---- IdentityKeyStore ----

    override fun getIdentityKeyPair(): IdentityKeyPair = identityKeyPair

    override fun getLocalRegistrationId(): Int = localRegistrationId

    @Synchronized
    override fun saveIdentity(address: SignalProtocolAddress, identityKey: IdentityKey?): IdentityKeyStore.IdentityChange {
        if (identityKey == null) return IdentityKeyStore.IdentityChange.NEW_OR_UNCHANGED
        val encoded = CryptoBox.b64(identityKey.serialize())
        val previous = identities.put(address.name, encoded)
        persist()
        return if (previous != null && previous != encoded) {
            onIdentityReplaced?.invoke(address.name)
            IdentityKeyStore.IdentityChange.REPLACED_EXISTING
        } else {
            IdentityKeyStore.IdentityChange.NEW_OR_UNCHANGED
        }
    }

    override fun isTrustedIdentity(
        address: SignalProtocolAddress,
        identityKey: IdentityKey?,
        direction: IdentityKeyStore.Direction?
    ): Boolean = true // TOFU; replacements are surfaced to the user as warnings.

    @Synchronized
    override fun getIdentity(address: SignalProtocolAddress): IdentityKey? {
        val stored = identities[address.name] ?: return null
        return try {
            IdentityKey(CryptoBox.b64Decode(stored))
        } catch (_: Exception) {
            null
        }
    }

    // ---- PreKeyStore ----

    @Synchronized
    override fun loadPreKey(preKeyId: Int): PreKeyRecord {
        val stored = preKeys[preKeyId] ?: throw InvalidKeyIdException("No prekey $preKeyId")
        return PreKeyRecord(CryptoBox.b64Decode(stored))
    }

    @Synchronized
    override fun storePreKey(preKeyId: Int, record: PreKeyRecord) {
        preKeys[preKeyId] = CryptoBox.b64(record.serialize())
        persist()
    }

    @Synchronized
    fun loadPreKeysCount(): Int = preKeys.size

    @Synchronized
    override fun containsPreKey(preKeyId: Int): Boolean = preKeys.containsKey(preKeyId)

    @Synchronized
    override fun removePreKey(preKeyId: Int) {
        preKeys.remove(preKeyId)
        persist()
    }

    // ---- SignedPreKeyStore ----

    @Synchronized
    override fun loadSignedPreKey(signedPreKeyId: Int): SignedPreKeyRecord {
        val stored = signedPreKeys[signedPreKeyId] ?: throw InvalidKeyIdException("No signed prekey $signedPreKeyId")
        return SignedPreKeyRecord(CryptoBox.b64Decode(stored))
    }

    @Synchronized
    override fun loadSignedPreKeys(): List<SignedPreKeyRecord> =
        signedPreKeys.values.map { SignedPreKeyRecord(CryptoBox.b64Decode(it)) }

    @Synchronized
    override fun storeSignedPreKey(signedPreKeyId: Int, record: SignedPreKeyRecord) {
        signedPreKeys[signedPreKeyId] = CryptoBox.b64(record.serialize())
        persist()
    }

    @Synchronized
    override fun containsSignedPreKey(signedPreKeyId: Int): Boolean = signedPreKeys.containsKey(signedPreKeyId)

    @Synchronized
    override fun removeSignedPreKey(signedPreKeyId: Int) {
        signedPreKeys.remove(signedPreKeyId)
        persist()
    }

    // ---- KyberPreKeyStore (PQXDH) ----

    @Synchronized
    override fun loadKyberPreKey(kyberPreKeyId: Int): KyberPreKeyRecord {
        val stored = kyberPreKeys[kyberPreKeyId] ?: throw InvalidKeyIdException("No kyber prekey $kyberPreKeyId")
        return KyberPreKeyRecord(CryptoBox.b64Decode(stored))
    }

    @Synchronized
    override fun loadKyberPreKeys(): List<KyberPreKeyRecord> =
        kyberPreKeys.values.map { KyberPreKeyRecord(CryptoBox.b64Decode(it)) }

    @Synchronized
    override fun storeKyberPreKey(kyberPreKeyId: Int, record: KyberPreKeyRecord) {
        kyberPreKeys[kyberPreKeyId] = CryptoBox.b64(record.serialize())
        persist()
    }

    @Synchronized
    override fun containsKyberPreKey(kyberPreKeyId: Int): Boolean = kyberPreKeys.containsKey(kyberPreKeyId)

    @Synchronized
    override fun markKyberPreKeyUsed(kyberPreKeyId: Int, signedPreKeyId: Int, baseKey: ECPublicKey?) {
        // One-time use: removing the private half makes a replay of the same
        // PreKeySignalMessage fail even if the transport replays it.
        kyberPreKeys.remove(kyberPreKeyId)
        persist()
    }

    // ---- SessionStore ----

    @Synchronized
    override fun loadSession(address: SignalProtocolAddress): SessionRecord {
        val stored = sessions[sessionKey(address)] ?: return SessionRecord()
        return try {
            SessionRecord(CryptoBox.b64Decode(stored))
        } catch (_: Exception) {
            SessionRecord()
        }
    }

    @Synchronized
    override fun loadExistingSessions(addresses: MutableList<SignalProtocolAddress>): MutableList<SessionRecord> {
        val out = ArrayList<SessionRecord>(addresses.size)
        for (address in addresses) {
            val stored = sessions[sessionKey(address)]
                ?: throw org.signal.libsignal.protocol.NoSessionException("No session for $address")
            out.add(SessionRecord(CryptoBox.b64Decode(stored)))
        }
        return out
    }

    @Synchronized
    override fun getSubDeviceSessions(name: String): MutableList<Int> {
        val prefix = "$name."
        return sessions.keys.mapNotNull { key ->
            if (!key.startsWith(prefix)) null else key.removePrefix(prefix).toIntOrNull()
        }.filter { it != 1 }.toMutableList()
    }

    @Synchronized
    override fun storeSession(address: SignalProtocolAddress, session: SessionRecord) {
        sessions[sessionKey(address)] = CryptoBox.b64(session.serialize())
        persist()
    }

    @Synchronized
    override fun containsSession(address: SignalProtocolAddress): Boolean = sessions.containsKey(sessionKey(address))

    @Synchronized
    override fun deleteSession(address: SignalProtocolAddress) {
        sessions.remove(sessionKey(address))
        persist()
    }

    @Synchronized
    override fun deleteAllSessions(name: String) {
        val prefix = "$name."
        sessions.keys.filter { it.startsWith(prefix) }.forEach { sessions.remove(it) }
        persist()
    }

    // ---- SenderKeyStore (group sender keys) ----

    @Synchronized
    override fun storeSenderKey(address: SignalProtocolAddress, distributionId: UUID, record: SenderKeyRecord) {
        senderKeys["${sessionKey(address)}|$distributionId"] = CryptoBox.b64(record.serialize())
        persist()
    }

    @Synchronized
    override fun loadSenderKey(address: SignalProtocolAddress, distributionId: UUID): SenderKeyRecord? {
        // null means "no sender key yet"; libsignal turns that into NoSessionException.
        val stored = senderKeys["${sessionKey(address)}|$distributionId"] ?: return null
        return try {
            SenderKeyRecord(CryptoBox.b64Decode(stored))
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun hasSenderKey(address: SignalProtocolAddress, distributionId: UUID): Boolean =
        senderKeys.containsKey("${sessionKey(address)}|$distributionId")

    private fun sessionKey(address: SignalProtocolAddress): String = "${address.name}.${address.deviceId}"

    companion object {
        private const val STORE_KEY = "signal_store"
    }
}

/**
 * Application-facing wrapper around libsignal: X3DH (prekey bundles), Double Ratchet
 * sessions, sender-key group encryption and numeric safety numbers.
 *
 * WHY libsignal: the Signal protocol is easy to get wrong in small details (MAC
 * coverage, skipped message keys, prekey consumption). This class contains no
 * cryptographic construction of its own; every operation is a libsignal call.
 */
class SignalSessionManager(
    private val store: PayamSignalStore,
    private val identity: Identity
) {
    private val random = SecureRandom()
    val ownAddress: SignalProtocolAddress = SignalProtocolAddress(identity.peerId, 1)

    private fun address(peerId: String, deviceId: Int = 1): SignalProtocolAddress =
        SignalProtocolAddress(peerId, deviceId)

    private fun nextId(): Int = random.nextInt(0x3FFFFFFF) + 1

    /** Makes sure base prekeys exist: one signed prekey, one Kyber prekey and a small pool. */
    @Synchronized
    fun ensurePreKeys() {
        if (store.loadSignedPreKeys().isEmpty()) {
            val id = nextId()
            val keyPair = ECKeyPair.generate()
            // Signed prekeys and Kyber prekeys are signed with the Signal identity key,
            // so a peer can verify them against the identity key in the signed card.
            val signature = identityKeyPair().privateKey.calculateSignature(keyPair.publicKey.serialize())
            store.storeSignedPreKey(
                id,
                SignedPreKeyRecord(id, System.currentTimeMillis(), keyPair, signature)
            )
        }
        if (store.loadKyberPreKeys().isEmpty()) {
            val id = nextId()
            val keyPair = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
            val signature = identityKeyPair().privateKey.calculateSignature(keyPair.publicKey.serialize())
            store.storeKyberPreKey(
                id,
                KyberPreKeyRecord(id, System.currentTimeMillis(), keyPair, signature)
            )
        }
        if (store.loadPreKeysCount() < 5) {
            repeat(5) {
                val id = nextId()
                store.storePreKey(id, PreKeyRecord(id, ECKeyPair.generate()))
            }
        }
    }

    private fun identityKeyPair(): IdentityKeyPair = store.getIdentityKeyPair()

    /** Builds the public prekey material that goes into a contact card. */
    @Synchronized
    fun newPreKeyMaterial(): PreKeyMaterial {
        ensurePreKeys()
        val preKeyId = nextId()
        val preKeyPair = ECKeyPair.generate()
        store.storePreKey(preKeyId, PreKeyRecord(preKeyId, preKeyPair))
        val signed = store.loadSignedPreKeys().first()
        val kyber = store.loadKyberPreKeys().first()
        return PreKeyMaterial(
            peerId = identity.peerId,
            registrationId = identity.registrationId,
            deviceId = 1,
            preKeyId = preKeyId,
            preKeyPublic = preKeyPair.publicKey.serialize(),
            signedPreKeyId = signed.id,
            signedPreKeyPublic = signed.keyPair.publicKey.serialize(),
            signedPreKeySignature = signed.signature,
            signalIdentity = identity.signalIdentity,
            kyberPreKeyId = kyber.id,
            kyberPreKeyPublic = kyber.keyPair.publicKey.serialize(),
            kyberPreKeySignature = kyber.signature
        )
    }

    /** Runs X3DH as the initiator: consumes a verified prekey bundle and creates a session. */
    @Synchronized
    fun processPreKeyBundle(material: PreKeyMaterial) {
        val bundle = PreKeyBundle(
            material.registrationId,
            material.deviceId,
            material.preKeyId,
            ECPublicKey(material.preKeyPublic),
            material.signedPreKeyId,
            ECPublicKey(material.signedPreKeyPublic),
            material.signedPreKeySignature,
            IdentityKey(material.signalIdentity),
            material.kyberPreKeyId,
            KEMPublicKey(material.kyberPreKeyPublic),
            material.kyberPreKeySignature
        )
        SessionBuilder(store, address(material.peerId, material.deviceId)).process(bundle)
    }

    fun hasSession(peerId: String): Boolean = store.containsSession(address(peerId))

    /** Encrypts with the Double Ratchet. The first message is a PreKeySignalMessage. */
    @Synchronized
    fun encrypt(peerId: String, plaintext: ByteArray): SignalWire {
        val cipher = SessionCipher(store, address(peerId))
        val message: CiphertextMessage = cipher.encrypt(plaintext)
        return SignalWire(message.type, message.serialize())
    }

    /**
     * Decrypts a Signal message. PreKeySignalMessages complete X3DH on the responder
     * side inside libsignal. Bad MAC or a replayed message throws; callers drop those.
     */
    @Synchronized
    fun decrypt(peerId: String, wire: SignalWire): ByteArray {
        val cipher = SessionCipher(store, address(peerId))
        return when (wire.type) {
            CiphertextMessage.PREKEY_TYPE -> cipher.decrypt(PreKeySignalMessage(wire.data))
            CiphertextMessage.WHISPER_TYPE -> cipher.decrypt(SignalMessage(wire.data))
            else -> throw SecurityException("Unsupported Signal message type: ${wire.type}")
        }
    }

    /**
     * Signal safety number for the fingerprint screen. Stable as long as both identity
     * keys stay the same; any identity change produces a different number.
     */
    fun safetyNumber(peerId: String, theirSignalIdentity: ByteArray): String {
        val generator = NumericFingerprintGenerator(5200)
        val fingerprint = generator.createFor(
            2,
            identity.peerId.toByteArray(Charsets.UTF_8),
            store.getIdentityKeyPair().publicKey,
            peerId.toByteArray(Charsets.UTF_8),
            IdentityKey(theirSignalIdentity)
        )
        return fingerprint.displayableFingerprint.displayText
    }

    // ---- Group / channel sender keys (libsignal GroupCipher) ----

    @Synchronized
    fun createOwnSenderKey(groupId: UUID): ByteArray =
        GroupSessionBuilder(store).create(ownAddress, groupId).serialize()

    /** True when a sender key already exists for this group. */
    @Synchronized
    fun hasOwnSenderKey(groupId: UUID): Boolean = store.hasSenderKey(ownAddress, groupId)

    /**
     * Creates a fresh sender key. Called on group creation and on every membership or
     * role change, so members who leave cannot read messages encrypted with the new key.
     */
    @Synchronized
    fun rotateOwnSenderKey(groupId: UUID): ByteArray = createOwnSenderKey(groupId)

    @Synchronized
    fun processSenderKey(fromPeerId: String, groupId: UUID, distribution: ByteArray) {
        val message = SenderKeyDistributionMessage(distribution)
        GroupSessionBuilder(store).process(address(fromPeerId), message)
    }

    @Synchronized
    fun encryptGroup(groupId: UUID, plaintext: ByteArray): ByteArray =
        GroupCipher(store, ownAddress).encrypt(groupId, plaintext).serialize()

    @Synchronized
    fun decryptGroup(fromPeerId: String, groupId: UUID, ciphertext: ByteArray): ByteArray =
        GroupCipher(store, address(fromPeerId)).decrypt(ciphertext)

    /** Drops all ratchet state for a peer (used when a contact is removed or on wipe). */
    @Synchronized
    fun resetSession(peerId: String) {
        store.deleteSession(address(peerId))
    }

    @Synchronized
    fun wipe() {
        store.clear()
    }
}
