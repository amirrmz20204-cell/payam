package com.payam.mesh

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.content.ContextCompat
import androidx.work.WorkManager
import com.payam.mesh.crypto.Identity
import com.payam.mesh.crypto.IdentityManager
import com.payam.mesh.crypto.PayamSignalStore
import com.payam.mesh.crypto.SecureStore
import com.payam.mesh.crypto.SignalSessionManager
import com.payam.mesh.data.DatabaseFactory
import com.payam.mesh.data.MessageRepository
import com.payam.mesh.data.PayamDatabase
import com.payam.mesh.data.SettingsStore
import com.payam.mesh.service.OutboxWorker
import com.payam.mesh.transport.TransportMode
import com.payam.mesh.transport.TransportRouter
import com.payam.mesh.transport.mesh.BleMeshTransport
import com.payam.mesh.transport.mesh.LocalLinkTransport
import com.payam.mesh.transport.mesh.MeshForegroundService
import com.payam.mesh.transport.mesh.MeshRouter
import com.payam.mesh.transport.nostr.NostrTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.signal.libsignal.protocol.IdentityKeyPair
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manual dependency container for the single-module app.
 *
 * Owns the identity, the Signal session manager, the encrypted database, the mesh
 * router, both transports and the panic wipe. Keeping it in one place makes the wipe
 * path auditable: [wipeAll] stops every component and erases every store in order.
 */
class AppContainer(private val app: Application) {

    val secure = SecureStore(app)
    val settingsStore = SettingsStore(app)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _database = MutableStateFlow<PayamDatabase?>(null)
    val database: StateFlow<PayamDatabase?> = _database

    @Volatile
    var identity: Identity? = null
        private set

    @Volatile
    var signal: SignalSessionManager? = null
        private set

    private var signalStore: PayamSignalStore? = null
    private val meshStarted = AtomicBoolean(false)

    val meshRouter: MeshRouter = MeshRouter(
        scope = scope,
        identityProvider = { identity },
        onEnvelope = { envelope -> repository.onIncomingMeshEnvelope(envelope) }
    )

    val bleTransport: BleMeshTransport = BleMeshTransport(app, { identity }, meshRouter)
    val localTransport: LocalLinkTransport = LocalLinkTransport(app, { identity }, meshRouter)

    val nostrTransport: NostrTransport = NostrTransport(
        identityProvider = { identity },
        relaysProvider = { settingsStore.relays },
        torEnabled = { settingsStore.settings.value.torEnabled },
        networkAvailable = { hasInternet() },
        scope = scope,
        onIncoming = { pubkey, payload -> repository.onIncomingNostr(pubkey, payload) }
    )

    val router: TransportRouter = TransportRouter(
        meshRouter = meshRouter,
        nostrTransport = nostrTransport,
        mode = { settingsStore.settings.value.transportMode },
        queueOutbox = { peerId, payload -> repository.queueOutbox(peerId, payload) }
    )

    val repository: MessageRepository = MessageRepository(
        context = app,
        databaseFlow = _database,
        secure = secure,
        identityProvider = { identity },
        signalProvider = { signal },
        router = router,
        settingsStore = settingsStore,
        onOutboxQueued = { OutboxWorker.schedule(app) },
        onTransportSettingsChanged = {
            nostrTransport.reset()
            if (meshStarted.get()) nostrTransport.start()
        }
    )

    val isMeshRunning: Boolean get() = meshStarted.get()

    init {
        loadIdentity(createIfMissing = true)
        openDatabase()
        scope.launch {
            repository.seedRelaysIfEmpty()
            OutboxWorker.schedule(app)
        }
    }

    private fun loadIdentity(createIfMissing: Boolean) {
        val loaded = if (createIfMissing) IdentityManager.loadOrCreate(secure) else IdentityManager.load(secure)
        identity = loaded
        if (loaded != null) setupSignal(loaded) else {
            signalStore = null
            signal = null
        }
    }

    private fun setupSignal(id: Identity) {
        val pair = runCatching { IdentityKeyPair(id.signalIdentity) }.getOrNull() ?: return
        val store = PayamSignalStore(secure, pair, id.registrationId)
        store.onIdentityReplaced = { peerId ->
            // Identity key changed under an existing conversation: flag it for the UI.
            scope.launch { runCatching { repository.markIdentityChanged(peerId) } }
        }
        signalStore = store
        val manager = SignalSessionManager(store, id)
        manager.ensurePreKeys()
        signal = manager
    }

    private fun openDatabase() {
        runCatching { _database.value?.close() }
        _database.value = DatabaseFactory.open(app, secure, settingsStore.settings.value.ramOnly)
    }

