package io.github.thatsfguy.meshcore.android.service

import android.app.NotificationManager

internal const val MESSAGE_NOTIFICATION_CHANNEL = "meshcore_messages"

/** Includes notifications retained by Android after a process death. */
internal fun NotificationManager.clearMessageNotifications(channelId: String) {
    runCatching { activeNotifications }.getOrDefault(emptyArray())
        .filter { it.notification.channelId == channelId }.forEach {
            runCatching { cancel(it.tag, it.id) }
        }
}

/** Serializes the final notification publication with session teardown. */
internal class SessionNotifications(
    private val sessionActive: () -> Boolean,
    private val cancelAll: () -> Unit,
    private val cancel: (Int) -> Unit = {},
) {
    private val monitor = Any()
    private var revoked = false
    private val postedIds = mutableSetOf<Int>()

    fun post(id: Int = 0, action: () -> Unit) = synchronized(monitor) {
        if (!revoked && sessionActive()) {
            // Record before notify: Android may enqueue it without showing
            // it in activeNotifications yet when revocation arrives.
            postedIds += id
            action()
        }
    }

    fun revoke(clearExisting: Boolean = true) = synchronized(monitor) {
        revoked = true
        if (clearExisting) {
            postedIds.toList().forEach { id ->
                if (runCatching { cancel(id) }.isSuccess) postedIds -= id
            }
            // Also clear previews retained from an earlier process.
            runCatching { cancelAll() }
        }
    }
}
