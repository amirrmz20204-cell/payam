package com.payam.mesh.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddCircle
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.payam.mesh.data.ConversationEntity
import com.payam.mesh.ui.theme.PayamBlue
import com.payam.mesh.ui.theme.PayamBlueDark

/**
 * Home screen: Telegram-style conversation list with a status strip for the mesh and
 * Nostr paths.
 *
 * Panic gesture: three quick taps on the "پیام" title immediately run the full wipe
 * (keys, messages, database, mesh state). There is no confirmation dialog by design;
 * the settings screen also offers a labelled wipe button with confirmation.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatListScreen(
    viewModel: MainViewModel,
    onOpenChat: (String) -> Unit,
    onOpenAdd: () -> Unit,
    onOpenGroup: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenRelays: () -> Unit
) {
    val identity by viewModel.identity.collectAsStateWithLifecycle()
    val conversations by viewModel.conversations.collectAsStateWithLifecycle()
    val status by viewModel.status.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var tapCount by remember { mutableIntStateOf(0) }
    var lastTapAt by remember { mutableLongStateOf(0L) }

    LaunchedEffect(Unit) { viewModel.refreshStatus() }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = PayamBlue,
                    titleContentColor = Color.White,
                    actionIconContentColor = Color.White
                ),
                title = {
                    Column(
                        modifier = Modifier.pointerInput(Unit) {
                            detectTapGestures {
                                val now = System.currentTimeMillis()
                                tapCount = if (now - lastTapAt < 1500L) tapCount + 1 else 1
                                lastTapAt = now
                                if (tapCount >= 3) {
                                    tapCount = 0
                                    viewModel.wipeAll()
                                    Toast.makeText(context, "همهٔ کلیدها و پیام‌ها پاک شد", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    ) {
                        Text("پیام", fontWeight = FontWeight.Bold, fontSize = 20.sp)
                        Text(
                            identity?.displayName ?: "",
                            fontSize = 12.sp,
                            color = Color.White.copy(alpha = 0.85f)
                        )
                    }
                },
                actions = {
                    IconButton(onClick = onOpenGroup) {
                        Icon(Icons.Default.AddCircle, contentDescription = "گروه یا کانال جدید")
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "تنظیمات")
                    }
                }
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = onOpenAdd,
                containerColor = PayamBlue,
                contentColor = Color.White,
                icon = { Icon(Icons.Default.Add, contentDescription = null) },
                text = { Text("مخاطب جدید") }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            StatusCard(status = status, onOpenRelays = onOpenRelays)
            if (conversations.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "هنوز گفت‌گویی ندارید.\nاز دکمهٔ «مخاطب جدید» یک کارت یا پیوند دعوت اضافه کنید.",
                        textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        lineHeight = 24.sp
                    )
                }
            } else {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(conversations, key = { it.id }) { conversation ->
                        ConversationRow(conversation = conversation, onClick = { onOpenChat(conversation.id) })
                        HorizontalDivider(color = Color(0xFFE5E7EB))
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusCard(status: MeshStatus, onOpenRelays: () -> Unit) {
    Surface(color = Color.White, tonalElevation = 1.dp) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("مش نزدیک: ", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Text(
                    if (status.links > 0) "${status.links} پیوند فعال" else "در انتظار همتا",
                    fontSize = 13.sp
                )
                Spacer(Modifier.width(16.dp))
                Text("نوستر: ", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Text(
                    when {
                        status.nostrReady -> "آماده"
                        status.torOn -> "تور در دسترس نیست"
                        else -> "غیرفعال"
                    },
                    fontSize = 13.sp
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (status.torOn) {
                        "تور روشن است؛ مسیر اینترنت فقط از راه اوربات می‌رود."
                    } else {
                        "هشدار: تور خاموش است؛ مسیر اینترنت مستقیم می‌شود."
                    },
                    fontSize = 12.sp,
                    color = if (status.torOn) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = onOpenRelays, contentPadding = PaddingValues(horizontal = 6.dp)) {
                    Text("رله‌ها", fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun ConversationRow(conversation: ConversationEntity, onClick: () -> Unit) {
    val badge = when (conversation.type) {
        "group" -> "گ"
        "channel" -> "ک"
        else -> conversation.title.trim().firstOrNull()?.toString() ?: "؟"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.White)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(if (conversation.type == "direct") PayamBlue else PayamBlueDark),
            contentAlignment = Alignment.Center
        ) {
            Text(badge, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    conversation.title,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(formatTime(conversation.lastMessageAt), fontSize = 11.sp, color = Color(0xFF6B7280))
            }
            Spacer(Modifier.width(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                val prefix = when (conversation.type) {
                    "group" -> "گروه · "
                    "channel" -> "کانال · "
                    else -> ""
                }
                Text(
                    prefix + conversation.lastMessage.ifEmpty { "پیامی نیست" },
                    fontSize = 13.sp,
                    color = Color(0xFF6B7280),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (conversation.unreadCount > 0) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(PayamBlue)
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            conversation.unreadCount.toString(),
                            color = Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}
