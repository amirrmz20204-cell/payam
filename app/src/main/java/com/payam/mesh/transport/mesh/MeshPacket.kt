package com.payam.mesh.transport.mesh

import com.payam.mesh.crypto.CryptoBox
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * BLE / local mesh packet.
 *
 * Wire layout (big-endian):
 *   magic     2 bytes  'P' 'M'
 *   version   1 byte   0x01
 *   ttl       1 byte   remaining hops, 1..7 (never more than [MAX_HOPS])
 *   msgId     16 bytes random per envelope; the dedupe key
 *   destTag   8 bytes  daily routing tag of the recipient, or all-zero for flood
 *   fragIndex 2 bytes  zero-based fragment number
 *   fragCount 2 bytes  total number of fragments (1..65535)
 *   totalLen  4 bytes  complete envelope length before fragmentation (max 64 KiB)
 *   chunk     n bytes  payload slice
 *
 * WHY a fixed header: relays only need to read the header. The payload is an
 * end-to-end encrypted envelope, so every relay forwards opaque bytes. The destination
 * is a rotating daily tag rather than a long-term identity, so a passive observer
 * cannot correlate the same recipient across days.
 */
data class MeshPacket(
    val version: Int = VERSION,
    val ttl: Int,
    val msgId: ByteArray,
    val destTag: ByteArray,
    val fragIndex: Int,
    val fragCount: Int,
    val totalLen: Int,
    val chunk: ByteArray
) {
    fun encode(): ByteArray {
        require(ttl in 0..MAX_HOPS) { "TTL out of range" }
        require(msgId.size == MSG_ID_SIZE) { "msgId must be 16 bytes" }
        require(destTag.size == DEST_TAG_SIZE) { "destTag must be 8 bytes" }
        require(fragIndex < fragCount) { "Invalid fragment index" }
        val buffer = ByteBuffer.allocate(HEADER_SIZE + chunk.size).order(ByteOrder.BIG_ENDIAN)
        buffer.put(MAGIC)
        buffer.put(VERSION.toByte())
        buffer.put(ttl.toByte())
        buffer.put(msgId)
        buffer.put(destTag)
        buffer.putShort(fragIndex.toShort())
        buffer.putShort(fragCount.toShort())
        buffer.putInt(totalLen)
        buffer.put(chunk)
        return buffer.array()
    }

    companion object {
        const val VERSION = 1
        const val MAX_HOPS = 7
        const val MSG_ID_SIZE = 16
        const val DEST_TAG_SIZE = 8
        const val HEADER_SIZE = 2 + 1 + 1 + 16 + 8 + 2 + 2 + 4
        /** Hard ceiling for one complete envelope (matches the Signal-era 64 KiB payload cap). */
        const val MAX_ENVELOPE_SIZE = 64 * 1024
        /** Payload bytes per fragment. Chosen so one fragment spans few BLE writes. */
        const val FRAGMENT_SIZE = 1024
        val MAGIC = byteArrayOf(0x50, 0x4D)

        fun decode(data: ByteArray): MeshPacket? {
            if (data.size < HEADER_SIZE) return null
            if (data[0] != MAGIC[0] || data[1] != MAGIC[1]) return null
            val buffer = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
            buffer.position(2)
            val version = buffer.get().toInt() and 0xFF
            if (version != VERSION) return null
            val ttl = buffer.get().toInt() and 0xFF
            if (ttl > MAX_HOPS) return null
            val msgId = ByteArray(MSG_ID_SIZE).also { buffer.get(it) }
            val destTag = ByteArray(DEST_TAG_SIZE).also { buffer.get(it) }
            val fragIndex = buffer.short.toInt() and 0xFFFF
            val fragCount = buffer.short.toInt() and 0xFFFF
            val totalLen = buffer.int
            if (fragCount == 0 || fragIndex >= fragCount) return null
            if (totalLen <= 0 || totalLen > MAX_ENVELOPE_SIZE) return null
            val chunk = ByteArray(data.size - HEADER_SIZE)
            buffer.get(chunk)
            if (chunk.isEmpty()) return null
            return MeshPacket(version, ttl, msgId, destTag, fragIndex, fragCount, totalLen, chunk)
        }

        /** Splits an envelope into packets. Each packet keeps the same msgId for reassembly. */
        fun fragment(
            envelope: ByteArray,
            msgId: ByteArray = CryptoBox.randomBytes(MSG_ID_SIZE),
            destTag: ByteArray = ByteArray(DEST_TAG_SIZE),
            ttl: Int = MAX_HOPS,
            fragmentSize: Int = FRAGMENT_SIZE
        ): List<MeshPacket> {
            require(envelope.isNotEmpty() && envelope.size <= MAX_ENVELOPE_SIZE) { "Envelope size out of range" }
            require(ttl in 1..MAX_HOPS) { "TTL out of range" }
            val count = (envelope.size + fragmentSize - 1) / fragmentSize
            require(count <= 0xFFFF) { "Too many fragments" }
            val out = ArrayList<MeshPacket>(count)
            for (i in 0 until count) {
                val from = i * fragmentSize
                val to = minOf(envelope.size, from + fragmentSize)
                out.add(
                    MeshPacket(
                        ttl = ttl,
                        msgId = msgId,
                        destTag = destTag,
                        fragIndex = i,
                        fragCount = count,
                        totalLen = envelope.size,
                        chunk = envelope.copyOfRange(from, to)
                    )
                )
            }
            return out
        }
    }
}

