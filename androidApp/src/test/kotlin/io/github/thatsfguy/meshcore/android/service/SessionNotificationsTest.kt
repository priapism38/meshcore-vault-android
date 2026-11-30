package io.github.thatsfguy.meshcore.android.service

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionNotificationsTest {
    @Test
    fun revocationClearsExistingPreviewsAndRejectsLatePublications() {
        val visible = mutableListOf("previous message")
        val notifications = SessionNotifications({ true }, { visible.clear() })
        notifications.revoke()
        notifications.post { visible += "late message" }
        assertTrue(visible.isEmpty())
    }

    @Test
    fun inactiveSessionCannotPublishBeforeRevocationCallbackRuns() {
        var active = true
        val visible = mutableListOf<String>()
        val notifications = SessionNotifications({ active }, { visible.clear() })
        notifications.post { visible += "current message" }
        assertEquals(listOf("current message"), visible)
        active = false
        notifications.post { visible += "late message" }
        assertEquals(listOf("current message"), visible)
        notifications.revoke()
        assertTrue(visible.isEmpty())
    }

    @Test
    fun cancelsKnownIdsEvenWhenAndroidHasNotMadeThemActiveYet() {
        val operations = mutableListOf<String>()
        val notifications = SessionNotifications(
            sessionActive = { true },
            cancelAll = { operations += "enumerate persisted" },
            cancel = { operations += "cancel $it" },
        )
        notifications.post(1001) { operations += "enqueue 1001" }
        notifications.post(1001) { operations += "enqueue 1001" }
        notifications.revoke()

        assertEquals(listOf("enqueue 1001", "enqueue 1001", "cancel 1001", "enumerate persisted"), operations)
    }

    @Test
    fun ordinaryServiceStopPreservesPreviewsUntilTheSessionIsRevoked() {
        val visible = mutableListOf<String>()
        val notifications = SessionNotifications({ true }, { visible.clear() })
        notifications.post { visible += "unread message" }
        notifications.revoke(clearExisting = false)
        notifications.post { visible += "late post" }
        assertEquals(listOf("unread message"), visible)

        notifications.revoke()
        assertTrue(visible.isEmpty())
    }

    @Test
    fun notificationFailureCannotPreventOtherCancellationOrFuturePublicationFence() {
        val canceled = mutableListOf<Int>()
        var enumerated = false
        val notifications = SessionNotifications(
            { true },
            { enumerated = true; error("binder failed") },
            { canceled += it; if (it == 1001) error("cancel failed") },
        )
        notifications.post(1001) {}
        notifications.post(1002) {}
        notifications.revoke()
        notifications.post(1003) { error("revoked post ran") }

        assertEquals(listOf(1001, 1002), canceled)
        assertTrue(enumerated)
    }

    @Test
    fun revocationWaitsForAnInFlightPostThenCancelsIt() {
        val active = AtomicBoolean(true)
        val visible = mutableListOf<String>()
        val enteredPost = CountDownLatch(1)
        val releasePost = CountDownLatch(1)
        val enteredRevoke = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        val notifications = SessionNotifications(active::get, { visible.clear() })
        try {
            val posting = executor.submit {
                notifications.post {
                    enteredPost.countDown()
                    check(releasePost.await(5, TimeUnit.SECONDS))
                    visible += "in flight message"
                }
            }
            assertTrue(enteredPost.await(5, TimeUnit.SECONDS))
            val revoking = executor.submit {
                active.set(false)
                enteredRevoke.countDown()
                notifications.revoke()
            }
            assertTrue(enteredRevoke.await(5, TimeUnit.SECONDS))
            assertFalse(revoking.isDone)
            releasePost.countDown()
            posting.get(5, TimeUnit.SECONDS)
            revoking.get(5, TimeUnit.SECONDS)
            notifications.post { visible += "after revocation" }
            assertTrue(visible.isEmpty())
        } finally {
            releasePost.countDown()
            executor.shutdownNow()
        }
    }
}
