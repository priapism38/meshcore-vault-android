package io.github.thatsfguy.meshcore.engine

import kotlinx.coroutines.CoroutineDispatcher

/**
 * Durable denial bookkeeping, written before a login frame may be transmitted.
 * Only public identities and outstanding counts belong here, never credentials.
 * Implementations must atomically preserve the old record on a failed write.
 */
interface LoginPendingStore {
    /** Blocking implementations must supply a background dispatcher. */
    val dispatcher: CoroutineDispatcher? get() = null
    fun load(companionKey: String): Map<String, Int>
    fun sent(companionKey: String, nodeKey: String)
    fun settled(companionKey: String, nodeKey: String)

    /** In-memory implementation for platforms without an Android service journal. */
    class Memory : LoginPendingStore {
        private val lock = RadioLock()
        private val pending = LinkedHashMap<String, LinkedHashMap<String, Int>>()

        override fun load(companionKey: String): Map<String, Int> = lock.withLock {
            pending[companionKey]?.toMap() ?: emptyMap()
        }

        override fun sent(companionKey: String, nodeKey: String) = lock.withLock {
            check(companionKey in pending || pending.size < MAX_COMPANIONS)
            val nodes = pending.getOrPut(companionKey) { LinkedHashMap() }
            check(nodeKey in nodes || nodes.size < MAX_NODES)
            nodes[nodeKey] = (nodes[nodeKey] ?: 0).also { check(it < Int.MAX_VALUE) } + 1
        }

        override fun settled(companionKey: String, nodeKey: String) = lock.withLock {
            val nodes = checkNotNull(pending[companionKey])
            val count = checkNotNull(nodes[nodeKey])
            if (count == 1) nodes.remove(nodeKey) else nodes[nodeKey] = count - 1
            if (nodes.isEmpty()) pending.remove(companionKey)
            Unit
        }
    }

    companion object {
        const val MAX_COMPANIONS = 16
        const val MAX_NODES = 256
    }
}
