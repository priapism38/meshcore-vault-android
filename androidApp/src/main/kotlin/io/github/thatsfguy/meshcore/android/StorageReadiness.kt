package io.github.thatsfguy.meshcore.android

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import io.github.thatsfguy.meshcore.android.storage.MeshCoreDatabase
import io.github.thatsfguy.meshcore.android.storage.StorageFailureReason
import io.github.thatsfguy.meshcore.android.storage.StorageUnavailableException
import io.github.thatsfguy.meshcore.android.service.MESSAGE_NOTIFICATION_CHANNEL
import io.github.thatsfguy.meshcore.android.service.clearMessageNotifications
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal sealed interface StorageOpenState<out T : Any> {
    data object Opening : StorageOpenState<Nothing>
    data class Ready<T : Any>(val value: StorageSession<T>) : StorageOpenState<T>
    data object Locked : StorageOpenState<Nothing>
    data class Unavailable(val reason: StorageFailureReason) : StorageOpenState<Nothing> {
        val message: String get() = reason.safeMessage
    }
}

/** One owner serializes every open and close, including non-cancellable native opens. */
internal class StorageReadiness<T : Any>(
    private val scope: CoroutineScope,
    private val open: () -> T,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val close: (T) -> Unit = {},
    private val authorization: StorageAuthorization = StorageAuthorization.Memory(),
    private val lifecycleDispatcher: CoroutineDispatcher? = null,
    private val onDenied: () -> Unit = {},
) {
    private val monitor = Any()
    private val transitions = Mutex()
    private val authorizationTransitions = Mutex()
    private val mutableState = MutableStateFlow<StorageOpenState<T>>(StorageOpenState.Opening)
    val state: StateFlow<StorageOpenState<T>> = mutableState
    private var opening: Job? = null
    private var generation = 0L
    private var revoked = false
    private var session: StorageSession<T>? = null
    private var clients = 0
    private var controlOrder = 0L
    private var lastControl: Deferred<Unit>? = null
    private val pendingRevocations = mutableListOf<StorageSession<T>>()

    /** A destroyed opener may not leave an unobserved native open published. */
    fun client(owner: CoroutineScope): AutoCloseable {
        synchronized(monitor) { clients++ }
        var released = false
        val release = {
            synchronized(monitor) {
                if (!released) {
                    released = true
                    clients--
                    if (clients == 0 && opening?.isActive == true && session == null) {
                        generation++
                        opening?.cancel()
                        mutableState.value = StorageOpenState.Unavailable(StorageFailureReason.UNKNOWN)
                        notifyDenied()
                    }
                }
            }
        }
        val completion = owner.coroutineContext[Job]?.invokeOnCompletion { release() }
        return AutoCloseable { completion?.dispose(); release() }
    }

    fun retry() = synchronized(monitor) {
        if (revoked || session != null || opening?.isActive == true || !scope.isActive) return@synchronized
        val previous = mutableState.value
        if (previous is StorageOpenState.Unavailable && !previous.reason.canRetry) return@synchronized
        val requestedGeneration = ++generation
        mutableState.value = StorageOpenState.Opening
        opening = scope.launch {
            transitions.withLock {
                var candidate: T? = null
                try {
                    // Keep ownership of the result even if the requesting lifecycle
                    // is cancelled while SQLCipher is doing blocking native work.
                    withContext(ioDispatcher + NonCancellable) {
                        authorizationTransitions.withLock {
                            synchronized(monitor) {
                                if (revoked || requestedGeneration != generation) throw SessionLockedException()
                            }
                            if (!authorization.isAuthorized()) throw SessionLockedException()
                        }
                        candidate = open()
                    }
                    synchronized(monitor) {
                        if (!revoked && requestedGeneration == generation && isActive) {
                            val opened = StorageSession(requestedGeneration, checkNotNull(candidate))
                            session = opened
                            candidate = null
                            mutableState.value = StorageOpenState.Ready(opened)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: SessionLockedException) {
                    synchronized(monitor) {
                        if (requestedGeneration == generation) {
                            revoked = true
                            mutableState.value = StorageOpenState.Locked
                            notifyDenied()
                        }
                    }
                } catch (failure: Exception) {
                    synchronized(monitor) {
                        if (!revoked && requestedGeneration == generation) {
                            mutableState.value = StorageOpenState.Unavailable(
                                (failure as? StorageUnavailableException)?.reason ?: StorageFailureReason.UNKNOWN,
                            )
                            notifyDenied()
                        }
                    }
                } finally {
                    candidate?.let { abandoned ->
                        withContext(ioDispatcher + NonCancellable) { close(abandoned) }
                    }
                }
            }
        }
    }

    /** Android applies revocation on main; completion also awaits durable denial and Room close. */
    fun lock(): Deferred<Unit> = synchronized(monitor) {
        ++controlOrder
        val old = run {
            revoked = true
            generation++
            opening?.cancel()
            session.also { session = null; if (it != null) pendingRevocations += it }
        }
        enqueueControl(
            beforeStart = {
                if (lifecycleDispatcher?.isDispatchNeeded(scope.coroutineContext) != true) applyRevocations()
            },
            onStart = ::applyRevocations,
        ) {
            // Persist denial before waiting for a possibly slow native open.
            try {
                withContext(ioDispatcher) { authorizationTransitions.withLock { authorization.revoke() } }
            } finally {
                transitions.withLock {
                    try {
                        old?.awaitStopped()
                    } finally {
                        old?.let { withContext(ioDispatcher) { close(it.value) } }
                    }
                }
            }
        }
    }

    /** Reserved for an explicit unlock authorization, never a foreground retry. */
    fun unlock(): Deferred<Unit> = synchronized(monitor) {
        val requestedOrder = ++controlOrder
        enqueueControl {
            if (synchronized(monitor) { requestedOrder == controlOrder && (revoked || session == null) }) {
                withContext(ioDispatcher) { authorizationTransitions.withLock { authorization.authorize() } }
                synchronized(monitor) {
                    if (requestedOrder == controlOrder) {
                        revoked = false
                        mutableState.value = StorageOpenState.Opening
                        retry()
                    }
                }
            }
        }
    }

    private fun applyRevocations() = synchronized(monitor) {
        mutableState.value = StorageOpenState.Locked
        pendingRevocations.toList().forEach { it.revoke() }
        pendingRevocations.clear()
        notifyDenied()
    }

    private fun notifyDenied() {
        // Notification/binder failures must never interrupt revocation,
        // durable denial, or closing the encrypted database.
        runCatching { onDenied() }
    }

    private fun enqueueControl(
        beforeStart: () -> Unit = {},
        onStart: () -> Unit = {},
        action: suspend () -> Unit,
    ): Deferred<Unit> {
        val previous = lastControl
        val next = scope.async(start = CoroutineStart.LAZY) {
            withContext(NonCancellable) {
                onStart()
                previous?.join()
                action()
            }
        }
        lastControl = next
        // Waiting or cancelling a receipt never owns the lifecycle transition.
        val receipt = CompletableDeferred<Unit>()
        next.invokeOnCompletion { failure ->
            synchronized(monitor) { if (lastControl === next) lastControl = null }
            if (failure == null) receipt.complete(Unit) else receipt.completeExceptionally(failure)
        }
        beforeStart()
        next.start()
        return receipt
    }

    private class SessionLockedException : Exception()
}

/** Process ownership is independent of either Android entry point. */
internal object AndroidStorage {
    @Volatile private var instance: StorageReadiness<MeshCoreDatabase>? = null

    fun get(context: Context): StorageReadiness<MeshCoreDatabase> = instance ?: synchronized(this) {
        instance ?: context.applicationContext.let { app ->
            val notifications = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // Covers Activity-only cold starts too: OS previews outlive
            // the process and storage authorization has not been checked.
            notifications.clearMessageNotifications(MESSAGE_NOTIFICATION_CHANNEL)
            StorageReadiness(
                CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
                { MeshCoreDatabase.openEncrypted(app) },
                close = MeshCoreDatabase::closeEncrypted,
                authorization = FileStorageAuthorization(app.noBackupFilesDir),
                lifecycleDispatcher = Dispatchers.Main.immediate,
                onDenied = { notifications.clearMessageNotifications(MESSAGE_NOTIFICATION_CHANNEL) },
            ).also { instance = it }
        }
    }
}

internal class StorageGateViewModel(app: Application) : AndroidViewModel(app) {
    private val readiness = AndroidStorage.get(app)
    private val client = readiness.client(viewModelScope)
    val state = readiness.state
    private var sessionOwner: SessionOwner? = null
    private var ownerRegistration: AutoCloseable? = null

    /** Retained across Activity recreation, replaced and cleared on revocation. */
    fun ownerFor(session: StorageSession<MeshCoreDatabase>): ViewModelStoreOwner {
        session.checkActive()
        sessionOwner?.takeIf { it.generation == session.generation }?.let { return it }
        clearSessionOwner()
        return SessionOwner(session.generation).also { owner ->
            sessionOwner = owner
            ownerRegistration = session.onRevoke { clearSessionOwner() }
        }
    }

    private fun clearSessionOwner() {
        ownerRegistration?.close()
        ownerRegistration = null
        sessionOwner?.viewModelStore?.clear()
        sessionOwner = null
    }

    init { retry() }

    fun retry() = readiness.retry()

    override fun onCleared() {
        client.close()
        clearSessionOwner()
        super.onCleared()
    }

    private class SessionOwner(val generation: Long) : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }
}
