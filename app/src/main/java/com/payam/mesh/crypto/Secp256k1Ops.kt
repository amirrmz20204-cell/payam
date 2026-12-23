package com.payam.mesh.crypto

import fr.acinq.secp256k1.NativeSecp256k1
import org.bouncycastle.asn1.x9.X9ECParameters
import org.bouncycastle.asn1.sec.SECNamedCurves
import org.bouncycastle.crypto.ec.CustomNamedCurves
import org.bouncycastle.math.ec.ECPoint
import java.math.BigInteger

/**
 * secp256k1 operations for Nostr, bound to libsecp256k1 through the ACINQ JNI binding.
 *
 * WHY: Nostr event ids and BIP-340 signatures are defined over secp256k1. Using the
 * same C library that Bitcoin and Nostr implementations use avoids subtle divergence
 * in signing or key parsing.
 */
object Secp256k1Ops {

    /** x-only public key (32 bytes) for a 32-byte secret. */
    fun publicKey(secret: ByteArray): ByteArray = NativeSecp256k1.pubkeyCreate(secret)

    /** BIP-340 Schnorr signature over a 32-byte message. */
    fun schnorrSign(message: ByteArray, secret: ByteArray, auxRandom: ByteArray? = null): ByteArray =
        NativeSecp256k1.signSchnorr(message, secret, auxRandom)

    fun schnorrVerify(signature: ByteArray, message: ByteArray, xOnlyPublicKey: ByteArray): Boolean =
        NativeSecp256k1.verifySchnorr(signature, message, xOnlyPublicKey)

    private val curveParams: X9ECParameters by lazy {
        CustomNamedCurves.getByName("secp256k1") ?: SECNamedCurves.getByName("secp256k1")
    }

    /**
     * NIP-44 conversation ECDH: multiply the peer's BIP-340 x-only point (lifted with
     * even y, prefix 0x02) by our secret scalar and return the 32-byte x coordinate of
     * the shared point. NIP-44 deliberately uses the unhashed x coordinate.
     *
     * WHY BouncyCastle here: this binding exposes only libsecp256k1's hashed ECDH, and
     * NIP-44 test vectors reject hashed output. This is a standard curve operation from
     * a published library, not a hand-written construction.
     */
    fun ecdh(secret: ByteArray, peerXOnly: ByteArray): ByteArray {
        require(peerXOnly.size == 32) { "Expected an x-only public key" }
        require(secret.size == 32) { "Expected a 32-byte secret" }
        val compressed = ByteArray(33)
        compressed[0] = 0x02
        System.arraycopy(peerXOnly, 0, compressed, 1, 32)
        val peerPoint: ECPoint = curveParams.curve.decodePoint(compressed)
        val shared = peerPoint.multiply(BigInteger(1, secret)).normalize()
        return shared.affineXCoord.getEncoded()
    }
}
