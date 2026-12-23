package com.payam.mesh.transport.nostr

import com.payam.mesh.crypto.CryptoBox
import com.payam.mesh.crypto.Identity
import com.payam.mesh.transport.mesh.DedupeCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer

/**
 * Nostr transport: the IP path used when the internet is reachable.
 *
 * It publishes NIP-17 gift wraps (kind 1059) with NIP-44 v2 content to the user's
 * relay list and subscribes to gift wraps tagged with our x-only public key. Every
 * internet connection goes through [NostrRelayClient], which enforces the Tor gate.
 *
 * When Tor is on and Orbot is down, or when no relay accepts the event, [send] returns
 * false and TransportRouter silently keeps using the BLE / local mesh.
 */
class NostrTransport(
    private val identityProvider: () -> Identity?,
    private val relaysProvider: () -> List<String>,
    private val torEnabled: () -> Boolean,
    private val networkAvailable: () -> Boolean,
    private val scope: CoroutineScope,
    private val onIncoming: suspend (fromNostrPubkey: String, payload: String) -> Unit
) {
    private val client = NostrRelayClient(torEnabled)
    private val seenEventIds = DedupeCache(maxEntries = 4096, windowMs = 48 * 60 * 60 * 1000L)

    @Volatile
    private var subscribedPubkey: String? = null

    /** True when an IP path is allowed and usable right now. */
    fun available(): Boolean {
        if (identityProvider() == null) return false
        if (client.isTorBlocked()) return false
        return networkAvailable()
    }

    /** Starts (or refreshes) the subscription for incoming gift wraps. */
    fun start() {
        if (!available()) return
        val identity = identityProvider() ?: return
        val me = identity.nostrPublicHex
        val filter = JSONObject().apply {
            put("kinds", JSONArray().put(Nip17.KIND_GIFT_WRAP))
            put("#p", JSONArray().put(me))
            // Clock skew on phones is common; look back far enough to catch queued mail.
            put("since", System.currentTimeMillis() / 1000 - 3 * 24 * 3600)
        }.toString()
        val urls = relaysProvider().take(NostrRelayClient.MAX_RELAYS)
        if (urls.isEmpty()) return
        subscribedPubkey = me
        client.subscribe(urls, "payam-$me", filter) { event ->
            handleEvent(event, me)
        }
    }

    /**
     * Encrypts [payload] into a NIP-17 gift wrap and publishes it to our relays plus
     * the relays named in the recipient's contact card. Returns false when no relay
     * path is available.
     */
    fun send(recipientNostrPubkey: String, recipientPeerId: String, payload: String, recipientRelays: List<String> = emptyList()): Boolean {
        if (!available()) return false
        val identity = identityProvider() ?: return false
        if (recipientNostrPubkey.length != 64) return false
        val urls = (relaysProvider() + recipientRelays).distinct().take(NostrRelayClient.MAX_RELAYS)
        if (urls.isEmpty()) return false
        // Keep our subscription alive so the reply can arrive on the same relays.
        if (subscribedPubkey != identity.nostrPublicHex) start()
        try {
            // mlm-chat compatible daily tag (SPEC section 20.1):
            // hex(SHA-256("mlmchat/nostr-tag/1" || loc || day u64be)).
            val day = MeshRouterDay.current()
            val dayBytes = ByteBuffer.allocate(8).putLong(day).array()
            val mlmTag = CryptoBox.hex(
                CryptoBox.sha256("mlmchat/nostr-tag/1".toByteArray(Charsets.UTF_8), recipientPeerId.toByteArray(Charsets.UTF_8), dayBytes)
            )
            val event = Nip17.wrap(
                senderSecret = identity.nostrSecret,
                recipientPubkeyHex = recipientNostrPubkey,
                innerContent = payload,
                extraTags = listOf(listOf("t", mlmTag))
            )
            val queued = client.publish(urls, event)
            return queued > 0
        } catch (_: Exception) {
            return false
        }
    }

    private fun handleEvent(event: NostrEvent, myPubkey: String) {
        if (!seenEventIds.firstSeen(event.id)) return
        val identity = identityProvider() ?: return
        if (identity.nostrPublicHex != myPubkey) return
        // Nip17.unwrap verifies the gift wrap signature, the seal signature and that
        // the rumor author matches the seal signer. Anything tampered returns null.
        val unwrapped = Nip17.unwrap(identity.nostrSecret, event) ?: return
        if (unwrapped.tags.none { it.size >= 2 && it[0] == "p" && it[1] == myPubkey }) return
        scope.launch {
            runCatching { onIncoming(unwrapped.senderNostrPubkey, unwrapped.content) }
        }
    }

    /** Reconnects after the Tor toggle or relay list changes. */
    fun reset() {
        subscribedPubkey = null
        client.reset()
    }

    /** Drops sockets when the app stops the mesh. */
    fun stop() {
        subscribedPubkey = null
        client.closeAll()
    }

    /** Local copy of the day calculation to avoid a transport-layer import cycle. */
    private object MeshRouterDay {
        fun current(nowMs: Long = System.currentTimeMillis()): Long = nowMs / 86_400_000L
    }
}
