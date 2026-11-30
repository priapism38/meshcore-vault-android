package io.github.thatsfguy.meshcore.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PersistedMessageNotificationsTest {
    @Test
    fun clearsPreviewsFromAnEarlierProcessIncludingTaggedNotifications() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancelAll()
        manager.createNotificationChannel(NotificationChannel("messages", "Messages", 3))
        manager.createNotificationChannel(NotificationChannel("connection", "Connection", 2))
        manager.notify(1001, Notification.Builder(context, "messages")
            .setSmallIcon(android.R.drawable.ic_dialog_info).setContentText("old preview").build())
        manager.notify("previous process", 1002, Notification.Builder(context, "messages")
            .setSmallIcon(android.R.drawable.ic_dialog_info).build())
        manager.notify(1, Notification.Builder(context, "connection")
            .setSmallIcon(android.R.drawable.ic_dialog_info).build())

        manager.clearMessageNotifications("messages")

        assertEquals(listOf(1), manager.activeNotifications.map { it.id })
        manager.cancelAll()
    }
}
