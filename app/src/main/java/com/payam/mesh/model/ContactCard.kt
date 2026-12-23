package com.payam.mesh.model

import com.payam.mesh.crypto.CryptoBox
import com.payam.mesh.crypto.Identity
import org.json.JSONArray
import org.json.JSONObject

/**
 * Signed contact card: the only way to add someone.
 *
 * WHY signed: a card can travel through QR codes, chat messages, relays or a mesh
 * relay. The Ed25519 signature binds the name, the Signal prekey bundle and the
 * Nostr address to one identity, so any modified field invalidates the card.
 */
data class ContactCard(
    val name: String,
    val peerId: String,
    val ed25519Public: ByteArray,
    val x25519Public: ByteArray,
    val signalIdentity: ByteArray,
    val registrationId: Int,
    val deviceId: Int,
    val preKeyId: Int,
    val preKeyPublic: ByteArray,
    val signedPreKeyId: Int,
    val signedPreKeyPublic: ByteArray,
    val signedPreKeySignature: ByteArray,
    val kyberPreKeyId: Int,
    val kyberPreKeyPublic: ByteArray,
    val kyberPreKeySignature: ByteArray,
    val nostrPubkey: String,
    val relays: List<String>,
    val issuedAt: Long,
    val signature: ByteArray = ByteArray(0)
) {
    fun canonical(): ByteArray = listOf(
        "payam-card-v1",
        name,
        peerId,
        CryptoBox.b64(ed25519Public),
        CryptoBox.b64(x25519Public),
        CryptoBox.b64(signalIdentity),
        registrationId.toString(),
        deviceId.toString(),
        preKeyId.toString(),
        CryptoBox.b64(preKeyPublic),
        signedPreKeyId.toString(),
        CryptoBox.b64(signedPreKeyPublic),
        CryptoBox.b64(signedPreKeySignature),
        kyberPreKeyId.toString(),
        CryptoBox.b64(kyberPreKeyPublic),
        CryptoBox.b64(kyberPreKeySignature),
        nostrPubkey,
        relays.joinToString(","),
        issuedAt.toString()
    ).joinToString("|").toByteArray(Charsets.UTF_8)

    fun verify(): Boolean {
        if (signature.isEmpty()) return false
        // The routing id must match the keys, otherwise a card could claim any id.
        val expectedId = CryptoBox.hex(CryptoBox.sha256(ed25519Public, x25519Public).copyOfRange(0, 16))
        if (expectedId != peerId) return false
        if (nostrPubkey.length != 64) return false
        return CryptoBox.ed25519Verify(ed25519Public, canonical(), signature)
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("v", 1)
        put("name", name)
        put("peerId", peerId)
        put("ed", CryptoBox.b64(ed25519Public))
        put("x", CryptoBox.b64(x25519Public))
        put("sigId", CryptoBox.b64(signalIdentity))
        put("regId", registrationId)
        put("devId", deviceId)
        put("pkId", preKeyId)
        put("pk", CryptoBox.b64(preKeyPublic))
        put("spkId", signedPreKeyId)
        put("spk", CryptoBox.b64(signedPreKeyPublic))
        put("spkSig", CryptoBox.b64(signedPreKeySignature))
        put("kybId", kyberPreKeyId)
        put("kyb", CryptoBox.b64(kyberPreKeyPublic))
        put("kybSig", CryptoBox.b64(kyberPreKeySignature))
        put("nostr", nostrPubkey)
        put("relays", JSONArray(relays))
        put("iat", issuedAt)
        put("sig", CryptoBox.b64(signature))
    }

    fun toLink(): String =
        "$CARD_PREFIX${CryptoBox.b64Url(toJson().toString().toByteArray(Charsets.UTF_8))}"

    fun preKeyMaterial(): PreKeyMaterial = PreKeyMaterial(
        peerId = peerId,
        registrationId = registrationId,
        deviceId = deviceId,
        preKeyId = preKeyId,
        preKeyPublic = preKeyPublic,
        signedPreKeyId = signedPreKeyId,
        signedPreKeyPublic = signedPreKeyPublic,
        signedPreKeySignature = signedPreKeySignature,
        signalIdentity = signalIdentity,
        kyberPreKeyId = kyberPreKeyId,
        kyberPreKeyPublic = kyberPreKeyPublic,
        kyberPreKeySignature = kyberPreKeySignature
    )

    companion object {
        const val CARD_PREFIX = "payam://card/"

        fun fromJson(o: JSONObject): ContactCard {
            val relays = mutableListOf<String>()
            o.optJSONArray("relays")?.let { arr -> for (i in 0 until arr.length()) relays.add(arr.getString(i)) }
            return ContactCard(
                name = o.getString("name"),
                peerId = o.getString("peerId"),
                ed25519Public = CryptoBox.b64Decode(o.getString("ed")),
                x25519Public = CryptoBox.b64Decode(o.getString("x")),
                signalIdentity = CryptoBox.b64Decode(o.getString("sigId")),
                registrationId = o.getInt("regId"),
                deviceId = o.optInt("devId", 1),
                preKeyId = o.getInt("pkId"),
                preKeyPublic = CryptoBox.b64Decode(o.getString("pk")),
                signedPreKeyId = o.getInt("spkId"),
                signedPreKeyPublic = CryptoBox.b64Decode(o.getString("spk")),
                signedPreKeySignature = CryptoBox.b64Decode(o.getString("spkSig")),
                kyberPreKeyId = o.getInt("kybId"),
                kyberPreKeyPublic = CryptoBox.b64Decode(o.getString("kyb")),
                kyberPreKeySignature = CryptoBox.b64Decode(o.getString("kybSig")),
                nostrPubkey = o.getString("nostr"),
                relays = relays,
                issuedAt = o.getLong("iat"),
                signature = CryptoBox.b64Decode(o.optString("sig", ""))
            )
        }

        fun fromLink(link: String): ContactCard? {
            if (!link.startsWith(CARD_PREFIX)) return null
            return try {
                val json = String(CryptoBox.b64UrlDecode(link.removePrefix(CARD_PREFIX)), Charsets.UTF_8)
                val card = fromJson(JSONObject(json))
                if (card.verify()) card else null
            } catch (e: Exception) {
                null
            }
        }

        /** Builds and signs a card from the local identity and its Signal prekey material. */
        fun create(identity: Identity, material: PreKeyMaterial, nostrPubkey: String, relays: List<String>): ContactCard {
            val card = ContactCard(
                name = identity.displayName,
                peerId = identity.peerId,
                ed25519Public = identity.ed25519Public,
                x25519Public = identity.x25519Public,
                signalIdentity = identity.signalIdentity,
                registrationId = identity.registrationId,
                deviceId = 1,
                preKeyId = material.preKeyId,
                preKeyPublic = material.preKeyPublic,
                signedPreKeyId = material.signedPreKeyId,
                signedPreKeyPublic = material.signedPreKeyPublic,
                signedPreKeySignature = material.signedPreKeySignature,
                kyberPreKeyId = material.kyberPreKeyId,
                kyberPreKeyPublic = material.kyberPreKeyPublic,
                kyberPreKeySignature = material.kyberPreKeySignature,
                nostrPubkey = nostrPubkey,
                relays = relays,
                issuedAt = System.currentTimeMillis() / 1000
            )
            val sig = CryptoBox.ed25519Sign(identity.ed25519Private, card.canonical())
            return card.copy(signature = sig)
        }
    }
}

