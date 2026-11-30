package io.github.thatsfguy.meshcore.android.storage

import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class KeystoreSecretVaultTest {
    @Test fun emptySecretRoundTripsAndStillRequiresAnIntactAuthenticationTag() = runBlocking<Unit> {
        val keys = object : IdentityWrappingKeys {
            override fun load(): SecretKey = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
            override fun generate(): SecretKey = error("Expected the existing key")
        }
        val sealed = KeystoreSecretVault(keys).seal(byteArrayOf())
        val reopened = KeystoreSecretVault(keys)
        assertContentEquals(byteArrayOf(), reopened.unseal(sealed))
        assertFailsWith<IllegalArgumentException> { reopened.unseal(sealed.copyOf(sealed.size - 1)) }
        sealed[sealed.lastIndex] = (sealed.last().toInt() xor 1).toByte()
        assertFailsWith<javax.crypto.AEADBadTagException> { reopened.unseal(sealed) }
    }

    @Test fun concurrentFirstSealsShareOnePersistentKeyAcrossVaultInstances() {
        val firstGenerating = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val generations = AtomicInteger()
        val stored = AtomicReference<SecretKey>()
        val keys = object : IdentityWrappingKeys {
            override fun load(): SecretKey? = stored.get()
            override fun generate(): SecretKey {
                val number = generations.incrementAndGet()
                if (number == 1) {
                    firstGenerating.countDown()
                    check(releaseFirst.await(10, TimeUnit.SECONDS))
                }
                return SecretKeySpec(ByteArray(32) { number.toByte() }, "AES").also(stored::set)
            }
        }
        fun seal(value: Byte) = FutureTask { runBlocking { KeystoreSecretVault(keys).seal(byteArrayOf(value)) } }
        val first = seal(1)
        val second = seal(2)
        thread { first.run() }
        try {
            assertTrue(firstGenerating.await(5, TimeUnit.SECONDS))
            val contender = thread { second.run() }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (contender.state != Thread.State.BLOCKED && !second.isDone && System.nanoTime() < deadline) {
                Thread.sleep(1)
            }
            assertTrue(contender.state == Thread.State.BLOCKED || second.isDone)
        } finally {
            releaseFirst.countDown()
        }
        val blobs = listOf(first, second).map { it.get(5, TimeUnit.SECONDS) }
        assertEquals(1, generations.get())
        val reopened = KeystoreSecretVault(keys)
        runBlocking {
            blobs.forEachIndexed { i, blob ->
                assertContentEquals(byteArrayOf((i + 1).toByte()), reopened.unseal(blob))
            }
        }
    }
}
