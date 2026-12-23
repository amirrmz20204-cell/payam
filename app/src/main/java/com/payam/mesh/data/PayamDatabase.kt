package com.payam.mesh.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import com.payam.mesh.crypto.CryptoBox
import com.payam.mesh.crypto.SecureStore
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

@Database(
    entities = [
        ConversationEntity::class,
        MessageEntity::class,
        ContactEntity::class,
        OutboxEntity::class,
        RelayEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class PayamDatabase : RoomDatabase() {
    abstract fun conversationDao(): ConversationDao
    abstract fun messageDao(): MessageDao
    abstract fun contactDao(): ContactDao
    abstract fun outboxDao(): OutboxDao
    abstract fun relayDao(): RelayDao
}

/**
 * Opens the message store.
 *
 * WHY SQLCipher: message text, contacts and group metadata must never exist on disk in
 * plaintext. The database passphrase is 32 random bytes kept sealed by Android
 * Keystore (through [SecureStore]); SQLCipher derives the AES-256 page key from it.
 * Without the Keystore key, copying the database file off the phone is useless.
 *
 * WHY an in-memory database for RAM-only mode: when the user enables "only in memory",
 * no message row is ever written to disk. History disappears when the process ends.
 * (Identity keys and Signal sessions still need to survive restarts, so they remain
 * in the sealed store; the switch only removes message history from disk.)
 */
object DatabaseFactory {

    const val DB_NAME = "payam.db"
    private const val PASSPHRASE_KEY = "db_passphrase"

    fun open(context: Context, secure: SecureStore, ramOnly: Boolean): PayamDatabase {
        if (ramOnly) {
            return Room.inMemoryDatabaseBuilder(context.applicationContext, PayamDatabase::class.java)
                .fallbackToDestructiveMigration()
                .build()
        }
        runCatching { System.loadLibrary("sqlcipher") }
        val passphrase = secure.getSealed(PASSPHRASE_KEY)
            ?: CryptoBox.randomBytes(32).also { secure.putSealed(PASSPHRASE_KEY, it) }
        val factory = SupportOpenHelperFactory(passphrase)
        return Room.databaseBuilder(context.applicationContext, PayamDatabase::class.java, DB_NAME)
            .openHelperFactory(factory)
            .fallbackToDestructiveMigration()
            .build()
    }

    /** Removes the database and its WAL/SHM/journal side files from disk. */
    fun deleteFiles(context: Context) {
        val app = context.applicationContext
        app.deleteDatabase(DB_NAME)
        for (suffix in listOf("-wal", "-shm", "-journal")) {
            runCatching { app.getDatabasePath(DB_NAME + suffix).delete() }
        }
    }
}
