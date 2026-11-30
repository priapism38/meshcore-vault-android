package io.github.thatsfguy.meshcore.android.storage

/** Only these messages cross the storage boundary; diagnostic causes stay internal. */
enum class StorageFailureReason(val safeMessage: String, val canRetry: Boolean) {
    DEVICE_LOCKED("Unlock your device and retry to open encrypted storage. Your history is preserved.", true),
    KEY_MISSING_OR_INVALIDATED("The key for your saved history is missing or no longer usable. Recovery of its original key is required. Your history is preserved.", false),
    KEY_WRAPPER_DAMAGED("The saved database key is damaged. Recovery is required. Your history is preserved.", false),
    NATIVE_LIBRARY_UNAVAILABLE("Encrypted storage is unavailable in this installation. Repair or update the app to continue. Your history is preserved.", false),
    DATABASE_REJECTED("The database could not be verified with its saved key. Recovery is required. Your history is preserved.", false),
    KEY_PERSISTENCE_FAILED("The database key could not be saved. Restart the app to retry. Your history is preserved.", false),
    DEVICE_LOCK_NOT_CONFIGURED("Set a secure screen lock, then restart the app to open encrypted storage. Your history is preserved.", false),
    DEVICE_LOCK_POLICY_UNAVAILABLE("This device cannot verify the required protection for encrypted storage. Recovery or a supported device is required. Your history is preserved.", false),
    UNKNOWN("Encrypted storage could not be opened. Retry to continue. Your history is preserved.", true),
}

class StorageUnavailableException(val reason: StorageFailureReason, cause: Throwable? = null) :
    IllegalStateException(reason.safeMessage, cause)
