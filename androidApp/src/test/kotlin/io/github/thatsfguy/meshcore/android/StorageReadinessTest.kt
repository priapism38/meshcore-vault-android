package io.github.thatsfguy.meshcore.android

import io.github.thatsfguy.meshcore.android.storage.StorageUnavailableException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class StorageReadinessTest {
    @Test
    fun `normal UI readiness is withheld until the opener finishes`() = runTest {
        var calls = 0
        val database = Any()
        val readiness = StorageReadiness(
            this,
            { calls++; database },
            StandardTestDispatcher(testScheduler),
        )

        readiness.retry()
        readiness.retry()
        assertEquals(0, calls, "retry must not do blocking key or database IO inline")
        assertIs<StorageOpenState.Opening>(readiness.state.value)
        advanceUntilIdle()
        assertEquals(1, calls)
        assertSame(database, assertIs<StorageOpenState.Ready<Any>>(readiness.state.value).value)

        readiness.retry()
        advanceUntilIdle()
        assertEquals(1, calls, "foreground and unlock events must not reopen a ready database")
    }

    @Test
    fun `a failed open stays unavailable until an explicit retry succeeds`() = runTest {
        var locked = true
        var calls = 0
        val readiness = StorageReadiness(
            this,
            {
                calls++
                if (locked) throw StorageUnavailableException("Unlock the device and retry.")
                "opened database"
            },
            StandardTestDispatcher(testScheduler),
        )

        readiness.retry()
        advanceUntilIdle()
        assertEquals(
            "Unlock the device and retry.",
            assertIs<StorageOpenState.Unavailable>(readiness.state.value).message,
        )
        advanceUntilIdle()
        assertEquals(1, calls, "unavailability must not create an automatic retry loop")

        locked = false
        readiness.retry()
        assertIs<StorageOpenState.Opening>(readiness.state.value)
        advanceUntilIdle()
        assertEquals("opened database", assertIs<StorageOpenState.Ready<String>>(readiness.state.value).value)
        assertEquals(2, calls)
    }

    @Test
    fun `unexpected exception details are never shown`() = runTest {
        val readiness = StorageReadiness<Any>(
            this,
            { throw IllegalStateException("private database path and secret key bytes") },
            StandardTestDispatcher(testScheduler),
        )
        readiness.retry()
        advanceUntilIdle()

        val message = assertIs<StorageOpenState.Unavailable>(readiness.state.value).message
        assertEquals(StorageReadiness.UNAVAILABLE_MESSAGE, message)
        assertFalse("private database" in message)
        assertFalse("secret key" in message)
    }

    @Test
    fun `blocking IO does not block retry callers or publish readiness after cancellation`() = runTest {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val lifetime = SupervisorJob()
        val scope = CoroutineScope(lifetime + StandardTestDispatcher(testScheduler))
        val readiness = StorageReadiness(
            scope,
            {
                calls.incrementAndGet()
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "Test opener was not released" }
                Any()
            },
            Dispatchers.IO,
        )
        try {
            readiness.retry()
            runCurrent()
            assertTrue(entered.await(5, TimeUnit.SECONDS), "IO opener did not start")
            repeat(10) { readiness.retry() }
            assertEquals(1, calls.get(), "unlock, foreground and button retries must coalesce")
            assertIs<StorageOpenState.Opening>(readiness.state.value)

            lifetime.cancel()
            release.countDown()
            lifetime.join()
            assertIs<StorageOpenState.Opening>(readiness.state.value)
        } finally {
            release.countDown()
            lifetime.cancelAndJoin()
        }
    }
}
