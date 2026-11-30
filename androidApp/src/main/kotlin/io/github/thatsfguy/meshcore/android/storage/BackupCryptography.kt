package io.github.thatsfguy.meshcore.android.storage

import io.github.thatsfguy.meshcore.crypto.CryptoProvider
import io.github.thatsfguy.meshcore.protocol.ConfigBackup
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Expensive backup work never occupies Android's UI dispatcher. */
internal class BackupCryptography(
    private val crypto: CryptoProvider,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    suspend fun encode(
        plain: ConfigBackup.Plain,
        secrets: List<ConfigBackup.BackupSecret>,
        passphrase: String?,
    ): String = withContext(dispatcher) {
        val context = currentCoroutineContext()
        ConfigBackup.encode(crypto, plain, secrets, passphrase) { context.ensureActive() }
    }

    suspend fun open(
        sealed: ConfigBackup.SealedSection,
        passphrase: String,
    ): List<ConfigBackup.BackupSecret>? = withContext(dispatcher) {
        val context = currentCoroutineContext()
        ConfigBackup.openSecrets(crypto, sealed, passphrase) { context.ensureActive() }
    }
}
