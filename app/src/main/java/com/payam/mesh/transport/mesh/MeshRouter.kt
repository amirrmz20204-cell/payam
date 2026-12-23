package com.payam.mesh.transport.mesh

import com.payam.mesh.crypto.CryptoBox
import com.payam.mesh.crypto.Identity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList

/** A radio/link layer that can carry mesh packets to directly connected peers. */
interface MeshCarrier {
    val carrierName: String

    /** Sends an already-fragmented packet to every connected peer. Returns links reached. */
    fun broadcastPacket(packet: ByteArray): Int

    fun activeLinkCount(): Int
}

/**
 * Store-and-forward mesh relay shared by BLE, local Wi-Fi and any future carrier.
 *
 * WHY flooding with TTL <= 7 and dedupe by message id: there is no routing table and
 * no server. Every node rebroadcasts each fragment once and drops duplicates, so a
 * message crosses up to seven hops and loops stop. Envelopes that pass through are
 * opaque ciphertext; the relay only reads the rotating destination tag to decide
 * whether the envelope is for this device. Envelopes are kept for a short time and
 * handed to newly connected peers, which is what makes delay-tolerant delivery work
 * when two phones never meet directly.
 */
class MeshRouter(
    private val scope: CoroutineScope,
    private val identityProvider: () -> Identity?,
    private val onEnvelope: suspend (ByteArray) -> Unit
) {
    private val carriers = CopyOnWriteArrayList<MeshCarrier>()
    private val fragmentDedupe = DedupeCache(maxEntries = 8192, windowMs = 6 * 60 * 60 * 1000L)
    private val envelopeDedupe = DedupeCache(maxEntries = 2048, windowMs = 24 * 60 * 60 * 1000L)
    private val assembler = FragmentAssembler()

    private class Stored(val createdAt: Long, val packets: MutableList<ByteArray>)

    private val stored = LinkedHashMap<String, Stored>()

    fun register(carrier: MeshCarrier) {
        if (!carriers.contains(carrier)) carriers.add(carrier)
    }

    fun unregister(carrier: MeshCarrier) {
        carriers.remove(carrier)
    }

    fun activeLinkCount(): Int = carriers.sumOf { it.activeLinkCount() }

    /** Daily rotating routing tag for a peer. Rotates at UTC midnight. */
    fun dailyTagFor(peerId: String, day: Long = currentDay()): ByteArray {
        val dayBytes = ByteBuffer.allocate(8).putLong(day).array()
        return CryptoBox.sha256("payam/route/1".toByteArray(Charsets.UTF_8), peerId.toByteArray(Charsets.UTF_8), dayBytes)
            .copyOf(MeshPacket.DEST_TAG_SIZE)
    }

    fun myDailyTag(): ByteArray? = identityProvider()?.let { dailyTagFor(it.peerId) }

    /**
     * Encrypt-then-fragment: [envelope] must already be end-to-end encrypted by the
     * caller (Signal or the group sender key). Returns true when at least one link took it.
     */
    fun sendEnvelope(envelope: ByteArray, destPeerId: String?): Boolean {
        if (envelope.isEmpty() || envelope.size > MeshPacket.MAX_ENVELOPE_SIZE) return false
        val msgId = CryptoBox.randomBytes(MeshPacket.MSG_ID_SIZE)
        val id = CryptoBox.hex(msgId)
        val destTag = destPeerId?.let { dailyTagFor(it) } ?: ByteArray(MeshPacket.DEST_TAG_SIZE)
        val packets = MeshPacket.fragment(envelope, msgId, destTag, MeshPacket.MAX_HOPS)
        val encoded = packets.map { it.encode() }
        for (i in encoded.indices) fragmentDedupe.firstSeen("$id:$i")
        synchronized(stored) {
            trimStored()
            stored[id] = Stored(System.currentTimeMillis(), encoded.toMutableList())
        }
        var reached = 0
        for (bytes in encoded) {
            for (carrier in carriers) reached += carrier.broadcastPacket(bytes)
        }
        return reached > 0
    }

    /** Packets handed to a newly connected peer so it can carry delayed envelopes onward. */
    fun packetsForNewPeer(limitEnvelopes: Int = 24): List<ByteArray> {
        val now = System.currentTimeMillis()
        val out = ArrayList<ByteArray>()
        synchronized(stored) {
            trimStored()
            stored.values.filter { now - it.createdAt < STORE_TTL_MS }
                .takeLast(limitEnvelopes)
                .forEach { entry ->
                    entry.packets.forEach { raw ->
                        val packet = MeshPacket.decode(raw)
                        // Refresh TTL to a small value when handing stored envelopes to a
                        // new link; they already travelled some hops.
                        out.add(packet?.copy(ttl = minOf(packet.ttl, 3))?.encode() ?: raw)
                    }
                }
        }
        return out
    }

    /** Called by a carrier for every packet that arrived over one of its links. */
    fun onPacketReceived(raw: ByteArray, from: MeshCarrier) {
        val packet = MeshPacket.decode(raw) ?: return
        val id = CryptoBox.hex(packet.msgId)
        if (!fragmentDedupe.firstSeen("$id:${packet.fragIndex}")) return

        synchronized(stored) {
            trimStored()
            if (stored.size < MAX_STORED_ENVELOPES) {
                val entry = stored.getOrPut(id) { Stored(System.currentTimeMillis(), ArrayList()) }
                if (entry.packets.size <= packet.fragIndex) {
                    while (entry.packets.size <= packet.fragIndex) entry.packets.add(ByteArray(0))
                }
                // Keep the original packet for forwarding to future peers.
                if (entry.packets[packet.fragIndex].isEmpty()) entry.packets[packet.fragIndex] = raw
            }
        }

        if (packet.ttl > 1) {
            val forward = packet.copy(ttl = packet.ttl - 1).encode()
            for (carrier in carriers) {
                if (carrier !== from) carrier.broadcastPacket(forward)
            }
        }

        val mine = myDailyTag() ?: return
        val broadcast = packet.destTag.all { it == 0.toByte() }
        if (!broadcast && !packet.destTag.contentEquals(mine)) return

        val envelope = assembler.add(packet) ?: return
        // Whole-envelope dedupe catches a fragmented envelope that arrives again over
        // another carrier (for example BLE and Wi-Fi at the same time).
        if (!envelopeDedupe.firstSeen(id)) return
        scope.launch {
            runCatching { onEnvelope(envelope) }
        }
    }

    private fun trimStored() {
        val cutoff = System.currentTimeMillis() - STORE_TTL_MS
        val iterator = stored.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.createdAt < cutoff) iterator.remove()
        }
        while (stored.size > MAX_STORED_ENVELOPES) {
            val oldest = stored.keys.firstOrNull() ?: break
            stored.remove(oldest)
        }
    }

    /** Clears all in-memory relay state and pending fragments. Used on panic wipe. */
    @Synchronized
    fun clearState() {
        stored.clear()
        fragmentDedupe.clear()
        envelopeDedupe.clear()
        assembler.clear()
    }

    companion object {
        const val MAX_STORED_ENVELOPES = 128
        const val STORE_TTL_MS = 24 * 60 * 60 * 1000L

        fun currentDay(nowMs: Long = System.currentTimeMillis()): Long = nowMs / 86_400_000L
    }
}
