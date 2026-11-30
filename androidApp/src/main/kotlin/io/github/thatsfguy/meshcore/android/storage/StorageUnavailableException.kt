package io.github.thatsfguy.meshcore.android.storage

/** [message] is safe to show in the storage-unavailable screen; [cause] is diagnostic only. */
class StorageUnavailableException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)
