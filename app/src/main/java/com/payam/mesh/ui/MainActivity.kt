package com.payam.mesh.ui

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.payam.mesh.data.AddContactResult
import com.payam.mesh.ui.theme.PayamBlue
import com.payam.mesh.ui.theme.PayamTheme

/**
 * Single activity. Hosts the RTL Compose navigation graph:
 * chats -> chat / add contact / group / settings / relays / fingerprint.
 *
 * It also asks for the runtime permissions the mesh needs (Bluetooth on Android 12+,
 * fine location below 12, notifications on 13+) and forwards payam:// links to the
 * ViewModel. No phone number, e-mail or account is requested anywhere.
 */
class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()
    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
            viewModel.startMesh()
            viewModel.refreshStatus()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestRuntimePermissions()
        viewModel.startMesh()
        handleDeepLink(intent)
        setContent {
            PayamTheme {
                PayamRoot(viewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLink(intent)
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshStatus()
    }

    private fun handleDeepLink(intent: Intent?) {
        val data = intent?.dataString ?: return
        if (data.startsWith("payam://")) viewModel.onDeepLink(data)
    }

    private fun requestRuntimePermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            needed += Manifest.permission.BLUETOOTH_SCAN
            needed += Manifest.permission.BLUETOOTH_CONNECT
            needed += Manifest.permission.BLUETOOTH_ADVERTISE
        } else {
            needed += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 33) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        val missing = needed.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
    }
}

@Composable
fun PayamRoot(viewModel: MainViewModel) {
    val identity by viewModel.identity.collectAsStateWithLifecycle()
    val incoming by viewModel.incomingLink.collectAsStateWithLifecycle()
    val context = LocalContext.current

    if (identity == null) {
        WipedScreen(onCreate = { viewModel.createNewIdentity() })
        return
    }

    val navController = rememberNavController()

    // payam://card/... or payam://join/... received from another app or a link tap.
    LaunchedEffect(incoming) {
        val link = incoming ?: return@LaunchedEffect
        viewModel.clearIncomingLink()
        viewModel.addContactFromText(link) { result ->
            when (result) {
                is AddContactResult.Contact -> navController.navigate("chat/${result.conversationId}")
                is AddContactResult.GroupInvite -> navController.navigate("chat/${result.conversationId}")
                AddContactResult.Invalid ->
                    Toast.makeText(context, "پیوند معتبر نیست.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    NavHost(navController = navController, startDestination = "chats") {
        composable("chats") {
            ChatListScreen(
                viewModel = viewModel,
                onOpenChat = { id -> navController.navigate("chat/$id") },
                onOpenAdd = { navController.navigate("add") },
                onOpenGroup = { navController.navigate("group") },
                onOpenSettings = { navController.navigate("settings") },
                onOpenRelays = { navController.navigate("relays") }
            )
        }
        composable(
            route = "chat/{conversationId}",
            arguments = listOf(navArgument("conversationId") { type = NavType.StringType })
        ) { entry ->
            val conversationId = entry.arguments?.getString("conversationId") ?: return@composable
            val app = LocalContext.current.applicationContext as Application
            val chatViewModel: ChatViewModel = viewModel(
                key = "chat_$conversationId",
                factory = object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>): T =
                        ChatViewModel(app, conversationId) as T
                }
            )
            ChatScreen(
                viewModel = chatViewModel,
                onBack = { navController.popBackStack() },
                onOpenFingerprint = { peerId -> navController.navigate("fingerprint/$peerId") }
            )
        }
        composable("settings") {
            SettingsScreen(
                viewModel = viewModel,
                onBack = { navController.popBackStack() },
                onOpenRelays = { navController.navigate("relays") },
                onOpenAdd = { navController.navigate("add") }
            )
        }
        composable("relays") {
            RelaySettingsScreen(viewModel = viewModel, onBack = { navController.popBackStack() })
        }
        composable("add") {
            AddContactScreen(
                viewModel = viewModel,
                onBack = { navController.popBackStack() },
                onOpenChat = { id -> navController.navigate("chat/$id") }
            )
        }
        composable("group") {
            CreateGroupScreen(
                viewModel = viewModel,
                onBack = { navController.popBackStack() },
                onOpenChat = { id -> navController.navigate("chat/$id") }
            )
        }
        composable(
            route = "fingerprint/{peerId}",
            arguments = listOf(navArgument("peerId") { type = NavType.StringType })
        ) { entry ->
            val peerId = entry.arguments?.getString("peerId") ?: return@composable
            FingerprintScreen(
                viewModel = viewModel,
                peerId = peerId,
                onBack = { navController.popBackStack() }
            )
        }
    }
}

@Composable
private fun WipedScreen(onCreate: () -> Unit) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier.fillMaxSize().padding(28.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("پیام", color = PayamBlue, fontWeight = FontWeight.Bold, fontSize = 30.sp)
            Text(
                "همهٔ کلیدها، پیام‌ها و پایگاه داده پاک شد.",
                textAlign = TextAlign.Center,
                fontSize = 16.sp,
                modifier = Modifier.padding(top = 12.dp, bottom = 20.dp)
            )
            Text(
                "هویت قبلی برای همیشه از بین رفت. برای شروع دوباره یک هویت تازه بسازید.",
                textAlign = TextAlign.Center,
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 20.dp)
            )
            Button(onClick = onCreate) { Text("ایجاد هویت جدید") }
        }
    }
}
