package io.github.thatsfguy.meshcore.android

import io.github.thatsfguy.meshcore.android.storage.StorageFailureReason
import io.github.thatsfguy.meshcore.android.storage.StorageUnavailableException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

@OptIn(ExperimentalCoroutinesApi::class)
class StorageReadinessTest {
    @Test
    fun denialClearsPreviewsWithoutAServiceAndCallbackFailureCannotPreventLock() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val authorization = StorageAuthorization.Memory()
        var denied = 0
        var closes = 0
        val readiness = StorageReadiness(this, { Any() }, dispatcher,
            close = { closes++ }, authorization = authorization,
            onDenied = { denied++; error("notification binder unavailable") })
        readiness.retry()
        advanceUntilIdle()
        readiness.lock().await()

        assertTrue(denied > 0)
        assertEquals(1, closes)
        assertFalse(authorization.isAuthorized())
        assertIs<StorageOpenState.Locked>(readiness.state.value)
    }

    @Test
    fun unavailableAndPersistentlyLockedColdStartsInvokeDenialCleanup() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var unavailableCleanup = 0
        val unavailable = StorageReadiness<Any>(this,
            { throw StorageUnavailableException(StorageFailureReason.DEVICE_LOCKED) }, dispatcher,
            onDenied = { unavailableCleanup++ })
        unavailable.retry()
        advanceUntilIdle()
        assertEquals(1, unavailableCleanup)
        assertIs<StorageOpenState.Unavailable>(unavailable.state.value)

        var lockedCleanup = 0
        val authorization = StorageAuthorization.Memory().apply { revoke() }
        val locked = StorageReadiness(this, { Any() }, dispatcher,
            authorization = authorization, onDenied = { lockedCleanup++ })
        locked.retry()
        advanceUntilIdle()
        assertEquals(1, lockedCleanup)
        assertIs<StorageOpenState.Locked>(locked.state.value)
    }

    @Test
    fun cancellingAQueuedLockReceiptCannotCancelRevocationOrClose() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val authorization = StorageAuthorization.Memory()
        var closes = 0
        val readiness = StorageReadiness(this, { Any() }, dispatcher, { closes++ },
            authorization, lifecycleDispatcher = dispatcher)
        readiness.retry()
        advanceUntilIdle()
        val receipt = readiness.lock()
        receipt.cancel()
        advanceUntilIdle()
        assertEquals(1, closes)
        assertFalse(authorization.isAuthorized())
        assertIs<StorageOpenState.Locked>(readiness.state.value)
        readiness.retry()
        advanceUntilIdle()
        assertEquals(1, closes)
    }

    @Test
    fun lifecycleCallbacksApplyOnTheirOwnerDispatcherBeforeLockCompletes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val readiness = StorageReadiness(this, { Any() }, dispatcher, lifecycleDispatcher = dispatcher)
        readiness.retry()
        advanceUntilIdle()
        val session = assertIs<StorageOpenState.Ready<Any>>(readiness.state.value).value
        var revoked = false
        session.onRevoke { revoked = true }
        val locking = readiness.lock()
        assertFalse(revoked)
        locking.await()
        assertTrue(revoked)
        assertFalse(session.active)
        assertIs<StorageOpenState.Locked>(readiness.state.value)
    }

    @Test
    fun repeatedRetriesAndSimultaneousClientsShareOneSession() = runTest {
        var calls = 0
        val database = Any()
        val readiness = StorageReadiness(this, { calls++; database }, StandardTestDispatcher(testScheduler))
        val activity = readiness.client(backgroundScope)
        val service = readiness.client(backgroundScope)
        repeat(20) { readiness.retry() }
        assertEquals(0, calls)
        advanceUntilIdle()
        val session = assertIs<StorageOpenState.Ready<Any>>(readiness.state.value).value
        assertSame(database, session.value)
        repeat(20) { readiness.retry() }
        advanceUntilIdle()
        assertEquals(1, calls)
        activity.close()
        service.close()
        readiness.lock().await()
    }

    @Test
    fun failureClassificationDeterminesWhetherRetryMayOpenAgain() = runTest {
        for (reason in StorageFailureReason.entries) {
            var calls = 0
            val readiness = StorageReadiness<Any>(this, {
                calls++
                throw StorageUnavailableException(reason, IllegalStateException("private path and key"))
            }, StandardTestDispatcher(testScheduler))
            readiness.retry()
            advanceUntilIdle()
            val failure = assertIs<StorageOpenState.Unavailable>(readiness.state.value)
            assertEquals(reason, failure.reason)
            assertEquals(reason.safeMessage, failure.message)
            assertFalse("private path" in failure.message)
            readiness.retry()
            advanceUntilIdle()
            assertEquals(if (reason.canRetry) 2 else 1, calls, reason.name)
        }
    }

    @Test
    fun temporaryDeviceLockCanBeRetriedSuccessfully() = runTest {
        var locked = true
        val readiness = StorageReadiness(this, {
            if (locked) throw StorageUnavailableException(StorageFailureReason.DEVICE_LOCKED)
            Any()
        }, StandardTestDispatcher(testScheduler))
        readiness.retry()
        advanceUntilIdle()
        assertIs<StorageOpenState.Unavailable>(readiness.state.value)
        locked = false
        readiness.retry()
        advanceUntilIdle()
        assertIs<StorageOpenState.Ready<Any>>(readiness.state.value)
        readiness.lock().await()
    }

    @Test
    fun unexpectedExceptionsExposeOnlyTheSafeUnknownMessage() = runTest {
        val readiness = StorageReadiness<Any>(this, {
            error("private database path and key bytes")
        }, StandardTestDispatcher(testScheduler))
        readiness.retry()
        advanceUntilIdle()
        assertEquals(StorageFailureReason.UNKNOWN.safeMessage,
            assertIs<StorageOpenState.Unavailable>(readiness.state.value).message)
    }

    @Test
    fun lockDuringNativeOpenPersistsDenialBeforeWaitingAndClosesTheLateResult() = runTest {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val denied = CountDownLatch(1)
        val closes = AtomicInteger()
        val authorization = object : StorageAuthorization {
            override fun isAuthorized() = true
            override fun revoke() { denied.countDown() }
            override fun authorize() = Unit
        }
        val readiness = StorageReadiness(this, {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            Any()
        }, Dispatchers.IO, { closes.incrementAndGet() }, authorization)
        try {
            readiness.retry()
            runCurrent()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val closing = readiness.lock()
            runCurrent()
            assertIs<StorageOpenState.Locked>(readiness.state.value)
            assertTrue(denied.await(5, TimeUnit.SECONDS), "deny must not wait for the native opener")
            assertFalse(closing.isCompleted)
            repeat(20) { readiness.retry() }
            release.countDown()
            closing.await()
            assertEquals(1, closes.get())
            assertIs<StorageOpenState.Locked>(readiness.state.value)
        } finally { release.countDown() }
    }

    @Test
    fun serviceDestructionDuringOpenClosesUnobservedResult() = runTest {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CompletableDeferred<Unit>()
        val serviceScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val readiness = StorageReadiness(this, {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            Any()
        }, Dispatchers.IO, { closed.complete(Unit) })
        val service = readiness.client(serviceScope)
        try {
            readiness.retry()
            runCurrent()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            service.close()
            serviceScope.cancel()
            release.countDown()
            closed.await()
            assertFalse(readiness.state.value is StorageOpenState.Ready)
        } finally { release.countDown(); service.close(); serviceScope.cancel() }
    }

    @Test
    fun destroyingOneOfTwoOpenersDoesNotRevokeTheOther() = runTest {
        val readiness = StorageReadiness(this, { Any() }, StandardTestDispatcher(testScheduler))
        val activity = readiness.client(backgroundScope)
        val service = readiness.client(backgroundScope)
        readiness.retry()
        service.close()
        advanceUntilIdle()
        assertIs<StorageOpenState.Ready<Any>>(readiness.state.value)
        activity.close()
        readiness.lock().await()
    }

    @Test
    fun closeWaitsForRepositoryAndCallerOwnedWorkToStop() = runTest {
        val events = mutableListOf<String>()
        val cleanup = CompletableDeferred<Unit>()
        val readiness = StorageReadiness(this, { Any() }, StandardTestDispatcher(testScheduler),
            { events += "database closed" })
        readiness.retry()
        advanceUntilIdle()
        val session = assertIs<StorageOpenState.Ready<Any>>(readiness.state.value).value
        val caller = launch {
            session.withSession {
                try {
                    events += "repository started"
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        cleanup.await()
                        events += "repository stopped"
                    }
                }
            }
        }
        runCurrent()
        val closing = readiness.lock()
        runCurrent()
        assertFalse(session.active)
        assertFalse(closing.isCompleted)
        assertEquals(listOf("repository started"), events)
        cleanup.complete(Unit)
        closing.await()
        caller.join()
        assertEquals(listOf("repository started", "repository stopped", "database closed"), events)
        var calls = 0
        session.consumerScope(StandardTestDispatcher(testScheduler)).launch { calls++ }
        try { session.withSession { calls++ } } catch (_: CancellationException) { }
        advanceUntilIdle()
        assertEquals(0, calls)
    }

    @Test
    fun callerCancellationAlsoAwaitsItsSessionOperationCleanup() = runTest {
        val session = StorageSession(1, Any())
        val cleaned = CompletableDeferred<Unit>()
        val caller = launch {
            session.withSession {
                try { awaitCancellation() } finally { cleaned.complete(Unit) }
            }
        }
        runCurrent()
        caller.cancel()
        caller.join()
        assertTrue(cleaned.isCompleted)
        session.revoke()
        session.awaitStopped()
    }

    @Test
    fun explicitUnlockCreatesAFreshGenerationAndDatabase() = runTest {
        var opens = 0
        val readiness = StorageReadiness(this, { opens++; Any() }, StandardTestDispatcher(testScheduler))
        readiness.retry()
        advanceUntilIdle()
        val first = assertIs<StorageOpenState.Ready<Any>>(readiness.state.value).value
        readiness.lock().await()
        repeat(10) { readiness.retry() }
        advanceUntilIdle()
        assertEquals(1, opens)
        readiness.unlock().await()
        advanceUntilIdle()
        val second = assertIs<StorageOpenState.Ready<Any>>(readiness.state.value).value
        assertTrue(second.generation > first.generation)
        assertNotSame(first.value, second.value)
        assertFalse(first.active)
        readiness.lock().await()
    }

    @Test
    fun laterLockSupersedesQueuedUnlockAndRepeatedLocksAwaitPriorClose() = runTest {
        val cleanup = CompletableDeferred<Unit>()
        val readiness = StorageReadiness(this, { Any() }, StandardTestDispatcher(testScheduler))
        readiness.retry()
        advanceUntilIdle()
        val session = assertIs<StorageOpenState.Ready<Any>>(readiness.state.value).value
        session.consumerScope(StandardTestDispatcher(testScheduler)).launch {
            try { awaitCancellation() } finally { withContext(NonCancellable) { cleanup.await() } }
        }
        runCurrent()
        val first = readiness.lock()
        val unlocking = readiness.unlock()
        val last = readiness.lock()
        runCurrent()
        assertFalse(first.isCompleted)
        assertFalse(last.isCompleted)
        cleanup.complete(Unit)
        last.await()
        unlocking.await()
        assertTrue(first.isCompleted)
        readiness.retry()
        advanceUntilIdle()
        assertIs<StorageOpenState.Locked>(readiness.state.value)
    }

    @Test
    fun failedDurableRevocationIsReportedAndStillStopsAndClosesTheSession() = runTest {
        val lifetime = SupervisorJob()
        val scope = CoroutineScope(lifetime + StandardTestDispatcher(testScheduler))
        var closed = false
        val authorization = object : StorageAuthorization {
            override fun isAuthorized() = true
            override fun revoke() { error("storage full") }
            override fun authorize() = Unit
        }
        val readiness = StorageReadiness(scope, { Any() }, StandardTestDispatcher(testScheduler),
            { closed = true }, authorization)
        readiness.retry()
        advanceUntilIdle()
        val locking = readiness.lock()
        val result = async { runCatching { locking.await() } }
        advanceUntilIdle()
        assertTrue(result.await().isFailure)
        assertTrue(closed)
        assertIs<StorageOpenState.Locked>(readiness.state.value)
        lifetime.cancel()
    }
}
