package io.github.thatsfguy.meshcore.android.storage

import io.github.thatsfguy.meshcore.android.StorageSession
import io.github.thatsfguy.meshcore.crypto.CryptoProvider
import io.github.thatsfguy.meshcore.platform.AndroidCryptoProvider
import io.github.thatsfguy.meshcore.protocol.ConfigBackup
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
class BackupCryptographyTest {
    @Test
    fun maximumHostileKdfLeavesMainResponsiveAndStopsWhenStorageIsRevoked() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val cryptoThread = AtomicReference<Thread>()
        val crypto = object : CryptoProvider by AndroidCryptoProvider() {
            override fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
                cryptoThread.compareAndSet(null, Thread.currentThread())
                if (calls.incrementAndGet() == 1) {
                    started.complete(Unit)
                    check(release.await(5, TimeUnit.SECONDS))
                }
                return ByteArray(32)
            }
            override fun aesGcmOpen(key32: ByteArray, nonce12: ByteArray,
                ciphertextAndTag: ByteArray, aad: ByteArray): ByteArray? = error("cancelled KDF reached AES")
        }
        val text = "${ConfigBackup.MAGIC} v1\n" +
            "kdf pbkdf2-hmac-sha256 ${ConfigBackup.MAX_ITERATIONS} ${"ab".repeat(16)} ${"cd".repeat(12)} v1\n" +
            "sealed ${"00".repeat(16)}\n"
        val sealed = assertNotNull(ConfigBackup.decode(text)?.sealed)
        newSingleThreadContext("synthetic-android-main").use { main ->
            val session = StorageSession(1, Any())
            val work = async(main) { session.withSession { BackupCryptography(crypto).open(sealed, "passphrase") } }
            try {
                withTimeout(5_000) { started.await() }
                // This must run while derivation is blocked on its worker.
                // A regression to on-main KDF would hit the latch timeout.
                withContext(main) {
                    assertNotEquals(Thread.currentThread(), cryptoThread.get())
                    session.revoke()
                }
            } finally {
                release.countDown()
            }
            withTimeout(5_000) { work.join(); session.awaitStopped() }
            assertTrue(work.isCancelled)
            assertTrue(calls.get() in 1..255, "derivation ignored cancellation: ${calls.get()} calls")
        }
    }

    @Test
    fun encodeAndOpenKeepTheNormalWorkFactorAndRoundTrip() = runBlocking {
        val runner = BackupCryptography(AndroidCryptoProvider())
        val secrets = listOf(ConfigBackup.BackupSecret("channel_psk_0", "aa".repeat(16)))
        val parsed = ConfigBackup.decode(runner.encode(ConfigBackup.Plain(), secrets, "long passphrase"))!!
        val sealed = assertNotNull(parsed.sealed)
        assertEquals(600_000, sealed.iterations)
        assertEquals(secrets, runner.open(sealed, "long passphrase"))
        assertNull(runner.open(sealed, "incorrect passphrase"))
    }
}
