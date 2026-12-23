package com.payam.mesh.transport.mesh

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import com.payam.mesh.crypto.CryptoBox
import com.payam.mesh.crypto.Identity
import com.southernstorm.noise.protocol.HandshakeState
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bluetooth Low Energy mesh link built directly on the Android BLE APIs.
 *
 * No Google Nearby Connections or Play Services: every phone advertises a GATT
 * service, scans for the same service, opens a GATT link, and runs Noise XX over it.
 * Each side then exchanges mesh packets (see [MeshRouter]) over the encrypted link.
 *
 * Service and characteristic UUIDs are the ones used by mlm-chat's phase 8 proposal
 * (mlmvn_android), so BLE advertisements from both projects are recognisable to
 * scanners and a future bridge can be written against the same profile.
 *
 * WHY rotating advertisement tag: the service UUID is fixed so peers can find each
 * other, but the scan-response tag changes every 10 minutes and is an HMAC of a
 * device secret. An observer sees "a Payam phone is nearby" but cannot follow one
 * person over time by their Bluetooth advertisement.
 */
@SuppressLint("MissingPermission")
class BleMeshTransport(
    context: Context,
    private val identityProvider: () -> Identity?,
    private val router: MeshRouter
) : MeshCarrier {

    override val carrierName: String = "ble"

    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val handler = Handler(Looper.getMainLooper())
    private val links = ConcurrentHashMap<String, Link>()
    private val recentFailures = ConcurrentHashMap<String, Long>()
    private val scanning = AtomicBoolean(false)

    @Volatile
    private var running = false
    private var server: BluetoothGattServer? = null
    private var serverTx: BluetoothGattCharacteristic? = null
    private var serverRx: BluetoothGattCharacteristic? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null

    private val adapter: BluetoothAdapter?
        get() = manager?.adapter

    private val scanRestart = Runnable {
        if (running) restartScan()
    }

    /** Returns true when this device has the runtime permissions BLE needs. */
    fun hasPermissions(): Boolean {
        val required = if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.BLUETOOTH, Manifest.permission.BLUETOOTH_ADMIN)
        }
        return required.all { appContext.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    fun isSupported(): Boolean = adapter != null

    fun start() {
        if (running) return
        val adapter = adapter ?: return
        if (!hasPermissions() || !adapter.isEnabled) return
        running = true
        runCatching { startGattServer() }
        runCatching { startAdvertising() }
        startScan()
    }

    fun stop() {
        running = false
        handler.removeCallbacksAndMessages(null)
        runCatching { scanner?.stopScan(scanCallback) }
        scanning.set(false)
        runCatching { advertiser?.stopAdvertising(advertiseCallback) }
        links.values.toList().forEach { it.close() }
        links.clear()
        runCatching { server?.clearServices() }
        runCatching { server?.close() }
        server = null
        serverTx = null
        serverRx = null
        scanner = null
        advertiser = null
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

    // ---- GATT server (we are the peripheral) ----

    private fun startGattServer() {
        val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        serverRx = BluetoothGattCharacteristic(
            RX_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        serverTx = BluetoothGattCharacteristic(
            TX_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        )
        serverTx?.addDescriptor(
            BluetoothGattDescriptor(
                CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
            )
        )
        service.addCharacteristic(serverRx)
        service.addCharacteristic(serverTx)
        val gattServer = manager?.openGattServer(appContext, serverCallback) ?: return
        gattServer.addService(service)
        server = gattServer
    }

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState != BluetoothProfile.STATE_CONNECTED) {
                links.remove(device.address)?.close()
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            links[device.address]?.mtu = maxOf(23, mtu)
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            if (characteristic.uuid != RX_CHAR_UUID) {
                if (responseNeeded) runCatching { server?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null) }
                return
            }
            val data = value ?: ByteArray(0)
            if (responseNeeded) {
                runCatching { server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, data) }
            }
            if (preparedWrite) return // long writes are not used; packets are fragmented by the link layer.
            var link = links[device.address]
            if (link == null) {
                val identity = identityProvider() ?: return
                link = Link(
                    address = device.address,
                    device = device,
                    noise = NoiseLink(HandshakeState.RESPONDER, identity.x25519Public, identity.x25519Private),
                    central = false
                )
                link.tx = serverTx
                link.rx = serverRx
                links[device.address] = link
            }
            link.onBytes(data)
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor
        ) {
            runCatching { server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            if (responseNeeded) runCatching { server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value) }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            links[device.address]?.let { link ->
                link.writing = false
                link.pump()
            }
        }
    }

    // ---- Advertising ----

    private fun startAdvertising() {
        val adapter = adapter ?: return
        if (!adapter.isEnabled) return
        advertiser = adapter.bluetoothLeAdvertiser ?: return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .setIncludeDeviceName(false)
            .build()
        val scanResponse = AdvertiseData.Builder().apply {
            identityProvider()?.let { addServiceData(ParcelUuid(SERVICE_UUID), rotatingTag(it)) }
        }.build()
        runCatching { advertiser?.startAdvertising(settings, data, scanResponse, advertiseCallback) }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) {
            // Advertising can fail when another app holds the advertiser. Scanning and
            // local Wi-Fi links keep working; retry after a short pause.
            handler.removeCallbacks(scanRestart)
            handler.postDelayed(scanRestart, 30_000)
        }
    }

    private fun rotatingTag(identity: Identity): ByteArray {
        // 8-byte tag = HMAC-SHA256(tag secret, "payam/ble/1" || period), period = 10 min.
        val secret = CryptoBox.sha256("payam/ble-tag/1".toByteArray(Charsets.UTF_8), identity.x25519Private)
        val period = (System.currentTimeMillis() / 1000 / 600).toInt()
        val periodBytes = ByteBuffer.allocate(4).putInt(period).array()
        return CryptoBox.hmacSha256(secret, "payam/ble/1".toByteArray(Charsets.UTF_8) + periodBytes).copyOf(8)
    }

    // ---- Scanning and GATT client ----

    private fun startScan() {
        if (!running || !scanning.compareAndSet(false, true)) return
        val adapter = adapter ?: run { scanning.set(false); return }
        val bleScanner = adapter.bluetoothLeScanner
        if (bleScanner == null) {
            scanning.set(false)
            return
        }
        scanner = bleScanner
        val filters = listOf(
            ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()
        )
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
            .build()
        try {
            bleScanner.startScan(filters, settings, scanCallback)
        } catch (_: Exception) {
            scanning.set(false)
        }
    }

    private fun restartScan() {
        if (!running) return
        runCatching { scanner?.stopScan(scanCallback) }
        scanning.set(false)
        startScan()
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!running) return
            val device = result.device ?: return
            val address = device.address ?: return
            if (links.containsKey(address)) return
            if (links.size >= MAX_LINKS) return
            val now = System.currentTimeMillis()
            val failedAt = recentFailures[address]
            if (failedAt != null && now - failedAt < FAILURE_COOLDOWN_MS) return
            val identity = identityProvider() ?: return
            if (!hasPermissions()) return
            val link = Link(
                address = address,
                device = device,
                noise = NoiseLink(HandshakeState.INITIATOR, identity.x25519Public, identity.x25519Private),
                central = true
            )
            links[address] = link
            val gatt = try {
                device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            } catch (_: Exception) {
                null
            }
            if (gatt == null) {
                links.remove(address)
                recentFailures[address] = now
            } else {
                link.gatt = gatt
                // If the connection never becomes ready, drop the link and cool down.
                handler.postDelayed({
                    if (link.gatt != null && !link.ready && !link.closed) {
                        recentFailures[address] = System.currentTimeMillis()
                        link.close()
                    }
                }, CONNECT_TIMEOUT_MS)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning.set(false)
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            val link = links[gatt.device.address] ?: return
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                runCatching { gatt.discoverServices() }
            } else {
                if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    recentFailures[gatt.device.address] = System.currentTimeMillis()
                }
                link.close()
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val link = links[gatt.device.address] ?: return
            val service = gatt.getService(SERVICE_UUID) ?: run { link.close(); return }
            val rx = service.getCharacteristic(RX_CHAR_UUID) ?: run { link.close(); return }
            val tx = service.getCharacteristic(TX_CHAR_UUID) ?: run { link.close(); return }
            link.rx = rx
            link.tx = tx
            // Ask for a larger MTU so fewer BLE writes are needed per Noise message.
            val requested = runCatching { gatt.requestMtu(517) }.getOrDefault(false)
            if (!requested) enableNotifications(link)
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            val link = links[gatt.device.address] ?: return
            link.mtu = maxOf(23, mtu)
            enableNotifications(link)
        }

        private fun enableNotifications(link: Link) {
            val gatt = link.gatt ?: return
            val tx = link.tx ?: return
            runCatching { gatt.setCharacteristicNotification(tx, true) }
            val cccd = tx.getDescriptor(CCCD_UUID)
            if (cccd == null) {
                startInitiatorHandshake(link)
                return
            }
            val started = try {
                if (Build.VERSION.SDK_INT >= 33) {
                    gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    gatt.writeDescriptor(cccd)
                }
            } catch (_: Exception) {
                false
            }
            if (!started) startInitiatorHandshake(link)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid != CCCD_UUID) return
            links[gatt.device.address]?.let { startInitiatorHandshake(it) }
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            val link = links[gatt.device.address] ?: return
            link.writing = false
            link.pump()
        }

        @Deprecated("Used on Android 12 and older for notifications.")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: return
            links[gatt.device.address]?.onBytes(value)
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            links[gatt.device.address]?.onBytes(value)
        }
    }

    private fun startInitiatorHandshake(link: Link) {
        if (link.closed || link.ready || link.handshakeStarted) return
        link.handshakeStarted = true
        try {
            val msg1 = link.noise.writeHandshakeMessage()
            link.sendRawFrame(msg1)
        } catch (_: Exception) {
            link.close()
        }
    }

    // ---- One BLE connection ----

    private inner class Link(
        val address: String,
        val device: BluetoothDevice,
        val noise: NoiseLink,
        val central: Boolean
    ) {
        var gatt: BluetoothGatt? = null
        var tx: BluetoothGattCharacteristic? = null
        var rx: BluetoothGattCharacteristic? = null
        var mtu: Int = 23
        var ready: Boolean = false
        var closed: Boolean = false
        var handshakeStarted: Boolean = false
        var writing: Boolean = false
        private val reader = FrameReader()
        private val writeQueue = ArrayDeque<ByteArray>()

        @Synchronized
        fun onBytes(data: ByteArray) {
            if (closed) return
            for (frame in reader.feed(data)) {
                if (closed) return
                try {
                    if (!noise.isComplete) {
                        noise.readHandshakeMessage(frame)
                        if (noise.wantsWrite) sendRawFrame(noise.writeHandshakeMessage())
                        if (noise.isComplete) onReady()
                    } else {
                        val plain = noise.decrypt(frame)
                        router.onPacketReceived(plain, this@BleMeshTransport)
                    }
                } catch (_: Exception) {
                    // A failed Noise authentication or malformed frame closes the link.
                    close()
                    return
                }
            }
        }

        private fun onReady() {
            if (ready) return
            ready = true
            // Hand stored envelopes to the new peer for delay-tolerant relay.
            for (packet in router.packetsForNewPeer()) sendEncrypted(packet)
        }

        fun sendEncrypted(packet: ByteArray) {
            if (!ready || closed) return
            try {
                sendRawFrame(noise.encrypt(packet))
            } catch (_: Exception) {
                close()
            }
        }

        @Synchronized
        fun sendRawFrame(frame: ByteArray) {
            if (closed) return
            val chunkSize = maxOf(20, mtu - 3)
            val framed = FrameReader.frame(frame)
            var offset = 0
            while (offset < framed.size) {
                val end = minOf(framed.size, offset + chunkSize)
                writeQueue.add(framed.copyOfRange(offset, end))
                offset = end
            }
            pump()
        }

        @Synchronized
        fun pump() {
            if (closed || writing) return
            val chunk = writeQueue.removeFirstOrNull() ?: return
            writing = true
            val ok = try {
                if (central) {
                    val g = gatt
                    val characteristic = rx
                    if (g == null || characteristic == null) {
                        false
                    } else if (Build.VERSION.SDK_INT >= 33) {
                        g.writeCharacteristic(characteristic, chunk, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothGatt.GATT_SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        characteristic.value = chunk
                        @Suppress("DEPRECATION")
                        g.writeCharacteristic(characteristic)
                    }
                } else {
                    val s = server
                    val characteristic = tx
                    if (s == null || characteristic == null) {
                        false
                    } else if (Build.VERSION.SDK_INT >= 33) {
                        s.notifyCharacteristicChanged(device, characteristic, false, chunk) == BluetoothGatt.GATT_SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        characteristic.value = chunk
                        @Suppress("DEPRECATION")
                        s.notifyCharacteristicChanged(device, characteristic, false)
                    }
                }
            } catch (_: Exception) {
                false
            }
            if (!ok) {
                writing = false
                close()
            }
        }

        fun close() {
            if (closed) return
            closed = true
            ready = false
            reader.clear()
            writeQueue.clear()
            noise.destroy()
            if (links[address] === this) links.remove(address)
            if (central) {
                runCatching { gatt?.disconnect() }
                runCatching { gatt?.close() }
            } else {
                runCatching { server?.cancelConnection(device) }
            }
            gatt = null
            // Resume scanning shortly so another peer can connect.
            handler.removeCallbacks(scanRestart)
            handler.postDelayed(scanRestart, 2_000)
        }
    }

    companion object {
        /** GATT profile from mlm-chat phase 8 (mlmvn_android SPEC section 16). */
        val SERVICE_UUID: UUID = UUID.fromString("bbfbe4da-bad5-4b6d-986a-3d77a5519a62")
        val RX_CHAR_UUID: UUID = UUID.fromString("bbfbe4da-bad5-4b6d-986a-3d77a5519a63")
        val TX_CHAR_UUID: UUID = UUID.fromString("bbfbe4da-bad5-4b6d-986a-3d77a5519a64")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val MAX_LINKS = 4
        private const val CONNECT_TIMEOUT_MS = 20_000L
        private const val FAILURE_COOLDOWN_MS = 15_000L
    }
}
