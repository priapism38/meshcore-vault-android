package io.github.thatsfguy.meshcore.engine

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/** Small, non-suspending lifecycle/publication sections shared with detach(). */
internal class RadioLock {
    private val monitor = SynchronizedObject()

    fun <T> withLock(block: () -> T): T = synchronized(monitor, block)
}
