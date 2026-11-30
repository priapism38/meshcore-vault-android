package io.github.thatsfguy.meshcore.android.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LoginAttemptsTest {
    @Test
    fun cancelledAttemptsDelayedFinallyCannotClearARestartedLogin() = runTest {
        val attempts = LoginAttempts()
        val key = "same-peer"
        val cleanupEntered = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        var oldCleanupFinished = false
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            val owner = currentCoroutineContext().job
            attempts.start(key, owner)
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    cleanupEntered.complete(Unit)
                    releaseCleanup.await()
                }
                attempts.finish(key, owner)
                oldCleanupFinished = true
            }
        }
        assertEquals(setOf(key), attempts.inFlight.value)
        attempts.cancel(key)
        cleanupEntered.await()
        assertTrue(attempts.inFlight.value.isEmpty(), "cancel permits an immediate restart")

        val next = launch(start = CoroutineStart.UNDISPATCHED) {
            val owner = currentCoroutineContext().job
            attempts.start(key, owner)
            try {
                awaitCancellation()
            } finally {
                attempts.finish(key, owner)
            }
        }
        releaseCleanup.complete(Unit)
        first.join()
        assertTrue(oldCleanupFinished, "the stale cleanup actually ran after the restart")
        assertEquals(setOf(key), attempts.inFlight.value, "the first attempt's late finally must leave the new login busy")
        assertTrue(next.isActive)
        next.cancelAndJoin()
        assertTrue(attempts.inFlight.value.isEmpty(), "the current attempt still clears its own busy state")
    }

    @Test
    fun replacementIsPublishedBeforeTheOldAttemptsCancellationCleanup() {
        val attempts = LoginAttempts()
        val first = Job()
        val next = Job()
        val other = Job()
        attempts.start("peer", first)
        attempts.start("other-peer", other)
        var busyDuringOldCleanup: Set<String>? = null
        first.invokeOnCompletion {
            attempts.finish("peer", first)
            busyDuringOldCleanup = attempts.inFlight.value
        }

        attempts.start("peer", next)

        assertTrue(first.isCancelled)
        assertTrue(next.isActive)
        assertTrue(other.isActive)
        assertEquals(setOf("peer", "other-peer"), busyDuringOldCleanup)
        attempts.finish("peer", next)
        assertEquals(setOf("other-peer"), attempts.inFlight.value)
        attempts.clear()
        next.cancel()
    }

    @Test
    fun changingRadioClearsEveryAttemptBeforeCancellationCallbacksRun() {
        val attempts = LoginAttempts()
        val first = Job()
        val other = Job()
        val busyDuringCleanup = ArrayList<Set<String>>()
        attempts.start("peer", first)
        attempts.start("other-peer", other)
        first.invokeOnCompletion {
            attempts.finish("peer", first)
            busyDuringCleanup += attempts.inFlight.value
        }
        other.invokeOnCompletion {
            attempts.finish("other-peer", other)
            busyDuringCleanup += attempts.inFlight.value
        }

        attempts.clear()

        assertTrue(first.isCancelled)
        assertTrue(other.isCancelled)
        assertEquals(listOf(emptySet(), emptySet()), busyDuringCleanup)
        assertTrue(attempts.inFlight.value.isEmpty())
    }
}
