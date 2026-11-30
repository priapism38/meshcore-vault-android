package io.github.thatsfguy.meshcore.android

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Database consumers are children of this revocable generation. */
internal class StorageSession<T : Any>(val generation: Long, val value: T) {
    private val monitor = Any()
    private val lifetime = SupervisorJob()
    private val onRevoke = mutableListOf<() -> Unit>()
    @Volatile var active = true
        private set

    fun checkActive() {
        if (!active) throw CancellationException("Storage session closed")
    }

    fun <R> whileActive(block: () -> R): R = synchronized(monitor) {
        checkActive()
        block()
    }

    fun consumerScope(dispatcher: CoroutineDispatcher = Dispatchers.Default): CoroutineScope =
        synchronized(monitor) {
            CoroutineScope(SupervisorJob(lifetime) + dispatcher + Operation(this))
        }

    fun onRevoke(action: () -> Unit): AutoCloseable = synchronized(monitor) {
        if (active) onRevoke += action else action()
        AutoCloseable { synchronized(monitor) { onRevoke -= action } }
    }

    /** Await callers from Compose or other lifecycles as part of this session. */
    suspend fun <R> withSession(block: suspend CoroutineScope.() -> R): R {
        currentCoroutineContext().ensureActive()
        checkActive()
        if (currentCoroutineContext()[Operation]?.session === this) return coroutineScope(block)
        val work = CoroutineScope(lifetime).async(
            currentCoroutineContext().minusKey(Job) + Operation(this), start = CoroutineStart.UNDISPATCHED,
        ) {
            checkActive()
            block()
        }
        try {
            return work.await()
        } finally {
            withContext(NonCancellable) { work.cancelAndJoin() }
        }
    }

    internal fun revoke() = synchronized(monitor) {
        if (!active) return@synchronized
        active = false
        onRevoke.toList().forEach { runCatching { it() } }
        onRevoke.clear()
        lifetime.cancel()
    }

    internal suspend fun awaitStopped() { lifetime.join() }

    private class Operation(val session: StorageSession<*>) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Operation>
    }
}
