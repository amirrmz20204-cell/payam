package com.payam.mesh.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.payam.mesh.data.ConversationEntity
import com.payam.mesh.data.MessageEntity
import com.payam.mesh.ui.theme.PayamBlue
import com.payam.mesh.ui.theme.PayamBlueDark
import com.payam.mesh.ui.theme.PayamOwnBubble
import com.payam.mesh.ui.theme.PayamOtherBubble
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Keeps one MediaPlayer alive at a time while a voice note plays. */
private object VoicePlayback {
    private var player: MediaPlayer? = null

    fun play(context: Context, file: File) {
        runCatching { player?.release() }
        val mp = MediaPlayer()
        mp.setDataSource(file.absolutePath)
        mp.setOnCompletionListener {
            runCatching { it.release() }
            file.delete()
            if (player === it) player = null
        }
        mp.prepare()
        mp.start()
        player = mp
    }

    fun stop() {
        runCatching { player?.release() }
        player = null
    }
}

/**
 * Conversation screen. Bubbles show text, photos, files or voice notes. All content is
 * decrypted in memory from the encrypted database / attachment store for display.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    viewModel: ChatViewModel,
    onBack: () -> Unit,
    onOpenFingerprint: (String) -> Unit
) {
    val conversation by viewModel.conversation.collectAsStateWithLifecycle()
    val messages by viewModel.messages.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val inviteLink by viewModel.inviteLink.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val listState = rememberLazyListState()

    var input by remember { mutableStateOf("") }
    var showInfo by remember { mutableStateOf(false) }
    var showAttach by remember { mutableStateOf(false) }
    val recordingState = remember { mutableStateOf<MediaRecorder?>(null) }
    val voiceFileState = remember { mutableStateOf<File?>(null) }
    val recordStartedAt = remember { mutableStateOf(0L) }

    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) viewModel.sendAttachment(uri, "image")
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) viewModel.sendAttachment(uri, "file")
    }

    fun beginRecording() {
        val file = File(context.cacheDir, "voice_${System.currentTimeMillis()}.m4a")
        try {
            val recorder = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else {
                @Suppress("DEPRECATION") MediaRecorder()
            }
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setOutputFile(file.absolutePath)
            recorder.prepare()
            recorder.start()
            recordingState.value = recorder
            voiceFileState.value = file
            recordStartedAt.value = System.currentTimeMillis()
        } catch (_: Exception) {
            Toast.makeText(context, "ضبط صدا شروع نشد.", Toast.LENGTH_SHORT).show()
        }
    }

    fun finishRecording() {
        val recorder = recordingState.value ?: return
        recordingState.value = null
        runCatching { recorder.stop() }
        runCatching { recorder.release() }
        val file = voiceFileState.value
        val duration = System.currentTimeMillis() - recordStartedAt.value
        if (file != null && file.exists() && duration > 400L) {
            val bytes = runCatching { file.readBytes() }.getOrNull()
            file.delete()
            if (bytes != null && bytes.isNotEmpty()) {
                if (bytes.size > 40 * 1024) {
                    Toast.makeText(context, "پیام صوتی بیش از ۴۰ کیلوبایت شد.", Toast.LENGTH_SHORT).show()
                } else {
                    viewModel.sendVoice(bytes, duration)
                }
            }
        }
    }

    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) beginRecording() else Toast.makeText(context, "برای ضبط صدا اجازه لازم است.", Toast.LENGTH_SHORT).show()
    }

    LaunchedEffect(conversation?.id) {
        if (conversation != null) viewModel.markRead()
    }
    LaunchedEffect(messages.size, conversation?.id) {
        if (messages.isNotEmpty()) runCatching { listState.animateScrollToItem(messages.size - 1) }
    }
    LaunchedEffect(error) {
        error?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            viewModel.clearError()
        }
    }
    LaunchedEffect(showInfo) {
        if (showInfo && inviteLink == null) viewModel.loadInviteLink()
    }

    val conv = conversation
    val ownId = viewModel.ownPeerId
    val canPost = conv != null && (conv.type != "channel" || (ownId != null && ownId in conv.adminList()))

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = PayamBlue,
                    titleContentColor = Color.White,
                    navigationIconContentColor = Color.White,
                    actionIconContentColor = Color.White
                ),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "بازگشت")
                    }
                },
                title = {
                    Column {
                        Text(conv?.title ?: "گفت‌گو", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        val subtitle = when (conv?.type) {
                            "group" -> "گروه · ${conv?.memberList()?.size ?: 0} عضو"
                            "channel" -> "کانال · ${conv?.memberList()?.size ?: 0} عضو"
                            else -> "چت امن سرتاسری"
                        }
                        Text(subtitle, fontSize = 11.sp, color = Color.White.copy(alpha = 0.85f))
                    }
                },
                actions = {
                    if (conv != null) {
                        IconButton(onClick = {
                            if (conv.type == "direct" && conv.peerId != null) onOpenFingerprint(conv.peerId) else showInfo = true
                        }) {
                            Icon(Icons.Default.Info, contentDescription = "اطلاعات")
                        }
                    }
                }
            )
        },
        bottomBar = {
            Surface(color = Color.White, tonalElevation = 2.dp) {
                if (!canPost) {
                    Box(
                        modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(14.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            "فقط مدیران می‌توانند در این کانال پیام بفرستند.",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .imePadding()
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.Bottom
                    ) {
                        TextButton(onClick = { showAttach = true }, contentPadding = PaddingValues(horizontal = 6.dp)) {
                            Text("پیوست")
                        }
                        OutlinedTextField(
                            value = input,
                            onValueChange = { input = it.take(4000) },
                            modifier = Modifier.weight(1f).heightIn(max = 120.dp),
                            placeholder = { Text("پیام...") },
                            maxLines = 5,
                            shape = RoundedCornerShape(20.dp)
                        )
                        TextButton(onClick = {
                            if (recordingState.value != null) {
                                finishRecording()
                            } else if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                beginRecording()
                            } else {
                                micPermission.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        }) {
                            Text(
                                if (recordingState.value != null) "توقف" else "صدا",
                                color = if (recordingState.value != null) MaterialTheme.colorScheme.error else PayamBlue
                            )
                        }
                        IconButton(
                            onClick = {
                                val text = input.trim()
                                if (text.isNotEmpty()) {
                                    viewModel.sendText(text)
                                    input = ""
                                }
                            },
                            enabled = input.isNotBlank()
                        ) {
                            Icon(
                                Icons.Default.Send,
                                contentDescription = "ارسال",
                                tint = if (input.isNotBlank()) PayamBlue else Color.Gray
                            )
                        }
                    }
                }
            }
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                items(messages, key = { it.id }) { message ->
                    MessageBubble(
                        message = message,
                        showSender = conv?.type != "direct" && !message.outgoing,
                        viewModel = viewModel
                    )
                }
            }
        }
    }

    if (showAttach) {
        AlertDialog(
            onDismissRequest = { showAttach = false },
            title = { Text("افزودن پیوست") },
            text = {
                Column {
                    Text("حجم هر پیوست حداکثر ۴۰ کیلوبایت است و رمزنگاری‌شده ذخیره می‌شود.")
                    Spacer(Modifier.width(4.dp))
                    TextButton(onClick = {
                        showAttach = false
                        photoPicker.launch("image/*")
                    }) { Text("عکس") }
                    TextButton(onClick = {
                        showAttach = false
                        filePicker.launch(arrayOf("*/*"))
                    }) { Text("فایل") }
                }
            },
            confirmButton = {
                TextButton(onClick = { showAttach = false }) { Text("بستن") }
            }
        )
    }

    if (showInfo && conv != null) {
        GroupInfoDialog(
            conversation = conv,
            contacts = contacts,
            ownPeerId = ownId,
            inviteLink = inviteLink,
            onLoadInvite = { viewModel.loadInviteLink() },
            onSetAdmin = { peerId, admin -> viewModel.setAdmin(peerId, admin) },
            onDismiss = { showInfo = false }
        )
    }
}

