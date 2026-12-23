package com.payam.mesh.transport.mesh

import android.content.Context
import android.net.wifi.WifiManager
import com.payam.mesh.crypto.CryptoBox
import com.payam.mesh.crypto.Identity
import com.southernstorm.noise.protocol.HandshakeState
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local Wi-Fi / socket fallback for the mesh.
 *
 * When phones share a Wi-Fi network or one phone runs a hotspot, BLE may be off,
 * slow or crowded. This transport announces a small UDP beacon on port 47732
 * (format 0xFF 'P' 0x01 || node tag (8) || TCP port (2 BE)) and opens a TCP link to
 * any node that answers. The first bytes on TCP are the mlm-chat marker
 * 0xFF 'P' 'R' '1', then the same Noise XX handshake used on BLE.
 *
 * WHY the 47732 marker: it is the mlm-chat "nearby" convention from mlmvn_android
 * (section 16.5). It lets a responder reject stray services or port scanners that
 * connect without speaking the protocol, and keeps our beacon distinct from the
 * older 22+ byte mlm-chat discovery beacon on the same port.
 *
 * The node tag is random and rotates every few minutes; nothing in the beacon is
 * derived from the user's identity. All traffic after the marker is Noise-encrypted.
 */
class LocalLinkTransport(
    context: Context,
    private val identityProvider: () -> Identity?,
    private val router: MeshRouter
) : MeshCarrier {

    override val carrierName: String = "local"

    private val appContext = context.applicationContext
    private val executor = Executors.newCachedThreadPool()
    private val links = ConcurrentHashMap<String, TcpLink>()
    private val recentBeacons = ConcurrentHashMap<String, Long>()
    private val running = AtomicBoolean(false)

    @Volatile
    private var serverSocket: ServerSocket? = null
    private var udpSocket: MulticastSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    @Volatile
    private var ownTag: ByteArray = CryptoBox.randomBytes(8)
    @Volatile
    private var tagCreatedAt: Long = System.currentTimeMillis()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        try {
            acquireMulticastLock()
            startTcpServer()
            startBeacon()
        } catch (_: Exception) {
            // Local sockets can fail when no network interface exists yet. The BLE
            // carrier keeps working; start() can be retried later.
        }
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { udpSocket?.close() }
        udpSocket = null
        links.values.toList().forEach { it.close() }
        links.clear()
        recentBeacons.clear()
        runCatching { multicastLock?.release() }
        multicastLock = null
    }

    override fun broadcastPacket(packet: ByteArray): Int {
        var count = 0
        for (link in links.values) {
            if (link.ready && !link.closed) {
                link.sendEncrypted(packet)
                count++
            }
        }
        return count
    }

    override fun activeLinkCount(): Int = links.values.count { it.ready && !it.closed }

    private fun acquireMulticastLock() {
        val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        multicastLock = wifi.createMulticastLock("payam-mesh").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun startTcpServer() {
        val socket = ServerSocket(0)
        socket.reuseAddress = true
        serverSocket = socket
        executor.execute {
            while (running.get()) {
                val client = try {
                    socket.accept()
                } catch (_: Exception) {
                    break
                }
                val identity = identityProvider()
                if (identity == null) {
                    runCatching { client.close() }
                    continue
                }
                val link = TcpLink(
                    socket = client,
                    noise = NoiseLink(HandshakeState.RESPONDER, identity.x25519Public, identity.x25519Private),
                    initiator = false
                )
                links[link.key] = link
                link.start()
            }
        }
    }

    private fun startBeacon() {
        val socket = MulticastSocket(null)
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(PORT))
        socket.soTimeout = 1000
        socket.broadcast = true
        val group = InetAddress.getByName(MULTICAST_GROUP)
        runCatching { socket.joinGroup(group) }
        udpSocket = socket

        executor.execute {
            // Receiver: learn about nearby nodes and connect to them over TCP.
            val buffer = ByteArray(64)
            while (running.get()) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: Exception) {
                    break
                }
                handleBeacon(packet.data.copyOf(packet.length), packet.address?.hostAddress ?: continue)
            }
        }
        executor.execute {
            // Sender: one 13-byte beacon per second, and a fresh node tag every 5 minutes.
            val broadcast = InetAddress.getByName("255.255.255.255")
            val multicast = InetAddress.getByName(MULTICAST_GROUP)
            while (running.get()) {
                try {
                    val port = serverSocket?.localPort ?: 0
                    if (port > 0) {
                        val data = buildBeacon(port)
                        for (target in listOf(broadcast, multicast)) {
                            runCatching { socket.send(DatagramPacket(data, data.size, target, PORT)) }
                        }
                    }
                    if (System.currentTimeMillis() - tagCreatedAt > TAG_ROTATE_MS) {
                        ownTag = CryptoBox.randomBytes(8)
                        tagCreatedAt = System.currentTimeMillis()
                    }
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                    // Keep trying: a network change may temporarily break broadcast sends.
                }
            }
        }
    }

    private fun buildBeacon(port: Int): ByteArray {
        val out = ByteBuffer.allocate(13)
        out.put(0xFF.toByte())
        out.put('P'.code.toByte())
        out.put(0x01.toByte())
        out.put(ownTag)
        out.putShort(port.toShort())
        return out.array()
    }

    private fun handleBeacon(data: ByteArray, host: String) {
        if (data.size != 13) return
        if (data[0] != 0xFF.toByte() || data[1] != 'P'.code.toByte() || data[2] != 0x01.toByte()) return
        val tag = data.copyOfRange(3, 11)
        if (tag.contentEquals(ownTag)) return
        val port = ((data[11].toInt() and 0xFF) shl 8) or (data[12].toInt() and 0xFF)
        if (port <= 0) return
        val key = "$host:$port"
        if (links.containsKey(key)) return
        val now = System.currentTimeMillis()
        val previous = recentBeacons[key]
        if (previous != null && now - previous < RECONNECT_COOLDOWN_MS) return
        recentBeacons[key] = now

        val identity = identityProvider() ?: return
        executor.execute {
            try {
                val socket = Socket()
                socket.connect(InetSocketAddress(host, port), 4000)
                socket.soTimeout = 0
                val link = TcpLink(
                    socket = socket,
                    noise = NoiseLink(HandshakeState.INITIATOR, identity.x25519Public, identity.x25519Private),
                    initiator = true
                )
                links[link.key] = link
                link.start()
            } catch (_: Exception) {
                // Unreachable peer (for example a hotspot client that cannot accept
                // inbound connections). Nothing to do; a later beacon retries.
            }
        }
    }

    private inner class TcpLink(
        private val socket: Socket,
        private val noise: NoiseLink,
        private val initiator: Boolean
    ) {
        val key: String = "${socket.inetAddress?.hostAddress ?: "local"}:${socket.port}"
        @Volatile
        var ready: Boolean = false
        @Volatile
        var closed: Boolean = false
        private val reader = FrameReader()
        private val writeLock = Any()

        fun start() {
            executor.execute { readLoop() }
            if (initiator) {
                try {
                    // mlm-chat pairing marker: makes our stream distinguishable from
                    // other protocols that might share port 47732.
                    synchronized(writeLock) {
                        socket.getOutputStream().write(STREAM_MARKER)
                        socket.getOutputStream().flush()
                    }
                    sendFrame(noise.writeHandshakeMessage())
                } catch (_: Exception) {
                    close()
                }
            }
        }

        private fun sendFrame(payload: ByteArray) {
            if (closed) return
            synchronized(writeLock) {
                val out = socket.getOutputStream()
                out.write(FrameReader.frame(payload))
                out.flush()
            }
        }

        fun sendEncrypted(packet: ByteArray) {
            if (!ready || closed) return
            try {
                sendFrame(noise.encrypt(packet))
            } catch (_: Exception) {
                close()
            }
        }

        private fun readLoop() {
            try {
                val input = DataInputStream(socket.getInputStream())
                if (!initiator) {
                    val marker = ByteArray(4)
                    input.readFully(marker)
                    if (!marker.contentEquals(STREAM_MARKER)) {
                        close()
                        return
                    }
                }
                val buf = ByteArray(8192)
                while (!closed) {
                    val read = input.read(buf)
                    if (read < 0) break
                    if (read == 0) continue
                    for (frame in reader.feed(buf.copyOf(read))) {
                        handleFrame(frame)
                        if (closed) return
                    }
                }
            } catch (_: Exception) {
                // Connection closed or malformed data.
            } finally {
                close()
            }
        }

        private fun handleFrame(frame: ByteArray) {
            try {
                if (!noise.isComplete) {
                    noise.readHandshakeMessage(frame)
                    if (noise.wantsWrite) sendFrame(noise.writeHandshakeMessage())
                    if (noise.isComplete) onReady()
                } else {
                    val plain = noise.decrypt(frame)
                    router.onPacketReceived(plain, this@LocalLinkTransport)
                }
            } catch (_: Exception) {
                close()
            }
        }

        private fun onReady() {
            if (ready) return
            ready = true
            for (packet in router.packetsForNewPeer()) sendEncrypted(packet)
        }

        fun close() {
            if (closed) return
            closed = true
            ready = false
            reader.clear()
            noise.destroy()
            if (links[key] === this) links.remove(key)
            runCatching { socket.close() }
        }
    }

    companion object {
        const val PORT = 47732
        const val MULTICAST_GROUP = "239.255.77.77"
        val STREAM_MARKER = byteArrayOf(0xFF.toByte(), 'P'.code.toByte(), 'R'.code.toByte(), '1'.code.toByte())
        private const val RECONNECT_COOLDOWN_MS = 15_000L
        private const val TAG_ROTATE_MS = 5 * 60 * 1000L
    }
}
