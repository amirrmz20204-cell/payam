package com.payam.mesh.transport

import com.payam.mesh.transport.mesh.MeshRouter
import com.payam.mesh.transport.nostr.NostrTransport

/** User-selectable transport policy. AUTO and NOSTR both prefer the local mesh first. */
enum class TransportMode { AUTO, BLE, NOSTR }

/** Where an outgoing end-to-end encrypted payload should go. */
data class SendTarget(
    val peerId: String,
    val nostrPubkey: String?,
    val relays: List<String> = emptyList()
)

/**
 * Chooses a delivery path for one already end-to-end encrypted payload:
 *
 *   1. BLE / local Wi-Fi mesh (no internet involved) - always tried first.
 *   2. Nostr relays over Tor - only when the mode allows it, the recipient has a
 *      Nostr key, Tor policy is satisfied and a relay accepts the event.
 *   3. Outbox - when neither path is usable, the payload waits for a worker retry.
 *
 * WHY this order: the national intranet can lose international links at any time, and
 * BLE/Wi-Fi keeps working when everything else is cut. Nostr is a bonus path for
 * phones on different carriers. A failed Nostr publish is never an error shown to the
 * user; the payload stays in the mesh store/outbox and goes out silently when a peer
 * appears. The router never opens a clearnet connection itself: Tor enforcement lives
 * in NostrTransport, so "Tor on" can never silently leak the IP address.
 */
class TransportRouter(
    private val meshRouter: MeshRouter,
    private val nostrTransport: NostrTransport,
    private val mode: () -> TransportMode,
    private val queueOutbox: suspend (peerId: String, payload: ByteArray) -> Unit
) {
    /**
     * Returns [ROUTE_MESH] when at least one local link took the payload,
     * [ROUTE_NOSTR] when at least one relay accepted it, or null when queued.
     */
    suspend fun send(target: SendTarget, payload: ByteArray): String? {
        val route = trySend(target, payload)
        if (route != null) return route
        // 3) Persist in the outbox for the retry worker.
        try {
            queueOutbox(target.peerId, payload)
        } catch (_: Exception) {
            // The message row still shows as "queued"; the worker will pick it up on
            // the next send attempt.
        }
        return null
    }

    /** Tries both transports without touching the outbox. Used by the retry worker. */
    suspend fun trySend(target: SendTarget, payload: ByteArray): String? {
        // 1) Local mesh. MeshRouter also stores the fragments for store-and-forward,
        //    so even with zero links now the payload can leave when a peer connects.
        val reachedLocal = try {
            meshRouter.sendEnvelope(payload, target.peerId)
        } catch (_: Exception) {
            false
        }
        if (reachedLocal) return ROUTE_MESH

        // 2) Nostr over the Tor-gated client.
        if (mode() != TransportMode.BLE && target.nostrPubkey != null) {
            val published = try {
                nostrTransport.send(target.nostrPubkey, target.peerId, String(payload, Charsets.UTF_8), target.relays)
            } catch (_: Exception) {
                false
            }
            if (published) return ROUTE_NOSTR
        }
        return null
    }

    companion object {
        const val ROUTE_MESH = "mesh"
        const val ROUTE_NOSTR = "nostr"
    }
}