@Composable
private fun GroupInfoDialog(
    conversation: ConversationEntity,
    contacts: List<com.payam.mesh.data.ContactEntity>,
    ownPeerId: String?,
    inviteLink: String?,
    onLoadInvite: () -> Unit,
    onSetAdmin: (String, Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(conversation.title) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(if (conversation.type == "channel") "کانال" else "گروه", fontWeight = FontWeight.Bold)
                Text("اعضا: ${conversation.memberList().size}")
                Spacer(Modifier.width(4.dp))
                conversation.memberList().forEach { member ->
                    val contact = contacts.firstOrNull { it.peerId == member }
                    val name = if (member == ownPeerId) "شما" else contact?.name ?: member.take(8)
                    val isAdmin = member in conversation.adminList()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            name + if (isAdmin) " (مدیر)" else "",
                            modifier = Modifier.weight(1f),
                            fontSize = 13.sp
                        )
                        if (contact != null && member != ownPeerId) {
                            Checkbox(checked = isAdmin, onCheckedChange = { checked -> onSetAdmin(member, checked) })
                        }
                    }
                }
                if (conversation.inviteToken != null) {
                    Spacer(Modifier.width(4.dp))
                    Text("پیوند دعوت:", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    if (inviteLink != null) {
                        SelectionContainer {
                            Text(inviteLink, fontSize = 11.sp)
                        }
                        TextButton(onClick = { copyToClipboard(context, inviteLink) }) { Text("رونوشت پیوند") }
                    } else {
                        TextButton(onClick = onLoadInvite) { Text("ساخت پیوند دعوت") }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("بستن") }
        }
    )
}

