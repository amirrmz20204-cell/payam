package com.payam.mesh.crypto

import org.json.JSONObject
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.util.KeyHelper
import java.security.SecureRandom

/**
 * A local identity. No phone number, e-mail or account server is involved.
 *
 * WHY two key types: the Ed25519 key signs contact cards and directory records so a
 * relay or intermediary cannot tamper with them; the X25519 key is the static key for
 * Noise XX links on the mesh; the libsignal identity key is used only by the Signal
 * protocol sessions. Keeping them separate limits what one compromised operation leaks.
 *
 * The human-visible name is "name·4821". The four digits come from the identity key,
 * so two people with the same first name still see different labels.
 */
data class Identity(
    val peerId: String,
    val name: String,
    val tag: String,
    val ed25519Public: ByteArray,
    val ed25519Private: ByteArray,
    val x25519Public: ByteArray,
    val x25519Private: ByteArray,
    val signalIdentity: ByteArray,
    val registrationId: Int,
    val nostrSecret: ByteArray
) {
    val displayName: String get() = "$name·$tag"

    /** x-only secp256k1 public key (hex) used as the Nostr address. */
    val nostrPublicHex: String by lazy { CryptoBox.hex(Secp256k1Ops.publicKey(nostrSecret)) }

    fun toJson(): String = JSONObject().apply {
        put("v", 1)
        put("peerId", peerId)
        put("name", name)
        put("tag", tag)
        put("edPub", CryptoBox.b64(ed25519Public))
        put("edPriv", CryptoBox.b64(ed25519Private))
        put("xPub", CryptoBox.b64(x25519Public))
        put("xPriv", CryptoBox.b64(x25519Private))
        put("signal", CryptoBox.b64(signalIdentity))
        put("regId", registrationId)
        put("nostr", CryptoBox.b64(nostrSecret))
    }.toString()

    fun wipe() {
        CryptoBox.wipe(ed25519Private, x25519Private, signalIdentity, nostrSecret)
    }

    companion object {
        fun fromJson(text: String): Identity {
            val o = JSONObject(text)
            return Identity(
                peerId = o.getString("peerId"),
                name = o.getString("name"),
                tag = o.getString("tag"),
                ed25519Public = CryptoBox.b64Decode(o.getString("edPub")),
                ed25519Private = CryptoBox.b64Decode(o.getString("edPriv")),
                x25519Public = CryptoBox.b64Decode(o.getString("xPub")),
                x25519Private = CryptoBox.b64Decode(o.getString("xPriv")),
                signalIdentity = CryptoBox.b64Decode(o.getString("signal")),
                registrationId = o.getInt("regId"),
                nostrSecret = CryptoBox.b64Decode(o.getString("nostr"))
            )
        }
    }
}

object IdentityManager {

    private const val SEALED_KEY = "identity"

    private val persianNames = listOf(
        "آوا", "آرش", "آیدا", "باران", "بهار", "پارسا", "ترانه", "دانیال", "رها", "سارا",
        "سهیل", "شیرین", "کیان", "مهسا", "نوید", "هستی", "یاسمن", "امیر", "نگار", "آرمان"
    )

    private val random = SecureRandom()

    /** Loads the sealed identity, or null when it was wiped. */
    fun load(secure: SecureStore): Identity? {
        val blob = secure.getSealed(SEALED_KEY) ?: return null
        return runCatching { Identity.fromJson(String(blob, Charsets.UTF_8)) }.getOrNull()
    }

    /** Loads the sealed identity or creates a new one on first launch. */
    fun loadOrCreate(secure: SecureStore): Identity {
        load(secure)?.let { return it }
        val identity = generate()
        save(secure, identity)
        return identity
    }

    fun save(secure: SecureStore, identity: Identity) {
        secure.putSealed(SEALED_KEY, identity.toJson().toByteArray(Charsets.UTF_8))
    }

    fun delete(secure: SecureStore) {
        secure.remove(SEALED_KEY)
    }

    fun generate(nameOverride: String? = null): Identity {
        val (edPub, edPriv) = CryptoBox.ed25519Generate()
        val (xPub, xPriv) = CryptoBox.x25519Generate()
        val signalPair = IdentityKeyPair.generate()
        val digest = CryptoBox.sha256(edPub, xPub)
        val peerId = CryptoBox.hex(digest.copyOfRange(0, 16))
        // The four-digit tag is derived from the public keys so it is stable for the
        // life of the identity and can be re-computed by a contact from the card.
        val tagSource = java.nio.ByteBuffer.wrap(digest.copyOfRange(16, 20)).int.toLong() and 0xFFFFFFFFL
        val tag = (tagSource % 10000L).toString().padStart(4, '0')
        val name = nameOverride?.trim()?.takeIf { it.isNotEmpty() }
            ?: persianNames[random.nextInt(persianNames.size)]
        return Identity(
            peerId = peerId,
            name = name,
            tag = tag,
            ed25519Public = edPub,
            ed25519Private = edPriv,
            x25519Public = xPub,
            x25519Private = xPriv,
            signalIdentity = signalPair.serialize(),
            registrationId = KeyHelper.generateRegistrationId(false),
            nostrSecret = CryptoBox.randomBytes(32)
        )
    }

    /** Short grouping code shown on the fingerprint screen: name·4821 plus 8 digits. */
    fun numericCode(identity: Identity): String {
        val digest = CryptoBox.sha256(identity.ed25519Public, identity.x25519Public)
        val digits = StringBuilder()
        var i = 0
        while (digits.length < 12 && i + 4 <= digest.size) {
            val value = java.nio.ByteBuffer.wrap(digest, i, 4).int.toLong() and 0xFFFFFFFFL
            digits.append((value % 100000L).toString().padStart(5, '0'))
            i += 4
        }
        return digits.chunked(5).joinToString(" ")
    }
}
