package com.payam.mesh.transport.nostr

import com.payam.mesh.crypto.CryptoBox
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

/**
 * NIP-17 private direct messages (gift wrapping) with NIP-44 v2 content encryption.
 *
 * Structure:
 *   rumor    kind 14, unsigned. Carries the already end-to-end encrypted app payload.
 *   seal     kind 13, signed by the sender's real Nostr key, content = NIP-44(rumor)
 *            with a timestamp fuzzed up to two days into the past.
 *   giftwrap kind 1059, signed by a throwaway key, content = NIP-44(seal), tagged
 *            ["p", recipient], ["expiration", now + 2 days].
 *
 * WHY three layers: a relay sees only a random public key, creation time and size.
 * The real sender key is hidden inside an encryption that only the recipient can open;
 * the throwaway key makes two messages from the same phone unlinkable at the relay.
 * Timestamp fuzzing stops relays from correlating by exact send time.
 *
 * The relay event schema follows mlm-chat (mlmvn_android SPEC section 20):
 * kind 1059, NIP-40 "expiration" tag, base64url-free NIP-44 content. The daily
 * "mlmchat/nostr-tag/1" tag can be added as an extra "t" tag by the caller for
 * mlm-chat-style filtering without changing the NIP-17 p-tag.
 */
object Nip17 {

    const val KIND_RUMOR = 14
    const val KIND_SEAL = 13
    const val KIND_GIFT_WRAP = 1059
    const val EXPIRATION_SECONDS = 2L * 24 * 60 * 60

    data class Unwrapped(
        val senderNostrPubkey: String,
        val content: String,
        val createdAt: Long,
        val tags: List<List<String>>
    )

    private val random = SecureRandom()

    /** Wraps [innerContent] for [recipientPubkeyHex]; returns the kind 1059 event to publish. */
    fun wrap(
        senderSecret: ByteArray,
        recipientPubkeyHex: String,
        innerContent: String,
        extraTags: List<List<String>> = emptyList(),
        nowSeconds: Long = System.currentTimeMillis() / 1000
    ): NostrEvent {
        val senderPubkey = CryptoBox.hex(com.payam.mesh.crypto.Secp256k1Ops.publicKey(senderSecret))

        // Rumor: unsigned, never published on its own. pubkey is the real sender.
        val rumor = buildString {
            append('{')
            append("\"kind\":").append(KIND_RUMOR).append(',')
            append("\"created_at\":").append(nowSeconds).append(',')
            append("\"tags\":").append(
                StrictJson.tags(listOf(listOf("p", recipientPubkeyHex)) + extraTags)
            ).append(',')
            append("\"content\":").append(StrictJson.quote(innerContent)).append(',')
            append("\"pubkey\":").append(StrictJson.quote(senderPubkey))
            append('}')
        }

        // Seal: encrypted rumor, signed by the sender's real key, fuzzed timestamp.
        val senderConversation = Nip44.conversationKey(senderSecret, recipientPubkeyHex)
        val sealContent = Nip44.encrypt(rumor.toByteArray(Charsets.UTF_8), senderConversation)
        val fuzz = random.nextInt((EXPIRATION_SECONDS / 2).toInt()).toLong()
        val sealCreatedAt = nowSeconds - fuzz
        val seal = NostrEvent.sign(
            secret = senderSecret,
            createdAt = sealCreatedAt,
            kind = KIND_SEAL,
            tags = emptyList(),
            content = sealContent
        )

        // Gift wrap: encrypted seal, signed by a throwaway key, addressed to recipient.
        val ephemeralSecret = CryptoBox.randomBytes(32)
        val ephemeralConversation = Nip44.conversationKey(ephemeralSecret, recipientPubkeyHex)
        val wrapContent = Nip44.encrypt(seal.toJsonString().toByteArray(Charsets.UTF_8), ephemeralConversation)
        val tags = listOf(
            listOf("p", recipientPubkeyHex),
            listOf("expiration", (nowSeconds + EXPIRATION_SECONDS).toString())
        ) + extraTags
        val event = NostrEvent.sign(
            secret = ephemeralSecret,
            createdAt = nowSeconds,
            kind = KIND_GIFT_WRAP,
            tags = tags,
            content = wrapContent
        )
        CryptoBox.wipe(ephemeralSecret, ephemeralConversation, senderConversation)
        return event
    }

    /**
     * Opens a gift wrap with the recipient's secret. Returns null (never throws) when
     * the event is for someone else, expired, malformed, or fails signature or MAC checks.
     */
    fun unwrap(recipientSecret: ByteArray, event: NostrEvent): Unwrapped? {
        if (event.kind != KIND_GIFT_WRAP) return null
        // Layer 0: the gift wrap itself must be a valid signed event.
        if (!event.verify()) return null

        val myPubkey = CryptoBox.hex(com.payam.mesh.crypto.Secp256k1Ops.publicKey(recipientSecret))
        val pTag = event.tags.firstOrNull { it.size >= 2 && it[0] == "p" }?.get(1)
        if (pTag != myPubkey) return null
        val expiration = event.tags.firstOrNull { it.size >= 2 && it[0] == "expiration" }?.get(1)?.toLongOrNull()
        val now = System.currentTimeMillis() / 1000
        if (expiration != null && expiration < now - 300) return null
        if (event.createdAt > now + 15 * 60) return null

        return try {
            val ephConversation = Nip44.conversationKey(recipientSecret, event.pubkey)
            val sealJson = String(Nip44.decrypt(event.content, ephConversation), Charsets.UTF_8)
            val seal = NostrEvent.fromJson(JSONObject(sealJson)) ?: return null
            if (seal.kind != KIND_SEAL) return null
            if (!seal.verify()) return null

            val senderConversation = Nip44.conversationKey(recipientSecret, seal.pubkey)
            val rumorJson = String(Nip44.decrypt(seal.content, senderConversation), Charsets.UTF_8)
            val rumor = JSONObject(rumorJson)
            if (rumor.optInt("kind") != KIND_RUMOR) return null
            // NIP-17 requires the rumor author to equal the seal signer; otherwise a
            // relay or third party could attribute a message to someone else.
            if (rumor.optString("pubkey") != seal.pubkey) return null

            val tagsArray = rumor.optJSONArray("tags") ?: JSONArray()
            val tags = ArrayList<List<String>>()
            for (i in 0 until tagsArray.length()) {
                val row = tagsArray.optJSONArray(i) ?: continue
                val values = ArrayList<String>()
                for (j in 0 until row.length()) values.add(row.optString(j))
                tags.add(values)
            }
            Unwrapped(
                senderNostrPubkey = seal.pubkey,
                content = rumor.optString("content"),
                createdAt = rumor.optLong("created_at", seal.createdAt),
                tags = tags
            )
        } catch (_: Exception) {
            null
        }
    }
}
