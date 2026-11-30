package io.github.thatsfguy.meshcore.android

import android.Manifest
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import io.github.thatsfguy.meshcore.android.service.MeshCoreService
import io.github.thatsfguy.meshcore.android.storage.MeshCoreDatabase
import io.github.thatsfguy.meshcore.android.ui.MeshCoreViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StorageLifecycleTest {
    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    @Test fun activityAndRestartedServiceRequireTheNewSessionAfterRevocation() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = AndroidStorage.get(context)
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            val first = storage.awaitReady("initial encrypted storage open")
            val firstVm = awaitStage("initial activity ViewModel") { activity.awaitViewModel(first) }
            val (firstBinder, firstService, oldRepository) = withBinder(context, "initial service") { binder ->
                val service = binder.awaitReady(storage, "initial service readiness")
                val repository = service.repository
                awaitStage("storage revocation and database close") { storage.lock().await() }
                assertNull(binder.readyService.value)
                assertNull(service.activeTransport.value)
                assertFalse(first.active)
                assertFalse(first.value.isOpen)
                Triple(binder, service, repository)
            }
            // stopSelf does not destroy a service while any Activity/test binding remains.
            // Wait for Android to remove it before testing a genuinely cold locked start.
            awaitServiceStopped(context, "revoked service destruction")
            val lockedBinder = withBinder(context, "cold locked service") { binder ->
                assertNotSame(firstBinder, binder)
                val error = awaitStage("cold locked service rejection") { binder.startupError.filterNotNull().first() }
                assertTrue("Cold service start must reject locked storage", error == "Encrypted storage is locked.")
                storage.retry()
                assertSame(StorageOpenState.Locked, storage.state.value)
                assertNull(binder.readyService.value)
                binder
            }
            awaitServiceStopped(context, "locked service destruction")
            awaitStage("explicit storage unlock") { storage.unlock().await() }
            val next = storage.awaitReady("replacement encrypted storage open")
            assertTrue(next.generation > first.generation)
            assertNotSame(first.value, next.value)
            assertNotSame(firstVm, awaitStage("replacement activity ViewModel") { activity.awaitViewModel(next) })
            withBinder(context, "replacement service") { binder ->
                assertNotSame(firstBinder, binder)
                assertNotSame(lockedBinder, binder)
                val service = binder.awaitReady(storage, "replacement service readiness")
                assertNotSame(firstService, service)
                assertNotSame(oldRepository, service.repository)
            }
        }
    }

    private suspend fun StorageReadiness<MeshCoreDatabase>.awaitReady(description: String): StorageSession<MeshCoreDatabase> =
        awaitStage(description) {
            when (val opened = state.first { it !is StorageOpenState.Opening }) {
                is StorageOpenState.Ready -> opened.value
                else -> throw AssertionError("$description failed: ${opened.safeDescription()}")
            }
        }

    private suspend fun MeshCoreService.LocalBinder.awaitReady(
        storage: StorageReadiness<MeshCoreDatabase>,
        description: String,
    ): MeshCoreService = awaitStage(description) {
        val (service, _) = combine(readyService, startupError) { ready, error -> ready to error }
            .first { (ready, error) -> ready != null || error != null }
        service ?: throw AssertionError("$description failed: ${storage.state.value.safeDescription()}")
    }

    private fun StorageOpenState<*>.safeDescription(): String = when (this) {
        is StorageOpenState.Unavailable -> "Unavailable(${reason.name})"
        is StorageOpenState.Ready -> "Ready"
        StorageOpenState.Locked -> "Locked"
        StorageOpenState.Opening -> "Opening"
    }

    @Suppress("DEPRECATION") // Android still exposes this app's own services to instrumentation.
    private suspend fun awaitServiceStopped(context: Context, description: String) = awaitStage(description) {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val component = ComponentName(context, MeshCoreService::class.java)
        while (manager.getRunningServices(Int.MAX_VALUE).any { it.service == component }) delay(30)
    }

    private suspend fun <T> awaitStage(description: String, block: suspend () -> T): T = try {
        // SQLCipher cold opens on CI can consume most of the old 45-second whole-test limit.
        withTimeout(120_000) { block() }
    } catch (timeout: TimeoutCancellationException) {
        throw AssertionError("Timed out waiting for $description", timeout)
    }

    private suspend fun ActivityScenario<MainActivity>.awaitViewModel(session: StorageSession<MeshCoreDatabase>): MeshCoreViewModel {
        val lookupOnly = object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T = throw AwaitingComposition()
        }
        while (true) {
            var found: MeshCoreViewModel? = null
            onActivity { activity ->
                val gate = ViewModelProvider(activity)[StorageGateViewModel::class.java]
                try {
                    found = ViewModelProvider(gate.ownerFor(session), lookupOnly)[MeshCoreViewModel::class.java]
                } catch (_: AwaitingComposition) {
                    // The UI installs its own factory on the next composition.
                }
            }
            found?.let { return it }
            delay(30)
        }
    }

    private class AwaitingComposition : RuntimeException()

    private suspend fun <T> withBinder(context: Context, description: String, block: suspend (MeshCoreService.LocalBinder) -> T): T {
        val connected = CompletableDeferred<MeshCoreService.LocalBinder>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                connected.complete(binder as MeshCoreService.LocalBinder)
            }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        check(context.bindService(Intent(context, MeshCoreService::class.java), connection, Context.BIND_AUTO_CREATE))
        return try {
            block(awaitStage("$description binding") { connected.await() })
        } finally {
            context.unbindService(connection)
        }
    }
}
