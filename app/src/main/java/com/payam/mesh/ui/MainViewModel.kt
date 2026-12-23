package com.payam.mesh.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.payam.mesh.PayamApp
import com.payam.mesh.crypto.Identity
import com.payam.mesh.data.AddContactResult
import com.payam.mesh.data.AppSettings
import com.payam.mesh.data.ContactEntity
import com.payam.mesh.data.ConversationEntity
import com.payam.mesh.data.RelayEntity
import com.payam.mesh.transport.TransportMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Mesh / Tor status shown on the chat list header. */
data class MeshStatus(
    val links: Int = 0,
    val nostrReady: Boolean = false,
    val torOn: Boolean = true
)

/**
 * ViewModel for the chat list, settings, relays and contact management.
 * It only talks to [com.payam.mesh.AppContainer]; no Android View or Activity is referenced.
 */
class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val container = (app as PayamApp).container
    private val repository = container.repository

    private val _identity = MutableStateFlow<Identity?>(container.identity)
    val identity: StateFlow<Identity?> = _identity.asStateFlow()

    private val _status = MutableStateFlow(MeshStatus())
    val status: StateFlow<MeshStatus> = _status.asStateFlow()

    private val _ownLink = MutableStateFlow<String?>(null)
    val ownLink: StateFlow<String?> = _ownLink.asStateFlow()

    /** Deep link delivered by onNewIntent (payam://card/... or payam://join/...). */
    private val _incomingLink = MutableStateFlow<String?>(null)
    val incomingLink: StateFlow<String?> = _incomingLink.asStateFlow()

    val settings: StateFlow<AppSettings> = container.settingsStore.settings
    val conversations: StateFlow<List<ConversationEntity>> =
        repository.conversations.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val contacts: StateFlow<List<ContactEntity>> =
        repository.contacts.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val relays: StateFlow<List<RelayEntity>> =
        repository.relays.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        refreshStatus()
    }

    fun contactFlow(peerId: String) = repository.contact(peerId)

    fun setContactVerified(peerId: String, verified: Boolean) {
        viewModelScope.launch { runCatching { repository.setContactVerified(peerId, verified) } }
    }

    fun refreshStatus() {
        _status.value = MeshStatus(
            links = runCatching { container.meshRouter.activeLinkCount() }.getOrDefault(0),
            nostrReady = runCatching { container.nostrTransport.available() }.getOrDefault(false),
            torOn = settings.value.torEnabled
        )
    }

    /** Builds the signed card link and triggers QR display. Generates a fresh prekey. */
    fun loadOwnLink() {
        viewModelScope.launch {
            _ownLink.value = runCatching { repository.ownCardLink() }.getOrNull()
        }
    }

    fun clearIncomingLink() {
        _incomingLink.value = null
    }

    fun onDeepLink(link: String) {
        _incomingLink.value = link
    }

    fun addContactFromText(text: String, onResult: (AddContactResult) -> Unit) {
        viewModelScope.launch {
            val result = runCatching { repository.addContactFromText(text) }
                .getOrDefault(AddContactResult.Invalid)
            onResult(result)
        }
    }

    fun createGroup(title: String, channel: Boolean, members: List<String>, onDone: (String?) -> Unit) {
        viewModelScope.launch {
            val conversation = runCatching { repository.createGroup(title, channel, members) }.getOrNull()
            onDone(conversation?.id)
        }
    }

    // ---- Settings ----

    fun setTransportMode(mode: TransportMode) {
        container.setTransportMode(mode)
        refreshStatus()
    }

    fun setTorEnabled(enabled: Boolean) {
        container.setTorEnabled(enabled)
        refreshStatus()
    }

    fun setSelfDestruct(seconds: Int) = container.setSelfDestruct(seconds)

    fun setMeshAutoStart(enabled: Boolean) = container.setMeshAutoStart(enabled)

    fun setRamOnly(enabled: Boolean, onDone: () -> Unit = {}) {
        viewModelScope.launch {
            runCatching { container.setRamOnly(enabled) }
            onDone()
        }
    }

    fun renameIdentity(name: String) {
        _identity.value = container.renameIdentity(name) ?: _identity.value
        _ownLink.value = null
    }

    fun addRelay(url: String) {
        viewModelScope.launch { runCatching { repository.addRelay(url) } }
    }

    fun removeRelay(url: String) {
        viewModelScope.launch { runCatching { repository.removeRelay(url) } }
    }

    // ---- Panic wipe ----

    /** Triple tap on the title runs this immediately, without a dialog. */
    fun wipeAll(onWiped: () -> Unit = {}) {
        viewModelScope.launch {
            runCatching { container.wipeAll() }
            _identity.value = container.identity
            _ownLink.value = null
            refreshStatus()
            onWiped()
        }
    }

    fun createNewIdentity() {
        val fresh = runCatching { container.createNewIdentity() }.getOrNull()
        _identity.value = fresh ?: container.identity
        container.startMeshService()
        refreshStatus()
    }

    fun startMesh() {
        container.startMeshService()
        refreshStatus()
    }
}
