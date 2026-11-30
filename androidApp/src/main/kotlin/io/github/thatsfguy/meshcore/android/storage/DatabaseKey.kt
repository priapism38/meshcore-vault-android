package io.github.thatsfguy.meshcore.android.storage

import android.util.Base64
import java.io.File
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException

/** The SQLCipher key is usable only after its Keystore-wrapped copy is durable. */
object DatabaseKey {
    internal const val PREF_KEY = "db_passphrase_device_v1"
    internal const val LEGACY_PREF_KEY = "db_passphrase"
    private val key = WrappedDatabaseKey()

    /** A successful, actual encrypted open clears this; constructing Room does not. */
    @Volatile
    var encryptionUnavailableReason: String? = "Encrypted storage has not been opened."
        private set

    internal fun hasWrapper(prefs: Preferences): Boolean =
        prefs.containsSealed(PREF_KEY) || prefs.containsSealed(LEGACY_PREF_KEY)

    internal suspend fun prepare(
        prefs: Preferences,
        allowCreate: Boolean,
    ): PreparedDatabaseKey = key.prepare(
        read = { prefs.getSealed(PREF_KEY) },
        persist = { prefs.putSealedDurably(PREF_KEY, it) },
        vault = KeystoreDatabaseKeyVault(prefs.applicationContext),
        allowCreate = allowCreate,
        readLegacy = { prefs.getSealed(LEGACY_PREF_KEY) },
        legacyVault = LegacyDatabaseKeyVault(prefs.applicationContext),
        promoteLegacy = { prefs.promoteDatabaseKeyDurably(it) },
    )

    /** A complete SQLite header, including its terminating NUL, is required. */
    fun isPlaintextDatabase(file: File): Boolean {
        if (!file.exists() || file.length() < 16) return false
        return file.inputStream().use { input ->
            val header = ByteArray(16)
            input.read(header) == header.size &&
                header.contentEquals("SQLite format 3\u0000".encodeToByteArray())
        }
    }

    internal fun markEncrypted() { encryptionUnavailableReason = null }
    internal fun markUnavailable(message: String) { encryptionUnavailableReason = message }
}

internal class PreparedDatabaseKey(
    val passphrase: ByteArray,
    private val commit: () -> Unit = {},
) {
    private var committed = false

    /** Called only after the same key has passed a real database open and integrity check. */
    fun commitVerifiedOpen() {
        if (committed) return
        commit()
        committed = true
    }
}

/** Kept separate so key loss, invalid wrappers and failed disk commits can be exercised. */
internal class WrappedDatabaseKey {
    // A failed SharedPreferences commit may still change its in-memory view. Never
    // mistake that value for a durable key on a retry in the same process.
    private var persistenceFailed = false
    private var persistenceFailure: Throwable? = null

    suspend fun prepare(
        read: () -> String?,
        persist: (String) -> Boolean,
        vault: SecretVault,
        allowCreate: Boolean,
        readLegacy: () -> String? = { null },
        legacyVault: SecretVault? = null,
        promoteLegacy: (String) -> Boolean = { false },
    ): PreparedDatabaseKey {
        checkPersistence()
        try {
            val existing = read()
            if (existing != null) {
                val bytes = unseal(existing, vault)
                try {
                    // Never use the weaker record once the strict one exists.
                    return PreparedDatabaseKey(bytes, if (readLegacy() != null) {
                        { persistChecked { promoteLegacy(existing) } }
                    } else { {} })
                } catch (t: Throwable) {
                    bytes.fill(0)
                    throw t
                }
            }
            val legacy = readLegacy()
            if (legacy != null) {
                val original = unseal(legacy, legacyVault ?: throw StorageUnavailableException(
                    StorageFailureReason.DEVICE_LOCK_POLICY_UNAVAILABLE,
                ))
                try {
                    val replacement = sealAndVerify(original, vault)
                    return PreparedDatabaseKey(original) {
                        // Do not retire a wrapper until this exact key has verified history.
                        if (read() != null || readLegacy() != legacy) {
                            throw StorageUnavailableException(StorageFailureReason.KEY_WRAPPER_DAMAGED)
                        }
                        persistChecked { promoteLegacy(replacement) }
                    }
                } catch (t: Throwable) {
                    original.fill(0)
                    throw t
                }
            }
            if (!allowCreate) throw StorageUnavailableException(
                StorageFailureReason.KEY_MISSING_OR_INVALIDATED,
            )

            val fresh = ByteArray(KEY_BYTES).also { SecureRandom().nextBytes(it) }
            try {
                val sealed = sealAndVerify(fresh, vault)
                persistChecked { persist(sealed) }
                return PreparedDatabaseKey(fresh)
            } catch (t: Throwable) {
                fresh.fill(0)
                throw t
            }
        } catch (t: CancellationException) {
            throw t
        } catch (t: StorageUnavailableException) {
            throw t
        } catch (t: Exception) {
            val reason = if (t is ClassCastException) StorageFailureReason.KEY_WRAPPER_DAMAGED else classifyKeyFailure(t)
            throw StorageUnavailableException(reason, t)
        }
    }

    private suspend fun unseal(stored: String, vault: SecretVault): ByteArray {
        val sealed = try {
            // Android's decoder tolerates whitespace; storage records do not.
            if (stored.isEmpty() || stored.any { it.isWhitespace() }) throw IllegalArgumentException("Invalid key encoding")
            Base64.decode(stored, Base64.NO_WRAP).also {
                if (Base64.encodeToString(it, Base64.NO_WRAP) != stored) throw IllegalArgumentException("Invalid key encoding")
            }
        } catch (t: IllegalArgumentException) {
            throw StorageUnavailableException(StorageFailureReason.KEY_WRAPPER_DAMAGED, t)
        }
        val bytes = vault.unseal(sealed)
        if (bytes.size != KEY_BYTES) {
            bytes.fill(0)
            throw StorageUnavailableException(StorageFailureReason.KEY_WRAPPER_DAMAGED)
        }
        return bytes
    }

    private suspend fun sealAndVerify(bytes: ByteArray, vault: SecretVault): String {
        val sealed = vault.seal(bytes)
        if (sealed.isEmpty()) throw StorageUnavailableException(StorageFailureReason.KEY_WRAPPER_DAMAGED)
        val roundtrip = vault.unseal(sealed)
        try {
            if (!roundtrip.contentEquals(bytes)) throw StorageUnavailableException(StorageFailureReason.KEY_WRAPPER_DAMAGED)
        } finally {
            roundtrip.fill(0)
        }
        return Base64.encodeToString(sealed, Base64.NO_WRAP)
    }

    private fun checkPersistence() {
        if (persistenceFailed) throw StorageUnavailableException(StorageFailureReason.KEY_PERSISTENCE_FAILED, persistenceFailure)
    }

    private fun persistChecked(persist: () -> Boolean) {
        checkPersistence()
        // commit() can update memory even when disk persistence fails.
        persistenceFailed = true
        try {
            check(persist()) { "Database key commit failed" }
            persistenceFailed = false
        } catch (t: Throwable) {
            persistenceFailure = t
            if (t is CancellationException) throw t
            throw StorageUnavailableException(StorageFailureReason.KEY_PERSISTENCE_FAILED, t)
        }
    }

    private companion object { const val KEY_BYTES = 32 }
}