/** Public Signal prekey material carried in a contact card. */
data class PreKeyMaterial(
    val peerId: String,
    val registrationId: Int,
    val deviceId: Int,
    val preKeyId: Int,
    val preKeyPublic: ByteArray,
    val signedPreKeyId: Int,
    val signedPreKeyPublic: ByteArray,
    val signedPreKeySignature: ByteArray,
    val signalIdentity: ByteArray,
    val kyberPreKeyId: Int,
    val kyberPreKeyPublic: ByteArray,
    val kyberPreKeySignature: ByteArray
)

/**
 * Invite link for a group or channel: payam://join/<token>.
 * The inviter's signed card travels inside the link so a newcomer can reach the
 * inviter without any directory server. The token is a random shared secret that
 * the group's admins check before adding a member.
 */
data class InviteLink(
    val groupId: String,
    val token: String,
    val name: String,
    val isChannel: Boolean,
    val inviter: ContactCard
) {
    fun toLink(): String {
        val o = JSONObject().apply {
            put("v", 1)
            put("gid", groupId)
            put("tok", token)
            put("name", name)
            put("ch", isChannel)
            put("inviter", inviter.toJson())
        }
        return "$JOIN_PREFIX${CryptoBox.b64Url(o.toString().toByteArray(Charsets.UTF_8))}"
    }

    companion object {
        const val JOIN_PREFIX = "payam://join/"

        fun fromLink(link: String): InviteLink? {
            if (!link.startsWith(JOIN_PREFIX)) return null
            return try {
                val json = String(CryptoBox.b64UrlDecode(link.removePrefix(JOIN_PREFIX)), Charsets.UTF_8)
                val o = JSONObject(json)
                val inviter = ContactCard.fromJson(o.getJSONObject("inviter"))
                if (!inviter.verify()) return null
                InviteLink(
                    groupId = o.getString("gid"),
                    token = o.getString("tok"),
                    name = o.getString("name"),
                    isChannel = o.optBoolean("ch", false),
                    inviter = inviter
                )
            } catch (e: Exception) {
                null
            }
        }
    }
}
