package com.payam.mesh.transport.nostr

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Public relay suggestions. Users can edit the list in settings; no relay is trusted. */
object NostrDefaults {
    val RELAYS: List<String> = listOf(
        "wss://relay.damus.io",
        "wss://nos.lol",
        "wss://relay.primal.net",
        "wss://relay.nostr.band",
        "wss://nostr.land",
        "wss://relay.snort.social",
        "wss://nostr.mom"
    )
}

/**
 * Minimal NIP-01 client over WebSocket for public Nostr relays.
 *
 * WHY no relay is trusted: events are signed and verified on arrival; relays only
 * store and forward opaque gift wraps. Publishing goes to several relays so one
 * operator dropping or blocking an event does not break delivery.
 *
 * All sockets are created through the Tor SOCKS proxy while Tor is enabled. When the
 * proxy is unreachable, [httpClient] returns null and every method is a silent no-op,
 * which makes the transport router fall back to the BLE mesh without leaking the IP.
 */
class NostrRelayClient(private val torEnabled: () -> Boolean) {

    private class Conn(val url: String) {
        @Volatile var socket: WebSocket? = null
        @Volatile var open: Boolean = false
        val outbox = ArrayDeque<String>()
        @Volatile var listener: ((NostrEvent) -> Unit)? = null
        @Volatile var filterJson: String? = null
        @Volatile var subscriptionId: String = "payam"
        @Volatile var lastError: String? = null
    }

    private val conns = ConcurrentHashMap<String, Conn>()
    private val clientLock = Any()

    @Volatile
    private var client: OkHttpClient? = null

    /** True when the Tor policy blocks the IP path right now. */
    fun isTorBlocked(): Boolean = torEnabled() && !TorGate.isOrbotAvailable()

    private fun httpClient(): OkHttpClient? {
        if (isTorBlocked()) return null
        client?.let { return it }
        synchronized(clientLock) {
            client?.let { return it }
            val builder = OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .pingInterval(30, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
            if (torEnabled()) {
                // SOCKS5 to Orbot. DNS names are resolved by the proxy when using
                // SOCKS, so relay hostnames do not leak to the local network.
                builder.proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress(TorGate.ORBOT_HOST, TorGate.ORBOT_PORT)))
            }
            val built = builder.build()
            client = built
            return built
        }
    }

    /** Drops the HTTP client and all sockets, e.g. after the Tor toggle changes. */
    fun reset() {
        closeAll()
        synchronized(clientLock) {
            client?.dispatcher?.executorService?.shutdown()
            client?.connectionPool?.evictAll()
            client = null
        }
    }

    fun closeAll() {
        for (conn in conns.values) {
            runCatching { conn.socket?.close(1000, "bye") }
            conn.open = false
            conn.socket = null
        }
        conns.clear()
    }

    /** Subscribes on every relay in [urls] with one NIP-01 filter (JSON string). */
    fun subscribe(
        urls: List<String>,
        subscriptionId: String,
        filterJson: String,
        listener: (NostrEvent) -> Unit
    ) {
        if (httpClient() == null) return
        for (url in urls.distinct().take(MAX_RELAYS)) {
            val conn = conns.getOrPut(url) { Conn(url) }
            conn.listener = listener
            conn.subscriptionId = subscriptionId
            val changed = conn.filterJson != filterJson
            conn.filterJson = filterJson
            if (conn.socket == null) {
                connect(conn)
            } else if (conn.open && changed) {
                sendSubscription(conn)
            }
        }
    }

    /** Publishes a signed event to every relay in [urls]. Returns how many relays accepted it for sending. */
    fun publish(urls: List<String>, event: NostrEvent): Int {
        if (httpClient() == null) return 0
        val message = event.toWireArray().toString()
        var count = 0
        for (url in urls.distinct().take(MAX_RELAYS)) {
            val conn = conns.getOrPut(url) { Conn(url) }
            val socket = conn.socket
            if (conn.open && socket != null) {
                if (runCatching { socket.send(message) }.getOrDefault(false)) count++
            } else {
                synchronized(conn.outbox) {
                    if (conn.outbox.size < MAX_OUTBOX) conn.outbox.add(message)
                }
                if (conn.socket == null) connect(conn)
                count++
            }
        }
        return count
    }

    private fun connect(conn: Conn) {
        val http = httpClient() ?: return
        if (conn.socket != null) return
        val request = try {
            Request.Builder().url(conn.url).build()
        } catch (_: Exception) {
            return
        }
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                conn.socket = webSocket
                conn.open = true
                conn.lastError = null
                sendSubscription(conn)
                val queued = synchronized(conn.outbox) {
                    val copy = conn.outbox.toList()
                    conn.outbox.clear()
                    copy
                }
                queued.forEach { runCatching { webSocket.send(it) } }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val arr = JSONArray(text)
                    when (arr.optString(0)) {
                        "EVENT" -> {
                            val event = arr.optJSONObject(2)?.let { NostrEvent.fromJson(it) } ?: return
                            // Relays are untrusted: verify id and signature before use.
                            if (event.verify()) conn.listener?.invoke(event)
                        }
                        "CLOSED" -> {
                            conn.open = false
                            conn.lastError = arr.optString(2, "closed")
                        }
                        "OK" -> {
                            if (!arr.optBoolean(2, true)) conn.lastError = arr.optString(3, "rejected")
                        }
                        else -> Unit // NOTICE, EOSE, AUTH and unknown messages are ignored.
                    }
                } catch (_: Exception) {
                    // Ignore malformed relay frames.
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                runCatching { webSocket.close(1000, null) }
                conn.open = false
                conn.socket = null
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                conn.open = false
                conn.socket = null
                conn.lastError = t.message
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                conn.open = false
                conn.socket = null
            }
        }
        conn.socket = http.newWebSocket(request, listener)
    }

    private fun sendSubscription(conn: Conn) {
        val socket = conn.socket ?: return
        val filter = conn.filterJson ?: return
        try {
            val message = JSONArray()
                .put("REQ")
                .put(conn.subscriptionId)
                .put(JSONObject(filter))
                .toString()
            socket.send(message)
        } catch (_: Exception) {
            // Will be retried on the next subscribe() call or reconnect.
        }
    }

    companion object {
        const val MAX_RELAYS = 4
        private const val MAX_OUTBOX = 64
    }
}
