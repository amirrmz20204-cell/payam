package com.payam.mesh.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.payam.mesh.PayamApp
import com.payam.mesh.data.ContactEntity
import com.payam.mesh.data.ConversationEntity
import com.payam.mesh.data.MessageEntity
import com.payam.mesh.data.OutgoingAttachment
import com.payam.mesh.model.InviteLink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** ViewModel for one conversation: message list, sending, attachments and group admin actions. */
class ChatViewModel(app: Application, val conversationId: String) : AndroidViewModel(app) {

    private val container = (app as PayamApp).container
    private val repository = container.repository

    val conversation: StateFlow<ConversationEntity?> =
        repository.conversation(conversationId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val messages: StateFlow<List<MessageEntity>> =
        repository.messages(conversationId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val contacts: StateFlow<List<ContactEntity>> =
        repository.contacts.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Local peer id, used to label "you" in member lists and to check admin rights. */
    val ownPeerId: String? get() = container.identity?.peerId

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _inviteLink = MutableStateFlow<String?>(null)
    val inviteLink: StateFlow<String?> = _inviteLink.asStateFlow()

    fun clearError() {
        _error.value = null
    }

    fun markRead() {
        viewModelScope.launch { runCatching { repository.markRead(conversationId) } }
    }

    fun sendText(text: String) {
        viewModelScope.launch {
            val ok = runCatching { repository.sendText(conversationId, text) }.getOrDefault(false)
            if (!ok) _error.value = "پیام فرستاده نشد."
        }
    }

    /** Reads a picked photo or file, then encrypts and sends it inline. */
    fun sendAttachment(uri: Uri, kind: String) {
        viewModelScope.launch {
            val bytes = repository.readUriBytes(uri)
            if (bytes == null) {
                _error.value = "حجم فایل بیش از ۴۰ کیلوبایت است یا فایل خوانده نشد."
                return@launch
            }
            val resolver = getApplication<Application>().contentResolver
            val mime = resolver.getType(uri) ?: if (kind == "image") "image/*" else "application/octet-stream"
            val name = displayName(uri) ?: if (kind == "image") "عکس" else "فایل"
            val ok = runCatching {
                repository.sendText(
                    conversationId = conversationId,
                    text = name,
                    kind = kind,
                    attachment = OutgoingAttachment(bytes, mime, name)
                )
            }.getOrDefault(false)
            if (!ok) _error.value = "پیوست فرستاده نشد."
        }
    }

    fun sendVoice(bytes: ByteArray, durationMs: Long) {
        viewModelScope.launch {
            val ok = runCatching {
                repository.sendText(
                    conversationId = conversationId,
                    text = "",
                    kind = "voice",
                    attachment = OutgoingAttachment(bytes, "audio/mp4", "voice.m4a"),
                    durationMs = durationMs
                )
            }.getOrDefault(false)
            if (!ok) _error.value = "پیام صوتی فرستاده نشد."
        }
    }

    suspend fun attachmentBytes(attachmentId: String): ByteArray? = repository.readAttachment(attachmentId)

    fun setAdmin(peerId: String, admin: Boolean) {
        viewModelScope.launch {
            val ok = runCatching { repository.setAdmin(conversationId, peerId, admin) }.getOrDefault(false)
            if (!ok) _error.value = "تغییر مدیر انجام نشد."
        }
    }

    /** Builds a payam://join/<token> link for the current group/channel (admins only). */
    fun loadInviteLink() {
        viewModelScope.launch {
            val conv = conversation.value ?: return@launch
            val card = repository.ownCard() ?: return@launch
            val token = conv.inviteToken ?: return@launch
            val gid = conv.id.removePrefix("group_")
            _inviteLink.value = InviteLink(
                groupId = gid,
                token = token,
                name = conv.title,
                isChannel = conv.type == "channel",
                inviter = card
            ).toLink()
        }
    }

    private fun displayName(uri: Uri): String? {
        return runCatching {
            getApplication<Application>().contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()
    }
}
