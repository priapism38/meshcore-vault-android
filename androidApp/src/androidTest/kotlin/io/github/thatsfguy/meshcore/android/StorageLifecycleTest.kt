package io.github.thatsfguy.meshcore.android

import android.Manifest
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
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
            withTimeout(45_000) {
                val first = storage.awaitReady()
                val firstVm = activity.awaitViewModel(first)
                val oldRepository = withBinder(context) { binder ->
                    val service = binder.readyService.filterNotNull().first()
                    val repository = service.repository
                    storage.lock().await()
                    assertNull(binder.readyService.value)
                    assertNull(service.activeTransport.value)
                    assertFalse(first.active)
                    assertFalse(first.value.isOpen)
                    repository
                }
                withBinder(context) { binder ->
                    binder.startupError.filterNotNull().first()
                    storage.retry()
                    assertSame(StorageOpenState.Locked, storage.state.value)
                    assertNull(binder.readyService.value)
                }
                storage.unlock().await()
                val next = storage.awaitReady()
                assertTrue(next.generation > first.generation)
                assertNotSame(first.value, next.value)
                assertNotSame(firstVm, activity.awaitViewModel(next))
                withBinder(context) { binder ->
                    assertNotSame(oldRepository, binder.readyService.filterNotNull().first().repository)
                }
            }
        }
    }

    private suspend fun StorageReadiness<MeshCoreDatabase>.awaitReady() =
        state.filterIsInstance<StorageOpenState.Ready<MeshCoreDatabase>>().first().value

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

    private suspend fun <T> withBinder(context: Context, block: suspend (MeshCoreService.LocalBinder) -> T): T {
        val connected = CompletableDeferred<MeshCoreService.LocalBinder>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                connected.complete(binder as MeshCoreService.LocalBinder)
            }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        check(context.bindService(Intent(context, MeshCoreService::class.java), connection, Context.BIND_AUTO_CREATE))
        return try { block(connected.await()) } finally { context.unbindService(connection) }
    }
}
