package io.github.thatsfguy.meshcore.platform

import io.github.thatsfguy.meshcore.transport.Transport

/** A connected BLE link's measured, single-write budget. This says nothing about firmware commands. */
interface PassiveBleTransport : Transport {
    val passiveBleConnection: PassiveBleConnection?
}

/**
 * A lease for one BLE connection and one negotiated ATT MTU. Ending it synchronously revokes
 * registered consumers. A reconnect or MTU change must create a new lease, even for the same device.
 */
class PassiveBleConnection(negotiatedAttMtu: Int) {
    private val monitor = Any()
    private var live = true
    private val listeners = mutableListOf<() -> Unit>()

    init { require(negotiatedAttMtu in 23..517) { "Invalid negotiated ATT MTU" } }

    val maxWriteBytes: Int = maxOf(negotiatedAttMtu - 3, 20)
    val active: Boolean get() = synchronized(monitor) { live }

    /** Registration is atomic with [end]; already-ended leases notify immediately. */
    fun onEnd(action: () -> Unit): AutoCloseable {
        val ended = synchronized(monitor) {
            if (live) { listeners += action; false } else true
        }
        // Never call a consumer while holding the lease lock: consumers have their own locks.
        if (ended) action()
        return AutoCloseable { synchronized(monitor) { listeners -= action } }
    }

    fun end() {
        val pending = synchronized(monitor) {
            if (!live) return
            live = false
            listeners.toList().also { listeners.clear() }
        }
        pending.forEach { runCatching { it() } }
    }
}
