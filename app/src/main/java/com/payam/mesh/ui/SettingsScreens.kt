package com.payam.mesh.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.payam.mesh.data.AddContactResult
import com.payam.mesh.ui.theme.PayamBlue
import com.payam.mesh.ui.theme.PayamBlueDark
import com.payam.mesh.ui.theme.PayamDanger
import com.payam.mesh.transport.TransportMode

internal fun copyToClipboard(context: Context, text: String) {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    manager.setPrimaryClip(ClipData.newPlainText("payam", text))
    Toast.makeText(context, "رونوشت شد.", Toast.LENGTH_SHORT).show()
}

private fun modeLabel(mode: TransportMode): String = when (mode) {
    TransportMode.AUTO -> "خودکار"
    TransportMode.BLE -> "بلوتوث"
    TransportMode.NOSTR -> "نوستر"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BackTopBar(title: String, onBack: () -> Unit) {
    TopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = PayamBlue,
            titleContentColor = Color.White,
            navigationIconContentColor = Color.White
        ),
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(Icons.Default.ArrowBack, contentDescription = "بازگشت")
            }
        },
        title = { Text(title, fontWeight = FontWeight.Bold, fontSize = 18.sp) }
    )
}

@Composable
private fun SectionCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(color = Color.White, shape = RoundedCornerShape(12.dp), tonalElevation = 1.dp) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(title, fontWeight = FontWeight.Bold, fontSize = 14.sp, color = PayamBlueDark)
            content()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit,
    onOpenRelays: () -> Unit,
    onOpenAdd: () -> Unit
) {
    val identity by viewModel.identity.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val ownLink by viewModel.ownLink.collectAsStateWithLifecycle()
    val relays by viewModel.relays.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var nameInput by remember(identity?.peerId) { mutableStateOf(identity?.name ?: "") }
    var confirmRam by remember { mutableStateOf(false) }
    var confirmWipe by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { viewModel.loadOwnLink() }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { BackTopBar("تنظیمات", onBack) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            SectionCard("هویت من") {
                Text(identity?.displayName ?: "", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Text(
                    "شناسهٔ محلی: ${identity?.peerId?.take(16) ?: ""}",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = { nameInput = it.take(32) },
                    label = { Text("نام نمایشی") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Button(onClick = {
                    viewModel.renameIdentity(nameInput)
                    Toast.makeText(context, "نام ذخیره شد.", Toast.LENGTH_SHORT).show()
                }) { Text("ذخیرهٔ نام") }
            }

            SectionCard("کارت من") {
                Text(
                    "این پیوند امضاشده است و کلید عمومی و پیش‌کلید یک‌بارمصرف شما را دارد. آن را فقط با مخاطب مورد اعتماد به اشتراک بگذارید.",
                    fontSize = 12.sp
                )
                val link = ownLink
                if (link != null) {
                    SelectionContainer { Text(link, fontSize = 10.sp) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { copyToClipboard(context, link) }) { Text("رونوشت پیوند") }
                        OutlinedButton(onClick = onOpenAdd) { Text("نمایش QR") }
                    }
                } else {
                    Text("در حال ساخت کارت...", fontSize = 12.sp)
                }
            }

            SectionCard("مسیر رساندن پیام") {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TransportMode.values().forEach { mode ->
                        FilterChip(
                            selected = settings.transportMode == mode,
                            onClick = { viewModel.setTransportMode(mode) },
                            label = { Text(modeLabel(mode)) }
                        )
                    }
                }
                Text(
                    "خودکار: اول مش نزدیک (بلوتوث و وای‌فای محلی)، بعد نوستر از راه تور. بلوتوث: فقط مش نزدیک. نوستر: فقط اینترنت.",
                    fontSize = 12.sp
                )
            }

            SectionCard("تور") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("عبور از تور (Orbot)", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text(
                            "پیش‌فرض روشن است. برای مسیر اینترنت باید اوربات با درگاه SOCKS محلی ۹۰۵۰ روشن باشد؛ در غیر این صورت هیچ اتصال مستقیمی برقرار نمی‌شود.",
                            fontSize = 12.sp
                        )
                    }
                    Switch(checked = settings.torEnabled, onCheckedChange = { viewModel.setTorEnabled(it) })
                }
            }

            SectionCard("حافظه") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("فقط در حافظه (RAM-only)", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text(
                            "با روشن کردن، تاریخچهٔ روی دیسک پاک می‌شود و پیام‌های جدید فقط در RAM می‌مانند.",
                            fontSize = 12.sp
                        )
                    }
                    Switch(
                        checked = settings.ramOnly,
                        onCheckedChange = { checked ->
                            if (checked) confirmRam = true else viewModel.setRamOnly(false)
                        }
                    )
                }
            }

            SectionCard("نابودی خودکار پیام") {
                Text("پیام‌های جدید پس از این مدت از هر دو طرف پاک می‌شوند.", fontSize = 12.sp)
                listOf(
                    0 to "خاموش",
                    30 to "۳۰ ثانیه",
                    60 to "۱ دقیقه",
                    300 to "۵ دقیقه",
                    3600 to "۱ ساعت",
                    86400 to "۱ روز"
                ).forEach { (seconds, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { viewModel.setSelfDestruct(seconds) },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = settings.selfDestructSeconds == seconds,
                            onClick = { viewModel.setSelfDestruct(seconds) }
                        )
                        Text(label, fontSize = 14.sp)
                    }
                }
            }

            SectionCard("مش نزدیک") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("شروع خودکار مش", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text("با باز شدن برنامه، بلوتوث و وای‌فای محلی شروع به کار می‌کنند.", fontSize = 12.sp)
                    }
                    Switch(
                        checked = settings.meshAutoStart,
                        onCheckedChange = { viewModel.setMeshAutoStart(it) }
                    )
                }
            }

            SectionCard("رله‌های نوستر") {
                Text("${relays.size} رله در فهرست است. هر رله را می‌توانید حذف یا اضافه کنید.", fontSize = 12.sp)
                OutlinedButton(onClick = onOpenRelays, modifier = Modifier.fillMaxWidth()) {
                    Text("مدیریت رله‌ها")
                }
            }

            SectionCard("پاک‌سازی فوری") {
                Text(
                    "سه بار ضربهٔ سریع روی عنوان «پیام» در صفحهٔ اصلی، همهٔ کلیدها، پیام‌ها، پایگاه داده و تنظیمات را بی‌درنگ پاک می‌کند.",
                    fontSize = 12.sp
                )
                Button(
                    onClick = { confirmWipe = true },
                    colors = ButtonDefaults.buttonColors(containerColor = PayamDanger),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("پاک‌سازی فوری با تأیید") }
            }
        }
    }

    if (confirmRam) {
        AlertDialog(
            onDismissRequest = { confirmRam = false },
            title = { Text("فقط در حافظه (RAM-only)") },
            text = {
                Text("با روشن کردن این حالت، تمام تاریخچهٔ پیام‌ها و پیوست‌های روی دیسک همین حالا پاک می‌شود و پیام‌های تازه فقط در حافظهٔ موقت می‌مانند. با بستن برنامه، تاریخچه از بین می‌رود. هویت، کلیدها و مخاطبان باقی می‌مانند.")
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmRam = false
                    viewModel.setRamOnly(true) {
                        Toast.makeText(context, "تاریخچهٔ دیسک پاک شد.", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("پاک کن و روشن کن") }
            },
            dismissButton = {
                TextButton(onClick = { confirmRam = false }) { Text("انصراف") }
            }
        )
    }

    if (confirmWipe) {
        AlertDialog(
            onDismissRequest = { confirmWipe = false },
            title = { Text("پاک‌سازی فوری") },
            text = {
                Text("همهٔ کلیدها، پیام‌ها، مخاطبان، گروه‌ها، پایگاه دادهٔ رمزنگاری‌شده، پیوست‌ها، تنظیمات و فهرست رله‌ها پاک می‌شود. این کار برگشت‌پذیر نیست.")
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmWipe = false
                    viewModel.wipeAll()
                    Toast.makeText(context, "همهٔ داده‌ها پاک شد.", Toast.LENGTH_LONG).show()
                }) { Text("پاک کن", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmWipe = false }) { Text("انصراف") }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RelaySettingsScreen(viewModel: MainViewModel, onBack: () -> Unit) {
    val relays by viewModel.relays.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var url by remember { mutableStateOf("") }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { BackTopBar("رله‌های نوستر", onBack) }
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                "پیام‌ها به‌صورت پاکت NIP-17 (رمزنگاری‌شدهٔ سرتاسری) روی این رله‌ها منتشر می‌شوند. رله فقط پاکت را می‌بیند، نه فرستنده، گیرنده یا محتوا را. حداقل یک رله برای مسیر اینترنت لازم است.",
                fontSize = 12.sp
            )
            if (settings.torEnabled) {
                Text(
                    "تور روشن است؛ رله‌ها فقط از راه اوربات (127.0.0.1:9050) در دسترس‌اند. اگر اوربات روشن نباشد، مسیر نوستر کار نمی‌کند و پیام‌ها در صف می‌مانند تا مش یا اینترنت بعدی.",
                    fontSize = 12.sp,
                    color = PayamBlueDark
                )
            } else {
                Text(
                    "هشدار: تور خاموش است؛ اتصال به رله‌ها مستقیم و بدون تور برقرار می‌شود.",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.error
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it.trim() },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("wss://relay.example.com") },
                    singleLine = true
                )
                Spacer(Modifier.width(6.dp))
                Button(onClick = {
                    val value = url.trim()
                    if (value.startsWith("wss://") || value.startsWith("ws://")) {
                        viewModel.addRelay(value)
                        url = ""
                        Toast.makeText(context, "رله افزوده شد.", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(context, "نشانی رله باید با wss:// شروع شود.", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("افزودن") }
            }
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(relays, key = { it.url }) { relay ->
                    Surface(color = Color.White, shape = RoundedCornerShape(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(relay.url, modifier = Modifier.weight(1f), fontSize = 13.sp)
                            TextButton(onClick = { viewModel.removeRelay(relay.url) }) {
                                Text("حذف", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddContactScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit,
    onOpenChat: (String) -> Unit
) {
    val ownLink by viewModel.ownLink.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var pasted by remember { mutableStateOf("") }

    LaunchedEffect(Unit) { viewModel.loadOwnLink() }
    val qr = remember(ownLink) { ownLink?.let { qrBitmap(it) } }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { BackTopBar("مخاطب جدید", onBack) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            SectionCard("کارت من") {
                Text(
                    "این QR و پیوند را به مخاطب خود نشان دهید تا شما را اضافه کند. پیوند امضاشده است و پیش‌کلید یک‌بارمصرف دارد.",
                    fontSize = 12.sp
                )
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    val image = qr
                    if (image != null) {
                        Image(bitmap = image, contentDescription = "QR کارت من", modifier = Modifier.size(220.dp))
                    } else {
                        CircularProgressIndicator()
                    }
                }
                val link = ownLink
                if (link != null) {
                    SelectionContainer { Text(link, fontSize = 10.sp) }
                    Button(onClick = { copyToClipboard(context, link) }, modifier = Modifier.fillMaxWidth()) {
                        Text("رونوشت پیوند کارت")
                    }
                }
            }

            SectionCard("افزودن مخاطب یا پیوستن به گروه") {
                OutlinedTextField(
                    value = pasted,
                    onValueChange = { pasted = it.trim() },
                    label = { Text("payam://card/... یا payam://join/...") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2
                )
                Button(
                    onClick = {
                        if (pasted.isBlank()) return@Button
                        viewModel.addContactFromText(pasted) { result ->
                            when (result) {
                                is AddContactResult.Contact -> {
                                    pasted = ""
                                    onOpenChat(result.conversationId)
                                }
                                is AddContactResult.GroupInvite -> {
                                    pasted = ""
                                    onOpenChat(result.conversationId)
                                }
                                AddContactResult.Invalid ->
                                    Toast.makeText(context, "پیوند یا کارت معتبر نیست.", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("افزودن") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreateGroupScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit,
    onOpenChat: (String) -> Unit
) {
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var title by remember { mutableStateOf("") }
    var isChannel by remember { mutableStateOf(false) }
    val selected = remember { mutableStateListOf<String>() }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { BackTopBar("گروه یا کانال جدید", onBack) }
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = !isChannel, onClick = { isChannel = false }, label = { Text("گروه") })
                FilterChip(selected = isChannel, onClick = { isChannel = true }, label = { Text("کانال") })
            }
            Text(
                if (isChannel) {
                    "در کانال فقط مدیران پیام می‌فرستند و بقیه می‌خوانند."
                } else {
                    "در گروه همهٔ اعضا پیام می‌فرستند. مدیران می‌توانند اعضا و مدیران را تغییر دهند."
                },
                fontSize = 12.sp
            )
            OutlinedTextField(
                value = title,
                onValueChange = { title = it.take(64) },
                label = { Text("نام") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            Text("اعضای اولیه (اختیاری)", fontWeight = FontWeight.Bold, fontSize = 14.sp)
            if (contacts.isEmpty()) {
                Text(
                    "هنوز مخاطبی ندارید. می‌توانید بعداً از داخل گروه پیوند دعوت بسازید.",
                    fontSize = 12.sp
                )
            }
            LazyColumn(modifier = Modifier.weight(1f)) {
                items(contacts, key = { it.peerId }) { contact ->
                    val checked = contact.peerId in selected
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                if (checked) selected.remove(contact.peerId) else selected.add(contact.peerId)
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { on ->
                                if (on) {
                                    if (contact.peerId !in selected) selected.add(contact.peerId)
                                } else {
                                    selected.remove(contact.peerId)
                                }
                            }
                        )
                        Text(contact.name, fontSize = 14.sp)
                    }
                }
            }
            Button(
                onClick = {
                    if (title.isBlank()) {
                        Toast.makeText(context, "نام را وارد کنید.", Toast.LENGTH_SHORT).show()
                    } else {
                        viewModel.createGroup(title.trim(), isChannel, selected.toList()) { id ->
                            if (id != null) {
                                onOpenChat(id)
                            } else {
                                Toast.makeText(context, "ساختن گروه ممکن نشد.", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (isChannel) "ساختن کانال" else "ساختن گروه") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FingerprintScreen(viewModel: MainViewModel, peerId: String, onBack: () -> Unit) {
    val contactFlow = remember(peerId) { viewModel.contactFlow(peerId) }
    val contact by contactFlow.collectAsStateWithLifecycle(initialValue = null)

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { BackTopBar("شمارهٔ امنیتی", onBack) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            val current = contact
            if (current == null) {
                Text("مخاطب پیدا نشد.", textAlign = TextAlign.Center)
            } else {
                Text(current.name, fontWeight = FontWeight.Bold, fontSize = 20.sp)
                if (current.identityChanged) {
                    Surface(color = Color(0xFFFFEBEE), shape = RoundedCornerShape(10.dp)) {
                        Text(
                            "شمارهٔ امنیتی این مخاطب تغییر کرده است! ممکن است کسی در حال جایگزینی او باشد. تا زمانی که از راه دیگری هویت او را تأیید نکرده‌اید، پیام حساس نفرستید.",
                            color = MaterialTheme.colorScheme.error,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }
                SectionCard("شمارهٔ امنیتی (Signal)") {
                    Text(
                        "این عدد را از راه دیگری (حضوری یا تماس صوتی) با مخاطب خود مقایسه کنید. اگر یکی بود، دکمهٔ تأیید را بزنید.",
                        fontSize = 12.sp
                    )
                    Text(
                        formatSafetyNumber(current.safetyNumber),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp,
                        lineHeight = 28.sp
                    )
                    Text(
                        if (current.verified) "وضعیت: تأییدشده ✓" else "وضعیت: تأییدنشده",
                        fontSize = 13.sp,
                        color = if (current.verified) PayamBlueDark else Color(0xFF6B7280)
                    )
                    Button(onClick = { viewModel.setContactVerified(peerId, !current.verified) }) {
                        Text(if (current.verified) "لغو تأیید" else "تأیید شد")
                    }
                }
                SectionCard("کلیدها") {
                    Text("شناسهٔ مخاطب: ${current.peerId}", fontSize = 11.sp)
                    Text("کلید نوستر: ${current.nostrPubkey}", fontSize = 11.sp)
                    Text("رله‌های مخاطب: ${current.relays.ifEmpty { "—" }}", fontSize = 11.sp)
                }
            }
        }
    }
}
