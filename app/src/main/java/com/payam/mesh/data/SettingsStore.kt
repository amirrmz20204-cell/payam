package com.payam.mesh.data

import android.content.Context
import com.payam.mesh.transport.TransportMode
import com.payam.mesh.transport.nostr.NostrDefaults
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** User settings. No private keys or message content are stored here. */
data class AppSettings(
    val transportMode: TransportMode = TransportMode.AUTO,
    /** Tor is ON by default for every internet path (Nostr). Never disabled silently. */
    val torEnabled: Boolean = true,
    /** When true, message history lives only in RAM and is never written to disk. */
    val ramOnly: Boolean = false,
    /** Default self-destruct timer in seconds for new messages; 0 = off. */
    val selfDestructSeconds: Int = 0,
    /** User-editable public Nostr relay list. */
    val relays: List<String> = NostrDefaults.RELAYS,
    /** Start the BLE / local mesh when the app opens. */
    val meshAutoStart: Boolean = true
)

/**
 * Settings live in plain SharedPreferences on purpose: none of these values is secret,
 * and the panic wipe can erase the whole file in one step. The relay list default is
 * only a suggestion; no relay is privileged or trusted.
 */
class SettingsStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _settings = MutableStateFlow(read())
    val settings: StateFlow<AppSettings> = _settings

    val relays: List<String> get() = _settings.value.relays

    private fun read(): AppSettings {
        val mode = runCatching { TransportMode.valueOf(prefs.getString(KEY_MODE, "AUTO") ?: "AUTO") }
            .getOrDefault(TransportMode.AUTO)
        val relays = prefs.getString(KEY_RELAYS, null)
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?: NostrDefaults.RELAYS
        return AppSettings(
            transportMode = mode,
            torEnabled = prefs.getBoolean(KEY_TOR, true),
            ramOnly = prefs.getBoolean(KEY_RAM_ONLY, false),
            selfDestructSeconds = prefs.getInt(KEY_SELF_DESTRUCT, 0),
            relays = relays,
            meshAutoStart = prefs.getBoolean(KEY_MESH, true)
        )
    }

    private fun update(transform: (AppSettings) -> AppSettings) {
        val next = transform(_settings.value)
        prefs.edit()
            .putString(KEY_MODE, next.transportMode.name)
            .putBoolean(KEY_TOR, next.torEnabled)
            .putBoolean(KEY_RAM_ONLY, next.ramOnly)
            .putInt(KEY_SELF_DESTRUCT, next.selfDestructSeconds)
            .putString(KEY_RELAYS, next.relays.joinToString(","))
            .putBoolean(KEY_MESH, next.meshAutoStart)
            .commit()
        _settings.value = next
    }

    fun setTransportMode(mode: TransportMode) = update { it.copy(transportMode = mode) }
    fun setTorEnabled(enabled: Boolean) = update { it.copy(torEnabled = enabled) }
    fun setRamOnly(enabled: Boolean) = update { it.copy(ramOnly = enabled) }
    fun setSelfDestruct(seconds: Int) = update { it.copy(selfDestructSeconds = seconds.coerceAtLeast(0)) }
    fun setRelays(relays: List<String>) = update {
        it.copy(relays = relays.map { r -> r.trim() }.filter { r -> r.startsWith("wss://") || r.startsWith("ws://") }.distinct())
    }
    fun setMeshAutoStart(enabled: Boolean) = update { it.copy(meshAutoStart = enabled) }

    /** Restores defaults and deletes the settings file. Used by the panic wipe. */
    fun reset() {
        prefs.edit().clear().commit()
        _settings.value = AppSettings()
    }

    companion object {
        const val PREFS_NAME = "payam_settings"
        private const val KEY_MODE = "transport_mode"
        private const val KEY_TOR = "tor_enabled"
        private const val KEY_RAM_ONLY = "ram_only"
        private const val KEY_SELF_DESTRUCT = "self_destruct"
        private const val KEY_RELAYS = "relays"
        private const val KEY_MESH = "mesh_auto_start"
    }
}
