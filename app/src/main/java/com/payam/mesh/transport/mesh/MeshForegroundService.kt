package com.payam.mesh.transport.mesh

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.payam.mesh.PayamApp
import com.payam.mesh.R
import com.payam.mesh.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Keeps the BLE mesh and local Wi-Fi carrier alive while the app is not in front.
 *
 * WHY a foreground service: Android suspends scanning and GATT connections for
 * background apps. A visible notification is the price for reliable peer-to-peer
 * delivery. The notification text carries no message content or peer identity.
 * The service type is "connectedDevice" (Android 14+ requirement for Bluetooth use).
 */
class MeshForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Exception) {
            // Required Bluetooth prerequisites are missing. The mesh can still run
            // inside the app process; do not crash the app over a notification.
            stopSelf()
            return START_NOT_STICKY
        }
        val container = (application as PayamApp).container
        container.ensureMeshStarted(scope)
        return START_STICKY
    }

    override fun onDestroy() {
        (application as PayamApp).container.stopMesh()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(CHANNEL_ID, "مش پیام", NotificationManager.IMPORTANCE_LOW).apply {
            description = "فعال بودن دریافت و ارسال پیام از راه بلوتوث و وای‌فای نزدیک"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_payam)
            .setContentTitle("پیام")
            .setContentText("مش نزدیک فعال است")
            .setContentIntent(openApp)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "payam_mesh"
        const val NOTIFICATION_ID = 1001
    }
}
