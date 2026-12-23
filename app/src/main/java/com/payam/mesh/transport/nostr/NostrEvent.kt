package com.payam.mesh.transport.nostr

import com.payam.mesh.crypto.CryptoBox
import com.payam.mesh.crypto.Secp256k1Ops
import org.json.JSONArray
import org.json.JSONObject

/**
 * JSON helpers for NIP-01 event serialization.
 *
 * WHY not org.json for outgoing strings: NIP-01 hashes a precise JSON array
 * [0, pubkey, created_at, kind, tags, content]. Android's org.json escapes forward
 * slashes ("/" -> "\/"), which changes the hashed bytes and would make every relay
 * reject our event ids and signatures (base64 content almost always contains "/").
 * This writer escapes only what RFC 8259 requires.
 */
object StrictJson {
    fun quote(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (ch.code < 0x20) sb.append("\\u%04x".format(ch.code)) else sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    fun stringArray(values: List<String>): String =
        values.joinToString(prefix = "[", postfix = "]", separator = ",") { quote(it) }

    fun tags(tags: List<List<String>>): String =
        tags.joinToString(prefix = "[", postfix = "]", separator = ",") { stringArray(it) }
}

/**
 * A NIP-01 Nostr event (kind 1059 gift wrap in this app).
 *
 * WHY verify every incoming event: relays are untrusted. [verify] recomputes the event
 * id from the fields and checks the BIP-340 Schnorr signature with libsecp256k1. Any
 * tampered tag, timestamp or content invalidates the id and the event is dropped.
 */
data class NostrEvent(
    val id: String,
    val pubkey: String,
    val createdAt: Long,
    val kind: Int,
    val tags: List<List<String>>,
    val content: String,
    val sig: String
) {
    /** Exact NIP-01 serialization used for hashing. */
    fun serializedForId(): String =
        "[0,${StrictJson.quote(pubkey)},$createdAt,$kind,${StrictJson.tags(tags)},${StrictJson.quote(content)}]"

    fun toJsonString(): String = buildString {
        append('{')
        append("\"id\":").append(StrictJson.quote(id)).append(',')
        append("\"pubkey\":").append(StrictJson.quote(pubkey)).append(',')
        append("\"created_at\":").append(createdAt).append(',')
        append("\"kind\":").append(kind).append(',')
        append("\"tags\":").append(StrictJson.tags(tags)).append(',')
        append("\"content\":").append(StrictJson.quote(content)).append(',')
        append("\"sig\":").append(StrictJson.quote(sig))
        append('}')
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("pubkey", pubkey)
        put("created_at", createdAt)
        put("kind", kind)
        put("tags", JSONArray().apply { tags.forEach { put(JSONArray(it)) } })
        put("content", content)
        put("sig", sig)
    }

    fun toWireArray(): JSONArray = JSONArray().put("EVENT").put(toJson())

    fun verify(): Boolean {
        if (pubkey.length != 64 || sig.length != 128 || id.length != 64) return false
        val expectedId = computeId(pubkey, createdAt, kind, tags, content)
        if (!expectedId.equals(id, ignoreCase = true)) return false
        return try {
            Secp256k1Ops.schnorrVerify(
                CryptoBox.unhex(sig),
                CryptoBox.unhex(id),
                CryptoBox.unhex(pubkey)
            )
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        fun computeId(pubkey: String, createdAt: Long, kind: Int, tags: List<List<String>>, content: String): String {
            val serialized = "[0,${StrictJson.quote(pubkey)},$createdAt,$kind,${StrictJson.tags(tags)},${StrictJson.quote(content)}]"
            return CryptoBox.hex(CryptoBox.sha256(serialized.toByteArray(Charsets.UTF_8)))
        }

        /** Signs an event with a secp256k1 secret (BIP-340, x-only public key). */
        fun sign(secret: ByteArray, createdAt: Long, kind: Int, tags: List<List<String>>, content: String): NostrEvent {
            val pubkey = CryptoBox.hex(Secp256k1Ops.publicKey(secret))
            val id = computeId(pubkey, createdAt, kind, tags, content)
            val sig = CryptoBox.hex(
                Secp256k1Ops.schnorrSign(CryptoBox.unhex(id), secret, CryptoBox.randomBytes(32))
            )
            return NostrEvent(id, pubkey, createdAt, kind, tags, content, sig)
        }

        fun fromJson(o: JSONObject): NostrEvent? {
            return try {
                val tagsArray = o.getJSONArray("tags")
                val tags = ArrayList<List<String>>(tagsArray.length())
                for (i in 0 until tagsArray.length()) {
                    val row = tagsArray.getJSONArray(i)
                    val values = ArrayList<String>(row.length())
                    for (j in 0 until row.length()) values.add(row.getString(j))
                    tags.add(values)
                }
                NostrEvent(
                    id = o.getString("id"),
                    pubkey = o.getString("pubkey"),
                    createdAt = o.getLong("created_at"),
                    kind = o.getInt("kind"),
                    tags = tags,
                    content = o.getString("content"),
                    sig = o.getString("sig")
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}
