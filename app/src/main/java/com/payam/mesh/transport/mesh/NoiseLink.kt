package com.payam.mesh.transport.mesh

import com.payam.mesh.crypto.CryptoBox
import com.southernstorm.noise.protocol.CipherStatePair
import com.southernstorm.noise.protocol.HandshakeState
import com.southernstorm.noise.protocol.Noise

/**
 * Noise XX secure link used on every BLE and local-Wi-Fi hop.
 *
 * Protocol: Noise_XX_25519_ChaChaPoly_SHA256 (from the Noise Protocol Framework).
 * XX is chosen because neither side knows the other's static key before the first
 * packet: both static keys travel encrypted, every handshake message is authenticated,
 * and the finished handshake provides mutual authentication plus forward secrecy.
 *
 * All state-machine work is done by the noise-java library (Signal's published fork,
 * org.signal.forks:noise-java). This class only moves bytes in and out of that library.
 *
 * After the handshake, transport messages use ChaCha20-Poly1305 with a per-direction
 * nonce counter, so every packet on the link is authenticated and replay-resistant
 * inside one link lifetime. Links are short-lived; keys are ephemeral and never reused.
 */
class NoiseLink(
    role: Int,
    localStaticPublic: ByteArray,
    localStaticPrivate: ByteArray,
    prologue: ByteArray = PROLOGUE
) {
    private val handshake: HandshakeState =
        HandshakeState(PROTOCOL_NAME, role)

    private var pair: CipherStatePair? = null
    private var handshakeHashValue: ByteArray? = null

    init {
        require(localStaticPublic.size == 32 && localStaticPrivate.size == 32) { "X25519 keys must be 32 bytes" }
        handshake.setPrologue(prologue, 0, prologue.size)
        val local = handshake.localKeyPair
        local.setPublicKey(localStaticPublic, 0)
        local.setPrivateKey(localStaticPrivate, 0)
        handshake.start()
    }

    val isInitiator: Boolean get() = handshake.role == HandshakeState.INITIATOR

    val isComplete: Boolean get() = pair != null

    /** True while the library expects us to write the next handshake message. */
    val wantsWrite: Boolean get() = pair == null && handshake.action == HandshakeState.WRITE_MESSAGE

    /** True while the library expects a handshake message from the peer. */
    val wantsRead: Boolean get() = pair == null && handshake.action == HandshakeState.READ_MESSAGE

    /** Produces the next handshake message, optionally carrying an encrypted payload. */
    fun writeHandshakeMessage(payload: ByteArray = ByteArray(0)): ByteArray {
        check(pair == null) { "Handshake already complete" }
        check(handshake.action == HandshakeState.WRITE_MESSAGE) { "No handshake message to write now" }
        val out = ByteArray(Noise.MAX_PACKET_LEN)
        val length = handshake.writeMessage(out, 0, payload, 0, payload.size)
        finishIfComplete()
        return out.copyOf(length)
    }

    /** Consumes a peer handshake message and returns its encrypted payload. */
    fun readHandshakeMessage(message: ByteArray): ByteArray {
        check(pair == null) { "Handshake already complete" }
        check(handshake.action == HandshakeState.READ_MESSAGE) { "No handshake message expected now" }
        val payload = ByteArray(Noise.MAX_PACKET_LEN)
        val length = handshake.readMessage(message, 0, message.size, payload, 0)
        finishIfComplete()
        return payload.copyOf(length)
    }

    private fun finishIfComplete() {
        if (handshake.action == HandshakeState.SPLIT || handshake.action == HandshakeState.COMPLETE) {
            handshakeHashValue = handshake.handshakeHash
            pair = handshake.split()
        }
    }

    /** Remote static X25519 key, available after the handshake completes. */
    fun remoteStaticKey(): ByteArray? {
        if (pair == null) return null
        val remote = handshake.remotePublicKey ?: return null
        val out = ByteArray(32)
        remote.getPublicKey(out, 0)
        return out
    }

    /** Noise handshake hash; both sides see the same value. Used for a short SAS code. */
    fun handshakeHash(): ByteArray? = handshakeHashValue?.copyOf()

    /** Short 6-digit verification code derived from the handshake hash. */
    fun shortCode(): String {
        val hash = handshakeHashValue ?: return ""
        val value = ((hash[0].toInt() and 0xFF) shl 16) or
            ((hash[1].toInt() and 0xFF) shl 8) or
            (hash[2].toInt() and 0xFF)
        return (value % 1_000_000).toString().padStart(6, '0')
    }

    /** Encrypts one transport message. Each call consumes the next nonce. */
    fun encrypt(plaintext: ByteArray): ByteArray {
        val p = pair ?: error("Handshake not complete")
        val out = ByteArray(plaintext.size + 16)
        val length = p.sender.encryptWithAd(null, plaintext, 0, out, 0, plaintext.size)
        return out.copyOf(length)
    }

    /** Decrypts one transport message. A bad tag throws BadPaddingException. */
    fun decrypt(ciphertext: ByteArray): ByteArray {
        val p = pair ?: error("Handshake not complete")
        val out = ByteArray(maxOf(1, ciphertext.size))
        val length = p.receiver.decryptWithAd(null, ciphertext, 0, out, 0, ciphertext.size)
        return out.copyOf(length)
    }

    /** Zeroises handshake and cipher state. Called when a link closes or on panic wipe. */
    fun destroy() {
        runCatching { handshake.destroy() }
        runCatching { pair?.destroy() }
        pair = null
        handshakeHashValue?.let { CryptoBox.wipe(it) }
        handshakeHashValue = null
    }

    companion object {
        const val PROTOCOL_NAME = "Noise_XX_25519_ChaChaPoly_SHA256"
        val PROLOGUE = "payam/mesh/1".toByteArray(Charsets.UTF_8)
    }
}

/**
 * Two-byte big-endian length framing for byte streams (BLE GATT stream, TCP socket).
 * Needed because BLE writes split a Noise message into MTU-sized pieces and TCP is a
 * byte stream; frames restore message boundaries.
 */
class FrameReader(private val maxFrame: Int = 70000) {
    private val buffer = ArrayList<Byte>(256)

    /** Appends bytes and returns every complete frame found so far. */
    @Synchronized
    fun feed(data: ByteArray): List<ByteArray> {
        for (b in data) buffer.add(b)
        val frames = ArrayList<ByteArray>()
        while (buffer.size >= 2) {
            val length = ((buffer[0].toInt() and 0xFF) shl 8) or (buffer[1].toInt() and 0xFF)
            if (length <= 0 || length > maxFrame) {
                // Framing is broken; drop everything rather than allocate on garbage.
                buffer.clear()
                break
            }
            if (buffer.size < 2 + length) break
            val frame = ByteArray(length) { i -> buffer[2 + i] }
            repeat(2 + length) { buffer.removeAt(0) }
            frames.add(frame)
        }
        return frames
    }

    @Synchronized
    fun clear() = buffer.clear()

    companion object {
        fun frame(payload: ByteArray): ByteArray {
            require(payload.size <= 0xFFFF) { "Frame too large for 16-bit length" }
            val out = ByteArray(2 + payload.size)
            out[0] = ((payload.size shr 8) and 0xFF).toByte()
            out[1] = (payload.size and 0xFF).toByte()
            System.arraycopy(payload, 0, out, 2, payload.size)
            return out
        }
    }
}
