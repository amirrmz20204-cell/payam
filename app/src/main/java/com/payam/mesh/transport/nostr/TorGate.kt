package com.payam.mesh.transport.nostr

import java.net.InetSocketAddress
import java.net.Socket

/**
 * Gate for every internet path (Nostr relays).
 *
 * WHY on by default: a phone that connects directly to a relay reveals its IP address
 * and network to the relay operator. Tor (Orbot's SOCKS5 proxy on 127.0.0.1:9050)
 * hides that. When Tor is enabled and Orbot is not reachable, the app does NOT fall
 * back to a direct connection; Nostr is simply unavailable and traffic stays on the
 * BLE / local mesh. Only an explicit user toggle turns Tor off.
 *
 * Orbot is the maintained Android Tor distribution; embedding Arti would add a large
 * native dependency, so the app binds to Orbot's local SOCKS port instead. The README
 * documents this choice.
 */
object TorGate {
    const val ORBOT_HOST = "127.0.0.1"
    const val ORBOT_PORT = 9050

    /** Cheap reachability probe: can we open a TCP connection to the SOCKS port? */
    fun isOrbotAvailable(host: String = ORBOT_HOST, port: Int = ORBOT_PORT, timeoutMs: Int = 800): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }
}
