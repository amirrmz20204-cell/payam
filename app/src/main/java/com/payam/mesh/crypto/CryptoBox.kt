package com.payam.mesh.crypto

import android.util.Base64
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.Argon2Parameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.crypto.InvalidCipherTextException

/**
 * Thin bindings to published cryptographic primitives.
 *
 * WHY: this project never implements curve arithmetic, ciphers, hashes or password
 * hashing itself. Every function here forwards to BouncyCastle or the platform JCA
 * provider. Protocol state machines (Signal, Noise, NIP-44, NIP-17) live in their
 * own layers and use only these primitives.
 */
object CryptoBox {

    private val random = SecureRandom()

    const val KEY_SIZE = 32
    const val NONCE_SIZE = 12
    const val SALT_SIZE = 16
    const val TAG_BITS = 128

    // Argon2id parameters follow the OWASP minimum for interactive logins:
    // 19 MiB of memory, 2 iterations, parallelism 1. Higher memory would slow
    // down low-end phones during unlock and wipe the benefit of a device-bound key.
    private const val ARGON2_MEMORY_KB = 19 * 1024
    private const val ARGON2_ITERATIONS = 2
    private const val ARGON2_PARALLELISM = 1

    fun randomBytes(size: Int): ByteArray = ByteArray(size).also { random.nextBytes(it) }

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun sha256(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        parts.forEach { md.update(it) }
        return md.digest()
    }

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /** RFC 5869 HKDF with SHA-256. */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int = KEY_SIZE): ByteArray {
        val generator = HKDFBytesGenerator(SHA256Digest())
        generator.init(HKDFParameters(ikm, salt, info))
        val out = ByteArray(length)
        generator.generateBytes(out, 0, length)
        return out
    }

    /** RFC 5869 HKDF-Expand with an already-extracted PRK (used by NIP-44 v2). */
    fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        val out = ByteArray(length)
        var previous = ByteArray(0)
        var position = 0
        var counter = 1
        while (position < length) {
            val mac = javax.crypto.Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(previous)
            mac.update(info)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            val take = minOf(previous.size, length - position)
            System.arraycopy(previous, 0, out, position, take)
            position += take
            counter++
        }
        return out
    }

    /**
     * Raw ChaCha20 stream cipher (RFC 8439, 96-bit nonce, counter starts at 0) for
     * NIP-44 v2. NIP-44 pairs this cipher with a separate HMAC-SHA256 instead of an
     * AEAD, so the raw engine is required. Implemented by BouncyCastle's ChaCha7539Engine.
     */
    fun chacha20(key: ByteArray, nonce: ByteArray, data: ByteArray): ByteArray {
        require(key.size == 32) { "ChaCha20 key must be 32 bytes" }
        require(nonce.size == 12) { "ChaCha20 nonce must be 12 bytes" }
        val engine = org.bouncycastle.crypto.engines.ChaCha7539Engine()
        engine.init(false, org.bouncycastle.crypto.params.ParametersWithIV(KeyParameter(key), nonce))
        val out = ByteArray(data.size)
        engine.processBytes(data, 0, data.size, out, 0)
        return out
    }

    /** Argon2id password hashing (BouncyCastle). Used for the identity vault and channel passwords. */
    fun argon2id(secret: ByteArray, salt: ByteArray, length: Int = KEY_SIZE): ByteArray {
        require(salt.size >= 8) { "Argon2 salt must be at least 8 bytes" }
        val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withIterations(ARGON2_ITERATIONS)
            .withMemoryAsKB(ARGON2_MEMORY_KB)
            .withParallelism(ARGON2_PARALLELISM)
            .withSalt(salt)
            .build()
        val generator = Argon2BytesGenerator()
        generator.init(params)
        val out = ByteArray(length)
        // BouncyCastle 1.80 signature: password, output buffer, offset, length (salt is in params).
        generator.generateBytes(secret, out, 0, length)
        return out
    }

    /** AES-256-GCM. Output is nonce || ciphertext || tag. */
    fun aesGcmEncrypt(key: ByteArray, plaintext: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
        val nonce = randomBytes(NONCE_SIZE)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return nonce + cipher.doFinal(plaintext)
    }

    fun aesGcmDecrypt(key: ByteArray, blob: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
        require(blob.size > NONCE_SIZE + TAG_BITS / 8) { "Ciphertext too short" }
        val nonce = blob.copyOfRange(0, NONCE_SIZE)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(blob, NONCE_SIZE, blob.size - NONCE_SIZE)
    }

    /** ChaCha20-Poly1305 (RFC 8439) via BouncyCastle, for NIP-44 v2. */
    fun chacha20Poly1305Encrypt(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray = ByteArray(0)
    ): ByteArray {
        val cipher = ChaCha20Poly1305()
        cipher.init(true, AEADParameters(KeyParameter(key), TAG_BITS, nonce, aad))
        val out = ByteArray(cipher.getOutputSize(plaintext.size))
        val len = cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
        cipher.doFinal(out, len)
        return out
    }

    fun chacha20Poly1305Decrypt(
        key: ByteArray,
        nonce: ByteArray,
        ciphertext: ByteArray,
        aad: ByteArray = ByteArray(0)
    ): ByteArray {
        val cipher = ChaCha20Poly1305()
        cipher.init(false, AEADParameters(KeyParameter(key), TAG_BITS, nonce, aad))
        val out = ByteArray(cipher.getOutputSize(ciphertext.size))
        val len = cipher.processBytes(ciphertext, 0, ciphertext.size, out, 0)
        return try {
            val finalLen = cipher.doFinal(out, len)
            out.copyOf(finalLen)
        } catch (e: InvalidCipherTextException) {
            throw SecurityException("AEAD authentication failed", e)
        }
    }

    // ---- Ed25519: identity signing keys (contact cards, group directory) ----

    fun ed25519Generate(): Pair<ByteArray, ByteArray> {
        val priv = Ed25519PrivateKeyParameters(random)
        return Pair(priv.generatePublicKey().encoded, priv.encoded)
    }

    fun ed25519Sign(privateKey: ByteArray, message: ByteArray): ByteArray {
        val signer = Ed25519Signer()
        signer.init(true, Ed25519PrivateKeyParameters(privateKey, 0))
        signer.update(message, 0, message.size)
        return signer.generateSignature()
    }

    fun ed25519Verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        return try {
            val verifier = Ed25519Signer()
            verifier.init(false, Ed25519PublicKeyParameters(publicKey, 0))
            verifier.update(message, 0, message.size)
            verifier.verifySignature(signature)
        } catch (e: Exception) {
            false
        }
    }

    // ---- X25519: identity key agreement (Noise static keys, card encryption) ----

    fun x25519Generate(): Pair<ByteArray, ByteArray> {
        val priv = X25519PrivateKeyParameters(random)
        return Pair(priv.generatePublicKey().encoded, priv.encoded)
    }

    fun x25519PublicFromPrivate(privateKey: ByteArray): ByteArray =
        X25519PrivateKeyParameters(privateKey, 0).generatePublicKey().encoded

    fun x25519Agree(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray {
        val agreement = org.bouncycastle.crypto.agreement.X25519Agreement()
        agreement.init(X25519PrivateKeyParameters(privateKey, 0))
        val out = ByteArray(agreement.agreementSize)
        agreement.calculateAgreement(X25519PublicKeyParameters(peerPublicKey, 0), out, 0)
        return out
    }

    // ---- Encoding helpers ----

    fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    fun b64Url(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    fun b64Decode(text: String): ByteArray = Base64.decode(text, Base64.NO_WRAP)

    fun b64UrlDecode(text: String): ByteArray =
        Base64.decode(text, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    fun unhex(text: String): ByteArray {
        require(text.length % 2 == 0) { "Hex length must be even" }
        return ByteArray(text.length / 2) { i -> text.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    /** Constant-time comparison for MACs and fingerprints. */
    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }

    /** Best-effort zeroisation of secret buffers before they are released. */
    fun wipe(vararg arrays: ByteArray?) {
        arrays.forEach { it?.fill(0) }
    }
}
