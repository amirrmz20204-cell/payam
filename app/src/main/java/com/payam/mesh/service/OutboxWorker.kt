package com.payam.mesh.service

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.payam.mesh.PayamApp
import java.util.concurrent.TimeUnit

/**
 * Retries queued envelopes and removes expired self-destructing messages.
 *
 * WHY WorkManager: Android may kill the process at any time; the outbox lives in the
 * encrypted database, so a periodic job can retry over BLE/store-and-forward or Nostr
 * without keeping the app alive. No network constraint is set because retries are also
 * useful on the local mesh (and the local mesh needs no internet).
 */
class OutboxWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? PayamApp ?: return Result.success()
        return try {
            val repository = app.container.repository
            repository.cleanupExpired()
            repository.flushOutbox()
            if (app.container.isMeshRunning) app.container.nostrTransport.start()
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        const val TAG = "payam-outbox"
        const val UNIQUE_NAME = "payam-outbox-periodic"

        fun schedule(context: Context) {
            runCatching {
                val request = PeriodicWorkRequestBuilder<OutboxWorker>(15, TimeUnit.MINUTES).build()
                WorkManager.getInstance(context.applicationContext)
                    .enqueueUniquePeriodicWork(UNIQUE_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
            }
        }
    }
}
