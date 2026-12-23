package com.payam.mesh.crypto

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Device-bound secret storage.
 *
 * WHY Android Keystore: the master secret never leaves the Keystore-backed key. All
 * records (identity keys, Signal session state, SQLCipher passphrase) are sealed with
 * keys derived through Argon2id from that secret, so copying the app's private files
 * off the device yields no usable key material.
 *
 * WHY Argon2id on top of Keystore: it stretches the device secret before each use and
 * gives a memory-hard barrier against offline guessing if a wrapped blob leaks. The
 * cost is paid only when the app reads or writes a sealed record.
 *
 * Honest limit: an attacker with code execution as this app (rooted or compromised OS)
 * can ask the Keystore to unwrap the secret while the device is unlocked.
 */
class SecureStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun getOrCreateKeystoreKey(): SecretKey {
        val ks = keyStore()
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun keystoreSeal(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKeystoreKey())
        return cipher.iv + cipher.doFinal(plain)
    }

    private fun keystoreOpen(blob: ByteArray): ByteArray {
        val iv = blob.copyOfRange(0, 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKeystoreKey(), GCMParameterSpec(128, iv))
        return cipher.doFinal(blob, 12, blob.size - 12)
    }

    /** 32-byte device secret, generated once and kept wrapped by Android Keystore. */
    private fun masterSecret(): ByteArray {
        val stored = prefs.getString(PREF_MASTER, null)
        if (stored != null) {
            return keystoreOpen(CryptoBox.b64Decode(stored))
        }
        val secret = CryptoBox.randomBytes(CryptoBox.KEY_SIZE)
        prefs.edit().putString(PREF_MASTER, CryptoBox.b64(keystoreSeal(secret))).commit()
        return secret
    }

    /** Encrypts a record with AES-256-GCM under a fresh Argon2id(masterSecret, salt) key. */
    fun putSealed(key: String, plaintext: ByteArray) {
        val salt = CryptoBox.randomBytes(CryptoBox.SALT_SIZE)
        val encKey = CryptoBox.argon2id(masterSecret(), salt)
        val sealed = CryptoBox.aesGcmEncrypt(encKey, plaintext, key.toByteArray())
        val record = VERSION + salt + sealed
        prefs.edit().putString(key, CryptoBox.b64(record)).commit()
        CryptoBox.wipe(encKey)
    }

    fun getSealed(key: String): ByteArray? {
        val stored = prefs.getString(key, null) ?: return null
        return try {
            val record = CryptoBox.b64Decode(stored)
            require(record.size > VERSION.size + CryptoBox.SALT_SIZE)
            val salt = record.copyOfRange(VERSION.size, VERSION.size + CryptoBox.SALT_SIZE)
            val sealed = record.copyOfRange(VERSION.size + CryptoBox.SALT_SIZE, record.size)
            val encKey = CryptoBox.argon2id(masterSecret(), salt)
            val plain = CryptoBox.aesGcmDecrypt(encKey, sealed, key.toByteArray())
            CryptoBox.wipe(encKey)
            plain
        } catch (e: Exception) {
            null
        }
    }

    fun remove(key: String) {
        prefs.edit().remove(key).commit()
    }

    /** True when a sealed record exists for [key]. */
    fun has(key: String): Boolean = prefs.contains(key)

    /**
     * Zeroises every sealed record, the wrapped master secret and the Keystore key.
     * After this call nothing encrypted by this app can be opened again.
     */
    fun wipe() {
        prefs.edit().clear().commit()
        appContext.deleteSharedPreferences(PREFS_NAME)
        try {
            keyStore().deleteEntry(KEY_ALIAS)
        } catch (_: Exception) {
            // Nothing to delete; the wipe continues.
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "payam.vault.master"
        private const val PREFS_NAME = "payam_secure_store"
        private const val PREF_MASTER = "master"
        private val VERSION = byteArrayOf(0x01)
    }
}

