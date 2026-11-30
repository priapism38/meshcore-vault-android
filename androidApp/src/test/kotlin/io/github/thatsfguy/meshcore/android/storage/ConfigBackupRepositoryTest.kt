package io.github.thatsfguy.meshcore.android.storage

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.github.thatsfguy.meshcore.crypto.CryptoProvider
import io.github.thatsfguy.meshcore.platform.AndroidCryptoProvider
import io.github.thatsfguy.meshcore.protocol.ConfigBackup
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class ConfigBackupRepositoryTest {
    private lateinit var db: MeshCoreDatabase
    private lateinit var repository: ConfigBackupRepository
    // Keep these ownership tests cheap; AES-GCM remains real. The shared
    // codec tests separately exercise the real 600k PBKDF2 round trip.
    private val crypto = object : CryptoProvider by AndroidCryptoProvider() {
        override fun hmacSha256(key: ByteArray, data: ByteArray) = ByteArray(32)
    }
    private val channels = listOf(
        ConfigBackup.BackupChannel(0, "first"),
        ConfigBackup.BackupChannel(1, "second"),
    )

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("meshcore_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val prefs = Preferences(context)
        db = Room.inMemoryDatabaseBuilder(context, MeshCoreDatabase::class.java).build()
        val vault = object : SecretVault {
            override suspend fun seal(plaintext: ByteArray) = plaintext.copyOf()
            override suspend fun unseal(sealed: ByteArray) = sealed.copyOf()
        }
        repository = ConfigBackupRepository(prefs, SecretsRepository(prefs, vault), db, crypto)
    }

    @After
    fun close() { db.close() }

    private fun backup(value: String): ConfigBackup.Parsed = ConfigBackup.decode(
        ConfigBackup.encode(crypto, ConfigBackup.Plain(channels = channels), listOf(
            ConfigBackup.BackupSecret("channel_psk_0", value.repeat(16)),
            ConfigBackup.BackupSecret("channel_psk_1", value.repeat(16)),
        ), "passphrase"),
    )!!

    private fun options(secrets: Boolean) = ConfigBackupRepository.ApplyOptions(
        settings = false, regions = false, channels = true, secrets = secrets,
    )

    @Test
    fun overlappingRestoresNeverBorrowOverwriteOrClearAnotherRestoresKeys() = runTest {
        val a = repository.apply(backup("aa"), options(true), "passphrase")
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val seenA = mutableListOf<ByteArray>()
        val writeA = async {
            a.channelKeys.writeTo(channels) { _, key ->
                seenA += key.copyOf()
                if (seenA.size == 1) {
                    started.complete(Unit)
                    resume.await()
                }
                true
            }
        }
        started.await()

        // This was the harmful case: restore B, with secrets unchecked,
        // formerly picked up A's shared map under B's channel names.
        val withoutSecrets = repository.apply(backup("bb"), options(false), null)
        assertEquals(0, withoutSecrets.channelKeys.writeTo(channels) { _, _ ->
            error("a secrets-disabled restore borrowed A's key")
        })

        val b = repository.apply(backup("bb"), options(true), "passphrase")
        val seenB = mutableListOf<ByteArray>()
        assertEquals(2, b.channelKeys.writeTo(channels) { _, key ->
            seenB += key.copyOf()
            true
        })
        resume.complete(Unit)
        assertEquals(2, writeA.await())
        seenA.forEach { assertContentEquals(ByteArray(16) { 0xaa.toByte() }, it) }
        seenB.forEach { assertContentEquals(ByteArray(16) { 0xbb.toByte() }, it) }
    }

    @Test
    fun cancellationErasesConsumedAndUnusedKeysAndCannotAffectAnotherRestore() = runTest {
        val keys = RestoredChannelKeys()
        val inFlight = ByteArray(16) { 1 }
        val unused = ByteArray(16) { 2 }
        keys.put(0, inFlight)
        keys.put(1, unused)
        val started = CompletableDeferred<Unit>()
        val write = async {
            keys.writeTo(channels) { _, _ ->
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        val other = repository.apply(backup("cc"), options(true), "passphrase")
        write.cancelAndJoin()
        assertTrue(inFlight.all { it == 0.toByte() })
        assertTrue(unused.all { it == 0.toByte() })
        assertEquals(0, keys.writeTo(channels) { _, _ -> error("cancelled key remained") })
        assertEquals(2, other.channelKeys.writeTo(channels) { _, key ->
            assertContentEquals(ByteArray(16) { 0xcc.toByte() }, key)
            true
        })
    }
}