@Composable
private fun MessageBubble(message: MessageEntity, showSender: Boolean, viewModel: ChatViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val own = message.outgoing
    Row(
        modifier = Modifier.fillMaxWidth(),
        // RTL mirrors the chat: our bubbles sit on the left, incoming on the right.
        horizontalArrangement = if (own) Arrangement.End else Arrangement.Start
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 300.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(if (own) PayamOwnBubble else PayamOtherBubble)
                .padding(horizontal = 10.dp, vertical = 6.dp)
        ) {
            if (showSender) {
                Text(message.senderName, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = PayamBlueDark)
            }
            when (message.type) {
                "image" -> {
                    AttachmentImage(message = message, viewModel = viewModel)
                    if (message.body.isNotBlank() && message.body != "عکس") {
                        Text(message.body, fontSize = 14.sp)
                    }
                }
                "file" -> Text("فایل: ${message.body}", fontSize = 14.sp)
                "voice" -> Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = { playVoice(context, message, viewModel, scope) },
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = "پخش")
                    }
                    Text("پیام صوتی ${formatSeconds(message.durationMs)}", fontSize = 14.sp)
                }
                else -> Text(message.body, fontSize = 15.sp)
            }
            Row(modifier = Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                if (own && message.route != null) {
                    Text(
                        if (message.route == "mesh") "مش" else "نوستر",
                        fontSize = 10.sp,
                        color = Color(0xFF6B7280)
                    )
                    Spacer(Modifier.width(4.dp))
                }
                Text(formatTime(message.timestamp), fontSize = 10.sp, color = Color(0xFF6B7280))
                if (own) {
                    val mark = when (message.status) {
                        "sent" -> "✓"
                        "delivered", "read" -> "✓✓"
                        "queued" -> "…"
                        else -> "!"
                    }
                    Text(
                        " $mark",
                        fontSize = 11.sp,
                        color = if (message.status == "delivered" || message.status == "read") PayamBlue else Color(0xFF6B7280)
                    )
                }
            }
        }
    }
}

@Composable
private fun AttachmentImage(message: MessageEntity, viewModel: ChatViewModel) {
    val attachmentId = message.attachmentId
    if (attachmentId == null) {
        Box(
            modifier = Modifier.size(180.dp, 100.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xFFE5E7EB)),
            contentAlignment = Alignment.Center
        ) { Text("عکس در دسترس نیست", fontSize = 12.sp) }
        return
    }
    val bitmap by produceState<ImageBitmap?>(initialValue = null, attachmentId) {
        val bytes = viewModel.attachmentBytes(attachmentId)
        value = bytes?.let { runCatching { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }.getOrNull() }
    }
    val image = bitmap
    if (image != null) {
        Image(
            bitmap = image,
            contentDescription = "عکس",
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(200.dp).clip(RoundedCornerShape(8.dp))
        )
    } else {
        Box(
            modifier = Modifier.size(200.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xFFE5E7EB)),
            contentAlignment = Alignment.Center
        ) { Text("در حال باز کردن عکس...", fontSize = 12.sp) }
    }
}

/** Decrypts a voice note to a temporary cache file and plays it. */
private fun playVoice(context: Context, message: MessageEntity, viewModel: ChatViewModel, scope: CoroutineScope) {
    val attachmentId = message.attachmentId ?: return
    scope.launch {
        val bytes = viewModel.attachmentBytes(attachmentId) ?: return@launch
        val file = withContext(Dispatchers.IO) {
            val out = File(context.cacheDir, "voice_play_${message.id}.m4a")
            out.writeBytes(bytes)
            out
        }
        withContext(Dispatchers.Main) {
            runCatching { VoicePlayback.play(context, file) }.onFailure {
                Toast.makeText(context, "پخش صدا ممکن نشد.", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
