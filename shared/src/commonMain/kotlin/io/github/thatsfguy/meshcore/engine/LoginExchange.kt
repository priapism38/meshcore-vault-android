package io.github.thatsfguy.meshcore.engine

import io.github.thatsfguy.meshcore.protocol.DeviceEvent
import io.github.thatsfguy.meshcore.util.toHex
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex

/**
 * Login pushes have no request id. Keep unresolved sends bound to the credential
 * that produced them so a delayed success can never validate a replacement
 * password. Restored debt deliberately has no credential binding and blocks
 * new credentials until its owed outcomes settle. All state access is under
 * the owner's radio lock. The engine performs durable I/O between preparing
 * and committing these short in-memory transitions, outside that lock.
 */
internal class LoginExchange(
    private val allowCredentials: Boolean = true,
    restoredPending: Map<String, Int> = emptyMap(),
) {
    val mutex = Mutex()

    class Attempt(val keyHex: String, val credential: ByteArray) {
        val outcome = CompletableDeferred<DeviceEvent>()
    }

    class Settlement internal constructor(val keyHex: String, internal val token: Any, internal val event: DeviceEvent)

    private class Pending(val credential: ByteArray?, var count: Int)
    private val pending = LinkedHashMap<String, Pending>().apply {
        require(restoredPending.size <= LoginPendingStore.MAX_NODES)
        for ((key, count) in restoredPending) {
            require(count > 0)
            put(key, Pending(null, count))
        }
    }
    private var active: Attempt? = null

    fun canStart(keyHex: String, credential: ByteArray): Boolean {
        if (!allowCredentials) return false
        val previous = pending[keyHex]
        return if (previous != null) previous.credential?.contentEquals(credential) == true
        else pending.size < LoginPendingStore.MAX_NODES
    }

    fun sent(attempt: Attempt) {
        check(canStart(attempt.keyHex, attempt.credential))
        val previous = pending[attempt.keyHex]
        if (previous == null) pending[attempt.keyHex] = Pending(attempt.credential, 1)
        else previous.count++
        active = attempt
    }

    fun finished(attempt: Attempt) {
        if (active === attempt) active = null
        attempt.outcome.cancel()
    }

    fun settlement(event: DeviceEvent, knownKeys: Collection<String>): Settlement? {
        val key = when (event) {
            is DeviceEvent.LoginSuccess -> {
                // Firmware sends a six-byte prefix. Empty, shortened or
                // ambiguous identities cannot authorize an app-side session.
                if (event.pubKeyPrefix.size != 6) return null
                val prefix = event.pubKeyPrefix.toHex()
                val matches = pending.keys.filter { it.startsWith(prefix) }
                val candidate = matches.singleOrNull() ?: return null
                if (knownKeys.any { it != candidate && it.startsWith(prefix) }) return null
                candidate
            }
            DeviceEvent.LoginFail -> {
                // A failure does not even identify the node. Once different
                // nodes have unanswered sends, no failure can settle either.
                pending.keys.singleOrNull() ?: return null
            }
            else -> return null
        }
        return pending[key]?.let { Settlement(key, it, event) }
    }

    fun isCurrent(settlement: Settlement): Boolean = pending[settlement.keyHex] === settlement.token

    fun settled(settlement: Settlement) {
        check(isCurrent(settlement))
        val owed = checkNotNull(pending[settlement.keyHex])
        if (--owed.count == 0) pending.remove(settlement.keyHex)
        active?.takeIf {
            it.keyHex == settlement.keyHex && owed.credential?.contentEquals(it.credential) == true
        }?.outcome?.complete(settlement.event)
    }

    /** Convenience for pure in-memory tests; production commits only after durable settlement. */
    fun receive(event: DeviceEvent, knownKeys: Collection<String>) {
        settlement(event, knownKeys)?.let(::settled)
    }
}

internal class LoginPersistenceException(cause: Exception) : Exception("Login safety record unavailable", cause)
