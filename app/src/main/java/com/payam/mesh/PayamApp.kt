package com.payam.mesh

import android.app.Application

/**
 * Application entry point. Holds the single [AppContainer].
 *
 * WHY the SQLCipher native library is loaded here: the encrypted database must be
 * ready before any component (UI, service, worker) opens it. No analytics, crash
 * reporting or advertising SDK is initialised anywhere in the app.
 */
class PayamApp : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        runCatching { System.loadLibrary("sqlcipher") }
        container = AppContainer(this)
    }
}