    private fun hasInternet(): Boolean {
        val manager = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    // ---- Mesh lifecycle ----

    /**
     * Starts the BLE and local-Wi-Fi carriers once. Safe to call from both the
     * foreground service and the UI. Does nothing after a panic wipe (no identity).
     */
    fun ensureMeshStarted(scope: CoroutineScope) {
        if (identity == null) return
        if (!meshStarted.compareAndSet(false, true)) return
        if (settingsStore.settings.value.meshAutoStart) {
            runCatching {
                meshRouter.register(bleTransport)
                bleTransport.start()
            }
            runCatching {
                meshRouter.register(localTransport)
                localTransport.start()
            }
            runCatching { nostrTransport.start() }
        }
        scope.launch {
            runCatching { repository.seedRelaysIfEmpty() }
            runCatching { repository.flushOutbox() }
        }
    }

    fun startMeshService() {
        if (identity == null) return
        if (settingsStore.settings.value.meshAutoStart) {
            val intent = Intent(app, MeshForegroundService::class.java)
            val started = runCatching { ContextCompat.startForegroundService(app, intent) }.isSuccess
            if (!started) {
                stopMesh()
            }
        }
        // Start in-process as well; this also covers devices where the foreground
        // service type cannot start (for example before Bluetooth permission is given).
        ensureMeshStarted(scope)
    }

    fun stopMesh() {
        if (!meshStarted.compareAndSet(true, false)) return
        runCatching { meshRouter.unregister(bleTransport) }
        runCatching { meshRouter.unregister(localTransport) }
        runCatching { bleTransport.stop() }
        runCatching { localTransport.stop() }
        runCatching { nostrTransport.stop() }
        meshRouter.clearState()
    }

    // ---- Settings that touch transports ----

    fun setTransportMode(mode: TransportMode) {
        settingsStore.setTransportMode(mode)
        if (meshStarted.get()) nostrTransport.start()
    }

    fun setTorEnabled(enabled: Boolean) {
        settingsStore.setTorEnabled(enabled)
        // Rebuild sockets so a change from direct to Tor (or back) takes effect and
        // direct sockets never stay open while Tor is supposed to be on.
        nostrTransport.reset()
        if (meshStarted.get() && enabled) nostrTransport.start()
    }

    fun setSelfDestruct(seconds: Int) = settingsStore.setSelfDestruct(seconds)

    fun setMeshAutoStart(enabled: Boolean) {
        settingsStore.setMeshAutoStart(enabled)
        if (!enabled) stopMesh() else if (identity != null) startMeshService()
    }

    /**
     * Switches between the SQLCipher database and a RAM-only database.
     * Enabling RAM-only deletes on-disk history first, so "never written to disk" is true
     * from that moment on. Signal sessions and identity stay in the sealed Keystore store.
     */
    suspend fun setRamOnly(enabled: Boolean) {
        if (settingsStore.settings.value.ramOnly == enabled) return
        withContext(Dispatchers.IO) {
            settingsStore.setRamOnly(enabled)
            runCatching { _database.value?.close() }
            _database.value = null
            if (enabled) DatabaseFactory.deleteFiles(app)
            _database.value = DatabaseFactory.open(app, secure, enabled)
        }
        runCatching { repository.seedRelaysIfEmpty() }
        repository.clearCaches()
    }

    fun renameIdentity(newName: String): Identity? {
        val current = identity ?: return null
        val trimmed = newName.trim().take(32)
        if (trimmed.isEmpty()) return current
        val updated = current.copy(name = trimmed)
        IdentityManager.save(secure, updated)
        identity = updated
        return updated
    }

    // ---- Panic wipe ----

    /**
     * Emergency wipe. Stops the mesh, cancels workers, zeroises keys in memory, deletes
     * the SQLCipher database and its WAL files, encrypted attachments, the sealed
     * Keystore records, the Keystore key itself, settings and relay list. Then opens a
     * fresh empty database and leaves the app on the "identity erased" screen.
     *
     * Order matters: transports are stopped first so no callback can write new data
     * into a store that is being erased.
     */
    suspend fun wipeAll() {
        runCatching { app.stopService(Intent(app, MeshForegroundService::class.java)) }
        stopMesh()
        runCatching { nostrTransport.reset() }
        runCatching { WorkManager.getInstance(app).cancelAllWorkByTag(OutboxWorker.TAG) }
        runCatching { WorkManager.getInstance(app).cancelUniqueWork(OutboxWorker.UNIQUE_NAME) }

        withContext(Dispatchers.IO) {
            // 1. Close and delete the message database (plus WAL/SHM side files).
            runCatching { _database.value?.close() }
            _database.value = null
            DatabaseFactory.deleteFiles(app)

            // 2. Delete encrypted attachments and temporary files.
            repository.deleteAllAttachments()
            runCatching { app.cacheDir.listFiles()?.forEach { it.deleteRecursively() } }

            // 3. Zeroise in-memory key material.
            signalStore?.onIdentityReplaced = null
            signalStore?.clear()
            signalStore = null
            runCatching { signal?.wipe() }
            signal = null
            identity?.wipe()
            identity = null

            // 4. Delete sealed records, the Keystore-wrapped master secret, the Keystore
            //    key, the SQLCipher passphrase, settings and the relay list.
            IdentityManager.delete(secure)
            secure.wipe()
            settingsStore.reset()
            repository.clearCaches()
            meshRouter.clearState()

            // 5. Fresh, empty database so the app remains usable after the wipe.
            _database.value = DatabaseFactory.open(app, secure, false)
        }
        runCatching { repository.seedRelaysIfEmpty() }
    }

    /** Creates a brand-new identity after a wipe or on explicit user request. */
    fun createNewIdentity(): Identity {
        val fresh = IdentityManager.generate()
        IdentityManager.save(secure, fresh)
        identity = fresh
        setupSignal(fresh)
        scope.launch { runCatching { repository.seedRelaysIfEmpty() } }
        if (settingsStore.settings.value.meshAutoStart) ensureMeshStarted(scope)
        return fresh
    }
}
