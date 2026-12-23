package com.payam.mesh.transport.nostr

import android.util.Base64
import com.payam.mesh.crypto.CryptoBox
import com.payam.mesh.crypto.Secp256k1Ops
import java.nio.ByteBuffer

/**
 * NIP-44 version 2 encrypted payloads ("v2" is the audited, current version).
 *
 * The algorithm is the NIP-44 specification, not an invention of this project:
 *   conversation key = HKDF-Extract(salt = "nip44-v2", IKM = x(secp256k1_ecdh(sk, pk)))
 *   message keys     = HKDF-Expand(PRK = conversation key, info = nonce, L = 76)
 *   ciphertext       = ChaCha20(chacha_key, chacha_nonce, padded_plaintext)
 *   mac              = HMAC-SHA256(hmac_key, nonce || ciphertext)
 *   payload          = base64(0x02 || nonce || ciphertext || mac)
 *
 * WHY NIP-44: Nostr relays are public and untrusted. NIP-44 gives authenticated
 * encryption with a fresh 32-byte nonce per message, hides message length through
 * padding, and uses the standard secp256k1 keys Nostr relays already understand.
 */
object Nip44 {

    private const val VERSION: Byte = 2
    private val SALT = "nip44-v2".toByteArray(Charsets.UTF_8)
    private const val MIN_PADDED = 32
    private const val EXTENDED_PREFIX_THRESHOLD = 65536

    /** Long-term key between two parties. Either side computes the same value. */
    fun conversationKey(secret: ByteArray, peerPubkeyHex: String): ByteArray {
        val peer = CryptoBox.unhex(peerPubkeyHex)
        require(peer.size == 32) { "Nostr public key must be 32-byte x-only hex" }
        val sharedX = Secp256k1Ops.ecdh(secret, peer)
        // HKDF-Extract(salt, IKM) = HMAC-SHA256(key = salt, data = IKM)
        return CryptoBox.hmacSha256(SALT, sharedX)
    }

    fun calcPaddedLen(unpaddedLen: Int): Int {
        require(unpaddedLen > 0)
        if (unpaddedLen <= MIN_PADDED) return MIN_PADDED
        // next_power = 1 << (floor(log2(len - 1)) + 1)
        val nextPower = 1 shl (32 - Integer.numberOfLeadingZeros(unpaddedLen - 1))
        val chunk = if (nextPower <= 256) 32 else nextPower / 8
        return chunk * ((unpaddedLen - 1) / chunk + 1)
    }

    private fun pad(plaintext: ByteArray): ByteArray {
        val len = plaintext.size
        require(len >= 1 && len <= 0xFFFF) { "Plaintext size out of supported range" }
        val prefix: ByteArray
        if (len >= EXTENDED_PREFIX_THRESHOLD) {
            prefix = ByteBuffer.allocate(6).putShort(0).putInt(len).array()
        } else {
            prefix = byteArrayOf(((len shr 8) and 0xFF).toByte(), (len and 0xFF).toByte())
        }
        val paddedLen = calcPaddedLen(len)
        val out = ByteArray(prefix.size + paddedLen)
        System.arraycopy(prefix, 0, out, 0, prefix.size)
        System.arraycopy(plaintext, 0, out, prefix.size, len)
        return out
    }

    private fun unpad(padded: ByteArray): ByteArray {
        require(padded.size >= 2) { "Padded plaintext too short" }
        val firstTwo = ((padded[0].toInt() and 0xFF) shl 8) or (padded[1].toInt() and 0xFF)
        val unpaddedLen: Int
        val prefixLen: Int
        if (firstTwo == 0) {
            require(padded.size >= 6) { "Extended prefix truncated" }
            unpaddedLen = ByteBuffer.wrap(padded, 2, 4).int
            require(unpaddedLen >= EXTENDED_PREFIX_THRESHOLD) { "Invalid extended prefix" }
            prefixLen = 6
        } else {
            unpaddedLen = firstTwo
            prefixLen = 2
        }
        require(unpaddedLen > 0) { "Empty plaintext" }
        require(padded.size == prefixLen + calcPaddedLen(unpaddedLen)) { "Invalid padding length" }
        return padded.copyOfRange(prefixLen, prefixLen + unpaddedLen)
    }

    private fun messageKeys(conversationKey: ByteArray, nonce: ByteArray): ByteArray {
        require(conversationKey.size == 32) { "Conversation key must be 32 bytes" }
        require(nonce.size == 32) { "Nonce must be 32 bytes" }
        // HKDF-Expand only: the conversation key is already the PRK.
        return CryptoBox.hkdfExpand(conversationKey, nonce, 76)
    }

    /** Encrypts [plaintext] and returns standard base64 (with padding), as NIP-44 requires. */
    fun encrypt(
        plaintext: ByteArray,
        conversationKey: ByteArray,
        nonce: ByteArray = CryptoBox.randomBytes(32)
    ): String {
        val keys = messageKeys(conversationKey, nonce)
        val chachaKey = keys.copyOfRange(0, 32)
        val chachaNonce = keys.copyOfRange(32, 44)
        val hmacKey = keys.copyOfRange(44, 76)
        val padded = pad(plaintext)
        val ciphertext = CryptoBox.chacha20(chachaKey, chachaNonce, padded)
        val mac = CryptoBox.hmacSha256(hmacKey, nonce + ciphertext)
        val payload = ByteArray(1 + 32 + ciphertext.size + 32)
        payload[0] = VERSION
        System.arraycopy(nonce, 0, payload, 1, 32)
        System.arraycopy(ciphertext, 0, payload, 33, ciphertext.size)
        System.arraycopy(mac, 0, payload, 33 + ciphertext.size, 32)
        CryptoBox.wipe(chachaKey, chachaNonce, hmacKey)
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    /** Decrypts a NIP-44 v2 payload. Throws [SecurityException] on a bad MAC or bad padding. */
    fun decrypt(payload: String, conversationKey: ByteArray): ByteArray {
        require(payload.isNotEmpty() && payload[0] != '#') { "Unknown NIP-44 version" }
        require(payload.length >= 132) { "NIP-44 payload too short" }
        val data = Base64.decode(payload, Base64.DEFAULT)
        require(data.size >= 99) { "NIP-44 payload too short" }
        require(data[0] == VERSION) { "Unknown NIP-44 version ${data[0]}" }
        val nonce = data.copyOfRange(1, 33)
        val ciphertext = data.copyOfRange(33, data.size - 32)
        val mac = data.copyOfRange(data.size - 32, data.size)
        val keys = messageKeys(conversationKey, nonce)
        val chachaKey = keys.copyOfRange(0, 32)
        val chachaNonce = keys.copyOfRange(32, 44)
        val hmacKey = keys.copyOfRange(44, 76)
        val calculated = CryptoBox.hmacSha256(hmacKey, nonce + ciphertext)
        if (!CryptoBox.constantTimeEquals(calculated, mac)) {
            CryptoBox.wipe(chachaKey, chachaNonce, hmacKey)
            throw SecurityException("NIP-44 MAC mismatch")
        }
        try {
            val padded = CryptoBox.chacha20(chachaKey, chachaNonce, ciphertext)
            return unpad(padded)
        } finally {
            CryptoBox.wipe(chachaKey, chachaNonce, hmacKey)
        }
    }
}
