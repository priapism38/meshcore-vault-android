package io.github.thatsfguy.meshcore.android.storage

import io.github.thatsfguy.meshcore.protocol.ConfigBackup

/** Decrypted channel keys owned by exactly one restore, never by the repository. */
class RestoredChannelKeys internal constructor() : AutoCloseable {
    private val keys = LinkedHashMap<Int, ByteArray>()

    internal fun put(index: Int, key: ByteArray) {
        require(index in 0..255 && key.size == 16)
        keys.put(index, key)?.fill(0)
    }

    /** Consume and erase each key even when the radio write is cancelled. */
    suspend fun writeTo(
        channels: List<ConfigBackup.BackupChannel>,
        write: suspend (ConfigBackup.BackupChannel, ByteArray) -> Boolean,
    ): Int {
        var written = 0
        try {
            for (channel in channels) {
                val key = keys.remove(channel.index) ?: continue
                try {
                    if (write(channel, key)) written++
                } finally {
                    key.fill(0)
                }
            }
            return written
        } finally {
            close()
        }
    }

    override fun close() {
        keys.values.forEach { it.fill(0) }
        keys.clear()
    }
}