/**
 * Bounded dedupe cache. Keys expire after [windowMs] and the map is capped so a flood
 * cannot grow memory without limit. Used for whole envelopes and for single fragments.
 */
class DedupeCache(private val maxEntries: Int = 4096, private val windowMs: Long = 24 * 60 * 60 * 1000L) {
    private data class Entry(val seenAt: Long)

    private val entries = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean = size > maxEntries
    }

    /** Returns true if the key is new, false if it was seen inside the window. */
    @Synchronized
    fun firstSeen(key: String, now: Long = System.currentTimeMillis()): Boolean {
        val existing = entries[key]
        if (existing != null && now - existing.seenAt < windowMs) return false
        entries[key] = Entry(now)
        return true
    }

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun clear() = entries.clear()
}

/** Reassembles fragmented envelopes. Partial messages older than [maxAgeMs] are dropped. */
class FragmentAssembler(
    private val maxAgeMs: Long = 10 * 60 * 1000L,
    private val maxPending: Int = 64
) {
    private class Partial(val totalLen: Int, val count: Int, val createdAt: Long) {
        val chunks = arrayOfNulls<ByteArray>(count)
        var received = 0
    }

    private val pending = LinkedHashMap<String, Partial>()

    /** Adds one packet; returns the complete envelope only when the last fragment arrives. */
    @Synchronized
    fun add(packet: MeshPacket, now: Long = System.currentTimeMillis()): ByteArray? {
        cleanup(now)
        val key = CryptoBox.hex(packet.msgId)
        var partial = pending[key]
        if (partial == null) {
            if (pending.size >= maxPending) {
                // Evict the oldest incomplete message instead of refusing new traffic.
                pending.remove(pending.keys.firstOrNull() ?: return null)
            }
            partial = Partial(packet.totalLen, packet.fragCount, now)
            pending[key] = partial
        }
        if (partial.count != packet.fragCount || partial.totalLen != packet.totalLen) return null
        if (partial.chunks[packet.fragIndex] == null) {
            partial.chunks[packet.fragIndex] = packet.chunk
            partial.received++
        }
        if (partial.received != partial.count) return null
        pending.remove(key)
        val out = ByteArray(partial.totalLen)
        var offset = 0
        for (i in 0 until partial.count) {
            val chunk = partial.chunks[i] ?: return null
            if (offset + chunk.size > out.size) return null
            System.arraycopy(chunk, 0, out, offset, chunk.size)
            offset += chunk.size
        }
        return if (offset == out.size) out else null
    }

    private fun cleanup(now: Long) {
        val iterator = pending.entries.iterator()
        while (iterator.hasNext()) {
            if (now - iterator.next().value.createdAt > maxAgeMs) iterator.remove()
        }
    }

    @Synchronized
    fun clear() = pending.clear()
}
